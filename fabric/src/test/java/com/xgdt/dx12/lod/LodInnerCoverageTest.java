package com.xgdt.dx12.lod;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

/**
 * 内圈体素跳过策略回归测试。
 *
 * <p>原版方阵内部由原版自己绘制，体素再建一遍只会在覆盖遮罩里被丢弃，却仍然
 * 消耗建网、上传和顶点预算。这里钉死「内部跳过、最外一圈保留为重叠带」的边界，
 * 避免以后又把整圈内圈体素建回来。
 */
class LodInnerCoverageTest {

    @Test
    void skipsChunksStrictlyInsideVanillaSquare() {
        assertTrue(LodInnerCoverage.insideVanillaCore(0, 0, 0, 0, 8));
        assertTrue(LodInnerCoverage.insideVanillaCore(7, -7, 0, 0, 8));
        // 方形度量：只要有一个轴到边就不算内部。
        assertFalse(LodInnerCoverage.insideVanillaCore(8, 0, 0, 0, 8));
        assertFalse(LodInnerCoverage.insideVanillaCore(0, -8, 0, 0, 8));
        assertFalse(LodInnerCoverage.insideVanillaCore(9, 9, 0, 0, 8));
    }

    @Test
    void keepsOutermostRingAsOverlap() {
        for (int d = -8; d <= 8; d++) {
            // 边界环（cheb == rd）必须保留，用于填住原版方阵与体素带之间的缝。
            assertFalse(LodInnerCoverage.insideVanillaCore(8, d, 0, 0, 8));
            assertFalse(LodInnerCoverage.insideVanillaCore(d, -8, 0, 0, 8));
        }
    }

    @Test
    void isRelativeToCameraChunk() {
        // 相机移动后方阵整体平移，判定必须跟相机区块走，而不是世界原点。
        assertTrue(LodInnerCoverage.insideVanillaCore(100, 100, 100, 100, 4));
        assertTrue(LodInnerCoverage.insideVanillaCore(103, 97, 100, 100, 4));
        assertFalse(LodInnerCoverage.insideVanillaCore(104, 100, 100, 100, 4));
    }

    @Test
    void zeroRenderDistanceSkipsNothing() {
        assertFalse(LodInnerCoverage.insideVanillaCore(0, 0, 0, 0, 0));
    }
}
