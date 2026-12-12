package com.xgdt.dx12.lod;

/**
 * 远景超块环（{@code 64} 方块一环）→ 降采样级别 {@code shift} 的纯策略。
 *
 * <p>把策略抽成纯函数，是因为这段曾经出现过「注释写 2 方块、代码却给 4~8 方块」
 * 的漂移：远景山体/树林被量化成一堆 {@code 4~8} 方块宽的平板台阶，从高处看就是
 * 严重的几何混叠。策略放进可单测的类里，注释和数值就不会再各说各话。
 *
 * <p>{@code shift} 与格宽的关系：{@code shift 0 = 1 方块，1 = 2，2 = 4，3 = 8}。
 */
public final class LodRingQuality {
    private LodRingQuality() {
    }

    /** 超块环 {@code d} 的格宽（方块）。{@code d} 以 64 方块为一环。 */
    public static int superBlockWidth(int shift) {
        return 1 << shift;
    }

    /**
     * 远景超块环 {@code d} 的 {@code shift}。
     *
     * <p>高画质（{@code quality >= 2}）：{@code 512~1088}（环 8~16）用 2 方块，
     * 和 {@code 320~512} 的近圈（同为 shift1）接得上；{@code 1088} 以外（环 17+）
     * 用 4 方块。
     *
     * <p>1088 这个分界是照 Voxy 的屏幕空间误差来的：1080p、90° FOV 下 4 方块在
     * 1100 格处只有约 2 像素宽，再细的 2 方块格已经小于 1 个像素，只会把同一片
     * 地形切成大量亚像素三角面——既闪（几何混叠）又慢（三角形/顶点带宽翻倍）。
     * 之前把 2 方块一直铺到 1600，远景树林因此呈“雪花噪点”，面数也顶到预算上限。
     *
     * <p>低画质：{@code 1664} 以内 4 方块，之外 8 方块。
     */
    public static int superShift(int ring, int quality) {
        if (quality >= 2) {
            return ring >= 17 ? 2 : 1;
        }
        return ring >= 26 ? 3 : 2;
    }
}
