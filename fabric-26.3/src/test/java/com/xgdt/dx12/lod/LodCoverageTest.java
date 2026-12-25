package com.xgdt.dx12.lod;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;

/**
 * 近圈/远景拼接回归测试：两套网格必须无重叠、无环缝，雾半径也只能覆盖真正连续的区域。
 */
class LodCoverageTest {

    @Test
    void nearRingCoversExactly64x64ChunkSquare() {
        // 32 环、每环 -d-1..d，正好 64 个偏移；负方向从 -32 开始。
        int min = 0;
        int max = 0;
        int cells = 0;
        for (int d = 0; d < 32; d++) {
            for (int dz = -d - 1; dz <= d; dz++) {
                for (int dx = -d - 1; dx <= d; dx++) {
                    if (LodCoverage.nearRing(dx) != d && LodCoverage.nearRing(dz) != d) {
                        continue;
                    }
                    cells++;
                    min = Math.min(min, Math.min(dx, dz));
                    max = Math.max(max, Math.max(dx, dz));
                }
            }
        }
        assertEquals(64 * 64, cells);
        assertEquals(-32, min);
        assertEquals(31, max);
        // -32..31 正好对应超块 -8..7，远景从第 8 环开始不会和近圈重叠。
        assertEquals(-8, Math.floorDiv(min, 4));
        assertEquals(7, Math.floorDiv(max, 4));
    }

    @Test
    void nearRingIsMonotonicAcrossZero() {
        assertEquals(0, LodCoverage.nearRing(-1));
        assertEquals(0, LodCoverage.nearRing(0));
        assertEquals(1, LodCoverage.nearRing(-2));
        assertEquals(1, LodCoverage.nearRing(1));
        assertEquals(31, LodCoverage.nearRing(-32));
        assertEquals(31, LodCoverage.nearRing(31));
    }

    @Test
    void coverageFollowsTheFarthestContinuousRing() {
        // 近圈缺一环时其它近圈块照常画，不能因此把远景整圈雾掉。
        assertEquals(2048.0f, LodCoverage.continuousCoverRadius(20, 32, 32));
        // 远景只连续铺到第 9 环：覆盖到 576，正好接上 512。
        assertEquals(576.0f, LodCoverage.continuousCoverRadius(32, 9, 32));
        assertEquals(2048.0f, LodCoverage.continuousCoverRadius(32, 32, 32));
        // 远景还没建：覆盖停在近圈，雾不会跑到 2048。
        assertEquals(512.0f, LodCoverage.continuousCoverRadius(32, 0, 32));
    }
}
