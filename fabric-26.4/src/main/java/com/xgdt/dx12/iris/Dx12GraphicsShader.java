package com.xgdt.dx12.iris;

import com.xgdt.dx12.dx12.Dx12GpuBuffer;
import com.xgdt.dx12.dx12.Dx12Native;
import java.util.BitSet;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.PriorityBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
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
    private static final AtomicLong JOB_SEQ = new AtomicLong();
    private static final int COMPILER_THREADS = Math.max(2,
        Math.min(8, Runtime.getRuntime().availableProcessors() / 2));
    /**
     * FXC compile of large shader-pack programs takes seconds, so precompiled
     * Iris pipelines are built off the render thread. Jobs with smaller HLSL
     * run first so terrain/sky/composite programs are ready before the huge
     * entity/hand variants.
     */
    private static final ThreadPoolExecutor PIPELINE_EXECUTOR = new ThreadPoolExecutor(
        COMPILER_THREADS, COMPILER_THREADS, 0L, TimeUnit.MILLISECONDS,
        new PriorityBlockingQueue<>(), r -> {
            Thread t = new Thread(r, "Iris DX12 pipeline compiler");
            t.setDaemon(true);
            t.setPriority(Thread.NORM_PRIORITY - 1);
            return t;
        });

    private final Dx12RenderBackend backend;
    private final String name;
    private final PatchedShader source;
    private final ProgramSamplers resources;
    private final DrawUniforms uniforms;
    private final Dx12IrisShaderCompiler.CompiledGraphics compiled;
    private final Set<CompletableFuture<Long>> pending = ConcurrentHashMap.newKeySet();
    private volatile boolean closed;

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
        FramebufferDescription fb = state.framebuffer();
        BitSet written = this.source.writtenAttachments();
        Dx12GpuBuffer zero = null;
        if (state.zeroVertexBuffer() instanceof Dx12GpuBuffer dx12) {
            zero = dx12;
        }
        int zeroSlot = state.zeroVertexBuffer() != null && state.vanillaPipeline() != null
            ? net.irisshaders.iris.pipeline.transform.WorldShaderTransformer
                .fallbackVertexBinding(state.vertexFormats())
            : -1;
        boolean hasDepth = state.depthState() != null;
        if ("1".equals(System.getenv("DX12_LOG_IRIS"))) {
            System.err.println("[iris-dx12] createPipeline '" + this.name + "' colors="
                + fb.colorAttachmentCount() + " written=" + written + " outputLoc="
                + state.outputLocations() + " blends=" + state.blendModes() + " depth="
                + hasDepth + " vanilla=" + (state.vanillaPipeline() != null));
        }

        if (!background) {
            long handle = 0L;
            try {
                handle = Dx12IrisPipelineBuilder.createGraphics(this.name, state, written,
                    this.compiled.plan(), this.compiled.vertexHlsl(),
                    this.compiled.geometryHlsl(), this.compiled.fragmentHlsl());
            } catch (Throwable t) {
                LOGGER.error("Iris DX12: failed to compile pipeline {} ({})", this.name, state,
                    t);
            }
            return new Dx12GraphicsPipeline(this, CompletableFuture.completedFuture(handle),
                fb, hasDepth, zero, zeroSlot);
        }

        CompletableFuture<Long> future = new CompletableFuture<>();
        this.pending.add(future);
        future.whenComplete((result, failure) -> this.pending.remove(future));
        long weight = (long) this.compiled.vertexHlsl().length()
            + (this.compiled.geometryHlsl() == null ? 0 : this.compiled.geometryHlsl().length())
            + this.compiled.fragmentHlsl().length();
        PIPELINE_EXECUTOR.execute(new CompileJob(JOB_SEQ.getAndIncrement(), weight, () -> {
            long handle = 0L;
            try {
                if (!this.closed) {
                    handle = Dx12IrisPipelineBuilder.createGraphics(this.name, state, written,
                        this.compiled.plan(), this.compiled.vertexHlsl(),
                        this.compiled.geometryHlsl(), this.compiled.fragmentHlsl());
                }
            } catch (Throwable t) {
                LOGGER.error("Iris DX12: failed to compile pipeline {} ({})", this.name, state,
                    t);
                handle = 0L;
            }
            if (this.closed || future.isCancelled()) {
                if (handle != 0L) {
                    Dx12Native.dx12DestroyPipeline(handle);
                }
                future.complete(0L);
                return;
            }
            if ("1".equals(System.getenv("DX12_LOG_IRIS"))) {
                System.err.println("[iris-dx12] async pipeline '" + this.name + "' handle="
                    + Long.toHexString(handle) + " closed=" + this.closed + " cancelled="
                    + future.isCancelled());
            }
            if (!future.complete(handle) && handle != 0L) {
                Dx12Native.dx12DestroyPipeline(handle);
            }
        }));
        return new Dx12GraphicsPipeline(this, future, fb, hasDepth, zero, zeroSlot);
    }

    Dx12IrisBindings.Snapshot snapshot(Dx12GraphicsPipeline pipeline) {
        return Dx12IrisBindings.snapshot(this.backend, this.compiled.plan(), this.resources,
            this.uniforms);
    }

    @Override
    public void cancelCompilation() {
        for (CompletableFuture<Long> future : this.pending) {
            future.cancel(false);
        }
        this.pending.clear();
    }

    @Override
    public void close() {
        if (this.closed) {
            return;
        }
        this.closed = true;
        this.cancelCompilation();
    }

    private static final class CompileJob implements Runnable, Comparable<CompileJob> {
        private final long seq;
        private final long weight;
        private final Runnable task;

        private CompileJob(long seq, long weight, Runnable task) {
            this.seq = seq;
            this.weight = weight;
            this.task = task;
        }

        @Override
        public void run() {
            this.task.run();
        }

        @Override
        public int compareTo(CompileJob other) {
            int c = Long.compare(this.weight, other.weight);
            return c != 0 ? c : Long.compare(this.seq, other.seq);
        }
    }
}
