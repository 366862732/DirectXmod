package com.xgdt.dx12.lod;

/**
 * 近圈区块方阵与远景超块的拼接策略（纯函数，便于单测）。
 *
 * <p>近圈按 16 方块区块建网，远景按 64 方块超块建网。两套网格必须严格铺满
 * 同一片平面、既不重叠也不留缝：
 *
 * <ul>
 *   <li>近圈偏移取 {@code -chunkRadius..chunkRadius-1}，恰好铺满超块
 *       {@code -nearSuperRadius..nearSuperRadius-1}；</li>
 *   <li>远景从 {@code nearSuperRadius} 环开始，并跳过落在近圈方阵里的超块
 *       （{@code d=nearSuperRadius} 环里 x=-8 / z=-8 的那两行）。</li>
 * </ul>
 *
 * <p>以前近圈用对称的 {@code -chunkRadius+1..chunkRadius-1}，负方向少 16 格，
 * 远景最内环会把同一片地形再画一遍（最宽 47 格重叠）。两份网格深度几乎相同，
 * 相机一动就 z-fighting / 闪面。
 */
public final class LodCoverage {
    private LodCoverage() {
    }

    /**
     * 近圈方阵里某个区块偏移所在的环号。
     *
     * <p>偏移范围是 {@code -chunkRadius..chunkRadius-1}，中心落在 -1 与 0 之间，
     * 因此 -1 与 0 同属第 0 环，-chunkRadius 与 chunkRadius-1 同属最后一环。
     */
    public static int nearRing(int offset) {
        return offset >= 0 ? offset : -offset - 1;
    }

    /**
     * 真正连续无洞的覆盖半径：近圈完整环和远景完整环的较大者。
     *
     * <p>{@code outerRing} 只统计「从中心起连续完整」的环，缺一块就会停住；
     * 但近圈实际仍然会画其它已建好的块，所以这里不能因为某一环缺块就把整圈
     * 远景隐藏（那会让雾贴到很近处，看起来像地形整片消失）。远景自身用
     * {@code farOuterRing} 保证是从近圈外缘连续铺出去的。
     */
    public static float continuousCoverRadius(int outerRing, int farOuterRing, int chunkRadius) {
        return Math.max(outerRing * 16.0f, farOuterRing * 64.0f);
    }
}
