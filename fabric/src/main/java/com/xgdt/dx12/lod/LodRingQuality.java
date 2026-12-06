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
     * <p>高画质（{@code quality >= 2}）：{@code 768~1600}（环 12~24）用 2 方块，
     * 保证远景和 {@code 448~768} 的近圈（同为 shift1）一致；{@code 1600} 以外
     * （环 25+）退回 4 方块，给海床/建筑留面数预算。
     *
     * <p>低画质：{@code 1664} 以内 4 方块，之外 8 方块。
     */
    public static int superShift(int ring, int quality) {
        if (quality >= 2) {
            return ring >= 25 ? 2 : 1;
        }
        return ring >= 26 ? 3 : 2;
    }
}
