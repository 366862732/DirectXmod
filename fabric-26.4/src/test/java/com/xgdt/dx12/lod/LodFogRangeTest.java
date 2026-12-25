package com.xgdt.dx12.lod;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;

/**
 * 雾终点必须跟着实际几何覆盖收缩，否则地平线会露出没有几何的天空带。
 */
class LodFogRangeTest {

    @Test
    void fogEndsAtActualCoverage() {
        // 预算满了只铺到 1920：雾必须在 1920 结束，而不是继续留在 2048。
        assertEquals(1920.0f, LodFogRange.far(1920.0f, 2048.0f));
        assertEquals(1280.0f, LodFogRange.far(1280.0f, 2048.0f));
    }

    @Test
    void fogNeverExceedsGeometryRadius() {
        assertEquals(2048.0f, LodFogRange.far(2048.0f, 2048.0f));
        // 覆盖算多了也不能把雾推到几何外面。
        assertEquals(2048.0f, LodFogRange.far(2560.0f, 2048.0f));
    }

    @Test
    void noCoverageKeepsLegacyFog() {
        // 还没有 LOD 时保持原行为，避免刚进世界出现贴脸雾。
        assertEquals(2048.0f, LodFogRange.far(0.0f, 2048.0f));
        assertEquals(2048.0f, LodFogRange.far(32.0f, 2048.0f));
        assertEquals(2048.0f, LodFogRange.far(64.0f, 2048.0f));
    }

    @Test
    void earlyCoverageDoesNotFogTheCamera() {
        // LOD 刚铺到 128/512 时，雾最多压到 256，不会跟着贴到脸上。
        assertEquals(256.0f, LodFogRange.far(128.0f, 2048.0f));
        assertEquals(512.0f, LodFogRange.far(512.0f, 2048.0f));
    }
}
