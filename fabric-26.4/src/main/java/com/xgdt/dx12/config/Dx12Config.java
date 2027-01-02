package com.xgdt.dx12.config;

import java.io.*;
import java.nio.file.*;
import java.util.Properties;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Simple config manager for GL4DX12 mod using Java Properties.
 * Stores settings in {game_dir}/config/gl4dx12.properties
 */
public class Dx12Config {
    private static final Logger LOGGER = LoggerFactory.getLogger("Dx12Config");
    private static final String FILE_NAME = "config/gl4dx12.properties";

    private static final String KEY_AA_MODE = "aa_mode";
    private static final String KEY_RENDER_SCALE = "render_scale";
    private static final String KEY_UPSCALE_MODE = "upscale_mode";
    private static final String KEY_UPSCALE_SHARPNESS = "upscale_sharpness";
    private static final String KEY_FRAME_GEN = "frame_gen";
    private static final String KEY_FRAME_GEN_FRAMES = "frame_gen_frames";
    private static final String KEY_FRAME_GEN_STRENGTH = "frame_gen_strength";
    private static final String KEY_NGX_APP_ID = "ngx_app_id";
    private static final String KEY_NGX_PROJECT_ID = "ngx_project_id";
    private static final String KEY_DLSS_SR = "dlss_sr";
    private static final String KEY_DLSS_QUALITY = "dlss_quality";
    private static final String KEY_DLSS_PRESET = "dlss_preset";
    private static final String KEY_DLSS_FG = "dlss_fg";
    private static final String KEY_DLSS_FG_FRAMES = "dlss_fg_frames";
    private static final String KEY_XESS_SR = "xess_sr";
    private static final String KEY_XESS_QUALITY = "xess_quality";
    private static final String KEY_LOD_ENABLED = "lod_enabled";
    private static final String KEY_LOD_DISTANCE = "lod_distance";
    private static final String KEY_LOD_QUALITY = "lod_quality";
    private static final String KEY_LOD_CACHE = "lod_cache";
    /** 调试探针：1 = 体素 LOD 用「mip 热图」着色，品红 = 该面没有 sprite 矩形。 */
    private static final String KEY_LOD_DEBUG = "lod_debug";
    /** 分段计时：1 = 每 300 帧输出 P50/P51/P52 各阶段 CPU 耗时（诊断性能瓶颈）。 */
    private static final String KEY_PROF = "prof";
    /** 体素 LOD 深度遮挡剔除（HZB）开关。 */
    private static final String KEY_HZB = "hzb";
    /** 近圈 1 方块精度的半径（方块，384..1024）。 */
    private static final String KEY_LOD_NEAR = "lod_near_detail";
    /** 是否优先使用 DX12 后端：0 = 尊重原版 graphics backend 设置。 */
    private static final String KEY_PREFER_DX12 = "prefer_dx12";
    /** 着色器磁盘缓存开关：1 = 开启（默认），0 = 关闭。 */
    private static final String KEY_SHADER_CACHE = "shader_cache";
    /** 着色器缓存目录；留空 = {game_dir}/config/gl4dx12/shader-cache。 */
    private static final String KEY_SHADER_CACHE_DIR = "shader_cache_dir";

    /** LOD 距离滑块的下限（区块）。 */
    public static final int LOD_DISTANCE_MIN = 32;
    /** LOD 距离滑块的上限（区块）；取该值表示「不限制」，即渲染到几何预算允许的最远处。 */
    public static final int LOD_DISTANCE_MAX = 1024;

    private static Dx12Config instance;
    private final Properties props = new Properties();
    private final Path configPath;
    
    private int aaMode = 1; // default: FXAA
    /** 内部渲染分辨率百分比（50..100）。100 = 原生分辨率。 */
    private int renderScale = 100;
    /** 上采样滤镜：0 = 双线性，1 = CAS 锐化。 */
    private int upscaleMode = 0;
    /** CAS 锐化强度（0..100）。 */
    private int upscaleSharpness = 60;
    /** 帧生成开关：0 = 关闭，1 = 开启（每个真实帧后再显示插值帧）。 */
    private int frameGen = 0;
    /** 自研插帧每个真实帧额外生成的帧数：1..5（即 2x..6x）。 */
    private int frameGenFrames = 1;
    /** 插值帧权重（0..100）：越大越靠近当前真实帧。 */
    private int frameGenStrength = 50;
    /** NVIDIA NGX（DLSS）Application ID：NVIDIA 分配的十进制数字，留空则 DLSS 通道关闭。 */
    private String ngxAppId = "";
    /** NGX Project ID：没有 App ID 时的替代标识（同样留空则关闭）。 */
    private String ngxProjectId = "";
    /** DLSS 超分开光：0 = 关闭，1 = 开启。 */
    private int dlssSr = 0;
    /** DLSS 质量档位：0=DLAA, 1=Quality, 2=Balanced, 3=Performance, 4=UltraPerformance, 5=Custom。 */
    private int dlssQuality = 1;
    /** DLSS 渲染预设：0=Default, 10=J, 11=K, 12=L, 13=M。 */
    private int dlssPreset = 11;
    /** DLSS 帧生成开关：0 = 关闭，1 = 开启。 */
    private int dlssFg = 0;
    /** 每个真实帧额外生成的帧数：1=2x, 2=3x, 3=4x, 4=5x, 5=6x。 */
    private int dlssFgFrames = 1;
    /** Intel XeSS 超分开关：0 = 关闭，1 = 开启（与 DLSS 超分互斥）。 */
    private int xessSr = 0;
    /** XeSS 质量档位：0=AA, 1=Quality, 2=Balanced, 3=Performance, 4=UltraPerformance。 */
    private int xessQuality = 1;
    /** LOD 远视距开关：0 = 关闭，1 = 开启。 */
    private int lodEnabled = 0;
    /** LOD 渲染距离（区块，{@link #LOD_DISTANCE_MIN}..{@link #LOD_DISTANCE_MAX}）；上限表示不限制。 */
    private int lodDistance = 256;
    /** LOD 网格精度档位：0 = 低（每 4 区块合并），1 = 中（每 2 区块），2 = 高（每区块）。 */
    private int lodQuality = 1;
    /** 调试探针：1 = 体素 LOD 输出 mip 热图（品红 = 没有 sprite 矩形）。 */
    private int lodDebug = 0;
    /** LOD 解码数据持久化缓存开关：0 = 关闭，1 = 开启（写入存档目录下的 gl4dx12_lod）。 */
    private int lodCache = 1;
    /** 分段计时开关：1 = 输出 P50/P51/P52 阶段耗时。 */
    private int prof = 0;
    /** 体素 LOD 的 GPU 深度遮挡剔除（HZB）：1 = 开启（默认），0 = 关闭回退纯视锥剔除。 */
    private int hzb = 1;
    /**
     * 近圈 1 方块精度的半径（方块）。越大，远处越细腻、面数越多；
     * 几何移进显存后余量很足，默认从 640 提到 768（接近 Voxy 的 770m）。
     */
    private int lodNearDetail = 768;
    /**
     * 是否优先使用 DX12 后端。26.4 的 options.txt 默认写的是
     * {@code preferredGraphicsBackend:"vulkan"}，如果照原版顺序就会永远先起 Vulkan，
     * DX12 后端根本没机会接管。默认 1：后端列表里永远先试 DX12，失败才回退原版顺序；
     * 设成 0 则完全尊重原版设置。
     */
    private int preferDx12 = 1;
    /** 着色器磁盘缓存（Java HLSL + native DXBC/DXIL）开关。 */
    private int shaderCache = 1;
    /** 着色器缓存目录；空字符串使用默认 config/gl4dx12/shader-cache。 */
    private String shaderCacheDir = "";

    private Dx12Config() {
        configPath = Path.of(System.getProperty("user.dir"), FILE_NAME);
        load();
    }

    public static Dx12Config getInstance() {
        if (instance == null) {
            instance = new Dx12Config();
        }
        return instance;
    }

    public int getAaMode() { return aaMode; }
    
    public void setAaMode(int mode) {
        this.aaMode = mode;
        props.setProperty(KEY_AA_MODE, String.valueOf(mode));
        save();
    }

    public int getRenderScale() { return renderScale; }

    public void setRenderScale(int scale) {
        this.renderScale = Math.max(50, Math.min(100, scale));
        props.setProperty(KEY_RENDER_SCALE, String.valueOf(this.renderScale));
        save();
    }

    public int getUpscaleMode() { return upscaleMode; }

    public void setUpscaleMode(int mode) {
        this.upscaleMode = mode == 1 ? 1 : 0;
        props.setProperty(KEY_UPSCALE_MODE, String.valueOf(this.upscaleMode));
        save();
    }

    public int getUpscaleSharpness() { return upscaleSharpness; }

    public void setUpscaleSharpness(int sharpness) {
        this.upscaleSharpness = Math.max(0, Math.min(100, sharpness));
        props.setProperty(KEY_UPSCALE_SHARPNESS, String.valueOf(this.upscaleSharpness));
        save();
    }

    public int getFrameGen() { return frameGen; }

    public void setFrameGen(int enabled) {
        this.frameGen = enabled == 1 ? 1 : 0;
        props.setProperty(KEY_FRAME_GEN, String.valueOf(this.frameGen));
        save();
    }

    public int getFrameGenFrames() { return frameGenFrames; }

    public void setFrameGenFrames(int frames) {
        this.frameGenFrames = Math.max(1, Math.min(5, frames));
        props.setProperty(KEY_FRAME_GEN_FRAMES, String.valueOf(this.frameGenFrames));
        save();
    }

    public int getFrameGenStrength() { return frameGenStrength; }

    public void setFrameGenStrength(int strength) {
        this.frameGenStrength = Math.max(0, Math.min(100, strength));
        props.setProperty(KEY_FRAME_GEN_STRENGTH, String.valueOf(this.frameGenStrength));
        save();
    }

    public String getNgxAppId() { return ngxAppId; }

    public void setNgxAppId(String appId) {
        this.ngxAppId = appId == null ? "" : appId.trim();
        props.setProperty(KEY_NGX_APP_ID, this.ngxAppId);
        save();
    }

    public int getDlssSr() { return dlssSr; }

    public void setDlssSr(int enabled) {
        this.dlssSr = enabled == 1 ? 1 : 0;
        props.setProperty(KEY_DLSS_SR, String.valueOf(this.dlssSr));
        save();
    }

    public int getDlssQuality() { return dlssQuality; }

    public void setDlssQuality(int quality) {
        this.dlssQuality = Math.max(0, Math.min(5, quality));
        props.setProperty(KEY_DLSS_QUALITY, String.valueOf(this.dlssQuality));
        save();
    }

    public int getDlssPreset() { return dlssPreset; }

    public void setDlssPreset(int preset) {
        // 只接受 NGX 当前支持的预设值；其他值回落到 K。
        if (preset != 0 && preset != 10 && preset != 11 && preset != 12 && preset != 13) {
            preset = 11;
        }
        this.dlssPreset = preset;
        props.setProperty(KEY_DLSS_PRESET, String.valueOf(this.dlssPreset));
        save();
    }

    public int getDlssFg() { return dlssFg; }

    public void setDlssFg(int enabled) {
        this.dlssFg = enabled == 1 ? 1 : 0;
        props.setProperty(KEY_DLSS_FG, String.valueOf(this.dlssFg));
        save();
    }

    public int getDlssFgFrames() { return dlssFgFrames; }

    public void setDlssFgFrames(int frames) {
        this.dlssFgFrames = Math.max(1, Math.min(5, frames));
        props.setProperty(KEY_DLSS_FG_FRAMES, String.valueOf(this.dlssFgFrames));
        save();
    }

    public int getXessSr() { return xessSr; }

    public void setXessSr(int enabled) {
        this.xessSr = enabled == 1 ? 1 : 0;
        props.setProperty(KEY_XESS_SR, String.valueOf(this.xessSr));
        save();
    }

    public int getXessQuality() { return xessQuality; }

    public void setXessQuality(int quality) {
        this.xessQuality = Math.max(0, Math.min(4, quality));
        props.setProperty(KEY_XESS_QUALITY, String.valueOf(this.xessQuality));
        save();
    }

    public int getLodEnabled() { return lodEnabled; }

    public void setLodEnabled(int enabled) {
        this.lodEnabled = enabled == 1 ? 1 : 0;
        props.setProperty(KEY_LOD_ENABLED, String.valueOf(this.lodEnabled));
        save();
    }

    public int getLodDistance() { return lodDistance; }

    public void setLodDistance(int distance) {
        this.lodDistance = Math.max(LOD_DISTANCE_MIN, Math.min(LOD_DISTANCE_MAX, distance));
        props.setProperty(KEY_LOD_DISTANCE, String.valueOf(this.lodDistance));
        save();
    }

    public int getLodQuality() { return lodQuality; }

    public void setLodQuality(int quality) {
        this.lodQuality = Math.max(0, Math.min(2, quality));
        props.setProperty(KEY_LOD_QUALITY, String.valueOf(this.lodQuality));
        save();
    }

    public int getLodCache() { return lodCache; }

    /** 分段计时开关。 */
    public int getProf() { return prof; }

    public void setProf(int enabled) {
        this.prof = enabled == 1 ? 1 : 0;
        props.setProperty(KEY_PROF, String.valueOf(this.prof));
        com.xgdt.dx12.dx12.Dx12RenderProf.ENABLED =
            com.xgdt.dx12.dx12.Dx12Native.PROF || this.prof == 1;
        save();
    }

    /** 是否优先使用 DX12 后端。 */
    public boolean isPreferDx12() { return preferDx12 == 1; }

    public void setPreferDx12(int enabled) {
        this.preferDx12 = enabled == 1 ? 1 : 0;
        props.setProperty(KEY_PREFER_DX12, String.valueOf(this.preferDx12));
        save();
    }

    public boolean isShaderCacheEnabled() { return shaderCache == 1; }

    public int getShaderCache() { return shaderCache; }

    public void setShaderCache(int enabled) {
        this.shaderCache = enabled == 1 ? 1 : 0;
        props.setProperty(KEY_SHADER_CACHE, String.valueOf(this.shaderCache));
        save();
    }

    public String getShaderCacheDir() { return shaderCacheDir; }

    public void setShaderCacheDir(String dir) {
        this.shaderCacheDir = dir == null ? "" : dir.trim();
        props.setProperty(KEY_SHADER_CACHE_DIR, this.shaderCacheDir);
        save();
    }

    /** 近圈 1 方块精度的半径（方块）。 */
    public int getLodNearDetail() { return lodNearDetail; }

    public void setLodNearDetail(int radius) {
        this.lodNearDetail = Math.max(384, Math.min(1024, radius));
        props.setProperty(KEY_LOD_NEAR, String.valueOf(this.lodNearDetail));
        save();
    }

    /** 体素 LOD 的 GPU 深度遮挡剔除（HZB）开关。 */
    public int getHzb() { return hzb; }

    public void setHzb(int enabled) {
        this.hzb = enabled == 1 ? 1 : 0;
        props.setProperty(KEY_HZB, String.valueOf(this.hzb));
        save();
    }

    /** 调试探针开关：1 = 体素 LOD 输出 mip 热图。 */
    public int getLodDebug() { return lodDebug; }

    public void setLodDebug(int enabled) {
        this.lodDebug = enabled == 1 ? 1 : 0;
        props.setProperty(KEY_LOD_DEBUG, String.valueOf(this.lodDebug));
        save();
    }

    public void setLodCache(int enabled) {
        this.lodCache = enabled == 1 ? 1 : 0;
        props.setProperty(KEY_LOD_CACHE, String.valueOf(this.lodCache));
        save();
    }

    /** LOD 是否应当生效（开关打开即生效，实际可见性由视距差决定）。 */
    public boolean isLodActive() {
        return this.lodEnabled == 1;
    }

    /**
     * 实际内部渲染比例。DLSS / XeSS 超分开启时由质量档位决定；DLSS Custom 档
     * 复用 {@code render_scale}。两者都关闭时与旧行为完全一致。
     *
     * <p>XeSS 的档位比例必须落在其动态输入分辨率范围内（Quality 1.7x、
     * Balanced 2.0x、Performance 2.3x、Ultra Performance 3.0x），因此这里取
     * 59% / 50% / 44% / 34%，而不是 DLSS 的 67% / 58% / 50% / 33%。
     */
    public int getEffectiveRenderScale() {
        if (this.dlssSr == 1) {
            switch (this.dlssQuality) {
                case 0: return 100; // DLAA
                case 1: return 67;  // Quality
                case 2: return 58;  // Balanced
                case 3: return 50;  // Performance
                case 4: return 33;  // Ultra Performance
                default: return this.renderScale; // Custom
            }
        }
        if (this.xessSr == 1) {
            switch (this.xessQuality) {
                case 0: return 100; // AA
                case 1: return 59;  // Quality (1.7x)
                case 2: return 50;  // Balanced (2.0x)
                case 3: return 44;  // Performance (2.3x)
                case 4: return 34;  // Ultra Performance (3.0x)
                default: return 59;
            }
        }
        return this.renderScale;
    }

    /** DLSS-G 开启时自研插帧必须让位，避免两套帧生成同时 Present。 */
    public boolean isCustomFrameGenActive() {
        return this.frameGen == 1 && this.dlssFg != 1;
    }

    public String getNgxProjectId() { return ngxProjectId; }

    public void setNgxProjectId(String projectId) {
        this.ngxProjectId = projectId == null ? "" : projectId.trim();
        props.setProperty(KEY_NGX_PROJECT_ID, this.ngxProjectId);
        save();
    }

    private void load() {
        try {
            if (Files.exists(configPath)) {
                try (var is = Files.newInputStream(configPath)) {
                    props.load(is);
                }
                aaMode = parseInt(props.getProperty(KEY_AA_MODE, "1"), 1);
                renderScale = parseInt(props.getProperty(KEY_RENDER_SCALE, "100"), 100);
                upscaleMode = parseInt(props.getProperty(KEY_UPSCALE_MODE, "0"), 0);
                upscaleSharpness = parseInt(props.getProperty(KEY_UPSCALE_SHARPNESS, "60"), 60);
                frameGen = parseInt(props.getProperty(KEY_FRAME_GEN, "0"), 0);
                frameGenFrames = Math.max(1, Math.min(5,
                    parseInt(props.getProperty(KEY_FRAME_GEN_FRAMES, "1"), 1)));
                frameGenStrength = parseInt(props.getProperty(KEY_FRAME_GEN_STRENGTH, "50"), 50);
                ngxAppId = props.getProperty(KEY_NGX_APP_ID, "").trim();
                ngxProjectId = props.getProperty(KEY_NGX_PROJECT_ID, "").trim();
                dlssSr = parseInt(props.getProperty(KEY_DLSS_SR, "0"), 0) == 1 ? 1 : 0;
                dlssQuality = Math.max(0, Math.min(5,
                    parseInt(props.getProperty(KEY_DLSS_QUALITY, "1"), 1)));
                dlssPreset = parseInt(props.getProperty(KEY_DLSS_PRESET, "11"), 11);
                if (dlssPreset != 0 && dlssPreset != 10 && dlssPreset != 11
                    && dlssPreset != 12 && dlssPreset != 13) {
                    dlssPreset = 11;
                }
                dlssFg = parseInt(props.getProperty(KEY_DLSS_FG, "0"), 0) == 1 ? 1 : 0;
                dlssFgFrames = Math.max(1, Math.min(5,
                    parseInt(props.getProperty(KEY_DLSS_FG_FRAMES, "1"), 1)));
                xessSr = parseInt(props.getProperty(KEY_XESS_SR, "0"), 0) == 1 ? 1 : 0;
                xessQuality = Math.max(0, Math.min(4,
                    parseInt(props.getProperty(KEY_XESS_QUALITY, "1"), 1)));
                lodEnabled = parseInt(props.getProperty(KEY_LOD_ENABLED, "0"), 0) == 1 ? 1 : 0;
                lodDistance = Math.max(LOD_DISTANCE_MIN, Math.min(LOD_DISTANCE_MAX,
                    parseInt(props.getProperty(KEY_LOD_DISTANCE, "256"), 256)));
                lodQuality = Math.max(0, Math.min(2,
                    parseInt(props.getProperty(KEY_LOD_QUALITY, "1"), 1)));
                lodDebug = parseInt(props.getProperty(KEY_LOD_DEBUG, "0"), 0) == 1 ? 1 : 0;
                lodCache = parseInt(props.getProperty(KEY_LOD_CACHE, "1"), 1) == 1 ? 1 : 0;
                prof = parseInt(props.getProperty(KEY_PROF, "0"), 0) == 1 ? 1 : 0;
                hzb = parseInt(props.getProperty(KEY_HZB, "1"), 1) == 1 ? 1 : 0;
                preferDx12 = parseInt(props.getProperty(KEY_PREFER_DX12, "1"), 1) == 1 ? 1 : 0;
                shaderCache = parseInt(props.getProperty(KEY_SHADER_CACHE, "1"), 1) == 1 ? 1 : 0;
                shaderCacheDir = props.getProperty(KEY_SHADER_CACHE_DIR, "").trim();
                lodNearDetail = Math.max(384, Math.min(1024,
                    parseInt(props.getProperty(KEY_LOD_NEAR, "768"), 768)));
                com.xgdt.dx12.dx12.Dx12RenderProf.ENABLED =
                    com.xgdt.dx12.dx12.Dx12Native.PROF || prof == 1;
                LOGGER.info("[dx12-wm] Config loaded: aa_mode={} render_scale={} upscale_mode={} frame_gen={} frame_gen_frames={} ngx={} dlss_sr={} dlss_quality={} dlss_fg={} dlss_fg_frames={} xess_sr={} xess_quality={} lod={} lod_distance={} lod_quality={} lod_cache={} hzb={} shader_cache={}",
                    aaMode, renderScale, upscaleMode, frameGen, frameGenFrames,
                    ngxAppId.isEmpty() && ngxProjectId.isEmpty() ? "builtin" : "configured",
                    dlssSr, dlssQuality, dlssFg, dlssFgFrames, xessSr, xessQuality,
                    lodEnabled, lodDistance, lodQuality, lodCache, hzb, shaderCache);
                LOGGER.info("[dx12-wm] LOD 近圈精度半径={} 方块", lodNearDetail);
            } else {
                LOGGER.info("[dx12-wm] No config file found, using defaults");
                props.setProperty(KEY_AA_MODE, String.valueOf(aaMode));
                props.setProperty(KEY_RENDER_SCALE, String.valueOf(renderScale));
                props.setProperty(KEY_UPSCALE_MODE, String.valueOf(upscaleMode));
                props.setProperty(KEY_UPSCALE_SHARPNESS, String.valueOf(upscaleSharpness));
                props.setProperty(KEY_FRAME_GEN, String.valueOf(frameGen));
                props.setProperty(KEY_FRAME_GEN_FRAMES, String.valueOf(frameGenFrames));
                props.setProperty(KEY_FRAME_GEN_STRENGTH, String.valueOf(frameGenStrength));
                // 空值也写进文件，方便用户按名字找到并填写 App ID。
                props.setProperty(KEY_NGX_APP_ID, "");
                props.setProperty(KEY_NGX_PROJECT_ID, "");
                props.setProperty(KEY_DLSS_SR, String.valueOf(dlssSr));
                props.setProperty(KEY_DLSS_QUALITY, String.valueOf(dlssQuality));
                props.setProperty(KEY_DLSS_PRESET, String.valueOf(dlssPreset));
                props.setProperty(KEY_DLSS_FG, String.valueOf(dlssFg));
                props.setProperty(KEY_DLSS_FG_FRAMES, String.valueOf(dlssFgFrames));
                props.setProperty(KEY_XESS_SR, String.valueOf(xessSr));
                props.setProperty(KEY_XESS_QUALITY, String.valueOf(xessQuality));
                props.setProperty(KEY_LOD_ENABLED, String.valueOf(lodEnabled));
                props.setProperty(KEY_LOD_DISTANCE, String.valueOf(lodDistance));
                props.setProperty(KEY_LOD_QUALITY, String.valueOf(lodQuality));
                props.setProperty(KEY_LOD_CACHE, String.valueOf(lodCache));
                props.setProperty(KEY_PROF, String.valueOf(prof));
                props.setProperty(KEY_HZB, String.valueOf(hzb));
                props.setProperty(KEY_LOD_NEAR, String.valueOf(lodNearDetail));
                props.setProperty(KEY_PREFER_DX12, String.valueOf(preferDx12));
                props.setProperty(KEY_SHADER_CACHE, String.valueOf(shaderCache));
                props.setProperty(KEY_SHADER_CACHE_DIR, shaderCacheDir);
                save(); // save defaults
            }
        } catch (Exception e) {
            LOGGER.warn("[dx12-wm] Failed to load config: {}", e.getMessage());
        }
    }

    private void save() {
        Path tmp = null;
        try {
            Files.createDirectories(configPath.getParent());
            tmp = Files.createTempFile(configPath.getParent(), "gl4dx12.", ".tmp");
            try (var os = Files.newOutputStream(tmp)) {
                props.store(os, "GL4DX12 Mod Configuration");
            }
            try {
                Files.move(tmp, configPath, StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(tmp, configPath, StandardCopyOption.REPLACE_EXISTING);
            }
            tmp = null;
        } catch (Exception e) {
            LOGGER.warn("[dx12-wm] Failed to save config: {}", e.getMessage());
        } finally {
            if (tmp != null) {
                try { Files.deleteIfExists(tmp); } catch (IOException ignored) { }
            }
        }
    }

    private static int parseInt(String val, int def) {
        try { return Integer.parseInt(val); } catch (NumberFormatException e) { return def; }
    }
}
