package com.xgdt.dx12.lod;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;

/**
 * 远景超块精度策略回归测试。
 *
 * <p>高画质曾经把注释写成「远景用 2 方块」，实际 {@code shift} 却是 2/3（=4/8
 * 方块）。远景山体和树林因此被量化成一堆宽平板，从高处看是严重的几何混叠。
 * 这里把「环 → 格宽」钉死，防止再次漂移。
 */
class LodRingQualityTest {

    @Test
    void highQualityKeepsTwoBlocksThrough1088() {
        // 512~1088（环 8~16）：2 方块，和 320~512 的近圈一致。
        for (int ring = 8; ring <= 16; ring++) {
            assertEquals(1, LodRingQuality.superShift(ring, 2),
                "环 " + ring + "（" + (ring * 64) + " 方块）应为 2 方块精度");
        }
        // 1088 外（环 17+）：4 方块。再远的 2 方块格已小于 1 像素，只剩几何混叠。
        assertEquals(2, LodRingQuality.superShift(17, 2));
        assertEquals(2, LodRingQuality.superShift(25, 2));
        assertEquals(2, LodRingQuality.superShift(31, 2));
    }

    @Test
    void lowQualityFallsBackTo4And8Blocks() {
        assertEquals(2, LodRingQuality.superShift(12, 0));
        assertEquals(2, LodRingQuality.superShift(25, 0));
        assertEquals(3, LodRingQuality.superShift(26, 0));
        assertEquals(2, LodRingQuality.superShift(25, 1));
        assertEquals(3, LodRingQuality.superShift(26, 1));
    }

    @Test
    void shiftMapsToExpectedBlockWidth() {
        assertEquals(1, LodRingQuality.superBlockWidth(0));
        assertEquals(2, LodRingQuality.superBlockWidth(1));
        assertEquals(4, LodRingQuality.superBlockWidth(2));
        assertEquals(8, LodRingQuality.superBlockWidth(3));
    }
}
