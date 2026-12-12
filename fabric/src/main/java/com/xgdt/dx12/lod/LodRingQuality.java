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
     * <p>高画质（{@code quality >= 2}）：{@code 512~1408}（环 8~21）用 2 方块，
     * 和 {@code 512} 以内整圈 1 方块的近圈接得上；{@code 1408} 以外（环 22+）
     * 用 4 方块。
     *
     * <p>这个分界按 Voxy 的 64px 细分规则反推：1080p 下 4 方块大约到 1540 格才
     * 缩到 64 像素，Voxy 在 1~1.5km 仍用 2 方块。之前我们 1088 就切 4 方块，
     * 远景方块明显比近处大；现在推到 1408（再远只差 128 格就到 Voxy 的位置）。
     * 面数增加约 1.7M，顶点上限已同步提到 48M。
     *
     * <p>低画质：{@code 1664} 以内 4 方块，之外 8 方块。
     */
    public static int superShift(int ring, int quality) {
        if (quality >= 2) {
            return ring >= 22 ? 2 : 1;
        }
        return ring >= 26 ? 3 : 2;
    }
}
