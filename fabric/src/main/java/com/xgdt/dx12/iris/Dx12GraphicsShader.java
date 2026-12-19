package com.xgdt.dx12.iris;

import com.xgdt.dx12.dx12.Dx12GpuBuffer;
import java.util.BitSet;
import net.irisshaders.iris.backend.FramebufferDescription;
import net.irisshaders.iris.backend.GraphicsPipeline;
import net.irisshaders.iris.backend.GraphicsShader;
import net.irisshaders.iris.backend.PipelineState;
import net.irisshaders.iris.pipeline.transform.PatchedShader;
import net.irisshaders.iris.samplers.ProgramSamplers;
import net.irisshaders.iris.uniforms.buffer.DrawUniforms;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** DX12-backed Iris GraphicsShader: compiles HLSL once and creates PSOs on demand. */
final class Dx12GraphicsShader implements GraphicsShader {
    private static final Logger LOGGER = LoggerFactory.getLogger("gl4dx12/iris");

    private final Dx12RenderBackend backend;
    private final String name;
    private final PatchedShader source;
    private final ProgramSamplers resources;
    private final DrawUniforms uniforms;
    private final Dx12IrisShaderCompiler.CompiledGraphics compiled;
    private boolean closed;

    Dx12GraphicsShader(Dx12RenderBackend backend, String name, PatchedShader source,
        ProgramSamplers resources, DrawUniforms uniforms,
        Dx12IrisShaderCompiler.CompiledGraphics compiled) {
        this.backend = backend;
        this.name = name;
        this.source = source;
        this.resources = resources;
        this.uniforms = uniforms;
        this.compiled = compiled;
    }

    String name() {
        return this.name;
    }

    @Override
    public PatchedShader getSource() {
        return this.source;
    }

    @Override
    public GraphicsPipeline createPipeline(PipelineState state) {
        return this.createPipeline(state, false);
    }

    @Override
    public GraphicsPipeline createPipeline(PipelineState state, boolean background) {
        if (this.closed) {
            throw new IllegalStateException("Iris DX12 shader closed: " + this.name);
        }
        try {
            // Ensure the pipeline state lists match the framebuffer description.
            FramebufferDescription fb = state.framebuffer();
            BitSet written = this.source.writtenAttachments();
            long handle = Dx12IrisPipelineBuilder.createGraphics(this.name, state, written,
                this.compiled.plan(), this.compiled.vertexHlsl(), this.compiled.fragmentHlsl());
            Dx12GpuBuffer zero = null;
            if (state.zeroVertexBuffer() instanceof Dx12GpuBuffer dx12) {
                zero = dx12;
            }
            int zeroSlot = state.zeroVertexBuffer() != null && state.vanillaPipeline() != null
                ? net.irisshaders.iris.pipeline.transform.WorldShaderTransformer
                    .fallbackVertexBinding(state.vertexFormats())
                : -1;
            return new Dx12GraphicsPipeline(this, handle, fb, state.depthState() != null,
                zero, zeroSlot);
        } catch (Throwable t) {
            LOGGER.error("Iris DX12: failed to compile pipeline {} ({})", this.name, state,
                t);
            return new Dx12GraphicsPipeline(this, 0L, state.framebuffer(), false, null, -1);
        }
    }

    Dx12IrisBindings.Snapshot snapshot(Dx12GraphicsPipeline pipeline) {
        return Dx12IrisBindings.snapshot(this.backend, this.compiled.plan(), this.resources,
            this.uniforms);
    }

    @Override
    public void cancelCompilation() {
    }

    @Override
    public void close() {
        if (this.closed) {
            return;
        }
        this.closed = true;
    }
}
