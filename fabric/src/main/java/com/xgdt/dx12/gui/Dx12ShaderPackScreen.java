package com.xgdt.dx12.gui;

import com.xgdt.dx12.dx12.Dx12ShaderPackRenderer;
import com.xgdt.dx12.shaderpack.ShaderPack;
import com.xgdt.dx12.shaderpack.ShaderPackManager;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.input.KeyEvent;
import net.minecraft.client.input.MouseButtonEvent;
import net.minecraft.network.chat.CommonComponents;
import net.minecraft.network.chat.Component;
import net.minecraft.util.Mth;
import net.minecraft.util.Util;

/**
 * 光影包设置界面：左侧光影包列表，右侧选中包的设置项，
 * 底部启用开关 / 重载 / 打开文件夹 / 完成。
 *
 * <p>外观与视频设置界面共用 {@link Dx12GlassUi}：1787x895 居中玻璃面板、
 * 大圆角抗锯齿、深色 / 浅色主题与可切换强调色。
 *
 * <p>光影包是 {@code .zip}（也支持已解压目录），放在 {@code <game_dir>/shaderpacks/}。
 */
public class Dx12ShaderPackScreen extends Screen {
    // ---- 尺寸（玻璃拟态：大圆角 + 充足留白）----
    private static final int MARGIN = 12;
    private static final int PANEL_GAP = 10;
    private static final int PANEL_RADIUS = 20;
    private static final int PANEL_PADDING = 16;
    private static final int ROW_RADIUS = 16;
    private static final int PACK_ROW_HEIGHT = 40;
    private static final int ROW_GAP = 8;
    private static final int PACK_PITCH = PACK_ROW_HEIGHT + ROW_GAP;
    private static final int SETTING_ROW_HEIGHT = 34;
    private static final int SETTING_PITCH = SETTING_ROW_HEIGHT + ROW_GAP;
    private static final int CONTROL_RIGHT_PADDING = 14;
    private static final int SLIDER_WIDTH = 96;
    private static final int SLIDER_TRACK_HEIGHT = 6;
    private static final int SLIDER_THUMB_SIZE = 16;
    private static final int VALUE_GAP = 10;
    private static final int SWITCH_WIDTH = 40;
    private static final int SWITCH_HEIGHT = 22;
    private static final int BUTTON_HEIGHT = 34;
    private static final int CLOSE_SIZE = 30;

    // ---- 动画时长（150ms-300ms，easeOutCubic）----
    private static final long ANIM_FAST = Dx12GlassUi.ANIM_FAST;

    // ---- 玻璃配色：由 Dx12GlassUi 按当前深色 / 浅色主题实时提供 ----
    private int TEXT;
    private int TEXT_DIM;
    private int TEXT_MUTED;
    private int ACCENT;
    private int ROW_BG;
    private int ROW_BG_HOVER;
    private int PANEL_TOP;
    private int PANEL_BOTTOM;
    private int NAV_TOP;
    private int NAV_BOTTOM;
    private int SHADOW;

    private final Screen parent;
    private final ShaderPackManager manager = ShaderPackManager.getInstance();

    private List<ShaderPackManager.PackEntry> packs = List.of();
    private List<ShaderPack.Setting> settings = List.of();

    private int packScroll;
    private int packMaxScroll;
    private int settingScroll;
    private int settingMaxScroll;

    private int listX;
    private int listY;
    private int listW;
    private int listH;
    private int packTop;
    private int packBottom;
    private int settingsX;
    private int settingsY;
    private int settingsW;
    private int settingsH;

    private int closeX;
    private int closeY;
    private int themeX;
    private int accentX;

    private int enabledX;
    private int enabledY;
    private int enabledW;
    private int enabledH;
    private int reloadX;
    private int reloadY;
    private int reloadW;
    private int reloadH;
    private int folderX;
    private int folderY;
    private int folderW;
    private int folderH;
    private int doneX;
    private int doneY;
    private int doneW;
    private int doneH;

    /** 每一行（光影包 / 设置项）的悬停与开关缓动。 */
    private final Map<Integer, Dx12GlassUi.Anim> packAnims = new HashMap<>();
    private final Map<Integer, Dx12GlassUi.Anim> settingAnims = new HashMap<>();
    private final Map<Integer, Dx12GlassUi.Anim> settingSwitchAnims = new HashMap<>();
    private final Dx12GlassUi.Anim enabledAnim = new Dx12GlassUi.Anim();
    private final Dx12GlassUi.Anim reloadAnim = new Dx12GlassUi.Anim();
    private final Dx12GlassUi.Anim folderAnim = new Dx12GlassUi.Anim();
    private final Dx12GlassUi.Anim doneAnim = new Dx12GlassUi.Anim();

    private int draggingSetting = -1;

    public Dx12ShaderPackScreen(Screen parent) {
        super(Component.literal("Shader Packs"));
        this.parent = parent;
    }

    @Override
    protected void init() {
        try {
            Files.createDirectories(this.manager.directory());
        } catch (Exception ignored) {
            // 目录创建失败时列表为空，界面仍可打开。
        }
        this.refresh();
    }

    private void refresh() {
        this.packs = this.manager.list();
        this.settings = this.manager.currentSettings();
        this.packScroll = 0;
        this.settingScroll = 0;
    }

    // ------------------------------------------------------------------
    // 渲染
    // ------------------------------------------------------------------

    @Override
    public void extractBackground(GuiGraphicsExtractor graphics, int mouseX, int mouseY,
                                  float a) {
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
        this.refreshPalette();
        this.layout();

        // 两块玻璃面板：柔和投影 + 半透明渐变遮罩（不再是纯色）。
        this.drawGlassPanel(graphics, this.listX, this.listY, this.listW, this.listH,
            NAV_TOP, NAV_BOTTOM);
        this.drawGlassPanel(graphics, this.settingsX, this.settingsY, this.settingsW,
            this.settingsH, PANEL_TOP, PANEL_BOTTOM);

        boolean chinese = this.isChinese();
        this.drawTopButtons(graphics, mouseX, mouseY);
        this.drawPacks(graphics, mouseX, mouseY, chinese);
        this.drawSettings(graphics, mouseX, mouseY, chinese);
        this.drawFooter(graphics, mouseX, mouseY, chinese);
    }

    private void layout() {
        // 固定设计尺寸 1787x895：屏幕更小时才收缩，并整体居中，不再贴边铺满。
        int panelW = Math.min(Dx12GlassUi.DESIGN_WIDTH, Math.max(2, this.width - 2 * MARGIN));
        int panelH = Math.min(Dx12GlassUi.DESIGN_HEIGHT, Math.max(2, this.height - 2 * MARGIN));
        int panelX = (this.width - panelW) / 2;
        int panelY = (this.height - panelH) / 2;

        this.listW = Mth.clamp(panelW / 4, 200, 300);
        this.listX = panelX;
        this.listY = panelY;
        this.listH = panelH;

        this.settingsX = this.listX + this.listW + PANEL_GAP;
        this.settingsY = panelY;
        this.settingsW = Math.max(200, panelW - this.listW - PANEL_GAP);
        this.settingsH = panelH;

        this.packTop = this.listY + PANEL_PADDING + 24;
        this.packBottom = this.listY + this.listH - PANEL_PADDING;

        this.closeX = this.settingsX + this.settingsW - PANEL_PADDING - CLOSE_SIZE;
        this.closeY = this.settingsY + PANEL_PADDING - 4;
        this.accentX = this.closeX - CLOSE_SIZE - 8;
        this.themeX = this.accentX - CLOSE_SIZE - 8;

        this.enabledH = BUTTON_HEIGHT;
        this.enabledY = this.settingsY + this.settingsH - PANEL_PADDING - BUTTON_HEIGHT;
        this.enabledX = this.settingsX + PANEL_PADDING;
        this.enabledW = this.font.width(this.tr("启用光影：开", "Shaders: ON")) + 36;

        this.doneW = this.font.width(CommonComponents.GUI_DONE) + 36;
        this.doneX = this.settingsX + this.settingsW - PANEL_PADDING - this.doneW;
        this.doneY = this.enabledY;
        this.doneH = BUTTON_HEIGHT;
        this.folderW = this.font.width(this.tr("打开文件夹", "Open Folder")) + 36;
        this.folderX = this.doneX - PANEL_GAP - this.folderW;
        this.folderY = this.enabledY;
        this.folderH = BUTTON_HEIGHT;
        this.reloadW = this.font.width(this.tr("重新加载", "Reload")) + 36;
        this.reloadX = this.folderX - PANEL_GAP - this.reloadW;
        this.reloadY = this.enabledY;
        this.reloadH = BUTTON_HEIGHT;

        int packVisible = Math.max(0, this.packBottom - this.packTop);
        this.packMaxScroll = Math.max(0,
            (this.packs.size() + 1) * PACK_PITCH - ROW_GAP - packVisible);
        this.packScroll = Mth.clamp(this.packScroll, 0, this.packMaxScroll);

        int settingsTop = this.settingsTop();
        int settingVisible = Math.max(0, this.enabledY - 14 - settingsTop);
        this.settingMaxScroll = Math.max(0,
            this.settings.size() * SETTING_PITCH - ROW_GAP - settingVisible);
        this.settingScroll = Mth.clamp(this.settingScroll, 0, this.settingMaxScroll);
    }

    /** 每帧把 Dx12GlassUi 的当前主题配色同步到本界面（支持运行时切换主题与强调色）。 */
    private void refreshPalette() {
        this.TEXT = Dx12GlassUi.text();
        this.TEXT_DIM = Dx12GlassUi.textDim();
        this.TEXT_MUTED = Dx12GlassUi.textMuted();
        this.ACCENT = Dx12GlassUi.accent();
        this.ROW_BG = Dx12GlassUi.rowBg();
        this.ROW_BG_HOVER = Dx12GlassUi.rowBgHover();
        this.PANEL_TOP = Dx12GlassUi.panelTop();
        this.PANEL_BOTTOM = Dx12GlassUi.panelBottom();
        this.NAV_TOP = Dx12GlassUi.navTop();
        this.NAV_BOTTOM = Dx12GlassUi.navBottom();
        this.SHADOW = Dx12GlassUi.shadow();
    }

    /** 右侧设置列表的起点（标题 / 作者 / 描述之下）；绘制与命中共用。 */
    private int settingsTop() {
        ShaderPack pack = this.activePack();
        int y = this.settingsY + PANEL_PADDING + this.font.lineHeight + 4;
        if (pack == null) {
            y += this.font.lineHeight + 6;
            String error = this.manager.lastError();
            if (error != null && !error.isEmpty()) {
                y += this.wrap(error, this.settingsW - PANEL_PADDING * 2).size()
                    * (this.font.lineHeight + 1);
            }
            return Math.min(y + 8, this.settingsY + this.settingsH);
        }
        String meta = this.metaLine(pack);
        if (!meta.isEmpty()) {
            y += this.font.lineHeight + 2;
        }
        y += this.wrap(pack.description(), this.settingsW - PANEL_PADDING * 2).size()
            * (this.font.lineHeight + 1);
        return Math.min(y + 10, this.settingsY + this.settingsH);
    }

    /** 设置列表底边（底部按钮上方留白 14px）。 */
    private int settingsBottom() {
        return this.enabledY - 14;
    }

    private static String metaLine(ShaderPack pack) {
        if (pack.author().isEmpty()) {
            return pack.version();
        }
        return pack.author() + (pack.version().isEmpty() ? "" : "  ·  " + pack.version());
    }

    private ShaderPack activePack() {
        return this.manager.activePack();
    }

    private void drawTopButtons(GuiGraphicsExtractor graphics, int mouseX, int mouseY) {
        boolean themeHovered = this.isInside(mouseX, mouseY, this.themeX, this.closeY,
            CLOSE_SIZE, CLOSE_SIZE);
        Dx12GlassUi.drawThemeButton(graphics, this.themeX, this.closeY, CLOSE_SIZE, themeHovered);
        boolean accentHovered = this.isInside(mouseX, mouseY, this.accentX, this.closeY,
            CLOSE_SIZE, CLOSE_SIZE);
        Dx12GlassUi.drawAccentButton(graphics, this.accentX, this.closeY, CLOSE_SIZE,
            accentHovered);

        boolean closeHovered = this.isInside(mouseX, mouseY, this.closeX, this.closeY,
            CLOSE_SIZE, CLOSE_SIZE);
        roundedRect(graphics, this.closeX, this.closeY, CLOSE_SIZE, CLOSE_SIZE,
            CLOSE_SIZE / 2, Dx12GlassUi.onSurface(closeHovered ? 0.16f : 0.06f));
        int color = closeHovered ? TEXT : TEXT_DIM;
        int cx = this.closeX + CLOSE_SIZE / 2;
        int cy = this.closeY + CLOSE_SIZE / 2;
        for (int i = 0; i < 8; i++) {
            graphics.fill(cx - 4 + i, cy - 4 + i, cx - 3 + i, cy - 3 + i, color);
            graphics.fill(cx + 3 - i, cy - 4 + i, cx + 4 - i, cy - 3 + i, color);
        }
    }

    private void drawPacks(GuiGraphicsExtractor graphics, int mouseX, int mouseY,
                           boolean chinese) {
        graphics.text(this.font, chinese ? "光影包" : "Shader Packs",
            this.listX + PANEL_PADDING, this.listY + PANEL_PADDING + 2, TEXT);

        int rowX = this.listX + 12;
        int rowW = this.listW - 24;
        int rowRight = rowX + rowW;

        graphics.enableScissor(this.listX, this.packTop, this.listX + this.listW,
            this.packBottom);
        int y = this.packTop - this.packScroll;

        // 第 0 行：关闭光影
        boolean offSelected = this.manager.activeId().isEmpty();
        this.drawPackRow(graphics, 0, chinese ? "关闭（原版画面）" : "Off (Vanilla)",
            this.tr("不加载任何光影", "No shader pack"), rowX, y, rowRight, offSelected,
            offSelected, true, mouseX, mouseY);
        y += PACK_PITCH;

        for (int i = 0; i < this.packs.size(); i++) {
            ShaderPackManager.PackEntry entry = this.packs.get(i);
            boolean selected = entry.id().equalsIgnoreCase(this.manager.activeId());
            String detail = entry.valid()
                ? (entry.passCount() + (chinese ? " 个 pass" : " passes"))
                : this.tr("无效", "Invalid");
            this.drawPackRow(graphics, i + 1, entry.name(), detail, rowX, y, rowRight,
                selected, entry.valid(), selected, mouseX, mouseY);
            y += PACK_PITCH;
        }
        graphics.disableScissor();

        if (this.packs.isEmpty() && this.packTop + PACK_PITCH < this.packBottom) {
            graphics.text(this.font,
                this.tr("把光影 .zip 放进 shaderpacks/", "Put .zip packs in shaderpacks/"),
                rowX + 2, this.packTop + PACK_PITCH + 6, TEXT_DIM);
        }

        this.drawScrollBar(graphics, this.listX + this.listW - 9, this.packTop,
            this.packBottom - this.packTop, this.packScroll, this.packMaxScroll);
    }

    private void drawPackRow(GuiGraphicsExtractor graphics, int index, String name, String detail,
                             int x, int y, int rowRight, boolean selected, boolean valid,
                             boolean clickable, int mouseX, int mouseY) {
        boolean hovered = clickable && this.isInside(mouseX, mouseY, x, Math.max(y, this.packTop),
            rowRight - x, PACK_ROW_HEIGHT) && mouseY >= this.packTop
            && mouseY < this.packBottom;
        Dx12GlassUi.Anim anim = this.packAnims.computeIfAbsent(index,
            key -> new Dx12GlassUi.Anim());
        float hover = anim.target(hovered ? 1f : 0f, ANIM_FAST);

        int bg = selected
            ? alphaMul(ACCENT, 0.16f + 0.06f * hover)
            : lerpColor(ROW_BG, ROW_BG_HOVER, hover);
        roundedRect(graphics, x, y, rowRight - x, PACK_ROW_HEIGHT, ROW_RADIUS, bg);

        int textColor = valid ? (selected ? ACCENT : lerpColor(TEXT_DIM, TEXT, hover))
            : 0xFFE05C5C;
        graphics.text(this.font, name, x + CONTROL_RIGHT_PADDING, y + 8, textColor);
        graphics.text(this.font, detail, x + CONTROL_RIGHT_PADDING,
            y + 8 + this.font.lineHeight + 3, selected ? TEXT : TEXT_DIM);
    }

    private void drawSettings(GuiGraphicsExtractor graphics, int mouseX, int mouseY,
                              boolean chinese) {
        ShaderPack pack = this.activePack();
        int textX = this.settingsX + PANEL_PADDING;
        int textW = this.settingsW - PANEL_PADDING * 2;
        int y = this.settingsY + PANEL_PADDING;
        graphics.text(this.font,
            Component.literal(pack == null
                ? this.tr("未启用光影", "Shader packs disabled")
                : pack.displayName()),
            textX, y, TEXT);
        y += this.font.lineHeight + 4;

        if (pack == null) {
            graphics.text(this.font,
                Component.literal(this.tr("在左侧选择一个光影包。",
                    "Select a shader pack on the left.")),
                textX, y, TEXT_DIM);
            y += this.font.lineHeight + 6;
            String error = this.manager.lastError();
            if (error != null && !error.isEmpty()) {
                for (String line : this.wrap(error, textW)) {
                    graphics.text(this.font, Component.literal(line), textX, y, 0xFFE05C5C);
                    y += this.font.lineHeight + 1;
                }
            }
            return;
        }

        String meta = metaLine(pack);
        if (!meta.isEmpty()) {
            graphics.text(this.font, Component.literal(meta), textX, y, TEXT_DIM);
            y += this.font.lineHeight + 2;
        }
        for (String line : this.wrap(pack.description(), textW)) {
            graphics.text(this.font, Component.literal(line), textX, y, TEXT_DIM);
            y += this.font.lineHeight + 1;
        }

        int listTop = this.settingsTop();
        int listBottom = this.settingsBottom();
        int rowX = this.settingsX + 12;
        int rowRight = this.settingsX + this.settingsW - 12;

        if (this.settings.isEmpty()) {
            graphics.text(this.font,
                Component.literal(this.tr("该光影包没有可调选项",
                    "This shader pack has no options")),
                textX, listTop + 6, TEXT_DIM);
            return;
        }

        graphics.enableScissor(this.settingsX, listTop, this.settingsX + this.settingsW,
            listBottom);
        for (int i = 0; i < this.settings.size(); i++) {
            int rowY = listTop + i * SETTING_PITCH - this.settingScroll;
            if (rowY + SETTING_ROW_HEIGHT <= listTop || rowY >= listBottom) {
                continue;
            }
            boolean hover = this.isInside(mouseX, mouseY, rowX, Math.max(rowY, listTop),
                rowRight - rowX, SETTING_ROW_HEIGHT) && mouseY >= listTop
                && mouseY < listBottom;
            this.drawSettingRow(graphics, this.settings.get(i), i, rowX, rowY, rowRight, hover);
        }
        graphics.disableScissor();

        this.drawScrollBar(graphics, this.settingsX + this.settingsW - 9, listTop,
            listBottom - listTop, this.settingScroll, this.settingMaxScroll);
    }

    private void drawSettingRow(GuiGraphicsExtractor graphics, ShaderPack.Setting setting,
                                int index, int x, int y, int rowRight, boolean hovered) {
        // 悬停缓动（160ms）：整行底色在两层极低透明度之间平滑过渡。
        Dx12GlassUi.Anim anim = this.settingAnims.computeIfAbsent(index,
            key -> new Dx12GlassUi.Anim());
        float hover = anim.target(hovered ? 1f : 0f, ANIM_FAST);
        roundedRect(graphics, x, y, rowRight - x, SETTING_ROW_HEIGHT, ROW_RADIUS,
            lerpColor(ROW_BG, ROW_BG_HOVER, hover));

        int textY = y + (SETTING_ROW_HEIGHT - this.font.lineHeight) / 2;
        graphics.text(this.font, setting.name(), x + CONTROL_RIGHT_PADDING, textY, TEXT);

        int controlRight = rowRight - CONTROL_RIGHT_PADDING;
        if (setting.isBoolean()) {
            this.drawSettingSwitch(graphics, setting, index, controlRight, y);
            return;
        }

        // 滑块常显，悬停时轨道 / 填充 / thumb 缓动提亮，不再瞬间闪现。
        String value = formatNumber(setting.numericValue());
        int valueW = this.font.width(value);
        int valueX = controlRight - valueW;
        graphics.text(this.font, value, valueX, textY, TEXT);

        int sliderX = valueX - VALUE_GAP - SLIDER_WIDTH;
        int trackY = y + (SETTING_ROW_HEIGHT - SLIDER_TRACK_HEIGHT) / 2;
        float frac = Mth.clamp((float) this.fraction(setting), 0f, 1f);
        roundedRect(graphics, sliderX, trackY, SLIDER_WIDTH, SLIDER_TRACK_HEIGHT,
            SLIDER_TRACK_HEIGHT / 2,
            lerpColor(Dx12GlassUi.onSurface(0.2f), Dx12GlassUi.onSurface(0.36f), hover));

        int fillW = (int) (frac * SLIDER_WIDTH);
        if (fillW > 0) {
            roundedRect(graphics, sliderX, trackY,
                Math.max(SLIDER_TRACK_HEIGHT, fillW), SLIDER_TRACK_HEIGHT,
                SLIDER_TRACK_HEIGHT / 2, lerpColor(alphaMul(ACCENT, 0.6f), ACCENT, hover));
        }

        int travel = SLIDER_WIDTH - SLIDER_THUMB_SIZE;
        int thumbX = sliderX + (int) (frac * travel);
        int thumbY = y + (SETTING_ROW_HEIGHT - SLIDER_THUMB_SIZE) / 2;
        roundedRect(graphics, thumbX, thumbY, SLIDER_THUMB_SIZE, SLIDER_THUMB_SIZE,
            SLIDER_THUMB_SIZE / 2, lerpColor(alphaMul(TEXT, 0.78f), TEXT, hover));
    }

    /** 开关：胶囊轨道 + 圆形 knob，选中时 knob 缓动滑向右侧。 */
    private void drawSettingSwitch(GuiGraphicsExtractor graphics, ShaderPack.Setting setting,
                                   int index, int controlRight, int rowY) {
        boolean checked = setting.numericValue() != 0.0f;
        Dx12GlassUi.Anim anim = this.settingSwitchAnims.computeIfAbsent(index,
            key -> new Dx12GlassUi.Anim());
        float t = anim.target(checked ? 1f : 0f, ANIM_FAST);
        int x = controlRight - SWITCH_WIDTH;
        int y = rowY + (SETTING_ROW_HEIGHT - SWITCH_HEIGHT) / 2;
        roundedRect(graphics, x, y, SWITCH_WIDTH, SWITCH_HEIGHT, SWITCH_HEIGHT / 2,
            lerpColor(Dx12GlassUi.onSurface(0.2f), ACCENT, t));

        int knob = SWITCH_HEIGHT - 6;
        int travel = SWITCH_WIDTH - knob - 6;
        int knobX = x + 3 + (int) (t * travel);
        roundedRect(graphics, knobX, y + 3, knob, knob, knob / 2, TEXT);
    }

    private void drawFooter(GuiGraphicsExtractor graphics, int mouseX, int mouseY,
                            boolean chinese) {
        boolean enabled = this.manager.isEnabled();
        String label = chinese
            ? (enabled ? "启用光影：开" : "启用光影：关")
            : (enabled ? "Shaders: ON" : "Shaders: OFF");
        float hover = this.enabledAnim.target(
            this.isInside(mouseX, mouseY, this.enabledX, this.enabledY, this.enabledW,
                this.enabledH) ? 1f : 0f, ANIM_FAST);
        int bg = lerpColor(Dx12GlassUi.onSurface(0.10f + 0.05f * hover), ACCENT,
            enabled ? 0.85f : hover);
        this.drawButton(graphics, label, this.enabledX, this.enabledY, this.enabledW,
            this.enabledH, bg, enabled ? 0xFF0A0F14 : lerpColor(TEXT, 0xFF0A0F14, hover));

        this.drawButton(graphics, this.reloadAnim, this.tr("重新加载", "Reload"), this.reloadX,
            this.reloadY, this.reloadW, this.reloadH, mouseX, mouseY);
        this.drawButton(graphics, this.folderAnim, this.tr("打开文件夹", "Open Folder"),
            this.folderX, this.folderY, this.folderW, this.folderH, mouseX, mouseY);
        this.drawButton(graphics, this.doneAnim, CommonComponents.GUI_DONE.getString(),
            this.doneX, this.doneY, this.doneW, this.doneH, mouseX, mouseY);
    }

    private void drawButton(GuiGraphicsExtractor graphics, Dx12GlassUi.Anim anim, String label,
                            int x, int y, int w, int h, int mouseX, int mouseY) {
        float hover = anim.target(
            this.isInside(mouseX, mouseY, x, y, w, h) ? 1f : 0f, ANIM_FAST);
        int bg = lerpColor(Dx12GlassUi.onSurface(0.10f + 0.05f * hover), ACCENT, hover);
        this.drawButton(graphics, label, x, y, w, h, bg,
            lerpColor(TEXT, 0xFF0A0F14, hover));
    }

    private void drawButton(GuiGraphicsExtractor graphics, String label, int x, int y, int w,
                            int h, int bg, int textColor) {
        int radius = Math.min(PANEL_RADIUS, h / 2);
        roundedRect(graphics, x, y, w, h, radius, bg);
        graphics.centeredText(this.font, label, x + w / 2,
            y + (h - this.font.lineHeight) / 2, textColor);
    }

    /** 竖直滚动条：圆角轨道 + 圆角滑块。 */
    private void drawScrollBar(GuiGraphicsExtractor graphics, int barX, int barTop,
                               int barHeight, int scroll, int maxScroll) {
        if (maxScroll <= 0 || barHeight <= 0) {
            return;
        }
        int barW = 6;
        roundedRect(graphics, barX, barTop, barW, barHeight, barW / 2,
            Dx12GlassUi.onSurface(0.12f));
        int thumbHeight = Math.max(24, barHeight * barHeight / (barHeight + maxScroll));
        int thumbY = barTop + (barHeight - thumbHeight) * scroll / maxScroll;
        roundedRect(graphics, barX, thumbY, barW, thumbHeight, barW / 2,
            Dx12GlassUi.onSurface(0.6f));
    }

    // ------------------------------------------------------------------
    // 玻璃面板 / 圆角 / 缓动 基础绘制
    // ------------------------------------------------------------------

    /** 一块带柔和投影的玻璃面板（半透明纵向渐变）。 */
    private void drawGlassPanel(GuiGraphicsExtractor graphics, int x, int y, int w, int h,
                                int topColor, int bottomColor) {
        roundedRect(graphics, x - 2, y + 6, w + 4, h, PANEL_RADIUS + 4, SHADOW);
        roundedGradient(graphics, x, y, w, h, PANEL_RADIUS, topColor, bottomColor);
    }

    private static void roundedRect(GuiGraphicsExtractor graphics, int x, int y, int w, int h,
                                    int radius, int color) {
        Dx12GlassUi.roundedRect(graphics, x, y, w, h, radius, color);
    }

    private static void roundedGradient(GuiGraphicsExtractor graphics, int x, int y, int w,
                                        int h, int radius, int topColor, int bottomColor) {
        Dx12GlassUi.roundedGradient(graphics, x, y, w, h, radius, topColor, bottomColor);
    }

    private static int alphaMul(int color, float factor) {
        return Dx12GlassUi.alphaMul(color, factor);
    }

    private static int lerpColor(int from, int to, float t) {
        return Dx12GlassUi.lerpColor(from, to, t);
    }

    // ------------------------------------------------------------------
    // 交互
    // ------------------------------------------------------------------

    @Override
    public boolean mouseClicked(MouseButtonEvent event, boolean doubleClick) {
        double mx = event.x();
        double my = event.y();
        if (event.button() != 0) {
            return super.mouseClicked(event, doubleClick);
        }
        if (this.isInside(mx, my, this.themeX, this.closeY, CLOSE_SIZE, CLOSE_SIZE)) {
            Dx12GlassUi.toggleTheme();
            this.playClick();
            return true;
        }
        if (this.isInside(mx, my, this.accentX, this.closeY, CLOSE_SIZE, CLOSE_SIZE)) {
            Dx12GlassUi.cycleAccent();
            this.playClick();
            return true;
        }
        if (this.isInside(mx, my, this.closeX, this.closeY, CLOSE_SIZE, CLOSE_SIZE)) {
            this.onClose();
            return true;
        }
        if (this.isInside(mx, my, this.doneX, this.doneY, this.doneW, this.doneH)) {
            this.onClose();
            return true;
        }
        if (this.isInside(mx, my, this.enabledX, this.enabledY, this.enabledW, this.enabledH)) {
            boolean enabled = !this.manager.isEnabled();
            if (enabled && this.manager.activeId().isEmpty() && !this.packs.isEmpty()) {
                ShaderPackManager.PackEntry first = this.packs.get(0);
                if (first.valid()) {
                    this.manager.select(first.id());
                }
            }
            this.manager.setEnabled(enabled);
            Dx12ShaderPackRenderer.getInstance().invalidate();
            this.settings = this.manager.currentSettings();
            this.playClick();
            return true;
        }
        if (this.isInside(mx, my, this.reloadX, this.reloadY, this.reloadW, this.reloadH)) {
            this.manager.reload();
            Dx12ShaderPackRenderer.getInstance().invalidate();
            this.refresh();
            this.playClick();
            return true;
        }
        if (this.isInside(mx, my, this.folderX, this.folderY, this.folderW, this.folderH)) {
            try {
                Files.createDirectories(this.manager.directory());
            } catch (Exception ignored) {
            }
            Util.getPlatform().openPath(this.manager.directory());
            return true;
        }

        // 左侧光影包列表
        if (this.isInside(mx, my, this.listX, this.packTop, this.listW,
            this.packBottom - this.packTop)) {
            int index = (int) ((my - this.packTop + this.packScroll) / PACK_PITCH);
            if (index == 0) {
                this.manager.clearSelection();
                Dx12ShaderPackRenderer.getInstance().invalidate();
                this.settings = List.of();
                this.playClick();
                return true;
            }
            int packIndex = index - 1;
            if (packIndex >= 0 && packIndex < this.packs.size()) {
                ShaderPackManager.PackEntry entry = this.packs.get(packIndex);
                if (entry.valid()) {
                    this.manager.select(entry.id());
                    this.manager.setEnabled(true);
                    Dx12ShaderPackRenderer.getInstance().invalidate();
                    this.settings = this.manager.currentSettings();
                    this.settingScroll = 0;
                    this.playClick();
                }
            }
            return true;
        }

        // 右侧设置项
        int settingIndex = this.settingAt(mx, my);
        if (settingIndex >= 0) {
            ShaderPack.Setting setting = this.settings.get(settingIndex);
            if (setting.isBoolean()) {
                float next = setting.numericValue() != 0.0f ? 0.0f : 1.0f;
                this.manager.setSetting(this.manager.activeId(), setting.name(), next);
                this.settings = this.manager.currentSettings();
                this.playClick();
            } else {
                this.draggingSetting = settingIndex;
                this.applySlider(setting, mx);
            }
            return true;
        }
        return true;
    }

    @Override
    public boolean mouseDragged(MouseButtonEvent event, double dx, double dy) {
        if (this.draggingSetting >= 0 && event.button() == 0
            && this.draggingSetting < this.settings.size()) {
            this.applySlider(this.settings.get(this.draggingSetting), event.x());
            return true;
        }
        return super.mouseDragged(event, dx, dy);
    }

    @Override
    public boolean mouseReleased(MouseButtonEvent event) {
        if (this.draggingSetting >= 0) {
            this.draggingSetting = -1;
            this.settings = this.manager.currentSettings();
            return true;
        }
        return super.mouseReleased(event);
    }

    @Override
    public boolean mouseScrolled(double x, double y, double scrollX, double scrollY) {
        int delta = (int) Math.signum(scrollY);
        if (this.isInside(x, y, this.listX, this.packTop, this.listW,
            this.packBottom - this.packTop)) {
            this.packScroll = Mth.clamp(this.packScroll - delta * PACK_PITCH,
                0, this.packMaxScroll);
            return true;
        }
        if (this.isInside(x, y, this.settingsX, this.settingsTop(), this.settingsW,
            this.settingsBottom() - this.settingsTop())) {
            this.settingScroll = Mth.clamp(this.settingScroll - delta * SETTING_PITCH,
                0, this.settingMaxScroll);
            return true;
        }
        return super.mouseScrolled(x, y, scrollX, scrollY);
    }

    @Override
    public boolean keyPressed(KeyEvent event) {
        if (event.isEscape()) {
            this.onClose();
            return true;
        }
        return super.keyPressed(event);
    }

    private int settingAt(double mouseX, double mouseY) {
        int listTop = this.settingsTop();
        int listBottom = this.settingsBottom();
        if (mouseX < this.settingsX || mouseX >= this.settingsX + this.settingsW
            || mouseY < listTop || mouseY >= listBottom) {
            return -1;
        }
        int index = (int) ((mouseY - listTop + this.settingScroll) / SETTING_PITCH);
        return index >= 0 && index < this.settings.size() ? index : -1;
    }

    private void applySlider(ShaderPack.Setting setting, double mouseX) {
        int controlRight = this.settingsX + this.settingsW - 12 - CONTROL_RIGHT_PADDING;
        int valueW = this.font.width(formatNumber(setting.numericValue()));
        int sliderX = controlRight - valueW - VALUE_GAP - SLIDER_WIDTH;
        double fraction = Mth.clamp((mouseX - sliderX) / (double) SLIDER_WIDTH, 0.0, 1.0);
        float value = (float) (setting.min() + fraction * (setting.max() - setting.min()));
        this.manager.setSetting(this.manager.activeId(), setting.name(), value);
        this.settings = this.manager.currentSettings();
    }

    private double fraction(ShaderPack.Setting setting) {
        if (setting.max() <= setting.min()) {
            return 0.0;
        }
        return Mth.clamp((setting.numericValue() - setting.min())
            / (setting.max() - setting.min()), 0.0, 1.0);
    }

    private static String formatNumber(float value) {
        if (Math.abs(value - Math.round(value)) < 0.001f) {
            return Integer.toString(Math.round(value));
        }
        return String.format(Locale.ROOT, "%.2f", value);
    }

    private void playClick() {
        this.minecraft.getSoundManager().play(
            net.minecraft.client.resources.sounds.SimpleSoundInstance.forUI(
                net.minecraft.sounds.SoundEvents.UI_BUTTON_CLICK, 1.0F));
    }

    private boolean isInside(double mx, double my, int x, int y, int w, int h) {
        return mx >= x && mx < x + w && my >= y && my < y + h;
    }

    private String tr(String chinese, String english) {
        return this.isChinese() ? chinese : english;
    }

    private boolean isChinese() {
        String code = this.minecraft.getLanguageManager().getSelected();
        return code != null && code.toLowerCase(Locale.ROOT).startsWith("zh");
    }

    /** 按像素宽度折行；中文按字符断行，英文优先在空格处断行。 */
    private List<String> wrap(String text, int maxWidth) {
        List<String> lines = new ArrayList<>();
        if (text == null || text.isEmpty()) {
            return lines;
        }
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
        return lines;
    }

    @Override
    public void onClose() {
        this.minecraft.setScreenAndShow(this.parent);
    }
}
