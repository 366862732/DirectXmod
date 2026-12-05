package com.xgdt.dx12.lod;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;

/**
 * 体素锚点稳定性回归测试。
 *
 * <p>锚点吸附到 16384 方块的格子原点后，相机可能本来就离锚点很远（格子边缘）。
 * 以前 {@code ensureAnchor} 用「相机到锚点距离 &lt; 8192」做早退，这种位置下条件
 * 永远不成立，于是每帧都重新吸附到同一个锚点、清空全部网格缓存并递增代次 ——
 * 表现就是玩家飞回旧区域以后近处地形整片消失。
 *
 * <p>这个测试只验证「同一个格子内重复调用不改变锚点/代次」。
 */
class LodVoxelCacheAnchorTest {

    @Test
    void sameSnapCellDoesNotInvalidateCache() {
        LodVoxelCache cache = LodVoxelCache.getInstance();
        // 相机落在 z = -16384 这一格里，但离格子原点 15000 格（旧实现会每帧重建）。
        cache.ensureAnchor(120, -16384 + 15000);
        int anchorX = cache.anchorX();
        int anchorZ = cache.anchorZ();
        int generation = cache.generation();

        // 同一格内移动：不能再清缓存。
        for (int i = 0; i < 8; i++) {
            cache.ensureAnchor(120 + i, -16384 + 15000 + i);
        }
        assertEquals(anchorX, cache.anchorX(), "同一吸附格内锚点 X 不应变化");
        assertEquals(anchorZ, cache.anchorZ(), "同一吸附格内锚点 Z 不应变化");
        assertEquals(generation, cache.generation(), "同一吸附格内不应递增代次/清缓存");
    }

    @Test
    void crossingSnapCellMovesAnchorOnce() {
        LodVoxelCache cache = LodVoxelCache.getInstance();
        cache.ensureAnchor(0, 0);
        int generation = cache.generation();

        // 跨过 +16384 边界：锚点换到新格子，代次只涨一次。
        cache.ensureAnchor(0, 16384 + 5);
        assertEquals(16384, cache.anchorZ(), "跨格后锚点应吸附到新格原点");
        assertEquals(generation + 1, cache.generation(), "跨格应只递增一次代次");

        // 之后在新格里继续移动，不应再变。
        cache.ensureAnchor(0, 16384 + 15000);
        assertEquals(16384, cache.anchorZ());
        assertEquals(generation + 1, cache.generation());
    }
}
