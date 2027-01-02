package com.xgdt.dx12.dx12;

import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.renderpearl.api.textures.GpuTexture;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import com.xgdt.dx12.config.Dx12Config;
import com.xgdt.dx12.lod.LodCoverage;
import com.xgdt.dx12.lod.LodFogRange;
import com.xgdt.dx12.lod.LodInnerCoverage;
import com.xgdt.dx12.lod.LodRegionCache;
import com.xgdt.dx12.lod.LodRingQuality;
import com.xgdt.dx12.lod.LodVoxelCache;
import com.xgdt.dx12.lod.LodVoxelMesher;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.IntBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.lang.reflect.Method;
import net.fabricmc.api.EnvType;
import net.fabricmc.api.Environment;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.culling.Frustum;
import net.minecraft.client.renderer.state.GameRenderState;
import net.minecraft.client.renderer.state.LightmapRenderState;
import net.minecraft.client.renderer.state.level.CameraRenderState;
import net.minecraft.client.renderer.state.level.LevelRenderState;
import net.minecraft.client.renderer.state.level.SkyRenderState;
import net.minecraft.client.renderer.texture.TextureAtlas;
import net.minecraft.core.BlockPos;
import net.minecraft.data.AtlasIds;
import net.minecraft.tags.BlockTags;
import net.minecraft.util.Mth;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.material.MapColor;
import net.minecraft.world.phys.AABB;
import org.joml.Matrix4f;
import org.joml.Vector3fc;
import org.joml.Vector4f;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 远视距 LOD：用一张连续的、格宽随距离逐级放大的高度场网格把原版视距之外的地形补出来。
 *
 * <p>几何不是「每格一个独立平面」，而是一张<b>共享顶点</b>的规则网格：
 * 坐标轴以相机为中心，每一级把格宽翻倍、走若干格再翻倍，于是近处密（8 方块以下）、
 * 远处疏（上千方块），中间没有任何环形拼接缝，也不会出现「一格一堵假墙」。
 *
 * <p>每个顶点的 y 取自真实高度图（已加载区块用 {@link Heightmap.Types#WORLD_SURFACE}，
 * 之外用 {@link LodRegionCache} 后台读存档 region 文件），颜色取该列表层方块的
 * {@link MapColor}，再按局部坡度做一次方向光明暗烘焙进顶点色，远景因此有起伏与体积感，
 * 而不是整片纯色。
 *
 * <p>深度沿用本帧世界深度（反向 Z，{@code GREATER_THAN_OR_EQUAL} + LOAD），原版地形
 * 天然遮住 LOD；LOD 自身也写深度，因此后接的 DLSS 深度捕获与光影链都能看到它。
 *
 * <p>投影矩阵按原版公式重建（相同 fov/aspect/近平面、更远的远平面），只改深度映射，
 * 屏幕空间位置与原版地形严格一致，接缝不会错位。
 */
@Environment(EnvType.CLIENT)
public final class Dx12LodRenderer {
    private static final Logger LOGGER = LoggerFactory.getLogger("gl4dx12-lod");

    private static final Dx12LodRenderer INSTANCE = new Dx12LodRenderer();

    /** 顶点步长：position(float3, 12B) + color(RGBA8, 4B)。 */
    private static final int VERTEX_STRIDE = 16;
    /** 体素顶点步长：position(12B) + color(4B) + LOD 格空间 uv(8B) + 图集矩形 4×UNORM16(8B) = 32B。 */
    private static final int VOXEL_VERTEX_STRIDE = 28;
    /** R16G16_UNORM：uv 以 1/64 格为单位，着色器里乘回 64。 */
    private static final int FORMAT_UV16 = 10;
    /** 顶点格式 ordinal：46 = RGB32_FLOAT，6 = RGBA8_UNORM，45 = R32G32_FLOAT，14 = RGBA16_UNORM。 */
    private static final int FORMAT_POSITION = 46;
    private static final int FORMAT_COLOR = 6;
    private static final int FORMAT_UV = 45;
    private static final int FORMAT_RECT = 14;

    /** native 侧 kBufferUsageUav：DEFAULT 堆 + ALLOW_UNORDERED_ACCESS，compute 可写。 */
    private static final int BUFFER_USAGE_UAV = 1024;
    /** compute 线程组大小，必须与 HLSL 的 {@code [numthreads]} 一致。 */
    private static final int COMPUTE_GROUP_SIZE = 64;
    /** 建网根常量个数：N / 顶点容量 / 海平面 / 雪线 / Pass / 内圈半径 / 相机相对网格中心 x,z。 */
    private static final int COMPUTE_CONST_COUNT = 13;
    /** 角点输入布局：int height + int rgb。 */
    private static final int CORNER_STRIDE = 8;
    /**
     * quad 模式的顶点缓冲硬上限（顶点数，约 101 MB）。
     *
     * <p>每格 8 个顶点（压平顶面 4 个 + 两条竖直墙各补 2 个），必须有上限兜底：
     * 超过时 compute 会丢弃后续格子，而不是把缓冲写爆。
     *
     * <p>坐标轴环数由这个上限反推（见 {@link #AXIS_RINGS}），所以网格规模恒定为
     * 上限能装下的最大值：{@code (2*441)² = 777,924} 格 × 8 = 6,223,392 顶点，
     * 留约 1.2% 余量给等比段的取整误差。
     */
    private static final int MAX_QUAD_VERTS = 6_300_000;

    /**
     * uniform 槽位大小（CBV 偏移需 256 对齐）与环大小。
     *
     * <p>一帧最多写两次：高度场一次、体素一次。命令列表三帧在飞，所以环必须至少
     * 是 {@code 3 帧 × 2 次 = 6} 个槽位。以前按「3 帧」只开 3 个槽位，第二帧的
     * 高度场 uniform 就会覆盖第一帧的体素 uniform（两者 CameraPos 的参考中心不同），
     * GPU 晚一帧执行时整片体素地形会瞬移到错误位置 —— 表现就是全屏闪烁。
     * 留到 8 个槽位，给后续新增的 uniform 写入留余量。
     */
    private static final int UNIFORM_SLOT = 256;
    // 每帧最多写 5 条（高度场 + 近圈不透明 + 远景不透明 + 近圈玻璃 + 远景玻璃），
    // 再乘上 DLSS 帧生成/异步渲染可能的 4~6 帧在飞：32 个槽位留足余量，
    // 避免 CPU 覆盖 GPU 还没读的矩阵（那会让整片地形瞬移/闪烁）。
    private static final int UNIFORM_RING = 32;
    /**
     * 实际写入字节数：float4x4 + CameraPos + FogParams + FogColor + LightTint + Params
     * + PbrParams（PBR 高光参数）。
     */
    private static final int UNIFORM_DATA_BYTES = 160;

    /** 几何环：与命令列表的帧在飞数一致，避免覆写 GPU 仍在读取的顶点缓冲。 */
    private static final int GEOMETRY_SLOTS = 3;

    /**
     * 高度场总开关。现在体素超块已经铺满到 geomRadius（2048），高度场只在
     * 缺失区块时兜底；但它在斜视角/街景里会被当成一整片“天花板”飞到头顶，
     * 按用户要求彻底关闭（最外圈不再用高度场，交给雾和体素边界）。
     */
    private static final boolean HEIGHTFIELD_ENABLED = false;

    /** 最远 LOD 半径（方块）。同时是 lod_distance 滑块的最大值对应的半径。 */
    private static final int MAX_RADIUS_BLOCKS = 16384;
    /**
     * 无位移时的兜底重建冷却（毫秒）。
     *
     * <p>以前这里按「帧」计时（{@code framesSinceBuild > 20}），但进世界/读图时渲染线程
     * 会被加载卡住，几十秒内根本跑不满 20 帧；第一次建网必然全是未知（区块还没读盘），
     * 之后就一直不再重建，几何永久冻结成一片空洞 —— 日志里整局只有一条
     * {@code 已采样=0} 的建网记录就是这么来的。改成按墙上时间冷却，低帧率/卡顿下也能
     * 保证数据补上后一定重采样。
     */
    private static final long REBUILD_COOLDOWN_MS = 250L;
    /**
     * 高度场仍有角点采不到（未生成区块 / 临时读失败）且后台已空闲时，最多每隔
     * 这么久重试一次。missing 的 TTL 是 15 秒，30 秒足够覆盖一轮「当时没落盘、
     * 现在已经写进 region」的区块，又不会把重建线程一直压在重复 IO 上。
     */
    private static final long HEIGHTFIELD_RETRY_NS = 30_000_000_000L;

    /**
     * 近景补洞/重试判据的参考半径（方块）。
     *
     * <p>以前这个值同时是远景雾的终点；现在开启 LOD 后雾已禁用（见 {@code execute}
     * 里的 {@code fogStart/fogEnd}），它只用来决定「哪些未采样角点算作可见洞、
     * 值得每 30 秒重试」。高度场几何本身铺到
     * {@link #LOD_GEOMETRY_RADIUS_BLOCKS}。
     */
    private static final float LOD_FOG_FAR_BLOCKS = 720.0f;
    /**
     * 高度场几何的实际铺开半径（方块）。
     *
     * <p>开启 LOD 后不再用雾遮挡远景（用户要求能看到远处），高度场要铺到视觉可见的
     * 尽头，否则去掉雾后会在地平线处露出一条硬边。坐标轴的环数是固定的
     * （{@link #AXIS_RINGS}），扩大半径不会增加角点数量，只是远处的格子更宽、张角
     * 基本不变。这里取 2048 而不是 4096：高度场每个角点都要读一条地表列，2048 半径
     * 内涉及的区块约 6.5 万，刚好在 {@link LodRegionCache} 的列缓存容量内；再大就会
     * 把列缓存冲刷掉，进入「读盘 → 重建 → 再读盘」的死循环（日志里列版本涨到几百万、
     * 高度场每 5 秒重建成彩虹色就是这个原因）。体素 LOD 仍只铺
     * {@link #VOXEL_RADIUS_BLOCKS}，外面由高度场接上。
     */
    private static final float LOD_GEOMETRY_RADIUS_BLOCKS = 2048.0f;

    /** 采样失败：高 32 位是 {@link Integer#MIN_VALUE}。 */
    private static final long UNKNOWN_SAMPLE = (long) Integer.MIN_VALUE << 32;
    private static final int UNKNOWN_HEIGHT = Integer.MIN_VALUE;
    /** 颜色未知时的兜底灰。 */
    private static final int FALLBACK_COLOR = 0x8A8A8A;

    /**
     * 远景降噪：格宽超过 {@link #SMOOTH_START} 方块后，把角点高度往邻域均值拉，
     * 混合比例随格宽线性增长到 {@link #SMOOTH_MAX}。
     *
     * <p>以前阈值是 64 方块，而坐标轴退化后整张网格的格宽只有 1~2 方块，这个分支
     * 从来没生效过，远景山体就是一片刀片尖刺。现在格宽从 1 长到 20，阈值收到 6，
     * 300 方块以外开始只保留宏观山形（与「Voxy 远景只剩山形」一致），近处仍不动。
     */
    private static final float SMOOTH_START = 6.0f;
    private static final float SMOOTH_SPAN = 24.0f;
    private static final float SMOOTH_MAX = 0.6f;
    /** 平滑后仍允许偏离邻域均值的幅度：{@code max(MIN, 格宽 * SCALE)}。 */
    private static final float SMOOTH_LIMIT_MIN = 6.0f;
    private static final float SMOOTH_LIMIT_SCALE = 0.5f;

    /** 孤立尖刺判据：比四周最高点还高出这么多格才算「孤立」，见 {@link #removeIsolatedSpikes}。 */
    private static final int PEAK_TOLERANCE = 3;

    /** 世界亮度下限：深夜远景仍能辨认，不会全黑。取值过小时整个远景会沉进雾色的蓝。 */
    private static final float MIN_BRIGHTNESS = 0.45f;
    /** 天空光颜色（夜里偏蓝）只做染色，不作为整体亮度系数。 */
    private static final float SKY_TINT_STRENGTH = 0.15f;

    /**
     * 原版视距圈之外、保持最小格宽的那一段长度（方块）。
     *
     * <p>这一段是玩家最先盯着的远景，也是 LOD 和原版地形的接缝，必须用最细的格宽
     * 才不露馅；再往外就交给等比放大的段。
     *
     * <p>体素 LOD 已经把原版视距外最近的三百多方块铺成真实方块面，细格段再铺
     * 128 方块只会整段落在体素覆盖矩形里、被剔除掉，白白占掉环数预算。取 64
     * 仍能罩住「体素没建好时」的近景接缝，把省下的环数全部让给等比段。
     */
    private static final int NEAR_DETAIL_BAND = 64;

    /**
     * 坐标轴单侧环数（固定值，不再由顶点上限反推）。
     *
     * <p>以前按 {@link #MAX_QUAD_VERTS} 反推出 625 环：高度场半径只有 828 方块，
     * 625 环意味着平均每环 1.3 方块 —— 整张远景退化成「1 方块分辨率的全分辨率
     * 高度场」。后果有三：
     * <ul>
     *   <li>任何陡坡在 compute 里都被算成「一格内落差好几格」的 slope，直接刷成灰；</li>
     *   <li>降噪（{@code cell < 64} 不处理）对全部格子失效，山体全是刀片状尖刺；</li>
     *   <li>顶点预算顶满（625 万顶点 / 300MB 三缓冲），每次重建要采样 156 万个角点，
     *       重建本身就把后台区块补齐的节奏拖死了。</li>
     * </ul>
     *
     * <p>后来固定成 192 环，近处 1 方块、最远处约 20 方块。体素圈把近景接走以后，
     * 192 环的问题变成「体素外缘 300~700 方块这一段还有 6~34 方块宽的大格」，
     * 正好是玩家一眼能看出粗糙的距离。现在改成 320 环 + 细格段 64：网格
     * 641×641（约 41 万顶点），体素外缘约 3 方块一格，雾终点 720 处约 5 方块，
     * 重建采样量只有 625 环方案的四分之一，仍然落在交互可接受的范围。
     */
    private static final int AXIS_RINGS = 320;

    /** 分层配色：陡坡露岩、水边显沙、高处积雪，避免整片纯绿/纯蓝。 */
    private static final float ROCK_SLOPE = 2.0f;
    private static final float ROCK_SPAN = 3.0f;
    private static final float ROCK_MAX = 0.35f;
    private static final int ROCK_COLOR = 0x8C8C8C;
    private static final int SAND_COLOR = 0xE2D6A8;
    private static final int SNOW_COLOR = 0xE8EEF4;
    /** 远景水体的配色：MapColor.WATER 的纯蓝铺满整片湖太假，换成偏灰的青蓝深水色。 */
    private static final int WATER_DEEP_COLOR = 0x2B5C86;
    /** 积雪起始高度（相对海平面）。 */
    private static final int SNOW_ABOVE_SEA = 75;

    private static final String UNIFORM_HEADER =
        "cbuffer LodUniforms : register(b0)\n"
        + "{\n"
        + "    float4x4 ViewProj;   // 世界(相机相关) -> clip\n"
        + "    float4 CameraPos;    // xyz = 相机世界坐标\n"
        + "    float4 FogParams;    // x = 雾起点, y = 雾终点, z = 世界亮度\n"
        + "    float4 FogColor;     // rgb = 雾色\n"
        + "    float4 LightTint;    // rgb = 天空光染色（夜里偏蓝）\n"
        + "    float4 Params;       // x = 海平面高度\n"
        + "    float4 PbrParams;    // x = 高光强度, y = 粗糙度, z = 金属度\n"
        + "};\n";

    private static final String VERTEX_SHADER =
        "struct VSInput\n"
        + "{\n"
        + "    float3 position : POSITION;\n"
        + "    float4 color    : COLOR;\n"
        + "};\n"
        + "struct VSOutput\n"
        + "{\n"
        + "    float4 position : SV_POSITION;\n"
        + "    float4 color    : COLOR;\n"
        + "    float3 world    : TEXCOORD0;\n"
        + "};\n"
        + "VSOutput main(VSInput input)\n"
        + "{\n"
        + "    VSOutput output;\n"
        + "    float3 relative = input.position - CameraPos.xyz;\n"
        + "    output.position = mul(ViewProj, float4(relative, 1.0));\n"
        + "    output.color = input.color;\n"
        + "    output.world = relative;\n"
        + "    return output;\n"
        + "}\n";

    private static final String PIXEL_SHADER =
        "struct VSOutput\n"
        + "{\n"
        + "    float4 position : SV_POSITION;\n"
        + "    float4 color    : COLOR;\n"
        + "    float3 world    : TEXCOORD0;\n"
        + "};\n"
        + "float hash21(float2 p)\n"
        + "{\n"
        + "    p = frac(p * float2(0.1031, 0.1030));\n"
        + "    p += dot(p, p.yx + 33.33);\n"
        + "    return frac((p.x + p.y) * p.x);\n"
        + "}\n"
        + "// 三维哈希：远景细节噪声必须用三维坐标，见下面 px 那段注释。\n"
        + "float hash31(float3 p)\n"
        + "{\n"
        + "    p = frac(p * 0.1031);\n"
        + "    p += dot(p, p.yzx + 33.33);\n"
        + "    return frac((p.x + p.y) * p.z);\n"
        + "}\n"
        + "float4 main(VSOutput input) : SV_TARGET\n"
        + "{\n"
        + "    // input.world 已经在顶点着色器里减掉了相机位置，就是相机相对坐标\n"
        + "    float3 rel = input.world;\n"
        + "    float3 world = rel + CameraPos.xyz;\n"
        + "    float dist = length(rel);\n"
        + "    float fog = saturate((dist - FogParams.x) / max(FogParams.y - FogParams.x, 1.0));\n"
        + "    float3 top = input.color.rgb;\n"
        + "\n"
        + "    // 面法线：屏幕空间导数重建。顶面把 y 取绝对值强制朝上（反向 Z 下叉积符号\n"
        + "    // 会随三角形绕序翻转，直接拿它算光会一亮一暗）；墙面只保留水平分量，并对\n"
        + "    // x/z 取绝对值，保证同一条墙的两半不会一明一暗。\n"
        + "    float3 face = cross(ddx(rel), ddy(rel));\n"
        + "    float faceLen = length(face);\n"
        + "    float3 normal = faceLen > 1e-8 ? face / faceLen : float3(0.0, 1.0, 0.0);\n"
        + "    if (abs(normal.y) < 0.5)\n"
        + "    {\n"
        + "        normal = float3(abs(normal.x), 0.0, abs(normal.z));\n"
        + "        normal = length(normal) > 1e-6 ? normalize(normal) : float3(0.0, 1.0, 0.0);\n"
        + "    }\n"
        + "    else\n"
        + "    {\n"
        + "        normal.y = abs(normal.y);\n"
        + "        normal = normalize(normal);\n"
        + "    }\n"
        + "\n"
        + "    // 顶面就是地表本色。以前还按「绿色占比」往泥土色拉一部分，结果每级台阶的\n"
        + "    // 边缘都刷成一条棕带，远景整片是竖条纹。草坡就该是草色，露岩交给坡度分层。\n"
        + "    float3 albedo = top;\n"
        + "    float3 rgb = albedo;\n"
        + "\n"
        + "    // 方块面明暗：原版是顶面 1.0、南北墙 0.8、东西墙 0.6。LOD 的墙全是竖直面，\n"
        + "    // 按法线主轴挑一个固定系数，否则竖直墙和顶面的亮度只差几个百分点，压平的\n"
        + "    // 顶面和侧壁会糊成一整片，完全看不出方块台阶。\n"
        + "    float vertical = 1.0 - saturate(abs(normal.y));\n"
        + "    float faceShade = 1.0 - vertical * (abs(normal.x) > abs(normal.z) ? 0.30 : 0.15);\n"
        + "    // 方向光：光源固定在西侧上方，顶面最亮、陡面暗，接近原版的方块面明暗\n"
        + "    float lambert = saturate(dot(normal, normalize(float3(0.42, 0.80, -0.42))) * 0.5 + 0.5);\n"
        + "    // 光照系数整体压在 1.0 以内：以前是 0.88+0.20*lambert（最高 1.08），\n"
        + "    // 再叠后面几层提亮，浅色地形（冰/雪/沙）会被推过 1.4 倍，整片钳成纯白。\n"
        + "    // 也不能压太狠：0.70+0.30 时墙面最低到 0.49，整片远景会沉成一面深灰墙。\n"
        + "    rgb *= (0.82 + 0.18 * lambert) * faceShade;\n"
        + "\n"
        + "    // 逐方块 / 逐 texel 的假细节：高度场只是兜底，近处由原生区块和体素 LOD\n"
        + "    // 接管，没必要在这里画高频噪点。以前按「方块尺寸」淡出，但噪点频率是\n"
        + "    // 1/16 方块——一像素已经跨几个 texel 时它还在全强度输出，整片远景就是\n"
        + "    // 一层闪动的灰色噪点地毯。现在按 texel 的屏幕尺寸淡出，并大幅降低幅度。\n"
        + "    float px = max(max(length(ddx(world.xz)), length(ddy(world.xz))), 0.02);\n"
        + "    float fine = saturate(1.0 - px * 4.0);\n"
        + "    float n1 = hash31(floor(world)) - 0.5;\n"
        + "    float n2 = hash31(floor(world * 0.25) + 19.0) - 0.5;\n"
        + "    float n3 = hash31(floor(world * 0.0625) + 71.0) - 0.5;\n"
        + "    rgb *= 1.0 + n1 * 0.04 * fine + n2 * 0.03 + n3 * 0.03;\n"
        + "    // 1/16 方块的 pseudo-texel：只在「一个 texel 还能占到接近一个像素」时保留，\n"
        + "    // 否则它就是在随机闪烁。阈值 px*12 ≈ 0.75 个 texel/像素。\n"
        + "    float detailFade = saturate(1.0 - px * 12.0);\n"
        + "    float2 texel = floor(world.xz * 16.0);\n"
        + "    float blockDetail = hash31(float3(texel, floor(world.y) + 17.0));\n"
        + "    rgb *= 1.0 + (blockDetail - 0.5) * 0.10 * detailFade;\n"
        + "\n"
        + "    // 大尺度色块抖动：只抖亮度、不往某个色相偏\n"
        + "    rgb *= 1.0 + (hash31(floor(world * 0.125) + 5.0) - 0.5) * 0.06;\n"
        + "\n"
        + "    // 高度明暗：高处略亮、低地略暗，远景才有体积而不是一张平色\n"
        + "    rgb *= 0.98 + saturate((world.y - Params.x) * 0.006) * 0.04;\n"
        + "\n"
        + "    // 顶点色 alpha = 0 是水体标记。水面是平的，不该跟着地表颗粒噪点抖，\n"
        + "    // 只用大尺度波光把水体本色提亮一点。墙面不会命中这里（alpha 由更高格决定，\n"
        + "    // 通常仍是 255），竖直水墙极少见。\n"
        + "    float water = 1.0 - saturate(input.color.a * 2.0);\n"
        + "    if (water > 0.01)\n"
        + "    {\n"
        + "        float ripple = hash31(floor(world * 0.0625) + 13.0) - 0.5;\n"
        + "        float ripple2 = hash31(floor(world * 0.015625) + 41.0) - 0.5;\n"
        + "        float3 surface = top * (1.02 + ripple * 0.10 + ripple2 * 0.12);\n"
        + "        rgb = lerp(rgb, surface, water);\n"
        + "    }\n"
        + "\n"
        + "    // ---- PBR 近似（高度场 / 体素两套像素着色器必须逐字一致）----\n"
        + "    // 场景只有一路固定方向光，用 Blinn-Phong 高光瓣 + Fresnel 环境项近似：\n"
        + "    //   PbrParams.x = 高光强度, y = 粗糙度（0 光滑 / 1 全粗糙）, z = 金属度\n"
        + "    float3 lightDir = normalize(float3(0.42, 0.80, -0.42));\n"
        + "    float3 viewDir = normalize(-rel);\n"
        + "    float3 halfDir = normalize(lightDir + viewDir);\n"
        + "    float rough = saturate(PbrParams.y);\n"
        + "    float waterHint = 1.0 - saturate(input.color.a * 2.0);\n"
        + "    // 水面永远是光滑镜面\n"
        + "    rough = lerp(rough, 0.05, waterHint);\n"
        + "    float shininess = 2.0 / max(rough * rough, 0.0025) - 2.0;\n"
        + "    // (n+8)/(8π)：让不同粗糙度下的高光总能量大致守恒\n"
        + "    float spec = saturate(pow(saturate(dot(normal, halfDir)), shininess)\n"
        + "        * (shininess + 8.0) * 0.0397887);\n"
        + "    float ndl = saturate(dot(normal, lightDir));\n"
        + "    float fresnel = pow(1.0 - saturate(dot(normal, viewDir)), 5.0);\n"
        + "    // 电介质高光偏白，金属高光带本体色\n"
        + "    float3 specTint = lerp(float3(1.0, 1.0, 1.0), albedo, saturate(PbrParams.z));\n"
        + "    rgb += specTint * spec * PbrParams.x * ndl * (1.0 - rough * 0.5);\n"
        + "    // 环境反射：用雾色/天空光近似，掠射角靠 Fresnel 增强\n"
        + "    float3 envColor = FogColor.rgb * FogParams.z + LightTint.rgb * 0.10;\n"
        + "    rgb += envColor * specTint * fresnel * PbrParams.x\n"
        + "        * (0.04 + saturate(PbrParams.z) * 0.5);\n"
        + "\n"
        + "    rgb *= FogParams.z * LightTint.rgb;\n"
        + "    // 浅色地形（冰/雪/沙）叠加光照后仍可能越过 1.0，钳一下避免整片钳成纯白\n"
        + "    rgb = saturate(rgb);\n"
        + "    return float4(lerp(rgb, FogColor.rgb, fog), 1.0);\n"
        + "}\n";

    /**
     * 体素 LOD 专用顶点着色器：多传「LOD 格空间 uv」与「图集矩形」（4×UNORM16）。
     *
     * <p>uv 是 LOD 格空间坐标（一格 = 1.0，一个 {@code 2^shift} 方块宽的 LOD 格就是 1），
     * 像素着色器 {@code frac} 回落到单个 LOD 格，再用矩形还原进图集里那一格——和 voxy
     * 的 {@code quadSizeAddin = quadSize} 一致：每个 LOD 格铺一张完整贴图，而不是每个
     * 方块铺一张。远处若按方块重复，16px 贴图会缩到亚像素并被 mip 平均成纯色。
     */
    private static final String VOXEL_VERTEX_SHADER =
        "struct VSInput\n"
        + "{\n"
        + "    float3 position : POSITION;\n"
        + "    float4 color    : COLOR;\n"
        + "    float2 uv       : TEXCOORD0;\n"
        + "    float4 rect     : TEXCOORD1;\n"
        + "};\n"
        + "struct VSOutput\n"
        + "{\n"
        + "    float4 position : SV_POSITION;\n"
        + "    float4 color    : COLOR;\n"
        + "    float3 world    : TEXCOORD0;\n"
        + "    float2 uv       : TEXCOORD1;\n"
        + "    float4 rect     : TEXCOORD2;\n"
        + "};\n"
        + "VSOutput main(VSInput input)\n"
        + "{\n"
        + "    VSOutput output;\n"
        + "    float3 relative = input.position - CameraPos.xyz;\n"
        + "    output.position = mul(ViewProj, float4(relative, 1.0));\n"
        + "    output.color = input.color;\n"
        + "    output.world = relative;\n"
        + "    // 顶点 uv 是 UNORM16 的 uv/64，这里还原成 LOD 格数。\n"
        + "    output.uv = input.uv * 64.0;\n"
        + "    output.rect = input.rect;\n"
        + "    return output;\n"
        + "}\n";

    /**
     * 体素 LOD 专用像素着色器：按 voxy 的做法采样方块纹理图集。
     *
     * <ul>
     *   <li>{@code frac(uv)} 把大面回落到单个 LOD 格，再乘图集矩形——每格都是完整一张贴图；</li>
     *   <li>{@code SampleGrad} 用格空间 uv 的屏幕导数选 mip（不用 bias），远处贴图不闪；</li>
     *   <li>alpha 裁剪用 mip0 精确采样；但只在 {@code lod &lt; 2} 时做，远景改为不透明，
     *       否则每像素随 mip0 的镂空抖动，树冠会变成雪花噪点；</li>
     *   <li>矩形全 0 表示没有 sprite（空气/未知方块），退回顶点色。</li>
     * </ul>
     */
    private static final String VOXEL_PIXEL_SHADER =
        "Texture2D BlockTex : register(t0);\n"
        + "SamplerState  BlockSampler : register(s0);\n"
        + "Texture2D<float> CoverageMask : register(t1);\n"
        + "SamplerState  MaskSampler : register(s1);\n"
        + "struct VSOutput\n"
        + "{\n"
        + "    float4 position : SV_POSITION;\n"
        + "    float4 color    : COLOR;\n"
        + "    float3 world    : TEXCOORD0;\n"
        + "    float2 uv       : TEXCOORD1;\n"
        + "    float4 rect     : TEXCOORD2;\n"
        + "};\n"
        + "float4 main(VSOutput input) : SV_TARGET\n"
        + "{\n"
        + "    // P0：原版覆盖遮罩。原版已经画过的像素直接丢弃 LOD，接缝就是原版轮廓。\n"
        + "    // 遮罩和主渲染目标同分辨率，SV_POSITION.xy 就是像素中心，直接换算成 uv。\n"
        + "    uint maskW, maskH;\n"
        + "    CoverageMask.GetDimensions(maskW, maskH);\n"
        + "    float2 maskUv = input.position.xy / float2(max(maskW, 1), max(maskH, 1));\n"
        + "    if (CoverageMask.SampleLevel(MaskSampler, maskUv, 0) < 0.5)\n"
        + "    {\n"
        + "        discard;\n"
        + "    }\n"
        + "    float3 rel = input.world;\n"
        + "    float dist = length(rel);\n"
        + "    float fog = saturate((dist - FogParams.x) / max(FogParams.y - FogParams.x, 1.0));\n"
        + "    float2 rectSize = input.rect.zw - input.rect.xy;\n"
        + "    bool hasTex = rectSize.x > 0.0 && rectSize.y > 0.0;\n"
        + "    uint atlasW, atlasH;\n"
        + "    BlockTex.GetDimensions(atlasW, atlasH);\n"
        + "    float2 atlasSize = float2(max(atlasW, 1), max(atlasH, 1));\n"
        + "    // LOD 格空间 uv → 格内 0..1。不能只把 frac 夹到 0.9999：线性缩小滤波\n"
        + "    // 下 0.9999 已经落进右侧相邻 texel（约 99% 权重），每一格的右/下边都会\n"
        + "    // 混进隔壁 sprite 的颜色，远景就是一层规律的彩色网格。\n"
        + "    // 这里把格内坐标夹到本 sprite 的 mip0 texel 中心范围（0.5..N-0.5），\n"
        + "    // 线性滤波永远不会采到矩形外；粗 mip 时这个范围同样落在 sprite 内部。\n"
        + "    float2 spriteTexels = max(rectSize * atlasSize, float2(0.0, 0.0));\n"
        + "    float2 local = clamp(frac(input.uv) * spriteTexels,\n"
        + "        float2(0.5, 0.5), max(spriteTexels - 0.5, float2(0.5, 0.5)));\n"
        + "    float2 atlasUv = input.rect.xy + local / atlasSize;\n"
        + "    float4 tex = float4(1.0, 1.0, 1.0, 1.0);\n"
        + "    float lod = 0.0;\n"
        + "    if (hasTex)\n"
        + "    {\n"
        + "        // 导数取自连续的格空间 uv（frac 会跳变），乘矩形宽高换算到图集空间\n"
        + "        float2 duvdx = ddx(input.uv) * rectSize;\n"
        + "        float2 duvdy = ddy(input.uv) * rectSize;\n"
        + "        // 体素图集由 LodMipAtlas 生成完整 mip 链（mip0..4）。\n"
        + "        // 和 Voxy 的 quads.frag 一样用 textureGrad/等价的 trilinear 采样：\n"
        + "        // 用较大的屏幕轴足迹选 mip，交给硬件在相邻 mip 之间线性过渡。\n"
        + "        float lenX = max(length(duvdx) * (float)atlasW, 1.0);\n"
        + "        float lenY = max(length(duvdy) * (float)atlasW, 1.0);\n"
        + "        // Voxy 的 quads.frag 用 textureGrad 让硬件按屏幕足迹选 mip。\n"
        + "        // 以前手动 SampleLevel 再减 1 档（故意偏清晰），远处地面/楼面在斜\n"
        + "        // 视角下会严重闪烁、出摩尔纹；这里去掉 bias，改用 SampleGrad。\n"
        + "        lod = clamp(log2(max(lenX, lenY)), 0.0, 4.0);\n"
        + "        tex = BlockTex.SampleGrad(BlockSampler, atlasUv, duvdx, duvdy);\n"
        + "    }\n"
        + "    // 调试探针（config/gl4dx12.properties 里加 lod_debug=1）：\n"
        + "    //   品红 = 该面没有 sprite 矩形（真的没贴图）；\n"
        + "    //   蓝→红 = 实际采样的 mip 层（0→4），用来确认「糊成纯色」是不是 mip。\n"
        + "    if (Params.w > 0.5)\n"
        + "    {\n"
        + "        if (!hasTex) { return float4(1.0, 0.0, 1.0, 1.0); }\n"
        + "        return float4(lod / 4.0, 0.05, 1.0 - lod / 4.0, 1.0);\n"
        + "    }\n"
        + "    // 有贴图时：贴图 × 该面的生物群系染色（顶点色 rgb 是染色值，白 = 不染色）。\n"
        + "    // 草方块顶面 / 草 / 树叶的 PNG 本身是灰白色，颜色全靠这一步乘回来，\n"
        + "    // 照搬 voxy 的 tintingFunction；没有 sprite 时才退回顶点色兜底。\n"
        + "    float3 albedo = hasTex ? tex.rgb * input.color.rgb : input.color.rgb;\n"
        + "    float3 rgb = albedo;\n"
        + "    // 面法线：同高度场着色器（屏幕空间导数重建）\n"
        + "    float3 face = cross(ddx(rel), ddy(rel));\n"
        + "    float faceLen = length(face);\n"
        + "    float3 normal = faceLen > 1e-8 ? face / faceLen : float3(0.0, 1.0, 0.0);\n"
        + "    if (abs(normal.y) < 0.5)\n"
        + "    {\n"
        + "        normal = float3(abs(normal.x), 0.0, abs(normal.z));\n"
        + "        normal = length(normal) > 1e-6 ? normalize(normal) : float3(0.0, 1.0, 0.0);\n"
        + "    }\n"
        + "    else\n"
        + "    {\n"
        + "        normal.y = abs(normal.y);\n"
        + "        normal = normalize(normal);\n"
        + "    }\n"
        + "    // 面明暗：顶面 1.0、东西墙 0.7、南北墙 0.85。必须和高度场那边完全一致，\n"
        + "    // 否则体素（<=256 方块）和高度场（>256）的接缝处会有一圈亮度跳变。\n"
        + "    float vertical = 1.0 - saturate(abs(normal.y));\n"
        + "    float faceShade = 1.0 - vertical * (abs(normal.x) > abs(normal.z) ? 0.30 : 0.15);\n"
        + "    float lambert = saturate(dot(normal, normalize(float3(0.42, 0.80, -0.42))) * 0.5 + 0.5);\n"
        + "    // 系数必须和高度场那边一模一样（0.82 + 0.18），否则体素圈外缘和高度场\n"
        + "    // 内缘会在接缝处出现一圈亮度跳变。\n"
        + "    rgb *= (0.82 + 0.18 * lambert) * faceShade;\n"
        + "    // ---- PBR 近似（高度场 / 体素两套像素着色器必须逐字一致）----\n"
        + "    // 场景只有一路固定方向光，用 Blinn-Phong 高光瓣 + Fresnel 环境项近似：\n"
        + "    //   PbrParams.x = 高光强度, y = 粗糙度（0 光滑 / 1 全粗糙）, z = 金属度\n"
        + "    float3 lightDir = normalize(float3(0.42, 0.80, -0.42));\n"
        + "    float3 viewDir = normalize(-rel);\n"
        + "    float3 halfDir = normalize(lightDir + viewDir);\n"
        + "    float rough = saturate(PbrParams.y);\n"
        + "    float waterHint = 1.0 - saturate(input.color.a * 2.0);\n"
        + "    // 水面永远是光滑镜面\n"
        + "    rough = lerp(rough, 0.05, waterHint);\n"
        + "    float shininess = 2.0 / max(rough * rough, 0.0025) - 2.0;\n"
        + "    // (n+8)/(8π)：让不同粗糙度下的高光总能量大致守恒\n"
        + "    float spec = saturate(pow(saturate(dot(normal, halfDir)), shininess)\n"
        + "        * (shininess + 8.0) * 0.0397887);\n"
        + "    float ndl = saturate(dot(normal, lightDir));\n"
        + "    float fresnel = pow(1.0 - saturate(dot(normal, viewDir)), 5.0);\n"
        + "    // 电介质高光偏白，金属高光带本体色\n"
        + "    float3 specTint = lerp(float3(1.0, 1.0, 1.0), albedo, saturate(PbrParams.z));\n"
        + "    rgb += specTint * spec * PbrParams.x * ndl * (1.0 - rough * 0.5);\n"
        + "    // 环境反射：用雾色/天空光近似，掠射角靠 Fresnel 增强\n"
        + "    float3 envColor = FogColor.rgb * FogParams.z + LightTint.rgb * 0.10;\n"
        + "    rgb += envColor * specTint * fresnel * PbrParams.x\n"
        + "        * (0.04 + saturate(PbrParams.z) * 0.5);\n"
        + "    // 天空光染色 + 世界亮度（白天白、夜里偏蓝，同 voxy lightmap）\n"
        + "    if (input.color.a > 0.70 && input.color.a < 0.85)\n"
        + "    {\n"
        + "        // 自发光方块（萤石/海晶灯/岩浆块/灯笼…）：贴图本身就是亮的，跳过世界\n"
        + "        // 亮度和天空遮蔽，只保留雾衰减。远景没有光照数据，这是夜空里唯一能\n"
        + "        // 让城市“亮起来”的一类方块。\n"
        + "        rgb = albedo * 1.15;\n"
        + "    }\n"
        + "    else\n"
        + "    {\n"
        + "        rgb *= FogParams.z * LightTint.rgb;\n"
        + "    }\n"
        + "    // 远景去饱和：Greenfield 这类地图的彩色方块在远端仍会形成彩虹条纹，\n"
        + "    // 按距离把饱和度收一点，远处看起来是自然地形而不是调色板。\n"
        + "    float farFade = saturate((dist - 900.0) / 1100.0);\n"
        + "    float luma = dot(rgb, float3(0.299, 0.587, 0.114));\n"
        + "    // Voxy 的远景保留本体色；这里只收 30%（以前 55% 会把远景压成灰糊）。\n"
        + "    rgb = lerp(rgb, float3(luma, luma, luma), farFade * 0.30);\n"
        + "    // 顶点 alpha 是材质标记：0=水体，0.5=玻璃/玻璃板，0.75=自发光，1=不透明。\n"
        + "    float marker = input.color.a;\n"
        + "    float water = 1.0 - saturate(marker * 2.0);\n"
        + "    bool isGlass = marker > 0.25 && marker < 0.75;\n"

        + "    float outAlpha = 1.0;\n"
        + "    if (isGlass)\n"
        + "    {\n"
        + "        // 用已经按屏幕足迹选好 mip 的 tex.a，而不是 mip0：\n"
        + "        // 普通玻璃 mip0 只有边框 alpha=1、中心 alpha=0，远景每像素在两者\n"
        + "        // 之间跳，旧的 discard 分支就是窗户“一会儿有一会儿没”的闪烁源。\n"
        + "        // 玻璃 mip 的 alpha 是该 sprite 的平均透明度（普通玻璃≈0.25、\n"
        + "        // 白色染色玻璃≈0.46），远处一整面窗户会稳定成一个半透明值。\n"
        + "        // Voxy 的 TRANSLUCENT 分支同样不做逐像素 cutout，只走混合。\n"
        + "        float glassAlpha = max(tex.a, 0.32);\n"
        + "        // 只给“清玻璃”加冷色；染色玻璃保留本体颜色，别把白玻璃染成蓝的。\n"
        + "        float clearGlass = saturate((0.45 - glassAlpha) * 7.5);\n"
        + "        float3 glassTint = float3(0.70, 0.80, 0.92)\n"
        + "            * (0.55 + 0.45 * FogParams.z) * LightTint.rgb;\n"
        + "        rgb = lerp(rgb, glassTint, 0.35 * clearGlass);\n"
        + "        rgb += envColor * fresnel * 0.20;\n"
        + "        outAlpha = saturate(glassAlpha) * (1.0 - fog * 0.20);\n"
        + "    }\n"
        + "    else if (water > 0.01)\n"
        + "    {\n"
        + "        // 水面半透明：海床现在进了普通网格，垂直/俯视时能透过水面看到海床，\n"
        + "        // 和原版水的观感一致。掠射角用菲涅尔把 alpha 推到接近不透明，\n"
        + "        // 避免远处整片海透到天空/星星、悬空结构下方露出天。\n"
        + "        float waterWorldY = input.world.y + CameraPos.y;\n"
        + "        bool below = CameraPos.y < waterWorldY - 0.01;\n"
        + "        rgb *= tex.a;\n"
        + "        // 贴图×染色后水体往往偏成深藏青；往海蓝方向提一点，接近 Voxy 的观感。\n"
        + "        float3 seaColor = float3(0.16, 0.34, 0.62)\n"
        + "            * (0.55 + 0.45 * FogParams.z) * LightTint.rgb;\n"
        + "        rgb = lerp(rgb, seaColor, water * 0.5);\n"
        + "        // 掠射角的天光反射压到 0.22：以前 0.55 会让远处海面整片变成天空色，\n"
        + "        // 看起来像“透到虚空/天空”的洞；压小后仍是蓝色水面，只是稍微提亮。\n"
        + "        float3 skyReflection = FogColor.rgb * (0.45 + 0.55 * FogParams.z);\n"
        + "        rgb = lerp(rgb, skyReflection, fresnel * 0.22);\n"
        + "        // 俯视（fresnel≈0）最多透出约 28% 海床；掠射（fresnel≈1）几乎不透明。\n"
        + "        // 水下抬头保留一点透明，避免像一块实心天花板。\n"
        + "        float waterAlpha = below ? 0.92 : lerp(0.72, 0.97, fresnel);\n"
        + "        outAlpha = waterAlpha;\n"
        + "    }\n"
        + "    else if (hasTex && lod < 2.0)\n"
        + "    {\n"
        + "        // 树叶/草等镂空方块：只在贴图仍然足够大（mip0~1）时逐像素裁剪。\n"
        + "        // 远处一格贴图已经缩到 2~4 像素，再按 mip0 的 alpha 决定每个像素\n"
        + "        // 留不留，等价于对同一片树冠做随机采样——相机一转，树冠/草丛就\n"
        + "        // 变成跳动的雪花噪点（截图远景森林的主因）。\n"
        + "        // mip>=2 时直接当不透明画：颜色来自带 alpha 权重的 mip 平均色，\n"
        + "        // 树冠稳定、不发黑；Voxy 远景的“实心树冠”也是这个观感。\n"
        + "        // （近处仍用 mip0 精确裁剪，树叶边缘不会糊成方块。）\n"
        + "        if (BlockTex.SampleLevel(BlockSampler, atlasUv, 0).a <= 0.1)\n"
        + "        {\n"
        + "            discard;\n"
        + "        }\n"
        + "    }\n"
        + "    // 浅色方块（雪/冰/石英）叠上光照后可能越过 1.0，钳一下避免整片糊成纯白\n"
        + "    rgb = saturate(rgb);\n"
        + "    return float4(lerp(rgb, FogColor.rgb, fog), outAlpha);\n"
        + "}\n";

    /**
     * 原版深度覆盖遮罩（Voxy 的 stencil 等价物）。
     *
     * <p>体素 LOD 与原版共用同一个深度缓冲，但两者是两套几何：接缝处深度几乎
     * 相等，{@code GREATER_EQUAL} 会让后画的 LOD 在原版像素上闪烁、盖住原版。
     * Voxy 先跑一遍 stencil（原版深度存在=0，天空=1），LOD 只在 stencil=1 的
     * 像素上绘制。本工程主深度是 {@code D32_FLOAT}、没有 stencil，于是改用一张
     * R8 覆盖遮罩：全屏 pass 采样原版深度，深度 &gt; 0 的像素写 0（原版已画），
     * 其余写 1（允许 LOD）。体素像素着色器按屏幕坐标采样遮罩，0 就 discard。
     * 这样接缝是逐像素精确的原版轮廓，不再需要把整片 LOD 后退 4 格。
     */
    private static final String COVERAGE_MASK_VS =
        "struct VSOutput\n"
        + "{\n"
        + "    float4 position : SV_POSITION;\n"
        + "    float2 uv : TEXCOORD0;\n"
        + "};\n"
        + "VSOutput main(uint vertexId : SV_VertexID)\n"
        + "{\n"
        + "    VSOutput output;\n"
        + "    float2 corner = float2((vertexId << 1) & 2, vertexId & 2);\n"
        + "    output.position = float4(corner * 2.0 - 1.0, 0.0, 1.0);\n"
        + "    output.uv = float2(corner.x, 1.0 - corner.y);\n"
        + "    return output;\n"
        + "}\n";

    private static final String COVERAGE_MASK_PS =
        "Texture2D<float> VanillaDepth : register(t0);\n"
        + "SamplerState DepthSampler : register(s0);\n"
        + "float main(float4 position : SV_POSITION, float2 uv : TEXCOORD0) : SV_TARGET\n"
        + "{\n"
        + "    // 反向 Z：天空/未绘制像素深度为 0，任何 >0 都是原版已经画过的几何。\n"
        + "    float depth = VanillaDepth.SampleLevel(DepthSampler, uv, 0).r;\n"
        + "    return depth > 0.0 ? 0.0 : 1.0;\n"
        + "}\n";

    /**
     * GPU 可见性剔除 + 绘制参数压实（对应 Voxy 的 {@code MDICSectionRenderer.buildDrawCalls}）。
     *
     * <p>以前每帧在渲染线程上遍历几万个区块 AABB、筛视锥、写间接参数；现在把这份
     * 工作搬到 compute：一个线程处理一个区块，视锥外的直接丢弃，可见的把
     * {@code DrawIndexed} 参数用 {@code InterlockedAdd} 压进连续槽位，并把条数写进
     * 计数缓冲。主线程只发一次 {@code ExecuteIndirect}，用 GPU 计数决定实际画多少，
     * 完全不回读。
     *
     * <p>常量布局（28 个 32 位）：
     * <ul>
     *   <li>0..15  {@code ViewProj}（和体素绘制完全同一份矩阵，只含旋转和投影，不含平移）；</li>
     *   <li>16..18 相机世界坐标 x/y/z；</li>
     *   <li>19     内圈半径（方块，{@code CameraPos.w}）；</li>
     *   <li>20     区块条目数（{@code Counts.x}）；</li>
     *   <li>21     模式：0 = 清计数，1 = 全部，2 = 内圈，3 = 近圈外圈，4 = 近圈外圈 + HZB，5 = 远景，6 = 远景 + HZB（{@code Counts.y}）；</li>
     *   <li>22     最大命令数 / 参数缓冲容量（{@code Counts.z}）；</li>
     *   <li>23     保留（{@code Counts.w}）；</li>
     *   <li>24..25 深度网格宽/高（{@code Hzb.xy}）；</li>
     *   <li>26..27 保留。</li>
     * </ul>
     *
     * <p><b>16..18 必须是相机坐标，不能传体素缓存锚点</b>：条目里的 AABB 是
     * 世界坐标，而 {@code ViewProj} 只含旋转、不含平移，所以顶点必须先减掉
     * <b>相机</b>坐标才是相机相对坐标。以前这里传的是缓存锚点（通常在世界原点），
     * 等价于把相机当成在原点做剔除 —— 玩家一离开原点，凡是
     * {@code dot(world, forward) <= 0} 的区块（也就是镜头这一侧、包含全部近处
     * 地形）都会被误判成在相机背后整片剔掉，画面就只剩远处半张地图。
     */
    private static final String VOXEL_CULL_SHADER =
        "cbuffer CullParams : register(b0)\n"
        + "{\n"
        + "    float4x4 ViewProj;\n"
        + "    float4   CameraPos;\n"
        + "    uint4    Counts;\n"
        + "    uint4    Hzb;\n"
        + "};\n"
        + "struct Entry\n"
        + "{\n"
        + "    float4 boxMin;\n"
        + "    float4 boxMax;\n"
        + "    uint4  meta;\n"
        + "};\n"
        + "StructuredBuffer<Entry> Entries : register(t0);\n"
        + "StructuredBuffer<float> DepthGrid : register(t1);\n"
        + "RWStructuredBuffer<uint> OpaqueArgs : register(u0);\n"
        + "RWStructuredBuffer<uint> GlassArgs  : register(u1);\n"
        + "RWStructuredBuffer<uint> FarOpaqueArgs : register(u2);\n"
        + "RWStructuredBuffer<uint> FarGlassArgs  : register(u3);\n"
        + "RWStructuredBuffer<uint> Counters      : register(u4);\n"
        + "[numthreads(64,1,1)]\n"
        + "void main(uint3 tid : SV_DispatchThreadID)\n"
        + "{\n"
        + "    // 模式 0：单线程清计数（Counts.w 是掩码：bit0 = 近圈对，bit1 = 远景对）。\n"
        + "    // 必须单独一次 dispatch，同一次 dispatch 里没有全局栅栏，清零和累加会竞态。\n"
        + "    // 远景剔除前只能清 bit1：近圈玻璃要留到第二个 pass 才画，清掉就没水了。\n"
        + "    if (Counts.y == 0)\n"
        + "    {\n"
        + "        if (tid.x == 0)\n"
        + "        {\n"
        + "            if ((Counts.w & 1u) != 0u)\n"
        + "            {\n"
        + "                Counters[0] = 0; Counters[1] = 0;\n"
        + "            }\n"
        + "            if ((Counts.w & 2u) != 0u)\n"
        + "            {\n"
        + "                Counters[2] = 0; Counters[3] = 0;\n"
        + "            }\n"
        + "            Counters[4] = 0;\n"
        + "        }\n"
        + "        return;\n"
        + "    }\n"
        + "    uint i = tid.x;\n"
        + "    if (i >= Counts.x) return;\n"
        + "    Entry e = Entries[i];\n"
        + "    // 近圈按 16 方块区块建网，远景按 64 方块超块建网；条目 AABB 两侧各\n"
        + "    // 外扩了 CULL_MARGIN=2，所以按 40 区分「玻璃走哪套参数缓冲」是安全的。\n"
        + "    float widthX = e.boxMax.x - e.boxMin.x;\n"
        + "    bool isFar = widthX > 40.0;\n"
        + "    // 模式：1 = 全部；2 = 内圈（≤R）；3/4 = 近圈外圈（>R，4 带 HZB）；\n"
        + "    //       5/6 = 远景超块（6 带 HZB）。\n"
        + "    // 三个阶段：内圈先画 → 网格1 → 近圈外圈 → 网格2 → 远景。\n"
        + "    // 这样远景仍然能看到整个近圈的深度（和「只剔远景」时一样准），\n"
        + "    // 近圈外圈又额外被内圈剔了一遍——近圈 600 万面才是帧数的大头。\n"
        + "    float2 dc = (e.boxMin.xz + e.boxMax.xz) * 0.5 - CameraPos.xz;\n"
        + "    bool inner = length(dc) < CameraPos.w;\n"
        + "    if (Counts.y == 2 && !inner) return;\n"
        + "    if ((Counts.y == 3 || Counts.y == 4) && (inner || isFar)) return;\n"
        + "    if ((Counts.y == 5 || Counts.y == 6) && !isFar) return;\n"
        + "    bool farOpaque = (Counts.y >= 3);\n"
        + "    uint baseCounter = farOpaque ? 2u : 0u;\n"
        + "    float3 mn = e.boxMin.xyz - CameraPos.xyz;\n"
        + "    float3 mx = e.boxMax.xyz - CameraPos.xyz;\n"
        + "    // 把 8 个角点都变换到裁剪空间，再取每个分量的 min/max。\n"
        + "    // 透视投影下 AABB 的像是一个凸多面体，极值一定落在角点上，所以\n"
        + "    // 这样得到的包围盒是精确的；不要用「中心 ± 线性 extent」那种近似，\n"
        + "    // 分量相消时会把仍有一部分在屏幕内的区块误剔掉（边缘闪洞）。\n"
        + "    float4 c0 = mul(ViewProj, float4(mn.x, mn.y, mn.z, 1.0));\n"
        + "    float4 c1 = mul(ViewProj, float4(mx.x, mn.y, mn.z, 1.0));\n"
        + "    float4 c2 = mul(ViewProj, float4(mn.x, mx.y, mn.z, 1.0));\n"
        + "    float4 c3 = mul(ViewProj, float4(mx.x, mx.y, mn.z, 1.0));\n"
        + "    float4 c4 = mul(ViewProj, float4(mn.x, mn.y, mx.z, 1.0));\n"
        + "    float4 c5 = mul(ViewProj, float4(mx.x, mn.y, mx.z, 1.0));\n"
        + "    float4 c6 = mul(ViewProj, float4(mn.x, mx.y, mx.z, 1.0));\n"
        + "    float4 c7 = mul(ViewProj, float4(mx.x, mx.y, mx.z, 1.0));\n"
        + "    float4 cmin = min(min(min(c0, c1), min(c2, c3)),\n"
        + "                      min(min(c4, c5), min(c6, c7)));\n"
        + "    float4 cmax = max(max(max(c0, c1), max(c2, c3)),\n"
        + "                      max(max(c4, c5), max(c6, c7)));\n"
        + "    // 只剔除「整块都在同一侧」的区块；不做近/远平面测试，避免深度\n"
        + "    // 退让（m33 平移）把近处区块误杀。\n"
        + "    if (cmax.w <= 0.0) return;\n"
        + "    if (cmin.x - cmax.w > 0.0) return;   // 全在右平面外\n"
        + "    if (cmax.x + cmax.w < 0.0) return;   // 全在左平面外\n"
        + "    if (cmin.y - cmax.w > 0.0) return;   // 全在上平面外\n"
        + "    if (cmax.y + cmax.w < 0.0) return;   // 全在下平面外\n"
        + "    // HZB：深度网格来自本帧先画好的内圈几何（反向 Z，0 = 天空/无穷远）。\n"
        + "    // 只有当区块投影矩形内的「最远表面」仍然比区块最近角更近时，\n"
        + "    // 才说明整块都被更近的几何挡住——保守判定，多画不误剔。\n"
        + "    if (Counts.y == 4 || Counts.y == 6)\n"
        + "    {\n"
        + "        // 只有 8 个角全在近平面之前才做遮挡测试：跨相机的区块\n"
        + "        // 投影会翻号，直接放弃（它们本来就在眼前，剔了最显眼）。\n"
        + "        if (c0.w > 1e-6 && c1.w > 1e-6 && c2.w > 1e-6 && c3.w > 1e-6\n"
        + "            && c4.w > 1e-6 && c5.w > 1e-6 && c6.w > 1e-6 && c7.w > 1e-6)\n"
        + "        {\n"
        + "            float2 p0 = c0.xy / c0.w;\n"
        + "            float2 p1 = c1.xy / c1.w;\n"
        + "            float2 p2 = c2.xy / c2.w;\n"
        + "            float2 p3 = c3.xy / c3.w;\n"
        + "            float2 p4 = c4.xy / c4.w;\n"
        + "            float2 p5 = c5.xy / c5.w;\n"
        + "            float2 p6 = c6.xy / c6.w;\n"
        + "            float2 p7 = c7.xy / c7.w;\n"
        + "            float2 pmin = min(min(min(p0, p1), min(p2, p3)),\n"
        + "                              min(min(p4, p5), min(p6, p7)));\n"
        + "            float2 pmax = max(max(max(p0, p1), max(p2, p3)),\n"
        + "                              max(max(p4, p5), max(p6, p7)));\n"
        + "            // NDC → 屏幕 [0,1]（y 朝下，和深度图一致）。\n"
        + "            float2 s0 = float2(pmin.x * 0.5 + 0.5, 0.5 - pmax.y * 0.5);\n"
        + "            float2 s1 = float2(pmax.x * 0.5 + 0.5, 0.5 - pmin.y * 0.5);\n"
        + "            if (s1.x > 0.0 && s0.x < 1.0 && s1.y > 0.0 && s0.y < 1.0)\n"
        + "            {\n"
        + "                s0 = saturate(s0);\n"
        + "                s1 = saturate(s1);\n"
        + "                // 只取投影矩形真正覆盖的格子：floor 到 ceil-1。以前又向外多取\n"
        + "                // 一格，结果贴着天际线的远景/外圈区块，矩形总把上面那一行天空\n"
        + "                // (深度 0) 带进来，covered 永远是 0，一块都剔不掉。\n"
        + "                int gx0 = max((int)floor(s0.x * Hzb.x), 0);\n"
        + "                int gy0 = max((int)floor(s0.y * Hzb.y), 0);\n"
        + "                int gx1 = min((int)ceil (s1.x * Hzb.x) - 1, (int)Hzb.x - 1);\n"
        + "                int gy1 = min((int)ceil (s1.y * Hzb.y) - 1, (int)Hzb.y - 1);\n"
        + "                // 屏幕占比过大的区块不做（近距离大块，读了也剔不掉，\n"
        + "                // 反而把循环次数拉满）。\n"
        + "                if (gx1 >= gx0 && gy1 >= gy0\n"
        + "                    && (gx1 - gx0) <= 48 && (gy1 - gy0) <= 48)\n"
        + "                {\n"
        + "                    float nearest = max(max(max(c0.z / c0.w, c1.z / c1.w),\n"
        + "                                            max(c2.z / c2.w, c3.z / c3.w)),\n"
        + "                                        max(max(c4.z / c4.w, c5.z / c5.w),\n"
        + "                                            max(c6.z / c6.w, c7.z / c7.w)));\n"
        + "                    float covered = 1.0;\n"
        + "                    for (int gy = gy0; gy <= gy1; ++gy)\n"
        + "                    {\n"
        + "                        int row = gy * (int)Hzb.x;\n"
        + "                        for (int gx = gx0; gx <= gx1; ++gx)\n"
        + "                        {\n"
        + "                            covered = min(covered, DepthGrid[row + gx]);\n"
        + "                        }\n"
        + "                    }\n"
        + "                    // 反向 Z：covered > nearest 表示矩形里最远的表面都比\n"
        + "                    // 区块最近角更近。留 1% 余量吸收深度精度/边界误差。\n"
        + "                    if (covered > nearest * 1.01)\n"
        + "                    {\n"
        + "                        // Counters[4] 只用于诊断：本次 dispatch 有多少块被\n"
        + "                        // HZB 剔掉。没有它就只能靠猜测判断剔除是否生效。\n"
        + "                        InterlockedAdd(Counters[4], 1);\n"
        + "                        return;\n"
        + "                    }\n"
        + "                }\n"
        + "            }\n"
        + "        }\n"
        + "    }\n"
        + "    uint slot;\n"
        + "    if (e.meta.y > 0)\n"
        + "    {\n"
        + "        InterlockedAdd(Counters[baseCounter], 1, slot);\n"
        + "        if (slot < Counts.z)\n"
        + "        {\n"
        + "            uint o = slot * 5;\n"
        + "            if (farOpaque)\n"
        + "            {\n"
        + "                FarOpaqueArgs[o] = e.meta.y;\n"
        + "                FarOpaqueArgs[o + 1] = 1;\n"
        + "                FarOpaqueArgs[o + 2] = 0;\n"
        + "                FarOpaqueArgs[o + 3] = e.meta.x;\n"
        + "                FarOpaqueArgs[o + 4] = 0;\n"
        + "            }\n"
        + "            else\n"
        + "            {\n"
        + "                OpaqueArgs[o] = e.meta.y;\n"
        + "                OpaqueArgs[o + 1] = 1;\n"
        + "                OpaqueArgs[o + 2] = 0;\n"
        + "                OpaqueArgs[o + 3] = e.meta.x;\n"
        + "                OpaqueArgs[o + 4] = 0;\n"
        + "            }\n"
        + "        }\n"
        + "    }\n"
        + "    if (e.meta.w > 0)\n"
        + "    {\n"
        + "        // 玻璃按网格类型分两套（和模式无关）：内圈/外圈两个 pass 都可能\n"
        + "        // 追加同一批近圈玻璃，计数不清零就能自然累加成完整的一圈。\n"
        + "        int glassCounter = isFar ? 3 : 1;\n"
        + "        InterlockedAdd(Counters[glassCounter], 1, slot);\n"
        + "        if (slot < Counts.z)\n"
        + "        {\n"
        + "            uint o = slot * 5;\n"
        + "            if (isFar)\n"
        + "            {\n"
        + "                FarGlassArgs[o] = e.meta.w;\n"
        + "                FarGlassArgs[o + 1] = 1;\n"
        + "                FarGlassArgs[o + 2] = 0;\n"
        + "                FarGlassArgs[o + 3] = e.meta.z;\n"
        + "                FarGlassArgs[o + 4] = 0;\n"
        + "            }\n"
        + "            else\n"
        + "            {\n"
        + "                GlassArgs[o] = e.meta.w;\n"
        + "                GlassArgs[o + 1] = 1;\n"
        + "                GlassArgs[o + 2] = 0;\n"
        + "                GlassArgs[o + 3] = e.meta.z;\n"
        + "                GlassArgs[o + 4] = 0;\n"
        + "            }\n"
        + "        }\n"
        + "    }\n"
        + "}\n";

    /** 一条 GPU 剔除条目：AABB(24B) + 不透明/玻璃的顶点基址与索引数(16B) + 8B 对齐。 */
    private static final int VOXEL_CULL_ENTRY_STRIDE = 48;
    /** GPU 剔除的 AABB 外扩（方块）：抵消世界坐标转 float 的误差，宁多画不误剔。 */
    private static final double CULL_MARGIN = 2.0;
    /** GPU 剔除根常量个数（见 {@link #VOXEL_CULL_SHADER}）。 */
    private static final int VOXEL_CULL_CONST_COUNT = 28;
    /** DrawIndexed 参数：5 个 uint。 */
    private static final int VOXEL_DRAW_ARG_INTS = 5;
    /** 剔除模式，对应 HLSL 里的 Counts.y。 */
    private static final int VOXEL_CULL_MODE_CLEAR = 0;
    private static final int VOXEL_CULL_MODE_ALL = 1;
    private static final int VOXEL_CULL_MODE_INNER = 2;
    private static final int VOXEL_CULL_MODE_OUTER = 3;
    private static final int VOXEL_CULL_MODE_OUTER_HZB = 4;
    private static final int VOXEL_CULL_MODE_FAR = 5;
    private static final int VOXEL_CULL_MODE_FAR_HZB = 6;
    /**
     * 内圈半径（方块）：水平距离以内的近圈区块先画、不做遮挡剔除，用来生成本帧
     * 的深度网格；近圈外圈再用这网格剔一遍，最后用整圈深度剔远景。城市街道里
     * 192 格以外的近圈基本都被近处楼挡住，这才是几何量的大头。
     */
    private static final float VOXEL_INNER_RADIUS = 192.0f;

    /**
     * 深度网格构建着色器：把整张深度图压成 {@code Grid×Grid} 的「每格最小深度」。
     *
     * <p>反向 Z 下深度 0 是天空/无穷远，1 是近平面，所以对每个格子取 min 就是
     * 「这一格里最远的表面」。空的格子保持 0（天空），遮挡判定因此天然保守。
     * 读深度用 {@code Load} 而不是采样器：不需要额外采样器描述符，也不做过滤。
     */
    private static final String HZB_BUILD_SHADER =
        "cbuffer HzbBuild : register(b0)\n"
        + "{\n"
        + "    uint SrcW;\n"
        + "    uint SrcH;\n"
        + "    uint Grid;\n"
        + "    uint Pad;\n"
        + "};\n"
        + "Texture2D<float> VanillaDepth : register(t0);\n"
        + "RWStructuredBuffer<float> GridOut : register(u0);\n"
        + "[numthreads(8,8,1)]\n"
        + "void main(uint3 tid : SV_DispatchThreadID)\n"
        + "{\n"
        + "    if (tid.x >= Grid || tid.y >= Grid) return;\n"
        + "    uint x0 = tid.x * SrcW / Grid;\n"
        + "    uint y0 = tid.y * SrcH / Grid;\n"
        + "    uint x1 = min((tid.x + 1) * SrcW / Grid, SrcW - 1);\n"
        + "    uint y1 = min((tid.y + 1) * SrcH / Grid, SrcH - 1);\n"
        + "    float m = 0.0;\n"
        + "    if (x1 >= x0 && y1 >= y0)\n"
        + "    {\n"
        + "        m = 1.0;\n"
        + "        for (uint y = y0; y <= y1; ++y)\n"
        + "        {\n"
        + "            for (uint x = x0; x <= x1; ++x)\n"
        + "            {\n"
        + "                m = min(m, VanillaDepth.Load(int3(x, y, 0)));\n"
        + "            }\n"
        + "        }\n"
        + "    }\n"
        + "    GridOut[tid.y * Grid + tid.x] = m;\n"
        + "}\n";

    /**
     * 顶点生成的 compute 着色器：<b>一个线程 = 一个格子</b>。
     *
     * <p>每个有效格子用 {@code InterlockedAdd} 在顶点缓冲里抢 4 个槽位，把<b>四个角
     * 各自的高度</b>写进顶面（{@code x0z0=h00, x1z0=h10, x1z1=h11, x0z1=h01}），
     * 于是整张高度场是一张连续的斜四边形网格。
     *
     * <p>为什么不是「压平顶面 + 竖直墙」：坐标轴是等比放大的，2000 方块外一格就有
     * 几十方块宽。压平顶面会让整片山坡变成一圈圈巨大的等高线台阶；更致命的是顶面
     * 高度取自<b>单个角点</b> {@code h00}，跨山谷的格子会把整个山谷抬到山脊高度，
     * 变成一块悬空的大平板挡住近处地形，反向则把小山整片埋掉。相邻格共享同一对角点
     * 高度，斜顶面天然水密，也就不需要竖墙。
     *
     * <p>抢到的槽位总数写进计数器，第二个 dispatch（{@code Pass == 1}，单线程）
     * 把它翻译成 ExecuteIndirect 的参数 {@code {indexCount, 1, 0, 0}} 并顺手把计数器
     * 清零。主线程完全不需要回读，也不需要预先知道这帧有多少个可见格子，画多少个
     * 由 GPU 自己决定。
     */
    private static final String COMPUTE_SHADER =
        "cbuffer Build : register(b0)\n"
        + "{\n"
        + "    uint N;            // 每边角点数（格子数 = (N-1)^2）\n"
        + "    uint MaxVerts;     // 顶点缓冲容量（顶点数）\n"
        + "    int SeaLevel;\n"
        + "    int SnowLine;\n"
        + "    uint Mode;         // 0 = 展开 quad, 1 = 收尾写 args, 2 = 清计数\n"
        + "    // 原版实际提交的方块方阵（相对网格中心）。用精确矩形而不是半径：半径取小\n"
        + "    // 了，方阵四角会被高度场盖住（近处切进去的斜面）；取大了又会留缝。\n"
        + "    int VanillaMinX;\n"
        + "    int VanillaMaxX;\n"
        + "    int VanillaMinZ;\n"
        + "    int VanillaMaxZ;\n"
        + "    // 体素 LOD 实际覆盖的矩形（相对网格中心）。区块是 16 方块对齐的，覆盖区\n"
        + "    // 通常不以相机为中心，用单个半径只能取最保守的并集，会在某些方向多叠十几格。\n"
        + "    // 坐标轴已对齐这些边界，所以格子要么完全在矩形里，要么完全在外面。\n"
        + "    int VoxelMinX;\n"
        + "    int VoxelMaxX;\n"
        + "    int VoxelMinZ;\n"
        + "    int VoxelMaxZ;\n"
        + "};\n"
        + "struct Corner\n"
        + "{\n"
        + "    int height;      // 未知用 -2147483648\n"
        + "    int rgb;         // 0xRRGGBB，-1 表示未采样到颜色\n"
        + "};\n"
        + "StructuredBuffer<Corner> Corners : register(t0);\n"
        + "StructuredBuffer<int> Axis : register(t1);\n"
        + "RWStructuredBuffer<uint4> OutVerts : register(u0);\n"
        + "RWStructuredBuffer<uint> Counter : register(u1);\n"
        + "RWStructuredBuffer<uint> Args : register(u2);\n"
        + "static const int UNKNOWN = (int)0x80000000;\n"
        + "int RawH(uint i, uint j) { return Corners[j * N + i].height; }\n"
        + "int CellW(uint i, uint j)\n"
        + "{\n"
        + "    int w = 0;\n"
        + "    if (i > 0) { w = max(w, Axis[i] - Axis[i - 1]); }\n"
        + "    if (i + 1 < N) { w = max(w, Axis[i + 1] - Axis[i]); }\n"
        + "    if (j > 0) { w = max(w, Axis[j] - Axis[j - 1]); }\n"
        + "    if (j + 1 < N) { w = max(w, Axis[j + 1] - Axis[j]); }\n"
        + "    return w;\n"
        + "}\n"
        + "// 按格宽把角点高度往四邻域均值拉（远处一格的宽度几十方块，单个山峰会被\n"
        + "// 拉成一根巨锥）。格宽小于 6 时完全不动，保证和原版地形贴合；参数必须与\n"
        + "// Java 侧 SMOOTH_START / SMOOTH_SPAN / SMOOTH_LIMIT_* 保持一致。\n"
        + "int SmoothH(uint i, uint j)\n"
        + "{\n"
        + "    int h = RawH(i, j);\n"
        + "    if (h == UNKNOWN) { return UNKNOWN; }\n"
        + "    int cell = CellW(i, j);\n"
        + "    // 孤立高峰（楼顶/树冠）：比四邻中最低的已知高度还高一截时压回邻居附近。\n"
        + "    // 体素还没加载完时高度场是唯一可见地形，城市里每个楼顶都会变成一根尖刺；\n"
        + "    // 压平孤立高点后，兜底看起来是连续地面而不是尖刺森林。\n"
        + "    int low = 0x7FFFFFFF;\n"
        + "    if (i > 0) { int v = RawH(i - 1, j); if (v != UNKNOWN) { low = min(low, v); } }\n"
        + "    if (i + 1 < N) { int v = RawH(i + 1, j); if (v != UNKNOWN) { low = min(low, v); } }\n"
        + "    if (j > 0) { int v = RawH(i, j - 1); if (v != UNKNOWN) { low = min(low, v); } }\n"
        + "    if (j + 1 < N) { int v = RawH(i, j + 1); if (v != UNKNOWN) { low = min(low, v); } }\n"
        + "    if (low != 0x7FFFFFFF) {\n"
        + "        int cap = low + max(3, cell * 2);\n"
        + "        if (h > cap) { h = cap; }\n"
        + "    }\n"
        + "    if (cell < 6) { return h; }\n"
        + "    int sum = 0;\n"
        + "    int count = 0;\n"
        + "    if (i > 0) { int v = RawH(i - 1, j); if (v != UNKNOWN) { sum += v; count++; } }\n"
        + "    if (i + 1 < N) { int v = RawH(i + 1, j); if (v != UNKNOWN) { sum += v; count++; } }\n"
        + "    if (j > 0) { int v = RawH(i, j - 1); if (v != UNKNOWN) { sum += v; count++; } }\n"
        + "    if (j + 1 < N) { int v = RawH(i, j + 1); if (v != UNKNOWN) { sum += v; count++; } }\n"
        + "    if (count == 0) { return h; }\n"
        + "    float average = (float)sum / (float)count;\n"
        + "    float blend = min(0.6, (cell - 6.0) / 24.0);\n"
        + "    float mixed = h + (average - h) * blend;\n"
        + "    float limit = max(6.0, (float)cell * 0.5);\n"
        + "    mixed = clamp(mixed, average - limit, average + limit);\n"
        + "    return (int)round(mixed);\n"
        + "}\n"
        + "int ClampByte(int v) { return v < 0 ? 0 : min(v, 255); }\n"
        + "int MixColor(int from, int to, float t)\n"
        + "{\n"
        + "    if (t <= 0.0) { return from; }\n"
        + "    if (t >= 1.0) { return to; }\n"
        + "    int fr = (from >> 16) & 0xFF;\n"
        + "    int fg = (from >> 8) & 0xFF;\n"
        + "    int fb = from & 0xFF;\n"
        + "    int r = ClampByte((int)round(fr + (float)(((to >> 16) & 0xFF) - fr) * t));\n"
        + "    int g = ClampByte((int)round(fg + (float)(((to >> 8) & 0xFF) - fg) * t));\n"
        + "    int b = ClampByte((int)round(fb + (float)((to & 0xFF) - fb) * t));\n"
        + "    return (r << 16) | (g << 8) | b;\n"
        + "}\n"
        + "// 四个角点颜色的算术平均。远景一格的宽度可达几十方块，四角各自取所在地表方块的\n"
        + "// MapColor 再做 Gouraud 插值，会在地面上拉出一条条放射状的彩色条纹（草地绿、\n"
        + "// 泥土棕、原木深棕沿着三角形互相涂抹）。格宽越大越先把四角色收敛到格内均值。\n"
        + "int AvgColor(int a, int b, int c, int d)\n"
        + "{\n"
        + "    int r = (((a >> 16) & 0xFF) + ((b >> 16) & 0xFF) + ((c >> 16) & 0xFF) + ((d >> 16) & 0xFF)) >> 2;\n"
        + "    int g = (((a >> 8) & 0xFF) + ((b >> 8) & 0xFF) + ((c >> 8) & 0xFF) + ((d >> 8) & 0xFF)) >> 2;\n"
        + "    int bl = ((a & 0xFF) + (b & 0xFF) + (c & 0xFF) + (d & 0xFF)) >> 2;\n"
        + "    return (r << 16) | (g << 8) | bl;\n"
        + "}\n"
        + "// 单个角点的最终颜色：分层配色（露岩 / 沙滩 / 积雪 / 水体）全部按这个角点自己的\n"
        + "// 高度算，不再是整格一个平均色。一格上百方块时四角各给一个颜色，插值出来的地面\n"
        + "// 会跟着地形变，而不是糊成一块纯色。\n"
        + "int ShadeCorner(int rgb, int height, float slope, float farBlend, out int alpha)\n"
        + "{\n"
        + "    // rgb < 0 是「未采样到颜色」的哨兵值。必须先处理它：-1 的补码里 bit 24\n"
        + "    // 也是 1，直接查水体标记会把整片未知区域误判成水面。\n"
        + "    if (rgb < 0) { rgb = 0x8A8A8A; }\n"
        + "    // 水体标记（bit 24）在解包地表方块时就按方块名打好了，不靠颜色猜：\n"
        + "    // MapColor.WATER 的色值随版本变过，按颜色相等判断会把整片水面漏掉。\n"
        + "    else if ((rgb & 0x01000000) != 0)\n"
        + "    {\n"
        + "        alpha = 0;\n"
        + "        return 0x2B5C86;\n"
        + "    }\n"
        + "    rgb = MixColor(rgb, 0x8C8C8C, smoothstep(2.0, 5.0, slope) * 0.35);\n"
        + "    if (slope < 0.45 && height <= SeaLevel + 4 && height >= SeaLevel - 4)\n"
        + "    {\n"
        + "        rgb = MixColor(rgb, 0xE2D6A8, 0.35);\n"
        + "    }\n"
        + "    // 远景去饱和：Greenfield 这类城市地图的屋顶/玻璃 MapColor 非常鲜艳，\n"
        + "    // 高度场一格几十方块时四角插值会变成大片彩虹条纹。格宽越大越向自然地形色\n"
        + "    // （雪线白 / 陡坡灰 / 平地绿）收敛，远处看起来像普通远景而不是噪声。\n"
        + "    int natural = 0x6E8B4A;\n"
        + "    if (height > SnowLine) { natural = 0xE4EBF1; }\n"
        + "    else if (slope > 1.0) { natural = 0x8A8A8A; }\n"
        + "    rgb = MixColor(rgb, natural, farBlend);\n"
        + "    // 不再按高度硬刷「积雪」：色值完全来自地表方块自己的 MapColor（雪块本来就是\n"
        + "    // 白色）。voxy 从不凭空加雪，凭空刷白会让非雪原的高地在远景里糊成一片白。\n"
        + "    alpha = 255;\n"
        + "    return rgb;\n"
        + "}\n"
        + "// 顶点格式是 R8G8B8A8_UNORM（日志 ord=6 -> dxgi_fmt=28），R 在最低字节。\n"
        + "// rgb 是 0xRRGGBB，所以红必须写到最低 8 位，蓝写到第 16..23 位，和 CPU 侧 putVertex 一致。\n"
        + "uint PackColor(int rgb, int alpha)\n"
        + "{\n"
        + "    return (uint)((rgb >> 16) & 0xFF)\n"
        + "        | ((uint)((rgb >> 8) & 0xFF) << 8)\n"
        + "        | ((uint)(rgb & 0xFF) << 16)\n"
        + "        | ((uint)alpha << 24);\n"
        + "}\n"
        + "uint4 Vertex(int x, int z, int height, uint packed)\n"
        + "{\n"
        + "    // height 是「首个空气方块的 y」，也就是地表顶面所在的层，直接用\n"
        + "    return uint4(asuint((float)x), asuint((float)height),\n"
        + "        asuint((float)z), packed);\n"
        + "}\n"
        + "[numthreads(64, 1, 1)]\n"
        + "void main(uint3 tid : SV_DispatchThreadID)\n"
        + "{\n"
        + "    // Mode 2：先把计数器清零（首帧缓冲内容是未定义的，不能直接 InterlockedAdd）\n"
        + "    if (Mode == 2)\n"
        + "    {\n"
        + "        if (tid.x == 0) { Counter[0] = 0; }\n"
        + "        return;\n"
        + "    }\n"
        + "    // Mode 1：把计数翻译成 ExecuteIndirect 的参数（索引绘制），顺手清回 0\n"
        + "    if (Mode == 1)\n"
        + "    {\n"
        + "        if (tid.x == 0)\n"
        + "        {\n"
        + "            uint cells = Counter[0] / 4;\n"
        + "            uint maxCells = MaxVerts / 4;\n"
        + "            if (cells > maxCells) { cells = maxCells; }\n"
        + "            Args[0] = cells * 6;  // 每格 6 个索引：一个斜顶面两个三角形\n"
        + "            Args[1] = 1;\n"
        + "            Args[2] = 0;\n"
        + "            Args[3] = 0;\n"
        + "            Args[4] = 0;\n"
        + "            Counter[0] = 0;\n"
        + "        }\n"
        + "        return;\n"
        + "    }\n"
        + "    uint span = N - 1;\n"
        + "    uint cell = tid.x;\n"
        + "    if (cell >= span * span) { return; }\n"
        + "    uint i = cell % span;\n"
        + "    uint j = cell / span;\n"
        + "    // 四个角的高度必须全部已知，否则这一格留给 CPU 兜底/不画\n"
        + "    int h00 = SmoothH(i, j);\n"
        + "    int h10 = SmoothH(i + 1, j);\n"
        + "    int h01 = SmoothH(i, j + 1);\n"
        + "    int h11 = SmoothH(i + 1, j + 1);\n"
        + "    if (h00 == UNKNOWN || h10 == UNKNOWN || h01 == UNKNOWN || h11 == UNKNOWN) { return; }\n"
        + "    int x0 = Axis[i];\n"
        + "    int x1 = Axis[i + 1];\n"
        + "    int z0 = Axis[j];\n"
        + "    int z1 = Axis[j + 1];\n"
        + "    // 高度场只是“兜底背景”（深度≈0，永远被真实几何盖住）。把它整体压到\n"
        + "    // 海平面附近、颜色统一成低饱和地表色：否则城市楼顶的红/紫色会被粗格\n"
        + "    // 插值成横跨屏幕的巨幅彩色布帘（体素还没铺到的加载阶段尤其明显）。\n"
        + "    // 真实地形完全由体素/原版负责，背景不需要保留天际线。\n"
        + "    int cap = SeaLevel + 8;\n"
        + "    h00 = min(h00, cap); h10 = min(h10, cap);\n"
        + "    h01 = min(h01, cap); h11 = min(h11, cap);\n"
        + "    // 高度场整张铺满，不再按原版/体素矩形剔除。它是深度≈0 的背景：\n"
        + "    // 任何真实几何（原版/体素）都赢，只有真的缺失的像素（洞、区块被裁剪、\n"
        + "    // 体素还没建好）才会露出它。之前的矩形剔除在某个区块缺失时会留下\n"
        + "    // 一个 16/64 方块的天空洞 —— 这正是截图里那些小洞的来源。\n"
        + "    // 抢 4 个顶点槽位（顶面四角）；越界就把这一格丢掉（远处优先，保证缓冲不会写爆）。\n"
        + "    uint slot;\n"
        + "    InterlockedAdd(Counter[0], 4, slot);\n"
        + "    if (slot + 4 > MaxVerts) { return; }\n"
        + "    // 坡度逐格算（四点差分），颜色逐角点算：整格涂一个平均色等于把地表纹理糊\n"
        + "    // 成一团，近景一格就是一方块时四角同色还看不出来，远景一格上百方块就成了\n"
        + "    // 一块巨大的纯色补丁 —— 「太糊」主要就出在这里。\n"
        + "    float dhx = (float)(h10 + h11 - h00 - h01) * 0.5 / (float)max(1, x1 - x0);\n"
        + "    float dhz = (float)(h01 + h11 - h00 - h10) * 0.5 / (float)max(1, z1 - z0);\n"
        + "    float slope = sqrt(dhx * dhx + dhz * dhz);\n"
        + "    int r00 = Corners[j * N + i].rgb;\n"
        + "    int r10 = Corners[j * N + i + 1].rgb;\n"
        + "    int r01 = Corners[(j + 1) * N + i].rgb;\n"
        + "    int r11 = Corners[(j + 1) * N + i + 1].rgb;\n"
        + "    r00 = r10 = r01 = r11 = 0x6E7B63;\n"
        + "    // 格宽 6 方块以内完全不混（近景保持逐方块配色）；24 方块以上四角完全同色，\n"
        + "    // 大格只剩一块干净的地表色，不再有放射状条纹。水体/未知角点不参与均值，\n"
        + "    // 否则一条海岸线会把整格的水蓝涂到岸上。\n"
        + "    int cellW = max(x1 - x0, z1 - z0);\n"
        + "    float colorBlend = saturate((float)(cellW - 6) / 18.0);\n"
        + "    if (colorBlend > 0.0 && r00 >= 0 && r10 >= 0 && r01 >= 0 && r11 >= 0\n"
        + "        && (((r00 | r10 | r01 | r11) & 0x01000000) == 0))\n"
        + "    {\n"
        + "        int avg = AvgColor(r00, r10, r01, r11);\n"
        + "        r00 = MixColor(r00, avg, colorBlend);\n"
        + "        r10 = MixColor(r10, avg, colorBlend);\n"
        + "        r01 = MixColor(r01, avg, colorBlend);\n"
        + "        r11 = MixColor(r11, avg, colorBlend);\n"
        + "    }\n"
        + "    int a00, a10, a11, a01;\n"
        + "    // 体素 LOD 覆盖的 1024 格以内用真方块贴图；高度场只负责更远处，\n"
        + "    // 一格超过 2 方块就完全收敛到自然地形色，彩色城市不会在远景里变成彩虹。\n"
        + "    float farBlend = saturate((float)(cellW - 2) / 4.0);\n"
        + "    int c00 = ShadeCorner(r00, h00, slope, farBlend, a00);\n"
        + "    int c10 = ShadeCorner(r10, h10, slope, farBlend, a10);\n"
        + "    int c01 = ShadeCorner(r01, h01, slope, farBlend, a01);\n"
        + "    int c11 = ShadeCorner(r11, h11, slope, farBlend, a11);\n"
        + "    // 四个角各用自己的高度：相邻格共享同一对角点，面与面之间天然对齐，\n"
        + "    // 不会出现台阶、悬空平板或裂缝。\n"
        + "    OutVerts[slot + 0] = Vertex(x0, z0, h00, PackColor(c00, a00));\n"
        + "    OutVerts[slot + 1] = Vertex(x1, z0, h10, PackColor(c10, a10));\n"
        + "    OutVerts[slot + 2] = Vertex(x1, z1, h11, PackColor(c11, a11));\n"
        + "    OutVerts[slot + 3] = Vertex(x0, z1, h01, PackColor(c01, a01));\n"
        + "}\n";

    private final Slot[] slots = new Slot[GEOMETRY_SLOTS];
    private final Map<Integer, Long> pipelines = new HashMap<>();

    // ------------------------------------------------------------------
    // 3D 体素 LOD
    // ------------------------------------------------------------------

    /**
     * 体素 LOD 近圈（按 16 方块区块建网）的半径上限。
     *
     * <p>quality&lt;2 时用满 768：低画质在中距离仍保留 2 方块精度，需要近圈
     * 一直铺到 768 才和远景超块的 4 方块接上。quality=2 见
     * {@link #VOXEL_NEAR_RADIUS_HQ}。
     */
    private static final int VOXEL_RADIUS_BLOCKS = 768;
    /**
     * quality=2 时近圈按 16 方块区块建网的半径；640 以外交给 64 方块超块。
     *
     * <p>Voxy 的 64px 细分规则在 1080p 下 1 方块格大约铺到 770m。之前我们用
     * 512，内圈还能再细一圈；顶点从 32B 压到 28B 后，同样 3.6GB 预算能装
     * 64M 顶点，于是把近圈推到 640（Voxy 的 1→2 过渡在 770 左右）。
     * 640 是 64 的整数倍，正好落在超块边界上，近圈方阵和远景超块不会重叠。
     */
    private static final int VOXEL_NEAR_RADIUS_HQ = 640;
    /**
     * quality=0 时保持 1 方块精度的半径。再往外按 2/4/8 方块逐级降采样。
     * 房屋、围墙这类几格宽的结构只有在这一圈里才认得出来。
     */
    private static final int VOXEL_FULL_DETAIL_RADIUS = 224;
    /**
     * shift 0→1 的过渡带宽度（方块）。
     *
     * <p>硬切换时贴图密度在边界处瞬间翻倍，相机跨过就闪一下（"从外面往里闪"的观感来源）。
     * 照搬 voxy 的连续层级思路：在 {@code VOXEL_FULL_DETAIL_RADIUS} 附近留一段过渡带，
     * 贴图密度随距离线性衰减，消除跳变。过渡带外圈仍按 shift=1 建网，但内圈保留
     * shift=0，相机移动时新旧环平滑交叠，不再有密度突变。
     */
    private static final int VOXEL_TRANSITION_WIDTH = 64;
    /** quality=0 时 shift 1→2 的分界（方块）。1 方块精度到 288，2 方块精度到 448。 */
    private static final int VOXEL_MEDIUM_DETAIL_RADIUS = 448;
    /** quality=0 时 shift 2→3 的分界（方块）。4 方块精度到 576，再往外 8 方块精度直到雾终点。 */
    private static final int VOXEL_COARSE_DETAIL_RADIUS = 576;
    /**
     * 体素顶点缓冲的硬上限（约 1.4 GB/槽），按「由近到远」填，放不下的远处区块直接跳过。
     *
     * <p>真实存档离线全量统计（720 方块内 8264 个区块）：
     * shift0 平均 533 面、shift1 226、shift2 117、shift3 64。
     * quality=2 现在是「近圈 512 全 1 方块、远景 2 方块到 1536、以外 4 方块」，
     * 城市存档近圈约 390 万面、远景约 600 万面，合计约 1000 万面 / 4000 万顶点，
     * 上限 4800 万顶点留出约 17% 余量，避免外圈被预算截断、也避免常驻缓冲
     * 一有新区块就触发整份重排。
     */
    // 海床也进网格后，2 方块远景 + 水下地形让峰值面数升到约 700~800 万面
    // （2800~3200 万顶点）。28M 会打满、外圈被整圈跳过（地平线露天空），提到 34M。
    // 现在近圈整个 640 都用 1 方块、远景 2 方块到 1536，预计面数约 13M
    // （5200 万顶点）。顶点压到 28B 后，64M 顶点两槽 ≈ 3.6GB，和原来
    // 56M×32B 两槽一样，却多出 8M 顶点余量；近圈扩大后也不触发整份重排。
    private static final int VOXEL_MAX_VERTICES = 72_000_000;
    /**
     * 有新区块建好时，最多每隔这么多帧重拼一次顶点缓冲（相机跨区块时不受此限）。
     * 32 帧在 60FPS 下接近半秒，远景补细节是一跳一跳的；8 帧让补网几乎连续，
     * 增量上传只写新网格，成本远低于整份拷贝。
     */
    private static final int VOXEL_REBUILD_INTERVAL = 8;
    /**
     * 体素环中心吸附的区块数（4 区块 = 64 方块）。相机在同一格内走动时环集合和
     * 高度场剔除矩形都不变，避免每跨 16 方块就重新采样整张远景。
     */
    private static final int VOXEL_CENTER_SNAP_CHUNKS = 4;
    /**
     * 后台空闲且体素覆盖不完整时，重试「读不到」区块的间隔（60 秒）。
     *
     * <p>体素区块只能从 region 文件读：原版视距边缘那一圈区块虽然已经生成，但还
     * 活着、没落盘，第一次读必然 miss。等它们卸载/自动存档写进 region 后再给一次
     * 机会；间隔太短会把建网线程一直压在重复 IO 上。
     */
    private static final long VOXEL_RETRY_INTERVAL_NS = 60_000_000_000L;

    /**
     * 体素顶点缓冲槽位数。
     *
     * <p>命令列表几帧在飞：写第 N 帧的顶点数据时，第 N-1、N-2 帧的 GPU 命令可能
     * 还在读同一块 UPLOAD 缓冲。单缓冲原地重写会让在飞帧读到写了一半的顶点，
     * 表现就是整片体素地形撕裂/闪烁。
     *
     * <p>只有「整份重排」才切换槽位，而重排现在通常间隔数秒；写另一槽时，当前槽
     * 仍由 GPU 读取，两槽轮换足够安全（被写的槽上次使用至少是一次重排之前）。
     * 两槽 × 56M × 32B ≈ 3.6GB，比原来三槽 × 48M 的 4.6GB 更省内存。
     */
    private static final int VOXEL_VERTEX_SLOTS = 2;
    /**
     * 体素顶点缓冲：<b>DEFAULT（显存）堆</b>，按槽位轮换。
     *
     * <p>以前放在 UPLOAD（系统内存）堆直接映射写入。写入确实方便，但 GPU 每帧
     * 要读的 2000 万+ 顶点就全部走 PCIe：城市远景 36fps 时约 26GB/s，正好把
     * PCIe 4.0 x16 打满。现象是帧时间和「画出来的顶点数」严格成正比，怎么剔除
     * 都只是线性改善。放到显存后带宽从 ~25GB/s 变成 ~500GB/s。
     */
    private final Dx12GpuBuffer[] voxelVertexBuffers = new Dx12GpuBuffer[VOXEL_VERTEX_SLOTS];
    private final int[] voxelVertexCapacity = new int[VOXEL_VERTEX_SLOTS];
    /**
     * CPU 侧镜像（UPLOAD 堆），按顶点偏移与显存缓冲一一对应。
     * 上传一个网格 = 写镜像对应区间 + 记一条 CopyBufferRegion。
     * 整份重排会把 [0, used) 全部重写，所以只需一条大拷贝。
     */
    private Dx12GpuBuffer voxelVertexStaging;
    private GpuBufferSlice.MappedView voxelVertexStagingView;
    private ByteBuffer voxelVertexStagingData;
    /** 当前正在绘制的顶点槽位；整份重排时轮换，避免覆盖 GPU 在飞的旧数据。 */
    private int voxelVertexSlot;
    /** 共享静态索引（显存；内容不变，创建时一次性上传）。 */
    private Dx12GpuBuffer voxelIndexBuffer;
    private GpuBufferSlice.MappedView voxelIndexView;
    /** 索引缓冲一次性上传的暂存，必须活到拷贝执行完。 */
    private Dx12GpuBuffer voxelIndexStaging;
    private int voxelIndexCapacity;
    /** 单条间接绘制最多需要的索引数：2M 索引 = 33 万面，远超任何单个网格。 */
    private static final int VOXEL_INDEX_CAPACITY = 2_000_000;
    /**
     * CPU→显存上传用的临时 staging（已停用，见 P58 注释）。
     */
    private int voxelFaceCount;
    /** 体素缓冲里不透明面的数量；其余（{@code [voxelOpaqueFaces, voxelFaceCount)}）是玻璃面。 */
    private int voxelOpaqueFaces;

    /**
     * 体素/超级块间接绘制参数缓冲。每帧要写「不透明 + 玻璃」两条，
     * 而 GPU 通常还有 2~3 帧在飞：槽位必须 &gt; 2×在飞帧数，否则会覆盖
     * GPU 还没读的参数，表现为整栋楼被斜切/错位（baseVertex 读到别的网格）。
     * 12 个槽位 = 6 帧余量。
     */
    private static final int VOXEL_ARGS_SLOTS = 12;
    private Dx12GpuBuffer voxelArgsBuffer;
    private GpuBufferSlice.MappedView voxelArgsView;
    private ByteBuffer voxelArgsData;
    private int voxelArgsCapacity;
    private int voxelArgsSlot;

    // ---- GPU 可见性剔除（Voxy MDIC 的 DX12 对应实现） ----
    /** 剔除管线；0 = 未创建。创建失败时永久回退 CPU 筛选。 */
    private long voxelCullPipeline;
    private boolean voxelCullFailed;
    /**
     * 每区块一条剔除条目，UPLOAD 堆（compute 以 SRV 读，不需要状态切换）。
     *
     * <p>条目缓冲同样要按帧轮换：飞行时选中集合几乎每帧都在变，如果只留一份，
     * CPU 重写时 GPU 可能还在读上一帧的条目，那一帧的视锥结果会混进新旧 AABB，
     * 表现为边缘区块闪一下。4 个槽位 &gt; 2~3 帧在飞余量。
     */
    private static final int VOXEL_CULL_ENTRY_SLOTS = 4;
    private final Dx12GpuBuffer[] voxelCullEntries =
        new Dx12GpuBuffer[VOXEL_CULL_ENTRY_SLOTS];
    private final GpuBufferSlice.MappedView[] voxelCullEntriesViews =
        new GpuBufferSlice.MappedView[VOXEL_CULL_ENTRY_SLOTS];
    private final ByteBuffer[] voxelCullEntriesData = new ByteBuffer[VOXEL_CULL_ENTRY_SLOTS];
    private int voxelCullEntrySlot;
    private int voxelCullEntryCapacity;
    private int voxelCullEntryCount;
    /** compute 压实后的 DrawIndexed 参数（DEFAULT + UAV），近圈/远景各一套。 */
    private Dx12GpuBuffer voxelOpaqueArgsGpu;
    private Dx12GpuBuffer voxelGlassArgsGpu;
    private Dx12GpuBuffer voxelFarOpaqueArgsGpu;
    private Dx12GpuBuffer voxelFarGlassArgsGpu;
    /** [0..3] = 近不透明 / 近玻璃 / 远不透明 / 远玻璃 条数。compute 写，ExecuteIndirect 读。 */
    private Dx12GpuBuffer voxelCullCounter;
    /**
     * 计数缓冲的 CPU 侧副本（READBACK 堆）。每帧把 4 个计数复制过来，
     * 5 秒诊断时回读：`可见=` 是视锥结果，`绘制=` 是 HZB 之后实际发出的条数，
     * 两者一对比就知道遮挡剔除到底省了多少（不需要停帧等待）。
     */
    private Dx12GpuBuffer voxelCullReadback;
    /** 近圈外圈剔除后的计数快照（此时 [2] 是外圈条数，远景还没写）。 */
    private Dx12GpuBuffer voxelCullReadbackOuter;
    /**
     * 计数快照。布局：0..4 = 最后一轮（内不透明 / 近玻璃 / 远不透明 / 远玻璃 /
     * 被 HZB 剔掉的条数）；5..9 = 近圈外圈剔除后的同一组值。
     */
    private final int[] voxelDrawnCommands = new int[10];
    private int voxelCullArgsCapacity;
    private final int[] voxelCullConstants = new int[VOXEL_CULL_CONST_COUNT];

    // ---- HZB：本帧近圈深度 → 128×128 最小深度网格 → 远景超块遮挡剔除 ----
    /** 深度网格边长（格子数）：128² 约 64KB，构建成本 <0.1ms。 */
    private static final int HZB_GRID = 128;
    /** 构建深度网格的管线（t0 = 深度 SRV，u0 = 网格 UAV）；0 = 未创建。 */
    private long hzbBuildPipeline;
    /** 128×128 的 float 最小值网格（DEFAULT + UAV，同时作为剔除的 t1）。 */
    private Dx12GpuBuffer hzbGridBuffer;
    private final int[] hzbBuildConstants = new int[4];
    /** HZB 管线创建失败/深度 SRV 不可用时永久关闭，静默回退纯视锥剔除。 */
    private boolean hzbDisabled;
    /** 当前这份体素几何的块列表（含世界 AABB 与顶点偏移），用于每帧视锥剔除。 */
    private final List<MeshGpu> voxelDrawnGpu = new ArrayList<>();
    private final List<MeshGpu> voxelSelectedGpu = new ArrayList<>();
    private final List<MeshGpu> voxelOpaqueDraws = new ArrayList<>();
    private final List<MeshGpu> voxelGlassDraws = new ArrayList<>();
    /**
     * 常驻顶点缓冲：每个区块/超块网格只在新建时上传一次，记录它在缓冲里的顶点偏移。
     * 选中集合变化、相机移动都不再整份拷贝。
     */
    private final IdentityHashMap<LodVoxelMesher.Mesh, Integer> voxelMeshOffsets =
        new IdentityHashMap<>();
    /** 已释放但仍可能被在飞帧引用的顶点区间：{offset, count, freeFrame}。 */
    private final List<int[]> voxelFreeRanges = new ArrayList<>();
    /**
     * 整份重排改成跨帧分块：重排期间继续用旧槽位绘制，新槽位每帧拷 ~64MB，
     * 拷完再一次性切换。以前一帧硬拷 1.5~2GB，走动换区会卡 60ms 以上。
     */
    private boolean voxelRelayoutPending;
    private int voxelRelayoutSlot;
    private int voxelRelayoutCursor;
    private int voxelRelayoutUsed;
    private final List<MeshGpu> voxelRelayoutGpu = new ArrayList<>();
    private final IdentityHashMap<LodVoxelMesher.Mesh, Integer> voxelRelayoutOffsets =
        new IdentityHashMap<>();
    private static final long VOXEL_RELAYOUT_BYTES_PER_FRAME = 64L * 1024 * 1024;
    private final IdentityHashMap<LodVoxelMesher.Mesh, Boolean> voxelCurrentMeshes =
        new IdentityHashMap<>();
    private final List<LodVoxelMesher.Mesh> voxelUploadScratch = new ArrayList<>();
    /**
     * 每个网格只建一次 {@link MeshGpu}：面数和 AABB 都不会变，只有顶点偏移随
     * 重排变化。以前每帧给上万块网格 new 一个对象，60fps 下就是每秒几十万次
     * 分配（约 60MB/s 垃圾），GC 会在飞行时周期性卡一下。
     */
    private final IdentityHashMap<LodVoxelMesher.Mesh, MeshGpu> voxelGpuByMesh =
        new IdentityHashMap<>();
    private int voxelPersistentUsed;
    private int voxelFrameCounter;
    /** 整份重排（所有顶点重写）累计次数。持续增长 = 面数贴着缓冲上限，会有卡顿。 */
    private long voxelRelayoutCount;
    /** 平滑后的 LOD 自身 CPU 耗时（毫秒），只在诊断行里用。 */
    private double lodCpuMs;
    /**
     * 网格缓存被清空（换锚点/换世界）后的雾保持截止时间。
     *
     * <p>缓存清空后覆盖半径会瞬间掉到 0，雾如果立刻跟着收到 256 格，整片远景
     * 就被白雾糊住好几秒（重建 1 万多块网格需要时间）。这段时间里雾距保持
     * 在清空前的位置，等覆盖恢复（或超时）后再恢复正常的收缩逻辑。
     */
    private long voxelFogHoldUntilNanos;
    /** 换锚点后最多保持雾距这么久；覆盖恢复到 90% 会提前结束保持。 */
    private static final long VOXEL_FOG_HOLD_NS = 12_000_000_000L;

    /** 一个已拼进共享缓冲的区块/超级块：顶点偏移、面数和世界 AABB。 */
    private static final class MeshGpu {
        final LodVoxelMesher.Mesh mesh;
        int opaqueOffset;
        /** 水面段的起始顶点（玻璃紧随水面之后）。 */
        int waterOffset;
        final int opaqueFaces;
        final int waterFaces;
        final int glassFaces;
        final int paneFaces;
        /**
         * 混合管线实际要画的面数，从 {@link #waterOffset} 起：水 → 整块玻璃 →
         * 玻璃板。近处（shift0）玻璃板是真实薄片，可以和原版叠加；远处仍是整格。
         */
        final int glassDrawFaces;
        final AABB aabb;

        MeshGpu(LodVoxelMesher.Mesh mesh, int opaqueOffset, int waterOffset,
                int opaqueFaces, int waterFaces, int glassFaces, int paneFaces, boolean drawPane,
                double minX, double minY, double minZ,
                double maxX, double maxY, double maxZ) {
            this.mesh = mesh;
            this.opaqueOffset = opaqueOffset;
            this.waterOffset = waterOffset;
            this.opaqueFaces = opaqueFaces;
            this.waterFaces = waterFaces;
            this.glassFaces = glassFaces;
            this.paneFaces = paneFaces;
            this.glassDrawFaces = waterFaces + glassFaces + (drawPane ? paneFaces : 0);
            this.aabb = new AABB(minX, minY, minZ, maxX, maxY, maxZ);
        }
    }

    /** 上次重拼时的完成计数与半径：任一变化才需要重拼。 */
    private int voxelBuiltCompleted = -1;
    private int voxelBuiltRadius = -1;
    private int voxelBuiltChunkX = Integer.MIN_VALUE;
    private int voxelBuiltChunkZ = Integer.MIN_VALUE;
    private int voxelFrames;
    /** 内圈实时快照的轮询游标，保证每帧最多建一块但不会总饿死同一块。 */
    private int liveInnerCursor;
    /** 体素连续铺满的半径（方块）；0 表示没有可用的体素几何。高度场从它外缘接上。 */
    private float voxelCoverRadius;
    /**
     * 当前实际使用的 LOD 雾终点。跟着 {@link #voxelCoverRadius} 缓慢移动：
     * 覆盖变大时向外扩，覆盖缩小时立刻收回，避免地平线露出没有几何/没有雾的蓝带。
     */
    private float voxelFogRadius;
    /**
     * 当前正在显示的连续完整环数。新区块还没建好时覆盖会暂时变小，这时保留旧几何，
     * 只等后台补齐后再换 —— 否则远景会随着每一圈的补齐/失效反复重建、疯狂闪烁。
     */
    private int voxelDrawnOuterRing;
    /** 当前正在显示的远景超块完整环数（每环 64 方块）；缩小时同样保留旧几何。 */
    private int voxelDrawnFarOuterRing;
    /**
     * 独立的请求前沿（近圈/远景，单位=环）。完整环因为某一块永久缺失而卡住时，
     * 请求前沿仍会在后台队列空闲时继续向前推进，避免一块缺失把整片外圈饿死。
     * 只用于决定 {@code cache.get()} 排到第几环，不再参与「画不画」的判定。
     */
    private int voxelRequestRing;
    private int voxelFarRequestRing;
    /** 当前这份体素几何是按多大的目标半径拼出来的；配置缩小到比它小时要立刻放弃旧几何。 */
    private int voxelDrawnRadius;
    /** 上次拼几何时的缓存代次；换世界/维度/锚点后必须整份重拼。 */
    private int voxelBuiltGeneration;
    /** 当前正在显示的体素几何中心（方块坐标，64 对齐）。高度场中心也跟着它。 */
    private int voxelDrawnCenterX;
    private int voxelDrawnCenterZ;
    /**
     * 体素几何实际覆盖的世界方块矩形（右/下边界为开区间）。区块按 16 对齐、且覆盖
     * 是否完整按环判定，所以这个矩形通常不以相机为中心；高度场按这个矩形精确跳过，
     * 而不是用一个偏保守的半径在某些方向多叠十几格。{@code min > max} 表示没有几何。
     */
    private int voxelMinBlockX = 1;
    private int voxelMaxBlockX = 0;
    private int voxelMinBlockZ = 1;
    private int voxelMaxBlockZ = 0;
    /** 重拼时的区块网格暂存，避免每帧分配。 */
    private LodVoxelMesher.Mesh[] voxelMeshScratch = new LodVoxelMesher.Mesh[0];
    /** 上次真正上传的区块网格列表；完全相同时跳过整份顶点拷贝。 */
    private LodVoxelMesher.Mesh[] voxelDrawnMeshes = new LodVoxelMesher.Mesh[0];
    private int voxelDrawnMeshCount;

    private int rebuildIndex;
    private Slot geometry;
    /**
     * 共享的静态索引模式：第 k 格用 {@code 8k+{...}} 拼顶面和两面墙。
     * 所有 quad 槽位的顶点布局都是「每格 8 个顶点（顶面 + 两面墙）」，
     * 因此一份索引足够所有槽位复用。
     */
    private Dx12GpuBuffer quadIndexBuffer;
    private GpuBufferSlice.MappedView quadIndexView;
    private int quadIndexCells;
    /** 上次重建的时刻（{@link System#nanoTime()}），用于按墙上时间做重建冷却。 */
    private long lastBuildNanos;
    /**
     * 上次重建自身的耗时（纳秒）。
     *
     * <p>刚进世界时区块在后台陆续读完，{@code cachedChunks} 每帧都在变，固定 250ms 的
     * 冷却会让「采样十几万角点」的重建几乎连成一片（一次 200ms 以上），帧率掉到个位数。
     * 冷却时间取 {@code max(250ms, 本次耗时 × 4)}，把重建占用压到 25% 以内。
     */
    private long lastBuildCostNanos;

    /** 上次建网时的网格参数，任一变化都要重建。 */
    private int builtBase = -1;
    private int builtRadius = -1;
    /** 上次建网时的原版视距半径：坐标轴的细格段和它绑定，视距一改就得重建。 */
    private float builtVanillaInner = -1.0f;
    /** 上次建网时高度场内圈的实际半径（低空=原版视距，高空=完整块阵半径）。 */
    private float builtHeightInner = -1.0f;
    /** 上次建网时是否在高空补画原版内圈。 */
    private boolean builtDrawInner;
    /** 上次建网时坐标轴细格段的起点（体素外缘或原版视距圈）。 */
    private float builtFineStart = -1.0f;
    private int builtCellX = Integer.MIN_VALUE;
    private int builtCellZ = Integer.MIN_VALUE;
    /**
     * 上次建网时的列数据版本。用单调递增的版本号而不是缓存条目数：缓存满了之后
     * 条目数不再变化，高度场会永久冻结在第一次采样到的 47% 角点上。
     */
    private long builtColumnVersion = -1L;
    /** 上次建网的总角点数与有效角点数，用于「还有空洞时定期重试」。 */
    private int builtTotal;
    /**
     * 雾终点以内仍然采不到数据的角点数。
     *
     * <p>不能用 {@code builtTotal - builtKnown}：坐标轴是方的，四角在雾终点以外，
     * 未探索区域永远补不上，会把「补洞重试」变成每 30 秒一次的永久重建。只有
     * 相机 720 方块以内（真正看得见）的洞才值得重试。
     */
    private int builtVisibleHoles;
    /** 高度场重建次数与上次「补洞重试」的时刻。 */
    private int heightfieldBuilds;
    private long lastHeightRetryNanos;
    /**
     * 上次建网时有效采样的角点数（{@code -1} = 还没建过）。
     *
     * <p>为 0 说明整张网格一个角点都没采到（世界刚加载、区块还没进缓存），此时
     * {@link #builtCachedChunks} 之后即使不再变化，几何也会永久停在「全空」状态 ——
     * 日志里只有一条建网记录、已采样=0 就是这么来的。重建判据据此加一条定期重试。
     */
    private int builtKnown = -1;
    /** 上次建网时体素覆盖矩形（相对网格中心），变化也要重建高度场剔除区。 */
    private int builtVoxelMinX = 1;
    private int builtVoxelMaxX = 0;
    private int builtVoxelMinZ = 1;
    private int builtVoxelMaxZ = 0;

    /** 建网时复用的采样缓冲，避免每秒分配上万个 int。 */
    private int[] heightScratch = new int[0];
    private int[] colorScratch = new int[0];
    private int[] spikeScratch = new int[0];
    private int[] smoothScratch = new int[0];
    /** 单个角点的高度梯度暂存（x, z），避免每次建网分配。 */
    private final float[] gradientScratch = new float[2];

    private Dx12GpuBuffer uniformBuffer;
    private GpuBufferSlice.MappedView uniformView;
    private ByteBuffer uniformMapped;
    private int uniformSlotIndex;

    private boolean failureLogged;

    /** 首次真正进入 LOD 渲染时打一条日志，便于确认该功能在正式整合包里确实在跑。 */
    private boolean activeLogged;
    private boolean irisSkipLogged;
    private static volatile boolean irisLookupDone;
    private static volatile Method irisPackInUseQuickMethod;

    private long lastDiagnosticNanos;

    /** 体素诊断日志的节流时刻（与高度场重建解耦，站着不动也能看到体素状态）。 */
    private long lastVoxelDiagnosticNanos;

    /** 上次定时重试 missing 区块的时刻（{@link System#nanoTime()}）。 */
    private long lastVoxelRetryNanos;

    /** 体素专用管线（32B 顶点 + SRV t0）：首次调用 {@link #createVoxelPipeline} 时缓存。 */
    private final Map<Integer, Long> voxelPipelines = new HashMap<>();
    /** 玻璃体素管线：同样的着色器，开 alpha 混合、关深度写入。 */
    private final Map<Integer, Long> voxelGlassPipelines = new HashMap<>();
    /** 体素图集 SRV：原图集有 mip 时直接复用，否则使用 CPU 生成的带 mip 副本。 */
    private Dx12GpuTextureView voxelAtlasMipView;
    /** 自建 mip 图集的纹理（复用原图集时为 null）。 */
    private Dx12GpuTexture voxelAtlasMipTexture;
    /** 生成 SRV 所对应的原版图集纹理；资源重载后对象会变，需要重建。 */
    private GpuTexture voxelAtlasSource;
    /** 首次绑定图集时打一条日志，之后不再重复。 */
    private boolean voxelAtlasViewLogged;
    /** 图集尚未就绪的错误只记录第一次，避免启动阶段刷屏。 */
    private boolean voxelAtlasErrorLogged;

    /**
     * P0：原版深度覆盖遮罩（R8_UNORM）。原版已经画过的像素写 0，天空/空洞写 1。
     * 体素像素着色器采样它，0 就 discard —— 等价于 Voxy 的 stencil，但主深度是
     * D32_FLOAT 没有 stencil，所以用一张独立颜色目标模拟。
     */
    private Dx12GpuTexture coverageMaskTexture;
    private Dx12GpuTextureView coverageMaskView;
    private int coverageMaskWidth;
    private int coverageMaskHeight;
    /** 遮罩 pass 对应的原版深度纹理；主渲染目标重建后需要重建 SRV。 */
    private Dx12GpuTexture coverageDepthSource;
    private Dx12GpuTextureView coverageDepthView;
    /** 全屏「深度 → 覆盖遮罩」管线（颜色格式固定 R8_UNORM）。 */
    private long coverageMaskPipeline;
    /** 首次启用遮罩时打一条日志，确认接缝方案真的生效。 */
    private boolean coverageMaskLogged;

    /** 角点输入（int height + int rgb）：UPLOAD 堆，作为 compute 的 t0 只读。 */
    private Dx12GpuBuffer cornerBuffer;
    private GpuBufferSlice.MappedView cornerView;
    private ByteBuffer cornerData;
    private int cornerCapacity;

    /** 坐标轴（int 方块偏移）：UPLOAD 堆，作为 compute 的 t1 只读。 */
    private Dx12GpuBuffer axisBuffer;
    private GpuBufferSlice.MappedView axisView;
    private ByteBuffer axisData;
    private int axisCapacity;

    private long computePipeline;
    /** compute 建网任一环节失败后永久回退 CPU 路径，不再重试。 */
    private boolean computeFailed;

    private Dx12LodRenderer() {
    }

    public static Dx12LodRenderer getInstance() {
        return INSTANCE;
    }

    /**
     * Iris shader packs (e.g. Sundial) own the main target/depth pipeline and
     * their DH shaders; the legacy gl4dx12 voxel-LOD pass is not compatible
     * with that pipeline and would overwrite near terrain. Skip it while an
     * Iris shader pack is active (Iris off/Blaze3D keeps the voxel LOD).
     */
    private static boolean irisShaderPackActive() {
        if (!irisLookupDone) {
            synchronized (Dx12LodRenderer.class) {
                if (!irisLookupDone) {
                    Method method = null;
                    if (FabricLoader.getInstance().isModLoaded("iris")) {
                        try {
                            Class<?> iris = Class.forName("net.irisshaders.iris.Iris");
                            method = iris.getMethod("isPackInUseQuick");
                        } catch (Throwable ignored) {
                        }
                    }
                    irisPackInUseQuickMethod = method;
                    irisLookupDone = true;
                }
            }
        }
        Method method = irisPackInUseQuickMethod;
        if (method == null) {
            return false;
        }
        try {
            return Boolean.TRUE.equals(method.invoke(null));
        } catch (Throwable ignored) {
            return false;
        }
    }

    public void renderFrame() {
        if (!Dx12Config.getInstance().isLodActive() || !Dx12Device.isInitialized()) {
            return;
        }
        if (irisShaderPackActive()) {
            if (!this.irisSkipLogged) {
                this.irisSkipLogged = true;
                LOGGER.info("[lod] Iris shaderpack active; skipping gl4dx12 voxel LOD (Iris/DH owns far terrain)");
            }
            return;
        }
        Minecraft minecraft = Minecraft.getInstance();
        ClientLevel level = minecraft.level;
        if (level == null || minecraft.gameRenderer == null) {
            return;
        }
        // 绑定当前存档的 region 目录（只比路径，不做 IO）
        LodRegionCache.getInstance().prepare(level);
        Dx12CommandEncoderBackend encoder = Dx12Device.sharedEncoder();
        if (encoder == null) {
            return;
        }
        RenderTarget target = minecraft.gameRenderer.mainRenderTarget();
        GpuTexture colorTexture = target.getColorTexture();
        GpuTexture depthTexture = target.getDepthTexture();
        if (!(colorTexture instanceof Dx12GpuTexture color)
            || !(depthTexture instanceof Dx12GpuTexture depth)) {
            return;
        }
        int width = color.getWidth(0);
        int height = color.getHeight(0);
        if (width <= 0 || height <= 0) {
            return;
        }
        GameRenderState renderState = minecraft.gameRenderer.gameRenderState();
        LevelRenderState levelState = renderState == null ? null : renderState.levelRenderState;
        CameraRenderState camera = levelState == null ? null : levelState.cameraRenderState;
        if (camera == null || camera.pos == null) {
            return;
        }
        if (!this.activeLogged) {
            this.activeLogged = true;
            LOGGER.info("[lod] 远视距 LOD 已启用：distance={} quality={} 构建={}",
                Dx12Config.getInstance().getLodDistance(),
                Dx12Config.getInstance().getLodQuality(), buildInfo());
        }
        long frameStartNs = System.nanoTime();
        try {
            execute(encoder, minecraft, level, color, depth, width, height,
                camera, renderState, levelState);
            this.failureLogged = false;
        } catch (Throwable t) {
            if (!this.failureLogged) {
                this.failureLogged = true;
                LOGGER.error("[lod] 执行远视距 LOD 失败，本帧跳过", t);
            }
        }
        // LOD 自身 CPU 耗时（平滑）。和诊断行的 帧= 对比：帧远大于 LOD 说明卡在
        // GPU/原版；LOD 接近帧说明瓶颈在我们自己的录制/选择循环。
        double lodMs = (System.nanoTime() - frameStartNs) / 1_000_000.0;
        this.lodCpuMs = this.lodCpuMs <= 0.0 ? lodMs : this.lodCpuMs * 0.9 + lodMs * 0.1;
    }

    /** 读取 processResources 展开进 jar 的构建信息；老 jar 里没有该文件时返回 "?"。 */
    private static String buildInfo() {
        try (java.io.InputStream in = Dx12LodRenderer.class
                .getResourceAsStream("/dx12-build.properties")) {
            if (in == null) {
                return "?";
            }
            java.util.Properties props = new java.util.Properties();
            props.load(in);
            return props.getProperty("commit", "?") + " 构建于 " + props.getProperty("built", "?");
        } catch (Throwable t) {
            return "?";
        }
    }

    private void execute(Dx12CommandEncoderBackend encoder, Minecraft minecraft, ClientLevel level,
                         Dx12GpuTexture color, Dx12GpuTexture depth, int width, int height,
                         CameraRenderState camera, GameRenderState renderState,
                         LevelRenderState levelState) {
        long ctx = encoder.nativeHandle();
        Dx12Config config = Dx12Config.getInstance();
        // quality 只决定近处格宽（网格密度），远处按坐标轴分段放宽
        int quality = Math.clamp(config.getLodQuality(), 0, 2);
        int base = quality == 0 ? 16 : quality == 1 ? 8 : 4;
        int radiusBlocks = Math.clamp(config.getLodDistance() * 16, 256, MAX_RADIUS_BLOCKS);
        // 几何只铺到雾终点外侧一点：更远的格子被雾完全盖住，铺出去只是白占环数预算。
        int geomRadius = Math.min(radiusBlocks,
            Math.max(256, Math.round(LOD_GEOMETRY_RADIUS_BLOCKS)));

        int cameraBlockX = Mth.floor(camera.pos.x);
        int cameraBlockZ = Mth.floor(camera.pos.z);
        // 相机所在的 64 方块格。高度场中心最终不一定用它：体素几何还停在旧中心
        // 时（覆盖只增不减），高度场也跟着停在旧中心，避免相机每跨 64 方块就
        // 白白重采样一次整张远景。
        int snap = Math.max(base, 64);
        int snapCenterX = Math.floorDiv(cameraBlockX, snap) * snap;
        int snapCenterZ = Math.floorDiv(cameraBlockZ, snap) * snap;

        int renderDistance = Math.max(2, minecraft.options.renderDistance().get());
        // 原版实际提交的是以「相机所在区块」为中心的 (2*rd+1) 方块块阵，不是以相机
        // 坐标为中心的圆/方。以前用 renderDistance*16 当半径（相机居中），方阵四角
        // 比它远 16 格：高度场在四个角直接画进原版方阵内部，插值出来的粗面把真方块
        // 盖住 —— 这就是近处那道「切进去」的斜面（穿模）。这里用精确的区块对齐矩形。
        int cameraChunkX = Math.floorDiv(cameraBlockX, 16);
        int cameraChunkZ = Math.floorDiv(cameraBlockZ, 16);
        int vanillaMinX = (cameraChunkX - renderDistance) * 16;
        int vanillaMaxX = (cameraChunkX + renderDistance + 1) * 16;
        int vanillaMinZ = (cameraChunkZ - renderDistance) * 16;
        int vanillaMaxZ = (cameraChunkZ + renderDistance + 1) * 16;
        // 深度接缝仍按最远边取半径：LOD 与原版共用同一套深度映射。
        float vanillaInner = (renderDistance + 1) * 16.0f;
        // 先刷新内圈实时体素（玩家刚改的方块），再重建/选择体素网格。
        refreshLiveInnerChunks(level, cameraChunkX, cameraChunkZ, renderDistance);
        // 体素 LOD 占住原版视距外最近的一圈，高度场从它外缘开始。
        int voxelRadius = Math.min(VOXEL_RADIUS_BLOCKS, radiusBlocks);
        if (quality >= 2) {
            // 近圈（1 方块精度）半径：默认 768，可配置。几何进显存后余量很足，
            // 640→768 让 640~768 这一圈也从 2 方块升级成 1 方块。
            voxelRadius = Math.min(voxelRadius,
                Math.max(384, Math.min(1024, config.getLodNearDetail())));
        }
        // 必须和 64 方块超块边界对齐：近圈方阵按超块切分，半径不是 64 的整数倍时
        // 近圈和远景会有一圈既重叠又对不齐的接缝（z-fighting + 漏缝）。
        voxelRadius = (voxelRadius >> 6) << 6;
        if (voxelRadius <= vanillaInner) {
            // LOD 整个落在原版视距圈里，体素没有存在的意义
            voxelRadius = 0;
        }
        // 体素内圈永远不补：原版区块在任何高度都由原版自己画（SectionOcclusionGraph
        // 的垂直遍历已放宽到整个世界高度）。以前按「离地高度」开关内圈，在丘陵/城市
        // 里几乎一直是开的，体素和真区块大面积重叠、深度只差几个百分点，逐帧互相
        // 覆盖 —— 就是「真区块还在、LOD 还留着」的闪烁和穿模。
        updateVoxelMesh(ctx, cameraBlockX, cameraBlockZ, voxelRadius, renderDistance,
            geomRadius, level.getMinY(), level.getMaxY());
        logVoxelDiagnostic(voxelRadius, camera.cullFrustum);
        // 高度场只在原版方阵之外兜底：它的角点取的是楼顶/树冠高度，在建筑群边缘
        // 会从楼顶直接斜拉到街面，近处就是一道几十格高的「布帘」。方阵内部完全
        // 交给原版真区块（任何高度都由原版画），体素从视距圈外接管。
        boolean heightInnerDraw = false;
        // 高度场中心：有体素几何时跟着体素几何的中心走。体素覆盖只增不减，
        // 所以相机在覆盖矩形内走动时中心不动，远景不会因为跨 64 方块而重采样；
        // 等体素几何真正换中心（或关闭）时再一起换。
        // 但视距很短时不能让中心落后太远，否则前方的远景会被截掉，所以加一个
        // 与视距成比例的滞回上限。
        int centerX;
        int centerZ;
        // 中心滞回上限必须跟着几何半径走：几何只铺到 geomRadius，中心一旦落后超过
        // 一小截，相机前方的远景就会被整片截掉。以前按 radiusBlocks/8 = 2048 算，
        // 几何半径收到 828 后这个滞后量足以把可见地形全部推出视野。
        int maxLag = Math.max(64, geomRadius / 4);
        if (this.voxelFaceCount > 0
            && Math.abs(cameraBlockX - this.voxelDrawnCenterX) <= maxLag
            && Math.abs(cameraBlockZ - this.voxelDrawnCenterZ) <= maxLag) {
            centerX = this.voxelDrawnCenterX;
            centerZ = this.voxelDrawnCenterZ;
        } else {
            centerX = snapCenterX;
            centerZ = snapCenterZ;
        }
        // 原版实际提交的是一条以相机区块为中心的 (2*renderDistance+1) 方块块阵，
        // 最大能到相机外 (renderDistance+1)*16 格；补内圈时要用这个更大的方形，
        // 否则 5×5 区块的四个边角仍会留下一圈 8~16 格的洞。
        float heightInner = vanillaInner;
        // 坐标轴细格段从原版视距圈内侧一格宽处开始；圈外保持细格。
        int fineStart = Math.max(0, (int) vanillaInner - 16);
        // 高度场要跳过两块区域：原版视距圈（方形）和体素实际覆盖的区块矩形。
        // 矩形可能不以相机为中心，所以不能只用一个半径 —— 那只能取并集，某些方向
        // 会多叠十几格粗地形，把刚画好的体素面盖住。
        int voxelMinX = this.voxelMaxBlockX > this.voxelMinBlockX
            ? this.voxelMinBlockX - centerX : 1;
        int voxelMaxX = this.voxelMaxBlockX > this.voxelMinBlockX
            ? this.voxelMaxBlockX - centerX : 0;
        int voxelMinZ = this.voxelMaxBlockZ > this.voxelMinBlockZ
            ? this.voxelMinBlockZ - centerZ : 1;
        int voxelMaxZ = this.voxelMaxBlockZ > this.voxelMinBlockZ
            ? this.voxelMaxBlockZ - centerZ : 0;

        // 后台陆续读到新区块时才需要定时重建；站着不动且没有新数据就不重建，
        // 免得每 250ms 白采样一次十几万个角点造成卡顿。
        LodRegionCache cache = LodRegionCache.getInstance();
        long columnVersion = cache.columnVersion();
        long now = System.nanoTime();
        boolean cooldownReady = now - this.lastBuildNanos
            > Math.max(REBUILD_COOLDOWN_MS * 1_000_000L, this.lastBuildCostNanos * 4L);
        // 补洞重试：仍有角点采不到（未生成区块或临时读失败）且后台已空闲时，
        // 每 30 秒重建一次。MISSING_TTL 是 15 秒，30 秒足够让「当时读不到、
        // 现在已经落盘」的区块重新进队列；否则高度场会永久停在第一次的 47% 覆盖率。
        boolean holesRemain = this.builtVisibleHoles > 0;
        boolean retryHoles = holesRemain && cache.pendingCount() == 0
            && now - this.lastHeightRetryNanos > HEIGHTFIELD_RETRY_NS;
        boolean rebuild = HEIGHTFIELD_ENABLED && (this.geometry == null
            || base != this.builtBase
            || radiusBlocks != this.builtRadius
            || vanillaInner != this.builtVanillaInner
            || heightInner != this.builtHeightInner
            || heightInnerDraw != this.builtDrawInner
            || fineStart != this.builtFineStart
            || centerX != this.builtCellX
            || centerZ != this.builtCellZ
            || voxelMinX != this.builtVoxelMinX
            || voxelMaxX != this.builtVoxelMaxX
            || voxelMinZ != this.builtVoxelMinZ
            || voxelMaxZ != this.builtVoxelMaxZ
            // 列数据版本单调递增：任何一次读盘完成（含确认无数据）都会触发重建。
            || (cooldownReady && columnVersion != this.builtColumnVersion)
            // 还有区块在排队读盘：第一次采样几乎全是 miss，pending 归零前持续重建，
            // 让地形一圈圈长出来。
            || (cooldownReady && cache.pendingCount() > 0)
            // 上一次建网一个角点都没采到（刚进世界、区块还没就绪）：不重试就永远空着
            || (cooldownReady && this.builtTotal > 0 && this.builtKnown == 0)
            || (cooldownReady && retryHoles));
        // 总体节流：某些字段（例如 voxel 矩形随体素重建刷新）可能每帧都变，
        // 高度场没必要 110 次/秒重建一次。远景高度场 10 次/秒足够，且能避免
        // 每帧重建导致的边缘闪烁/GPU 缓冲 churn。
        if (rebuild && this.geometry != null
            && now - this.lastBuildNanos < 100_000_000L) {
            rebuild = false;
        }
        if (rebuild) {
            long buildStart = System.nanoTime();
            this.heightfieldBuilds++;
            rebuildGeometry(ctx, level, centerX, centerZ, geomRadius, base,
                fineStart, vanillaMinX, vanillaMaxX, vanillaMinZ, vanillaMaxZ,
                voxelMinX, voxelMaxX, voxelMinZ, voxelMaxZ,
                cameraBlockX, cameraBlockZ);
            this.lastBuildCostNanos = System.nanoTime() - buildStart;
            this.lastBuildNanos = System.nanoTime();
            this.lastHeightRetryNanos = this.lastBuildNanos;
            this.builtBase = base;
            this.builtRadius = radiusBlocks;
            this.builtVanillaInner = vanillaInner;
            this.builtHeightInner = heightInner;
            this.builtDrawInner = false;
            this.builtFineStart = fineStart;
            this.builtCellX = centerX;
            this.builtCellZ = centerZ;
            this.builtVoxelMinX = voxelMinX;
            this.builtVoxelMaxX = voxelMaxX;
            this.builtVoxelMinZ = voxelMinZ;
            this.builtVoxelMaxZ = voxelMaxZ;
            this.builtColumnVersion = columnVersion;
        }

        Slot slot = this.geometry;
        boolean hasHeightfield = slot != null
            && (slot.quadMode ? this.quadIndexBuffer != null : slot.indexCount > 0);

        long pipeline = pipelineFor(color.getFormat().ordinal());
        if (pipeline == 0L) {
            return;
        }

        // 投影必须和原版世界共用同一套深度映射。
        //
        // 原版 {@code Projection.getMatrix} 把 zNear/zFar 交换后才喂给 setPerspective，
        // 也就是反向 Z：离得越近深度越大，d 处的深度约为 zNear / d。之前这里写的是普通
        // 透视（近平面 0.05、远平面几千），远景顶点深度全程接近 1，而原版地形只有 0 附近，
        // {@code GREATER_THAN_OR_EQUAL} 永远成立 —— 远景于是盖住所有近处地形，完全没有遮挡。
        //
        // 这里直接把深度改成 {@code depth = k / d}（第三行清成 m22 = 0、m32 = k，w 仍等于
        // 视距）：深度随距离严格单调，所以 LOD 自己之间也有正确的前后关系，远处的深度也
        // 不会退化成 0 而整片 z-fighting。k 按原版在 LOD 起始圈上的深度取，接缝处两边
        // 深度相等，近处方块地形依旧能正常遮住后面的 LOD。
        float far = Math.max(camera.depthFar, radiusBlocks * 1.6f);
        float zNear = 0.05f;
        // 接缝只跟原版视距绑定：体素覆盖会一圈圈长大，不能让它影响深度映射。
        float seamDistance = Math.max(vanillaInner, zNear * 4.0f);
        float depthScale = zNear * Math.clamp((camera.depthFar - seamDistance) / camera.depthFar,
            0.2f, 1.0f);
        Matrix4f projection = new Matrix4f().setPerspective(
            fovY(camera.projectionMatrix), aspect(camera.projectionMatrix), zNear, far, true);
        projection.m22(0.0f);
        projection.m32(depthScale);
        float[] viewProj = new float[16];
        Dx12ShaderPackRenderer.applyCameraBob(projection, camera, renderState)
            .mul(camera.viewRotationMatrix)
            .get(viewProj);
        // 高度场已经彻底关闭（HEIGHTFIELD_ENABLED=false），不再需要把它的深度压到 0。
        // 接缝改由像素级原版覆盖遮罩处理，见 {@link #renderCoverageMask}。
        float[] heightViewProj = viewProj;

        // 雾不再在 720 方块处吞掉远景（那是之前「看不到远处」的根因），但也不能
        // 完全关闭：几何只铺到 2048，再往外是天空/虚空，硬切边会随相机移动闪成
        // 一条蓝带。这里只让最后 25% 淡出到天空色，近景/中景仍保持原色。
        //
        // 雾终点还必须跟着「实际连续铺满」的半径走：面数预算/地图边界让远景停在
        // 1920 时，固定 2048 的雾会让 1920~1945 一段既没有几何也没有雾，地平线
        // 上留下一条天空蓝带。LodFogRange 负责取较小值，这里再做每帧 8 格的缓动，
        // 避免环数一跳雾墙就整体前后跳一下。
        float fogTarget = LodFogRange.far(this.voxelCoverRadius, geomRadius);
        if (this.voxelFogHoldUntilNanos != 0L) {
            // 覆盖长回到当前雾距的 90% 就提前解除保持；超时（12s）强制解除，
            // 防止世界真的没数据时永远维持一个没有几何的大视距。
            if (this.voxelCoverRadius >= this.voxelFogRadius * 0.9f
                || System.nanoTime() >= this.voxelFogHoldUntilNanos) {
                this.voxelFogHoldUntilNanos = 0L;
            }
        }
        boolean fogHold = this.voxelFogHoldUntilNanos != 0L;
        if (this.voxelFogRadius <= 0.0f) {
            this.voxelFogRadius = fogTarget;
        } else if (fogTarget < this.voxelFogRadius && fogHold) {
            // 缓存刚被清空、网格还在重建：保持当前雾距，不要把远景收成一堵白墙。
            // 重建期间覆盖半径从 0 一路长回来，等它追上再恢复正常的收缩逻辑。
        } else if (fogTarget < this.voxelFogRadius) {
            // 覆盖变小时每帧最多收 16 格，不再一帧跳到新值：后台补网格的瞬间
            // 覆盖算小了一次，雾就整段收进来、下一帧又推回去，看起来像远景被
            // 重新加载。慢慢收能把这种瞬态抹平；真正的边界仍在几帧内对齐。
            this.voxelFogRadius = Math.max(fogTarget, this.voxelFogRadius - 16.0f);
        } else {
            // 覆盖变大时缓慢外扩，避免雾墙整段跳出去。
            this.voxelFogRadius = Math.min(fogTarget, this.voxelFogRadius + 8.0f);
        }
        float fogFar = this.voxelFogRadius;
        // 只在最外缘做很窄的一段淡出（95% → 100%），而不是以前 75% → 105% 的
        // 一大片雾带。远景体素是真实方块，没必要提前 500 格就开始灰掉；最外圈
        // 收边让它在几何半径处刚好淡到天空色，接缝只剩很薄的一条。
        float fogStart = fogFar * 0.95f;
        float fogEnd = fogFar;
        int uniformOffset = writeUniforms(heightViewProj, camera, renderState, levelState,
            fogStart, fogEnd, centerX, centerZ, level.getSeaLevel());
        // 图集 mip 副本必须在 render pass 之外上传（writeToTexture 会录制拷贝命令），
        // 否则拷贝会落在 pass 里导致 native 报错、整帧 LOD 被跳过。
        long voxelAtlas = ensureVoxelAtlasView(encoder, minecraft);

        // P0：先按原版深度生成逐像素覆盖遮罩（Voxy stencil 的等价物）。
        // 必须在体素 pass 之前、且在图集上传之后；采样深度和写遮罩都是独立 pass。
        long coverageMask = ensureCoverageMask(depth, width, height);
        if (coverageMask == 0L) {
            // 没有遮罩就无法保证原版赢，宁可本帧不画 LOD，也不要接缝闪烁/穿模。
            return;
        }
        renderCoverageMask(ctx, width, height);

        // GPU 可见性剔除：compute 不能录在 render pass 里，所以在 pass 之前先做
        // 「清计数 → 逐区块视锥剔除 + 参数压实」。pass 里只发 ExecuteIndirect。
        // 不再把体素整体后退 4 格：深度和原版完全一致，重叠像素由覆盖遮罩丢弃。
        float[] voxelViewProj = viewProj;
        boolean gpuCull = !this.voxelCullFailed && this.voxelCullEntryCount > 0
            && this.voxelCullPipeline != 0L;
        // HZB 双 pass：先把近圈画进深度，再用它的最小深度网格剔远景。
        // 需要剔除管线、深度 SRV 和开关同时可用；任何一项不满足就走旧的单 pass。
        boolean hzb = gpuCull
            && config.getHzb() == 1
            && !this.hzbDisabled
            && this.coverageDepthView != null
            && !this.coverageDepthView.isClosed();
        float cameraX = (float) camera.pos.x;
        float cameraY = (float) camera.pos.y;
        float cameraZ = (float) camera.pos.z;
        if (gpuCull) {
            // 剔除条目是世界坐标，ViewProj 只含旋转/投影：必须传相机坐标做原点。
            // 传缓存锚点会让玩家离开原点后整片近景被当成“在相机背后”剔掉。
            dispatchVoxelCullClear(ctx, 3);
            dispatchVoxelCull(ctx, voxelViewProj, cameraX, cameraY, cameraZ,
                hzb ? VOXEL_CULL_MODE_INNER : VOXEL_CULL_MODE_ALL, 0);
            gpuCull = !this.voxelCullFailed;
            if (!gpuCull) {
                hzb = false;
            }
        }

        Dx12Native.dx12BeginRenderPass(ctx, new long[]{color.handle()}, new int[]{0},
            new byte[]{0}, null, depth.handle(), 0, (byte) 0, 0.0, 0, 0, width, height);
        try {
            // 高度场先画：高空补内圈时它是体素内圈的兜底，必须先于体素绘制。
            // 同一位置的体素面深度相同，后画的体素用 GREATER_EQUAL 覆盖高度场；
            // 反过来先画体素、后画高度场，粗格高度场会把真方块内圈盖掉。
            // 高度场是铺在 SeaLevel+8 附近的一层“地板背景”。相机在它下面时（贴地/
            // 街道高度）这层会跑到头顶变成一整片绿色天花板 —— 所以只在相机高于它
            // 时才画：高空俯视时它是缺失区块的地板，贴地时完全隐藏，由原版/体素负责。
            boolean heightfieldVisible = HEIGHTFIELD_ENABLED && hasHeightfield
                && camera.pos.y > level.getSeaLevel() + 9.0;
            if (heightfieldVisible) {
                Dx12Native.dx12SetPipeline(ctx, pipeline, true);
                Dx12Native.dx12SetVertexBuffer(ctx, 0, slot.vertexBuffer.handle(), 0L, VERTEX_STRIDE);
                pushUniform(ctx, uniformOffset);
                if (slot.quadMode) {
                    // 索引数由 compute 写进参数缓冲：主线程不回读，GPU 说画多少就画多少。
                    Dx12Native.dx12SetIndexBuffer(ctx, this.quadIndexBuffer.handle(), 1);
                    Dx12Native.dx12DrawIndexedIndirect(ctx, slot.argsBuffer.handle(), 0L, 1);
                } else {
                    Dx12Native.dx12SetIndexBuffer(ctx, slot.indexBuffer.handle(), 1);
                    Dx12Native.dx12DrawIndexed(ctx, slot.indexCount, 1, 0, 0, 0);
                }
            }
            // 体素 LOD：顶点坐标是「世界坐标 − 锚点」，所以参考中心传锚点，
            // 和高度场（相对网格中心）用的 uniform 不是同一个槽位。
            // 这里有三个限制：
            //  1. 只画不透明：遮挡剔除需要真实深度，玻璃不写深度；
            //  2. 内圈先画（HZB 关闭时就是全部），用它的深度建第一张网格；
            //  3. 玻璃留到所有不透明之后统一画，否则会被后画的不透明盖掉染色。
            drawVoxelRing(ctx, camera, renderState, levelState,
                color.getFormat().ordinal(), level.getSeaLevel(), voxelViewProj,
                fogStart, fogEnd, coverageMask, voxelAtlas, gpuCull,
                true, !hzb, true, false);
            if (!hzb) {
                // 单 pass：不透明画完就画两套玻璃。
                drawVoxelRing(ctx, camera, renderState, levelState,
                    color.getFormat().ordinal(), level.getSeaLevel(), voxelViewProj,
                    fogStart, fogEnd, coverageMask, voxelAtlas, gpuCull,
                    true, false, false, true);
                drawVoxelRing(ctx, camera, renderState, levelState,
                    color.getFormat().ordinal(), level.getSeaLevel(), voxelViewProj,
                    fogStart, fogEnd, coverageMask, voxelAtlas, gpuCull,
                    false, true, false, true);
            }
        } finally {
            Dx12Native.dx12EndRenderPass(ctx);
        }

        // 近圈外圈 pass：用「内圈 + 原版」的深度剔 192 格以外的近圈区块。
        // 网格构建失败时退纯视锥，绝不能让外圈整块消失（那就是闪洞）。
        if (hzb) {
            boolean grid = buildHzbGrid(ctx, width, height);
            dispatchVoxelCull(ctx, voxelViewProj, cameraX, cameraY, cameraZ,
                grid ? VOXEL_CULL_MODE_OUTER_HZB : VOXEL_CULL_MODE_OUTER, 0);
            boolean outerGpu = !this.voxelCullFailed;
            copyCullCounters(ctx, this.voxelCullReadbackOuter);
            Dx12Native.dx12BeginRenderPass(ctx, new long[]{color.handle()}, new int[]{0},
                new byte[]{0}, null, depth.handle(), 0, (byte) 0, 0.0, 0, 0, width, height);
            try {
                // 外圈不透明。dispatch 失败时退回 CPU 列表并画「全部剩余」，
                // 内圈会重复画一次，但同深度同颜色，比留洞好。
                drawVoxelRing(ctx, camera, renderState, levelState,
                    color.getFormat().ordinal(), level.getSeaLevel(), voxelViewProj,
                    fogStart, fogEnd, coverageMask, voxelAtlas, outerGpu,
                    !outerGpu, true, true, false);
                if (!outerGpu) {
                    drawVoxelRing(ctx, camera, renderState, levelState,
                        color.getFormat().ordinal(), level.getSeaLevel(), voxelViewProj,
                        fogStart, fogEnd, coverageMask, voxelAtlas, false,
                        true, false, false, true);
                    drawVoxelRing(ctx, camera, renderState, levelState,
                        color.getFormat().ordinal(), level.getSeaLevel(), voxelViewProj,
                        fogStart, fogEnd, coverageMask, voxelAtlas, false,
                        false, true, false, true);
                }
            } finally {
                Dx12Native.dx12EndRenderPass(ctx);
            }
            if (outerGpu) {
                // 远景 pass：网格重建一次，这次包含「内圈 + 近圈外圈」。
                // 远景的遮挡判定因此和「只剔远景」的旧方案一样准，而近圈外圈
                // 已经先被内圈剔过一轮，两边都拿到了收益。
                boolean grid2 = buildHzbGrid(ctx, width, height);
                // 只清远景计数：近圈玻璃要留到最后一个 pass 才画，清掉就没水了。
                dispatchVoxelCullClear(ctx, 2);
                dispatchVoxelCull(ctx, voxelViewProj, cameraX, cameraY, cameraZ,
                    grid2 ? VOXEL_CULL_MODE_FAR_HZB : VOXEL_CULL_MODE_FAR, 0);
                boolean farGpu = !this.voxelCullFailed;
                Dx12Native.dx12BeginRenderPass(ctx, new long[]{color.handle()}, new int[]{0},
                    new byte[]{0}, null, depth.handle(), 0, (byte) 0, 0.0, 0, 0, width, height);
                try {
                    // 先远景不透明，再所有玻璃（近圈 + 远景）：透明必须在全部不透明之后。
                    drawVoxelRing(ctx, camera, renderState, levelState,
                        color.getFormat().ordinal(), level.getSeaLevel(), voxelViewProj,
                        fogStart, fogEnd, coverageMask, voxelAtlas, farGpu,
                        !farGpu, true, true, false);
                    drawVoxelRing(ctx, camera, renderState, levelState,
                        color.getFormat().ordinal(), level.getSeaLevel(), voxelViewProj,
                        fogStart, fogEnd, coverageMask, voxelAtlas, farGpu,
                        true, false, false, true);
                    drawVoxelRing(ctx, camera, renderState, levelState,
                        color.getFormat().ordinal(), level.getSeaLevel(), voxelViewProj,
                        fogStart, fogEnd, coverageMask, voxelAtlas, farGpu,
                        false, true, false, true);
                } finally {
                    Dx12Native.dx12EndRenderPass(ctx);
                }
            }
        }

        // 把本帧的绘制条数复制到 READBACK 缓冲：5 秒诊断回读一次即可，
        // 16B 的拷贝对帧时间没有影响，也不需要停帧等 GPU。
        copyCullCounters(ctx, this.voxelCullReadback);
        if (!hzb) {
            copyCullCounters(ctx, this.voxelCullReadbackOuter);
        }
    }

    /**
     * 画一个环带的体素：设置管线/顶点/索引/描述符，然后发间接绘制。
     *
     * <p>{@code gpuCull=true} 时条数来自 compute 压实的计数缓冲（内圈、近圈外圈/远景
     * 各一套参数缓冲），{@code false} 时退回 CPU 视锥筛选 + 手写间接参数。
     * 分阶段画是 HZB 的前提：后一阶段的遮挡判定必须看到前一阶段已经画好的深度。
     */
    private void drawVoxelRing(long ctx, CameraRenderState camera, GameRenderState renderState,
                               LevelRenderState levelState, int colorFormat, int seaLevel,
                               float[] voxelViewProj, float fogStart, float fogEnd,
                               long coverageMask, long voxelAtlas, boolean gpuCull,
                               boolean nearRing, boolean farRing,
                               boolean drawOpaque, boolean drawGlass) {
        Dx12GpuBuffer voxelBuffer = this.voxelVertexBuffers[this.voxelVertexSlot];
        if (voxelBuffer == null || this.voxelIndexBuffer == null) {
            return;
        }
        this.voxelOpaqueDraws.clear();
        this.voxelGlassDraws.clear();
        if (!gpuCull) {
            // 回退路径：CPU 视锥筛选 + 逐区块写参数。
            Frustum frustum = camera.cullFrustum;
            for (MeshGpu gpu : this.voxelDrawnGpu) {
                // 近圈按 16 宽区块、远景按 64 宽超块；和剔除着色器的判断一致。
                boolean near = gpu.aabb.maxX - gpu.aabb.minX <= 16.5;
                if (near ? !nearRing : !farRing) {
                    continue;
                }
                if (frustum != null && !frustum.isVisible(gpu.aabb)) {
                    continue;
                }
                if (gpu.opaqueFaces > 0) {
                    this.voxelOpaqueDraws.add(gpu);
                }
                if (gpu.glassDrawFaces > 0) {
                    this.voxelGlassDraws.add(gpu);
                }
            }
        }
        boolean hasOpaque = gpuCull || !this.voxelOpaqueDraws.isEmpty();
        boolean hasGlass = gpuCull || !this.voxelGlassDraws.isEmpty();
        if (!(drawOpaque && hasOpaque) && !(drawGlass && hasGlass)) {
            return;
        }
        LodVoxelCache voxelCache = LodVoxelCache.getInstance();
        int voxelUniform = writeUniforms(voxelViewProj, camera, renderState, levelState,
            fogStart, fogEnd, voxelCache.anchorX(), voxelCache.anchorZ(), seaLevel);
        // 远景用另一套参数缓冲和计数槽（[2]=不透明、[3]=玻璃）：同一个缓冲既被
        // 近圈绘制读取又被远景 compute 写入，分开才能完全避开读写冒险。
        boolean farArgs = gpuCull && farRing && !nearRing;
        long opaqueArgs = farArgs ? this.voxelFarOpaqueArgsGpu.handle()
            : this.voxelOpaqueArgsGpu.handle();
        long glassArgs = farArgs ? this.voxelFarGlassArgsGpu.handle()
            : this.voxelGlassArgsGpu.handle();
        long counterOffset = farArgs ? 8L : 0L;

        if (drawOpaque && hasOpaque) {
            long voxelPipeline = voxelPipelineFor(colorFormat);
            if (voxelPipeline != 0L) {
                Dx12Native.dx12SetPipeline(ctx, voxelPipeline, true);
                Dx12Native.dx12SetVertexBuffer(ctx, 0, voxelBuffer.handle(),
                    0L, VOXEL_VERTEX_STRIDE);
                Dx12Native.dx12SetIndexBuffer(ctx, this.voxelIndexBuffer.handle(), 1);
                // 图集 SRV 可用时推 CBV+SRV 两条；不可用时只推 CBV。
                // 不能先调 pushUniform 再调 pushVoxelTexture：native 侧每次
                // dx12PushDescriptors 都会写一条新的 descriptor table，两次调用
                // 互相覆盖导致 SRV 槽位错乱。pushVoxelTexture 本身已带 CBV。
                if (voxelAtlas != 0L) {
                    pushVoxelTexture(ctx, voxelUniform, voxelAtlas, coverageMask);
                } else {
                    pushVoxelNoTexture(ctx, voxelUniform, coverageMask);
                }
                if (gpuCull) {
                    Dx12Native.dx12DrawIndexedIndirectCount(ctx, opaqueArgs, 0L,
                        this.voxelCullCounter.handle(), counterOffset,
                        this.voxelCullArgsCapacity);
                } else {
                    int opaqueBase = fillVoxelArgs(this.voxelOpaqueDraws, true);
                    Dx12Native.dx12DrawIndexedIndirect(ctx, this.voxelArgsBuffer.handle(),
                        (long) opaqueBase * 4L, this.voxelOpaqueDraws.size());
                }
            }
        }
        if (drawGlass && hasGlass) {
            // 玻璃/玻璃板：另一个管线、关深度写入。必须在所有不透明之后画，
            // 否则远景不透明会盖掉近处水面/玻璃的染色（看起来像水变透明了）。
            long glassPipeline = voxelGlassPipelineFor(colorFormat);
            if (glassPipeline != 0L) {
                Dx12Native.dx12SetPipeline(ctx, glassPipeline, true);
                Dx12Native.dx12SetVertexBuffer(ctx, 0, voxelBuffer.handle(),
                    0L, VOXEL_VERTEX_STRIDE);
                Dx12Native.dx12SetIndexBuffer(ctx, this.voxelIndexBuffer.handle(), 1);
                if (voxelAtlas != 0L) {
                    pushVoxelTexture(ctx, voxelUniform, voxelAtlas, coverageMask);
                } else {
                    pushVoxelNoTexture(ctx, voxelUniform, coverageMask);
                }
                if (gpuCull) {
                    Dx12Native.dx12DrawIndexedIndirectCount(ctx, glassArgs, 0L,
                        this.voxelCullCounter.handle(), counterOffset + 4L,
                        this.voxelCullArgsCapacity);
                } else {
                    int glassBase = fillVoxelArgs(this.voxelGlassDraws, false);
                    Dx12Native.dx12DrawIndexedIndirect(ctx, this.voxelArgsBuffer.handle(),
                        (long) glassBase * 4L, this.voxelGlassDraws.size());
                }
            }
        }
    }

    // ------------------------------------------------------------------
    // 几何
    // ------------------------------------------------------------------

    /**
     * 把原版视距内（(2rd+1)² 块）的体素从当前客户端 {@link LevelChunk} 抽成实时快照。
     *
     * <p>存档 region 文件对刚放/刚拆的方块是滞后的；内圈如果只读存档，玩家正在
     * 编辑的地方就会出现整块空洞。这里每帧最多建一块（避免卡帧），轮询扫描保证
     * 不会总饿死同一块；只有“还没有快照”或“区块未保存且超过 0.5s”才重建。
     * 必须在渲染线程调用，{@link LevelChunk} 不是线程安全的。
     */
    private void refreshLiveInnerChunks(ClientLevel level, int cameraChunkX, int cameraChunkZ,
                                        int renderDistance) {
        if (renderDistance <= 0) {
            return;
        }
        // 视距较大时内圈体素不建网（见 LodInnerCoverage），实时快照只用于原版
        // 方阵最外一圈的接缝重叠带；以前每帧遍历整张 (2rd+1)² 方阵并调用
        // getChunk 4000+ 次，其中 97% 是内部区块，纯属白费 CPU。
        //
        // 视距 <=4 时 LOD 会把整个方阵也画一遍当兜底（见 updateVoxelMesh 的
        // drawVanillaCore），所以这里也要给整张方阵建实时快照，否则刚放/刚拆的
        // 方块在兜底几何里会停留在 region 文件的旧状态。
        boolean fullSquare = renderDistance <= 4;
        int side = 2 * renderDistance + 1;
        int perimeter = fullSquare ? side * side : 8 * renderDistance;
        LodRegionCache cache = LodRegionCache.getInstance();
        for (int n = 0; n < perimeter; n++) {
            int index = (this.liveInnerCursor + n) % perimeter;
            int dx;
            int dz;
            if (fullSquare) {
                dx = index % side - renderDistance;
                dz = index / side - renderDistance;
            } else {
                dx = ringDx(index, renderDistance);
                dz = ringDz(index, renderDistance);
            }
            int chunkX = cameraChunkX + dx;
            int chunkZ = cameraChunkZ + dz;
            LevelChunk chunk = level.getChunkSource()
                .getChunk(chunkX, chunkZ, ChunkStatus.FULL, false);
            if (chunk == null) {
                continue;
            }
            // 只补「还没有快照」的区块，不再每 0.5 秒重抽一遍“未保存”的区块。
            // 以前那个轮询会让站立不动时也有几十块/秒的快照 + 网格重建、整份
            // 顶点选择重拼（F3 分配速率飙到 GB/s）。方阵内的编辑本来由原版
            // 实时绘制，LOD 只是原版漏 section 时的兜底；区块保存时
            // LodRegionCache.invalidate 会清掉快照，下一次走到这里自然重建。
            if (cache.liveVoxel(chunkX, chunkZ) != null) {
                continue;
            }
            cache.putLive(chunkX, chunkZ, cache.buildLiveVoxel(chunk));
            this.liveInnerCursor = (index + 1) % perimeter;
            return; // 每帧最多建一块
        }
        // 没有需要重建的块：推进游标，下一帧从下一块开始扫描
        this.liveInnerCursor = (this.liveInnerCursor + 1) % perimeter;
    }

    /**
     * 边界环（Chebyshev 距离恰为 {@code rd}）上第 {@code index} 个格子的 x 偏移。
     * 四条边各 {@code 2*rd} 个格子，角点只属于一条边，不会重复。
     */
    private static int ringDx(int index, int rd) {
        int edge = index / (2 * rd);
        int t = index % (2 * rd);
        return switch (edge) {
            case 0 -> -rd + t;
            case 1 -> rd;
            case 2 -> rd - t;
            default -> -rd;
        };
    }

    /** 同 {@link #ringDx}，返回 z 偏移。 */
    private static int ringDz(int index, int rd) {
        int edge = index / (2 * rd);
        int t = index % (2 * rd);
        return switch (edge) {
            case 0 -> -rd;
            case 1 -> -rd + t;
            case 2 -> rd;
            default -> rd - t;
        };
    }

    /**
     * 取（或懒创建）一个网格的 GPU 描述。AABB 和面数只和网格本身有关，缓存后
     * 每帧只更新顶点偏移，避免上万次对象分配。
     *
     * <p>Y 范围用网格里顶点的真实值（{@link LodVoxelMesher.Mesh#minY()}），
     * 不能用整个建造高度：否则每个区块都是 384 格高的柱子，遮挡剔除永远剔不掉。
     */
    private MeshGpu voxelGpuFor(LodVoxelMesher.Mesh mesh,
                                double minX, double minZ, double maxX, double maxZ) {
        MeshGpu gpu = this.voxelGpuByMesh.get(mesh);
        if (gpu == null) {
            gpu = new MeshGpu(mesh, 0, 0,
                mesh.opaqueFaces(), mesh.waterFaces(), mesh.glassFaces(), mesh.paneFaces(),
                true, minX, mesh.minY(), minZ, maxX, mesh.maxY(), maxZ);
            this.voxelGpuByMesh.put(mesh, gpu);
        }
        return gpu;
    }

    /**
     * 重拼体素 LOD 的顶点缓冲。
     *
     * <p>区块网格在后台线程上建好并缓存，这里只做「按距离由近到远拼接」。还没建好的
     * 区块先跳过，等后台补齐后再拼一次，所以地形是一圈一圈长出来的，不会卡住一帧。
     *
     * <p>顶点是「世界坐标 − 锚点」，缓存不随玩家移动失效；但可见区块集合会变，所以
     * 相机跨过一个区块就立即重拼一次。后台陆续建好新区块时则按
     * {@link #VOXEL_REBUILD_INTERVAL} 帧节流，避免每帧复制几十 MB。
     */
    private void updateVoxelMesh(long ctx, int cameraBlockX, int cameraBlockZ, int voxelRadius,
                                 int renderDistance, int geomRadius,
                                 int minBuildY, int maxBuildY) {
        this.voxelFrames++;
        LodVoxelCache cache = LodVoxelCache.getInstance();
        cache.ensureAnchor(cameraBlockX, cameraBlockZ);
        // 换世界/维度、或锚点漂移超过阈值时，缓存代次会变：旧顶点是相对旧锚点/
        // 旧存档的，必须整份丢掉，否则会整片错位。
        int generation = cache.generation();
        if (generation != this.voxelBuiltGeneration) {
            // 清空的是网格缓存，不是雾距：记住当前雾距，重建期间先保持住，
            // 否则覆盖半径 2048 → 0 会让雾一路收到 256 格，远景被白雾糊住。
            float keepFog = this.voxelFogRadius;
            clearVoxelCover();
            this.voxelFogRadius = keepFog;
            this.voxelFogHoldUntilNanos = System.nanoTime() + VOXEL_FOG_HOLD_NS;
            this.voxelBuiltGeneration = generation;
            this.voxelBuiltCompleted = -1;
            this.voxelBuiltRadius = -1;
            this.voxelBuiltChunkX = Integer.MIN_VALUE;
            this.voxelBuiltChunkZ = Integer.MIN_VALUE;
        }
        // 上一帧登记了整份重排：本帧只推进一小块，绘制仍然用旧槽位。
        if (this.voxelRelayoutPending && advanceVoxelRelayout(ctx)) {
            return;
        }
        // 定时重试「读不到」的区块：玩家走动时新生成的区块会陆续写进 region 文件，
        // 只靠跨区块时清 missing，站着不动或原地挂机就永远补不上外圈。这里在后台
        // 完全空闲（pending=0）且覆盖还不完整时每 60 秒清一次 missing，让下一轮
        // 重建重新读盘。间隔足够长，不会把建网线程一直压在重复 IO 上。
        long nowNanos = System.nanoTime();
        // 近圈完整环不足也要重试：以前只看 voxelCoverRadius，远景超块完整时
        // max(outer*16, far*64) 会显得「覆盖已满」，近处某一块永久缺失就不再重试。
        int targetOuterRing = Math.max(1, voxelRadius >> 4);
        boolean retried = false;
        if (voxelRadius > 0 && cache.pendingCount() == 0
            && nowNanos - this.lastVoxelRetryNanos > VOXEL_RETRY_INTERVAL_NS
            && (this.voxelDrawnOuterRing < targetOuterRing
                || this.voxelCoverRadius < voxelRadius - 16.0f)) {
            this.lastVoxelRetryNanos = nowNanos;
            cache.retryMissing();
            // 重试后必须真的跑一轮 cache.get()，否则 cleared missing 永远不会被重读。
            retried = true;
        }
        int completed = cache.completedCount();
        // 环中心吸附到 64 方块网格：相机在同一格内走动时几何不动，高度场的剔除
        // 矩形也保持不变。rect 和高度场中心都用 64 对齐，接缝因此始终落在网格线上。
        int camChunkX = Math.floorDiv(cameraBlockX >> 4, VOXEL_CENTER_SNAP_CHUNKS)
            * VOXEL_CENTER_SNAP_CHUNKS;
        int camChunkZ = Math.floorDiv(cameraBlockZ >> 4, VOXEL_CENTER_SNAP_CHUNKS)
            * VOXEL_CENTER_SNAP_CHUNKS;
        boolean moved = camChunkX != this.voxelBuiltChunkX || camChunkZ != this.voxelBuiltChunkZ;
        // 换中心时不要把请求前沿清零。清零后 requestFar 会从 nearSuperRadius+4 重新
        // 一圈圈爬，这期间远景循环只“考虑”内圈十几环，覆盖半径会从 2048 瞬间掉到
        // 576、雾跟着收进来，看起来就是整片远景重新加载一遍；等前沿爬回来又恢复。
        // 请求前沿只是「后台已经排到第几环」，换中心后同一环号仍然有效（世界方块
        // 没变，绝大多数网格都命中缓存），保持它才能让远处一直有人画。
        boolean stale = completed != this.voxelBuiltCompleted || voxelRadius != this.voxelBuiltRadius;
        // 请求前沿还没推到目标半径时必须继续推进。注意这里用独立的请求前沿，
        // 不再用「完整环」：某一块永久缺失时完整环会卡住，但请求仍要继续。
        boolean wantsMore = this.voxelRequestRing < Math.max(1, voxelRadius >> 4)
            || this.voxelFarRequestRing < Math.max(0, (geomRadius + 63) >> 6);
        if (!moved && !stale && !wantsMore && !retried) {
            return;
        }
        // 相机跨区块/定时重试必须立刻重拼；只是后台又建好几块的话，攒够一批再拼，
        // 省掉几十 MB 的重复拷贝。
        if (!moved && !retried && this.voxelBuiltCompleted >= 0
            && this.voxelFrames < VOXEL_REBUILD_INTERVAL) {
            return;
        }
        this.voxelFrames = 0;
        this.voxelBuiltCompleted = completed;
        this.voxelBuiltRadius = voxelRadius;
        this.voxelBuiltChunkX = camChunkX;
        this.voxelBuiltChunkZ = camChunkZ;
        if (moved) {
            // 走动后新生成的区块可能刚写进 region 文件，给之前读不到的区块一次机会
            cache.retryMissing();
        }

        if (voxelRadius <= 0) {
            clearVoxelCover();
            return;
        }
        // 多人游戏没有 region 文件，体素路径直接关掉，别把几千个区块都塞进 missing
        if (!LodRegionCache.getInstance().isAvailable()) {
            clearVoxelCover();
            return;
        }
        int chunkRadius = Math.max(1, voxelRadius >> 4);
        // 近圈方阵和远景超块的接缝必须严格对齐到 64 方块：近圈区块偏移取
        // -chunkRadius..chunkRadius-1，正好铺满超块 -nearSuperRadius..nearSuperRadius-1。
        // 以前用 -chunkRadius+1..chunkRadius-1（Chebyshev 圆），负方向少 16 格，
        // 远景 d=nearSuperRadius 会把同一片地形再画一遍（最宽 47 格重叠），
        // 两份网格深度几乎相同，相机一动就 z-fighting / 闪面。
        int nearSuperRadius = Math.max(1, chunkRadius >> 2);
        int cameraChunkX = cameraBlockX >> 4;
        int cameraChunkZ = cameraBlockZ >> 4;
        int quality = Math.clamp(Dx12Config.getInstance().getLodQuality(), 0, 2);
        // 留 200 万顶点余量给空闲区间碎片：按满 4M 面选完后，free list 里的小段
        // 往往接不上，bump 指针继续增长会再次 BufferOverflow，整帧 LOD 被跳过
        // （画面底部露天空蓝）。3.5M 面上限让常驻缓冲始终留出安全空间。
        int maxFaces = (VOXEL_MAX_VERTICES - 2_000_000) / 4;
        LodVoxelMesher.Mesh[] selected = this.voxelMeshScratch;
        int count = 0;
        int totalFaces = 0;
        this.voxelSelectedGpu.clear();
        // 从中心起「连续完整环」数，只用于覆盖统计/重试节流；不再用它决定画不画。
        int outerRing = 0;
        // 按 Chebyshev 距离一圈一圈铺：近处的区块先占顶点预算，超限时丢的是远处。
        //
        // 请求窗口：以「已画完整环 + 8」为下限，叠加独立请求前沿；后台队列空闲时
        // 前沿继续 +8，保证永久缺失的区块不会把外圈请求卡死。一次只排一窗，
        // 避免几千块把近处细节的建网任务压到后面。
        int requestRing = Math.min(chunkRadius,
            Math.max(4, Math.max(this.voxelDrawnOuterRing + 8, this.voxelRequestRing)));
        if (this.voxelRequestRing < chunkRadius && cache.pendingCount() < 512) {
            requestRing = Math.min(chunkRadius, requestRing + 8);
        }
        this.voxelRequestRing = requestRing;
        // P1：不再整环回滚。所有已建好的网格都画，缺的块单独跳过；outerRing 只作为
        // 「从中心起连续完整环数」用于覆盖统计/重试节流，不再决定画不画。
        boolean ringsComplete = true;
        for (int d = 0; d < requestRing; d++) {
            boolean ringComplete = true;
            boolean budgetHit = false;
            // 近圈方阵按「相机所在超块」切分：偏移 -chunkRadius..chunkRadius-1。
            // 环号 d 包含 dx/dz = -d-1 或 d 的格子，因此每环正好 4d+4 块，
            // 32 环铺满 64×64 区块，和远景超块 -8..7 完全重合。
            for (int dz = -d - 1; dz <= d; dz++) {
                for (int dx = -d - 1; dx <= d; dx++) {
                    if (LodCoverage.nearRing(dx) != d && LodCoverage.nearRing(dz) != d) {
                        continue;
                    }
                    // 内圈（原版方阵内部）不再建体素：原版在任何高度都由自己完整绘制，
                    // 体素只会被覆盖遮罩丢弃。只有方阵最外一圈保留为接缝重叠带。
                    // 圈外区块常常还没写进 region 文件，读不到时只跳过这一块，
                    // 不影响本环其它区块继续绘制。
                    int worldChunkX = camChunkX + dx;
                    int worldChunkZ = camChunkZ + dz;
                    boolean innerChunk = Math.max(Math.abs(worldChunkX - cameraChunkX),
                        Math.abs(worldChunkZ - cameraChunkZ)) <= renderDistance;
                    // 原版方阵内部由原版完整绘制（任意高度，见 SectionOcclusionGraphVerticalMixin），
                    // 体素只会被覆盖遮罩逐像素丢弃，却仍占建网、上传和顶点预算。跳过内部，
                    // 只保留最外一圈作为接缝重叠带：视距较大时能省掉一半以上近景面数。
                    //
                    // 但视距很小时（rd<=4，方阵只有 81 块以内）省下来的面数微不足道，
                    // 而原版在极端视角/遮挡下偶尔仍会漏掉脚下 section（截图里那种
                    // 小片天空洞，颜色和天空完全一样）。这时候让 LOD 把方阵也画上，
                    // 当作兜底：原版画到的像素仍由覆盖遮罩丢弃，原版漏掉的像素则有
                    // 体素地面补上。rd<=4 时最多多 25~81 块，占比 <2%。
                    boolean drawVanillaCore = renderDistance <= 4;
                    if (!drawVanillaCore && LodInnerCoverage.insideVanillaCore(worldChunkX,
                        worldChunkZ, cameraChunkX, cameraChunkZ, renderDistance)) {
                        continue;
                    }
                    // 按 lod_quality 选择远景精度：
                    //   quality=0：1 方块到 288、2 到 448、4 到 576、8 到 720（旧行为）
                    //   quality=1：1 方块到 448、2 到 576、4 到 720
                    //   quality=2：1 方块到 512、2 到 720（默认，接近 Voxy 的观感）
                    // 相机跨过边界时贴图密度逐级减半，配合雾衰减不会出现明显跳变。
                    int ringRadius = d * 16;
                    int shift = voxelShiftForRing(ringRadius, quality);
                    // 每一块都要 get()：建好一块就立刻能画，不再等整环补齐。
                    LodVoxelMesher.Mesh mesh = cache.get(worldChunkX, worldChunkZ, shift);
                    if (mesh == null || mesh == LodVoxelMesher.Mesh.UNAVAILABLE) {
                        // 外圈缺失只影响「连续完整环」计数（覆盖统计/重试节流），
                        // 本环其它已建好的区块照常绘制；内圈缺失由原版补。
                        if (!innerChunk) {
                            ringComplete = false;
                        }
                        continue;
                    }
                    if (mesh.faces() == 0) {
                        continue;
                    }
                    if (totalFaces + mesh.faces() > maxFaces) {
                        budgetHit = true;
                        continue;
                    }
                    if (count == selected.length) {
                        int grown = Math.max(64, Math.min(selected.length * 2, 16384));
                        selected = Arrays.copyOf(selected, grown);
                        this.voxelMeshScratch = selected;
                    }
                    selected[count++] = mesh;
                    totalFaces += mesh.faces();
                    // 原版方阵内只画不透明面，玻璃/水让原版自己画。
                    //
                    // 覆盖遮罩靠“原版深度 > 0”来丢弃 LOD 像素，而这个深度对
                    // 半透明方块是无效的（玻璃/水不写深度）。方阵内的 LOD 玻璃
                    // 因此不会被遮罩挡住，会和原版玻璃叠加：双层 alpha + 两套
                    // 不同 shift 的 UV，近处整面玻璃看起来就是一条条被拉长、
                    // 重复的透明板（Voxy 不在原版视距内画 LOD 半透明，正是为此）。
                    // 不透明面的深度是有效的，遮罩能精确让原版赢，留它们只作为
                    // 原版偶尔漏 section 时的地面兜底。
                    this.voxelSelectedGpu.add(this.voxelGpuFor(mesh,
                        worldChunkX * 16.0, worldChunkZ * 16.0,
                        worldChunkX * 16.0 + 16.0, worldChunkZ * 16.0 + 16.0));
                }
            }
            if (ringsComplete) {
                if (ringComplete && !budgetHit) {
                    outerRing = d + 1;
                } else {
                    // 只停止「连续完整环」计数，本环和更外圈已经建好的网格照常保留。
                    ringsComplete = false;
                }
            }
        }
        // 远景超级块：近圈（体素半径）以外到几何半径（2048）用 4×4 区块超块，
        // 每块 64 方块，shift2/3 建网，带真实方块贴图。进入存档后这些超块就会
        // 全部排队建好，不需要玩家先飞到那里；缺失的超块逐块跳过，不再整环回滚。
        int superRadius = Math.max(0, (geomRadius + 63) >> 6);
        int camSuperX = camChunkX >> 2;
        int camSuperZ = camChunkZ >> 2;
        int farOuterRing = 0;
        // 远景同样用请求窗口：只排到「已画远环 + 4」；否则 2000+ 个超块会
        // 把近处区块的建网任务压在后面。独立请求前沿让缺失超块不能卡死外圈。
        int requestFar = Math.min(superRadius,
            Math.max(nearSuperRadius + 4,
                Math.max(this.voxelDrawnFarOuterRing + 4, this.voxelFarRequestRing)));
        if (this.voxelFarRequestRing < superRadius && cache.pendingCount() < 512) {
            requestFar = Math.min(superRadius, requestFar + 4);
        }
        this.voxelFarRequestRing = requestFar;
        // P1：远景同样不再整环回滚，缺的超块单独跳过。
        // 覆盖半径取「最外侧 90% 完整的环」，而不是「从内圈起第一个缺口」：
        // 换中心时新进入内环的个别超块还没建好，若按第一个缺口算，覆盖会瞬间
        // 从 2048 掉到 576，雾跟着收进来——看起来就是远景整片重新加载。取最外侧
        // 完整环时，内环一两个临时缺口不影响雾，外缘缺块最多让覆盖少 64 格。
        for (int d = nearSuperRadius; d < requestFar; d++) {
            int ringCells = 0;
            int ringDrawn = 0;
            boolean budgetHit = false;
            // 远景超块精度策略见 LodRingQuality.superShift：高画质 512~1536 用
            // 2 方块、1536 外用 4 方块。这里以前误写成 shift2/3（=4/8 方块），
            // 远景山体和树林被量化成一堆 4~8 方块宽的「平板台阶」——从高处看
            // 就是严重的几何混叠/锯齿。
            int shift = LodRingQuality.superShift(d, quality);
            for (int dz = -d; dz <= d; dz++) {
                for (int dx = -d; dx <= d; dx++) {
                    if (Math.max(Math.abs(dx), Math.abs(dz)) != d) {
                        continue;
                    }
                    // 近圈方阵已经完整画过 -nearSuperRadius..nearSuperRadius-1 的超块。
                    // d=nearSuperRadius 这一环里，落在该方阵内的部分（x=-8 或 z=-8 行）
                    // 会和近圈网格完全重叠：同一片地形两套网格深度相同，相机移动时
                    // 互相争像素，表现就是接缝一整条持续闪烁。这里直接跳过，由近圈画。
                    if (dx >= -nearSuperRadius && dx < nearSuperRadius
                        && dz >= -nearSuperRadius && dz < nearSuperRadius) {
                        continue;
                    }
                    ringCells++;
                    LodVoxelMesher.Mesh mesh = cache.getRegion(camSuperX + dx,
                        camSuperZ + dz, 4, shift);
                    if (mesh == null || mesh == LodVoxelMesher.Mesh.UNAVAILABLE) {
                        continue;
                    }
                    ringDrawn++;
                    if (mesh.faces() == 0) {
                        continue;
                    }
                    if (totalFaces + mesh.faces() > maxFaces) {
                        budgetHit = true;
                        ringDrawn--;
                        continue;
                    }
                    if (count == selected.length) {
                        int grown = Math.max(64, Math.min(selected.length * 2, 32768));
                        selected = Arrays.copyOf(selected, grown);
                        this.voxelMeshScratch = selected;
                    }
                    selected[count++] = mesh;
                    totalFaces += mesh.faces();
                    int superWorldX = (camSuperX + dx) * 64;
                    int superWorldZ = (camSuperZ + dz) * 64;
                    this.voxelSelectedGpu.add(this.voxelGpuFor(mesh,
                        superWorldX, superWorldZ,
                        superWorldX + 64.0, superWorldZ + 64.0));
                }
            }
            if (!budgetHit && ringCells > 0 && ringDrawn * 10 >= ringCells * 9) {
                farOuterRing = d + 1;
            }
        }
        // P1：删掉「新覆盖比旧覆盖小就继续用旧几何」的整环回滚。现在每一块都独立
        // 判定，缺失块只影响它自己；保留旧中心反而会让相机前方的新边缘一直不更新。
        this.voxelDrawnOuterRing = outerRing;
        this.voxelDrawnFarOuterRing = farOuterRing;
        this.voxelDrawnRadius = voxelRadius;
        this.voxelCoverRadius = LodCoverage.continuousCoverRadius(outerRing, farOuterRing, chunkRadius);
        if (totalFaces == 0 || (outerRing == 0 && farOuterRing == 0)) {
            // 没有实际几何就退回高度场：否则高度场会以为这一圈已被体素盖住而空出大洞
            clearVoxelCover();
            return;
        }
        // 后台每建好一块 completed 都会变，但真正画出来的连续完整环可能完全没变
        // （新区块在外圈、或旧网格被 LRU 淘汰）。此时整份顶点缓冲是同一批网格，
        // 没必要再拷贝几百 MB；只更新覆盖状态即可。
        if (count == this.voxelDrawnMeshCount) {
            boolean same = true;
            for (int k = 0; k < count; k++) {
                if (this.voxelDrawnMeshes[k] != selected[k]) {
                    same = false;
                    break;
                }
            }
            if (same) {
                this.voxelDrawnOuterRing = outerRing;
                this.voxelDrawnFarOuterRing = farOuterRing;
                this.voxelDrawnRadius = voxelRadius;
                this.voxelCoverRadius = LodCoverage.continuousCoverRadius(outerRing, farOuterRing, chunkRadius);
                return;
            }
        }
        // 常驻顶点缓冲：只为「新出现」的网格上传一次，已有网格保留原 offset。
        // 每帧的选中集合只更新 MeshGpu 的 offset 和可见列表，不再整份拷贝。
        this.voxelFrameCounter++;
        this.voxelCurrentMeshes.clear();
        for (MeshGpu gpu : this.voxelSelectedGpu) {
            this.voxelCurrentMeshes.put(gpu.mesh, Boolean.TRUE);
        }
        for (var it = this.voxelMeshOffsets.entrySet().iterator(); it.hasNext();) {
            var entry = it.next();
            if (this.voxelCurrentMeshes.containsKey(entry.getKey())) {
                continue;
            }
            int offset = entry.getValue();
            int countVerts = entry.getKey().faces() * 4;
            this.freeVoxelRange(offset, countVerts);
            this.voxelGpuByMesh.remove(entry.getKey());
            it.remove();
        }
        // 预检碎片：free list 里的小段可能接不上新网格，bump 指针继续增长会越过
        // 16M 顶点，uploadVoxelMesh 直接 BufferOverflowException，然后 clearVoxelCover
        // 把整片 LOD 清空 —— 画面就是一大片高度场灰板/天空。这里在越界前整份重排：
        // 按当前选择顺序从 0 紧排，总面数受 maxFaces 限制，一定能装下。
        int newVerts = 0;
        for (MeshGpu gpu : this.voxelSelectedGpu) {
            if (!this.voxelMeshOffsets.containsKey(gpu.mesh)) {
                newVerts += gpu.mesh.faces() * 4;
            }
        }
        this.voxelUploadScratch.clear();
        if (this.voxelPersistentUsed + newVerts > VOXEL_MAX_VERTICES) {
            // 顶点预算不够：登记一次跨帧整份重排。本帧什么都不切，继续画旧几何，
            // 由后续几帧把新槽位填满后再切换（见 advanceVoxelRelayout）。
            beginVoxelRelayout();
            return;
        }
        int totalOpaque = 0;
        int totalVertices = 0;
        for (MeshGpu gpu : this.voxelSelectedGpu) {
            int countVerts = gpu.mesh.faces() * 4;
            Integer offset = this.voxelMeshOffsets.get(gpu.mesh);
            if (offset == null) {
                int at = allocVoxelVertices(countVerts);
                if (at < 0) {
                    // 理论到不了这里（重排后总量一定装得下）；真的越界就丢掉这一块，
                    // 绝不再 clearVoxelCover 把整片 LOD 清空。
                    gpu.opaqueOffset = -1;
                    gpu.waterOffset = -1;
                    continue;
                }
                this.voxelMeshOffsets.put(gpu.mesh, at);
                this.voxelUploadScratch.add(gpu.mesh);
                offset = at;
            }
            gpu.opaqueOffset = offset;
            gpu.waterOffset = offset + gpu.opaqueFaces * 4;
            totalOpaque += gpu.opaqueFaces;
            totalVertices = Math.max(totalVertices, offset + countVerts);
        }
        try {
            // 只为当前槽位分配（每槽约 2GB 显存，另一个槽等真正重排时再建）。
            ensureVoxelBuffers(ctx, this.voxelVertexSlot, totalVertices, totalFaces * 6);
            for (int i = 0; i < this.voxelUploadScratch.size(); i++) {
                LodVoxelMesher.Mesh mesh = this.voxelUploadScratch.get(i);
                int at = this.voxelMeshOffsets.get(mesh);
                int bytes = stageVoxelMesh(mesh, at);
                if (bytes > 0) {
                    Dx12Native.dx12CopyBuffer(ctx, this.voxelVertexStaging.handle(),
                        (long) at * VOXEL_VERTEX_STRIDE,
                        this.voxelVertexBuffers[this.voxelVertexSlot].handle(),
                        (long) at * VOXEL_VERTEX_STRIDE, bytes);
                }
            }
        } catch (Throwable t) {
            LOGGER.error("[lod] 体素顶点缓冲创建失败，本帧保留上一份几何", t);
            return;
        }
        this.voxelDrawnGpu.clear();
        for (MeshGpu gpu : this.voxelSelectedGpu) {
            if (gpu.opaqueOffset >= 0) {
                this.voxelDrawnGpu.add(gpu);
            }
        }
        this.voxelFaceCount = totalFaces;
        this.voxelOpaqueFaces = totalOpaque;
        if (this.voxelDrawnMeshes.length < count) {
            this.voxelDrawnMeshes = Arrays.copyOf(this.voxelDrawnMeshes,
                Math.max(count, this.voxelDrawnMeshes.length * 2));
        }
        System.arraycopy(selected, 0, this.voxelDrawnMeshes, 0, count);
        this.voxelDrawnMeshCount = count;
        this.voxelDrawnCenterX = camChunkX * 16;
        this.voxelDrawnCenterZ = camChunkZ * 16;
        // 只把「连续完整环」算进覆盖矩形：高度场会精确跳过这块矩形，多算一格就会
        // 露出没有几何的天空，少算一格只是多叠一格粗地形。
        int minChunkX = camChunkX - (outerRing - 1);
        int minChunkZ = camChunkZ - (outerRing - 1);
        int maxChunkX = camChunkX + outerRing;
        int maxChunkZ = camChunkZ + outerRing;
        if (farOuterRing > 0) {
            // 远景超块按 4 区块对齐；高度场的跳过矩形要覆盖到超块外缘，
            // 否则超块已经把远处画好了，高度场还在后面浪费一遍三角形。
            minChunkX = Math.min(minChunkX, (camSuperX - (farOuterRing - 1)) * 4);
            minChunkZ = Math.min(minChunkZ, (camSuperZ - (farOuterRing - 1)) * 4);
            maxChunkX = Math.max(maxChunkX, (camSuperX + farOuterRing) * 4);
            maxChunkZ = Math.max(maxChunkZ, (camSuperZ + farOuterRing) * 4);
        }
        this.voxelMinBlockX = minChunkX * 16;
        this.voxelMaxBlockX = maxChunkX * 16;
        this.voxelMinBlockZ = minChunkZ * 16;
        this.voxelMaxBlockZ = maxChunkZ * 16;
        // 几何变了：重建 GPU 剔除条目。只在重拼时做，不是每帧。
        // 不透明按「由近到远」重排：间接绘制的执行顺序就是这个顺序，近处先画能
        // 让后面被挡住的远景片元被 early-Z 直接丢掉，城市里的重复着色非常可观。
        sortDrawnGpuFrontToBack();
        rebuildVoxelCullEntries();
    }

    /** 按 AABB 中心的水平距离由近到远排序（只影响绘制顺序，不影响覆盖面）。 */
    private void sortDrawnGpuFrontToBack() {
        double cx = this.voxelDrawnCenterX;
        double cz = this.voxelDrawnCenterZ;
        this.voxelDrawnGpu.sort((a, b) -> Double.compare(
            centerDist2(a, cx, cz), centerDist2(b, cx, cz)));
    }

    private static double centerDist2(MeshGpu gpu, double cx, double cz) {
        double dx = (gpu.aabb.minX + gpu.aabb.maxX) * 0.5 - cx;
        double dz = (gpu.aabb.minZ + gpu.aabb.maxZ) * 0.5 - cz;
        return dx * dx + dz * dz;
    }

    /**
     * 该角点是否被任何「会被绘制」的高度场格用到。
     *
     * <p>原版视距圈和体素矩形内部的格子会被跳过，只有跨边界的一圈和外圈真正出图。
     * 一个角点最多属于 4 个格子；只要其中一个格子不被跳过，角点就必须采样。判定
     * 条件和 {@code COMPUTE_SHADER} / CPU 索引路径完全一致（方形 + 最远角）。
     */
    private static boolean cornerNeeded(int[] axis, int i, int j, int n,
                                        int centerX, int centerZ,
                                        int vanillaMinX, int vanillaMaxX,
                                        int vanillaMinZ, int vanillaMaxZ,
                                        int voxelMinX, int voxelMaxX,
                                        int voxelMinZ, int voxelMaxZ) {
        for (int cj = j - 1; cj <= j; cj++) {
            if (cj < 0 || cj >= n - 1) {
                continue;
            }
            for (int ci = i - 1; ci <= i; ci++) {
                if (ci < 0 || ci >= n - 1) {
                    continue;
                }
                int x0 = axis[ci];
                int x1 = axis[ci + 1];
                int z0 = axis[cj];
                int z1 = axis[cj + 1];
                boolean insideVanilla = x0 >= vanillaMinX && x1 <= vanillaMaxX
                    && z0 >= vanillaMinZ && z1 <= vanillaMaxZ;
                boolean insideVoxel = x0 >= voxelMinX && x1 <= voxelMaxX
                    && z0 >= voxelMinZ && z1 <= voxelMaxZ;
                // 和 compute/CPU 建网一致：原版方阵内部也画（背景），
                // 体素覆盖区里、原版方阵外的格子才跳过。
                if (!insideVoxel || insideVanilla) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * 按 {@code lod_quality} 选择某一环的降采样级别。
     *
     * <p>离线统计真实存档 720 方块内 529 个区块的面数：shift0 平均 542 面、
     * shift1 228、shift2 118、shift3 63。旧布局平均 195 面/块，最远 8 方块一格，
     * 在 720 方块处一格约 10 像素，截图里就是明显的「大方块台阶」。Voxy 靠屏幕
     * 空间阈值让高精度层级一直延伸到很远；这里用 quality=2 把 1 方块精度保持到
     * 近圈上限 512，512 以外交给远景超块（LodRingQuality：512~1536 用 2 方块、
     * 1536 外 4 方块）。
     *
     * <p>Voxy 的 64px 细分规则换算到 1080p 大约是「1 格到 770m、2 格到 1540m、
     * 4 格到 3km」。之前我们 320 就切 2 格、1088 就切 4 格，远景方块明显比近处
     * 大。现在把 1 格铺满整个 512 近圈、2 格推到 1536，基本对上 Voxy 的过渡位置；
     * 面数额外约 2.8M，顶点上限同步提到 56M 留出换中心时的余量。
     */
    private static int voxelShiftForRing(int ringRadius, int quality) {
        int full;
        int medium;
        int coarse;
        if (quality >= 2) {
            // 高画质：整个近圈 1 方块；远景超块从 512 起 2 方块到 1536，再往 4 方块。
            full = VOXEL_NEAR_RADIUS_HQ;
            medium = VOXEL_NEAR_RADIUS_HQ;
            coarse = VOXEL_NEAR_RADIUS_HQ;
        } else if (quality == 1) {
            full = 448;
            medium = 576;
            coarse = VOXEL_RADIUS_BLOCKS;
        } else {
            full = VOXEL_FULL_DETAIL_RADIUS + VOXEL_TRANSITION_WIDTH;
            medium = VOXEL_MEDIUM_DETAIL_RADIUS;
            coarse = VOXEL_COARSE_DETAIL_RADIUS;
        }
        if (ringRadius <= full) {
            return 0;
        }
        if (ringRadius <= medium) {
            return 1;
        }
        if (ringRadius <= coarse) {
            return 2;
        }
        return 3;
    }

    /**
     * 每 5 秒打一条体素缓存诊断。
     *
     * <p>以前体素状态只跟着高度场重建日志一起打：站着不动、高度场不再重建时，
     * 日志里完全看不到「体素到底建了没有」。这条日志独立节流，直接回答四个问题：
     * 后台建好了多少块（已建）、还有多少块确认读不到（缺）、多少块在排队（排队）、
     * 以及图集 UV 闸门是否已经打开（UV）。体素不显示时先看这几个数。
     */
    private void logVoxelDiagnostic(int voxelRadius, Frustum frustum) {
        if (voxelRadius <= 0) {
            return;
        }
        long now = System.nanoTime();
        if (now - this.lastVoxelDiagnosticNanos < 5_000_000_000L) {
            return;
        }
        this.lastVoxelDiagnosticNanos = now;
        // 回读上一帧（或上几帧）实际发出的绘制条数。读的是 READBACK 堆的副本，
        // 数据最多落后两三帧，对 5 秒一次的诊断完全够用，也不会阻塞渲染线程。
        readCullCounters(this.voxelCullReadback, 0);
        readCullCounters(this.voxelCullReadbackOuter, 5);
        LodVoxelCache cache = LodVoxelCache.getInstance();
        LodRegionCache region = LodRegionCache.getInstance();
        int untexturedFaces = 0;
        int glassFaces = 0;
        int nearMeshes = 0;
        int farMeshes = 0;
        int nearFaces = 0;
        int farFaces = 0;
        int visNearMeshes = 0;
        int visFarMeshes = 0;
        for (MeshGpu gpu : this.voxelDrawnGpu) {
            untexturedFaces += gpu.mesh.untexturedFaces();
            glassFaces += gpu.glassDrawFaces;
            boolean near = gpu.aabb.maxX - gpu.aabb.minX <= 16.5;
            // 近圈是按区块（16 宽）建的，远景是 4×4 区块超块（64 宽）。
            if (near) {
                nearMeshes++;
                nearFaces += gpu.opaqueFaces + gpu.glassDrawFaces;
            } else {
                farMeshes++;
                farFaces += gpu.opaqueFaces + gpu.glassDrawFaces;
            }
            // GPU 剔除用的就是同一个视锥：这里统计「视锥内还有多少块」，
            // 和 近块/远块 相比就能看出剔除是否真的在省几何。
            if (frustum == null || frustum.isVisible(gpu.aabb)) {
                if (near) {
                    visNearMeshes++;
                } else {
                    visFarMeshes++;
                }
            }
        }
        LOGGER.info("[lod] 体素: 帧={}ms LOD={}ms 目标半径={} 覆盖半径={} 完整环={} 远环={} 面={} 玻璃面={} 无贴图面={} 近块={} 远块={} 可见={}/{} 绘制=内{}/外{}/远{} 玻璃={}/{} 剔除[外{} 远{}] 近面={} 远面={} 重排={} 顶点={}/{} 剔除={} 遮罩={} HZB={} 缓存[已建={} 缺={} 排队={} 完成={}] 锚点=({},{}) 高度场[重建={} 采样={}/{} 可见洞={}] UV={} 存储[{}]",
            String.format(java.util.Locale.ROOT, "%.1f", Dx12RenderProf.frameMs()),
            String.format(java.util.Locale.ROOT, "%.2f", this.lodCpuMs),
            voxelRadius, (int) this.voxelCoverRadius, this.voxelDrawnOuterRing,
            this.voxelDrawnFarOuterRing, this.voxelFaceCount, glassFaces, untexturedFaces,
            nearMeshes, farMeshes, visNearMeshes, visFarMeshes,
            this.voxelDrawnCommands[0], this.voxelDrawnCommands[7], this.voxelDrawnCommands[2],
            this.voxelDrawnCommands[1], this.voxelDrawnCommands[3],
            this.voxelDrawnCommands[9], this.voxelDrawnCommands[4],
            nearFaces, farFaces,
            this.voxelRelayoutCount,
            this.voxelPersistentUsed, VOXEL_MAX_VERTICES,
            this.voxelCullFailed ? "CPU回退"
                : (this.voxelCullPipeline != 0L ? "GPU" : "未启用"),
            this.coverageMaskPipeline != 0L ? "开" : "关",
            this.hzbDisabled ? "失败回退"
                : (Dx12Config.getInstance().getHzb() == 1
                    ? "开" + HZB_GRID + "x" + HZB_GRID : "关"),
            cache.readyCount(), cache.missingCount(), cache.pendingCount(), cache.completedCount(),
            cache.anchorX(), cache.anchorZ(),
            this.heightfieldBuilds, this.builtKnown, this.builtTotal, this.builtVisibleHoles,
            region.isSpriteUvReady() ? "就绪" : "未就绪", region.storeStats());
    }

    /** 把一个 READBACK 计数快照读进 {@code voxelDrawnCommands} 的指定偏移。 */
    private void readCullCounters(Dx12GpuBuffer source, int base) {
        if (source == null || source.isClosed()) {
            return;
        }
        try {
            java.nio.ByteBuffer rb = Dx12Native.dx12MapBuffer(
                source.handle(), 0L, 32L, true, false);
            if (rb != null) {
                rb.order(java.nio.ByteOrder.LITTLE_ENDIAN);
                for (int i = 0; i < 5; i++) {
                    this.voxelDrawnCommands[base + i] = rb.getInt(i * 4);
                }
                Dx12Native.dx12UnmapBuffer(source.handle());
            }
        } catch (Throwable ignored) {
            // 回读只是诊断，失败不影响渲染
        }
    }

    /** 相机是否还落在上一份体素几何覆盖的区块矩形内。 */
    private boolean voxelRectContains(int blockX, int blockZ) {
        return this.voxelMaxBlockX > this.voxelMinBlockX
            && this.voxelMaxBlockZ > this.voxelMinBlockZ
            && blockX >= this.voxelMinBlockX && blockX < this.voxelMaxBlockX
            && blockZ >= this.voxelMinBlockZ && blockZ < this.voxelMaxBlockZ;
    }

    /** 关掉体素几何，并让高度场重新覆盖整圈（否则会留下一个没有几何的空洞）。 */
    private void clearVoxelCover() {
        this.voxelRelayoutPending = false;
        this.voxelRelayoutGpu.clear();
        this.voxelRelayoutOffsets.clear();
        this.voxelFaceCount = 0;
        this.voxelOpaqueFaces = 0;
        this.voxelDrawnMeshCount = 0;
        this.voxelDrawnGpu.clear();
        this.voxelSelectedGpu.clear();
        this.voxelMeshOffsets.clear();
        this.voxelFreeRanges.clear();
        this.voxelUploadScratch.clear();
        this.voxelCurrentMeshes.clear();
        this.voxelGpuByMesh.clear();
        this.voxelPersistentUsed = 0;
        this.voxelCoverRadius = 0.0f;
        this.voxelFogRadius = 0.0f;
        this.voxelDrawnOuterRing = 0;
        this.voxelDrawnFarOuterRing = 0;
        this.voxelRequestRing = 0;
        this.voxelFarRequestRing = 0;
        this.voxelDrawnRadius = 0;
        this.voxelDrawnCenterX = 0;
        this.voxelDrawnCenterZ = 0;
        this.voxelMinBlockX = 1;
        this.voxelMaxBlockX = 0;
        this.voxelMinBlockZ = 1;
        this.voxelMaxBlockZ = 0;
        this.voxelCullEntryCount = 0;
    }

    /** 体素顶点缓冲（显存，按槽位轮换）、CPU 镜像与 4 顶点/面的共享静态索引。 */
    private void ensureVoxelBuffers(long ctx, int slot, int vertexCapacity, int indexCapacity) {
        if (this.voxelVertexBuffers[slot] == null || this.voxelVertexBuffers[slot].isClosed()
            || this.voxelVertexCapacity[slot] < VOXEL_MAX_VERTICES) {
            // 常驻缓冲按硬上限一次分配，绝不在运行中扩容：扩容会 close/重建整个
            // buffer，已上传的旧区块偏移还在、顶点却全丢了，画面会直接看到虚空。
            int capacity = VOXEL_MAX_VERTICES;
            closeVoxelVertex(slot);
            long bytes = (long) capacity * VOXEL_VERTEX_STRIDE;
            this.voxelVertexBuffers[slot] = new Dx12GpuBuffer(GpuBuffer.USAGE_VERTEX, bytes);
            this.voxelVertexCapacity[slot] = capacity;
        }
        if (this.voxelVertexStaging == null || this.voxelVertexStaging.isClosed()) {
            long bytes = (long) VOXEL_MAX_VERTICES * VOXEL_VERTEX_STRIDE;
            Dx12GpuBuffer staging = new Dx12GpuBuffer(GpuBuffer.USAGE_MAP_WRITE, bytes);
            GpuBufferSlice.MappedView view = staging.map(0L, bytes, false, true);
            this.voxelVertexStaging = staging;
            this.voxelVertexStagingView = view;
            this.voxelVertexStagingData = view.data().order(ByteOrder.LITTLE_ENDIAN);
        }
        if (this.voxelIndexBuffer == null || this.voxelIndexBuffer.isClosed()) {
            int capacity = VOXEL_INDEX_CAPACITY;
            closeVoxelIndex();
            long bytes = (long) capacity * 4L;
            // 显存索引 + 一次性 staging 上传。
            Dx12GpuBuffer buffer = new Dx12GpuBuffer(GpuBuffer.USAGE_INDEX, bytes);
            Dx12GpuBuffer staging = new Dx12GpuBuffer(GpuBuffer.USAGE_MAP_WRITE, bytes);
            GpuBufferSlice.MappedView view = staging.map(0L, bytes, false, true);
            IntBuffer indices = view.data().asIntBuffer();
            int quads = capacity / 6;
            for (int k = 0; k < quads; k++) {
                int v = k * 4;
                int o = k * 6;
                indices.put(o, v);
                indices.put(o + 1, v + 1);
                indices.put(o + 2, v + 2);
                indices.put(o + 3, v);
                indices.put(o + 4, v + 2);
                indices.put(o + 5, v + 3);
            }
            this.voxelIndexBuffer = buffer;
            this.voxelIndexView = view;
            this.voxelIndexStaging = staging;
            this.voxelIndexCapacity = capacity;
            Dx12Native.dx12CopyBuffer(ctx, staging.handle(), 0L, buffer.handle(), 0L, bytes);
        }
    }

    private void closeVoxelVertex(int slot) {
        if (this.voxelVertexBuffers[slot] != null) {
            try {
                this.voxelVertexBuffers[slot].close();
            } catch (Throwable ignored) {
            }
            this.voxelVertexBuffers[slot] = null;
        }
        this.voxelVertexCapacity[slot] = 0;
    }

    private void closeVoxelIndex() {
        if (this.voxelIndexView != null) {
            try {
                this.voxelIndexView.close();
            } catch (Throwable ignored) {
            }
            this.voxelIndexView = null;
        }
        if (this.voxelIndexBuffer != null) {
            try {
                this.voxelIndexBuffer.close();
            } catch (Throwable ignored) {
            }
            this.voxelIndexBuffer = null;
        }
        if (this.voxelIndexStaging != null) {
            try {
                this.voxelIndexStaging.close();
            } catch (Throwable ignored) {
            }
            this.voxelIndexStaging = null;
        }
        this.voxelIndexCapacity = 0;
    }

    /** 间接绘制参数缓冲：三帧轮换，避免写到 GPU 还在读的槽位。 */
    private void ensureVoxelArgs(int commands) {
        int needed = Math.max(1, commands) * 5 * VOXEL_ARGS_SLOTS;
        if (this.voxelArgsBuffer != null && !this.voxelArgsBuffer.isClosed()
            && this.voxelArgsCapacity >= needed) {
            return;
        }
        int capacity = Math.max(needed, Math.max(this.voxelArgsCapacity * 2, 5 * 256));
        closeVoxelArgs();
        long bytes = (long) capacity * 4L;
        Dx12GpuBuffer buffer = new Dx12GpuBuffer(GpuBuffer.USAGE_MAP_WRITE, bytes);
        GpuBufferSlice.MappedView view = buffer.map(0L, bytes, false, true);
        this.voxelArgsBuffer = buffer;
        this.voxelArgsView = view;
        this.voxelArgsData = view.data().order(ByteOrder.LITTLE_ENDIAN);
        this.voxelArgsCapacity = capacity;
    }

    /**
     * 把一批可见块写成 DrawIndexed 参数。返回参数在缓冲里的 int 下标；绘制时
     * 乘 4 变成字节偏移。baseVertex 指向共享顶点缓冲里的块起点。
     */
    private int fillVoxelArgs(List<MeshGpu> draws, boolean opaque) {
        ensureVoxelArgs(draws.size());
        int perSlot = Math.max(5, this.voxelArgsCapacity / VOXEL_ARGS_SLOTS);
        int slot = this.voxelArgsSlot++ % VOXEL_ARGS_SLOTS;
        int base = slot * perSlot;
        ByteBuffer data = this.voxelArgsData;
        for (int i = 0; i < draws.size(); i++) {
            MeshGpu g = draws.get(i);
            int offset = (base + i * 5) * 4;
            data.putInt(offset, (opaque ? g.opaqueFaces : g.glassDrawFaces) * 6);
            data.putInt(offset + 4, 1);
            data.putInt(offset + 8, 0);
            data.putInt(offset + 12, opaque ? g.opaqueOffset : g.waterOffset);
            data.putInt(offset + 16, 0);
        }
        return base;
    }

    /**
     * 从常驻缓冲分配一段顶点区间；优先复用已经离开在飞帧的空闲区间。
     *
     * <p>复用延迟从「3 个顶点槽 × 2 = 6 次重建」收到 2 次重建：一次重建间隔
     * {@link #VOXEL_REBUILD_INTERVAL} 帧（默认 8），两次就是 16 帧，远大于
     * swapchain 的 2~3 帧在飞延迟。之前等 6 次重建（48 帧）时，飞行中每次
     * 换中心释放的几十 MB 区间六个重建周期内都不能用，bump 指针只能一路涨到
     * 44M 顶点上限，然后整份重排（重写 ~1GB）——表现就是每隔几秒一次长卡顿。
     *
     * <p>用「最佳适配」而不是第一个能放下的：释放出来的区间大小是各区块网格的
     * 面数，大小差异很大，第一次适配容易把大区间切碎，之后大网格又装不进去。
     */
    private int allocVoxelVertices(int count) {
        int best = -1;
        for (int i = 0; i < this.voxelFreeRanges.size(); i++) {
            int[] range = this.voxelFreeRanges.get(i);
            if (range[2] + 2 > this.voxelFrameCounter || range[1] < count) {
                continue;
            }
            if (best < 0 || range[1] < this.voxelFreeRanges.get(best)[1]) {
                best = i;
            }
        }
        if (best >= 0) {
            int[] range = this.voxelFreeRanges.get(best);
            int offset = range[0];
            if (range[1] == count) {
                this.voxelFreeRanges.remove(best);
            } else {
                range[0] += count;
                range[1] -= count;
            }
            return offset;
        }
        int offset = this.voxelPersistentUsed;
        if (offset + count > VOXEL_MAX_VERTICES) {
            // 交给调用方走整份重排；绝不让 uploadVoxelMesh 写越界。
            return -1;
        }
        this.voxelPersistentUsed += count;
        return offset;
    }

    /**
     * 释放一段顶点区间，并把它和相邻的空闲区间合并。
     *
     * <p>不合并的话，一次换中心释放的连续区间会被拆成几百个「按区块」的碎片；
     * 新网格虽然总量够，却找不到足够大的连续段，只能继续 bump。
     * 合并后的 {@code freeFrame} 取较晚的一次，避免刚释放的区间被立即复用。
     */
    private void freeVoxelRange(int offset, int count) {
        int frame = this.voxelFrameCounter;
        for (int i = 0; i < this.voxelFreeRanges.size(); ) {
            int[] range = this.voxelFreeRanges.get(i);
            if (range[0] + range[1] == offset) {
                offset = range[0];
                count += range[1];
                frame = Math.max(frame, range[2]);
                this.voxelFreeRanges.remove(i);
                i = 0;
                continue;
            }
            if (offset + count == range[0]) {
                count += range[1];
                frame = Math.max(frame, range[2]);
                this.voxelFreeRanges.remove(i);
                i = 0;
                continue;
            }
            i++;
        }
        this.voxelFreeRanges.add(new int[]{offset, count, frame});
    }

    /**
     * 把一个网格的 32B 顶点写到当前在飞的顶点槽位（CPU 映射 UPLOAD）。
     *
     * <p>只写当前槽位：增量上传的偏移都是新分配的，不在上一帧的绘制列表里；
     * 整份重排会先切到另一个槽位（见 {@link #updateVoxelMesh}），所以永远
     * 不会写到 GPU 正在读的那一份。
     */
    /**
     * 把网格顶点写进 CPU 镜像（与显存缓冲同偏移）。
     *
     * @return 写入字节数；镜像未就绪返回 0
     */
    private int stageVoxelMesh(LodVoxelMesher.Mesh mesh, int offset) {
        ByteBuffer data = this.voxelVertexStagingData;
        if (data == null) {
            return 0;
        }
        data.position(offset * VOXEL_VERTEX_STRIDE);
        data.put(mesh.vertices());
        return mesh.vertices().length;
    }

    private void closeVoxelArgs() {
        if (this.voxelArgsView != null) {
            try {
                this.voxelArgsView.close();
            } catch (Throwable ignored) {
            }
            this.voxelArgsView = null;
        }
        if (this.voxelArgsBuffer != null) {
            try {
                this.voxelArgsBuffer.close();
            } catch (Throwable ignored) {
            }
            this.voxelArgsBuffer = null;
        }
        this.voxelArgsData = null;
        this.voxelArgsCapacity = 0;
    }

    // ------------------------------------------------------------------
    // GPU 可见性剔除（Voxy MDIC 的 DX12 对应实现）
    // ------------------------------------------------------------------

    /**
     * 准备 GPU 剔除资源：管线、条目缓冲（SRV）、不透明/玻璃参数缓冲（UAV）和计数缓冲。
     *
     * @return 是否可用；失败时置 {@link #voxelCullFailed} 并永久回退 CPU 筛选
     */
    private boolean ensureVoxelCull(int entries) {
        if (this.voxelCullFailed) {
            return false;
        }
        try {
            if (this.voxelCullPipeline == 0L) {
                long handle = Dx12Native.dx12CreateComputePipeline(
                    VOXEL_CULL_SHADER.getBytes(StandardCharsets.UTF_8),
                    2, 5, VOXEL_CULL_CONST_COUNT);
                if (handle == 0L) {
                    LOGGER.error("[lod] GPU 剔除管线创建失败，回退 CPU 视锥筛选");
                    this.voxelCullFailed = true;
                    return false;
                }
                this.voxelCullPipeline = handle;
            }
            int capacity = Math.max(entries, 1024);
            boolean entriesMissing = this.voxelCullEntries[0] == null
                || this.voxelCullEntries[0].isClosed()
                || this.voxelCullEntryCapacity < capacity;
            if (entriesMissing) {
                int newCapacity = Math.max(capacity,
                    Math.max(this.voxelCullEntryCapacity * 2, 4096));
                closeVoxelCullBuffers();
                long bytes = (long) newCapacity * VOXEL_CULL_ENTRY_STRIDE;
                for (int slot = 0; slot < VOXEL_CULL_ENTRY_SLOTS; slot++) {
                    Dx12GpuBuffer buffer = new Dx12GpuBuffer(GpuBuffer.USAGE_MAP_WRITE, bytes);
                    GpuBufferSlice.MappedView view = buffer.map(0L, bytes, false, true);
                    this.voxelCullEntries[slot] = buffer;
                    this.voxelCullEntriesViews[slot] = view;
                    this.voxelCullEntriesData[slot] =
                        view.data().order(ByteOrder.LITTLE_ENDIAN);
                }
                this.voxelCullEntryCapacity = newCapacity;
                this.voxelCullEntryCount = 0;
                this.voxelCullEntrySlot = 0;
            }
            if (this.voxelOpaqueArgsGpu == null || this.voxelOpaqueArgsGpu.isClosed()
                || this.voxelCullArgsCapacity < capacity) {
                int newCapacity = Math.max(capacity,
                    Math.max(this.voxelCullArgsCapacity * 2, 4096));
                closeVoxelCullArgs();
                long bytes = (long) newCapacity * VOXEL_DRAW_ARG_INTS * 4L;
                this.voxelOpaqueArgsGpu = new Dx12GpuBuffer(BUFFER_USAGE_UAV, bytes);
                this.voxelGlassArgsGpu = new Dx12GpuBuffer(BUFFER_USAGE_UAV, bytes);
                this.voxelFarOpaqueArgsGpu = new Dx12GpuBuffer(BUFFER_USAGE_UAV, bytes);
                this.voxelFarGlassArgsGpu = new Dx12GpuBuffer(BUFFER_USAGE_UAV, bytes);
                this.voxelCullCounter = new Dx12GpuBuffer(BUFFER_USAGE_UAV, 32L);
                this.voxelCullArgsCapacity = newCapacity;
            }
            if (this.voxelCullReadback == null || this.voxelCullReadback.isClosed()
                || this.voxelCullReadbackOuter == null || this.voxelCullReadbackOuter.isClosed()) {
                this.voxelCullReadback = new Dx12GpuBuffer(GpuBuffer.USAGE_MAP_READ, 32L);
                this.voxelCullReadbackOuter = new Dx12GpuBuffer(GpuBuffer.USAGE_MAP_READ, 32L);
            }
            ensureHzbResources();
            return true;
        } catch (Throwable t) {
            LOGGER.error("[lod] GPU 剔除资源准备失败，回退 CPU 视锥筛选", t);
            this.voxelCullFailed = true;
            return false;
        }
    }

    /** 登记一次跨帧整份重排：先把新偏移表算好，绘制继续用旧槽位。 */
    private void beginVoxelRelayout() {
        this.voxelRelayoutGpu.clear();
        this.voxelRelayoutGpu.addAll(this.voxelSelectedGpu);
        this.voxelRelayoutOffsets.clear();
        int used = 0;
        for (MeshGpu gpu : this.voxelRelayoutGpu) {
            int verts = gpu.mesh.faces() * 4;
            this.voxelRelayoutOffsets.put(gpu.mesh, used);
            used += verts;
        }
        this.voxelRelayoutUsed = used;
        this.voxelRelayoutCursor = 0;
        this.voxelRelayoutSlot = (this.voxelVertexSlot + 1) % VOXEL_VERTEX_SLOTS;
        this.voxelRelayoutPending = true;
        this.voxelRelayoutCount++;
    }

    /**
     * 推进一次跨帧重排。
     *
     * @return 是否仍在进行（{@code false} 表示本帧已完成切换或已放弃）
     */
    private boolean advanceVoxelRelayout(long ctx) {
        int slot = this.voxelRelayoutSlot;
        try {
            ensureVoxelBuffers(ctx, slot, this.voxelRelayoutUsed, 0);
            Dx12GpuBuffer target = this.voxelVertexBuffers[slot];
            long budget = VOXEL_RELAYOUT_BYTES_PER_FRAME;
            long written = 0;
            while (this.voxelRelayoutCursor < this.voxelRelayoutGpu.size()
                && written < budget) {
                MeshGpu gpu = this.voxelRelayoutGpu.get(this.voxelRelayoutCursor++);
                int at = this.voxelRelayoutOffsets.get(gpu.mesh);
                int bytes = stageVoxelMesh(gpu.mesh, at);
                if (bytes > 0) {
                    Dx12Native.dx12CopyBuffer(ctx, this.voxelVertexStaging.handle(),
                        (long) at * VOXEL_VERTEX_STRIDE, target.handle(),
                        (long) at * VOXEL_VERTEX_STRIDE, bytes);
                    written += bytes;
                }
            }
            if (this.voxelRelayoutCursor < this.voxelRelayoutGpu.size()) {
                return true;
            }
            // 全部拷贝完成：切到新槽位、换偏移表、重建剔除条目。
            for (MeshGpu gpu : this.voxelRelayoutGpu) {
                int at = this.voxelRelayoutOffsets.get(gpu.mesh);
                gpu.opaqueOffset = at;
                gpu.waterOffset = at + gpu.opaqueFaces * 4;
            }
            this.voxelMeshOffsets.clear();
            this.voxelMeshOffsets.putAll(this.voxelRelayoutOffsets);
            this.voxelVertexSlot = slot;
            this.voxelPersistentUsed = this.voxelRelayoutUsed;
            this.voxelFreeRanges.clear();
            this.voxelUploadScratch.clear();
            this.voxelDrawnGpu.clear();
            this.voxelDrawnGpu.addAll(this.voxelRelayoutGpu);
            this.voxelRelayoutPending = false;
            this.voxelRelayoutGpu.clear();
            this.voxelRelayoutOffsets.clear();
            rebuildVoxelCullEntries();
            return false;
        } catch (Throwable t) {
            LOGGER.error("[lod] 顶点缓冲重排失败，保留旧几何", t);
            this.voxelRelayoutPending = false;
            this.voxelRelayoutGpu.clear();
            this.voxelRelayoutOffsets.clear();
            return false;
        }
    }

    /**
     * 把当前正在显示的区块列表写进 GPU 条目缓冲。只在几何变化时调用
     * （{@link #updateVoxelMesh} 重拼后），不是每帧。
     */
    private void rebuildVoxelCullEntries() {
        int count = this.voxelDrawnGpu.size();
        if (count == 0) {
            this.voxelCullEntryCount = 0;
            return;
        }
        if (!ensureVoxelCull(count)) {
            return;
        }
        // 换到下一个槽位写：上一份条目还在被在飞帧的 compute 读取。
        this.voxelCullEntrySlot = (this.voxelCullEntrySlot + 1) % VOXEL_CULL_ENTRY_SLOTS;
        ByteBuffer data = this.voxelCullEntriesData[this.voxelCullEntrySlot];
        if (data == null) {
            this.voxelCullEntryCount = 0;
            return;
        }
        int offset = 0;
        for (int i = 0; i < count; i++) {
            MeshGpu gpu = this.voxelDrawnGpu.get(i);
            AABB box = gpu.aabb;
            // 必须严格匹配 HLSL 的 Entry 布局：
            //   float4 boxMin; float4 boxMax; uint4 meta;
            // 每个 float4/uint4 占 16B，所以 boxMin.w / boxMax.w 是填充位，
            // meta 从 offset 32 开始。之前把 6 个 float 紧排后直接写 meta，
            // 导致 boxMax 读到 (maxY,maxZ,opaqueOffset)，meta 整体错位，
            // GPU 剔除会把大片区块误杀、并用错误的 baseVertex 画碎片。
            // 世界坐标很大时 float 会有亚方块级误差，剔除再外扩 2 格：宁可多画，
            // 也绝不能把边缘仍在画面里的区块误剔掉（一剔就是整块闪洞）。
            data.putFloat(offset, (float) (box.minX - CULL_MARGIN));
            data.putFloat(offset + 4, (float) box.minY);
            data.putFloat(offset + 8, (float) (box.minZ - CULL_MARGIN));
            data.putFloat(offset + 12, 0.0f); // boxMin.w 填充
            data.putFloat(offset + 16, (float) (box.maxX + CULL_MARGIN));
            data.putFloat(offset + 20, (float) box.maxY);
            data.putFloat(offset + 24, (float) (box.maxZ + CULL_MARGIN));
            data.putFloat(offset + 28, 0.0f); // boxMax.w 填充
            data.putInt(offset + 32, gpu.opaqueOffset);
            data.putInt(offset + 36, gpu.opaqueFaces * 6);
            data.putInt(offset + 40, gpu.waterOffset);
            data.putInt(offset + 44, gpu.glassDrawFaces * 6);
            offset += VOXEL_CULL_ENTRY_STRIDE;
        }
        this.voxelCullEntryCount = count;
    }

    /**
     * 在渲染 pass 之外执行两次 dispatch：先清计数，再逐区块剔除并把
     * {@code DrawIndexed} 参数压实到连续槽位。写入的计数由后面的
     * {@code ExecuteIndirect} 直接读取。
     */
    private void dispatchVoxelCull(long ctx, float[] voxelViewProj,
                                   float cameraX, float cameraY, float cameraZ,
                                   int mode, int clearMask) {
        if (this.voxelCullEntryCount <= 0 || this.voxelCullPipeline == 0L) {
            return;
        }
        int[] c = this.voxelCullConstants;
        for (int i = 0; i < 16; i++) {
            c[i] = Float.floatToRawIntBits(voxelViewProj[i]);
        }
        // 条目 AABB 是世界坐标，ViewProj 不含平移，所以这里减掉的必须是相机坐标。
        c[16] = Float.floatToRawIntBits(cameraX);
        c[17] = Float.floatToRawIntBits(cameraY);
        c[18] = Float.floatToRawIntBits(cameraZ);
        // CameraPos.w 原本是填充位，现在用来传「内圈半径（方块）」。
        c[19] = Float.floatToRawIntBits(VOXEL_INNER_RADIUS);
        c[20] = this.voxelCullEntryCount;
        c[21] = mode;
        c[22] = this.voxelCullArgsCapacity;
        c[23] = clearMask;
        // Hzb = (网格宽, 网格高, 0, 0)：遮挡测试按它把屏幕坐标映射到网格。
        c[24] = HZB_GRID;
        c[25] = HZB_GRID;
        c[26] = 0;
        c[27] = 0;

        long[] srv = {
            this.voxelCullEntries[this.voxelCullEntrySlot].handle(),
            // t1 在模式 1/3/4 下不会被读取：HZB 缓冲不可用时用条目缓冲占位，
            // 保证描述符表始终完整（少一个绑定 native 会直接拒绝 dispatch）。
            (this.hzbGridBuffer != null && !this.hzbGridBuffer.isClosed()
                ? this.hzbGridBuffer
                : this.voxelCullEntries[this.voxelCullEntrySlot]).handle()
        };
        boolean gridReady = this.hzbGridBuffer != null && !this.hzbGridBuffer.isClosed();
        int[] srvOffsets = {0, 0};
        int[] srvCounts = {this.voxelCullEntryCapacity,
            gridReady ? HZB_GRID * HZB_GRID : 1};
        int[] srvStrides = {VOXEL_CULL_ENTRY_STRIDE, 4};
        long[] uav = {
            this.voxelOpaqueArgsGpu.handle(),
            this.voxelGlassArgsGpu.handle(),
            this.voxelFarOpaqueArgsGpu.handle(),
            this.voxelFarGlassArgsGpu.handle(),
            this.voxelCullCounter.handle()
        };
        int[] uavOffsets = {0, 0, 0, 0, 0};
        int[] uavCounts = {
            this.voxelCullArgsCapacity * VOXEL_DRAW_ARG_INTS,
            this.voxelCullArgsCapacity * VOXEL_DRAW_ARG_INTS,
            this.voxelCullArgsCapacity * VOXEL_DRAW_ARG_INTS,
            this.voxelCullArgsCapacity * VOXEL_DRAW_ARG_INTS,
            8
        };
        int[] uavStrides = {4, 4, 4, 4, 4};

        int groups = (this.voxelCullEntryCount + COMPUTE_GROUP_SIZE - 1) / COMPUTE_GROUP_SIZE;
        if (mode == VOXEL_CULL_MODE_CLEAR) {
            groups = 1;
        }
        String failure = Dx12Native.dx12DispatchCompute(ctx, this.voxelCullPipeline, c,
            srv, srvOffsets, srvCounts, srvStrides, null,
            uav, uavOffsets, uavCounts, uavStrides, groups, 1, 1);
        if (failure != null) {
            LOGGER.error("[lod] GPU 剔除 dispatch 失败（模式 {}），回退 CPU 筛选：{}",
                mode, failure);
            this.voxelCullFailed = true;
        }
    }

    /** 清零间接计数（必须独立 dispatch，避免与累加竞态）。mask: bit0=近圈对, bit1=远景对。 */
    private void dispatchVoxelCullClear(long ctx, int mask) {
        if (this.voxelCullEntryCount > 0 && this.voxelCullPipeline != 0L) {
            dispatchVoxelCull(ctx, IDENTITY_VIEW_PROJ, 0.0f, 0.0f, 0.0f,
                VOXEL_CULL_MODE_CLEAR, mask);
        }
    }

    /** 单位矩阵：清计数模式不会用到 ViewProj，但根常量必须填满。 */
    private static final float[] IDENTITY_VIEW_PROJ = {
        1, 0, 0, 0, 0, 1, 0, 0, 0, 0, 1, 0, 0, 0, 0, 1
    };

    /** 创建 HZB 管线与 128×128 深度网格缓冲；失败置 {@link #hzbDisabled}。 */
    private boolean ensureHzbResources() {
        if (this.hzbDisabled) {
            return false;
        }
        try {
            if (this.hzbGridBuffer == null || this.hzbGridBuffer.isClosed()) {
                this.hzbGridBuffer = new Dx12GpuBuffer(
                    BUFFER_USAGE_UAV, (long) HZB_GRID * HZB_GRID * 4L);
            }
            if (this.hzbBuildPipeline == 0L) {
                long handle = Dx12Native.dx12CreateComputePipeline(
                    HZB_BUILD_SHADER.getBytes(StandardCharsets.UTF_8), 1, 1, 4);
                if (handle == 0L) {
                    LOGGER.error("[lod] HZB 深度网格管线创建失败，回退纯视锥剔除");
                    this.hzbDisabled = true;
                    return false;
                }
                this.hzbBuildPipeline = handle;
                LOGGER.info("[lod] HZB 遮挡剔除已启用：{}x{} 深度网格（近圈先画，远景按网格剔除）",
                    HZB_GRID, HZB_GRID);
            }
            return true;
        } catch (Throwable t) {
            LOGGER.error("[lod] HZB 资源准备失败，回退纯视锥剔除", t);
            this.hzbDisabled = true;
            return false;
        }
    }

    /**
     * 把当前深度图压成 128×128 最小深度网格。必须在近圈体素画完之后、
     * 远景剔除之前调用（compute 不能录在 render pass 里，所以这里天然是
     * 「近圈 pass 结束 → 建网格 → 远景 pass」）。
     *
     * @return 是否可用；失败后本帧远景退回纯视锥剔除
     */
    private boolean buildHzbGrid(long ctx, int width, int height) {
        if (this.hzbDisabled || !ensureHzbResources()) {
            return false;
        }
        if (this.coverageDepthView == null || this.coverageDepthView.isClosed()) {
            return false;
        }
        this.hzbBuildConstants[0] = Math.max(1, width);
        this.hzbBuildConstants[1] = Math.max(1, height);
        this.hzbBuildConstants[2] = HZB_GRID;
        this.hzbBuildConstants[3] = 0;
        int groups = (HZB_GRID + 7) / 8;
        String failure = Dx12Native.dx12DispatchCompute(ctx, this.hzbBuildPipeline,
            this.hzbBuildConstants,
            new long[]{0L}, new int[]{0}, new int[]{0}, new int[]{0},
            new long[]{this.coverageDepthView.handle()},
            new long[]{this.hzbGridBuffer.handle()},
            new int[]{0}, new int[]{HZB_GRID * HZB_GRID}, new int[]{4},
            groups, groups, 1);
        if (failure != null) {
            LOGGER.error("[lod] HZB 深度网格 dispatch 失败，回退纯视锥剔除：{}", failure);
            this.hzbDisabled = true;
            return false;
        }
        return true;
    }

    /**
     * 把当前 4 个 GPU 绘制计数复制到 READBACK 缓冲（诊断用，16B）。
     * 每帧只做一次 16B 拷贝，不需要停帧等 GPU。
     */
    private void copyCullCounters(long ctx, Dx12GpuBuffer target) {
        if (target != null && !target.isClosed() && this.voxelCullCounter != null
            && !this.voxelCullCounter.isClosed()) {
            Dx12Native.dx12CopyBuffer(ctx, this.voxelCullCounter.handle(), 0L,
                target.handle(), 0L, 32L);
        }
    }

    private void closeVoxelCullBuffers() {
        for (int slot = 0; slot < VOXEL_CULL_ENTRY_SLOTS; slot++) {
            if (this.voxelCullEntriesViews[slot] != null) {
                try {
                    this.voxelCullEntriesViews[slot].close();
                } catch (Throwable ignored) {
                }
                this.voxelCullEntriesViews[slot] = null;
            }
            if (this.voxelCullEntries[slot] != null) {
                try {
                    this.voxelCullEntries[slot].close();
                } catch (Throwable ignored) {
                }
                this.voxelCullEntries[slot] = null;
            }
            this.voxelCullEntriesData[slot] = null;
        }
        this.voxelCullEntrySlot = 0;
        this.voxelCullEntryCapacity = 0;
        this.voxelCullEntryCount = 0;
    }

    private void closeVoxelCullArgs() {
        for (Dx12GpuBuffer buffer : new Dx12GpuBuffer[]{
            this.voxelOpaqueArgsGpu, this.voxelGlassArgsGpu,
            this.voxelFarOpaqueArgsGpu, this.voxelFarGlassArgsGpu,
            this.voxelCullCounter}) {
            if (buffer != null) {
                try {
                    buffer.close();
                } catch (Throwable ignored) {
                }
            }
        }
        this.voxelOpaqueArgsGpu = null;
        this.voxelGlassArgsGpu = null;
        this.voxelFarOpaqueArgsGpu = null;
        this.voxelFarGlassArgsGpu = null;
        this.voxelCullCounter = null;
        this.voxelCullArgsCapacity = 0;
    }

    /**
     * 建一张以相机为中心的高度场网格。
     *
     * <p>坐标轴从 0 向两侧生长：视距圈内用粗格宽（反正会被剔除），圈外先细后按固定
     * 张角等比放大（见 {@link #buildAxis}）。整张网格共享顶点，不存在拼接缝。
     */
    private void rebuildGeometry(long ctx, ClientLevel level, int centerX, int centerZ,
                                 int radiusBlocks, int base, float fineStart,
                                 int vanillaMinX, int vanillaMaxX,
                                 int vanillaMinZ, int vanillaMaxZ,
                                 int voxelMinX, int voxelMaxX,
                                 int voxelMinZ, int voxelMaxZ,
                                 int cameraBlockX, int cameraBlockZ) {
        long startNanos = System.nanoTime();
        // 原版方阵和体素矩形都换成相对网格中心的坐标；坐标轴会插进这些边界，
        // 保证格子要么完全在里面（跳过），要么完全在外面（高度场画），接缝干净。
        int vanillaRelMinX = vanillaMinX - centerX;
        int vanillaRelMaxX = vanillaMaxX - centerX;
        int vanillaRelMinZ = vanillaMinZ - centerZ;
        int vanillaRelMaxZ = vanillaMaxZ - centerZ;
        int[] axis = buildAxis(radiusBlocks, base, fineStart);
        // 让坐标轴落在体素覆盖矩形的四条边上。否则最外一圈格子会横跨接缝：
        // 高度场（插值斜平面）和体素（真实方块面）同时画同一段地形，在体素外缘
        // 形成一圈互相穿插的锯齿。体素覆盖越大，这一格越宽（400 方块外一格
        // 十几方块），穿模就越明显。对齐后格子要么完全在矩形内（跳过），要么
        // 完全在外（高度场画），接缝是干净的一条线。
        axis = alignAxisToVoxelRect(axis, vanillaRelMinX, vanillaRelMaxX,
            vanillaRelMinZ, vanillaRelMaxZ);
        axis = alignAxisToVoxelRect(axis, voxelMinX, voxelMaxX, voxelMinZ, voxelMaxZ);
        int n = axis.length;
        int vertexCount = n * n;
        int cellCount = (n - 1) * (n - 1);
        // GPU 建网开关：一旦失败就永久回退 CPU（每帧重试只会刷日志）
        boolean gpu = !this.computeFailed && ensureCompute(n, axis);
        // quad 模式每格 4 个顶点（斜顶面四个角）+ 共享静态索引，容量按硬上限截断
        // （compute 会丢弃放不下的格子）
        int quadVerts = Math.min(cellCount * 4, MAX_QUAD_VERTS);

        Slot slot = this.slots[this.rebuildIndex % GEOMETRY_SLOTS];
        if (slot == null) {
            slot = new Slot();
            this.slots[this.rebuildIndex % GEOMETRY_SLOTS] = slot;
        }
        this.rebuildIndex++;
        slot.ensure(gpu ? quadVerts : vertexCount, gpu ? 0 : cellCount * 6, gpu);
        if (gpu) {
            // 索引模式与地形无关，所有槽位共用一份；建不出来的话这一帧就退回 CPU
            ensureQuadIndex(quadVerts / 4);
            if (this.quadIndexBuffer == null) {
                gpu = false;
                slot.ensure(vertexCount, cellCount * 6, false);
            }
        }

        int[] heights = this.heightScratch;
        int[] colors = this.colorScratch;
        if (heights.length < vertexCount) {
            heights = new int[vertexCount];
            colors = new int[vertexCount];
            this.heightScratch = heights;
            this.colorScratch = colors;
        }

        // 1) 采样每个角点的真实高度与地表方块颜色
        int minBuildY = level.getMinY();
        int maxBuildY = level.getMaxY();
        int known = 0;
        // 真正参与绘制的角点数（跳过原版内圈/体素矩形内部那些永远不会出图的角点）。
        int needed = 0;
        // 「可见洞」按相机距离算：坐标轴是方的，四角在雾终点之外，那里的未探索
        // 区块永远补不上，不能算进补洞重试的判据。
        int camOffX = cameraBlockX - centerX;
        int camOffZ = cameraBlockZ - centerZ;
        long holeRadius = (long) (LOD_FOG_FAR_BLOCKS + 32.0f) * (long) (LOD_FOG_FAR_BLOCKS + 32.0f);
        int visibleHoles = 0;
        LodRegionCache.getInstance().resetSampleStats();
        for (int j = 0; j < n; j++) {
            int z = centerZ + axis[j];
            int dz = axis[j] - camOffZ;
            for (int i = 0; i < n; i++) {
                int x = centerX + axis[i];
                int index = j * n + i;
                // 高度场现在整张铺满（作为深度≈0 的背景），所有角点都要采样；
                // 不能再按原版/体素矩形跳过，否则矩形里那块一旦缺失就是天空洞。
                needed++;
                long sample = sampleCorner(level, x, z);
                int height = (int) (sample >> 32);
                if (height < minBuildY || height > maxBuildY) {
                    // 未探索到 / 高度图损坏：当作未知，绝不写进顶点
                    heights[index] = UNKNOWN_HEIGHT;
                    colors[index] = -1;
                    int dx = axis[i] - camOffX;
                    if ((long) dx * dx + (long) dz * dz <= holeRadius) {
                        visibleHoles++;
                    }
                    continue;
                }
                heights[index] = height;
                colors[index] = (int) sample;
                known++;
            }
        }

        // 1a) 先削掉孤立的单点尖刺/凹坑，否则树干会在远景里变成一根根锥子
        removeIsolatedSpikes(heights, n, vertexCount);

        int seaLevel = level.getSeaLevel();
        int snowLine = seaLevel + SNOW_ABOVE_SEA;

        // 1b) 顶点：GPU 可用时把降噪 / 分层配色 / 方向光烘焙整段交给 compute，
        // 主线程只负责采样与索引；compute 失败则本帧立刻回退 CPU，之后永久走 CPU。
        boolean gpuOk = false;
        if (gpu) {
            String failure = dispatchVertexBuild(ctx, slot, heights, colors, vertexCount, n,
                seaLevel, snowLine, quadVerts, vanillaRelMinX, vanillaRelMaxX,
                vanillaRelMinZ, vanillaRelMaxZ,
                voxelMinX, voxelMaxX, voxelMinZ, voxelMaxZ);
            if (failure == null) {
                gpuOk = true;
            } else {
                LOGGER.error("[lod] GPU 建网失败，永久回退 CPU 路径：{}", failure);
                this.computeFailed = true;
                // 顶点缓冲换回 CPU 可映射的 UPLOAD 资源
                slot.ensure(vertexCount, cellCount * 6, false);
            }
        }
        if (!gpuOk) {
            smoothHeights(axis, heights, n, vertexCount);
            // 和 compute 路径一致：高度场只是背景，压到海平面附近并统一成低饱和
            // 地表色，避免楼顶色块被粗格插值成巨幅彩色布帘。
            int backdropCap = seaLevel + 8;
            for (int k = 0; k < heights.length; k++) {
                if (heights[k] != UNKNOWN_HEIGHT) {
                    heights[k] = Math.min(heights[k], backdropCap);
                }
            }
            Arrays.fill(colors, 0x6E7B63);
            writeVerticesCpu(axis, heights, colors, n, slot.vertexData, seaLevel, snowLine);
        }

        // 2) 索引：quad 模式的索引是共享的静态模式（GPU 写顶点、GPU 给绘制参数），
        //    CPU 路径才连三角形，且整块落在原版视距内的跳过、四个角都有效才画。
        int indexCount = 0;
        int emitted = 0;
        if (!gpuOk) {
            ByteBuffer indices = slot.indexData;
            for (int j = 0; j < n - 1; j++) {
                for (int i = 0; i < n - 1; i++) {
                    int a = j * n + i;
                    int b = a + 1;
                    int d = a + n;
                    int c = d + 1;
                    if (heights[a] == UNKNOWN_HEIGHT || heights[b] == UNKNOWN_HEIGHT
                        || heights[c] == UNKNOWN_HEIGHT || heights[d] == UNKNOWN_HEIGHT) {
                        continue;
                    }
                    int rx0 = axis[i];
                    int rx1 = axis[i + 1];
                    int rz0 = axis[j];
                    int rz1 = axis[j + 1];
                    // 高度场整张铺满，作为深度≈0 的背景兜底；不再按矩形剔除，
                    // 否则某个体素区块缺失时会在它所在的位置留下天空洞。
                    // 坐标轴仍然对齐原版/体素边界，接缝处不会横跨格子。
                    putIndex(indices, indexCount, a);
                    putIndex(indices, indexCount + 1, b);
                    putIndex(indices, indexCount + 2, c);
                    putIndex(indices, indexCount + 3, a);
                    putIndex(indices, indexCount + 4, c);
                    putIndex(indices, indexCount + 5, d);
                    indexCount += 6;
                    emitted++;
                }
            }
        }

        slot.indexCount = indexCount;
        this.geometry = slot;
        // 供重建判据判断「这次是不是一个角点都没采到」，需要定期重试
        this.builtKnown = known;
        this.builtTotal = needed;
        this.builtVisibleHoles = visibleHoles;

        long now = System.nanoTime();
        // 前 10 次重建全部打印（进世界后地形一圈圈长出来的过程），之后恢复 5 秒节流。
        if (this.heightfieldBuilds <= 10 || now - this.lastDiagnosticNanos > 5_000_000_000L) {
            this.lastDiagnosticNanos = now;
            // GPU 路径的可见 quad 数由 compute 阶段的 InterlockedAdd 决定，CPU 侧拿不到，
            // 这里打的是容量（quadVerts / 4），不要再显示成 0。
            // 真实接缝格宽 = 细格段<b>第一格</b>的宽度。以前的判定取的是
            // axis[k] - axis[k-1]，命中的是粗格段（32 方块）的最后一格，于是日志
            // 一直显示 32，看起来像接缝处有 32 方块的大台阶。
            int seamCell = 0;
            for (int k = 1; k + 1 < n; k++) {
                if (axis[k] >= fineStart) {
                    seamCell = axis[k + 1] - axis[k];
                    break;
                }
            }
            // 远端格宽不能取 axis[n-1] - axis[n-2]：等比段收尾时最后一环被硬夹到
            // maxRadius，会截成 1 方块，日志于是谎报「远端格宽=1」。取细格段起点
            // 之后的最大格宽，才是真正能代表远景精度的数字；不能把细格段之前的
            // 32 方块粗格（被原版/体素盖住、不可见）算进来。
            int farCell = 0;
            for (int k = n / 2; k + 1 < n; k++) {
                if (axis[k] >= fineStart) {
                    farCell = Math.max(farCell, axis[k + 1] - axis[k]);
                }
            }
            LOGGER.info("[lod] 网格={}x{} 重建={} 接缝格宽={} 远端格宽={} {} 已采样={}/{} 可见洞={} 地形格={} 顶点容量={} 索引={} 缓存区块={} 列版本={} 体素面={} 体素半径={} 磁盘采样[{}] 存储[{}] 耗时={}ms",
                n - 1, n - 1, this.heightfieldBuilds, seamCell, farCell, gpuOk ? "GPU-block" : "CPU",
                known, vertexCount, visibleHoles,
                gpuOk ? quadVerts / 4 : emitted,
                gpuOk ? quadVerts : vertexCount, gpuOk ? quadVerts / 4 * 6 : indexCount,
                LodRegionCache.getInstance().cachedCount(),
                LodRegionCache.getInstance().columnVersion(),
                this.voxelFaceCount, (int) this.voxelCoverRadius,
                LodRegionCache.getInstance().sampleStats(),
                LodRegionCache.getInstance().storeStats(),
                (System.nanoTime() - startNanos) / 1_000_000L);
        }
    }

    /**
     * 削掉「孤立」的单点尖刺与凹坑。
     *
     * <p>高度取的是 {@code MOTION_BLOCKING_NO_LEAVES}：它跳过树叶，但树干本身挡光，
     * 所以树干那一列仍比周围地面高出四到七格。这一列一旦正好落在采样点上，远景里
     * 就是一根一格宽的锥子，再被侧面的泥土配色一刷，整片森林变成满地深棕色尖刺。
     *
     * <p>判据是「八个邻居全都比它低（或全都比它高）」：真实的地形台阶、山脊、悬崖
     * 至少在某一侧有同高的邻居，因此不会被误削；而树干是孤立的一根，四周必然是地面。
     */
    private void removeIsolatedSpikes(int[] heights, int n, int vertexCount) {
        int[] src = this.spikeScratch;
        if (src.length < vertexCount) {
            src = new int[vertexCount];
            this.spikeScratch = src;
        }
        System.arraycopy(heights, 0, src, 0, vertexCount);
        for (int j = 1; j < n - 1; j++) {
            for (int i = 1; i < n - 1; i++) {
                int index = j * n + i;
                int height = src[index];
                if (height == UNKNOWN_HEIGHT) {
                    continue;
                }
                int maxNeighbor = Integer.MIN_VALUE;
                int minNeighbor = Integer.MAX_VALUE;
                boolean allKnown = true;
                for (int dj = -1; dj <= 1 && allKnown; dj++) {
                    for (int di = -1; di <= 1; di++) {
                        if (di == 0 && dj == 0) {
                            continue;
                        }
                        int nh = src[index + dj * n + di];
                        if (nh == UNKNOWN_HEIGHT) {
                            allKnown = false;
                            break;
                        }
                        if (nh > maxNeighbor) {
                            maxNeighbor = nh;
                        }
                        if (nh < minNeighbor) {
                            minNeighbor = nh;
                        }
                    }
                }
                if (!allKnown) {
                    continue;
                }
                if (height > maxNeighbor + PEAK_TOLERANCE) {
                    heights[index] = maxNeighbor;
                } else if (height < minNeighbor - PEAK_TOLERANCE) {
                    heights[index] = minNeighbor;
                }
            }
        }
    }

    /**
     * 远景降噪：格宽达到上百方块时，单个角点的山峰会被拉成一根巨锥，因此把角点高度
     * 往四邻域均值按格宽混合，并硬性限制偏离幅度。近处（格宽 &lt; {@link #SMOOTH_START}）
     * 完全不动，保证和原版地形贴合。
     *
     * <p>与 {@link #COMPUTE_SHADER} 中的 {@code SmoothH} 等价，仅在 GPU 建网不可用时使用。
     */
    private void smoothHeights(int[] axis, int[] heights, int n, int vertexCount) {
        int[] smoothed = this.smoothScratch;
        if (smoothed.length < vertexCount) {
            smoothed = new int[vertexCount];
            this.smoothScratch = smoothed;
        }
        for (int j = 0; j < n; j++) {
            for (int i = 0; i < n; i++) {
                int index = j * n + i;
                int height = heights[index];
                if (height == UNKNOWN_HEIGHT) {
                    smoothed[index] = UNKNOWN_HEIGHT;
                    continue;
                }
                int cell = cellWidth(axis, i, j);
                if (cell < SMOOTH_START) {
                    smoothed[index] = height;
                    continue;
                }
                int sum = 0;
                int count = 0;
                if (i > 0 && heights[index - 1] != UNKNOWN_HEIGHT) {
                    sum += heights[index - 1];
                    count++;
                }
                if (i + 1 < n && heights[index + 1] != UNKNOWN_HEIGHT) {
                    sum += heights[index + 1];
                    count++;
                }
                if (j > 0 && heights[index - n] != UNKNOWN_HEIGHT) {
                    sum += heights[index - n];
                    count++;
                }
                if (j + 1 < n && heights[index + n] != UNKNOWN_HEIGHT) {
                    sum += heights[index + n];
                    count++;
                }
                if (count == 0) {
                    smoothed[index] = height;
                    continue;
                }
                float average = sum / (float) count;
                float blend = Math.min(SMOOTH_MAX, (cell - SMOOTH_START) / SMOOTH_SPAN);
                float mixed = height + (average - height) * blend;
                float limit = Math.max(SMOOTH_LIMIT_MIN, cell * SMOOTH_LIMIT_SCALE);
                if (mixed > average + limit) {
                    mixed = average + limit;
                } else if (mixed < average - limit) {
                    mixed = average - limit;
                }
                smoothed[index] = Math.round(mixed);
            }
        }
        System.arraycopy(smoothed, 0, heights, 0, vertexCount);
    }

    /**
     * CPU 写顶点：真实高度 + 真实地表色，再按坡度/高度分层（岩、沙、雪、水）并烘焙方向光。
     *
     * <p><b>注意：CPU 兜底仍然是一张平滑高度场</b>（每个角点一个共享顶点，不做压平顶面
     * 和竖直墙）。GPU compute 建网失败时才会走到这里，优先保证「能画出来、不崩」；
     * Voxy 风格的方块面（压平顶面 + 竖直墙）只在 {@link #COMPUTE_SHADER} 路径里实现。
     */
    private void writeVerticesCpu(int[] axis, int[] heights, int[] colors, int n,
                                  ByteBuffer vertices, int seaLevel, int snowLine) {
        float[] gradient = this.gradientScratch;
        for (int j = 0; j < n; j++) {
            for (int i = 0; i < n; i++) {
                int index = j * n + i;
                int height = heights[index];
                if (height == UNKNOWN_HEIGHT) {
                    // 未探索到的角点：不写顶点，也不会有任何索引引用它
                    continue;
                }
                int rgb = colors[index];
                // 大格先向邻域均值色收敛，和 compute 的 AvgColor 同参数：不这样做，
                // 远景几十方块一格的四角各带一种地表色，插值出来就是放射状涂抹条纹。
                rgb = blendCellColor(axis, colors, n, i, j, rgb);
                gradient(axis, heights, n, i, j, gradient);
                float dhx = gradient[0];
                float dhz = gradient[1];
                float slope = (float) Math.sqrt(dhx * dhx + dhz * dhz);
                int alpha;
                if (LodRegionCache.isWater(rgb)) {
                    // 水体：换成偏暗的青蓝，并把 alpha 打成 0 交给像素着色器加水波
                    rgb = WATER_DEEP_COLOR;
                    alpha = 0;
                } else {
                    if (rgb < 0) {
                        rgb = FALLBACK_COLOR;
                    }
                    // 陡坡露岩：坡度越大越接近石头色，悬崖不再是「被拉长的草地」。
                    // 用平滑过渡而不是线性斜坡，相邻格不会一灰一绿地跳变（那就是竖条纹）。
                    float rock = Math.clamp((slope - ROCK_SLOPE) / ROCK_SPAN, 0.0f, 1.0f);
                    rgb = mixColor(rgb, ROCK_COLOR,
                        rock * rock * (3.0f - 2.0f * rock) * ROCK_MAX);
                    // 海平面附近的低平地带带一点沙色，海岸线因此看得出来
                    if (slope < 0.45f && height <= seaLevel + 4 && height >= seaLevel - 4) {
                        rgb = mixColor(rgb, SAND_COLOR, 0.35f);
                    }
                    // 与 compute 的 ShadeCorner 一致：大格向自然地形色收敛，
                    // 避免彩色城市地图在远景里插值成彩虹条纹。
                    float farBlend = Math.clamp((cellWidth(axis, i, j) - 2.0f) / 4.0f,
                        0.0f, 1.0f);
                    int natural = 0x6E8B4A;
                    if (height > snowLine) {
                        natural = 0xE4EBF1;
                    } else if (slope > 1.0f) {
                        natural = 0x8A8A8A;
                    }
                    rgb = mixColor(rgb, natural, farBlend);
                    // 不再按高度硬刷「积雪」：颜色来自地表方块自己的 MapColor。
                    alpha = 0xFF;
                }
                // 顶点坐标是相对网格中心的局部坐标（见 writeUniforms 里的 CameraPos），
                // 这样大世界坐标不会因为 float 精度产生抖动。方向光改由像素着色器按
                // 逐面法线计算（见 PIXEL_SHADER），这里只保留地表本色。
                putVertex(vertices, index, axis[i], height, axis[j], rgb, alpha);
            }
        }
    }

    /**
     * 把大格的角点颜色往 3×3 邻域均值收敛。
     *
     * <p>远景一格宽可达几十方块，四个角各取自己位置的地表方块 {@code MapColor} 再线性
     * 插值，会在地面上拉出一条条放射状彩色条纹。格宽 6 方块以内不混（近景保持逐方块
     * 配色），24 方块以上完全用均值色。水体与未知列不参与均值，避免整格被水蓝带偏。
     * 参数与 {@code COMPUTE_SHADER} 的 {@code AvgColor} 保持一致。
     */
    private static int blendCellColor(int[] axis, int[] colors, int n, int i, int j, int rgb) {
        if (rgb < 0 || LodRegionCache.isWater(rgb)) {
            return rgb;
        }
        float blend = Math.clamp((cellWidth(axis, i, j) - 6.0f) / 18.0f, 0.0f, 1.0f);
        if (blend <= 0.0f) {
            return rgb;
        }
        int sumR = 0;
        int sumG = 0;
        int sumB = 0;
        int count = 0;
        for (int dz = -1; dz <= 1; dz++) {
            int z = j + dz;
            if (z < 0 || z >= n) {
                continue;
            }
            for (int dx = -1; dx <= 1; dx++) {
                int x = i + dx;
                if (x < 0 || x >= n) {
                    continue;
                }
                int c = colors[z * n + x];
                if (c < 0 || LodRegionCache.isWater(c)) {
                    continue;
                }
                sumR += (c >> 16) & 0xFF;
                sumG += (c >> 8) & 0xFF;
                sumB += c & 0xFF;
                count++;
            }
        }
        if (count == 0) {
            return rgb;
        }
        int average = ((sumR / count) << 16) | ((sumG / count) << 8) | (sumB / count);
        return mixColor(rgb, average, blend);
    }

    // ------------------------------------------------------------------
    // GPU 建网
    // ------------------------------------------------------------------

    /**
     * 准备 compute 资源：管线、坐标轴（t1）与角点（t0）。
     *
     * <p>两个输入都是 UPLOAD 堆上的可映射缓冲（SRV 允许），只有输出顶点缓冲必须落在
     * DEFAULT 堆并带 ALLOW_UNORDERED_ACCESS —— 因此顶点缓冲一律不可 map。
     */
    private boolean ensureCompute(int n, int[] axis) {
        try {
            if (this.computePipeline == 0L) {
                long handle;
                try {
                    handle = Dx12Native.dx12CreateComputePipeline(
                        COMPUTE_SHADER.getBytes(StandardCharsets.UTF_8), 2, 3, COMPUTE_CONST_COUNT);
                } catch (Throwable t) {
                    LOGGER.error("[lod] compute 管线创建失败，回退 CPU 建网：{}", t.getMessage());
                    this.computeFailed = true;
                    return false;
                }
                if (handle == 0L) {
                    LOGGER.error("[lod] compute 管线创建失败，回退 CPU 建网");
                    this.computeFailed = true;
                    return false;
                }
                this.computePipeline = handle;
            }

            if (this.axisBuffer == null || this.axisBuffer.isClosed()
                || this.axisCapacity < n) {
                closeAxis();
                long bytes = (long) n * 4L;
                this.axisBuffer = new Dx12GpuBuffer(GpuBuffer.USAGE_MAP_WRITE, bytes);
                this.axisView = this.axisBuffer.map(0L, bytes, false, true);
                this.axisData = this.axisView.data();
                this.axisData.order(ByteOrder.LITTLE_ENDIAN);
                this.axisCapacity = n;
            }
            for (int i = 0; i < n; i++) {
                this.axisData.putInt(i * 4, axis[i]);
            }

            long vertexCount = (long) n * n;
            if (this.cornerBuffer == null || this.cornerBuffer.isClosed()
                || this.cornerCapacity < vertexCount) {
                closeCorners();
                long bytes = vertexCount * CORNER_STRIDE;
                this.cornerBuffer = new Dx12GpuBuffer(GpuBuffer.USAGE_MAP_WRITE, bytes);
                this.cornerView = this.cornerBuffer.map(0L, bytes, false, true);
                this.cornerData = this.cornerView.data();
                this.cornerData.order(ByteOrder.LITTLE_ENDIAN);
                this.cornerCapacity = (int) vertexCount;
            }
            return true;
        } catch (Throwable t) {
            LOGGER.error("[lod] GPU 建网资源准备失败，回退 CPU 建网", t);
            this.computeFailed = true;
            return false;
        }
    }

    /**
     * 保证共享静态索引模式够 {@code cells} 格用：第 k 格写
     * {@code 4k+{0,1,2, 0,2,3}}（一个顶面两个三角形，顶点就是四个角）。
     *
     * <p>整份模式与具体地形无关，所以只分配一次、所有槽位共用；容量不够时才重建。
     */
    private void ensureQuadIndex(int cells) {
        if (cells <= this.quadIndexCells && this.quadIndexBuffer != null
            && !this.quadIndexBuffer.isClosed()) {
            return;
        }
        int capacity = Math.max(cells, Math.max(this.quadIndexCells * 2, 1024));
        long bytes = (long) capacity * 6L * 4L;
        try {
            if (this.quadIndexView != null) {
                try {
                    this.quadIndexView.close();
                } catch (Throwable ignored) {
                }
                this.quadIndexView = null;
            }
            if (this.quadIndexBuffer != null) {
                try {
                    this.quadIndexBuffer.close();
                } catch (Throwable ignored) {
                }
                this.quadIndexBuffer = null;
            }
            this.quadIndexCells = 0;
            Dx12GpuBuffer buffer = new Dx12GpuBuffer(
                GpuBuffer.USAGE_MAP_WRITE | GpuBuffer.USAGE_INDEX, bytes);
            GpuBufferSlice.MappedView view = buffer.map(0L, bytes, false, true);
            IntBuffer indices = view.data().asIntBuffer();
            for (int k = 0; k < capacity; k++) {
                int v = k * 4;
                int o = k * 6;
                // 顶面：0,1,2 / 0,2,3
                indices.put(o, v);
                indices.put(o + 1, v + 1);
                indices.put(o + 2, v + 2);
                indices.put(o + 3, v);
                indices.put(o + 4, v + 2);
                indices.put(o + 5, v + 3);
            }
            this.quadIndexBuffer = buffer;
            this.quadIndexView = view;
            this.quadIndexCells = capacity;
        } catch (Throwable t) {
            LOGGER.error("[lod] 共享静态索引缓冲创建失败，回退 CPU 建网", t);
            this.computeFailed = true;
        }
    }

    /**
     * 把采样好的角点交给 compute 展开成顶点。
     *
     * <p>分三个 pass：先把计数器清零（缓冲首帧内容未定义）、再让每个格子抢 4 个槽位
     * 写一个四角各自取高的斜顶面、最后把总顶点数翻译成 {@code ExecuteIndirect} 的参数。
     * 主线程全程不回读。
     *
     * @return {@code null} 表示成功，否则为失败原因（调用方据此永久回退 CPU）
     */
    private String dispatchVertexBuild(long ctx, Slot slot, int[] heights, int[] colors,
                                       int vertexCount, int n, int seaLevel, int snowLine,
                                       int maxVerts,
                                       int vanillaMinX, int vanillaMaxX,
                                       int vanillaMinZ, int vanillaMaxZ,
                                       int voxelMinX, int voxelMaxX, int voxelMinZ, int voxelMaxZ) {
        ByteBuffer corners = this.cornerData;
        for (int k = 0; k < vertexCount; k++) {
            int offset = k * CORNER_STRIDE;
            corners.putInt(offset, heights[k]);
            corners.putInt(offset + 4, colors[k]);
        }
        int span = n - 1;
        int cellCount = span * span;
        long[] uavs = {
            slot.vertexBuffer.handle(),
            slot.counterBuffer.handle(),
            slot.argsBuffer.handle()
        };
        int[] uavOffsets = {0, 0, 0};
        // Args 是 DRAW_INDEXED 参数：indexCount / instanceCount / startIndex / baseVertex / startInstance
        int[] uavCounts = {maxVerts, 1, 5};
        int[] uavStrides = {VERTEX_STRIDE, 4, 4};

        // Pass 2 = 清计数（1 组）→ Pass 0 = 展开 quad（每格一线程）→ Pass 1 = 写 args（1 组）
        int[][] passes = {
            {2, 1},
            {0, (cellCount + COMPUTE_GROUP_SIZE - 1) / COMPUTE_GROUP_SIZE},
            {1, 1}
        };
        for (int[] pass : passes) {
            String failure = Dx12Native.dx12DispatchCompute(ctx, this.computePipeline,
                new int[]{n, maxVerts, seaLevel, snowLine, pass[0],
                    vanillaMinX, vanillaMaxX, vanillaMinZ, vanillaMaxZ,
                    voxelMinX, voxelMaxX, voxelMinZ, voxelMaxZ},
                new long[]{this.cornerBuffer.handle(), this.axisBuffer.handle()},
                new int[]{0, 0},
                new int[]{vertexCount, n},
                new int[]{CORNER_STRIDE, 4},
                null,
                uavs, uavOffsets, uavCounts, uavStrides,
                pass[1], 1, 1);
            if (failure != null) {
                return failure;
            }
        }
        return null;
    }

    private void closeAxis() {
        if (this.axisView != null) {
            try {
                this.axisView.close();
            } catch (Throwable ignored) {
            }
            this.axisView = null;
        }
        this.axisData = null;
        if (this.axisBuffer != null) {
            try {
                this.axisBuffer.close();
            } catch (Throwable ignored) {
            }
            this.axisBuffer = null;
        }
        this.axisCapacity = 0;
    }

    private void closeCorners() {
        if (this.cornerView != null) {
            try {
                this.cornerView.close();
            } catch (Throwable ignored) {
            }
            this.cornerView = null;
        }
        this.cornerData = null;
        if (this.cornerBuffer != null) {
            try {
                this.cornerBuffer.close();
            } catch (Throwable ignored) {
            }
            this.cornerBuffer = null;
        }
        this.cornerCapacity = 0;
    }

    /** 角点 (i,j) 周边最大格宽（方块），用来决定降噪强度。 */
    private static int cellWidth(int[] axis, int i, int j) {
        int width = 0;
        if (i > 0) {
            width = Math.max(width, axis[i] - axis[i - 1]);
        }
        if (i + 1 < axis.length) {
            width = Math.max(width, axis[i + 1] - axis[i]);
        }
        if (j > 0) {
            width = Math.max(width, axis[j] - axis[j - 1]);
        }
        if (j + 1 < axis.length) {
            width = Math.max(width, axis[j + 1] - axis[j]);
        }
        return width;
    }

    /**
     * 生成以 0 为中心、对称的坐标轴。整张网格因此是一张连续的高度场，没有拼接缝。
     *
     * <p>分三段：
     * <ol>
     *   <li><b>原版视距圈以内</b>：这些格子会被建网阶段整片按距离剔除，永远画不出来，
     *       所以只用大格宽铺过去，不占环数预算。以前这一段也铺 1 方块，白吃掉近一半
     *       的坐标轴，远景只能退到 256 方块一格。</li>
     *   <li><b>视距圈外 {@link #NEAR_DETAIL_BAND} 方块</b>：保持最小格宽，保证 LOD
     *       起始处和原版地形贴合、接缝不露。</li>
     *   <li><b>再往外</b>：格宽按固定比率等比放大。等比级数的格宽与距离成正比，
     *       也就是<b>固定张角</b> —— 远处的台阶在屏幕上始终是差不多大小，不会出现
     *       4096 方块处一格 256 方块、张角 3.6° 的巨型平台。</li>
     * </ol>
     *
     * <p>等比段的增长率由「剩余环数」反解，总是把 {@link #AXIS_RINGS} 用满，
     * 所以无论视距调到多少，远景细节都是同样的屏幕密度。
     */
    private static int[] buildAxis(int maxRadius, int base, float fineStart) {
        int[] forward = new int[512];
        int count = 1;
        forward[0] = 0;
        int coord = 0;

        int nearWidth = Math.max(1, base / 4);
        int fineStartCoord = Math.min(maxRadius, Math.max(0, (int) fineStart));
        // 第一段：原版方阵内部。以前这些格子被整片剔除、永远画不出来，所以用
        // 32 方块粗格铺过去省环数；现在它们作为「原版被垂直裁剪时的深背景」要
        // 真的出图（深度≈0），必须用细格，否则一个 32 方块的斜面会盖住整片街区。
        int coarseWidth = nearWidth;
        while (coord < fineStartCoord) {
            coord = Math.min(coord + coarseWidth, fineStartCoord);
            if (count == forward.length) {
                forward = Arrays.copyOf(forward, count * 2);
            }
            forward[count++] = coord;
        }
        // 第二段：细格段从原版视距圈内侧开始，宽度固定 NEAR_DETAIL_BAND 方块。
        // 环数按格宽换算（quality=2 是 128 环，quality=0 只要 32 环），并给远景
        // 等比段留出至少 8 环 —— 否则细格段会吃掉全部环数，远景退化成 1 方块
        // 分辨率的一整片平板（以前的「灰墙」）。
        int fineRingCap = Math.max(0, AXIS_RINGS - (count - 1) - 8);
        int fineRings = Math.min(NEAR_DETAIL_BAND / nearWidth, fineRingCap);
        int fineEnd = Math.min(maxRadius, coord + fineRings * nearWidth);
        while (coord < fineEnd) {
            coord = Math.min(coord + nearWidth, fineEnd);
            if (count == forward.length) {
                forward = Arrays.copyOf(forward, count * 2);
            }
            forward[count++] = coord;
        }
        // 第三段：等比放大到最远半径，格宽与距离成正比（固定张角）
        int remaining = AXIS_RINGS - (count - 1);
        double growth = solveGrowth(maxRadius - coord, nearWidth, remaining);
        double widthAcc = nearWidth;
        // 用 double 累计坐标再取整：以前是每次 Math.round(宽度) 后加进 int 坐标，
        // 取整误差逐环累加，等比段会提前撞到 maxRadius，最后一格被截成 2 方块的碎片。
        double coordAcc = coord;
        while (coord < maxRadius) {
            widthAcc *= growth;
            coordAcc += widthAcc;
            int next = coordAcc >= maxRadius ? maxRadius : (int) Math.round(coordAcc);
            if (next <= coord) {
                next = coord + 1;
            }
            coord = next;
            if (count == forward.length) {
                forward = Arrays.copyOf(forward, count * 2);
            }
            forward[count++] = coord;
        }

        int[] axis = new int[count * 2 - 1];
        for (int i = 0; i < count; i++) {
            axis[count - 1 - i] = -forward[i];
            axis[count - 1 + i] = forward[i];
        }
        return axis;
    }

    /**
     * 把体素覆盖矩形的四条边并入坐标轴，保证没有格子横跨体素/高度场接缝。
     *
     * <p>高度场的剔除判据是「整格都在矩形里才跳过」，所以没对齐时最外一圈格子
     * 必然同时被体素和高度场画一遍。近处格子只有 1 方块，重叠看不出来；体素外缘
     * （几百方块外）一格有十几方块，插值出来的高度场斜面和真实方块面就会互相
     * 穿插。把 {@code minX/maxX/minZ/maxZ} 插进轴里，边界两侧都是完整格子，
     * 接缝只剩一条线。
     *
     * <p>轴是对称的（{@code -maxRadius .. +maxRadius}），所以每个边界值以及它的
     * 相反数都要插入；矩形本身不一定对称（{@code -outerRing+1 .. outerRing}）。
     */
    private static int[] alignAxisToVoxelRect(int[] axis, int minX, int maxX,
                                              int minZ, int maxZ) {
        if (maxX <= minX || maxZ <= minZ) {
            return axis;
        }
        int limit = Math.max(Math.abs(axis[0]), Math.abs(axis[axis.length - 1]));
        int[] extra = {minX, maxX, minZ, maxZ, -minX, -maxX, -minZ, -maxZ};
        int[] all = Arrays.copyOf(axis, axis.length + extra.length);
        System.arraycopy(extra, 0, all, axis.length, extra.length);
        Arrays.sort(all);
        int count = 0;
        for (int value : all) {
            if (value < -limit || value > limit) {
                continue;
            }
            if (count == 0 || all[count - 1] != value) {
                all[count++] = value;
            }
        }
        return count == all.length ? all : Arrays.copyOf(all, count);
    }

    /**
     * 解出等比增长率 {@code r}，使从 {@code startWidth} 起连续乘 {@code rings} 次、
     * 每环推进当前格宽，累计正好走到 {@code span}：
     * {@code startWidth * (r^rings - 1) / (r - 1) = span}。
     *
     * <p>用二分求数值解（{@code r} 在 1.0~1.5 之间，60 次足够收敛到 1e-12）。
     * 环数不足以铺完时直接给一个足够大的比率兜底，保证循环一定终止。
     */
    private static double solveGrowth(double span, double startWidth, int rings) {
        if (span <= 0.0) {
            return 1.0;
        }
        if (rings <= 0 || startWidth <= 0.0) {
            return 1.5;
        }
        double lo = 1.0 + 1e-9;
        double hi = 1.5;
        for (int it = 0; it < 60; it++) {
            double mid = (lo + hi) * 0.5;
            double sum = mid <= 1.0 + 1e-9
                ? startWidth * rings
                : startWidth * (Math.pow(mid, rings) - 1.0) / (mid - 1.0);
            if (sum > span) {
                hi = mid;
            } else {
                lo = mid;
            }
        }
        return (lo + hi) * 0.5;
    }

    /**
     * 取一个角点的高度与地表颜色（打包成 long：高 32 位高度，低 32 位 RGB）。
     *
     * <p>已加载的区块优先用客户端里的高度图，保证和原版地形严丝合缝；之外回退到
     * {@link LodRegionCache} 后台读盘的结果。
     */
    private static long sampleCorner(ClientLevel level, int x, int z) {
        LevelChunk chunk = level.getChunkSource().getChunk(x >> 4, z >> 4, ChunkStatus.FULL, false);
        if (chunk != null) {
            int height = surfaceHeight(chunk, x & 15, z & 15);
            if (height != UNKNOWN_HEIGHT) {
                // 树干挡光，会被 MOTION_BLOCKING_NO_LEAVES 算进地表，往下跳过原木
                height = stripLogs(chunk, x, height, z, level.getMinY());
                int rgb = LodRegionCache.getInstance().colorAt(x, z);
                if (rgb < 0) {
                    // 颜色必须取这张高度场真正画出来的那一层（压过树干的地面顶面），
                    // 不能取 WORLD_SURFACE 树冠色：森林里角点颜色会在树叶深绿和草地绿
                    // 之间逐点跳变，跨几十方块的大格插值后就是山坡上的放射状涂抹。
                    rgb = blockColorAt(level, x, height, z);
                }
                return ((long) height << 32) | (rgb & 0xFFFFFFFFL);
            }
        }
        long sample = LodRegionCache.getInstance().sample(x, z);
        return sample == LodRegionCache.NO_SAMPLE ? UNKNOWN_SAMPLE : sample;
    }

    /**
     * 取一列的地表高度，<b>避开树叶与雪层</b>。
     *
     * <p>原来用 {@code WORLD_SURFACE}（最高非空气方块），树冠会把高度抬高十几格：森林在
     * 远景里变成一根根尖刺，颜色还是树叶的深绿，和周围草地拼在一起就是一片噪点。
     * {@code MOTION_BLOCKING_NO_LEAVES} 跳过树叶、仍把水面算作地表，正合适。
     */
    private static int surfaceHeight(LevelChunk chunk, int x, int z) {
        int height = heightOf(chunk, Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, x, z);
        if (height == UNKNOWN_HEIGHT) {
            height = heightOf(chunk, Heightmap.Types.WORLD_SURFACE, x, z);
        }
        return height;
    }

    /**
     * 树干挡光，会被 {@code MOTION_BLOCKING_NO_LEAVES} 算成地表：树干那一列比周围
     * 地面高出十几格，在 LOD 里就是一根整格宽的红棕色柱子（丛林、深色橡木这类
     * 2×2 粗干尤其明显）。这里从高度图往下跳过连续的原木，取真正的地面高度。
     *
     * <p>和磁盘侧 {@code LodRegionCache.stripLogColumns} 是同一套规则，两条来源
     * 拼在一起才不会在已加载区块的边界上出现高度跳变。
     */
    private static int stripLogs(LevelChunk chunk, int x, int height, int z, int minY) {
        BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
        int y = height - 1;
        for (int guard = 0; guard < 32 && y > minY; guard++) {
            pos.set(x, y, z);
            if (!chunk.getBlockState(pos).is(BlockTags.LOGS)) {
                break;
            }
            y--;
        }
        return y + 1;
    }

    private static int heightOf(LevelChunk chunk, Heightmap.Types type, int x, int z) {
        try {
            return chunk.getHeight(type, x, z);
        } catch (Throwable t) {
            return UNKNOWN_HEIGHT;
        }
    }

    /**
     * 取某一列真正的地表方块颜色。
     *
     * <p>传进来的 {@code y} 是高度图里的「首个空气方块的 y」（{@code WORLD_SURFACE} 那种），
     * 直接拿它查方块只会查到空气：{@code MapColor.NONE} 的色值是 0，于是整片已加载区块的
     * 近景都被刷成灰色兜底色。这里从 y 往下探，跳过空气，取第一个真正有颜色的方块。
     */
    private static int blockColorAt(ClientLevel level, int x, int y, int z) {
        BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos(x, y, z);
        try {
            int minY = level.getMinY();
            for (int probe = y; probe >= minY && probe > y - 32; probe--) {
                pos.set(x, probe, z);
                BlockState state = level.getBlockState(pos);
                if (!state.getFluidState().isEmpty()) {
                    // 水体按流体状态判定（不靠颜色猜），带标记返回给着色器
                    return LodRegionCache.FLAG_WATER | (MapColor.WATER.col & 0xFFFFFF);
                }
                if (state.isAir()) {
                    continue;
                }
                MapColor color = state.getMapColor(level, pos);
                int rgb = color == null ? 0 : color.col;
                if (rgb == 0) {
                    continue;
                }
                return LodRegionCache.adjustMapColor(rgb);
            }
        } catch (Throwable t) {
            return -1;
        }
        return FALLBACK_COLOR;
    }

    /**
     * 用相邻角点的高差估计角点 (i,j) 的高度梯度（方块 / 方块），结果写进 {@code out}。
     * 邻居未知时按「同高」处理，边缘点退化为单侧差分。
     */
    private static void gradient(int[] axis, int[] heights, int n, int i, int j, float[] out) {
        int center = heights[j * n + i];
        float dhx = 0.0f;
        float dhz = 0.0f;
        if (i > 0 && i + 1 < n) {
            int left = heights[j * n + i - 1];
            int right = heights[j * n + i + 1];
            if (left != UNKNOWN_HEIGHT && right != UNKNOWN_HEIGHT) {
                dhx = (right - left) / (float) (axis[i + 1] - axis[i - 1]);
            }
        } else if (i + 1 < n) {
            int right = heights[j * n + i + 1];
            if (right != UNKNOWN_HEIGHT) {
                dhx = (right - center) / (float) (axis[i + 1] - axis[i]);
            }
        } else if (i > 0) {
            int left = heights[j * n + i - 1];
            if (left != UNKNOWN_HEIGHT) {
                dhx = (center - left) / (float) (axis[i] - axis[i - 1]);
            }
        }
        if (j > 0 && j + 1 < n) {
            int down = heights[(j - 1) * n + i];
            int up = heights[(j + 1) * n + i];
            if (down != UNKNOWN_HEIGHT && up != UNKNOWN_HEIGHT) {
                dhz = (up - down) / (float) (axis[j + 1] - axis[j - 1]);
            }
        } else if (j + 1 < n) {
            int up = heights[(j + 1) * n + i];
            if (up != UNKNOWN_HEIGHT) {
                dhz = (up - center) / (float) (axis[j + 1] - axis[j]);
            }
        } else if (j > 0) {
            int down = heights[(j - 1) * n + i];
            if (down != UNKNOWN_HEIGHT) {
                dhz = (center - down) / (float) (axis[j] - axis[j - 1]);
            }
        }
        out[0] = dhx;
        out[1] = dhz;
    }

    /** 按比例 {@code t} 混合两个 RGB 颜色。 */
    private static int mixColor(int from, int to, float t) {
        if (t <= 0.0f) {
            return from;
        }
        if (t >= 1.0f) {
            return to;
        }
        int fr = (from >> 16) & 0xFF;
        int fg = (from >> 8) & 0xFF;
        int fb = from & 0xFF;
        int r = clampByte(Math.round(fr + (((to >> 16) & 0xFF) - fr) * t));
        int g = clampByte(Math.round(fg + (((to >> 8) & 0xFF) - fg) * t));
        int b = clampByte(Math.round(fb + ((to & 0xFF) - fb) * t));
        return r << 16 | g << 8 | b;
    }

    private static int clampByte(int value) {
        return value < 0 ? 0 : Math.min(value, 255);
    }

    /**
     * 写一个顶点。alpha 是给像素着色器的材质标记：255 = 普通陆地，0 = 水体。
     */
    private static void putVertex(ByteBuffer buffer, int vertexIndex, float x, float y, float z,
                                  int rgb, int alpha) {
        int offset = vertexIndex * VERTEX_STRIDE;
        buffer.putFloat(offset, x);
        buffer.putFloat(offset + 4, y);
        buffer.putFloat(offset + 8, z);
        // RGBA8_UNORM 在显存里按 R,G,B,A 排列，小端 int 写入即 b0=R
        int r = (rgb >> 16) & 0xFF;
        int g = (rgb >> 8) & 0xFF;
        int b = rgb & 0xFF;
        buffer.putInt(offset + 12, r | (g << 8) | (b << 16) | ((alpha & 0xFF) << 24));
    }

    private static void putIndex(ByteBuffer buffer, int indexOffset, int value) {
        buffer.putInt(indexOffset * 4, value);
    }

    // ------------------------------------------------------------------
    // uniform / pipeline
    // ------------------------------------------------------------------

    private int writeUniforms(float[] viewProj, CameraRenderState camera, GameRenderState gameState,
                              LevelRenderState levelState, float fogStart, float fogEnd,
                              int centerX, int centerZ, int seaLevel) {
        ensureUniformBuffer();
        int offset = (this.uniformSlotIndex++ % UNIFORM_RING) * UNIFORM_SLOT;
        ByteBuffer buffer = this.uniformMapped;
        buffer.order(ByteOrder.LITTLE_ENDIAN);

        for (int i = 0; i < 16; i++) {
            buffer.putFloat(offset + i * 4, viewProj[i]);
        }
        // 顶点用的是相对网格中心的局部坐标（避免大世界坐标转换成 float 后的抖动），
        // 相机的相对位置也要跟着减去同一个中心
        buffer.putFloat(offset + 64, (float) (camera.pos.x - centerX));
        buffer.putFloat(offset + 68, (float) camera.pos.y);
        buffer.putFloat(offset + 72, (float) (camera.pos.z - centerZ));
        buffer.putFloat(offset + 76, 1.0f);

        buffer.putFloat(offset + 80, fogStart);
        buffer.putFloat(offset + 84, fogEnd);
        buffer.putFloat(offset + 88, worldBrightness(gameState, levelState));
        buffer.putFloat(offset + 92, 0.0f);

        SkyRenderState sky = levelState == null ? null : levelState.skyRenderState;
        // 26.4 起 SkyRenderState.skyColor 是 JOML Vector3f（线性 0..1）。
        float fogR = 0x80 / 255.0f;
        float fogG = 0x90 / 255.0f;
        float fogB = 0xC0 / 255.0f;
        // 雾色优先用原版这一帧算好的 camera.fogData.color：它已经把生物群系雾色、
        // 日出日落的橙红混色都算进去了。只取 sky.skyColor 的话，日落时天空是橙的、
        // 远景雾是蓝灰的，地平线上会出现一条硬邦邦的色带（截图里那道橙色/蓝灰分界）。
        // 找不到渲染状态时才退回天空色。
        if (sky != null && sky.skyColor != null) {
            fogR = sky.skyColor.x();
            fogG = sky.skyColor.y();
            fogB = sky.skyColor.z();
        }
        Vector4f vanillaFog = camera == null || camera.fogData == null ? null : camera.fogData.color;
        if (vanillaFog != null && vanillaFog.w() > 0.0f) {
            fogR = vanillaFog.x();
            fogG = vanillaFog.y();
            fogB = vanillaFog.z();
        }
        // 直接用原版这一帧的雾色，不再往灰里混。voxy 的合成 pass 也是直接
        // mix(colour, fogColour, fogLerp)，雾色和天空/地平线同源；以前混 45% 亮度
        // 会把远景压成灰紫色，和蓝色天空之间出现一条硬邦邦的灰带。
        buffer.putFloat(offset + 96, fogR);
        buffer.putFloat(offset + 100, fogG);
        buffer.putFloat(offset + 104, fogB);
        buffer.putFloat(offset + 108, 1.0f);

        // 天空光染色：白天白、夜里偏蓝，只调色不动整体亮度
        float tintR = 1.0f;
        float tintG = 1.0f;
        float tintB = 1.0f;
        LightmapRenderState lightmap = gameState == null ? null : gameState.lightmapRenderState;
        if (lightmap != null && lightmap.skyLightColor != null) {
            Vector3fc color = lightmap.skyLightColor;
            tintR = 1.0f + (color.x() - 1.0f) * SKY_TINT_STRENGTH;
            tintG = 1.0f + (color.y() - 1.0f) * SKY_TINT_STRENGTH;
            tintB = 1.0f + (color.z() - 1.0f) * SKY_TINT_STRENGTH;
        }
        buffer.putFloat(offset + 112, tintR);
        buffer.putFloat(offset + 116, tintG);
        buffer.putFloat(offset + 120, tintB);
        buffer.putFloat(offset + 124, 1.0f);

        // Params.x = 海平面：像素着色器据此做高度明暗
        buffer.putFloat(offset + 128, (float) seaLevel);
        buffer.putFloat(offset + 132, 0.0f);
        buffer.putFloat(offset + 136, 0.0f);
        // Params.w = 调试探针（1 = 体素 LOD 输出 mip 热图；高度场着色器忽略它）
        buffer.putFloat(offset + 140, (float) Dx12Config.getInstance().getLodDebug());

        // PbrParams：远景地形整体偏粗糙，只在陡面/水面留下一点方向性高光。
        // x = 高光强度, y = 粗糙度, z = 金属度（地形全是电介质，0）
        buffer.putFloat(offset + 144, 0.35f);
        buffer.putFloat(offset + 148, 0.85f);
        buffer.putFloat(offset + 152, 0.0f);
        buffer.putFloat(offset + 156, 0.0f);
        return offset;
    }

    /**
     * 世界亮度：取原版 lightmap 的 {@code skyFactor}（白天 1.0、深夜 0.24），
     * 因此远景的黑夜程度和近处地形一致；取不到时退回按天空色亮度估算。
     */
    private static float worldBrightness(GameRenderState gameState, LevelRenderState levelState) {
        LightmapRenderState lightmap = gameState == null ? null : gameState.lightmapRenderState;
        if (lightmap != null && lightmap.skyFactor > 0.0f) {
            return Math.min(1.0f, Math.max(MIN_BRIGHTNESS, lightmap.skyFactor));
        }
        SkyRenderState sky = levelState == null ? null : levelState.skyRenderState;
        float r = sky == null || sky.skyColor == null ? 0x80 / 255.0f : sky.skyColor.x();
        float g = sky == null || sky.skyColor == null ? 0x90 / 255.0f : sky.skyColor.y();
        float b = sky == null || sky.skyColor == null ? 0xC0 / 255.0f : sky.skyColor.z();
        float luma = 0.2126f * r + 0.7152f * g + 0.0722f * b;
        return Math.min(1.0f, Math.max(MIN_BRIGHTNESS, luma));
    }

    private void ensureUniformBuffer() {
        if (this.uniformBuffer != null && !this.uniformBuffer.isClosed()) {
            return;
        }
        this.uniformBuffer = new Dx12GpuBuffer(GpuBuffer.USAGE_MAP_WRITE,
            (long) UNIFORM_SLOT * UNIFORM_RING);
        this.uniformView = this.uniformBuffer.map(0L, (long) UNIFORM_SLOT * UNIFORM_RING,
            false, true);
        this.uniformMapped = this.uniformView.data();
        this.uniformMapped.order(ByteOrder.LITTLE_ENDIAN);
    }

    private void pushUniform(long ctx, int offset) {
        if (!Dx12Native.dx12PushDescriptors(ctx, new int[]{0},
            new long[]{this.uniformBuffer.handle()}, new long[]{offset},
            new long[]{UNIFORM_DATA_BYTES}, new int[]{0}, new long[]{0L})) {
            throw new IllegalStateException("dx12PushDescriptors 失败");
        }
    }

    private long pipelineFor(int colorFormat) {
        Long cached = this.pipelines.get(colorFormat);
        if (cached != null) {
            return cached;
        }
        long handle = createPipeline(colorFormat);
        this.pipelines.put(colorFormat, handle);
        if (handle == 0L) {
            LOGGER.error("[lod] LOD 管线创建失败（颜色格式 ordinal={}）", colorFormat);
        }
        return handle;
    }

    private static long createPipeline(int colorFormat) {
        byte[] vs = (UNIFORM_HEADER + VERTEX_SHADER).getBytes(StandardCharsets.UTF_8);
        byte[] ps = (UNIFORM_HEADER + PIXEL_SHADER).getBytes(StandardCharsets.UTF_8);
        String[] semantics = {"POSITION", "COLOR"};

        int size = 4 + vs.length + 4 + ps.length;
        size += 4 + 12;          // colorCount + 一个颜色目标
        size += 1 + 6;           // hasDepth + 深度状态
        size += 4 + 1 + 4;       // topology / cull / polygonMode
        size += 4 + 24 * 2;      // inputElementCount + 两个元素
        size += 4;               // semanticCount
        for (String semantic : semantics) {
            size += 4 + semantic.length();
        }
        size += 4 + 2;           // entryCount + 一条 CBV b0

        ByteBuffer desc = ByteBuffer.allocateDirect(size).order(ByteOrder.LITTLE_ENDIAN);
        desc.putInt(vs.length);
        desc.put(vs);
        desc.putInt(ps.length);
        desc.put(ps);

        desc.putInt(1);
        desc.putInt(colorFormat);
        desc.put((byte) 0x0F);   // 写 RGBA
        desc.put((byte) 0);      // 不混合
        for (int i = 0; i < 6; i++) {
            desc.put((byte) 0);
        }

        desc.put((byte) 1);      // hasDepth
        desc.putInt(51);         // GpuFormat.D32_FLOAT
        desc.put((byte) 1);      // 写深度
        desc.put((byte) 5);      // CompareOp.GREATER_THAN_OR_EQUAL（反向 Z）

        desc.putInt(4);          // PrimitiveTopology.TRIANGLES
        desc.put((byte) 0);      // 不剔除：网格方块两侧都可见
        desc.putInt(0);          // PolygonMode.FILL

        desc.putInt(2);          // inputElementCount
        // location, binding, format, offset, stride, stepRate
        desc.putInt(0);
        desc.putInt(0);
        desc.putInt(FORMAT_POSITION);
        desc.putInt(0);
        desc.putInt(VERTEX_STRIDE);
        desc.putInt(0);
        desc.putInt(1);
        desc.putInt(0);
        desc.putInt(FORMAT_COLOR);
        desc.putInt(12);
        desc.putInt(VERTEX_STRIDE);
        desc.putInt(0);

        desc.putInt(semantics.length);
        for (String semantic : semantics) {
            byte[] bytes = semantic.getBytes(StandardCharsets.UTF_8);
            desc.putInt(bytes.length);
            desc.put(bytes);
        }

        desc.putInt(1);          // entryCount
        desc.put((byte) 0);      // CBV
        desc.put((byte) 0);      // register b0

        desc.flip();
        return Dx12Native.dx12CreateGraphicsPipeline(desc);
    }

    /**
     * 体素 LOD 专用管线：32B 顶点（POSITION + COLOR + TEXCOORD0 + TEXCOORD1）
     * + SRV t0（LINEAR 缩小 + POINT 放大 + LINEAR mip + CLAMP）。
     * 按颜色格式缓存。{@code 0L} = 创建失败（本帧跳过体素绘制）。
     */
    private long voxelPipelineFor(int colorFormat) {
        Long cached = this.voxelPipelines.get(colorFormat);
        if (cached != null) {
            return cached;
        }
        long handle = createVoxelPipeline(colorFormat, false);
        this.voxelPipelines.put(colorFormat, handle);
        if (handle == 0L) {
            LOGGER.error("[lod] 体素 LOD 管线创建失败（颜色格式 ordinal={}）", colorFormat);
        }
        return handle;
    }

    /** 玻璃体素管线：同样的顶点/像素着色器，开 alpha 混合、关深度写入。 */
    private long voxelGlassPipelineFor(int colorFormat) {
        Long cached = this.voxelGlassPipelines.get(colorFormat);
        if (cached != null) {
            return cached;
        }
        long handle = createVoxelPipeline(colorFormat, true);
        this.voxelGlassPipelines.put(colorFormat, handle);
        if (handle == 0L) {
            LOGGER.error("[lod] 玻璃体素管线创建失败（颜色格式 ordinal={}）", colorFormat);
        }
        return handle;
    }

    /**
     * 体素管线：4 个输入元素（position float3 / color rgba8 / uv float2 / rect 4×UNORM16）
     * + CBV b0 + SRV t0。SRV 类型 = 4（LINEAR 缩小 + POINT 放大 + LINEAR mip +
     * CLAMP 静态采样器，按 binding reg=0 声明）。放大用 point 保留方块像素感；
     * 缩小不能用 point——Voxy 靠深 mip + 巨大远景 quad 掩盖了 nearest 的跳 texel，
     * 我们的 LOD 格小得多，必须用 linear 缩小才能真正压掉远景噪点。
     */
    private static long createVoxelPipeline(int colorFormat, boolean blend) {
        byte[] vs = (UNIFORM_HEADER + VOXEL_VERTEX_SHADER).getBytes(StandardCharsets.UTF_8);
        byte[] ps = (UNIFORM_HEADER + VOXEL_PIXEL_SHADER).getBytes(StandardCharsets.UTF_8);
        String[] semantics = {"POSITION", "COLOR", "TEXCOORD0", "TEXCOORD1"};

        int size = 4 + vs.length + 4 + ps.length;
        size += 4 + 12;              // colorCount + 一个颜色目标
        size += 1 + 6;               // hasDepth + 深度状态
        size += 4 + 1 + 4;           // topology / cull / polygonMode
        size += 4 + 24 * 4;          // inputElementCount + 四个元素
        size += 4;                   // semanticCount
        for (String semantic : semantics) {
            size += 4 + semantic.length();
        }
        // entryCount：CBV b0 + SRV t0（图集）+ SRV t1（原版覆盖遮罩）
        size += 4 + 3 * 2;

        ByteBuffer desc = ByteBuffer.allocateDirect(size).order(ByteOrder.LITTLE_ENDIAN);
        desc.putInt(vs.length);
        desc.put(vs);
        desc.putInt(ps.length);
        desc.put(ps);

        desc.putInt(1);
        desc.putInt(colorFormat);
        desc.put((byte) 0x0F);
        desc.put((byte) (blend ? 1 : 0));
        if (blend) {
            // 标准 alpha 混合：src*srcA + dst*(1-srcA)
            desc.put((byte) 11); // SRC_ALPHA
            desc.put((byte) 9);  // INV_SRC_ALPHA
            desc.put((byte) 0);  // ADD
            desc.put((byte) 4);  // ONE（alpha 通道）
            desc.put((byte) 9);  // INV_SRC_ALPHA
            desc.put((byte) 0);  // ADD
        } else {
            for (int i = 0; i < 6; i++) {
                desc.put((byte) 0);
            }
        }

        desc.put((byte) 1);
        desc.putInt(51);
        // 玻璃不写深度：半透明面互相叠加、也不会挡住后面的地形。
        desc.put((byte) (blend ? 0 : 1));
        desc.put((byte) 5);

        desc.putInt(4);
        desc.put((byte) 0);
        desc.putInt(0);

        // 四个输入元素：location, binding, format, offset, stride, stepRate
        desc.putInt(4);
        // position: location=0, binding=0, FORMAT_POSITION, offset=0, stride=VOXEL_VERTEX_STRIDE
        desc.putInt(0);
        desc.putInt(0);
        desc.putInt(FORMAT_POSITION);
        desc.putInt(0);
        desc.putInt(VOXEL_VERTEX_STRIDE);
        desc.putInt(0);
        // color: location=1, binding=0, FORMAT_COLOR, offset=12
        desc.putInt(1);
        desc.putInt(0);
        desc.putInt(FORMAT_COLOR);
        desc.putInt(12);
        desc.putInt(VOXEL_VERTEX_STRIDE);
        desc.putInt(0);
        // uv: location=2, binding=0, R16G16_UNORM, offset=16（值 = uv/64）
        desc.putInt(2);
        desc.putInt(0);
        desc.putInt(FORMAT_UV16);
        desc.putInt(16);
        desc.putInt(VOXEL_VERTEX_STRIDE);
        desc.putInt(0);
        // rect: location=3, binding=0, FORMAT_RECT(4×UNORM16), offset=20
        desc.putInt(3);
        desc.putInt(0);
        desc.putInt(FORMAT_RECT);
        desc.putInt(20);
        desc.putInt(VOXEL_VERTEX_STRIDE);
        desc.putInt(0);

        desc.putInt(semantics.length);
        for (String semantic : semantics) {
            byte[] bytes = semantic.getBytes(StandardCharsets.UTF_8);
            desc.putInt(bytes.length);
            desc.put(bytes);
        }

        // 根参数：CBV b0 + SRV t0（type=4 是 LINEAR 缩小 + POINT 放大 + LINEAR mip）
        // + SRV t1（原版覆盖遮罩；采样点正好在像素中心，linear 与 point 等价）
        desc.putInt(3);
        desc.put((byte) 0);
        desc.put((byte) 0);
        desc.put((byte) 4);
        desc.put((byte) 0);
        desc.put((byte) 4);
        desc.put((byte) 1);

        desc.flip();
        return Dx12Native.dx12CreateGraphicsPipeline(desc);
    }

    /**
     * 取得体素 LOD 用的图集 SRV。
     *
     * <p>原版图集在多数配置下只有 mip0（当前版本实测 {@code mips=1}）。体素远景一格
     * 只有一两个像素，却要覆盖几十个 texel，mip0 采样会变成整片闪烁的噪点。这里优先
     * 使用原图集自带的 mip；没有的话用 {@link LodMipAtlas} 生成一份带 mip 的副本
     * （布局与原图集完全一致，mesher 的 UV 不用改）。
     *
     * <p>资源重载后原图集纹理对象会变，检测到变化就重建；旧 view 先关，再关旧纹理。
     */
    private long ensureVoxelAtlasView(Dx12CommandEncoderBackend encoder, Minecraft minecraft) {
        try {
            TextureAtlas atlas = minecraft.getAtlasManager().getAtlasOrThrow(AtlasIds.BLOCKS);
            GpuTexture source = atlas.getTexture().texture();
            if (source == null) {
                return 0L;
            }
            if (this.voxelAtlasMipView != null && !this.voxelAtlasMipView.isClosed()
                && this.voxelAtlasSource == source) {
                return this.voxelAtlasMipView.handle();
            }
            closeVoxelAtlas();
            LodMipAtlas.Result built = LodMipAtlas.ensure(encoder, atlas);
            if (built == null) {
                return 0L;
            }
            this.voxelAtlasSource = source;
            this.voxelAtlasMipTexture = built.texture();
            this.voxelAtlasMipView = built.view();
            if (!this.voxelAtlasViewLogged) {
                this.voxelAtlasViewLogged = true;
                LOGGER.info("[lod] 体素图集 SRV 已绑定：{}x{} mips={}", source.getWidth(0),
                    source.getHeight(0), this.voxelAtlasMipView.mipLevels());
            }
            return this.voxelAtlasMipView.handle();
        } catch (Throwable t) {
            // 图集尚未初始化（加载阶段），下次再试；只记录第一次，避免刷屏
            if (!this.voxelAtlasErrorLogged) {
                this.voxelAtlasErrorLogged = true;
                LOGGER.warn("[lod] 体素图集 SRV 获取失败", t);
            }
        }
        return 0L;
    }

    private void closeVoxelAtlas() {
        if (this.voxelAtlasMipView != null) {
            try {
                this.voxelAtlasMipView.close();
            } catch (Throwable ignored) {
            }
            this.voxelAtlasMipView = null;
        }
        if (this.voxelAtlasMipTexture != null) {
            try {
                this.voxelAtlasMipTexture.close();
            } catch (Throwable ignored) {
            }
            this.voxelAtlasMipTexture = null;
        }
        this.voxelAtlasSource = null;
    }

    /**
     * 取得（必要时重建）原版深度覆盖遮罩及其深度 SRV。
     *
     * <p>遮罩分辨率跟主颜色目标一致；主渲染目标 resize 后旧纹理/视图全部重建。
     * 返回遮罩 SRV 的 native handle，{@code 0} 表示本帧无法做覆盖判定。
     */
    private long ensureCoverageMask(Dx12GpuTexture depth, int width, int height) {
        if (this.coverageMaskTexture == null || this.coverageMaskWidth != width
            || this.coverageMaskHeight != height) {
            closeCoverageMask();
            try {
                this.coverageMaskTexture = new Dx12GpuTexture(
                    GpuTexture.USAGE_RENDER_ATTACHMENT | GpuTexture.USAGE_TEXTURE_BINDING,
                    "gl4dx12 lod coverage mask", GpuFormat.R8_UNORM, width, height, 1, 1);
                this.coverageMaskView = new Dx12GpuTextureView(this.coverageMaskTexture, 0, 1);
                this.coverageMaskWidth = width;
                this.coverageMaskHeight = height;
                if (!this.coverageMaskLogged) {
                    this.coverageMaskLogged = true;
                    LOGGER.info("[lod] 原版覆盖遮罩已启用：{}x{} R8_UNORM（像素级接缝）",
                        width, height);
                }
            } catch (Throwable t) {
                LOGGER.error("[lod] 原版覆盖遮罩创建失败，本帧跳过体素 LOD", t);
                closeCoverageMask();
                return 0L;
            }
        }
        if (this.coverageDepthView == null || this.coverageDepthView.isClosed()
            || this.coverageDepthSource != depth) {
            if (this.coverageDepthView != null) {
                try {
                    this.coverageDepthView.close();
                } catch (Throwable ignored) {
                }
                this.coverageDepthView = null;
            }
            try {
                this.coverageDepthView = new Dx12GpuTextureView(depth, 0, 1);
                this.coverageDepthSource = depth;
            } catch (Throwable t) {
                LOGGER.error("[lod] 原版深度 SRV 创建失败，本帧跳过体素 LOD", t);
                this.coverageDepthSource = null;
                return 0L;
            }
        }
        if (this.coverageMaskPipeline == 0L) {
            this.coverageMaskPipeline = createCoverageMaskPipeline();
            if (this.coverageMaskPipeline == 0L) {
                LOGGER.error("[lod] 原版覆盖遮罩管线创建失败，本帧跳过体素 LOD");
                return 0L;
            }
        }
        return this.coverageMaskView.handle();
    }

    /** 全屏采样原版深度，写 R8 覆盖遮罩（原版已画=0，允许 LOD=1）。 */
    private void renderCoverageMask(long ctx, int width, int height) {
        long mask = this.coverageMaskTexture == null ? 0L : this.coverageMaskTexture.handle();
        long depthView = this.coverageDepthView == null ? 0L : this.coverageDepthView.handle();
        if (mask == 0L || depthView == 0L || this.coverageMaskPipeline == 0L) {
            return;
        }
        ensureUniformBuffer();
        // 默认清成 1（允许 LOD）：全屏三角形没覆盖到的像素宁可让 LOD 画，也不要留黑。
        Dx12Native.dx12BeginRenderPass(ctx, new long[]{mask}, new int[]{0},
            new byte[]{1}, new float[]{1.0f, 1.0f, 1.0f, 1.0f}, 0L, 0, (byte) 0, 0.0,
            0, 0, width, height);
        try {
            Dx12Native.dx12SetPipeline(ctx, this.coverageMaskPipeline, true);
            if (!Dx12Native.dx12PushDescriptors(ctx,
                new int[]{0, 3},
                new long[]{this.uniformBuffer.handle(), 0L},
                new long[]{0L, 0L},
                new long[]{UNIFORM_DATA_BYTES, 0L},
                new int[]{0, 0},
                new long[]{0L, depthView})) {
                throw new IllegalStateException("原版覆盖遮罩描述符推送失败");
            }
            Dx12Native.dx12Draw(ctx, 3, 1, 0, 0);
        } finally {
            Dx12Native.dx12EndRenderPass(ctx);
        }
    }

    private void closeCoverageMask() {
        if (this.coverageMaskView != null) {
            try {
                this.coverageMaskView.close();
            } catch (Throwable ignored) {
            }
            this.coverageMaskView = null;
        }
        if (this.coverageMaskTexture != null) {
            try {
                this.coverageMaskTexture.close();
            } catch (Throwable ignored) {
            }
            this.coverageMaskTexture = null;
        }
        this.coverageMaskWidth = 0;
        this.coverageMaskHeight = 0;
    }

    /** 覆盖遮罩管线：全屏三角形 + CBV b0 + 深度 SRV t0（线性/CLAMP 静态采样器）。 */
    private static long createCoverageMaskPipeline() {
        byte[] vs = (UNIFORM_HEADER + COVERAGE_MASK_VS).getBytes(StandardCharsets.UTF_8);
        byte[] ps = (UNIFORM_HEADER + COVERAGE_MASK_PS).getBytes(StandardCharsets.UTF_8);
        int size = 4 + vs.length + 4 + ps.length;
        size += 4 + 12;              // colorCount + 一个颜色目标
        size += 1;                   // hasDepth
        size += 4 + 1 + 4;           // topology / cull / polygonMode
        size += 4;                   // inputElementCount
        size += 4;                   // semanticCount
        size += 4 + 2 * 2;           // entryCount + CBV + SRV
        ByteBuffer desc = ByteBuffer.allocateDirect(size).order(ByteOrder.LITTLE_ENDIAN);
        desc.putInt(vs.length);
        desc.put(vs);
        desc.putInt(ps.length);
        desc.put(ps);
        desc.putInt(1);
        desc.putInt(0);              // R8_UNORM
        desc.put((byte) 0x0F);
        desc.put((byte) 0);          // blendEnabled
        for (int i = 0; i < 6; i++) {
            desc.put((byte) 0);
        }
        desc.put((byte) 0);          // hasDepth = false
        desc.putInt(4);              // TRIANGLES
        desc.put((byte) 0);          // cull = false
        desc.putInt(0);              // PolygonMode.FILL
        desc.putInt(0);              // inputElementCount
        desc.putInt(0);              // semanticCount
        desc.putInt(2);
        desc.put((byte) 0);          // CBV b0
        desc.put((byte) 0);
        desc.put((byte) 3);          // SRV t0 + 线性/CLAMP 静态采样器
        desc.put((byte) 0);
        desc.flip();
        return Dx12Native.dx12CreateGraphicsPipeline(desc);
    }

    /**
     * 推 CBV（uniform）+ SRV t0（图集）+ SRV t1（原版覆盖遮罩）三条根参数。
     * 这里的 type=3 是描述符类型（SRV），reg 与 {@code createVoxelPipeline} 的
     * t0/t1 一致；采样器过滤方式由管线里的 type=4 静态采样器决定。
     */
    private void pushVoxelTexture(long ctx, int uniformOffset, long atlasViewHandle,
                                  long maskViewHandle) {
        // 参数顺序：types / buffers / offsets / lengths / texelFormats / views。
        // 纹理 view 必须放最后一个数组；放进 buffers 会被 native 当成 buffer 句柄，
        // views 全 0 → "missing view for SRV entry 1"，整帧 LOD 被跳过。
        // 图集尚未就绪时用遮罩占位，保证 t0 永远有合法 view（着色器只在图集可用时
        // 才按 uv 采样，占位只影响极短的加载瞬间）。
        long atlas = atlasViewHandle != 0L ? atlasViewHandle : maskViewHandle;
        if (!Dx12Native.dx12PushDescriptors(ctx,
            new int[]{0, 3, 3},
            new long[]{this.uniformBuffer.handle(), 0L, 0L},
            new long[]{uniformOffset, 0L, 0L},
            new long[]{UNIFORM_DATA_BYTES, 0L, 0L},
            new int[]{0, 0, 0},
            new long[]{0L, atlas, maskViewHandle})) {
            throw new IllegalStateException("体素 LOD 描述符推送失败");
        }
    }

    /** 图集不可用：t0 用遮罩占位，t1 仍是遮罩，保证管线三条根参数齐全。 */
    private void pushVoxelNoTexture(long ctx, int uniformOffset, long maskViewHandle) {
        if (!Dx12Native.dx12PushDescriptors(ctx,
            new int[]{0, 3, 3},
            new long[]{this.uniformBuffer.handle(), 0L, 0L},
            new long[]{uniformOffset, 0L, 0L},
            new long[]{UNIFORM_DATA_BYTES, 0L, 0L},
            new int[]{0, 0, 0},
            new long[]{0L, maskViewHandle, maskViewHandle})) {
            throw new IllegalStateException("体素 LOD 描述符推送失败（无纹理）");
        }
    }

    private static float fovY(Matrix4f projection) {
        float m11 = projection.m11();
        return Math.abs(m11) < 1.0e-6f ? (float) (Math.PI / 2.0) : 2.0f * (float) Math.atan(1.0 / m11);
    }

    private static float aspect(Matrix4f projection) {
        float m00 = projection.m00();
        float m11 = projection.m11();
        if (Math.abs(m00) < 1.0e-6f || Math.abs(m11) < 1.0e-6f) {
            return 1.0f;
        }
        return m11 / m00;
    }

    /** 顶点/索引缓冲槽位：{@code ensure} 只在容量不足时重建缓冲。 */
    private static final class Slot {
        private Dx12GpuBuffer vertexBuffer;
        private Dx12GpuBuffer indexBuffer;
        private GpuBufferSlice.MappedView vertexView;
        private GpuBufferSlice.MappedView indexView;
        private ByteBuffer vertexData;
        private ByteBuffer indexData;
        /** 容量按“顶点数/索引数”计，字节数由 VERTEX_STRIDE 换算。 */
        private int vertexCapacity;
        private int indexCapacity;
        private int indexCount;
        /** 顶点缓冲是否由 compute（UAV）写入：DEFAULT 堆，不可 map。 */
        private boolean vertexUav;
        /** 顶点是否按「每格 8 个顶点（顶面 + 两面墙）」的 quad 方式生成，索引走共享静态模式 + ExecuteIndirect 绘制。 */
        private boolean quadMode;
        /** ExecuteIndirect 参数：{vertexCount, instanceCount, startVertex, startInstance}。 */
        private Dx12GpuBuffer argsBuffer;
        /** compute 抢槽计数器（Pass 2 清零 / Pass 0 累加 / Pass 1 读回写 args）。 */
        private Dx12GpuBuffer counterBuffer;

        void ensure(int vertexCount, int indexCount, boolean gpu) {
            // 缓冲类型必须和本帧的建网方式一致，否则 GPU→CPU 回退时容量已够、
            // 会被误判为“无需重建”，vertexData 仍是 null。
            if (vertexBuffer == null || vertexBuffer.isClosed()
                || this.vertexCapacity < vertexCount || this.vertexUav != gpu) {
                closeVertex();
                long bytes = (long) vertexCount * VERTEX_STRIDE;
                if (gpu) {
                    // compute 只能写 DEFAULT 堆，而 DEFAULT 堆不可 map
                    this.vertexBuffer = new Dx12GpuBuffer(
                        BUFFER_USAGE_UAV | GpuBuffer.USAGE_VERTEX, bytes);
                    this.vertexView = null;
                    this.vertexData = null;
                    this.vertexUav = true;
                } else {
                    this.vertexBuffer = new Dx12GpuBuffer(
                        GpuBuffer.USAGE_MAP_WRITE | GpuBuffer.USAGE_VERTEX, bytes);
                    this.vertexView = this.vertexBuffer.map(0L, bytes, false, true);
                    this.vertexData = this.vertexView.data();
                    this.vertexData.order(ByteOrder.LITTLE_ENDIAN);
                    this.vertexUav = false;
                }
                this.vertexCapacity = vertexCount;
            }
            this.quadMode = gpu;
            if (gpu) {
                // quad 模式：参数与计数器都是 compute 的 UAV，各给 256B（对齐友好）
                if (this.argsBuffer == null || this.argsBuffer.isClosed()) {
                    this.argsBuffer = new Dx12GpuBuffer(BUFFER_USAGE_UAV, 256L);
                }
                if (this.counterBuffer == null || this.counterBuffer.isClosed()) {
                    this.counterBuffer = new Dx12GpuBuffer(BUFFER_USAGE_UAV, 256L);
                }
                // quad 模式每格 8 个顶点（顶面 + 两条墙），索引由全局共享的静态模式提供，
                // 槽位自己不留索引
                if (this.indexBuffer != null) {
                    closeIndex();
                }
                this.indexCount = 0;
                return;
            }
            closeQuadSupport();
            if (indexCount > 0
                && (indexBuffer == null || indexBuffer.isClosed() || this.indexCapacity < indexCount)) {
                closeIndex();
                long bytes = (long) indexCount * 4L;
                this.indexBuffer = new Dx12GpuBuffer(
                    GpuBuffer.USAGE_MAP_WRITE | GpuBuffer.USAGE_INDEX, bytes);
                this.indexView = this.indexBuffer.map(0L, bytes, false, true);
                this.indexData = this.indexView.data();
                this.indexData.order(ByteOrder.LITTLE_ENDIAN);
                this.indexCapacity = indexCount;
            }
        }

        private void closeVertex() {
            if (this.vertexView != null) {
                try {
                    this.vertexView.close();
                } catch (Throwable ignored) {
                }
                this.vertexView = null;
            }
            this.vertexData = null;
            if (this.vertexBuffer != null) {
                try {
                    this.vertexBuffer.close();
                } catch (Throwable ignored) {
                }
                this.vertexBuffer = null;
            }
            this.vertexCapacity = 0;
            this.vertexUav = false;
            this.quadMode = false;
        }

        private void closeQuadSupport() {
            if (this.argsBuffer != null) {
                try {
                    this.argsBuffer.close();
                } catch (Throwable ignored) {
                }
                this.argsBuffer = null;
            }
            if (this.counterBuffer != null) {
                try {
                    this.counterBuffer.close();
                } catch (Throwable ignored) {
                }
                this.counterBuffer = null;
            }
        }

        private void closeIndex() {
            if (this.indexView != null) {
                try {
                    this.indexView.close();
                } catch (Throwable ignored) {
                }
                this.indexView = null;
            }
            this.indexData = null;
            if (this.indexBuffer != null) {
                try {
                    this.indexBuffer.close();
                } catch (Throwable ignored) {
                }
                this.indexBuffer = null;
            }
            this.indexCapacity = 0;
        }
    }
}
