package com.xgdt.dx12.lod;

/**
 * 体素 LOD 与原版视距方阵的覆盖关系（纯策略，便于单测）。
 *
 * <p>原版在任何高度都会完整绘制以相机区块为中心的 {@code (2rd+1)²} 方阵
 * （垂直遮挡遍历已由 {@code SectionOcclusionGraphVerticalMixin} 放宽），
 * 圈内的体素网格只会被原版覆盖遮罩逐像素丢弃，却仍然要建网、上传、做顶点
 * 变换——它占掉了近一半的面数预算，把远景挤得只剩很小的半径。
 *
 * <p>因此圈内体素不再需要。为了接缝安全，保留最外一圈（距离恰好等于
 * {@code renderDistance}）作为重叠带：这一圈由原版盖住，但它能保证原版方阵
 * 边缘与体素带之间没有一格的裂缝。
 */
public final class LodInnerCoverage {
    private LodInnerCoverage() {
    }

    /**
     * 该区块是否完全落在原版视距方阵的<b>内部</b>，可以跳过体素建网。
     *
     * <p>距离用 Chebyshev（方形）度量，和原版提交的方阵一致。最外一圈
     * （{@code cheb == renderDistance}）返回 {@code false}，保留为重叠带。
     *
     * @param renderDistance 原版视距（区块）
     */
    public static boolean insideVanillaCore(int chunkX, int chunkZ,
                                            int cameraChunkX, int cameraChunkZ,
                                            int renderDistance) {
        if (renderDistance <= 0) {
            return false;
        }
        int cheb = Math.max(Math.abs(chunkX - cameraChunkX),
            Math.abs(chunkZ - cameraChunkZ));
        return cheb < renderDistance;
    }
}
