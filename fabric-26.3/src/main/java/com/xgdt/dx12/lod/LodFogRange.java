package com.xgdt.dx12.lod;

/**
 * 体素 LOD 雾终点与实际几何覆盖的关系（纯策略，便于单测）。
 *
 * <p>以前雾终点固定取几何预算半径（2048），但面数预算被打满时实际只铺到
 * 1920 左右：1920~1945 既没有几何、雾也还没开始，地平线上会留下一条持续存在
 * 的「天空蓝带」，相机一动还会随外圈网格进出闪烁。更糟的是地图边界/缺失区块
 * 让覆盖永久停在更近处时，这条带会宽到几百格。
 *
 * <p>雾终点必须不超过「已经连续铺满」的半径：最外圈几何刚好被雾完全吞掉，
 * 看不到硬切边。覆盖变大时雾再跟着外移（渲染端做缓动），不会出现整片远景
 * 突然从雾里冒出来的跳变。
 */
public final class LodFogRange {
    private LodFogRange() {
    }

    /**
     * 雾终点（方块）。
     *
     * @param coverage   当前连续覆盖半径（{@code 0} 表示还没有体素几何）
     * @param geometryRadius 几何预算半径（通常是 2048）
     * @return 覆盖不足 {@code 64} 时返回几何半径（此时没有 LOD 可遮）；
     *         否则取覆盖半径与几何半径的较小值，并至少保留 {@code 256} 格，
     *         避免刚进世界、LOD 还在 1~2 圈时雾贴脸。
     */
    public static float far(float coverage, float geometryRadius) {
        if (coverage <= 64.0f) {
            return geometryRadius;
        }
        return Math.min(geometryRadius, Math.max(256.0f, coverage));
    }
}
