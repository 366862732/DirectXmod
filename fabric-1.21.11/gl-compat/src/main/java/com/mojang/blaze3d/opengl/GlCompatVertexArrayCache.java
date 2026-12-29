package com.mojang.blaze3d.opengl;

import com.mojang.blaze3d.vertex.VertexFormat;
import com.xgdt.dx11.dx11.GlCompatService;
import com.xgdt.dx11.glcompat.backend.GlEmulation;
import org.jspecify.annotations.Nullable;

/**
 * Vertex-array state translation for the D3D11-backed {@link GlCompatDevice}.
 *
 * <p>The GL emulation resolves draw layouts from its VAO state. Engine
 * pipelines describe their layout with a {@link VertexFormat} plus one vertex
 * buffer, so a mod that casts an engine buffer to {@link GlBuffer} and calls
 * {@code vertexArrayCache().bindVertexArray(format, buffer)} gets the same
 * state a real GL backend would install: attribute formats from the format's
 * elements and a slot-0 vertex buffer binding.</p>
 */
public final class GlCompatVertexArrayCache extends VertexArrayCache {
    public static final GlCompatVertexArrayCache INSTANCE = new GlCompatVertexArrayCache();

    private GlCompatVertexArrayCache() {
    }

    @Override
    public void bindVertexArray(VertexFormat format, @Nullable GlBuffer buffer) {
        GlEmulation.get().bindEngineVertexArray(
            format, buffer == null ? 0 : GlCompatService.engineBufferGlName(buffer));
    }
}
