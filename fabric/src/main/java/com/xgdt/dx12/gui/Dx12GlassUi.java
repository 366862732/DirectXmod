package com.xgdt.dx12.gui;

import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.util.Mth;

/**
 * DX12 设置界面共用的玻璃拟态样式：深色 / 浅色主题、可切换强调色，
 * 以及圆角抗锯齿绘制与缓动动画原语。
 *
 * <p>主题与强调色是全局静态状态，两个设置界面即时同步。
 */
final class Dx12GlassUi {
    /** 设计基准尺寸：面板尽量保持这个大小，屏幕更小时才收缩。 */
    static final int DESIGN_WIDTH = 1787;
    static final int DESIGN_HEIGHT = 895;

    /** 缓动时长（150ms-300ms）。 */
    static final long ANIM_FAST = 160_000_000L;
    static final long ANIM_NORMAL = 220_000_000L;

    /** 可切换的强调色：青、绿、琥珀、紫、粉。 */
    private static final int[] ACCENTS = {
        0xFF7CD4FD, 0xFF8BE28F, 0xFFFFC86B, 0xFFC39BF7, 0xFFFF8FA8
    };

    private static boolean dark = true;
    private static int accentIndex = 0;

    private Dx12GlassUi() {
    }

    // ------------------------------------------------------------------
    // 主题 / 强调色
    // ------------------------------------------------------------------

    static boolean isDark() {
        return dark;
    }

    static void toggleTheme() {
        dark = !dark;
    }

    static int accent() {
        return ACCENTS[accentIndex];
    }

    static void cycleAccent() {
        accentIndex = (accentIndex + 1) % ACCENTS.length;
    }

    static int text() {
        return dark ? 0xFFFFFFFF : 0xFF1B2026;
    }

    static int textDim() {
        return dark ? 0xFF9AA4AF : 0xFF4E5963;
    }

    static int textMuted() {
        return dark ? 0xFF6C757E : 0xFF8C959E;
    }

    static int rowBg() {
        return dark ? 0x10FFFFFF : 0x0E000000;
    }

    static int rowBgHover() {
        return dark ? 0x1FFFFFFF : 0x1C000000;
    }

    static int panelTop() {
        return dark ? 0x5E10161D : 0x8CF7F9FC;
    }

    static int panelBottom() {
        return dark ? 0x8C090C11 : 0xC2E8ECF1;
    }

    static int navTop() {
        return dark ? 0x6611171F : 0x99F8FAFD;
    }

    static int navBottom() {
        return dark ? 0x990A0D12 : 0xD2E6EAEF;
    }

    static int shadow() {
        return dark ? 0x33000000 : 0x26000000;
    }

    static int fieldBg() {
        return dark ? 0x26FFFFFF : 0x14000000;
    }

    static int fieldBgFocus() {
        return dark ? 0x38FFFFFF : 0x26000000;
    }

    /** 当前主题下的"前景色"低透明度叠加（深色 → 白，浅色 → 黑）。 */
    static int onSurface(float alpha) {
        return alphaMul(dark ? 0xFFFFFFFF : 0xFF000000, alpha);
    }

    // ------------------------------------------------------------------
    // 图标按钮：主题切换（太阳 / 月亮）与强调色圆点
    // ------------------------------------------------------------------

    static void drawThemeButton(GuiGraphicsExtractor graphics, int x, int y, int size,
                                boolean hovered) {
        roundedRect(graphics, x, y, size, size, size / 2,
            onSurface(hovered ? 0.16f : 0.06f));
        int cx = x + size / 2;
        int cy = y + size / 2;
        int r = size / 4;
        if (dark) {
            // 当前深色：显示太阳（点击切到浅色）。
            drawDisc(graphics, cx, cy, r, text());
            for (int i = 0; i < 4; i++) {
                int dx = i == 0 ? 1 : i == 1 ? -1 : 0;
                int dy = i == 2 ? 1 : i == 3 ? -1 : 0;
                int sx = cx + dx * (r + 2);
                int sy = cy + dy * (r + 2);
                graphics.fill(sx + Math.min(dx, 0), sy + Math.min(dy, 0),
                    sx + Math.max(dx, 0) + 1, sy + Math.max(dy, 0) + 1, text());
            }
        } else {
            // 当前浅色：显示月牙（点击切到深色）。
            drawCrescent(graphics, cx, cy, r + 1, text());
        }
    }

    static void drawAccentButton(GuiGraphicsExtractor graphics, int x, int y, int size,
                                 boolean hovered) {
        roundedRect(graphics, x, y, size, size, size / 2,
            onSurface(hovered ? 0.16f : 0.06f));
        int cx = x + size / 2;
        int cy = y + size / 2;
        int r = (size - 14) / 2;
        if (hovered) {
            drawDisc(graphics, cx, cy, r + 2, alphaMul(accent(), 0.35f));
        }
        drawDisc(graphics, cx, cy, r, accent());
    }

    /** 像素圆盘（行扫描）。 */
    static void drawDisc(GuiGraphicsExtractor graphics, int cx, int cy, int radius, int color) {
        for (int dy = -radius; dy <= radius; dy++) {
            float half = (float) Math.sqrt(Math.max(0f, (float) radius * radius - (float) dy * dy));
            int left = cx - (int) half;
            int right = cx + (int) half + 1;
            if (right > left) {
                graphics.fill(left, cy + dy, right, cy + dy + 1, color);
            }
        }
    }

    /** 月牙：圆盘挖去右上偏移的圆（行扫描分段填充，无需擦除）。 */
    private static void drawCrescent(GuiGraphicsExtractor graphics, int cx, int cy, int radius,
                                     int color) {
        int offsetX = Math.round(radius * 0.55f);
        int offsetY = Math.round(radius * 0.4f);
        float carve = radius * 0.92f;
        for (int dy = -radius; dy <= radius; dy++) {
            float half = (float) Math.sqrt(Math.max(0f, (float) radius * radius - (float) dy * dy));
            int left = cx - (int) half;
            int right = cx + (int) half + 1;
            float carveDy = dy + offsetY;
            if (Math.abs(carveDy) < carve) {
                float halfCarve = (float) Math.sqrt(carve * carve - carveDy * carveDy);
                int carveLeft = cx + offsetX - (int) halfCarve;
                int carveRight = cx + offsetX + (int) halfCarve;
                if (carveLeft > left) {
                    graphics.fill(left, cy + dy, Math.min(carveLeft, right), cy + dy + 1, color);
                }
                if (carveRight < right) {
                    graphics.fill(Math.max(carveRight, left), cy + dy, right, cy + dy + 1, color);
                }
            } else {
                graphics.fill(left, cy + dy, right, cy + dy + 1, color);
            }
        }
    }

    // ------------------------------------------------------------------
    // 圆角 / 颜色 / 缓动 基础原语
    // ------------------------------------------------------------------

    static void roundedRect(GuiGraphicsExtractor graphics, int x, int y, int w, int h,
                            int radius, int color) {
        roundedGradient(graphics, x, y, w, h, radius, color, color);
    }

    /**
     * 行扫描绘制抗锯齿大圆角矩形（可选纵向渐变）。
     * 每行按圆弧内缩，边缘不足 1px 的列用低 alpha 叠画羽化，避免像素锯齿。
     */
    static void roundedGradient(GuiGraphicsExtractor graphics, int x, int y, int w, int h,
                                int radius, int topColor, int bottomColor) {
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

    static int alphaMul(int color, float factor) {
        int a = (int) (((color >>> 24) & 0xFF) * Mth.clamp(factor, 0f, 1f));
        return (a << 24) | (color & 0xFFFFFF);
    }

    static int lerpColor(int from, int to, float t) {
        float f = Mth.clamp(t, 0f, 1f);
        int a = (int) (((from >>> 24) & 0xFF) + (((to >>> 24) & 0xFF) - ((from >>> 24) & 0xFF)) * f);
        int r = (int) (((from >> 16) & 0xFF) + (((to >> 16) & 0xFF) - ((from >> 16) & 0xFF)) * f);
        int g = (int) (((from >> 8) & 0xFF) + (((to >> 8) & 0xFF) - ((from >> 8) & 0xFF)) * f);
        int b = (int) ((from & 0xFF) + ((to & 0xFF) - (from & 0xFF)) * f);
        return (a << 24) | (r << 16) | (g << 8) | b;
    }

    static float easeOutCubic(float t) {
        float f = 1f - Mth.clamp(t, 0f, 1f);
        return 1f - f * f * f;
    }

    /** 150-300ms 缓动动画值（easeOutCubic），用于 Tab / 悬停 / 开关等交互。 */
    static final class Anim {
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

        /** 立刻把当前值设为指定值（用于从 0 开始的入场动画）。 */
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
}
