package com.xgdt.dx12.iris;

import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.xgdt.dx12.dx12.Dx12GpuBuffer;
import com.xgdt.dx12.dx12.Dx12Native;
import net.irisshaders.iris.backend.ComputePipeline;
import net.irisshaders.iris.pipeline.transform.PatchedShader;
import net.irisshaders.iris.samplers.ProgramSamplers;
import net.irisshaders.iris.shaderpack.FilledIndirectPointer;
import net.irisshaders.iris.uniforms.buffer.DrawUniforms;
import org.joml.Vector3i;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** DX12-backed Iris compute pipeline. */
final class Dx12ComputePipeline implements ComputePipeline {
    private static final Logger LOGGER = LoggerFactory.getLogger("gl4dx12/iris");

    private final Dx12RenderBackend backend;
    private final String name;
    private final ProgramSamplers resources;
    private final DrawUniforms uniforms;
    private final Dx12IrisShaderCompiler.CompiledCompute compiled;
    private final long handle;
    private final Vector3i localSize;
    private boolean closed;

    Dx12ComputePipeline(Dx12RenderBackend backend, String name, PatchedShader source,
        ProgramSamplers resources, DrawUniforms uniforms,
        Dx12IrisShaderCompiler.CompiledCompute compiled) {
        this.backend = backend;
        this.name = name;
        this.resources = resources;
        this.uniforms = uniforms;
        this.compiled = compiled;
        this.localSize = new Vector3i(compiled.localX(), compiled.localY(), compiled.localZ());
        long created = 0L;
        try {
            created = Dx12IrisPipelineBuilder.createCompute(name, compiled.plan(),
                compiled.computeHlsl());
        } catch (Throwable t) {
            LOGGER.error("Iris DX12: failed to compile compute pipeline {}", name, t);
        }
        this.handle = created;
    }

    @Override
    public Vector3i localSize() {
        return new Vector3i(this.localSize);
    }

    @Override
    public void dispatch(Vector3i groups, FilledIndirectPointer indirect) {
        if (this.closed || this.handle == 0L) {
            return;
        }
        try {
            Dx12IrisBindings.Snapshot snapshot = Dx12IrisBindings.snapshot(this.backend,
                this.compiled.plan(), this.resources, this.uniforms);
            Dx12IrisBindings.preparePush(this.backend, snapshot, null, 0);
            this.backend.encoder().dx12EnsureOpen();
            boolean isIndirect = indirect != null;
            long indirectBuffer = 0L;
            long indirectOffset = 0L;
            if (isIndirect) {
                GpuBuffer buffer = indirect.buffer();
                if (!(buffer instanceof Dx12GpuBuffer dx)) {
                    throw new IllegalStateException("Iris DX12: indirect buffer is not DX12");
                }
                indirectBuffer = dx.handle();
                indirectOffset = indirect.offset();
            }
            Dx12Native.dx12IrisComputeDispatch(this.backend.encoder().nativeHandle(),
                this.handle, snapshot.types, snapshot.buffers, snapshot.offsets,
                snapshot.lengths, snapshot.texelFormats, snapshot.views, snapshot.samplers,
                isIndirect, indirectBuffer, indirectOffset, groups.x, groups.y, groups.z);
        } catch (Throwable t) {
            LOGGER.error("Iris DX12: compute dispatch failed for {}", this.name, t);
        }
    }

    @Override
    public void close() {
        if (this.closed) {
            return;
        }
        this.closed = true;
        if (this.handle != 0L) {
            Dx12Native.dx12DestroyComputePipelineEx(this.handle);
        }
    }
}
