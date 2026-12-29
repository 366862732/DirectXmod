package com.xgdt.dx11.dx11;

/**
 * Optional extension implemented by a D3D11 render pass that can issue an
 * instanced non-indexed draw.
 *
 * <p>The vanilla {@code RenderPass.draw} entry point always draws one
 * instance.  OpenGL {@code glDrawArraysInstanced} and indirect array draws
 * carry an instance count, so the compatibility layer detects this interface
 * and forwards the real count to the native pass.</p>
 */
public interface Dx11InstancedRenderPass {
    /**
     * Issues a non-indexed instanced draw.
     *
     * @param firstVertex   first vertex index
     * @param vertexCount   vertices per instance
     * @param instanceCount number of instances
     */
    void drawInstanced(int firstVertex, int vertexCount, int instanceCount);
}
