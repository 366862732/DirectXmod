package com.xgdt.dx12.lod;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

import org.junit.jupiter.api.Test;

/**
 * 体素锚点稳定性回归测试。
 *
 * <p>锚点必须是「相对相机」的：只要相机没离开当前锚点 {@code ANCHOR_LIMIT} 格，
 * 就不能换锚点/清缓存。旧实现把锚点吸附到全局 16384 网格，世界原点正好是格子
 * 边界，相机在 z=0 附近走一步（0 → -1）锚点就在 0 和 -16384 之间来回跳，每次
 * 都清空整份网格缓存 —— 近处地形看起来在反复「全量重载」，雾也跟着收到 256 格。
 */
class LodVoxelCacheAnchorTest {

    @Test
    void originBoundaryDoesNotFlipAnchor() {
        LodVoxelCache cache = LodVoxelCache.getInstance();
        cache.ensureAnchor(0, 0);
        int anchorX = cache.anchorX();
        int anchorZ = cache.anchorZ();
        int generation = cache.generation();

        // 相机在 z=0 附近来回走：旧实现每次跨过 0 都会 0 ↔ -16384 跳一次。
        for (int i = 0; i < 16; i++) {
            cache.ensureAnchor(0, -i);
            cache.ensureAnchor(0, i);
        }
        assertEquals(anchorX, cache.anchorX(), "原点附近来回移动不应换锚点 X");
        assertEquals(anchorZ, cache.anchorZ(), "原点附近来回移动不应换锚点 Z");
        assertEquals(generation, cache.generation(), "原点附近来回移动不应清空缓存");
    }

    @Test
    void smallMovementKeepsAnchor() {
        LodVoxelCache cache = LodVoxelCache.getInstance();
        cache.ensureAnchor(500_000, 500_000);
        int anchorX = cache.anchorX();
        int anchorZ = cache.anchorZ();
        int generation = cache.generation();

        for (int i = 1; i <= 64; i++) {
            cache.ensureAnchor(500_000 + i * 100, 500_000 - i * 100);
        }
        assertEquals(anchorX, cache.anchorX(), "锚点 8192 格内移动不应换锚点 X");
        assertEquals(anchorZ, cache.anchorZ(), "锚点 8192 格内移动不应换锚点 Z");
        assertEquals(generation, cache.generation(), "锚点 8192 格内移动不应清空缓存");
    }

    @Test
    void farMovementMovesAnchorOnce() {
        LodVoxelCache cache = LodVoxelCache.getInstance();
        cache.ensureAnchor(-900_000, -900_000);
        int anchorX = cache.anchorX();
        int generation = cache.generation();

        // 超过 8192：换到相机所在的 64 方块格，代次只涨一次。
        cache.ensureAnchor(-900_000 + 9000, -900_000);
        int expected = Math.floorDiv(-900_000 + 9000, 64) * 64;
        assertEquals(expected, cache.anchorX(), "换锚点后应对齐到相机所在的 64 方块格");
        assertNotEquals(anchorX, cache.anchorX(), "超过 8192 应换锚点");
        assertEquals(generation + 1, cache.generation(), "换锚点只应递增一次代次");

        // 换完就在相机脚下，继续走一段不能再换。
        cache.ensureAnchor(-900_000 + 9000 + 2000, -900_000);
        assertEquals(generation + 1, cache.generation());
    }
}
