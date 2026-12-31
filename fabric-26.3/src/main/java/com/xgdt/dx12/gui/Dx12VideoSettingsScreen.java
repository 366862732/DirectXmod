package com.xgdt.dx12.gui;

import com.mojang.blaze3d.platform.Monitor;
import com.mojang.blaze3d.platform.VideoMode;
import com.mojang.blaze3d.platform.Window;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.serialization.Codec;
import com.xgdt.dx12.config.Dx12Config;
import com.xgdt.dx12.dx12.Dx12Backend;
import com.xgdt.dx12.dx12.Dx12Native;
import com.xgdt.dx12.shaderpack.ShaderPack;
import com.xgdt.dx12.shaderpack.ShaderPackManager;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import net.minecraft.client.Minecraft;
import net.minecraft.client.OptionInstance;
import net.minecraft.client.Options;
import net.minecraft.client.TextureFilteringMethod;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.options.VideoSettingsScreen;
import net.minecraft.client.input.CharacterEvent;
import net.minecraft.client.input.KeyEvent;
import net.minecraft.client.input.MouseButtonEvent;
import net.minecraft.network.chat.CommonComponents;
import net.minecraft.network.chat.Component;
import net.minecraft.util.Mth;

/**
 * gl4dx12 自定义视频设置界面。
 *
 * <p>外观照搬 Reese's Sodium Options：整屏深色面板、顶部搜索栏、左侧分组导航、
 * 右侧"左标签 + 右对齐控件"的选项行，底部 Apply / Done。
 *
 * <p>选项本身仍然直接读写原版 {@link Options} 里的 {@link OptionInstance}，
 * 因此行为、存档、快捷键与重启提示全部保持不变；仅额外把"图形 API"行灰化并
 * 固定显示当前实际后端。
 */
public class Dx12VideoSettingsScreen extends VideoSettingsScreen {
    // ---- 尺寸（玻璃拟态：大圆角 + 充足留白）----
    private static final int MARGIN = 12;
    private static final int PANEL_GAP = 10;
    private static final int PANEL_RADIUS = 20;
    private static final int PANEL_PADDING = 16;
    private static final int BRAND_HEIGHT = 48;
    private static final int NAV_ITEM_HEIGHT = 32;
    private static final int NAV_ITEM_GAP = 6;
    private static final int ROW_HEIGHT = 34;
    private static final int ROW_GAP = 8;
    private static final int ROW_PITCH = ROW_HEIGHT + ROW_GAP;
    private static final int ROW_RADIUS = 16;
    private static final int CONTROL_RIGHT_PADDING = 14;
    private static final int HEADER_HEIGHT = 46;
    private static final int SLIDER_WIDTH = 96;
    private static final int SLIDER_TRACK_HEIGHT = 6;
    private static final int SLIDER_THUMB_SIZE = 16;
    private static final int VALUE_GAP = 10;
    private static final int SWITCH_WIDTH = 40;
    private static final int SWITCH_HEIGHT = 22;
    private static final int BUTTON_HEIGHT = 34;
    private static final int CLOSE_SIZE = 30;
    private static final int SEARCH_HEIGHT = 30;

    // 自适应虚拟画布：逻辑分辨率不足时按比例缩小整套 UI，避免高 GUI 缩放下控件拥挤/溢出。
    private static final float MIN_VIEW_WIDTH = 720.0f;
    private static final float MIN_VIEW_HEIGHT = 440.0f;

    // ---- 动画时长（150ms-300ms，easeOutCubic）----
    private static final long ANIM_FAST = 160_000_000L;
    private static final long ANIM_NORMAL = 220_000_000L;

    // ---- 玻璃配色：半透明深色遮罩 + 极低透明度层次 ----
    private static final int TEXT = 0xFFFFFFFF;
    private static final int TEXT_DIM = 0xFF9AA4AF;
    private static final int TEXT_MUTED = 0xFF6C757E;
    private static final int ACCENT = 0xFF7CD4FD;
    private static final int ROW_BG = 0x10FFFFFF;
    private static final int ROW_BG_HOVER = 0x1FFFFFFF;
    private static final int PANEL_TOP = 0x5E10161D;
    private static final int PANEL_BOTTOM = 0x8C090C11;
    private static final int NAV_TOP = 0x6611171F;
    private static final int NAV_BOTTOM = 0x990A0D12;
    private static final int SHADOW = 0x33000000;
    private static final int FIELD_BG = 0x26FFFFFF;
    private static final int FIELD_BG_FOCUS = 0x38FFFFFF;

    private final List<Row> allRows = new ArrayList<>();
    /** Tab 切换时内容区的滑动位移动画（0→1，easeOutCubic）。 */
    private final Anim tabAnim = new Anim();
    /** 左侧导航每个分组的悬停 / 选中缓动。 */
    private final Map<Category, Anim> navAnims = new HashMap<>();
    /** 底部按钮与光影页按钮的悬停缓动。 */
    private final Anim applyAnim = new Anim();
    private final Anim doneAnim = new Anim();
    private final Anim shaderAnim = new Anim();

    private Category category = Category.DISPLAY;
    private OptionInstance<Integer> fullscreenResolution;

    // 「图形增强」页的自有选项：直接读写 Dx12Config，不进入原版 Options。
    private OptionInstance<Integer> renderScaleOption;
    private OptionInstance<Integer> upscaleModeOption;
    private OptionInstance<Integer> upscaleSharpnessOption;
    private OptionInstance<Integer> frameGenOption;
    private OptionInstance<Integer> frameGenStrengthOption;
    private OptionInstance<Integer> dlssSrOption;
    private OptionInstance<Integer> dlssQualityOption;
    private OptionInstance<Integer> dlssPresetOption;
    private OptionInstance<Integer> dlssFgOption;
    private OptionInstance<Integer> dlssFgFramesOption;
    private OptionInstance<Integer> xessSrOption;
    private OptionInstance<Integer> xessQualityOption;
    private OptionInstance<Integer> lodEnabledOption;
    private OptionInstance<Integer> lodDistanceOption;
    private OptionInstance<Integer> lodQualityOption;

    /** 原生侧 NGX 状态一行文案；null = 尚未读取。 */
    private String ngxStatus;
    /** 原生侧 XeSS 状态一行文案；null = 尚未读取。 */
    private String xessStatus;

    private int scroll;
    private int maxScroll;

    private String search = "";
    private boolean searchFocused;

    private int navX;
    private int navY;
    private int navW;
    private int navH;

    private int contentX;
    private int contentY;
    private int contentW;
    private int contentH;
    /** 列表可视区域底边（页脚按钮上方），绘制与命中测试共用。 */
    private int listBottom;

    private int searchX;
    private int searchY;
    private int searchW;
    private int searchH;

    private float uiScale = 1.0f;
    private int viewWidth;
    private int viewHeight;

    private int closeX;
    private int closeY;

    private int shaderButtonX;
    private int shaderButtonY;
    private int shaderButtonW;
    private int shaderButtonH;

    private int applyX;
    private int applyY;
    private int applyW;
    private int applyH;
    private int doneX;
    private int doneY;
    private int doneW;
    private int doneH;

    private Row draggingRow;

    /** DX 支持页的显卡能力数据；首次进入该页时通过 JNI 读取并缓存。 */
    private Capabilities capabilityCache;

    public Dx12VideoSettingsScreen(Screen lastScreen, Minecraft minecraft, Options options) {
        super(lastScreen, minecraft, options);
    }

    // ------------------------------------------------------------------
    // 初始化
    // ------------------------------------------------------------------

    @Override
    protected void init() {
        this.updateUiScale();
        this.clearWidgets();
        this.scroll = 0;
        this.searchFocused = false;
        this.draggingRow = null;
        this.ngxStatus = null;
        this.xessStatus = null;
        this.buildFullscreenResolutionOption();
        this.buildUpscalingOptions();
        this.buildRows();
    }

    /** 与原版一致的全屏分辨率选项（只存在于界面内，不写入 options 字段）。 */
    private void buildFullscreenResolutionOption() {
        Window window = this.minecraft.getWindow();
        Monitor monitor = window.findBestMonitor();
        int initialValue;
        if (monitor == null) {
            initialValue = -1;
        } else {
            Optional<VideoMode> preferred = window.getPreferredFullscreenVideoMode();
            initialValue = preferred.map(monitor::indexOfMode).orElse(-1);
        }
        this.fullscreenResolution = new OptionInstance<>("options.fullscreen.resolution",
            OptionInstance.noTooltip(), (caption, value) -> {
                if (monitor == null) {
                    return Component.translatable("options.fullscreen.unavailable");
                }
                if (value == -1) {
                    return Options.genericValueLabel(caption,
                        Component.translatable("options.fullscreen.current"));
                }
                VideoMode mode = monitor.mode(value);
                return Options.genericValueLabel(caption,
                    Component.translatable("options.fullscreen.entry", mode.getWidth(),
                        mode.getHeight(), mode.getRefreshRate(),
                        mode.getRedBits() + mode.getGreenBits() + mode.getBlueBits()));
            }, new OptionInstance.IntRange(-1, monitor != null ? monitor.modeCount() - 1 : -1),
            initialValue, value -> {
                if (monitor == null) {
                    return;
                }
                window.setPreferredFullscreenVideoMode(value == -1
                    ? Optional.empty()
                    : Optional.of(monitor.mode(value)));
            });
    }

    /**
     * 「图形增强」页的选项：内部渲染缩放 + 上采样滤镜。
     *
     * <p>这三项保存在 mod 自己的配置文件里（{@link Dx12Config}），不参与原版
     * Options 的序列化；渲染缩放由 {@code GameRendererRenderScaleMixin} 生效，
     * 上采样由原生 blit 管线在放大到窗口时执行。
     */
    private void buildUpscalingOptions() {
        Dx12Config cfg = Dx12Config.getInstance();
        this.renderScaleOption = new OptionInstance<>(
            "options.gl4dx12.render_scale", OptionInstance.noTooltip(),
            (caption, value) -> Options.genericValueLabel(caption,
                Component.literal(value + "%")),
            new OptionInstance.IntRange(50, 100), cfg.getRenderScale(),
            cfg::setRenderScale);
        this.upscaleModeOption = new OptionInstance<>(
            "options.gl4dx12.upscale_mode", OptionInstance.noTooltip(),
            (caption, value) -> Options.genericValueLabel(caption,
                Component.literal(this.upscaleModeLabel(value))),
            new OptionInstance.Enum<>(List.of(0, 1), Codec.INT), cfg.getUpscaleMode(),
            value -> {
                cfg.setUpscaleMode(value);
                Dx12Backend.pushUpscaleParams();
            });
        this.upscaleSharpnessOption = new OptionInstance<>(
            "options.gl4dx12.upscale_sharpness", OptionInstance.noTooltip(),
            (caption, value) -> Options.genericValueLabel(caption,
                Component.literal(value + "%")),
            new OptionInstance.IntRange(0, 100), cfg.getUpscaleSharpness(),
            value -> {
                cfg.setUpscaleSharpness(value);
                Dx12Backend.pushUpscaleParams();
            });
        this.frameGenOption = new OptionInstance<>(
            "options.gl4dx12.frame_gen", OptionInstance.noTooltip(),
            (caption, value) -> Options.genericValueLabel(caption,
                Component.literal(this.frameGenLabel(value))),
            new OptionInstance.Enum<>(List.of(0, 1), Codec.INT), cfg.getFrameGen(),
            value -> {
                cfg.setFrameGen(value);
                Dx12Backend.pushFrameGenParams();
            });
        this.frameGenStrengthOption = new OptionInstance<>(
            "options.gl4dx12.frame_gen_strength", OptionInstance.noTooltip(),
            (caption, value) -> Options.genericValueLabel(caption,
                Component.literal(value + "%")),
            new OptionInstance.IntRange(0, 100), cfg.getFrameGenStrength(),
            value -> {
                cfg.setFrameGenStrength(value);
                Dx12Backend.pushFrameGenParams();
            });
        this.dlssSrOption = new OptionInstance<>(
            "options.gl4dx12.dlss_sr", OptionInstance.noTooltip(),
            (caption, value) -> Options.genericValueLabel(caption,
                Component.literal(this.dlssSrLabel(value))),
            new OptionInstance.Enum<>(List.of(0, 1), Codec.INT), cfg.getDlssSr(),
            value -> {
                cfg.setDlssSr(value);
                Dx12Backend.pushDlssConfig();
            });
        this.dlssQualityOption = new OptionInstance<>(
            "options.gl4dx12.dlss_quality", OptionInstance.noTooltip(),
            (caption, value) -> Options.genericValueLabel(caption,
                Component.literal(this.dlssQualityLabel(value))),
            new OptionInstance.Enum<>(List.of(0, 1, 2, 3, 4, 5), Codec.INT),
            cfg.getDlssQuality(),
            value -> {
                cfg.setDlssQuality(value);
                Dx12Backend.pushDlssConfig();
            });
        this.dlssPresetOption = new OptionInstance<>(
            "options.gl4dx12.dlss_preset", OptionInstance.noTooltip(),
            (caption, value) -> Options.genericValueLabel(caption,
                Component.literal(this.dlssPresetLabel(value))),
            new OptionInstance.Enum<>(List.of(0, 10, 11, 12, 13), Codec.INT),
            cfg.getDlssPreset(),
            value -> {
                cfg.setDlssPreset(value);
                Dx12Backend.pushDlssConfig();
            });
        this.dlssFgOption = new OptionInstance<>(
            "options.gl4dx12.dlss_fg", OptionInstance.noTooltip(),
            (caption, value) -> Options.genericValueLabel(caption,
                Component.literal(this.dlssFgLabel(value))),
            new OptionInstance.Enum<>(List.of(0, 1), Codec.INT), cfg.getDlssFg(),
            value -> {
                cfg.setDlssFg(value);
                Dx12Backend.pushDlssConfig();
            });
        this.dlssFgFramesOption = new OptionInstance<>(
            "options.gl4dx12.dlss_fg_frames", OptionInstance.noTooltip(),
            (caption, value) -> Options.genericValueLabel(caption,
                Component.literal(this.dlssFgFramesLabel(value))),
            new OptionInstance.Enum<>(List.of(1, 2, 3), Codec.INT),
            cfg.getDlssFgFrames(),
            value -> {
                cfg.setDlssFgFrames(value);
                Dx12Backend.pushDlssConfig();
            });
        this.xessSrOption = new OptionInstance<>(
            "options.gl4dx12.xess_sr", OptionInstance.noTooltip(),
            (caption, value) -> Options.genericValueLabel(caption,
                Component.literal(this.xessSrLabel(value))),
            new OptionInstance.Enum<>(List.of(0, 1), Codec.INT), cfg.getXessSr(),
            value -> {
                cfg.setXessSr(value);
                if (value == 1) {
                    // DLSS 超分与 XeSS 超分互斥；DLSS-G 依赖 DLSS 超分，一并关闭。
                    cfg.setDlssSr(0);
                    this.dlssSrOption.set(0);
                    cfg.setDlssFg(0);
                    this.dlssFgOption.set(0);
                }
                Dx12Backend.pushXessConfig();
            });
        this.xessQualityOption = new OptionInstance<>(
            "options.gl4dx12.xess_quality", OptionInstance.noTooltip(),
            (caption, value) -> Options.genericValueLabel(caption,
                Component.literal(this.xessQualityLabel(value))),
            new OptionInstance.Enum<>(List.of(0, 1, 2, 3, 4), Codec.INT),
            cfg.getXessQuality(),
            value -> {
                cfg.setXessQuality(value);
                Dx12Backend.pushXessConfig();
            });
        this.lodEnabledOption = new OptionInstance<>(
            "options.gl4dx12.lod_enabled", OptionInstance.noTooltip(),
            (caption, value) -> Options.genericValueLabel(caption,
                Component.literal(this.lodEnabledLabel(value))),
            new OptionInstance.Enum<>(List.of(0, 1), Codec.INT), cfg.getLodEnabled(),
            value -> cfg.setLodEnabled(value));
        this.lodDistanceOption = new OptionInstance<>(
            "options.gl4dx12.lod_distance", OptionInstance.noTooltip(),
            (caption, value) -> Options.genericValueLabel(caption,
                Component.literal(this.lodDistanceLabel(value))),
            new OptionInstance.IntRange(Dx12Config.LOD_DISTANCE_MIN, Dx12Config.LOD_DISTANCE_MAX),
            cfg.getLodDistance(),
            value -> cfg.setLodDistance(value));
        this.lodQualityOption = new OptionInstance<>(
            "options.gl4dx12.lod_quality", OptionInstance.noTooltip(),
            (caption, value) -> Options.genericValueLabel(caption,
                Component.literal(this.lodQualityLabel(value))),
            new OptionInstance.Enum<>(List.of(0, 1, 2), Codec.INT), cfg.getLodQuality(),
            value -> cfg.setLodQuality(value));
    }

    private String lodEnabledLabel(int value) {
        boolean chinese = this.isChinese();
        if (value == 1) {
            return chinese ? "开启（远视距 LOD）" : "On (Distant LOD)";
        }
        return chinese ? "关闭" : "Off";
    }

    private String lodDistanceLabel(int value) {
        boolean chinese = this.isChinese();
        if (value >= Dx12Config.LOD_DISTANCE_MAX) {
            // 滑块拉到最大 = 不限制：渲染到几何预算允许的最远处
            return chinese ? "不限制" : "Unlimited";
        }
        return value + (chinese ? " 区块" : " chunks");
    }

    private String lodQualityLabel(int value) {
        boolean chinese = this.isChinese();
        return switch (value) {
            case 0 -> chinese ? "低（4 区块合并）" : "Low (4-chunk merge)";
            case 2 -> chinese ? "高（每区块）" : "High (per-chunk)";
            default -> chinese ? "中（2 区块合并）" : "Medium (2-chunk merge)";
        };
    }

    private String dlssSrLabel(int value) {
        boolean chinese = this.isChinese();
        if (value == 1) {
            return chinese ? "开启（DLSS 超分）" : "On (DLSS SR)";
        }
        return chinese ? "关闭" : "Off";
    }

    private String dlssQualityLabel(int value) {
        boolean chinese = this.isChinese();
        return switch (value) {
            case 0 -> "DLAA";
            case 2 -> chinese ? "均衡" : "Balanced";
            case 3 -> chinese ? "性能" : "Performance";
            case 4 -> chinese ? "极致性能" : "Ultra Performance";
            case 5 -> chinese ? "自定义（渲染缩放）" : "Custom (Render Scale)";
            default -> chinese ? "质量" : "Quality";
        };
    }

    private String dlssPresetLabel(int value) {
        boolean chinese = this.isChinese();
        return switch (value) {
            case 10 -> "J";
            case 11 -> "K";
            case 12 -> "L";
            case 13 -> "M";
            default -> chinese ? "默认" : "Default";
        };
    }

    private String dlssFgLabel(int value) {
        boolean chinese = this.isChinese();
        if (value == 1) {
            return chinese ? "开启（DLSS 帧生成）" : "On (DLSS Frame Gen)";
        }
        return chinese ? "关闭" : "Off";
    }

    private String dlssFgFramesLabel(int value) {
        boolean chinese = this.isChinese();
        return switch (value) {
            case 2 -> chinese ? "3x（2 张生成帧）" : "3x (2 generated)";
            case 3 -> chinese ? "4x（3 张生成帧）" : "4x (3 generated)";
            default -> chinese ? "2x（1 张生成帧）" : "2x (1 generated)";
        };
    }

    private String xessSrLabel(int value) {
        boolean chinese = this.isChinese();
        if (value == 1) {
            return chinese ? "开启（XeSS 超分）" : "On (XeSS SR)";
        }
        return chinese ? "关闭" : "Off";
    }

    private String xessQualityLabel(int value) {
        boolean chinese = this.isChinese();
        return switch (value) {
            case 0 -> "AA";
            case 2 -> chinese ? "均衡" : "Balanced";
            case 3 -> chinese ? "性能" : "Performance";
            case 4 -> chinese ? "极致性能" : "Ultra Performance";
            default -> chinese ? "质量" : "Quality";
        };
    }

    private String upscaleModeLabel(int mode) {
        boolean chinese = this.isChinese();
        if (mode == 1) {
            return chinese ? "CAS 锐化" : "CAS Sharpening";
        }
        return chinese ? "双线性" : "Bilinear";
    }

    /** 帧生成开关文案：0 = 关闭，1 = 开启（自研帧间插值，非 DLSS-G）。 */
    private String frameGenLabel(int value) {
        boolean chinese = this.isChinese();
        if (value == 1) {
            return chinese ? "开启（自研插帧）" : "On (Built-in)";
        }
        return chinese ? "关闭" : "Off";
    }

    /** 原生侧 NGX 状态文案（只在首次进入页面时问一次 native，随后缓存）。 */
    private String ngxStatusLine() {
        if (this.ngxStatus == null) {
            String text = "";
            if (Dx12Native.isLoaded()) {
                try {
                    text = Dx12Backend.getNgxStatus();
                } catch (Throwable t) {
                    text = "";
                }
            }
            this.ngxStatus = text == null ? "" : text;
        }
        return this.ngxStatus;
    }

    /** 「图形增强」页是否显示 NGX 状态行（搜索态与其它页不显示）。 */
    private boolean showsNgxStatusLine() {
        return this.search.isEmpty() && this.category == Category.UPSCALING
            && !this.ngxStatusLine().isEmpty();
    }

    /** 原生侧 XeSS 状态文案（只在首次进入页面时问一次 native，随后缓存）。 */
    private String xessStatusLine() {
        if (this.xessStatus == null) {
            String text = "";
            if (Dx12Native.isLoaded()) {
                try {
                    text = Dx12Backend.getXessStatus();
                } catch (Throwable t) {
                    text = "";
                }
            }
            this.xessStatus = text == null ? "" : text;
        }
        return this.xessStatus;
    }

    /** 「图形增强」页是否显示 XeSS 状态行（搜索态与其它页不显示）。 */
    private boolean showsXessStatusLine() {
        return this.search.isEmpty() && this.category == Category.UPSCALING
            && !this.xessStatusLine().isEmpty();
    }

    private void buildRows() {
        this.allRows.clear();
        for (OptionInstance<?> option : this.displayOptions()) {
            this.allRows.add(new Row(option, Category.DISPLAY));
        }
        for (OptionInstance<?> option : this.qualityOptions()) {
            this.allRows.add(new Row(option, Category.QUALITY));
        }
        for (OptionInstance<?> option : this.upscalingOptions()) {
            this.allRows.add(new Row(option, Category.UPSCALING));
        }
        for (OptionInstance<?> option : this.preferenceOptions()) {
            this.allRows.add(new Row(option, Category.PREFERENCES));
        }
    }

    private List<OptionInstance<?>> upscalingOptions() {
        return List.of(this.renderScaleOption, this.upscaleModeOption,
            this.upscaleSharpnessOption, this.dlssSrOption, this.dlssQualityOption,
            this.dlssPresetOption, this.dlssFgOption, this.dlssFgFramesOption,
            this.xessSrOption, this.xessQualityOption,
            this.frameGenOption, this.frameGenStrengthOption,
            this.lodEnabledOption, this.lodDistanceOption, this.lodQualityOption);
    }

    private List<OptionInstance<?>> displayOptions() {
        Options o = this.options;
        return List.of(this.fullscreenResolution, o.framerateLimit(), o.enableVsync(),
            o.inactivityFpsLimit(), o.guiScale(), o.fullscreen(), o.exclusiveFullscreen(),
            o.gamma(), o.preferredGraphicsBackend());
    }

    private List<OptionInstance<?>> qualityOptions() {
        Options o = this.options;
        return List.of(o.graphicsPreset(), o.biomeBlendRadius(), o.renderDistance(),
            o.prioritizeChunkUpdates(), o.simulationDistance(), o.ambientOcclusion(),
            o.cloudStatus(), o.particles(), o.mipmapLevels(), o.entityShadows(),
            o.entityDistanceScaling(), o.menuBackgroundBlurriness(), o.cloudRange(),
            o.cutoutLeaves(), o.improvedTransparency(), o.textureFiltering(),
            o.maxAnisotropyBit(), o.weatherRadius());
    }

    private List<OptionInstance<?>> preferenceOptions() {
        Options o = this.options;
        return List.of(o.showAutosaveIndicator(), o.vignette(), o.attackIndicator(),
            o.chunkSectionFadeInTime());
    }

    /**
     * 不使用原版 OptionsList，因此跳过它的 tick 逻辑（否则会向界面塞入一个
     * 没有布局的 StringWidget）。重启用警示改为每帧直接绘制。
     */
    @Override
    public void tick() {
    }

    @Override
    protected void repositionElements() {
    }

    // ------------------------------------------------------------------
    // 渲染
    // ------------------------------------------------------------------

    @Override
    public void extractBackground(GuiGraphicsExtractor graphics, int mouseX, int mouseY,
                                  float a) {
        // 世界/全景背景交给父类；玻璃面板绘制在它之上的 stratum 里。
        super.extractBackground(graphics, mouseX, mouseY, a);
        // 父类在 menuBackgroundBlurriness >= 1 时已经模糊过一次（一帧只能模糊一次），
        // 因此只有在它没有模糊时才补一次，保证背景一定是高斯模糊的。
        if (this.minecraft.options.getMenuBackgroundBlurriness() < 1) {
            graphics.nextStratum();
            graphics.blurBeforeThisStratum();
        }
    }

    @Override
    public void extractRenderState(GuiGraphicsExtractor graphics, int mouseX, int mouseY,
                                   float a) {
        this.layout();
        var rootPose = graphics.pose();
        rootPose.pushMatrix();
        rootPose.scale(this.uiScale, this.uiScale);
        int viewMouseX = this.toViewX(mouseX);
        int viewMouseY = this.toViewY(mouseY);

        // 两块玻璃面板：柔和投影 + 半透明渐变遮罩（不再是纯色）。
        this.drawGlassPanel(graphics, this.navX, this.navY, this.navW, this.navH,
            NAV_TOP, NAV_BOTTOM);
        this.drawGlassPanel(graphics, this.contentX, this.contentY, this.contentW,
            this.contentH, PANEL_TOP, PANEL_BOTTOM);

        this.drawTopBar(graphics, viewMouseX, viewMouseY);
        this.drawNav(graphics, viewMouseX, viewMouseY);
        this.drawContent(graphics, viewMouseX, viewMouseY);
        this.drawFooter(graphics, viewMouseX, viewMouseY);
        rootPose.popMatrix();
    }

    private void updateUiScale() {
        if (this.width <= 0 || this.height <= 0) {
            this.uiScale = 1.0f;
            this.viewWidth = Math.max(1, this.width);
            this.viewHeight = Math.max(1, this.height);
            return;
        }
        float sx = this.width / MIN_VIEW_WIDTH;
        float sy = this.height / MIN_VIEW_HEIGHT;
        this.uiScale = Math.max(0.1f, Math.min(1.0f, Math.min(sx, sy)));
        this.viewWidth = Math.max(1, (int) Math.ceil(this.width / this.uiScale));
        this.viewHeight = Math.max(1, (int) Math.ceil(this.height / this.uiScale));
    }

    private int toViewX(double x) {
        return (int) Math.round(x / this.uiScale);
    }

    private int toViewY(double y) {
        return (int) Math.round(y / this.uiScale);
    }

    private void layout() {
        this.updateUiScale();
        this.navW = Math.clamp(this.viewWidth / 6, 140, 200);
        this.navX = MARGIN;
        this.navY = MARGIN;
        this.navH = Math.max(60, this.viewHeight - 2 * MARGIN);

        this.searchX = this.navX + PANEL_PADDING;
        this.searchW = Math.max(60, this.navW - 2 * PANEL_PADDING);
        this.searchH = SEARCH_HEIGHT;
        this.searchY = this.navY + PANEL_PADDING + BRAND_HEIGHT;

        this.contentX = this.navX + this.navW + PANEL_GAP;
        this.contentY = MARGIN;
        this.contentW = Math.max(160, this.viewWidth - this.contentX - MARGIN);
        this.contentH = Math.max(80, this.viewHeight - 2 * MARGIN);
        this.listBottom = this.contentY + this.contentH - PANEL_PADDING - BUTTON_HEIGHT - 14;

        this.closeX = this.contentX + this.contentW - PANEL_PADDING - CLOSE_SIZE;
        this.closeY = this.contentY + PANEL_PADDING - 4;

        this.applyH = BUTTON_HEIGHT;
        this.doneH = BUTTON_HEIGHT;
        this.applyW = this.font.width("Apply") + 36;
        this.doneW = this.font.width(CommonComponents.GUI_DONE) + 36;
        this.doneX = this.contentX + this.contentW - PANEL_PADDING - this.doneW;
        this.doneY = this.contentY + this.contentH - PANEL_PADDING - this.doneH;
        this.applyX = this.doneX - PANEL_GAP - this.applyW;
        this.applyY = this.doneY;

        this.shaderButtonW = Math.min(240, this.contentW - 48);
        this.shaderButtonH = BUTTON_HEIGHT;
        this.shaderButtonX = this.contentX + (this.contentW - this.shaderButtonW) / 2;
        this.shaderButtonY = this.contentY + 78;

        List<Row> shown = this.shownRows();
        if (this.isSupportPage()) {
            int visible = Math.max(0, this.listBottom - this.supportListTop());
            this.maxScroll = Math.max(0,
                this.supportEntries().size() * ROW_PITCH - ROW_GAP - visible);
        } else if (this.isShaderPage()) {
            this.maxScroll = 0;
        } else {
            int visible = Math.max(0, this.listBottom - this.rowsTop());
            this.maxScroll = Math.max(0, shown.size() * ROW_PITCH - ROW_GAP - visible);
        }
        this.scroll = Math.clamp(this.scroll, 0, this.maxScroll);
    }

    private void drawTopBar(GuiGraphicsExtractor graphics, int mouseX, int mouseY) {
        // 搜索框：胶囊圆角 + 聚焦光晕（无硬边框）。
        int radius = this.searchH / 2;
        if (this.searchFocused) {
            roundedRect(graphics, this.searchX - 2, this.searchY - 2,
                this.searchW + 4, this.searchH + 4, radius + 2, alphaMul(ACCENT, 0.22f));
        }
        roundedRect(graphics, this.searchX, this.searchY, this.searchW, this.searchH, radius,
            this.searchFocused ? FIELD_BG_FOCUS : FIELD_BG);

        int iconX = this.searchX + 14;
        int iconY = this.searchY + this.searchH / 2 - 2;
        int iconColor = this.searchFocused ? TEXT : TEXT_DIM;
        roundedRect(graphics, iconX - 4, iconY - 4, 9, 9, 5, iconColor);
        graphics.fill(iconX + 4, iconY + 4, iconX + 8, iconY + 6, iconColor);

        String text = this.search.isEmpty() ? "Search options..." : this.search;
        int textColor = this.search.isEmpty() ? TEXT_MUTED : TEXT;
        int textY = this.searchY + (this.searchH - this.font.lineHeight) / 2;
        graphics.text(this.font, text, this.searchX + 26, textY, textColor);
        if (this.searchFocused && (System.currentTimeMillis() / 500L) % 2L == 0L) {
            int caretX = this.searchX + 26 + this.font.width(text);
            graphics.fill(caretX, this.searchY + 8, caretX + 1,
                this.searchY + this.searchH - 8, TEXT);
        }

        // 右上角：后端名称 + 圆角关闭按钮。
        Component backend = Component.literal("DirectX 12");
        int backendW = this.font.width(backend);
        int backendY = this.closeY + (CLOSE_SIZE - this.font.lineHeight) / 2;
        graphics.text(this.font, backend, this.closeX - 12 - backendW, backendY, ACCENT);

        boolean closeHovered = this.isInside(mouseX, mouseY, this.closeX, this.closeY,
            CLOSE_SIZE, CLOSE_SIZE);
        roundedRect(graphics, this.closeX, this.closeY, CLOSE_SIZE, CLOSE_SIZE,
            CLOSE_SIZE / 2, alphaMul(0xFFFFFFFF, closeHovered ? 0.16f : 0.06f));
        int color = closeHovered ? TEXT : TEXT_DIM;
        int cx = this.closeX + CLOSE_SIZE / 2;
        int cy = this.closeY + CLOSE_SIZE / 2;
        for (int i = 0; i < 8; i++) {
            graphics.fill(cx - 4 + i, cy - 4 + i, cx - 3 + i, cy - 3 + i, color);
            graphics.fill(cx + 3 - i, cy - 4 + i, cx + 4 - i, cy - 3 + i, color);
        }
    }

    private void drawNav(GuiGraphicsExtractor graphics, int mouseX, int mouseY) {
        int x = this.navX + PANEL_PADDING;
        int y = this.navY + PANEL_PADDING;

        // 品牌行：圆角图标 + 名称（无硬分割线，靠留白分层）。
        roundedRect(graphics, x, y + 2, 24, 24, 8, alphaMul(ACCENT, 0.26f));
        roundedRect(graphics, x + 7, y + 9, 10, 10, 3, ACCENT);
        graphics.text(this.font, "DirectXmod", x + 34, y + 3, TEXT);
        graphics.text(this.font, "26.3", x + 34, y + 14, TEXT_DIM);

        boolean chinese = this.isChinese();
        int itemX = this.navX + 10;
        int itemW = this.navW - 20;
        int itemY = this.navItemTop();
        for (Category cat : Category.values()) {
            boolean selected = this.search.isEmpty() && cat == this.category;
            boolean hovered = this.isInside(mouseX, mouseY, itemX, itemY,
                itemW, NAV_ITEM_HEIGHT);
            Anim anim = this.navAnims.computeIfAbsent(cat, key -> new Anim());
            float hover = anim.target(hovered && !selected ? 1f : 0f, ANIM_FAST);
            int bg = selected
                ? alphaMul(ACCENT, 0.16f + 0.06f * hover)
                : alphaMul(0xFFFFFFFF, 0.045f + 0.05f * hover);
            // 胶囊卡片：16px 圆角，选中态用极低透明度底色差而非硬竖条。
            roundedRect(graphics, itemX, itemY, itemW, NAV_ITEM_HEIGHT, 16, bg);
            int textColor = selected ? ACCENT : lerpColor(TEXT_DIM, TEXT, hover);
            graphics.text(this.font, cat.label(chinese), itemX + 14,
                itemY + (NAV_ITEM_HEIGHT - this.font.lineHeight) / 2, textColor);
            itemY += NAV_ITEM_HEIGHT + NAV_ITEM_GAP;
        }
    }

    /** 导航第一项的绘制/命中起点（搜索框下方留白 14px）。 */
    private int navItemTop() {
        return this.searchY + this.searchH + 14;
    }

    /**
     * 选项列表的绘制起点。绘制与鼠标命中必须共用这一个值，
     * 否则状态行占位会让点击区域整体偏移。
     */
    private int rowsTop() {
        int top = this.contentY + HEADER_HEIGHT;
        if (this.options.isRestartRequiredToApplyVideoSettings()) {
            top += 14;
        }
        if (this.showsNgxStatusLine()) {
            top += 14;
        }
        if (this.showsXessStatusLine()) {
            top += 14;
        }
        return top;
    }

    private void drawContent(GuiGraphicsExtractor graphics, int mouseX, int mouseY) {
        // Tab 切换：所有子页统一自右侧缓动滑入（easeOutCubic，220ms）。
        // 首次调用会把动画值初始化为 1（无偏移），之后切 Tab 时由点击逻辑重置为 0。
        this.tabAnim.target(1f, ANIM_NORMAL);
        float slide = 1f - this.tabAnim.value();
        int shift = (int) (slide * 16f);
        var pose = graphics.pose();
        pose.pushMatrix();
        pose.translate(shift, 0f);

        if (this.isSupportPage()) {
            this.drawSupportPage(graphics);
            pose.popMatrix();
            return;
        }
        if (this.isShaderPage()) {
            this.drawShaderPage(graphics, mouseX, mouseY);
            pose.popMatrix();
            return;
        }
        List<Row> shown = this.shownRows();
        boolean restart = this.options.isRestartRequiredToApplyVideoSettings();

        int titleX = this.contentX + PANEL_PADDING;
        Component title = this.search.isEmpty()
            ? this.category.label(this.isChinese())
            : Component.literal("Search: " + this.search);
        graphics.text(this.font, title, titleX, this.contentY + 20, TEXT);

        int statusY = this.contentY + 34;
        if (restart) {
            graphics.text(this.font, Component.translatable("options.restartRequired"),
                titleX, statusY, 0xFFFFD37A);
            statusY += 14;
        }
        if (this.showsNgxStatusLine()) {
            graphics.text(this.font, Component.literal(this.ngxStatusLine()),
                titleX, statusY, TEXT_DIM);
            statusY += 14;
        }
        if (this.showsXessStatusLine()) {
            graphics.text(this.font, Component.literal(this.xessStatusLine()),
                titleX, statusY, TEXT_DIM);
        }

        int rowTop = this.rowsTop();
        int rowX = this.contentX + 12;
        int rowW = this.contentW - 24;
        int rowRight = rowX + rowW;

        graphics.enableScissor(this.contentX, rowTop, this.contentX + this.contentW,
            this.listBottom);
        for (int i = 0; i < shown.size(); i++) {
            Row row = shown.get(i);
            int y = rowTop + i * ROW_PITCH - this.scroll;
            if (y + ROW_HEIGHT <= rowTop || y >= this.listBottom) {
                continue;
            }
            boolean hovered = this.isInside(mouseX, mouseY, rowX, Math.max(y, rowTop),
                rowW, ROW_HEIGHT) && mouseY >= rowTop && mouseY < this.listBottom;
            this.drawRow(graphics, row, rowX, y, rowRight, hovered);
        }
        graphics.disableScissor();

        pose.popMatrix();

        this.drawScrollBar(graphics, rowTop);
    }

    /** 右侧竖直滚动条（选项列表与 DX 支持页共用）：圆角轨道 + 圆角滑块。 */
    private void drawScrollBar(GuiGraphicsExtractor graphics, int barTop) {
        if (this.maxScroll <= 0) {
            return;
        }
        int barW = 6;
        int barX = this.contentX + this.contentW - barW - 6;
        int barHeight = Math.max(10, this.listBottom - barTop);
        roundedRect(graphics, barX, barTop, barW, barHeight, barW / 2, 0x1FFFFFFF);
        int thumbHeight = Math.max(24, barHeight * barHeight / (barHeight + this.maxScroll));
        int thumbY = barTop + (barHeight - thumbHeight) * this.scroll / this.maxScroll;
        roundedRect(graphics, barX, thumbY, barW, thumbHeight, barW / 2, 0x99FFFFFF);
    }

    // ------------------------------------------------------------------
    // 玻璃面板 / 圆角 / 缓动 基础绘制
    // ------------------------------------------------------------------

    /** 一块带柔和投影的玻璃面板（顶部到自身底部的半透明渐变）。 */
    private void drawGlassPanel(GuiGraphicsExtractor graphics, int x, int y, int w, int h,
                                int topColor, int bottomColor) {
        roundedRect(graphics, x - 2, y + 6, w + 4, h, PANEL_RADIUS + 4, SHADOW);
        roundedGradient(graphics, x, y, w, h, PANEL_RADIUS, topColor, bottomColor);
    }

    private static void roundedRect(GuiGraphicsExtractor graphics, int x, int y, int w, int h,
                                    int radius, int color) {
        roundedGradient(graphics, x, y, w, h, radius, color, color);
    }

    /**
     * 行扫描绘制抗锯齿大圆角矩形（可选纵向渐变）。
     * 每行按圆弧内缩，边缘不足 1px 的列用低 alpha 叠画羽化，避免像素锯齿。
     */
    private static void roundedGradient(GuiGraphicsExtractor graphics, int x, int y, int w,
                                        int h, int radius, int topColor, int bottomColor) {
        if (w <= 0 || h <= 0) {
            return;
        }
        int r = Math.min(radius, Math.min(w / 2, h / 2));
        float invH = h > 1 ? 1f / (h - 1) : 0f;
        for (int row = 0; row < h; row++) {
            int color = topColor == bottomColor
                ? topColor
                : lerpColor(topColor, bottomColor, row * invH);
            float inset = 0f;
            if (row < r) {
                float dy = r - (row + 0.5f);
                inset = r - (float) Math.sqrt(Math.max(0f, (float) r * r - dy * dy));
            } else if (row >= h - r) {
                float dy = (row + 0.5f) - (h - r);
                inset = r - (float) Math.sqrt(Math.max(0f, (float) r * r - dy * dy));
            }
            int ix = (int) Math.floor(inset);
            float frac = inset - ix;
            int left = x + ix;
            int right = x + w - ix;
            if (right <= left) {
                continue;
            }
            if (frac > 0.02f) {
                float coverage = 1f - frac;
                graphics.fill(left, y + row, left + 1, y + row + 1, alphaMul(color, coverage));
                graphics.fill(right - 1, y + row, right, y + row + 1, alphaMul(color, coverage));
                left += 1;
                right -= 1;
            }
            if (right > left) {
                graphics.fill(left, y + row, right, y + row + 1, color);
            }
        }
    }

    private static int alphaMul(int color, float factor) {
        int a = (int) (((color >>> 24) & 0xFF) * Math.clamp(factor, 0f, 1f));
        return (a << 24) | (color & 0xFFFFFF);
    }

    private static int lerpColor(int from, int to, float t) {
        float f = Math.clamp(t, 0f, 1f);
        int a = (int) (((from >>> 24) & 0xFF) + (((to >>> 24) & 0xFF) - ((from >>> 24) & 0xFF)) * f);
        int r = (int) (((from >> 16) & 0xFF) + (((to >> 16) & 0xFF) - ((from >> 16) & 0xFF)) * f);
        int g = (int) (((from >> 8) & 0xFF) + (((to >> 8) & 0xFF) - ((from >> 8) & 0xFF)) * f);
        int b = (int) ((from & 0xFF) + ((to & 0xFF) - (from & 0xFF)) * f);
        return (a << 24) | (r << 16) | (g << 8) | b;
    }

    private static float easeOutCubic(float t) {
        float f = 1f - Math.clamp(t, 0f, 1f);
        return 1f - f * f * f;
    }

    /** 150-300ms 缓动动画值（easeOutCubic），用于 Tab / 悬停 / 滑块等交互。 */
    private static final class Anim {
        private float value;
        private float target;
        private float from;
        private long startNanos;
        private long durationNanos;
        private boolean initialized;

        /** 设定目标并返回当前缓动值；目标不变时不会重置计时。 */
        float target(float newTarget, long duration) {
            this.durationNanos = Math.max(1L, duration);
            if (!this.initialized) {
                this.value = newTarget;
                this.from = newTarget;
                this.target = newTarget;
                this.initialized = true;
                return this.value;
            }
            if (Math.abs(newTarget - this.target) > 1e-4f) {
                this.from = this.value;
                this.target = newTarget;
                this.startNanos = System.nanoTime();
            }
            return this.value();
        }

        /** 立刻把当前值设为 target（用于从 0 开始的入场动画）。 */
        void snap(float value) {
            this.value = value;
            this.from = value;
            this.target = value;
            this.startNanos = System.nanoTime();
            this.initialized = true;
        }

        float value() {
            if (!this.initialized) {
                return 0f;
            }
            long elapsed = System.nanoTime() - this.startNanos;
            if (elapsed >= this.durationNanos || this.from == this.target) {
                this.value = this.target;
                return this.value;
            }
            float t = (float) elapsed / this.durationNanos;
            this.value = this.from + (this.target - this.from) * easeOutCubic(t);
            return this.value;
        }
    }

    // ------------------------------------------------------------------
    // DX 支持页：读取显卡的 DX12 / DX12 Ultimate 能力并逐项展示
    // ------------------------------------------------------------------

    private boolean isSupportPage() {
        return this.search.isEmpty() && this.category == Category.DX_SUPPORT;
    }

    private boolean isShaderPage() {
        return this.search.isEmpty() && this.category == Category.SHADERS;
    }

    private void drawShaderPage(GuiGraphicsExtractor graphics, int mouseX, int mouseY) {
        boolean chinese = this.isChinese();
        int centerX = this.contentX + this.contentW / 2;
        int titleX = this.contentX + PANEL_PADDING;
        graphics.text(this.font, this.category.label(chinese), titleX, this.contentY + 20, TEXT);

        ShaderPackManager manager = ShaderPackManager.getInstance();
        ShaderPack pack = manager.activePack();
        String status;
        if (!manager.isEnabled() || pack == null) {
            status = chinese ? "光影：已关闭" : "Shaders: Disabled";
        } else {
            status = (chinese ? "当前光影：" : "Active pack: ") + pack.displayName()
                + "  (" + pack.manifest().passes().size() + (chinese ? " 个 pass)" : " passes)");
        }
        graphics.text(this.font, Component.literal(status), titleX, this.contentY + 34,
            manager.isEnabled() && pack != null ? ACCENT : TEXT_DIM);

        this.drawButton(graphics, this.shaderAnim,
            chinese ? "打开光影设置…" : "Open Shader Pack Settings...",
            this.shaderButtonX, this.shaderButtonY, this.shaderButtonW, this.shaderButtonH,
            this.isInside(mouseX, mouseY, this.shaderButtonX, this.shaderButtonY,
                this.shaderButtonW, this.shaderButtonH));

        String hint = chinese
            ? "光影包（.zip）放在 shaderpacks/ 目录，支持 Iris 风格的 shaders.properties。"
            : "Shader packs (.zip) live in shaderpacks/ and use Iris-style shaders.properties.";
        int y = this.shaderButtonY + this.shaderButtonH + 12;
        for (String line : this.wrapText(hint, Math.max(80, this.contentW - 20))) {
            graphics.centeredText(this.font, Component.literal(line), centerX, y, TEXT_DIM);
            y += this.font.lineHeight + 1;
        }
    }

    /** 跟随游戏语言：zh* 显示中文，其余显示英文。 */
    private boolean isChinese() {
        String code = this.minecraft.getLanguageManager().getSelected();
        return code != null && code.toLowerCase(Locale.ROOT).startsWith("zh");
    }

    private Capabilities capabilities() {
        if (this.capabilityCache == null) {
            this.capabilityCache = Capabilities.load();
        }
        return this.capabilityCache;
    }

    private String supportHeadline() {
        boolean chinese = this.isChinese();
        Capabilities caps = this.capabilities();
        if (!caps.available) {
            if ("DX12".equals(caps.backend)) {
                return chinese ? "无法读取 DirectX 12 能力信息。"
                    : "Unable to read DirectX 12 capability information.";
            }
            return chinese
                ? "当前未运行在 DirectX 12 后端（" + caps.backend + "），无法读取 DX12 特性。"
                : "DirectX 12 backend is not active (" + caps.backend
                    + "); DX12 features are unavailable.";
        }
        if (caps.fullySupportsUltimate()) {
            return chinese ? "恭喜你！你的显卡完全支持 DX12 的所有特性！"
                : "Congratulations! Your GPU fully supports all DirectX 12 features!";
        }
        return chinese
            ? "你的显卡支持到 DirectX " + caps.versionLabel() + "，部分 DX12 Ultimate 特性不可用。"
            : "Your GPU supports up to DirectX " + caps.versionLabel()
                + "; some DX12 Ultimate features are unavailable.";
    }

    private List<String> supportHeadlineLines() {
        return this.wrapText(this.supportHeadline(), Math.max(80, this.contentW - 20));
    }

    /** 标题 + 结论 + 显卡名占用的高度。 */
    private int supportHeaderHeight() {
        Capabilities caps = this.capabilities();
        int height = 38;
        height += this.supportHeadlineLines().size() * (this.font.lineHeight + 1);
        if (caps.available && !caps.adapter.isEmpty()) {
            height += this.font.lineHeight + 4;
        }
        return height + 6;
    }

    private int supportListTop() {
        return Math.min(this.contentY + this.supportHeaderHeight(),
            this.contentY + this.contentH);
    }

    private List<SupportEntry> supportEntries() {
        Capabilities caps = this.capabilities();
        boolean chinese = this.isChinese();
        List<SupportEntry> entries = new ArrayList<>();
        if (!caps.available) {
            return entries;
        }
        entries.add(SupportEntry.header(chinese ? "Direct3D 版本" : "Direct3D Versions"));
        entries.add(SupportEntry.feature("DirectX 12 (FL 11_0)", "",
            caps.featureLevel() >= 110));
        entries.add(SupportEntry.feature("DirectX 12.1 (FL 12_1)", "",
            caps.featureLevel() >= 121));
        entries.add(SupportEntry.feature("DirectX 12.2 Ultimate (FL 12_2)", "",
            caps.featureLevel() >= 122));

        entries.add(SupportEntry.header("DX12 Ultimate"));
        entries.add(SupportEntry.feature("DirectX Raytracing (DXR) 1.0", "",
            caps.raytracingTier >= 10));
        entries.add(SupportEntry.feature("DirectX Raytracing (DXR) 1.1", "",
            caps.raytracingTier >= 11));
        entries.add(SupportEntry.feature("DirectX Raytracing (DXR) 1.2", "",
            caps.raytracingTier >= 12));
        entries.add(SupportEntry.feature(chinese ? "网格着色器 Mesh Shader" : "Mesh Shader",
            caps.meshShaderTier > 0 ? "Tier 1" : "-", caps.meshShaderTier > 0));
        entries.add(SupportEntry.feature(
            chinese ? "可变速率着色 VRS" : "Variable Rate Shading (VRS)",
            caps.vrsTier > 0 ? "Tier " + caps.vrsTier : "-", caps.vrsTier > 0));
        entries.add(SupportEntry.feature(
            chinese ? "采样器反馈 Sampler Feedback" : "Sampler Feedback",
            caps.samplerFeedbackTier >= 100 ? "1.0"
                : caps.samplerFeedbackTier >= 90 ? "0.9" : "-",
            caps.samplerFeedbackTier > 0));

        entries.add(SupportEntry.header(chinese ? "本模组光追管线" : "Mod RT Pipeline"));
        entries.add(SupportEntry.feature("BLAS / TLAS / RTPSO / DispatchRays", "",
            caps.device5));
        return entries;
    }

    private void drawSupportPage(GuiGraphicsExtractor graphics) {
        boolean chinese = this.isChinese();
        Capabilities caps = this.capabilities();
        int centerX = this.contentX + this.contentW / 2;

        graphics.text(this.font, this.category.label(chinese),
            this.contentX + PANEL_PADDING, this.contentY + 20, TEXT);

        int color = !caps.available ? 0xFFE05C5C
            : caps.fullySupportsUltimate() ? 0xFF7ED957 : 0xFFFFD37A;
        int y = this.contentY + 38;
        for (String line : this.supportHeadlineLines()) {
            graphics.centeredText(this.font, Component.literal(line), centerX, y, color);
            y += this.font.lineHeight + 1;
        }
        if (caps.available && !caps.adapter.isEmpty()) {
            graphics.centeredText(this.font,
                Component.literal((chinese ? "显卡：" : "GPU: ") + caps.adapter),
                centerX, y + 3, TEXT_DIM);
        }

        int listTop = this.supportListTop();
        int listBottom = this.listBottom;
        int rowX = this.contentX + 12;
        int rowRight = rowX + this.contentW - 24;
        List<SupportEntry> entries = this.supportEntries();

        graphics.enableScissor(this.contentX, listTop, this.contentX + this.contentW, listBottom);
        for (int i = 0; i < entries.size(); i++) {
            int rowY = listTop + i * ROW_PITCH - this.scroll;
            if (rowY + ROW_HEIGHT <= listTop || rowY >= listBottom) {
                continue;
            }
            this.drawSupportEntry(graphics, entries.get(i), rowX, rowY, rowRight);
        }
        graphics.disableScissor();

        this.drawScrollBar(graphics, listTop);
    }

    private void drawSupportEntry(GuiGraphicsExtractor graphics, SupportEntry entry,
                                  int x, int y, int rowRight) {
        int textY = y + (ROW_HEIGHT - this.font.lineHeight) / 2;
        if (entry.header()) {
            graphics.text(this.font, entry.label(), x + CONTROL_RIGHT_PADDING, textY, TEXT_DIM);
            return;
        }
        roundedRect(graphics, x, y, rowRight - x, ROW_HEIGHT, ROW_RADIUS, ROW_BG);
        graphics.text(this.font, entry.label(), x + CONTROL_RIGHT_PADDING, textY, TEXT);

        int controlRight = rowRight - CONTROL_RIGHT_PADDING;
        int iconColor = entry.supported() ? 0xFF7ED957 : 0xFFE05C5C;
        int iconX = controlRight - 8;
        this.drawStatusIcon(graphics, iconX, y + (ROW_HEIGHT - 8) / 2, entry.supported(),
            iconColor);
        if (!entry.value().isEmpty()) {
            graphics.text(this.font, entry.value(),
                iconX - 6 - this.font.width(entry.value()), textY, TEXT_DIM);
        }
    }

    /** 手绘 8×8 对勾/叉号（默认字体不含 U+2713/U+2717 字形）。 */
    private void drawStatusIcon(GuiGraphicsExtractor graphics, int x, int y, boolean ok,
                                int color) {
        if (ok) {
            graphics.fill(x, y + 4, x + 2, y + 6, color);
            graphics.fill(x + 2, y + 6, x + 4, y + 8, color);
            graphics.fill(x + 4, y + 4, x + 6, y + 6, color);
            graphics.fill(x + 6, y + 2, x + 8, y + 4, color);
            return;
        }
        graphics.fill(x, y, x + 2, y + 2, color);
        graphics.fill(x + 2, y + 2, x + 4, y + 4, color);
        graphics.fill(x + 4, y + 4, x + 6, y + 6, color);
        graphics.fill(x + 6, y + 6, x + 8, y + 8, color);
        graphics.fill(x + 6, y, x + 8, y + 2, color);
        graphics.fill(x + 4, y + 2, x + 6, y + 4, color);
        graphics.fill(x + 2, y + 4, x + 4, y + 6, color);
        graphics.fill(x, y + 6, x + 2, y + 8, color);
    }

    /** 按像素宽度折行；中文按字符断行，英文优先在空格处断行。 */
    private List<String> wrapText(String text, int maxWidth) {
        List<String> lines = new ArrayList<>();
        StringBuilder line = new StringBuilder();
        int lastSpace = -1;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            line.append(c);
            if (c == ' ') {
                lastSpace = line.length() - 1;
            }
            if (line.length() > 1 && this.font.width(line.toString()) > maxWidth) {
                if (lastSpace > 0) {
                    String head = line.substring(0, lastSpace);
                    String tail = line.substring(lastSpace + 1);
                    lines.add(head);
                    line.setLength(0);
                    line.append(tail);
                    lastSpace = tail.indexOf(' ');
                } else {
                    line.deleteCharAt(line.length() - 1);
                    lines.add(line.toString());
                    line.setLength(0);
                    line.append(c);
                }
            }
        }
        if (!line.isEmpty()) {
            lines.add(line.toString());
        }
        return lines.isEmpty() ? List.of("") : lines;
    }

    private void drawRow(GuiGraphicsExtractor graphics, Row row, int x, int y,
                         int rowRight, boolean hovered) {
        boolean enabled = row.enabled();
        // 悬停缓动（160ms）：整行底色在极低透明度的两层之间平滑过渡。
        float hover = row.hoverAnim.target(hovered && enabled ? 1f : 0f, ANIM_FAST);
        roundedRect(graphics, x, y, rowRight - x, ROW_HEIGHT, ROW_RADIUS,
            lerpColor(ROW_BG, ROW_BG_HOVER, hover));

        int textY = y + (ROW_HEIGHT - this.font.lineHeight) / 2;
        graphics.text(this.font, row.label, x + CONTROL_RIGHT_PADDING, textY,
            enabled ? TEXT : TEXT_MUTED);

        int controlRight = rowRight - CONTROL_RIGHT_PADDING;
        switch (row.kind) {
            case READONLY -> {
                Component value = backendLabel();
                graphics.text(this.font, value, controlRight - this.font.width(value), textY,
                    TEXT_DIM);
            }
            case BOOLEAN -> this.drawSwitch(graphics, row, controlRight, y, enabled);
            case CYCLE -> {
                // 值做成胶囊 chip，用极低透明度底色差表达可点击，而非描边。
                Component value = row.valueText();
                int vw = this.font.width(value);
                int chipH = 22;
                int padX = 10;
                int chipW = vw + padX * 2;
                int chipX = controlRight - chipW;
                int chipY = y + (ROW_HEIGHT - chipH) / 2;
                int chipBg = enabled
                    ? alphaMul(0xFFFFFFFF, 0.07f + 0.06f * hover)
                    : alphaMul(0xFFFFFFFF, 0.04f);
                roundedRect(graphics, chipX, chipY, chipW, chipH, chipH / 2, chipBg);
                graphics.text(this.font, value, chipX + padX, textY,
                    enabled ? TEXT : TEXT_MUTED);
            }
            case SLIDER -> this.drawSlider(graphics, row, controlRight, y, textY, hover,
                enabled);
        }
    }

    /** 滑块：圆角轨道 + 圆角填充 + 圆形 thumb；悬停时整体提亮（缓动），不再瞬间闪现。 */
    private void drawSlider(GuiGraphicsExtractor graphics, Row row, int controlRight, int rowY,
                            int textY, float hover, boolean enabled) {
        Component value = row.valueText();
        int valueW = this.font.width(value);
        int valueX = controlRight - valueW;
        graphics.text(this.font, value, valueX, textY, enabled ? TEXT : TEXT_MUTED);

        int sliderX = valueX - VALUE_GAP - SLIDER_WIDTH;
        int trackY = rowY + (ROW_HEIGHT - SLIDER_TRACK_HEIGHT) / 2;
        float frac = Math.clamp((float) row.sliderFraction(), 0f, 1f);

        int trackColor = enabled ? lerpColor(0x33FFFFFF, 0x5CFFFFFF, hover) : 0x22FFFFFF;
        roundedRect(graphics, sliderX, trackY, SLIDER_WIDTH, SLIDER_TRACK_HEIGHT,
            SLIDER_TRACK_HEIGHT / 2, trackColor);

        int fillW = (int) (frac * SLIDER_WIDTH);
        if (fillW > 0) {
            int fillColor = enabled
                ? lerpColor(alphaMul(ACCENT, 0.6f), ACCENT, hover)
                : alphaMul(ACCENT, 0.35f);
            roundedRect(graphics, sliderX, trackY,
                Math.max(SLIDER_TRACK_HEIGHT, fillW), SLIDER_TRACK_HEIGHT,
                SLIDER_TRACK_HEIGHT / 2, fillColor);
        }

        int travel = SLIDER_WIDTH - SLIDER_THUMB_SIZE;
        int thumbX = sliderX + (int) (frac * travel);
        int thumbY = rowY + (ROW_HEIGHT - SLIDER_THUMB_SIZE) / 2;
        int thumbColor = enabled
            ? lerpColor(alphaMul(TEXT, 0.78f), TEXT, hover)
            : alphaMul(TEXT, 0.5f);
        roundedRect(graphics, thumbX, thumbY, SLIDER_THUMB_SIZE, SLIDER_THUMB_SIZE,
            SLIDER_THUMB_SIZE / 2, thumbColor);
    }

    /** 开关：胶囊轨道 + 圆形 knob，选中时 knob 缓动滑向右侧。 */
    private void drawSwitch(GuiGraphicsExtractor graphics, Row row, int controlRight, int rowY,
                            boolean enabled) {
        boolean checked = (Boolean) row.option.get();
        float t = row.switchAnim.target(checked ? 1f : 0f, ANIM_FAST);
        int x = controlRight - SWITCH_WIDTH;
        int y = rowY + (ROW_HEIGHT - SWITCH_HEIGHT) / 2;
        int trackColor = enabled
            ? lerpColor(0x33FFFFFF, ACCENT, t)
            : alphaMul(0xFFFFFFFF, 0.08f);
        roundedRect(graphics, x, y, SWITCH_WIDTH, SWITCH_HEIGHT, SWITCH_HEIGHT / 2, trackColor);

        int knob = SWITCH_HEIGHT - 6;
        int travel = SWITCH_WIDTH - knob - 6;
        int knobX = x + 3 + (int) (t * travel);
        roundedRect(graphics, knobX, y + 3, knob, knob, knob / 2,
            enabled ? TEXT : alphaMul(TEXT, 0.55f));
    }

    private void drawFooter(GuiGraphicsExtractor graphics, int mouseX, int mouseY) {
        this.drawButton(graphics, this.applyAnim, "Apply", this.applyX, this.applyY,
            this.applyW, this.applyH,
            this.isInside(mouseX, mouseY, this.applyX, this.applyY, this.applyW, this.applyH));
        this.drawButton(graphics, this.doneAnim, CommonComponents.GUI_DONE.getString(),
            this.doneX, this.doneY, this.doneW, this.doneH,
            this.isInside(mouseX, mouseY, this.doneX, this.doneY, this.doneW, this.doneH));
    }

    private void drawButton(GuiGraphicsExtractor graphics, Anim anim, String label, int x,
                            int y, int w, int h, boolean hovered) {
        float hover = anim.target(hovered ? 1f : 0f, ANIM_FAST);
        int radius = Math.min(PANEL_RADIUS, h / 2);
        int bg = lerpColor(alphaMul(0xFFFFFFFF, 0.10f + 0.05f * hover), ACCENT, hover);
        roundedRect(graphics, x, y, w, h, radius, bg);
        int textColor = lerpColor(TEXT, 0xFF0A0F14, hover);
        graphics.centeredText(this.font, label, x + w / 2,
            y + (h - this.font.lineHeight) / 2, textColor);
    }

    // ------------------------------------------------------------------
    // 鼠标 / 键盘
    // ------------------------------------------------------------------

    @Override
    public boolean mouseClicked(MouseButtonEvent event, boolean doubleClick) {
        double mx = event.x() / this.uiScale;
        double my = event.y() / this.uiScale;
        if (event.button() != 1) {
            return super.mouseClicked(event, doubleClick);
        }
        if (this.isInside(mx, my, this.searchX, this.searchY, this.searchW, this.searchH)) {
            this.searchFocused = true;
            return true;
        }
        this.searchFocused = false;

        if (this.isInside(mx, my, this.closeX, this.closeY, CLOSE_SIZE, CLOSE_SIZE)) {
            this.onClose();
            return true;
        }
        if (this.isInside(mx, my, this.applyX, this.applyY, this.applyW, this.applyH)) {
            this.options.save();
            return true;
        }
        if (this.isInside(mx, my, this.doneX, this.doneY, this.doneW, this.doneH)) {
            this.onClose();
            return true;
        }

        // 左侧导航
        int navItemX = this.navX + 10;
        int navItemW = this.navW - 20;
        int navItemY = this.navItemTop();
        if (this.search.isEmpty()
            && mx >= navItemX && mx < navItemX + navItemW) {
            for (Category cat : Category.values()) {
                if (my >= navItemY && my < navItemY + NAV_ITEM_HEIGHT) {
                    if (cat != this.category) {
                        // 内容区从右侧缓动滑入（220ms）。
                        this.tabAnim.snap(0f);
                        this.tabAnim.target(1f, ANIM_NORMAL);
                    }
                    this.category = cat;
                    this.scroll = 0;
                    this.playClick();
                    if (cat == Category.SHADERS) {
                        this.minecraft.setScreenAndShow(new Dx12ShaderPackScreen(this));
                    }
                    return true;
                }
                navItemY += NAV_ITEM_HEIGHT + NAV_ITEM_GAP;
            }
        }

        if (this.isShaderPage() && this.isInside(mx, my, this.shaderButtonX,
            this.shaderButtonY, this.shaderButtonW, this.shaderButtonH)) {
            this.minecraft.setScreenAndShow(new Dx12ShaderPackScreen(this));
            return true;
        }

        Row row = this.rowAt(mx, my);
        if (row == null || !row.enabled()) {
            return true;
        }
        switch (row.kind) {
            case BOOLEAN -> {
                row.setValue(!(Boolean) row.option.get());
                this.playClick();
            }
            case CYCLE -> {
                row.cycle(!this.minecraft.hasShiftDown());
                this.playClick();
            }
            case SLIDER -> {
                int sliderX = row.sliderX();
                if (mx >= sliderX && mx < sliderX + SLIDER_WIDTH) {
                    this.draggingRow = row;
                    row.setValueFromMouse(mx);
                }
            }
            default -> {
            }
        }
        return true;
    }

    @Override
    public boolean mouseDragged(MouseButtonEvent event, double dx, double dy) {
        if (this.draggingRow != null && event.button() == 1) {
            this.draggingRow.setValueFromMouse(event.x() / this.uiScale);
            return true;
        }
        return super.mouseDragged(event, dx, dy);
    }

    @Override
    public boolean mouseReleased(MouseButtonEvent event) {
        if (this.draggingRow != null) {
            this.draggingRow = null;
            this.options.save();
            return true;
        }
        return super.mouseReleased(event);
    }

    @Override
    public boolean mouseScrolled(double x, double y, double scrollX, double scrollY) {
        double vx = x / this.uiScale;
        double vy = y / this.uiScale;
        if (vx >= this.contentX && vx < this.contentX + this.contentW
            && vy >= this.contentY && vy < this.contentY + this.contentH) {
            this.scroll = Math.clamp(this.scroll - (int) Math.signum(scrollY) * ROW_PITCH,
                0, this.maxScroll);
            return true;
        }
        return super.mouseScrolled(x, y, scrollX, scrollY);
    }

    @Override
    public boolean keyPressed(KeyEvent event) {
        if (this.searchFocused) {
            if (event.isEscape()) {
                this.search = "";
                this.searchFocused = false;
                this.scroll = 0;
                return true;
            }
            if (event.key() == 259) {
                if (!this.search.isEmpty()) {
                    this.search = this.search.substring(0, this.search.length() - 1);
                    this.scroll = 0;
                }
                return true;
            }
            if (event.key() == 257 || event.key() == 335) {
                this.searchFocused = false;
                return true;
            }
        }
        return super.keyPressed(event);
    }

    @Override
    public boolean charTyped(CharacterEvent event) {
        if (this.searchFocused && event.isAllowedChatCharacter()) {
            this.search += event.codepointAsString();
            this.scroll = 0;
            return true;
        }
        return super.charTyped(event);
    }

    // ------------------------------------------------------------------
    // 行数据
    // ------------------------------------------------------------------

    private List<Row> shownRows() {
        if (this.search.isBlank()) {
            return this.allRows.stream().filter(row -> row.category == this.category).toList();
        }
        String query = this.search.toLowerCase(Locale.ROOT);
        return this.allRows.stream()
            .filter(row -> row.label.toLowerCase(Locale.ROOT).contains(query))
            .toList();
    }

    private Row rowAt(double mouseX, double mouseY) {
        int rowTop = this.rowsTop();
        int rowX = this.contentX + 12;
        int rowW = this.contentW - 24;
        if (mouseX < rowX || mouseX >= rowX + rowW
            || mouseY < rowTop || mouseY >= this.listBottom) {
            return null;
        }
        List<Row> shown = this.shownRows();
        for (int i = 0; i < shown.size(); i++) {
            int y = rowTop + i * ROW_PITCH - this.scroll;
            if (mouseY >= y && mouseY < y + ROW_HEIGHT) {
                return shown.get(i);
            }
        }
        return null;
    }

    private boolean isInside(double mx, double my, int x, int y, int w, int h) {
        return mx >= x && mx < x + w && my >= y && my < y + h;
    }

    private void playClick() {
        this.minecraft.getSoundManager().play(
            net.minecraft.client.resources.sounds.SimpleSoundInstance.forUI(
                net.minecraft.sounds.SoundEvents.UI_BUTTON_CLICK, 1.0F));
    }

    private final class Row {
        private final OptionInstance<?> option;
        private final Category category;
        private final Kind kind;
        private final String label;

        private AbstractWidget probe;
        private Object probeValue;
        /** 悬停缓动（行底色）。 */
        private final Anim hoverAnim = new Anim();
        /** 开关 knob 的位置缓动。 */
        private final Anim switchAnim = new Anim();

        private Row(OptionInstance<?> option, Category category) {
            this.option = option;
            this.category = category;
            this.kind = this.classify();
            this.label = option.toString();
        }

        private Kind classify() {
            if (this.option == Dx12VideoSettingsScreen.this.options.preferredGraphicsBackend()) {
                return Kind.READONLY;
            }
            if (this.option.get() instanceof Boolean) {
                return Kind.BOOLEAN;
            }
            OptionInstance.ValueSet<?> values = this.option.values();
            if (values instanceof OptionInstance.CycleableValueSet<?>) {
                return Kind.CYCLE;
            }
            if (values instanceof OptionInstance.SliderableValueSet<?>) {
                return Kind.SLIDER;
            }
            return Kind.CYCLE;
        }

        private boolean enabled() {
            if (this.kind == Kind.READONLY) {
                return false;
            }
            if (this.option == Dx12VideoSettingsScreen.this.options.maxAnisotropyBit()) {
                return Dx12VideoSettingsScreen.this.options.textureFiltering().get()
                    == TextureFilteringMethod.ANISOTROPIC;
            }
            // 渲染缩放：DLSS 超分开启时由质量档位决定；仅 Custom 档可手动调。
            // XeSS 没有自定义档，开启时渲染缩放始终由质量档位决定。
            if (this.option == Dx12VideoSettingsScreen.this.renderScaleOption) {
                if (Dx12VideoSettingsScreen.this.xessSrOption.get() == 1) {
                    return false;
                }
                return Dx12VideoSettingsScreen.this.dlssSrOption.get() != 1
                    || Dx12VideoSettingsScreen.this.dlssQualityOption.get() == 5;
            }
            // DLSS / XeSS 超分开启时 blit 直接使用超分输出，双线性/CAS 不再参与。
            if (this.option == Dx12VideoSettingsScreen.this.upscaleModeOption) {
                return Dx12VideoSettingsScreen.this.dlssSrOption.get() != 1
                    && Dx12VideoSettingsScreen.this.xessSrOption.get() != 1;
            }
            // 锐化强度仅在上采样模式为 CAS 时生效。
            if (this.option == Dx12VideoSettingsScreen.this.upscaleSharpnessOption) {
                return Dx12VideoSettingsScreen.this.dlssSrOption.get() != 1
                    && Dx12VideoSettingsScreen.this.xessSrOption.get() != 1
                    && Dx12VideoSettingsScreen.this.upscaleModeOption.get() == 1;
            }
            // 质量档 / 渲染预设只在 DLSS 超分开启时可调。
            if (this.option == Dx12VideoSettingsScreen.this.dlssQualityOption
                || this.option == Dx12VideoSettingsScreen.this.dlssPresetOption) {
                return Dx12VideoSettingsScreen.this.dlssSrOption.get() == 1;
            }
            // XeSS 质量档只在 XeSS 超分开启时可调。
            if (this.option == Dx12VideoSettingsScreen.this.xessQualityOption) {
                return Dx12VideoSettingsScreen.this.xessSrOption.get() == 1;
            }
            // 生成帧数量只在 DLSS-G 开启时可调。
            if (this.option == Dx12VideoSettingsScreen.this.dlssFgFramesOption) {
                return Dx12VideoSettingsScreen.this.dlssFgOption.get() == 1;
            }
            // DLSS-G 需要 DLSS 超分，且与 XeSS 超分不能同时启用。
            if (this.option == Dx12VideoSettingsScreen.this.dlssFgOption) {
                return Dx12VideoSettingsScreen.this.xessSrOption.get() != 1;
            }
            // 自研插帧与 DLSS-G 互斥。
            if (this.option == Dx12VideoSettingsScreen.this.frameGenOption) {
                return Dx12VideoSettingsScreen.this.dlssFgOption.get() != 1;
            }
            // 插值权重仅在自研插帧开启（且 DLSS-G 关闭）时生效。
            if (this.option == Dx12VideoSettingsScreen.this.frameGenStrengthOption) {
                return Dx12VideoSettingsScreen.this.frameGenOption.get() == 1
                    && Dx12VideoSettingsScreen.this.dlssFgOption.get() != 1;
            }
            // LOD 距离与精度只在远视距 LOD 开启时可调。
            if (this.option == Dx12VideoSettingsScreen.this.lodDistanceOption
                || this.option == Dx12VideoSettingsScreen.this.lodQualityOption) {
                return Dx12VideoSettingsScreen.this.lodEnabledOption.get() == 1;
            }
            return true;
        }

        /**
         * 借用原版控件生成"当前值"的本地化文本，再裁掉前缀的选项名，
         * 这样不需要自己维护每种选项的格式化逻辑。
         */
        private Component valueText() {
            Object current = this.option.get();
            if (this.probe == null || !Objects.equals(this.probeValue, current)) {
                this.probe = this.option.createButton(
                    Dx12VideoSettingsScreen.this.options, 0, 0, 100);
                this.probeValue = current;
            }
            String message = this.probe.getMessage().getString();
            return Component.literal(stripCaption(message, this.label));
        }

        private int sliderX() {
            int controlRight = Dx12VideoSettingsScreen.this.contentX
                + Dx12VideoSettingsScreen.this.contentW - 12 - CONTROL_RIGHT_PADDING;
            int valueW = Dx12VideoSettingsScreen.this.font.width(this.valueText());
            return controlRight - valueW - VALUE_GAP - SLIDER_WIDTH;
        }

        @SuppressWarnings("rawtypes")
        private double sliderFraction() {
            OptionInstance.SliderableValueSet values =
                (OptionInstance.SliderableValueSet) this.option.values();
            return values.toSliderValue(this.option.get());
        }

        @SuppressWarnings({"rawtypes", "unchecked"})
        private void setValueFromMouse(double mouseX) {
            double fraction = Math.clamp((mouseX - this.sliderX()) / (double) SLIDER_WIDTH,
                0.0, 1.0);
            OptionInstance.SliderableValueSet values =
                (OptionInstance.SliderableValueSet) this.option.values();
            this.setValue(values.fromSliderValue(fraction));
        }

        @SuppressWarnings({"rawtypes", "unchecked"})
        private void setValue(Object value) {
            ((OptionInstance) this.option).set(value);
            this.probeValue = null;
        }

        private void cycle(boolean backwards) {
            Object current = this.option.get();
            OptionInstance.ValueSet<?> values = this.option.values();
            if (values instanceof OptionInstance.CycleableValueSet<?> cycleable) {
                List<?> list = cycleable.valueListSupplier().getSelectedList();
                int index = list.indexOf(current);
                if (index < 0 || list.isEmpty()) {
                    return;
                }
                int next = backwards
                    ? (index - 1 + list.size()) % list.size()
                    : (index + 1) % list.size();
                this.setValue(list.get(next));
                return;
            }
            if (values instanceof OptionInstance.SliderableValueSet) {
                @SuppressWarnings("rawtypes")
                OptionInstance.SliderableValueSet sliderable =
                    (OptionInstance.SliderableValueSet) values;
                Optional<?> next = backwards ? sliderable.previous(current)
                    : sliderable.next(current);
                next.ifPresent(this::setValue);
            }
        }
    }

    private enum Kind {
        BOOLEAN, CYCLE, SLIDER, READONLY
    }

    private enum Category {
        DISPLAY("options.video.display.header", "显示", "Display"),
        QUALITY("options.video.quality.header", "质量", "Quality"),
        UPSCALING(null, "图形增强", "Graphics Enhancements"),
        PREFERENCES("options.video.preferences.header", "偏好", "Preferences"),
        SHADERS(null, "光影", "Shaders"),
        DX_SUPPORT(null, "DX 支持", "DX Support");

        private final String translationKey;
        private final String chineseLabel;
        private final String englishLabel;

        Category(String translationKey, String chineseLabel, String englishLabel) {
            this.translationKey = translationKey;
            this.chineseLabel = chineseLabel;
            this.englishLabel = englishLabel;
        }

        private Component label(boolean chinese) {
            if (this.translationKey == null) {
                return Component.literal(chinese ? this.chineseLabel : this.englishLabel);
            }
            return Component.translatable(this.translationKey);
        }
    }

    /** DX 支持页的一行：分组标题 / 带对勾叉号的能力项。 */
    private record SupportEntry(String label, String value, boolean header, boolean supported) {
        private static SupportEntry header(String label) {
            return new SupportEntry(label, "", true, true);
        }

        private static SupportEntry feature(String label, String value, boolean supported) {
            return new SupportEntry(label, value, false, supported);
        }
    }

    /** 解析 dx12GetCapabilities() 的 "key=value;..." 摘要。 */
    private static final class Capabilities {
        private final boolean available;
        private final String backend;
        private final String adapter;
        private final int featureLevelMajor;
        private final int featureLevelMinor;
        /** 0=不支持 / 10=DXR 1.0 / 11=DXR 1.1 */
        private final int raytracingTier;
        private final boolean device5;
        /** 0=不支持 / 10=Tier 1 */
        private final int meshShaderTier;
        private final int vrsTier;
        /** 0 / 90(0.9) / 100(1.0) */
        private final int samplerFeedbackTier;

        private Capabilities(boolean available, String backend, String adapter,
                             int featureLevelMajor, int featureLevelMinor, int raytracingTier,
                             boolean device5, int meshShaderTier, int vrsTier,
                             int samplerFeedbackTier) {
            this.available = available;
            this.backend = backend;
            this.adapter = adapter;
            this.featureLevelMajor = featureLevelMajor;
            this.featureLevelMinor = featureLevelMinor;
            this.raytracingTier = raytracingTier;
            this.device5 = device5;
            this.meshShaderTier = meshShaderTier;
            this.vrsTier = vrsTier;
            this.samplerFeedbackTier = samplerFeedbackTier;
        }

        private static Capabilities load() {
            String backend = "unknown";
            String adapter = "";
            try {
                var info = RenderSystem.getDevice().getDeviceInfo();
                backend = info.backendName();
                adapter = info.name();
            } catch (Throwable ignored) {
                // 设备信息不可用时保留默认值，下面按"不可用"展示。
            }
            if (!"DX12".equals(backend)) {
                return unavailable(backend, adapter);
            }
            try {
                return parse(Dx12Native.dx12GetCapabilities(), backend, adapter);
            } catch (Throwable t) {
                return unavailable(backend, adapter);
            }
        }

        private static Capabilities unavailable(String backend, String adapter) {
            return new Capabilities(false, backend, adapter, 0, 0, 0, false, 0, 0, 0);
        }

        private static Capabilities parse(String raw, String backend, String adapter) {
            Map<String, String> values = new HashMap<>();
            if (raw != null) {
                for (String part : raw.split(";")) {
                    int eq = part.indexOf('=');
                    if (eq > 0) {
                        values.put(part.substring(0, eq).trim(), part.substring(eq + 1).trim());
                    }
                }
            }
            int[] level = parsePair(values.getOrDefault("featureLevel", "0_0"), '_');
            int[] rt = parsePair(values.getOrDefault("raytracing", "0.0"), '.');
            int raytracing = rt[0] * 10 + rt[1];
            boolean device5 = "1".equals(values.getOrDefault("device5", "0"));
            int meshShader = "none".equalsIgnoreCase(values.getOrDefault("meshShader", "none"))
                ? 0 : 10;
            int vrs = parseInt(values.getOrDefault("vrs", "0"), 0);
            String feedback = values.getOrDefault("samplerFeedback", "none");
            int samplerFeedback = "1.0".equals(feedback) ? 100
                : "0.9".equals(feedback) ? 90 : 0;
            return new Capabilities(true, backend, adapter, level[0], level[1], raytracing,
                device5, meshShader, vrs, samplerFeedback);
        }

        /** 按分隔符拆分两个整数；不能用 String.split，"." 在正则里是通配符。 */
        private static int[] parsePair(String text, char separator) {
            int index = text.indexOf(separator);
            if (index < 0) {
                return new int[]{0, 0};
            }
            return new int[]{parseInt(text.substring(0, index), 0),
                parseInt(text.substring(index + 1), 0)};
        }

        private static int parseInt(String text, int fallback) {
            try {
                return Integer.parseInt(text.trim());
            } catch (NumberFormatException e) {
                return fallback;
            }
        }

        /** FL 11_0 → 110，FL 12_2 → 122，便于比较。 */
        private int featureLevel() {
            return this.featureLevelMajor * 10 + this.featureLevelMinor;
        }

        private String versionLabel() {
            return this.featureLevelMajor + "." + this.featureLevelMinor;
        }

        /** DX12 Ultimate 要素（DXR / Mesh Shader / VRS / Sampler Feedback）+ Device5 全部具备。 */
        private boolean fullySupportsUltimate() {
            return this.available
                && this.featureLevel() >= 122
                && this.raytracingTier >= 11
                && this.meshShaderTier > 0
                && this.vrsTier > 0
                && this.samplerFeedbackTier > 0
                && this.device5;
        }
    }

    /** 去掉原版控件文本里的 "选项名: " 前缀。 */
    private static String stripCaption(String message, String caption) {
        if (message.equals(caption)) {
            return "";
        }
        if (message.startsWith(caption)) {
            String rest = message.substring(caption.length()).stripLeading();
            if (rest.startsWith(":") || rest.startsWith("：")) {
                rest = rest.substring(1).stripLeading();
            }
            return rest;
        }
        return message;
    }

    /** 当前实际后端名（DX12 显示为 DirectX 12）。 */
    private static Component backendLabel() {
        String name = RenderSystem.getDevice().getDeviceInfo().backendName();
        return Component.literal("DX12".equals(name) ? "DirectX 12" : name);
    }
}
