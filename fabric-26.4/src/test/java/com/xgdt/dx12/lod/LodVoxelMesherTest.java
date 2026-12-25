package com.xgdt.dx12.lod;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * 体素网格化器的离线测试。
 *
 * <p>核心要验证的是「3D」这件事本身：高度场只能把一列画成一个实心方块，而这里必须
 * 画出屋顶、屋顶下方的空气、以及地面。下面的「小房子」用例把这三层都摆出来，逐个
 * 平面数面片。
 */
class LodVoxelMesherTest {

    /** 主世界：minY = -64、总高 384。用真实的 minY 才能测出「绝对 y / 区块内 y」混用。 */
    private static final int MIN_Y = -64;
    private static final int HEIGHT = 384;

    /** 一个小方块集合 → VoxelChunk 的简易构造器。 */
    private static final class Builder {
        private final Map<Integer, Integer> cells = new HashMap<>();
        private final Map<Integer, String> cellNames = new HashMap<>();
        private final Map<Integer, Byte> cellShapes = new HashMap<>();
        private int topY = MIN_Y;

        Builder put(int x, int y, int z, int rgb) {
            return put(x, y, z, rgb, "minecraft:stone");
        }

        Builder put(int x, int y, int z, int rgb, String blockName) {
            int key = ((y - MIN_Y) * 16 + z) * 16 + x;
            this.cells.put(key, rgb);
            this.cellNames.put(key, blockName);
            this.topY = Math.max(this.topY, y);
            return this;
        }

        /** 放一个非整格形状（半砖/楼梯）。 */
        Builder putShape(int x, int y, int z, int rgb, String blockName, byte shape) {
            put(x, y, z, rgb, blockName);
            this.cellShapes.put(((y - MIN_Y) * 16 + z) * 16 + x, shape);
            return this;
        }

        LodRegionCache.VoxelChunk build() {
            short[] blocks = new short[16 * 16 * HEIGHT];
            // 先收集所有不重复的 (rgb, name) 对
            Map<String, Integer> unique = new HashMap<>();
            int next = 1;
            for (int key : this.cells.keySet()) {
                int rgb = this.cells.get(key);
                String name = this.cellNames.get(key);
                byte shape = this.cellShapes.getOrDefault(key, LodVoxelMesher.SHAPE_CUBE);
                String compoundKey = rgb + "\0" + name + "\0" + shape;
                if (!unique.containsKey(compoundKey)) {
                    unique.put(compoundKey, next++);
                }
            }
            int paletteSize = next;
            int[] palette = new int[paletteSize];
            String[] paletteNames = new String[paletteSize];
            byte[] paletteShapes = new byte[paletteSize];
            palette[0] = -1;
            paletteNames[0] = null;
            // 必须写回到 unique 里分配的同一个下标：HashMap 的迭代顺序和分配顺序
            // 不一定一致，按顺序再填一遍会把不同方块的颜色/名字错位。
            for (Map.Entry<String, Integer> entry : unique.entrySet()) {
                int idx = entry.getValue();
                String[] parts = entry.getKey().split("\0");
                palette[idx] = Integer.parseInt(parts[0]);
                paletteNames[idx] = parts[1];
                paletteShapes[idx] = Byte.parseByte(parts[2]);
            }
            for (int key : this.cells.keySet()) {
                int rgb = this.cells.get(key);
                String name = this.cellNames.get(key);
                byte shape = this.cellShapes.getOrDefault(key, LodVoxelMesher.SHAPE_CUBE);
                int paletteIdx = unique.get(rgb + "\0" + name + "\0" + shape);
                blocks[key] = (short) paletteIdx;
            }
            return new LodRegionCache.VoxelChunk(MIN_Y, HEIGHT, this.topY,
                palette, paletteNames, paletteShapes, blocks);
        }
    }

    /** 面片在某个水平面上的数量：四个顶点的 y 都等于 {@code planeY}。 */
    private static int facesOnPlane(LodVoxelMesher.Mesh mesh, float planeY) {
        ByteBuffer buffer = ByteBuffer.wrap(mesh.vertices()).order(ByteOrder.LITTLE_ENDIAN);
        int count = 0;
        for (int face = 0; face < mesh.faces(); face++) {
            boolean flat = true;
            for (int corner = 0; corner < 4; corner++) {
                int offset = (face * 4 + corner) * LodVoxelMesher.VERTEX_STRIDE;
                if (Math.abs(buffer.getFloat(offset + 4) - planeY) > 1.0e-4f) {
                    flat = false;
                    break;
                }
            }
            if (flat) {
                count++;
            }
        }
        return count;
    }

    /** 顶点 uv 存的是 UNORM16 的 {@code uv/64}，测试里还原成 LOD 格数。 */
    private static float unormUv(ByteBuffer buffer, int offset) {
        return (buffer.getShort(offset) & 0xFFFF) / 65535.0f * 64.0f;
    }

    private static int alphaOfFirstVertex(LodVoxelMesher.Mesh mesh) {
        ByteBuffer buffer = ByteBuffer.wrap(mesh.vertices()).order(ByteOrder.LITTLE_ENDIAN);
        return (buffer.getInt(12) >>> 24) & 0xFF;
    }

    /**
     * 给区块源接一个固定的邻居边界颜色，模拟 Voxy 的 acquireNeighborData：
     * 边界外是空气时边界面必须保留，是实心时才剔除。
     */
    private static LodVoxelMesher.VoxelSource bordered(LodVoxelMesher.VoxelSource inner,
                                                       int borderRgb) {
        return bordered(inner, borderRgb, borderRgb < 0 ? null : "minecraft:stone");
    }

    private static LodVoxelMesher.VoxelSource bordered(LodVoxelMesher.VoxelSource inner,
                                                       int borderRgb, String borderName) {
        return new LodVoxelMesher.VoxelSource() {
            @Override
            public int minY() {
                return inner.minY();
            }

            @Override
            public int height() {
                return inner.height();
            }

            @Override
            public int topY() {
                return inner.topY();
            }

            @Override
            public int color(int x, int y, int z) {
                return inner.color(x, y, z);
            }

            @Override
            public String blockName(int x, int y, int z) {
                return inner.blockName(x, y, z);
            }

            @Override
            public int borderColor(int x, int y, int z) {
                return borderRgb;
            }

            @Override
            public String borderName(int x, int y, int z) {
                return borderName;
            }
        };
    }

    @Test
    void boundaryWallIsKeptWhenNeighborIsAir() {
        // 贴着区块 x=0 边界的孤立方块：邻居是空气时，朝外的西面必须画出来。
        // 旧实现「水平越界=实心」会把它整片剔掉，城市里贴区块边界的墙就只剩楼板。
        LodRegionCache.VoxelChunk chunk = new Builder().put(0, 64, 5, 0x808080).build();
        LodVoxelMesher.Mesh air = LodVoxelMesher.mesh(
            bordered(chunk, -1), 16, 0, 0, 0, 0, 0, null);
        assertEquals(6, air.faces(), "邻居是空气时，边界墙必须保留");

        LodVoxelMesher.Mesh solid = LodVoxelMesher.mesh(
            bordered(chunk, 0x808080), 16, 0, 0, 0, 0, 0, null);
        // 不同 LOD 档位的相邻网格是分开建的，粗档位 cell 顶面比细档位实际顶面更高，
        // 所以即使邻居格“实心”边界侧壁也要发出来填缝，否则接缝会露出虚空竖缝。
        assertEquals(6, solid.faces(), "邻居是实心时边界墙也必须保留（填 LOD 接缝）");
    }

    @Test
    void glassBoundaryFaceIsNotDuplicatedAgainstNeighbor() {
        // 贴区块边界的玻璃：透明格不能再走「边界强制发面」。
        // 否则左右两个网格会在同一平面各发一张半透明面，双重混合后接缝更暗，
        // 相机动起来还会因为两层浮点深度差闪。
        int glassRgb = 0x88CCFF;
        LodRegionCache.VoxelChunk chunk = new Builder()
            .put(0, 64, 5, glassRgb, "minecraft:glass")
            .build();

        LodVoxelMesher.Mesh glassNeighbor = LodVoxelMesher.mesh(
            bordered(chunk, glassRgb, "minecraft:glass"), 16, 0, 0, 0, 0, 0, null);
        assertEquals(5, glassNeighbor.faces(), "邻居是玻璃时，共享平面只应保留一张面");

        LodVoxelMesher.Mesh stoneNeighbor = LodVoxelMesher.mesh(
            bordered(chunk, 0x808080, "minecraft:stone"), 16, 0, 0, 0, 0, 0, null);
        assertEquals(5, stoneNeighbor.faces(), "邻居是不透明墙时，墙内的玻璃面应剔除");

        LodVoxelMesher.Mesh airNeighbor = LodVoxelMesher.mesh(
            bordered(chunk, -1, null), 16, 0, 0, 0, 0, 0, null);
        assertEquals(6, airNeighbor.faces(), "邻居是空气时，玻璃外表面必须保留");
    }

    @Test
    void slabEmitsHalfHeightGeometry() {
        // 下半砖：顶面在 y+0.5，不再有 y+1 的顶面；面数 6（4 侧 + 顶 + 底）。
        LodVoxelMesher.Mesh mesh = LodVoxelMesher.mesh(
            new Builder().putShape(5, 64, 5, 0x808080, "minecraft:stone_slab",
                LodVoxelMesher.SHAPE_SLAB_BOTTOM).build(),
            0, 0, 0, 0, 0);
        assertEquals(6, mesh.faces(), "半砖应该有 6 个面（顶面降到半格高）");
        assertEquals(1, facesOnPlane(mesh, 64.5f), "下半砖的顶面必须在 y+0.5");
        assertEquals(0, facesOnPlane(mesh, 65.0f), "下半砖不能有 y+1 的顶面");
    }

    @Test
    void stairsEmitStepGeometry() {
        // 朝北的下半楼梯：底面 1 + 半格顶面 1 + 一级台阶顶面 1 + 四面侧壁共 8 块
        // （朝前只到半格高，朝后是整格高）→ 11 个面，比整格立方体的 6 个面多。
        LodVoxelMesher.Mesh mesh = LodVoxelMesher.mesh(
            new Builder().putShape(5, 64, 5, 0x808080, "minecraft:stone_stairs",
                LodVoxelMesher.stairsShape(0, false)).build(),
            0, 0, 0, 0, 0);
        assertEquals(11, mesh.faces(), "朝北的下半楼梯应该有 11 个面");
        assertEquals(1, facesOnPlane(mesh, 64.5f), "楼梯的半步台面在 y+0.5");
        assertEquals(1, facesOnPlane(mesh, 65.0f), "楼梯的整步台面在 y+1");
        assertEquals(1, facesOnPlane(mesh, 64.0f), "楼梯底面在 y+0");
    }

    @Test
    void isolatedFenceAndWallEmitPostsOnly() {
        // 四周没有邻居 → 只发中间立柱（栅栏 4/16 见方、墙 8/16 见方），6 个面。
        LodVoxelMesher.Mesh fence = LodVoxelMesher.mesh(
            new Builder().putShape(5, 64, 5, 0x606060, "minecraft:oak_fence",
                LodVoxelMesher.SHAPE_FENCE).build(),
            0, 0, 0, 0, 0);
        assertEquals(6, fence.faces(), "孤立栅栏只该有立柱的 6 个面");

        LodVoxelMesher.Mesh wall = LodVoxelMesher.mesh(
            new Builder().putShape(5, 64, 5, 0x808080, "minecraft:cobblestone_wall",
                LodVoxelMesher.SHAPE_WALL).build(),
            0, 0, 0, 0, 0);
        assertEquals(6, wall.faces(), "孤立的墙只该有立柱的 6 个面");
    }

    @Test
    void connectedFenceAddsRails() {
        // 栅栏东侧接一块石头 → 发两根横杆（每根 4 个可见面，内端面被立柱盖掉、
        // 外端面被实心邻居挡住），加上石头自己的 6 面。
        LodVoxelMesher.Mesh mesh = LodVoxelMesher.mesh(
            new Builder()
                .putShape(5, 64, 5, 0x606060, "minecraft:oak_fence",
                    LodVoxelMesher.SHAPE_FENCE)
                .put(6, 64, 5, 0x808080, "minecraft:stone")
                .build(),
            0, 0, 0, 0, 0);
        // 立柱 6 面里，朝东那面被两根横杆裁成 3 条 → 5 + 3 = 8 面；
        // 每根横杆：内端面被立柱盖掉、外端面被实心邻居挡住 → 4 面，两根 8 面；
        // 再加上石头自己的 6 面。合计 22。
        assertEquals(22, mesh.faces(), "栅栏连接后应多出两根横杆的面");
    }

    /** 某个水平面上第一张面的顶点颜色（打包 r|g<<8|b<<16|a<<24）。 */
    private static int colorOnPlane(LodVoxelMesher.Mesh mesh, float planeY) {
        ByteBuffer buffer = ByteBuffer.wrap(mesh.vertices()).order(ByteOrder.LITTLE_ENDIAN);
        for (int face = 0; face < mesh.faces(); face++) {
            boolean flat = true;
            for (int corner = 0; corner < 4; corner++) {
                int offset = (face * 4 + corner) * LodVoxelMesher.VERTEX_STRIDE;
                if (Math.abs(buffer.getFloat(offset + 4) - planeY) > 1.0e-4f) {
                    flat = false;
                    break;
                }
            }
            if (flat) {
                return buffer.getInt(face * 4 * LodVoxelMesher.VERTEX_STRIDE + 12);
            }
        }
        return 0;
    }

    @Test
    void overhangDarkensSkyLight() {
        // 露天平台：顶面保持原色。
        LodVoxelMesher.Mesh open = LodVoxelMesher.mesh(
            new Builder()
                .put(5, 64, 5, 0xFFFFFF).put(6, 64, 5, 0xFFFFFF).put(7, 64, 5, 0xFFFFFF)
                .build(), 0, 0, 0, 0, 0);
        int openColor = colorOnPlane(open, 65.0f);
        assertEquals(0xFFFFFF, openColor & 0xFFFFFF, "露天顶面应保持原色");

        // 同样的地面，上方 3 格有屋顶 → 顶面被天空光遮蔽压暗。
        Builder covered = new Builder();
        for (int x = 5; x <= 7; x++) {
            covered.put(x, 64, 5, 0xFFFFFF);
            covered.put(x, 67, 5, 0xFFFFFF);
        }
        LodVoxelMesher.Mesh shaded = LodVoxelMesher.mesh(covered.build(), 0, 0, 0, 0, 0);
        int shadedColor = colorOnPlane(shaded, 65.0f);
        assertTrue((shadedColor & 0xFF) < 0xB0, "屋檐下的地面必须被压暗");
    }

    @Test
    void emissiveBlockIsMarkedSelfLit() {
        LodVoxelMesher.Mesh mesh = LodVoxelMesher.mesh(
            new Builder().put(5, 64, 5, 0xFFD966, "minecraft:glowstone").build(),
            0, 0, 0, 0, 0);
        ByteBuffer buffer = ByteBuffer.wrap(mesh.vertices()).order(ByteOrder.LITTLE_ENDIAN);
        for (int face = 0; face < mesh.faces(); face++) {
            for (int corner = 0; corner < 4; corner++) {
                int offset = (face * 4 + corner) * LodVoxelMesher.VERTEX_STRIDE;
                int packed = buffer.getInt(offset + 12);
                assertEquals(LodVoxelMesher.EMISSIVE_ALPHA, (packed >>> 24) & 0xFF,
                    "萤石必须标记为自发光");
            }
        }
    }

    @Test
    void doorTrapdoorAndGateEmitThinPanels() {
        // 朝北关着的门：一整片 3/16 厚的门板，6 个面，且所有顶点都贴在 z 边缘。
        LodVoxelMesher.Mesh door = LodVoxelMesher.mesh(
            new Builder().putShape(5, 64, 5, 0x7A5A3A, "minecraft:oak_door",
                LodVoxelMesher.doorShape(0, false)).build(),
            0, 0, 0, 0, 0);
        assertEquals(6, door.faces(), "关着的门应该是一整片 6 个面");
        assertTrue(maxZ(door) <= 0.19f, "门板厚度必须是 3/16");

        // 下半格关着的活板门：3/16 厚的水平板。
        LodVoxelMesher.Mesh trapdoor = LodVoxelMesher.mesh(
            new Builder().putShape(5, 64, 5, 0x7A5A3A, "minecraft:oak_trapdoor",
                LodVoxelMesher.trapdoorShape(false, false, 0)).build(),
            0, 0, 0, 0, 0);
        assertEquals(6, trapdoor.faces(), "关着的活板门应该是一整片 6 个面");
        assertTrue(maxY(trapdoor) <= 0.19f, "活板门板厚度必须是 3/16");

        // 栅栏门：两端立柱 + 两根横杆，面数明显多于整格。
        LodVoxelMesher.Mesh gate = LodVoxelMesher.mesh(
            new Builder().putShape(5, 64, 5, 0x9A7A4A, "minecraft:oak_fence_gate",
                LodVoxelMesher.gateShape(0, false)).build(),
            0, 0, 0, 0, 0);
        assertTrue(gate.faces() > 6, "栅栏门应该有立柱和横杆，不止 6 个面");
    }

    /** 网格里最大的 y（相对原点）——用来验证薄片厚度。 */
    private static float maxY(LodVoxelMesher.Mesh mesh) {
        ByteBuffer buffer = ByteBuffer.wrap(mesh.vertices()).order(ByteOrder.LITTLE_ENDIAN);
        float max = Float.NEGATIVE_INFINITY;
        for (int i = 0; i < mesh.faces() * 4; i++) {
            max = Math.max(max, buffer.getFloat(i * LodVoxelMesher.VERTEX_STRIDE + 4));
        }
        return max - 64.0f;
    }

    /** 网格里最大的 z（相对方块坐标 5）。 */
    private static float maxZ(LodVoxelMesher.Mesh mesh) {
        ByteBuffer buffer = ByteBuffer.wrap(mesh.vertices()).order(ByteOrder.LITTLE_ENDIAN);
        float max = Float.NEGATIVE_INFINITY;
        for (int i = 0; i < mesh.faces() * 4; i++) {
            max = Math.max(max, buffer.getFloat(i * LodVoxelMesher.VERTEX_STRIDE + 8));
        }
        return max - 5.0f;
    }

    @Test
    void singleBlockEmitsSixFaces() {
        LodVoxelMesher.Mesh mesh = LodVoxelMesher.mesh(
            new Builder().put(5, 64, 5, 0x808080).build(), 0, 0, 0, 0, 0);
        assertEquals(6, mesh.faces(), "一个孤立方块应该有 6 个面");
        assertEquals(24, mesh.vertices().length / LodVoxelMesher.VERTEX_STRIDE);
        // 剔除用的 AABB 必须贴着真实几何，而不是整个建造高度（0..320）。
        // 以前这里是 384 格高的柱子，遮挡剔除永远剔不掉东西。
        assertEquals(64.0f, mesh.minY(), 1e-4f, "minY 必须是真实几何的世界 Y 下界");
        assertEquals(65.0f, mesh.maxY(), 1e-4f, "maxY 必须是真实几何的世界 Y 上界");
    }

    @Test
    void solidCubeCullsInteriorFaces() {
        Builder builder = new Builder();
        for (int y = 64; y < 66; y++) {
            for (int z = 5; z < 7; z++) {
                for (int x = 5; x < 7; x++) {
                    builder.put(x, y, z, 0x808080);
                }
            }
        }
        LodVoxelMesher.Mesh mesh = LodVoxelMesher.mesh(builder.build(), 0, 0, 0, 0, 0);
        // 2×2×2 实心：内部的 12 个面必须被剔除；外壳每个方向贪心合并成 1 片
        assertEquals(6, mesh.faces(), "实心立方体只该有外壳，且每面合并成 1 片");
        assertEquals(24, mesh.vertices().length / LodVoxelMesher.VERTEX_STRIDE);
    }

    @Test
    void hollowHouseKeepsRoofAirAndGround() {
        // 地面 5×5 @ y=63
        // 墙   y=64..65，只有外圈（中间 3×3 是空气）
        // 屋顶 5×5 @ y=66
        Builder builder = new Builder();
        for (int z = 5; z < 10; z++) {
            for (int x = 5; x < 10; x++) {
                builder.put(x, 63, z, 0x7A5A3A);          // 地面
                builder.put(x, 66, z, 0xB03A2E);          // 屋顶
            }
        }
        for (int y = 64; y < 66; y++) {
            for (int z = 5; z < 10; z++) {
                for (int x = 5; x < 10; x++) {
                    boolean ring = x == 5 || x == 9 || z == 5 || z == 9;
                    if (ring) {
                        builder.put(x, y, z, 0xD8C8A8);   // 墙
                    }
                }
            }
        }
        LodVoxelMesher.Mesh mesh = LodVoxelMesher.mesh(builder.build(), 0, 0, 0, 0, 0);

        // 屋顶顶面 5×5 同材质，贪心合并成 1 片
        assertEquals(1, facesOnPlane(mesh, 67.0f), "屋顶顶面应合并成 1 片");
        // 屋顶底面只出现在中间 3×3 的架空处 —— 高度场做不到这一点
        assertEquals(1, facesOnPlane(mesh, 66.0f), "屋顶底面（架空处）应合并成 1 片");
        // 地面顶面同样只在中间 3×3 露出来
        assertEquals(1, facesOnPlane(mesh, 64.0f), "地面顶面（墙内）应合并成 1 片");
        // 地面底面
        assertEquals(1, facesOnPlane(mesh, 63.0f), "地面底面应合并成 1 片");
        // 两层墙之间不该出现任何水平面
        assertEquals(0, facesOnPlane(mesh, 65.0f), "两层墙之间不该有水平面");
        // 总面数：地面 6 + 墙 8 + 屋顶 6 = 20
        assertEquals(20, mesh.faces(), "小房子总面数");
    }

    @Test
    void waterIsMarkedInAlpha() {
        int water = LodRegionCache.FLAG_WATER | 0x3F76E4;
        LodVoxelMesher.Mesh mesh = LodVoxelMesher.mesh(
            new Builder().put(5, 64, 5, water).build(), 0, 0, 0, 0, 0);
        // 水现在单独成一层：只发一个水面顶面，走透明段（alpha=0 是水体标记）。
        assertEquals(1, mesh.faces(), "单个水方块只应该有一个水面顶面");
        assertEquals(0, mesh.opaqueFaces(), "水不应进不透明段（要半透明看到海床）");
        assertEquals(0, alphaOfFirstVertex(mesh), "水体顶点的 alpha 标记应为 0");
    }

    @Test
    void sunkenFloorUnderThinObjectIsNotPruned() {
        // 城市里常见：一块比四周低的地面（街道/天井/高架旁），中心柱子上方还有
        // 树/路灯/桥面。旧剪枝只看「四邻最高点高出 16 格」，会把这块地面的顶面
        // 整片剪掉，从高处看就是一块透到天空的虚空洞。正上方是空气的格子不能被剪。
        Builder builder = new Builder();
        // 只在正中心放一块低处地面，避免四周地面的顶面干扰断言。
        builder.put(2, 63, 2, 0x808080);
        // 四邻各立一根 80 格高的柱子，让 minTop = 80，满足「高出 16 格」的旧条件。
        builder.put(1, 80, 2, 0x808080);
        builder.put(3, 80, 2, 0x808080);
        builder.put(2, 80, 1, 0x808080);
        builder.put(2, 80, 3, 0x808080);
        // 中心地面上方 90 格还有一根细柱（树/路灯），把 ownTop 抬到 90。
        builder.put(2, 90, 2, 0x808080);

        LodVoxelMesher.Mesh mesh = LodVoxelMesher.mesh(builder.build(), 0, 0, 0, 0, 0);
        assertTrue(facesOnPlane(mesh, 64.0f) >= 1,
            "低处地面正上方是空气，顶面不能被剪掉，否则会透到天空");
    }

    @Test
    void waterSurfaceRendersOverMeshedSeabed() {
        int water = LodRegionCache.FLAG_WATER | 0x3F76E4;
        Builder builder = new Builder();
        for (int z = 0; z < 4; z++) {
            for (int x = 0; x < 4; x++) {
                builder.put(x, 63, z, 0x808080); // 海床
                builder.put(x, 64, z, water);    // 水
            }
        }
        LodVoxelMesher.Mesh mesh = LodVoxelMesher.mesh(builder.build(), 0, 0, 0, 0, 0);
        assertTrue(mesh.opaqueFaces() >= 1, "海床必须进网格，否则半透明水面会透到天空");
        assertTrue(mesh.faces() > mesh.opaqueFaces(), "水面应单独走透明段");
    }

    @Test
    void waterSurfaceIsEmittedUnderOverhang() {
        // 看台/码头/桥这种悬空结构：最高实心方块在 y=100，水面在 y=64（间隔 36 格，
        // 超过旧的 16 格扫描深度）。旧实现扫到第一块实心后 16 格就停，水面永远
        // 找不到，结构下方直接透出天空，看起来像一块虚空洞。
        int water = LodRegionCache.FLAG_WATER | 0x3F76E4;
        Builder builder = new Builder();
        for (int z = 0; z < 4; z++) {
            for (int x = 0; x < 4; x++) {
                builder.put(x, 100, z, 0x808080); // 悬空结构
                builder.put(x, 64, z, water);     // 结构下方的水
                builder.put(x, 63, z, 0x808080);  // 海床
            }
        }
        LodVoxelMesher.Mesh mesh = LodVoxelMesher.mesh(builder.build(), 0, 0, 0, 0, 0);
        assertTrue(mesh.opaqueFaces() >= 1, "结构要进网格");
        assertTrue(mesh.waterFaces() >= 1, "悬空结构下方必须补出水面，否则能直接看到天空");
        assertTrue(facesOnPlane(mesh, 65.0f) >= 1, "水面应画在水方块顶面 y=65");
    }

    @Test
    void undergroundWaterIsNotEmittedAsSurface() {
        // 地下含水层上方是实心方块，不能当成水面在洞里铺一层蓝面。
        int water = LodRegionCache.FLAG_WATER | 0x3F76E4;
        Builder builder = new Builder();
        for (int z = 0; z < 4; z++) {
            for (int x = 0; x < 4; x++) {
                builder.put(x, 70, z, 0x808080); // 地表
                builder.put(x, 65, z, 0x808080); // 含水层上方的实心顶
                builder.put(x, 64, z, water);    // 被石头包住的水
                builder.put(x, 63, z, 0x808080);
            }
        }
        LodVoxelMesher.Mesh mesh = LodVoxelMesher.mesh(builder.build(), 0, 0, 0, 0, 0);
        assertEquals(0, mesh.glassFaces(), "地下含水层不应被当成水面发出来");
    }

    @Test
    void greedyMergesFlatSurfaceIntoOneQuad() {
        // 16×16 同材质平板：顶/底各 1 片，外加四条边界侧壁（填 LOD 档位接缝），
        // 所以是 6 片。等高相邻区块的那面墙埋在实心体内部，看不见。
        Builder builder = new Builder();
        for (int z = 0; z < 16; z++) {
            for (int x = 0; x < 16; x++) {
                builder.put(x, 64, z, 0x808080);
            }
        }
        LodVoxelMesher.Mesh mesh = LodVoxelMesher.mesh(builder.build(), 0, 0, 0, 0, 0);
        assertEquals(6, mesh.faces(), "16×16 平板：顶/底 + 四条边界侧壁");

        // UV 必须跨 16 个方块；若合并后仍写 0..1，大面会被拉成一块纯色。
        ByteBuffer buffer = ByteBuffer.wrap(mesh.vertices()).order(ByteOrder.LITTLE_ENDIAN);
        float maxU = 0.0f;
        float maxV = 0.0f;
        for (int v = 0; v < mesh.faces() * 4; v++) {
            int offset = v * LodVoxelMesher.VERTEX_STRIDE;
            maxU = Math.max(maxU, unormUv(buffer, offset + 16));
            maxV = Math.max(maxV, unormUv(buffer, offset + 18));
        }
        assertEquals(16.0f, maxU, 1.0e-3f);
        assertEquals(16.0f, maxV, 1.0e-3f);
    }

    @Test
    void downsampledQuadKeepsOneTexturePerLodCell() {
        // 16×16 平板按 2 方块降采样 → 8×8 个 LOD 格。UV 必须跨 8 格（每格一张贴图），
        // 而不是 16 个方块。按方块重复会让远处每个方块都缩成亚像素，mip 平均后糊成纯色；
        // voxy 的 quad_util.glsl 也是按 LOD 格计 UV（quadSizeAddin = quadSize）。
        Builder builder = new Builder();
        for (int z = 0; z < 16; z++) {
            for (int x = 0; x < 16; x++) {
                builder.put(x, 64, z, 0x808080);
            }
        }
        LodVoxelMesher.Mesh mesh = LodVoxelMesher.mesh(builder.build(), 0, 0, 0, 0, 1);
        assertEquals(6, mesh.faces(), "16×16 平板降采样：顶/底 + 四条边界侧壁");

        ByteBuffer buffer = ByteBuffer.wrap(mesh.vertices()).order(ByteOrder.LITTLE_ENDIAN);
        float maxU = 0.0f;
        float maxV = 0.0f;
        for (int v = 0; v < mesh.faces() * 4; v++) {
            int offset = v * LodVoxelMesher.VERTEX_STRIDE;
            maxU = Math.max(maxU, unormUv(buffer, offset + 16));
            maxV = Math.max(maxV, unormUv(buffer, offset + 18));
        }
        assertEquals(8.0f, maxU, 1.0e-3f, "UV 应按 8 个 LOD 格重复，而不是 16 个方块");
        assertEquals(8.0f, maxV, 1.0e-3f, "UV 应按 8 个 LOD 格重复，而不是 16 个方块");
    }

    @Test
    void downsamplingCoarsensGridAndKeepsSurface() {
        // 4×4×4 实心块，按 2 方块降采样后变成 2×2×2 格；贪心合并后两者都是 6 片。
        Builder builder = new Builder();
        for (int y = 64; y < 68; y++) {
            for (int z = 5; z < 9; z++) {
                for (int x = 5; x < 9; x++) {
                    builder.put(x, y, z, 0x808080);
                }
            }
        }
        LodVoxelMesher.Mesh full = LodVoxelMesher.mesh(builder.build(), 0, 0, 0, 0, 0);
        LodVoxelMesher.Mesh half = LodVoxelMesher.mesh(builder.build(), 0, 0, 0, 0, 1);
        assertEquals(6, full.faces(), "全精度 4×4×4 实心：每面 1 片");
        assertEquals(6, half.faces(), "2 方块降采样后：每面仍是 1 片");
        // 降采样后的格宽是 2，顶点 x/z 必须落在偶数坐标上（5..9 会被扩成 4..10）。
        ByteBuffer buffer = ByteBuffer.wrap(half.vertices()).order(ByteOrder.LITTLE_ENDIAN);
        for (int v = 0; v < half.faces() * 4; v++) {
            int offset = v * LodVoxelMesher.VERTEX_STRIDE;
            assertEquals(0.0f, buffer.getFloat(offset) % 2.0f, 1.0e-4f);
            assertEquals(0.0f, buffer.getFloat(offset + 8) % 2.0f, 1.0e-4f);
        }
    }

    @Test
    void undergroundCaveFacesArePruned() {
        // 一整块 16×16×24 的实心地形：只有外表面。再在深处挖一个 4×4×4 的洞，
        // 洞壁在远景里永远看不到，面数必须和不挖洞时完全一样。
        Builder solid = new Builder();
        for (int y = 40; y <= 63; y++) {
            for (int z = 0; z < 16; z++) {
                for (int x = 0; x < 16; x++) {
                    solid.put(x, y, z, 0x808080);
                }
            }
        }
        Builder cave = new Builder();
        for (int y = 40; y <= 63; y++) {
            for (int z = 0; z < 16; z++) {
                for (int x = 0; x < 16; x++) {
                    boolean hole = x >= 6 && x < 10 && z >= 6 && z < 10 && y >= 40 && y < 44;
                    if (!hole) {
                        cave.put(x, y, z, 0x808080);
                    }
                }
            }
        }
        LodVoxelMesher.Mesh solidMesh = LodVoxelMesher.mesh(solid.build(), 0, 0, 0, 0, 0);
        LodVoxelMesher.Mesh caveMesh = LodVoxelMesher.mesh(cave.build(), 0, 0, 0, 0, 0);
        assertEquals(solidMesh.faces(), caveMesh.faces(), "地下洞穴的洞壁不该产生任何面");
    }
}
