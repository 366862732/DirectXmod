package com.xgdt.dx12.lod;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 需要做与Voxy差不多的网格化，3D 体素 LOD 的核心。
 * 
 * 把一块区块的完整方块数据网格化成「只有暴露面」的三角面片。
 *
 * <p>这是 3D 体素 LOD 的核心：不再像高度场那样「一列一个高度、整列涂一种颜色」，
 * 而是逐格判断六个方向有没有邻居，只画露在外面的面。于是房屋有屋顶和墙、树有树干和
 * 树冠、悬崖有真实的竖直岩壁，而不会塌成一块实心色块。
 *
 * <p><b>贪心合并</b>：同一层、同一方向、同一种方块（名字 + 颜色 + 水体标记都相同）
 * 的相邻面会合并成一个矩形 quad。Voxy 的远景之所以能铺得远，靠的就是这一步：
 * 一整片 16×16 的草地顶面只发 1 个 quad，而不是 256 个。合并只改变顶点数量，
 * 不改变几何形状；UV 按方块空间 0..格数 写入，像素着色器 {@code frac} 后仍然是
 * 每方块一张贴图。
 *
 * <p><b>降采样</b>：{@code shift > 0} 时把 {@code 2^shift} 见方的一团方块压成一格，
 * 只要团里有实心方块这一格就算实心，颜色取团里最上面那块。用于远处保持面数可控。
 *
 * <p><b>区块边界</b>：邻居在区块外时一律当成空气。相邻两块实心方块之间的面本来就埋在
 * 实体内部看不见，多画一层不影响观感，却省掉了跨区块取邻居的复杂度。
 *
 * <p><b>纹理</b>：顶点带「LOD 格空间 UV」+「图集矩形」。UV 按 LOD 格重复（一格是
 * {@code 2^shift} 个方块宽，UV 跨度就是格数，不是方块数），像素着色器里 {@code frac}
 * 回落到单格，再乘图集矩形。这一点和 voxy 的 {@code getCornerUV} 一致：voxy 的
 * {@code quadSizeAddin = faceSize.yw + quadSize - 1} 也是按 LOD 格计 UV，而不是按方块。
 * 若按方块重复，远处每个方块一张 16px 贴图会缩到亚像素，被 mip 平均成一块纯色——
 * 这正是远景发糊的主因；按格重复则整格共用一张贴图，远处仍能看出纹理层次。矩形取自 {@code LodRegionCache} 的每面 sprite（草地侧面/原木年轮各自
 * 正确）；查不到时矩形为 0，着色器退回顶点色。
 *
 * <p>顶点格式：{@code float3 position + RGBA8 color + float2 uv + R16G16B16A16 rect}，
 * 32 字节。
 * 每个面 4 个顶点，索引由渲染端按 {@code 0,1,2, 0,2,3} 静态生成。
 */
public final class LodVoxelMesher {

    /**
     * 每顶点字节数：float3(12) + RGBA8(4) + uv 2×UNORM16(4) + rect 4×UNORM16(8) = 28。
     *
     * <p>uv 是 LOD 格空间坐标，最大 64 格；用 UNORM16 存 {@code uv/64}，精度
     * 约 0.001 格，肉眼不可见。从 32B 收到 28B，顶点带宽和常驻缓冲都省 12.5%。
     */
    public static final int VERTEX_STRIDE = 28;
    /**
     * 地下剪枝的深度余量（格）。一格低于四邻列最高实心格超过这么多，就认为它被
     * 地表包住、永远看不见。留一点余量是为了不误伤贴着地表的结构（房屋地板、洞口）；
     * 远景里 16 格以下的洞穴入口已经小于一个像素，多剪掉一层能显著减少面数。
     */
    private static final int PRUNE_DEPTH = 16;
    /** 邻居区块数据不可用（不是空气）。边界格遇到它时保守当实心，避免刷一圈墙。 */
    public static final int UNKNOWN_COLOR = Integer.MIN_VALUE;

    private LodVoxelMesher() {
    }

    /**
     * 建网结果：顶点字节（4 顶点 × 28B / 面）、总面数与分段面数。
     *
     * <p>{@code minY}/{@code maxY} 是这批顶点在<b>世界 Y 轴</b>上的真实范围。剔除用的
     * AABB 必须用它而不是整个建造高度：以前按 0..320 算包围盒，每个区块都是一根
     * 384 格高的柱子，投影永远戳到天空里，遮挡剔除几乎什么都剔不掉。
     *
     * <p>顶点缓冲按「不透明面 → 水面 → 玻璃面」排列。水面和玻璃分开，是为了让
     * 原版视距方阵内的兜底只画水、不画玻璃：玻璃不写深度，覆盖遮罩挡不住它，
     * 叠在原版玻璃上就是一条条拉长的透明板；水面则即使叠一层也只是稍暗，
     * 原版漏 section 时还能把水池补上。
     */
    public record Mesh(byte[] vertices, int faces, int opaqueFaces, int waterFaces,
                       int glassFaces, int paneFaces, int untexturedFaces,
                       float minY, float maxY) {
        public static final Mesh EMPTY = new Mesh(new byte[0], 0, 0, 0, 0, 0, 0, 0f, 0f);
        /** 区块数据不可用（未生成 / 未保存 / 读盘失败）。和「空气区块」不是一回事。 */
        public static final Mesh UNAVAILABLE = new Mesh(new byte[0], -1, -1, 0, 0, 0, 0, 0f, 0f);
    }

    /** 顶点 alpha 标记：128/255 = 玻璃（半透明），0 = 水体，255 = 不透明。 */
    public static final int GLASS_ALPHA = 128;
    /** 自发光方块（萤石/海晶灯/岩浆块…）：像素着色器据此跳过世界亮度。 */
    public static final int EMISSIVE_ALPHA = 192;
    /** 被上方遮挡（桥下/屋檐下/洞里）的面，顶点色按这个比例压暗。 */
    private static final int SKY_SHADOW_PERCENT = 45;
    /** mask key 的「背光」标记位（nameId 只占 24 位，55 位空闲）。 */
    private static final long SHADOW_BIT = 1L << 55;

    // ---- 方块形状（只有 1 方块格才会生成真实几何）----
    /** 整格（普通方块，也用于 2/4 方块格的全部方块）。 */
    public static final byte SHAPE_CUBE = 0;
    /** 下半砖。 */
    public static final byte SHAPE_SLAB_BOTTOM = 1;
    /** 上半砖。 */
    public static final byte SHAPE_SLAB_TOP = 2;
    /** 楼梯：{@code SHAPE_STAIRS + facing*2 + (top ? 1 : 0)}，facing 0=N 1=S 2=W 3=E。 */
    public static final byte SHAPE_STAIRS = 3;
    /** 栅栏：中间立柱 + 按邻居连接方向伸出的两根横杆。 */
    public static final byte SHAPE_FENCE = 11;
    /** 墙（cobblestone_wall 一类）：中间立柱 + 按邻居连接方向伸出的矮墙臂。 */
    public static final byte SHAPE_WALL = 12;
    /** 门：{@code SHAPE_DOOR + facing*2 + (open ? 1 : 0)}，facing 0=N 1=S 2=W 3=E。 */
    public static final byte SHAPE_DOOR = 13;
    /** 活板门：+0 关(下半)、+1 关(上半)、+2..5 开(面朝 N/S/W/E)。 */
    public static final byte SHAPE_TRAPDOOR = 21;
    /** 栅栏门：{@code SHAPE_GATE + facing*2 + (open ? 1 : 0)}。 */
    public static final byte SHAPE_GATE = 27;

    public static byte doorShape(int facing, boolean open) {
        return (byte) (SHAPE_DOOR + (facing & 3) * 2 + (open ? 1 : 0));
    }

    public static byte trapdoorShape(boolean top, boolean open, int facing) {
        if (!open) {
            return (byte) (SHAPE_TRAPDOOR + (top ? 1 : 0));
        }
        return (byte) (SHAPE_TRAPDOOR + 2 + (facing & 3));
    }

    public static byte gateShape(int facing, boolean open) {
        return (byte) (SHAPE_GATE + (facing & 3) * 2 + (open ? 1 : 0));
    }
    /** 形状值是否是栅栏/墙（需要按邻居算连接方向）。 */
    public static boolean isConnectedShape(byte shape) {
        return shape == SHAPE_FENCE || shape == SHAPE_WALL;
    }
    /** 连接方向位：N=1 S=2 W=4 E=8。 */
    public static final int CONN_NORTH = 1;
    public static final int CONN_SOUTH = 2;
    public static final int CONN_WEST = 4;
    public static final int CONN_EAST = 8;

    /** 楼梯形状值（facing 0=N 1=S 2=W 3=E）。 */
    public static byte stairsShape(int facing, boolean top) {
        return (byte) (SHAPE_STAIRS + (facing & 3) * 2 + (top ? 1 : 0));
    }

    /**
     * 网格化一块区块（无纹理，方块内 0..1 UV，兼容旧测试）。
     */
    public static Mesh mesh(LodRegionCache.VoxelChunk chunk, int chunkX, int chunkZ,
                            int centerX, int centerZ, int shift) {
        return mesh(chunk, chunkX, chunkZ, centerX, centerZ, shift, null);
    }

    /**
     * 网格化一个「区域」：从一块区块推广到 {@code regionWidth} 方块见方的多区块拼块，
     * 供远处 4×4 区块超级块使用。超块内部不再把区块边界当空气，块与块之间的面会被
     * 正确剔除，面数比逐区块拼接更低。
     */
    public interface VoxelSource {
        int minY();
        int height();
        int topY();
        int color(int x, int y, int z);
        String blockName(int x, int y, int z);

        /**
         * 方块形状（非整格模型）。默认整格：远景 2/4 方块格、离线测试都不关心形状。
         * 只有 1 方块格的近处网格会读取它并生成真实几何（台阶/楼梯）。
         */
        default byte shape(int x, int y, int z) {
            return SHAPE_CUBE;
        }

        /**
         * 边界采样：坐标可以落在本区块/超块之外（x/z 为 {@code -size..width+size-1}），
         * 返回该处方块颜色，{@code -1} = 空气，{@link #UNKNOWN_COLOR} = 邻居数据不可用。
         *
         * <p>Voxy 的 {@code RenderDataFactory.acquireNeighborData} 也是这么干的：
         * 区块边界上的面只有读到邻居的真实方块后才决定剔不剔除。只按「越界=实心」
         * 会让贴着区块边界的墙整片消失。
         */
        default int borderColor(int x, int y, int z) {
            // 没有邻居信息时按「实心」处理（旧的越界规则），只影响离线测试/兜底；
            // 生产路径的 BorderedSource 会用 UNKNOWN_COLOR 表示数据不可用（按空气画）。
            return 0x808080;
        }

        default String borderName(int x, int y, int z) {
            return null;
        }
    }

    /**
     * 网格化一块区块，UV 映射到图集坐标。
     *
     * @param cache 提供方块名→图集 UV 矩形查询；{@code null} 时退化为方块内 0..1 UV
     */
    public static Mesh mesh(LodRegionCache.VoxelChunk chunk, int chunkX, int chunkZ,
                            int centerX, int centerZ, int shift, LodRegionCache cache) {
        return mesh((VoxelSource) chunk, 16, chunkX, chunkZ, centerX, centerZ, shift, cache, true);
    }

    /**
     * 网格化一个多区块区域。{@code regionWidth} 是区域边长（方块）。
     *
     * <p>远景超块和近处区块使用同一套贴图：树叶的镂空问题在像素着色器里按 mip
     * 处理（远景 {@code lod &gt;= 2} 直接当不透明），不再把树冠刷成纯色。Voxy 的
     * 远景也是完整贴图 + mip，纯色树冠在高处俯瞰时会变成一块块“绿补丁”。
     */
    public static Mesh mesh(VoxelSource chunk, int regionWidth, int baseChunkX, int baseChunkZ,
                            int centerX, int centerZ, int shift, LodRegionCache cache) {
        return mesh(chunk, regionWidth, baseChunkX, baseChunkZ, centerX, centerZ, shift, cache, true);
    }

    /**
     * @param prune 是否做地下格剪枝。内圈实时区块必须传 {@code false}：桥/高架
     *              下面的地面列顶是桥面，会被误判成“被四邻包住的地下格”整片剪掉，
     *              从桥下看就是一个透到天空的大洞。远景为了面数仍然剪枝。
     */
    public static Mesh mesh(VoxelSource chunk, int regionWidth, int baseChunkX, int baseChunkZ,
                            int centerX, int centerZ, int shift, LodRegionCache cache,
                            boolean prune) {
        return mesh(chunk, regionWidth, baseChunkX, baseChunkZ, centerX, centerZ, shift,
            cache, prune, true);
    }

    /**
     * @param forceBoundary 是否强制发方块/超块最外圈的侧壁。不同 LOD 档位的网格是
     *        分开建的，粗档位一格顶面比细档位高 0..size-1 格；两侧都按邻居剔除会
     *        在接缝处留下竖缝，所以要强制发墙。但**同档位**（近圈现在全是 1 方块）
     *        的相邻区块高度完全一致，边界数据又是真实邻居，正常剔除就够了；这时
     *        强制墙只会是一圈埋在实心体里的竖直大面，白白增加顶点和光栅化。
     *        近圈传 {@code false}，远景超块（有 shift1/2 切换）仍传 {@code true}。
     */
    public static Mesh mesh(VoxelSource chunk, int regionWidth, int baseChunkX, int baseChunkZ,
                            int centerX, int centerZ, int shift, LodRegionCache cache,
                            boolean prune, boolean forceBoundary) {
        int size = 1 << shift;
        int cells = regionWidth >> shift;
        int cellsY = chunk.height() >> shift;
        int baseX = (baseChunkX << 4) - centerX;
        int baseZ = (baseChunkZ << 4) - centerZ;
        int minY = chunk.minY();
        int topCell = Math.min(cellsY - 1, (chunk.topY() - minY) >> shift);

        // 每列最高实心格（区块内坐标）。地下洞穴里那些「六面都朝空气、但从地表永远
        // 看不到」的面是面数的大头：一个区块动辄上千片。若一格的高度低于四邻列的最高
        // 实心格，说明它被四周的实心地形包住（悬崖面也满足这一点：更低那一侧的地表
        // 就在它上方），四个侧面必然被邻居遮住，顶/底面也埋在地表之下，直接跳过。
        int[] cellTops = new int[cells * cells];
        Arrays.fill(cellTops, Integer.MIN_VALUE);
        // 水面：每列「最高的一层水面」的世界 y / 颜色（不含空气）。水不进 grid，单独成层。
        int[] waterTopY = new int[cells * cells];
        int[] waterRgb = new int[cells * cells];
        Arrays.fill(waterTopY, Integer.MIN_VALUE);
        // 水下方块要往下扫：海床在几格~几十格水下面。找到第一块“非水实心”（地表/海床）
        // 后只再往下看 WATER_SCAN_DEPTH 格就够——再深的就是地下含水层，不需要发水面。
        final int waterScanDepth = 16;
        // 水面只认「正上方是空气」的水方块：
        //   - 码头/桥/看台这种悬空结构会先扫到结构本身，水在结构下方很深的位置，
        //     不能像以前那样扫到第一块实心就停（否则水面永远找不到，结构下方
        //     会直接透出天空）；
        //   - 地下含水层上方是实心方块，不会被误当成水面，避免在洞里铺水。
        // 水面搜索下界取海平面附近（cache 提供），既不漏掉水下的海面，也不会为
        // 了找地下含水层一直扫到世界底部。水在 y=62（海平面 63）时要能扫到，
        // 所以下界是 seaLevel-2；海平面以上的池塘/河流在扫到第一块实心前就会命中。
        int waterFloorY = cache == null ? minY : cache.waterSurfaceFloorY();
        // 悬空结构（看台/立交/桥）可能离水面几十格。往下找水最多看这么多格，
        // 覆盖真实结构的同时避免高建筑列一路扫到 y=61（城市地图里会明显拖慢建网）。
        final int maxOverhangScan = 96;
        for (int cz = 0; cz < cells; cz++) {
            for (int cx = 0; cx < cells; cx++) {
                int best = Integer.MIN_VALUE;
                int topWaterY = Integer.MIN_VALUE;
                int topWaterRgb = -1;
                for (int sz = 0; sz < size; sz++) {
                    for (int sx = 0; sx < size; sx++) {
                        int x = cx * size + sx;
                        int z = cz * size + sz;
                        boolean haveSolid = false;
                        int solidY = Integer.MIN_VALUE;
                        boolean haveWater = false;
                        // 从 topY 往上（更低的 y）扫：prevAir 表示刚扫过的上方格是否空气。
                        boolean prevAir = true;
                        for (int y = chunk.topY(); y >= minY; y--) {
                            int rgb = chunk.color(x, y, z);
                            boolean air = rgb == -1;
                            if (air) {
                                // 空气：继续找下方的水和第一块实心。
                            } else if (LodRegionCache.isWater(rgb)) {
                                // 只有正上方是空气的水才是「水面」；水下的水格不算。
                                if (!haveWater && prevAir && y >= waterFloorY) {
                                    haveWater = true;
                                    if (y > topWaterY) {
                                        topWaterY = y;
                                        topWaterRgb = rgb;
                                    }
                                    // 上面已经找到悬空结构（haveSolid），水面就是这层，
                                    // 不必再往下找海床——本列的代表方块还是结构本身。
                                    if (haveSolid) {
                                        break;
                                    }
                                }
                            } else if (!haveSolid) {
                                haveSolid = true;
                                solidY = y;
                                best = Math.max(best, (y - minY) >> shift);
                            }
                            prevAir = air;
                            if (haveSolid) {
                                if (haveWater) {
                                    // 先水后实心 = 海床：和旧版一样再往下看一小段
                                    // （保证四邻 cellTops 的剪枝判断仍然有海床高度）。
                                    if (y < solidY - waterScanDepth) {
                                        break;
                                    }
                                } else if (y <= waterFloorY || y < solidY - maxOverhangScan) {
                                    // 实心上方没有水面，且已经越过海平面/最大悬空搜索深度：
                                    // 这是陆地列，再往下只有地下含水层，停。
                                    break;
                                }
                            }
                        }
                    }
                }
                int idx = cz * cells + cx;
                cellTops[idx] = best;
                waterTopY[idx] = topWaterY;
                waterRgb[idx] = topWaterRgb;
            }
        }

        // 1) 每格只取一次代表方块。key 高 32 位 = 方块名编号，低 32 位 = RGB
        //    （含水体标记）；-1 = 空气。名字编号用来保证「同颜色不同方块」不会被
        //    贪心合并到一起（否则石头和圆石可能共用一张贴图）。
        //
        //    x/z 两侧各多留一圈「边界格」，边界格从相邻区块/超块的真实数据取。
        //    这样区块边界上的面只在邻居确实是实心时才剔除；以前水平越界一律当
        //    实心，城市里贴着区块边界的墙会被整片剔掉，只剩楼板 —— 就是截图里
        //    「一条条横板 + 天空洞」的来源。Voxy 用 acquireNeighborData 做的也是
        //    这件事。
        int gridW = cells + 2;
        long[] grid = new long[gridW * gridW * cellsY];
        Arrays.fill(grid, -1L);
        // 透明格（玻璃/水）：它们对“邻居面是否要剔除”的判定和非透明格不同。
        // 不透明墙贴着玻璃时必须继续画面（否则透过玻璃会直接看到虚空/天空）；
        // 玻璃贴玻璃才互相剔除，避免一堵玻璃墙双面混合。
        boolean[] transparent = new boolean[grid.length];
        Map<String, Integer> nameIds = new HashMap<>();
        List<String> idNames = new ArrayList<>();
        boolean[] transparentScratch = new boolean[1];
        for (int cy = 0; cy <= topCell; cy++) {
            for (int cz = 0; cz < cells; cz++) {
                for (int cx = 0; cx < cells; cx++) {
                    long key = sampleCell(chunk, cx, cy, cz, size, minY,
                        false, nameIds, idNames, transparentScratch);
                    if (key == -1L) {
                        continue;
                    }
                    int idx = cellIndex(cx, cy, cz, gridW);
                    grid[idx] = key;
                    transparent[idx] = transparentScratch[0];
                }
            }
            // 四圈边界格；四个角格不会被任何面邻居查询用到，不填。
            for (int cz = 0; cz < cells; cz++) {
                fillBorderCell(grid, transparent, chunk, -1, cy, cz, size, minY, gridW,
                    nameIds, idNames, transparentScratch);
                fillBorderCell(grid, transparent, chunk, cells, cy, cz, size, minY, gridW,
                    nameIds, idNames, transparentScratch);
            }
            for (int cx = 0; cx < cells; cx++) {
                fillBorderCell(grid, transparent, chunk, cx, cy, -1, size, minY, gridW,
                    nameIds, idNames, transparentScratch);
                fillBorderCell(grid, transparent, chunk, cx, cy, cells, size, minY, gridW,
                    nameIds, idNames, transparentScratch);
            }
        }

        // 2) 标记被四邻列地表包住的地下格。邻居是否实心仍然按「团里有没有实心方块」
        //    判断（和旧版一致），这样剪枝不会把原本被遮住的面重新露出来。
        boolean[] pruned = new boolean[cells * cellsY * cells];
        if (prune) {
        for (int cy = 0; cy <= topCell; cy++) {
            for (int cz = 0; cz < cells; cz++) {
                for (int cx = 0; cx < cells; cx++) {
                    int idx = (cy * cells + cz) * cells + cx;
                    if (grid[cellIndex(cx, cy, cz, gridW)] == -1L) {
                        continue;
                    }
                    // 关键：本列自己的地表层永远不能剪。街道/天井比四周楼顶低很多，
                    // 只看四邻会把它当成「被包住的地下格」，把街面的顶面也剪掉，
                    // 从高空看就是楼与楼之间一格格露天的洞（天空直接透出来）。
                    int ownTop = cellTops[cz * cells + cx];
                    if (ownTop == Integer.MIN_VALUE || cy >= ownTop) {
                        continue;
                    }
                    int minTop = Integer.MAX_VALUE;
                    if (cx > 0) {
                        int t = cellTops[cz * cells + cx - 1];
                        if (t != Integer.MIN_VALUE) {
                            minTop = Math.min(minTop, t);
                        }
                    }
                    if (cx + 1 < cells) {
                        int t = cellTops[cz * cells + cx + 1];
                        if (t != Integer.MIN_VALUE) {
                            minTop = Math.min(minTop, t);
                        }
                    }
                    if (cz > 0) {
                        int t = cellTops[(cz - 1) * cells + cx];
                        if (t != Integer.MIN_VALUE) {
                            minTop = Math.min(minTop, t);
                        }
                    }
                    if (cz + 1 < cells) {
                        int t = cellTops[(cz + 1) * cells + cx];
                        if (t != Integer.MIN_VALUE) {
                            minTop = Math.min(minTop, t);
                        }
                    }
                    // 只有「正上方也是实心格」的格子才真的埋在地下，才能剪。
                    // 树/路灯/桥面/薄屋顶下面的地面虽然低于 ownTop，但正上方是
                    // 空气，从上方或侧面看得见；以前只看四邻高度就把它剪掉，
                    // 结果是地面顶面整片消失、直接透到天空（截图里楼与楼之间、
                    // 高架旁边那种“虚空洞”）。
                    if (cy + 1 >= cellsY
                        || grid[cellIndex(cx, cy + 1, cz, gridW)] == -1L) {
                        continue;
                    }
                    if (minTop != Integer.MAX_VALUE && cy < minTop - PRUNE_DEPTH) {
                        pruned[idx] = true;
                    }
                }
            }
        }
        }

        Emitter opaqueOut = new Emitter();
        Emitter waterOut = new Emitter();
        Emitter glassOut = new Emitter();
        // 玻璃板和整块玻璃分开：玻璃板在 LOD 里是「整格方块」而不是原版薄片，
        // 画在原版方阵内会和原版薄片错位、叠成一条条拉长的透明板；整块玻璃的
        // 形状和原版一致，叠一层只是略暗，可以用来补玻璃屋顶。
        Emitter paneOut = new Emitter();
        // 探针统计：没有 sprite 矩形的面（真·没贴图），用于区分 mip 糊和缺 UV。
        int untexturedFaces = 0;
        long[] mask = new long[cells * cellsY];
        // 六个方向分别做一次「切片 → 掩码 → 贪心矩形合并」。方向编号与
        // Direction.ordinal() 一致：0=DOWN 1=UP 2=NORTH 3=SOUTH 4=WEST 5=EAST。
        for (int dir = 0; dir < 6; dir++) {
            int slices;
            int w;
            int h;
            switch (dir) {
                case 0, 1 -> {
                    // 水平切片：i = x，j = z
                    slices = cellsY;
                    w = cells;
                    h = cells;
                }
                case 2, 3 -> {
                    // Z 方向切片：i = x，j = y
                    slices = cells;
                    w = cells;
                    h = cellsY;
                }
                default -> {
                    // X 方向切片：i = z，j = y
                    slices = cells;
                    w = cells;
                    h = cellsY;
                }
            }
            for (int s = 0; s < slices; s++) {
                Arrays.fill(mask, 0, w * h, -1L);
                // 3) 生成这一层的可见面掩码
                for (int j = 0; j < h; j++) {
                    for (int i = 0; i < w; i++) {
                        int cx;
                        int cy;
                        int cz;
                        switch (dir) {
                            case 0, 1 -> {
                                cx = i;
                                cy = s;
                                cz = j;
                            }
                            case 2, 3 -> {
                                cx = i;
                                cy = j;
                                cz = s;
                            }
                            default -> {
                                cx = s;
                                cy = j;
                                cz = i;
                            }
                        }
                        int localIdx = (cy * cells + cz) * cells + cx;
                        int gridIdx = cellIndex(cx, cy, cz, gridW);
                        long key = grid[gridIdx];
                        if (key == -1L || pruned[localIdx]) {
                            continue;
                        }
                        int nx = cx;
                        int ny = cy;
                        int nz = cz;
                        switch (dir) {
                            case 0 -> ny--;
                            case 1 -> ny++;
                            case 2 -> nz--;
                            case 3 -> nz++;
                            case 4 -> nx--;
                            default -> nx++;
                        }
                        // 区块/超级块的外侧边界面强制发出来，不做邻居剔除。
                        //
                        // 不同 LOD 档位（1/2/4/8 方块一格）的相邻网格是**分开建**的，
                        // 粗档位的一格顶面在 cell 顶部、比细档位的实际方块顶面高出
                        // 0..size-1 格。两侧都按“邻居格是实心”把共享侧壁剔掉，于是
                        // 接缝处会留下一条 1~7 格高的竖缝 —— 斜着看就是能透到虚空的洞。
                        // 强制把最外圈侧壁发出来，粗档位那面墙正好把这条缝盖住；当两侧
                        // 地形等高时这面墙埋在实心体内部，看不见，不产生 z-fighting。
                        // 透明格（玻璃/玻璃板）不强制发边界面：同一档位的相邻网格
                        // 会在共享平面上各发一遍，玻璃走 alpha 混合就会双重上色，
                        // 接缝处比周围更暗、移动时像在闪；贴着不透明墙的玻璃还会
                        // 在墙面同一深度上多盖一层玻璃膜。透明格正常走邻居剔除即可：
                        // 邻居空气保留、邻居玻璃/不透明剔除。跨档位的少量竖缝由粗档位
                        // 的**不透明**侧壁兜底，玻璃本身透光，不会像地形那样露成天空洞。
                        // 台阶/楼梯：非整格形状必须单独发面（半格高度没法走贪心合并）。
                        if (size == 1 && (key >>> 56) != 0L) {
                            byte shape = (byte) (key >>> 56);
                            int shapeRgb = (int) key;
                            int shapeNameId = (int) ((key >>> 32) & 0x00FFFFFF);
                            String shapeName = shapeNameId == 0 ? null : idNames.get(shapeNameId - 1);
                            float[][] shapeRects = cache == null ? null : cache.getSpriteUv(shapeName);
                            float[] shapeRect = pickRect(shapeRects, dir);
                            int[] shapeTints = cache == null ? null : cache.getSpriteTint(shapeName);
                            int shapeColor = faceColor(shapeRect, shapeTints, dir, shapeRgb);
                            if (shapeRect == null) {
                                untexturedFaces++;
                            }
                            if (dir == 0
                                || skyShadowed(cellTops, cells, nx, ny, nz)) {
                                shapeColor = darkenColor(shapeColor, SKY_SHADOW_PERCENT);
                            }
                            boolean solidNeighbor = solidNeighbor(grid, transparent, nx, ny, nz,
                                gridW, cellsY);
                            int boundaryShape = forceBoundary && dir >= 2 && (
                                (nx < 0 && cx == 0) || (nx >= cells && cx == cells - 1)
                                || (nz < 0 && cz == 0) || (nz >= cells && cz == cells - 1))
                                ? 1 : 0;
                            int conn = 0;
                            if (isConnectedShape(shape)) {
                                if (solidNeighbor(grid, transparent, cx, cy, cz - 1,
                                        gridW, cellsY)) {
                                    conn |= CONN_NORTH;
                                }
                                if (solidNeighbor(grid, transparent, cx, cy, cz + 1,
                                        gridW, cellsY)) {
                                    conn |= CONN_SOUTH;
                                }
                                if (solidNeighbor(grid, transparent, cx - 1, cy, cz,
                                        gridW, cellsY)) {
                                    conn |= CONN_WEST;
                                }
                                if (solidNeighbor(grid, transparent, cx + 1, cy, cz,
                                        gridW, cellsY)) {
                                    conn |= CONN_EAST;
                                }
                            }
                            emitShape(opaqueOut, dir, shape, conn,
                                baseX + cx * (float) size, minY + cy * (float) size,
                                baseZ + cz * (float) size, shapeColor, 255,
                                shapeRect, solidNeighbor && boundaryShape == 0);
                            continue;
                        }
                        boolean transparentCell = transparent[gridIdx];
                        boolean boundarySide = forceBoundary && dir >= 2 && !transparentCell && (
                            (nx < 0 && cx == 0) || (nx >= cells && cx == cells - 1)
                            || (nz < 0 && cz == 0) || (nz >= cells && cz == cells - 1));
                        if (cullFace(grid, transparent, gridIdx, nx, ny, nz, gridW, cellsY,
                            boundarySide)) {
                            continue;
                        }
                        long maskValue = key;
                        if (size == 1) {
                            // 上表面也要查：屋顶/桥下的那块空气格没被天空照到，
                            // 它前面的面（比如地面顶面）同样是背光的。
                            boolean shadow = dir == 0
                                || skyShadowed(cellTops, cells, nx, ny, nz);
                            if (shadow) {
                                maskValue |= SHADOW_BIT;
                            }
                        }
                        mask[j * w + i] = maskValue;
                    }
                }
                // 4) 贪心合并：先向右找同 key 的连续宽度，再整行向下扩展高度，
                //    最后把矩形覆盖的掩码清空。每个矩形只发 4 个顶点。
                for (int j = 0; j < h; j++) {
                    for (int i = 0; i < w; i++) {
                        long key = mask[j * w + i];
                        if (key == -1L) {
                            continue;
                        }
                        int width = 1;
                        while (i + width < w && mask[j * w + i + width] == key) {
                            width++;
                        }
                        int height = 1;
                        scan:
                        while (j + height < h) {
                            int row = (j + height) * w;
                            for (int k = 0; k < width; k++) {
                                if (mask[row + i + k] != key) {
                                    break scan;
                                }
                            }
                            height++;
                        }
                        for (int jj = 0; jj < height; jj++) {
                            int row = (j + jj) * w;
                            for (int k = 0; k < width; k++) {
                                mask[row + i + k] = -1L;
                            }
                        }

                        int cx;
                        int cy;
                        int cz;
                        switch (dir) {
                            case 0, 1 -> {
                                cx = i;
                                cy = s;
                                cz = j;
                            }
                            case 2, 3 -> {
                                cx = i;
                                cy = j;
                                cz = s;
                            }
                            default -> {
                                cx = s;
                                cy = j;
                                cz = i;
                            }
                        }
                        long cellKey = grid[cellIndex(cx, cy, cz, gridW)];
                        int rgb = (int) cellKey;
                        int nameId = (int) ((cellKey >>> 32) & 0x00FFFFFF);
                        String name = nameId == 0 ? null : idNames.get(nameId - 1);
                        // 近处（shift0）的玻璃板改用真实的薄片模型，见下面的步骤 5。
                        // 远处理成整格：薄片在 2/4 方块格里本来就看不见，整格更省面。
                        if (shift == 0 && isGlassPaneName(name)) {
                            continue;
                        }
                        float[][] rects = cache == null ? null : cache.getSpriteUv(name);
                        int[] tints = cache == null ? null : cache.getSpriteTint(name);
                        float[] rect = pickRect(rects, dir);
                        if (rect == null) {
                            untexturedFaces++;
                        }
                        // 背光标记在 mask key 里（同一 key 才允许合并，光照不同的格子不会并到一起）。
                        boolean shadowed = (key & SHADOW_BIT) != 0L;
                        boolean emissive = isEmissiveBlock(name);
                        int color = faceColor(rect, tints, dir, rgb);
                        if (shadowed && !emissive) {
                            color = darkenColor(color, SKY_SHADOW_PERCENT);
                        }
                        boolean glass = isGlassName(name);
                        boolean water = LodRegionCache.isWater(rgb);
                        int alpha = emissive ? EMISSIVE_ALPHA : glass ? GLASS_ALPHA : water ? 0 : 255;
                        // 水在 sampleCell 里已被跳过，不在这里发面：海水面在步骤 5
                        // 单独成层并写进透明段（半透明水面）。这里只有玻璃进透明段，
                        // 其余不透明方块进不透明段。
                        Emitter out = isGlassPaneName(name) ? paneOut
                            : glass ? glassOut : opaqueOut;
                        // 几何跨度和 UV 跨度都按 LOD 格算：一格铺一张贴图。
                        // 和 Voxy 的 quad_util.glsl 一致：uv 以「LOD 单位」为单位，
                        // quadSizeAddin = faceSize + quadSize - 1，fragment 里 modf(uv)
                        // 取整后每个 LOD 单元重复同一张 face 贴图（不是每个方块一张）。
                        float spanU = width * (float) size;
                        float spanV = height * (float) size;
                        float u = width;
                        float v = height;
                        // 四角 AO：合并后的矩形只算 4 个角的接触阴影，不改变面数。
                        float[] ao = faceAo(grid, gridW, cellsY, dir, cx, cy, cz, width, height);
                        switch (dir) {
                            case 0 -> { // DOWN
                                float x0 = baseX + i * (float) size;
                                float z0 = baseZ + j * (float) size;
                                float y = minY + s * (float) size;
                                emitFace(out, dir, x0, y, z0, x0 + spanU, y, z0 + spanV,
                                    u, v, color, alpha, rect, ao);
                            }
                            case 1 -> { // UP
                                float x0 = baseX + i * (float) size;
                                float z0 = baseZ + j * (float) size;
                                float y = minY + (s + 1) * (float) size;
                                emitFace(out, dir, x0, y, z0, x0 + spanU, y, z0 + spanV,
                                    u, v, color, alpha, rect, ao);
                            }
                            case 2 -> { // NORTH
                                float x0 = baseX + i * (float) size;
                                float y0 = minY + j * (float) size;
                                float z = baseZ + s * (float) size;
                                emitFace(out, dir, x0, y0, z, x0 + spanU, y0 + spanV, z,
                                    u, v, color, alpha, rect, ao);
                            }
                            case 3 -> { // SOUTH
                                float x0 = baseX + i * (float) size;
                                float y0 = minY + j * (float) size;
                                float z = baseZ + (s + 1) * (float) size;
                                emitFace(out, dir, x0, y0, z, x0 + spanU, y0 + spanV, z,
                                    u, v, color, alpha, rect, ao);
                            }
                            case 4 -> { // WEST
                                float z0 = baseZ + i * (float) size;
                                float y0 = minY + j * (float) size;
                                float x = baseX + s * (float) size;
                                emitFace(out, dir, x, y0, z0, x, y0 + spanV, z0 + spanU,
                                    u, v, color, alpha, rect, ao);
                            }
                            default -> { // EAST
                                float z0 = baseZ + i * (float) size;
                                float y0 = minY + j * (float) size;
                                float x = baseX + (s + 1) * (float) size;
                                emitFace(out, dir, x, y0, z0, x, y0 + spanV, z0 + spanU,
                                    u, v, color, alpha, rect, ao);
                            }
                        }
                    }
                }
            }
        }
        // 4.5) 近处玻璃板：按真实薄片发面。原版玻璃板是 1/16 厚的薄片，
        // 以前的 LOD 当整格发，铺在原版方阵内会和薄片错位、叠成拉长的透明板。
        // 这里每格发一个位于格中心的薄片（管线双面，不用发两面），
        // 方向和连接关系一致：东西相连→南北向薄片，南北相连→东西向薄片，
        // 四面都连→十字，孤立→南北向。远处（shift>0）仍用整格，省面。
        boolean hasPane = false;
        for (int i = 0; i < idNames.size(); i++) {
            if (isGlassPaneName(idNames.get(i))) {
                hasPane = true;
                break;
            }
        }
        if (shift == 0 && cache != null && hasPane) {
            for (int cy = 0; cy <= topCell; cy++) {
                for (int cz = 0; cz < cells; cz++) {
                    for (int cx = 0; cx < cells; cx++) {
                        if (pruned[(cy * cells + cz) * cells + cx]) {
                            continue;
                        }
                        long key = grid[cellIndex(cx, cy, cz, gridW)];
                        if (key == -1L) {
                            continue;
                        }
                        int nameId = (int) ((key >>> 32) & 0x00FFFFFF);
                        if (nameId == 0) {
                            continue;
                        }
                        String name = idNames.get(nameId - 1);
                        if (!isGlassPaneName(name)) {
                            continue;
                        }
                        float[][] rects = cache.getSpriteUv(name);
                        int[] tints = cache.getSpriteTint(name);
                        float[] rect = pickRect(rects, 2);
                        if (rect == null) {
                            untexturedFaces++;
                        }
                        int color = faceColor(rect, tints, 2, (int) key);
                        float x0 = baseX + cx;
                        float z0 = baseZ + cz;
                        float y0 = minY + cy;
                        float x1 = x0 + 1.0f;
                        float z1 = z0 + 1.0f;
                        float y1 = y0 + 1.0f;
                        float xc = (x0 + x1) * 0.5f;
                        float zc = (z0 + z1) * 0.5f;
                        boolean west = grid[cellIndex(cx - 1, cy, cz, gridW)] != -1L;
                        boolean east = grid[cellIndex(cx + 1, cy, cz, gridW)] != -1L;
                        boolean north = grid[cellIndex(cx, cy, cz - 1, gridW)] != -1L;
                        boolean south = grid[cellIndex(cx, cy, cz + 1, gridW)] != -1L;
                        boolean xAxis = west || east;
                        boolean zAxis = north || south;
                        if (xAxis) {
                            emitFace(paneOut, 2, x0, y0, zc, x1, y1, zc, 1.0f, 1.0f,
                                color, GLASS_ALPHA, rect, null);
                        }
                        if (zAxis) {
                            emitFace(paneOut, 4, xc, y0, z0, xc, y1, z1, 1.0f, 1.0f,
                                color, GLASS_ALPHA, rect, null);
                        }
                        if (!xAxis && !zAxis) {
                            emitFace(paneOut, 2, x0, y0, zc, x1, y1, zc, 1.0f, 1.0f,
                                color, GLASS_ALPHA, rect, null);
                        }
                    }
                }
            }
        }

        // 5) 水面单独一层：海床已经作为普通方块进了 grid，这里只发水面顶面。
        //    按 (水面 y, 颜色) 做 2D 贪心合并——平坦海面会合并成极少量大面，
        //    面数远低于逐格发面。alpha=0 是水体标记，渲染端用透明管线 + 混合。
        String waterName = "minecraft:water";
        float[][] waterRects = cache == null ? null : cache.getSpriteUv(waterName);
        int[] waterTints = cache == null ? null : cache.getSpriteTint(waterName);
        float[] waterRect = pickRect(waterRects, 1);
        int waterColor = faceColor(waterRect, waterTints, 1, 0x3F76E4);
        boolean[] waterUsed = new boolean[cells * cells];
        for (int cz = 0; cz < cells; cz++) {
            for (int cx = 0; cx < cells; cx++) {
                int start = cz * cells + cx;
                if (waterUsed[start]) {
                    continue;
                }
                int waterY = waterTopY[start];
                if (waterY == Integer.MIN_VALUE) {
                    continue;
                }
                int rgb = waterRgb[start];
                int w = 1;
                while (cx + w < cells) {
                    int i = start + w;
                    if (waterUsed[i] || waterTopY[i] != waterY || waterRgb[i] != rgb) {
                        break;
                    }
                    w++;
                }
                int h = 1;
                scan:
                while (cz + h < cells) {
                    for (int k = 0; k < w; k++) {
                        int i = (cz + h) * cells + cx + k;
                        if (waterUsed[i] || waterTopY[i] != waterY || waterRgb[i] != rgb) {
                            break scan;
                        }
                    }
                    h++;
                }
                for (int j = 0; j < h; j++) {
                    for (int k = 0; k < w; k++) {
                        waterUsed[(cz + j) * cells + cx + k] = true;
                    }
                }
                float x0 = baseX + cx * (float) size;
                float z0 = baseZ + cz * (float) size;
                float x1 = x0 + w * (float) size;
                float z1 = z0 + h * (float) size;
                float y = waterY + 1.0f;
                if (waterRect == null) {
                    untexturedFaces++;
                }
                emitFace(waterOut, 1, x0, y, z0, x1, y, z1, w, h, waterColor, 0, waterRect, null);
            }
        }

        int opaqueFaces = opaqueOut.faces;
        int waterFaces = waterOut.faces;
        int glassFaces = glassOut.faces;
        int paneFaces = paneOut.faces;
        int totalFaces = opaqueFaces + waterFaces + glassFaces + paneFaces;
        if (totalFaces == 0) {
            return Mesh.EMPTY;
        }
        int opaqueBytes = opaqueOut.vertex * VERTEX_STRIDE;
        int waterBytes = waterOut.vertex * VERTEX_STRIDE;
        int glassBytes = glassOut.vertex * VERTEX_STRIDE;
        int paneBytes = paneOut.vertex * VERTEX_STRIDE;
        byte[] vertices = new byte[opaqueBytes + waterBytes + glassBytes + paneBytes];
        System.arraycopy(opaqueOut.out.array(), 0, vertices, 0, opaqueBytes);
        System.arraycopy(waterOut.out.array(), 0, vertices, opaqueBytes, waterBytes);
        System.arraycopy(glassOut.out.array(), 0, vertices, opaqueBytes + waterBytes, glassBytes);
        System.arraycopy(paneOut.out.array(), 0, vertices,
            opaqueBytes + waterBytes + glassBytes, paneBytes);
        // 真实世界 Y 范围：剔除 AABB 用它，别再用整个建造高度。
        float meshMinY = Float.POSITIVE_INFINITY;
        float meshMaxY = Float.NEGATIVE_INFINITY;
        java.nio.ByteBuffer scan = java.nio.ByteBuffer.wrap(vertices)
            .order(java.nio.ByteOrder.LITTLE_ENDIAN);
        for (int o = 0; o + VERTEX_STRIDE <= vertices.length; o += VERTEX_STRIDE) {
            float y = scan.getFloat(o + 4);
            if (y < meshMinY) {
                meshMinY = y;
            }
            if (y > meshMaxY) {
                meshMaxY = y;
            }
        }
        if (meshMinY > meshMaxY) {
            meshMinY = 0f;
            meshMaxY = 0f;
        }
        return new Mesh(vertices, totalFaces, opaqueFaces, waterFaces, glassFaces, paneFaces,
            untexturedFaces, meshMinY, meshMaxY);
    }

    /** 玻璃/玻璃板：和 {@link LodRegionCache} 的实心分类保持一致。 */
    static boolean isGlassName(String name) {
        return name != null && (name.endsWith("glass") || name.endsWith("glass_pane"));
    }

    /** 玻璃板（薄片模型）：远景里按整格处理，但原版方阵内不画，避免和薄片错位。 */
    static boolean isGlassPaneName(String name) {
        return name != null && name.endsWith("glass_pane");
    }

    /** 顶点缓冲 + 计数器。贪心合并后每个矩形 4 个顶点，索引由渲染端静态生成。 */
    private static final class Emitter {
        ByteBuffer out;
        int vertex;
        int faces;

        Emitter() {
            this.out = ByteBuffer.allocate(4096 * VERTEX_STRIDE).order(ByteOrder.LITTLE_ENDIAN);
        }

        void ensure(int vertices) {
            while ((this.vertex + vertices) * VERTEX_STRIDE > this.out.capacity()) {
                this.out = grow(this.out, this.out.capacity() * 2, this.vertex * VERTEX_STRIDE);
            }
        }
    }

    /** 邻居格是否实心；越界当空气（与旧版区块边界行为一致）。 */
    /**
     * 邻居格是否遮住当前面。
     *
     * <p>{@code grid} 在 x/z 两侧各有一圈边界格（见 {@link #cellIndex}），所以
     * x/z 范围是 {@code -1..cells}，永远不会越界。边界格要么是邻居的真实方块，
     * 要么是「未知→当实心」的哨兵，不再靠「越界=实心」一刀切。
     */
    /** 邻居格是否是「任何实心方块」（不区分整格/形状），供形状方块剔除边界面。 */
    private static boolean solidNeighbor(long[] grid, boolean[] transparent,
                                         int x, int y, int z, int gridW, int cellsY) {
        if (y < 0 || y >= cellsY) {
            return false;
        }
        int idx = cellIndex(x, y, z, gridW);
        return grid[idx] != -1L && !transparent[idx];
    }

    /**
     * 一个形状方块由哪些盒体组成（格内 0..1 坐标）：{@code x0,y0,z0,x1,y1,z1}。
     *
     * <p>目前支持半砖和楼梯。楼梯是「整层 + 背面半层」两个盒体，双盒体的接触面
     * 在发面时会被裁掉，不会出现同一平面两个三角形打架。
     */
    private static float[][] shapeBoxes(byte shape, int conn) {
        if (shape == SHAPE_SLAB_BOTTOM) {
            return new float[][]{{0f, 0f, 0f, 1f, 0.5f, 1f}};
        }
        if (shape == SHAPE_SLAB_TOP) {
            return new float[][]{{0f, 0.5f, 0f, 1f, 1f, 1f}};
        }
        if (shape == SHAPE_FENCE) {
            // 立柱 4/16 见方、通高；四个方向各两根横杆（y 6/16~9/16 / 12/16~15/16）。
            float[] post = {0.375f, 0f, 0.375f, 0.625f, 1f, 0.625f};
            java.util.ArrayList<float[]> boxes = new java.util.ArrayList<>(9);
            boxes.add(post);
            addFenceRails(boxes, conn, 0.375f, 0.5625f);
            addFenceRails(boxes, conn, 0.75f, 0.9375f);
            return boxes.toArray(new float[0][]);
        }
        if (shape >= SHAPE_DOOR && shape < SHAPE_TRAPDOOR) {
            // 门：3/16 厚的一整片，贴在 facing 那一侧的格边上；打开时转 90°。
            int idx = shape - SHAPE_DOOR;
            int facing = idx >> 1;
            boolean open = (idx & 1) != 0;
            float t = 0.1875f;
            if (!open) {
                return new float[][]{switch (facing) {
                    case 0 -> new float[]{0f, 0f, 0f, 1f, 1f, t};
                    case 1 -> new float[]{0f, 0f, 1f - t, 1f, 1f, 1f};
                    case 2 -> new float[]{0f, 0f, 0f, t, 1f, 1f};
                    default -> new float[]{1f - t, 0f, 0f, 1f, 1f, 1f};
                }};
            }
            return new float[][]{switch (facing) {
                case 0 -> new float[]{0f, 0f, 0f, t, 1f, 1f};
                case 1 -> new float[]{1f - t, 0f, 0f, 1f, 1f, 1f};
                case 2 -> new float[]{0f, 0f, 0f, 1f, 1f, t};
                default -> new float[]{0f, 0f, 1f - t, 1f, 1f, 1f};
            }};
        }
        if (shape >= SHAPE_TRAPDOOR && shape < SHAPE_GATE) {
            // 活板门：关着是 3/16 厚的水平板（贴上半格或下半格），打开是竖直板。
            int idx = shape - SHAPE_TRAPDOOR;
            float t = 0.1875f;
            if (idx == 0) {
                return new float[][]{{0f, 0f, 0f, 1f, t, 1f}};
            }
            if (idx == 1) {
                return new float[][]{{0f, 1f - t, 0f, 1f, 1f, 1f}};
            }
            return new float[][]{switch (idx - 2) {
                case 0 -> new float[]{0f, 0f, 0f, 1f, 1f, t};
                case 1 -> new float[]{0f, 0f, 1f - t, 1f, 1f, 1f};
                case 2 -> new float[]{0f, 0f, 0f, t, 1f, 1f};
                default -> new float[]{1f - t, 0f, 0f, 1f, 1f, 1f};
            }};
        }
        if (shape >= SHAPE_GATE) {
            // 栅栏门：两端立柱 + 两根横杆，1.4 格高（原版栅栏门比一格高）。
            int idx = shape - SHAPE_GATE;
            int facing = idx >> 1;
            boolean open = (idx & 1) != 0;
            boolean alongX = !open ? facing <= 1 : facing >= 2;
            java.util.ArrayList<float[]> boxes = new java.util.ArrayList<>(6);
            if (alongX) {
                boxes.add(new float[]{0f, 0f, 0.375f, 0.125f, 1.4f, 0.625f});
                boxes.add(new float[]{0.875f, 0f, 0.375f, 1f, 1.4f, 0.625f});
                boxes.add(new float[]{0.125f, 0.375f, 0.375f, 0.875f, 0.5625f, 0.625f});
                boxes.add(new float[]{0.125f, 0.75f, 0.375f, 0.875f, 0.9375f, 0.625f});
            } else {
                boxes.add(new float[]{0.375f, 0f, 0f, 0.625f, 1.4f, 0.125f});
                boxes.add(new float[]{0.375f, 0f, 0.875f, 0.625f, 1.4f, 1f});
                boxes.add(new float[]{0.375f, 0.375f, 0.125f, 0.625f, 0.5625f, 0.875f});
                boxes.add(new float[]{0.375f, 0.75f, 0.125f, 0.625f, 0.9375f, 0.875f});
            }
            return boxes.toArray(new float[0][]);
        }
        if (shape == SHAPE_WALL) {
            // 立柱 8/16 见方、通高；四个方向各一条 12/16 高的矮墙臂。
            float[] post = {0.25f, 0f, 0.25f, 0.75f, 1f, 0.75f};
            java.util.ArrayList<float[]> boxes = new java.util.ArrayList<>(5);
            boxes.add(post);
            if ((conn & CONN_NORTH) != 0) {
                boxes.add(new float[]{0.25f, 0f, 0f, 0.75f, 0.75f, 0.25f});
            }
            if ((conn & CONN_SOUTH) != 0) {
                boxes.add(new float[]{0.25f, 0f, 0.75f, 0.75f, 0.75f, 1f});
            }
            if ((conn & CONN_WEST) != 0) {
                boxes.add(new float[]{0f, 0f, 0.25f, 0.25f, 0.75f, 0.75f});
            }
            if ((conn & CONN_EAST) != 0) {
                boxes.add(new float[]{0.75f, 0f, 0.25f, 1f, 0.75f, 0.75f});
            }
            return boxes.toArray(new float[0][]);
        }
        int idx = shape - SHAPE_STAIRS;
        int facing = idx >> 1;
        boolean top = (idx & 1) != 0;
        float ya0 = top ? 0.5f : 0f;
        float ya1 = top ? 1f : 0.5f;
        float yb0 = top ? 0f : 0.5f;
        float yb1 = top ? 0.5f : 1f;
        float[] a = {0f, ya0, 0f, 1f, ya1, 1f};
        float[] b = switch (facing) {
            case 0 -> new float[]{0f, yb0, 0.5f, 1f, yb1, 1f};   // 朝北：高的一侧在 +z
            case 1 -> new float[]{0f, yb0, 0f, 1f, yb1, 0.5f};   // 朝南：高的一侧在 -z
            case 2 -> new float[]{0.5f, yb0, 0f, 1f, yb1, 1f};   // 朝西：高的一侧在 +x
            default -> new float[]{0f, yb0, 0f, 0.5f, yb1, 1f};  // 朝东：高的一侧在 -x
        };
        return new float[][]{a, b};
    }

    /**
     * 发一个形状方块在某个方向上的所有面。
     *
     * <p>逐盒体求出该方向的矩形，再减去与本形状其它盒体共面的部分（楼梯两段的
     * 接触面）。{@code hideBoundary} 为真且该面落在格子边界上时整面跳过（被完整
     * 实心邻居挡住）。
     */
    private static void emitShape(Emitter e, int dir, byte shape, int conn,
                                  float ox, float oy, float oz, int color, int alpha,
                                  float[] rect, boolean hideBoundary) {
        float[][] boxes = shapeBoxes(shape, conn);
        for (int bi = 0; bi < boxes.length; bi++) {
            float[] b = boxes[bi];
            float plane;
            float u0;
            float u1;
            float v0;
            float v1;
            boolean boundary;
            switch (dir) {
                case 0 -> {
                    plane = b[1]; boundary = b[1] <= 1e-4f;
                    u0 = b[0]; u1 = b[3]; v0 = b[2]; v1 = b[5];
                }
                case 1 -> {
                    plane = b[4]; boundary = b[4] >= 1f - 1e-4f;
                    u0 = b[0]; u1 = b[3]; v0 = b[2]; v1 = b[5];
                }
                case 2 -> {
                    plane = b[2]; boundary = b[2] <= 1e-4f;
                    u0 = b[0]; u1 = b[3]; v0 = b[1]; v1 = b[4];
                }
                case 3 -> {
                    plane = b[5]; boundary = b[5] >= 1f - 1e-4f;
                    u0 = b[0]; u1 = b[3]; v0 = b[1]; v1 = b[4];
                }
                case 4 -> {
                    plane = b[0]; boundary = b[0] <= 1e-4f;
                    u0 = b[2]; u1 = b[5]; v0 = b[1]; v1 = b[4];
                }
                default -> {
                    plane = b[3]; boundary = b[3] >= 1f - 1e-4f;
                    u0 = b[2]; u1 = b[5]; v0 = b[1]; v1 = b[4];
                }
            }
            if (hideBoundary && boundary) {
                continue;
            }
            List<float[]> pieces = new ArrayList<>(2);
            pieces.add(new float[]{u0, v0, u1, v1});
            for (int oi = 0; oi < boxes.length && !pieces.isEmpty(); oi++) {
                if (oi == bi) {
                    continue;
                }
                float[] clip = boxFaceClip(dir, plane, boxes[oi]);
                if (clip != null) {
                    pieces = subtractRects(pieces, clip);
                }
            }
            for (float[] r : pieces) {
                emitShapeRect(e, dir, ox, oy, oz, plane, r, color, alpha, rect);
            }
        }
    }

    /** 往盒体列表里加一个高度区间上的四方向横杆（栅栏用）。 */
    private static void addFenceRails(java.util.List<float[]> boxes, int conn,
                                      float y0, float y1) {
        if ((conn & CONN_NORTH) != 0) {
            boxes.add(new float[]{0.375f, y0, 0f, 0.625f, y1, 0.375f});
        }
        if ((conn & CONN_SOUTH) != 0) {
            boxes.add(new float[]{0.375f, y0, 0.625f, 0.625f, y1, 1f});
        }
        if ((conn & CONN_WEST) != 0) {
            boxes.add(new float[]{0f, y0, 0.375f, 0.375f, y1, 0.625f});
        }
        if ((conn & CONN_EAST) != 0) {
            boxes.add(new float[]{0.625f, y0, 0.375f, 1f, y1, 0.625f});
        }
    }

    /** 盒体 {@code ob} 在 {@code dir} 方向上、与 {@code plane} 共面的那个矩形（没有则 null）。 */
    private static float[] boxFaceClip(int dir, float plane, float[] ob) {
        float eps = 1e-4f;
        // 注意要同时看盒体在该轴上的两个面：楼梯的另一段是「底面」贴在台阶面上，
        // 只看朝向一致的那个面会漏掉它，留下共面三角形互相打架。
        switch (dir) {
            case 0, 1 -> {
                if (Math.abs(ob[1] - plane) < eps || Math.abs(ob[4] - plane) < eps) {
                    return new float[]{ob[0], ob[2], ob[3], ob[5]};
                }
                return null;
            }
            case 2, 3 -> {
                if (Math.abs(ob[2] - plane) < eps || Math.abs(ob[5] - plane) < eps) {
                    return new float[]{ob[0], ob[1], ob[3], ob[4]};
                }
                return null;
            }
            default -> {
                if (Math.abs(ob[0] - plane) < eps || Math.abs(ob[3] - plane) < eps) {
                    return new float[]{ob[2], ob[1], ob[5], ob[4]};
                }
                return null;
            }
        }
    }

    /** 把矩形集合逐个减去 {@code clip}，返回互不重叠的剩余矩形。 */
    private static List<float[]> subtractRects(List<float[]> pieces, float[] clip) {
        List<float[]> out = new ArrayList<>(pieces.size() + 3);
        for (float[] r : pieces) {
            float x0 = Math.max(r[0], clip[0]);
            float y0 = Math.max(r[1], clip[1]);
            float x1 = Math.min(r[2], clip[2]);
            float y1 = Math.min(r[3], clip[3]);
            if (x1 <= x0 + 1e-5f || y1 <= y0 + 1e-5f) {
                out.add(r);
                continue;
            }
            if (r[1] < y0) {
                out.add(new float[]{r[0], r[1], r[2], y0});
            }
            if (y1 < r[3]) {
                out.add(new float[]{r[0], y1, r[2], r[3]});
            }
            if (r[0] < x0) {
                out.add(new float[]{r[0], y0, x0, y1});
            }
            if (x1 < r[2]) {
                out.add(new float[]{x1, y0, r[2], y1});
            }
        }
        return out;
    }

    /** 把平面上的矩形（u/v = 格内 0..1）发成世界坐标的一张面。 */
    private static void emitShapeRect(Emitter e, int dir, float ox, float oy, float oz,
                                      float plane, float[] r, int color, int alpha,
                                      float[] rect) {
        float x0;
        float y0;
        float z0;
        float x1;
        float y1;
        float z1;
        switch (dir) {
            case 0, 1 -> {
                x0 = ox + r[0]; x1 = ox + r[2];
                z0 = oz + r[1]; z1 = oz + r[3];
                y0 = oy + plane; y1 = y0;
            }
            case 2, 3 -> {
                x0 = ox + r[0]; x1 = ox + r[2];
                y0 = oy + r[1]; y1 = oy + r[3];
                z0 = oz + plane; z1 = z0;
            }
            default -> {
                z0 = oz + r[0]; z1 = oz + r[2];
                y0 = oy + r[1]; y1 = oy + r[3];
                x0 = ox + plane; x1 = x0;
            }
        }
        emitFace(e, dir, x0, y0, z0, x1, y1, z1, 1.0f, 1.0f, color, alpha, rect, null);
    }

    /**
     * 该方块是否自发光（在 LOD 里直接按自身颜色发光，不随夜晚变暗）。
     *
     * <p>远景没有光照数据（region 文件不存光照），所以只处理「方块本身就是光源」的
     * 一类：它们贴图画的就是亮的，夜晚看起来应该是路灯/窗户/岩浆的亮点。
     */
    static boolean isEmissiveBlock(String name) {
        if (name == null) {
            return false;
        }
        return name.endsWith("glowstone") || name.endsWith("sea_lantern")
            || name.endsWith("shroomlight") || name.endsWith("jack_o_lantern")
            || name.endsWith("froglight") || name.endsWith("magma_block")
            || name.endsWith("lantern") && !name.endsWith("sea_pickle")
            || name.endsWith("campfire") || name.endsWith("redstone_lamp")
            || name.endsWith("beacon") || name.endsWith("end_rod")
            || name.endsWith("glow_lichen") || name.endsWith("crying_obsidian")
            || name.endsWith("respawn_anchor") || name.endsWith("amethyst_cluster");
    }

    /** 顶点色按比例压暗（保持 alpha 不变）。 */
    private static int darkenColor(int rgb, int percent) {
        int r = ((rgb >> 16) & 0xFF) * percent / 100;
        int g = ((rgb >> 8) & 0xFF) * percent / 100;
        int b = (rgb & 0xFF) * percent / 100;
        return (r << 16) | (g << 8) | b;
    }

    /**
     * 面朝向的那一格是否处于「天空被挡住」的状态。
     *
     * <p>侧面只有在邻居格是空气时才会发出来，所以「邻居所在列的最高实心格比它高」
     * 就等于这格空气在屋檐/桥面/洞里 —— 这一面应该变暗。两栋相邻楼房之间的面
     * 因为邻居是实心，根本不会发出来，不受这条影响。
     */
    private static boolean skyShadowed(int[] cellTops, int cells, int nx, int ny, int nz) {
        if (nx < 0 || nx >= cells || nz < 0 || nz >= cells) {
            return false;
        }
        return ny < cellTops[nz * cells + nx];
    }

    private static boolean cullFace(long[] grid, boolean[] transparent, int curIdx,
                                    int x, int y, int z, int gridW, int cellsY,
                                    boolean boundarySide) {
        // 上下越界仍然是空气：否则最顶层的顶面会被当成「有邻居」裁掉。
        if (y < 0 || y >= cellsY) {
            return false;
        }
        // 区块/超级块最外圈的侧壁强制保留：不同 LOD 档位的网格是分开建的，
        // 粗档位 cell 顶面比细档位实际顶面高 0..size-1 格，两侧都剔除就会
        // 在接缝处露出 1~7 格高的虚空竖缝。详见发面处的注释。
        if (boundarySide) {
            return false;
        }
        int nIdx = cellIndex(x, y, z, gridW);
        long neighborKey = grid[nIdx];
        if (neighborKey == -1L) {
            return false;
        }
        // 邻居是台阶/楼梯这种非整格形状：不能当成整格把面剔掉，否则邻居只挡住
        // 半格高度，被剔掉的那面会露出方块内部（远景里的洞）。宁可多画一面。
        if ((neighborKey >>> 56) != 0L) {
            return false;
        }
        // 邻居是玻璃/水（透明），当前面是不透明：必须保留这面墙，否则透过
        // 玻璃会直接看到虚空。玻璃贴玻璃才互相剔除，避免双面混合。
        if (transparent[nIdx] && !transparent[curIdx]) {
            return false;
        }
        return true;
    }

    /** 边界格网格下标；cx/cz 从 -1 开始，内部整体偏移 1。 */
    private static int cellIndex(int cx, int cy, int cz, int gridW) {
        return (cy * gridW + (cz + 1)) * gridW + (cx + 1);
    }

    /**
     * 采样一个 LOD 格的「代表方块」：这一团 {@code size³} 里最上面的实心方块。
     * 降采样时用最上面那块，地形表面才不会因为取到地下泥土而整片刷成棕色。
     *
     * @param border {@code true} 时 x/z 可以落在本区块/超块之外，走
     *               {@link VoxelSource#borderColor}
     * @return {@code nameId<<32 | rgb}，空气返回 {@code -1L}
     */
    private static long sampleCell(VoxelSource source, int cx, int cy, int cz, int size,
                                   int minY, boolean border, Map<String, Integer> nameIds,
                                   List<String> idNames, boolean[] transparentOut) {
        int x0 = cx * size;
        int z0 = cz * size;
        int y0 = minY + cy * size;
        boolean unknown = false;
        for (int y = y0 + size - 1; y >= y0; y--) {
            for (int z = z0; z < z0 + size; z++) {
                for (int x = x0; x < x0 + size; x++) {
                    int rgb = border ? source.borderColor(x, y, z) : source.color(x, y, z);
                    if (rgb == UNKNOWN_COLOR) {
                        unknown = true;
                        continue;
                    }
                    if (rgb < 0) {
                        continue;
                    }
                    // 水不参与“每列代表方块”：水单独成一层水面，海床/水下地形才能
                    // 真正进网格。否则水下的石头/沙会被水盖掉，透过半透明水面只能
                    // 看到天空（这就是之前“水直接透视”的原因）。Voxy 也是这样把
                    // 水下方块正常建进 section 的。
                    if (LodRegionCache.isWater(rgb)) {
                        continue;
                    }
                    String name = border
                        ? source.borderName(x, y, z) : source.blockName(x, y, z);
                    int nameId = 0;
                    if (name != null) {
                        Integer id = nameIds.get(name);
                        if (id == null) {
                            id = idNames.size() + 1;
                            nameIds.put(name, id);
                            idNames.add(name);
                        }
                        nameId = id;
                    }
                    transparentOut[0] = isGlassName(name) || LodRegionCache.isWater(rgb);
                    // 形状只对 1 方块格有意义（2/4 方块格里半砖本来就是半个格子）。
                    long shapeBits = 0L;
                    if (size == 1) {
                        byte shape = border ? SHAPE_CUBE : source.shape(x, y, z);
                        shapeBits = (long) (shape & 0xFF) << 56;
                    }
                    return shapeBits | ((long) nameId << 32) | (rgb & 0xFFFFFFFFL);
                }
            }
        }
        if (unknown) {
            // 邻居数据不可用（区块未落盘 / 未探索）：当空气处理，把边界面画出来。
            // 当实心会直接剔掉这一面，城市里就是一块块露天的洞；当空气最多只是
            // 在真正的边缘多画一层背面（从内侧看不见），比露虚空安全。
            transparentOut[0] = false;
            return -1L;
        }
        return -1L;
    }

    /** 填一个边界格（x/z 越界，由 {@link VoxelSource#borderColor} 解析邻居）。 */
    private static void fillBorderCell(long[] grid, boolean[] transparent, VoxelSource source,
                                       int cx, int cy, int cz, int size, int minY, int gridW,
                                       Map<String, Integer> nameIds, List<String> idNames,
                                       boolean[] transparentScratch) {
        long key = sampleCell(source, cx, cy, cz, size, minY,
            true, nameIds, idNames, transparentScratch);
        if (key == -1L) {
            return;
        }
        int idx = cellIndex(cx, cy, cz, gridW);
        grid[idx] = key;
        transparent[idx] = transparentScratch[0];
    }

    /**
     * 发一个矩形面。{@code (x0,y0,z0)..(x1,y1,z1)} 是矩形包围盒，其中法线方向的两个
     * 端点相等；{@code u/v} 是 LOD 格空间 UV 的跨度（格数，不是方块数）。
     *
     * <p>顶点顺序沿用旧版逐格发面的顺序，只是把 size 换成了合并后的 u/v，保证
     * 三角形绕序、UV 朝向、图集矩形都和以前完全一致。
     */
    private static void emitFace(Emitter e, int dir,
                                 float x0, float y0, float z0,
                                 float x1, float y1, float z1,
                                 float u, float v, int color, int alpha, float[] rect,
                                 float[] ao) {
        e.ensure(4);
        int o = e.vertex;
        int c0 = shade(color, ao, 0);
        int c1 = shade(color, ao, 1);
        int c2 = shade(color, ao, 2);
        int c3 = shade(color, ao, 3);
        switch (dir) {
            case 0 -> { // DOWN
                putAtlas(e.out, o, x0, y0, z0, c0, alpha, 0, 0, rect);
                putAtlas(e.out, o + 1, x1, y0, z0, c1, alpha, u, 0, rect);
                putAtlas(e.out, o + 2, x1, y0, z1, c2, alpha, u, v, rect);
                putAtlas(e.out, o + 3, x0, y0, z1, c3, alpha, 0, v, rect);
            }
            case 1 -> { // UP
                putAtlas(e.out, o, x0, y1, z0, c0, alpha, 0, 0, rect);
                putAtlas(e.out, o + 1, x0, y1, z1, c3, alpha, 0, v, rect);
                putAtlas(e.out, o + 2, x1, y1, z1, c2, alpha, u, v, rect);
                putAtlas(e.out, o + 3, x1, y1, z0, c1, alpha, u, 0, rect);
            }
            case 2 -> { // NORTH
                putAtlas(e.out, o, x0, y0, z0, c0, alpha, 0, 0, rect);
                putAtlas(e.out, o + 1, x1, y0, z0, c1, alpha, u, 0, rect);
                putAtlas(e.out, o + 2, x1, y1, z0, c2, alpha, u, v, rect);
                putAtlas(e.out, o + 3, x0, y1, z0, c3, alpha, 0, v, rect);
            }
            case 3 -> { // SOUTH
                putAtlas(e.out, o, x0, y0, z1, c0, alpha, 0, 0, rect);
                putAtlas(e.out, o + 1, x0, y1, z1, c3, alpha, 0, v, rect);
                putAtlas(e.out, o + 2, x1, y1, z1, c2, alpha, u, v, rect);
                putAtlas(e.out, o + 3, x1, y0, z1, c1, alpha, u, 0, rect);
            }
            case 4 -> { // WEST
                putAtlas(e.out, o, x0, y0, z0, c0, alpha, 0, 0, rect);
                putAtlas(e.out, o + 1, x0, y1, z0, c3, alpha, 0, v, rect);
                putAtlas(e.out, o + 2, x0, y1, z1, c2, alpha, u, v, rect);
                putAtlas(e.out, o + 3, x0, y0, z1, c1, alpha, u, 0, rect);
            }
            default -> { // EAST
                putAtlas(e.out, o, x1, y0, z0, c0, alpha, 0, 0, rect);
                putAtlas(e.out, o + 1, x1, y0, z1, c1, alpha, 0, v, rect);
                putAtlas(e.out, o + 2, x1, y1, z1, c2, alpha, u, v, rect);
                putAtlas(e.out, o + 3, x1, y1, z0, c3, alpha, u, 0, rect);
            }
        }
        e.vertex += 4;
        e.faces++;
    }

    /**
     * 四角环境光遮蔽（AO）。远景没有 Voxy 的逐方块光照数据，但只看几何也能拿到
     * 接触阴影：每个角取「面外侧一层」的三个邻居——两个边邻居 + 对角邻居，
     * 两个边邻居都被挡住最暗，全空最亮。
     *
     * <p>AO 只改顶点色亮度、不改 alpha（alpha 还是材质标记），所以水面/玻璃的
     * 渲染分支不受影响；贪心合并也照旧（AO 在合并后的矩形四角上算，不参与 key）。
     */
    private static float[] faceAo(long[] grid, int gridW, int cellsY, int dir,
                                  int cx, int cy, int cz, int width, int height) {
        float[] out = new float[4];
        // 水平面：u=x, v=z；南北面：u=x, v=y；东西面：u=z, v=y。
        int uMin = dir >= 4 ? cz : cx;
        int vMin = dir <= 1 ? cz : cy;
        int uMax = uMin + width - 1;
        int vMax = vMin + height - 1;
        for (int k = 0; k < 4; k++) {
            boolean maxU = (k == 1 || k == 2);
            boolean maxV = (k >= 2);
            int bu = maxU ? uMax : uMin;
            int bv = maxV ? vMax : vMin;
            int du = maxU ? 1 : -1;
            int dv = maxV ? 1 : -1;
            boolean s1 = aoSolid(grid, gridW, cellsY, dir, cx, cy, cz, bu + du, bv);
            boolean s2 = aoSolid(grid, gridW, cellsY, dir, cx, cy, cz, bu, bv + dv);
            boolean co = aoSolid(grid, gridW, cellsY, dir, cx, cy, cz, bu + du, bv + dv);
            int level = (s1 && s2) ? 0 : 3 - (s1 ? 1 : 0) - (s2 ? 1 : 0) - (co ? 1 : 0);
            out[k] = 0.55f + level * 0.15f;
        }
        return out;
    }

    /** AO 采样：{@code (u,v)} 是面平面内的格坐标，映射回外侧一层的世界格。 */
    private static boolean aoSolid(long[] grid, int gridW, int cellsY, int dir,
                                   int cx, int cy, int cz, int u, int v) {
        int x;
        int y;
        int z;
        switch (dir) {
            case 0 -> { x = u; y = cy - 1; z = v; }
            case 1 -> { x = u; y = cy + 1; z = v; }
            case 2 -> { x = u; y = v; z = cz - 1; }
            case 3 -> { x = u; y = v; z = cz + 1; }
            case 4 -> { x = cx - 1; y = v; z = u; }
            default -> { x = cx + 1; y = v; z = u; }
        }
        if (y < 0 || y >= cellsY || x < -1 || x > gridW - 2 || z < -1 || z > gridW - 2) {
            return false;
        }
        return grid[cellIndex(x, y, z, gridW)] != -1L;
    }

    /** 把 AO 乘进顶点 RGB；{@code ao == null} 表示不遮蔽。 */
    private static int shade(int color, float[] ao, int corner) {
        if (ao == null) {
            return color;
        }
        float f = ao[corner];
        if (f >= 0.999f) {
            return color;
        }
        int r = Math.round(((color >> 16) & 0xFF) * f);
        int g = Math.round(((color >> 8) & 0xFF) * f);
        int b = Math.round((color & 0xFF) * f);
        return (Math.min(255, r) << 16) | (Math.min(255, g) << 8) | Math.min(255, b);
    }

    // ------------------------------------------------------------------
    // UV 映射工具
    // ------------------------------------------------------------------

    /** 取某方向（{@code Direction.ordinal()}）的图集 UV 矩形；缺失返回 {@code null}。 */
    private static float[] pickRect(float[][] rects, int ordinal) {
        if (rects == null || ordinal < 0 || ordinal >= rects.length) {
            return null;
        }
        return rects[ordinal];
    }

    /**
     * 一个面的顶点色：有图集矩形时写「生物群系染色值」（白 = 不染色，着色器乘 1），
     * 没有贴图时退回方块自己的 MapColor 兜底。
     */
    private static int faceColor(float[] rect, int[] tints, int ordinal, int base) {
        if (rect == null) {
            return base;
        }
        if (tints == null || ordinal < 0 || ordinal >= tints.length) {
            return 0xFFFFFF;
        }
        return tints[ordinal];
    }

    /** 把 0..1 的图集 UV 写成 UNORM16（缺失视为 0，着色器据此退回顶点色）。 */
    private static int unorm16(float[] rect, int index) {
        if (rect == null) {
            return 0;
        }
        float value = Math.max(0f, Math.min(1f, rect[index]));
        return Math.round(value * 65535f);
    }

    private static ByteBuffer grow(ByteBuffer buffer, int capacity, int used) {
        ByteBuffer bigger = ByteBuffer.allocate(capacity).order(ByteOrder.LITTLE_ENDIAN);
        System.arraycopy(buffer.array(), 0, bigger.array(), 0, used);
        return bigger;
    }

    /**
     * 写一个 32B 顶点：position + color + LOD 格空间 uv + 图集矩形（4×UNORM16）。
     *
     * <p>uv 是「LOD 格空间」坐标（一个 LOD 格 1.0，整面 {@code 0..格数}），像素着色器
     * {@code frac} 之后再用矩形还原到图集里那一格。
     */
    private static void putAtlas(ByteBuffer buffer, int vertex, float x, float y, float z,
                                 int rgb, int alpha, float u, float v, float[] rect) {
        int offset = vertex * VERTEX_STRIDE;
        buffer.putFloat(offset, x);
        buffer.putFloat(offset + 4, y);
        buffer.putFloat(offset + 8, z);
        int r = (rgb >> 16) & 0xFF;
        int g = (rgb >> 8) & 0xFF;
        int b = rgb & 0xFF;
        buffer.putInt(offset + 12, r | (g << 8) | (b << 16) | ((alpha & 0xFF) << 24));
        // uv 以 1/64 格为单位存 UNORM16；着色器里再乘回 64。
        buffer.putShort(offset + 16, (short) Math.round(Math.min(1.0f, Math.max(0.0f, u / 64.0f)) * 65535.0f));
        buffer.putShort(offset + 18, (short) Math.round(Math.min(1.0f, Math.max(0.0f, v / 64.0f)) * 65535.0f));
        buffer.putShort(offset + 20, (short) unorm16(rect, 0));
        buffer.putShort(offset + 22, (short) unorm16(rect, 1));
        buffer.putShort(offset + 24, (short) unorm16(rect, 2));
        buffer.putShort(offset + 26, (short) unorm16(rect, 3));
    }
}
