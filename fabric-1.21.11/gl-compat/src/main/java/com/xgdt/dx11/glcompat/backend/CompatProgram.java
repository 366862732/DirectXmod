package com.xgdt.dx11.glcompat.backend;

import com.mojang.blaze3d.buffers.GpuBuffer;
import com.mojang.blaze3d.buffers.GpuBufferSlice;
import com.xgdt.dx11.dx11.GlCompatService;
import com.xgdt.dx11.dx11.GlCompatService.GlComputeHandle;
import com.xgdt.dx11.dx11.GlCompatService.GlProgramHandle;
import java.util.HashMap;
import java.util.Map;
import org.jspecify.annotations.Nullable;

/**
 * GL program state: the compiled handle from {@link GlCompatService}, the
 * uniform scratch bytes, sampler unit assignments and link status.
 *
 * <p>GL uniform locations are the std140 byte offsets the service reflected
 * from SPIR-V, so {@code glUniform*} writes land at the exact cbuffer position
 * and {@code glGetUniformLocation} is a table lookup.</p>
 */
public final class CompatProgram {
    public final int id;
    public @Nullable GlProgramHandle handle;
    /** Active attribute -> GL location, resolved at link time. */
    public final Map<String, Integer> attributeLocations = new HashMap<>();
    /**
     * Explicit {@code glBindAttribLocation} bindings recorded before link.
     * These override the declaration-order default assignment.
     */
    public final Map<String, Integer> requestedAttributeLocations = new HashMap<>();
    /**
     * Explicit {@code layout(location = N)} attribute locations declared in
     * the vertex shader. GL gives these precedence over
     * {@code glBindAttribLocation}.
     */
    public final Map<String, Integer> layoutAttributeLocations = new HashMap<>();
    /** GL location -> active attribute, the reverse of {@link #attributeLocations}. */
    public final Map<Integer, String> attributeNamesByLocation = new HashMap<>();
    /** Explicit {@code glBindFragDataLocation} bindings (single D3D11 target). */
    public final Map<String, Integer> fragDataLocations = new HashMap<>();
    /**
     * Explicit uniform blocks declared by the program source, in link order.
     * GL block indices index this list; the synthetic
     * {@code GlCompatUniforms} block carries the staged uniforms instead.
     */
    public final java.util.List<String> uniformBlockNames = new java.util.ArrayList<>();
    /** Uniform-block name -> GL uniform-block binding, from glUniformBlockBinding. */
    public final Map<String, Integer> uniformBlockBindings = new HashMap<>();
    /** Sampler name -> texture unit, from glUniform1i on sampler locations. */
    public final Map<String, Integer> samplerUnits = new HashMap<>();
    /** Uniform scratch; uploaded on the next draw when the high-water moved. */
    public byte[] uniformScratch = new byte[256];
    /** High-water mark of bytes written since the last upload. */
    public int uniformBytes;
    public boolean uniformDirty;
    public String infoLog = "";
    public boolean linked;
    public @Nullable GpuBuffer uniformBuffer;
    /** Non-null for a linked compute program. */
    public @Nullable GlComputeHandle computeHandle;
    /**
     * Terrain-diagnostic state: 0 unchecked, 1 program has no region uniform,
     * 2 diagnostic already evaluated. Keeps a string lookup off the draw path.
     */
    public int chunkDiagnosticState;
    /** Cached uniform-block slice reused across draws while storage is unchanged. */
    public @Nullable GpuBufferSlice uniformBlockSlice;
    public @Nullable GpuBuffer uniformBlockSliceBuffer;
    public int uniformBlockSliceBytes = -1;
    /** Storage-image name -> GL image unit, from glUniform1i on its location. */
    public final Map<String, Integer> imageUnits = new HashMap<>();

    public CompatProgram(int id) {
        this.id = id;
    }

    public void ensureScratch(int bytes) {
        if (bytes > this.uniformScratch.length) {
            int grown = Math.max(bytes, this.uniformScratch.length * 2);
            this.uniformScratch = java.util.Arrays.copyOf(this.uniformScratch, grown);
        }
    }

    public void release() {
        if (this.uniformBuffer != null && !this.uniformBuffer.isClosed()) {
            this.uniformBuffer.close();
            this.uniformBuffer = null;
        }
        if (this.computeHandle != null) {
            this.computeHandle.close();
            this.computeHandle = null;
        }
    }
}
