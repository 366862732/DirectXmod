package com.xgdt.dx11.dx11;

import com.mojang.blaze3d.buffers.GpuBuffer;
import com.mojang.blaze3d.buffers.GpuBufferSlice;
import com.mojang.blaze3d.opengl.GlRenderPass;
import com.mojang.blaze3d.opengl.GlRenderPipeline;
import com.mojang.blaze3d.pipeline.RenderPipeline;
import com.mojang.blaze3d.textures.GpuSampler;
import com.mojang.blaze3d.textures.GpuTextureView;
import com.mojang.blaze3d.textures.TextureFormat;
import com.mojang.blaze3d.vertex.VertexFormat;
import com.xgdt.dx11.config.Dx11Config;
import com.xgdt.dx11.metrics.Dx11Metrics;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.util.Collection;
import java.util.HashMap;
import java.util.Map;
import java.util.function.BiConsumer;
import java.util.function.Supplier;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * D3D11 render pass.  Pipeline state is applied immediately; uniforms and
 * textures are (re)bound at draw time so the pass behaves like the GL
 * implementation even when the caller changes bindings between draws.
 *
 * <p>Extends {@link GlRenderPass} because shader layers attach custom-pass
 * accessors to that class with a mixin, while the {@code RenderPass} interface
 * only has throwing defaults. Shader packs reach their composite pass through
 * that path, so the D3D11 pass must be a {@code GlRenderPass} for those calls
 * to land on the real implementation. The inherited GL bodies never run; every
 * entry point is overridden below and the custom-pass draw is handed to the
 * optional GL compatibility layer.</p>
 */
final class Dx11RenderPass extends GlRenderPass
    implements Dx11ViewportSettable, Dx11InstancedRenderPass {
    private static final Logger LOGGER = LoggerFactory.getLogger("gl4dx11");
    /**
     * Pipelines whose uniform/texture slot resolution has been dumped. The
     * per-pipeline flag keeps the per-draw check O(1); this counter only caps
     * the output for vanilla pipelines.
     */
    private static final java.util.concurrent.atomic.AtomicInteger VANILLA_DIAGNOSTICS =
        new java.util.concurrent.atomic.AtomicInteger();

    private final Dx11Device device;
    /** Native pass handle; 0 until a lazy pass is materialized by a native draw. */
    private long handle;
    private final GpuTextureView @Nullable [] passColors;
    private final @Nullable GpuTextureView passDepth;
    /** Label kept for lazy native-pass creation. */
    private final @Nullable String passLabel;
    private final boolean debugLogging = Dx11Config.debugLogging();
    private final Map<String, GpuBufferSlice> passUniforms = new HashMap<>();
    private final Map<String, TextureViewAndSampler> passSamplers = new HashMap<>();
    /** Bumped whenever a pass uniform or sampler binding changes. */
    private long bindingsVersion;
    /** Last bindingsVersion whose native bindings are installed in this pass. */
    private long appliedBindingsVersion = -1;
    /**
     * True when the last full binding application resolved at least one
     * texture through the GL-state fallback resolver. Such bindings can change
     * without a pass bindTexture call, so the version shortcut must stay off.
     */
    private boolean bindingsUseEngineResolution;
    /** Reused sink for chain draws; its pipeline is swapped per draw. */
    private final ChainDrawSink chainDrawSink = new ChainDrawSink();
    // Binding caches: what the previous draw in THIS pass actually sent to the
    // native side.  Re-issuing identical uniform uploads meant a Map(WRITE_
    // DISCARD) + memcpy + Unmap per draw; identical texture binds meant four
    // redundant driver calls per draw.  D3D11 context state persists between
    // draws, so an unchanged (buffer, offset, length) / (view, sampler) pair
    // can simply skip the call.  A new pass starts with empty caches and a
    // pipeline change invalidates them (slot mappings differ per pipeline).
    //
    // Context state is shared by every open pass, though: a draw in another
    // pass can replace the vertex/index buffers, SRVs, scissor rectangle or a
    // shared pipeline's constant-buffer contents.  A global epoch records
    // that event, and a pass that has not observed the current epoch clears
    // its caches before comparing state again.  Consecutive draws in one pass
    // keep the cache; any intervening draw elsewhere retires it.
    private static long bindingEpoch;
    private long seenBindingEpoch = -1;
    /** True when another context user has replaced this pass's native state. */
    private boolean contextStale;
    private final Map<String, AppliedUniform> appliedUniforms = new HashMap<>();
    private final Map<String, TextureViewAndSampler> appliedTextures = new HashMap<>();
    /**
     * Last texel-buffer binding sent for each slot.  A texel binding is only
     * re-issued when the buffer, its revision, format or slot changes; the
     * previous code re-sent it and bumped the shared binding epoch on every
     * draw, invalidating every other open pass each frame.
     */
    private final Map<String, AppliedTexelBuffer> appliedTexelBuffers = new HashMap<>();
    private @Nullable RenderPipeline pipelineInfo;
    private @Nullable Dx11RenderPipeline dx11Pipeline;
    private @Nullable Dx11RenderPipeline appliedPipeline;
    private final @Nullable Dx11Buffer[] vertexBuffers = new Dx11Buffer[16];
    private @Nullable Dx11Buffer indexBuffer;
    private VertexFormat.@Nullable IndexType indexType;
    // Viewport and scissor repeat with every draw in a batched pass.  The
    // native pipeline application resets the viewport to the full target, and
    // a foreign context change is repaired by re-applying the last values
    // this pass set.
    private boolean viewportApplied;
    private int viewportX;
    private int viewportY;
    private int viewportWidth;
    private int viewportHeight;
    private boolean scissorApplied;
    private boolean scissorAppliedEnabled;
    private int scissorAppliedX;
    private int scissorAppliedY;
    private int scissorAppliedWidth;
    private int scissorAppliedHeight;
    private boolean closed;
    private boolean blendFactorApplied;
    private float blendFactorR;
    private float blendFactorG;
    private float blendFactorB;
    private float blendFactorA;
    /**
     * GL_FRAMEBUFFER_SRGB state for this pass. The native pass keeps the flag
     * and rebinds its render targets when it changes, so a foreign context
     * change only needs the pipeline re-applied.
     */
    private boolean srgbWrite;
    private boolean srgbWriteApplied;
    private boolean customPassWarningLogged;
    private boolean customPassErrorLogged;
    private long drawCount;
    private long bindingLogCount;

    Dx11RenderPass(
        Dx11Device device,
        long handle,
        GpuTextureView @Nullable [] colorViews,
        @Nullable GpuTextureView depthView,
        @Nullable String passLabel) {
        // GlRenderPass's constructor only initializes fields. The shader
        // layer stores the custom-pass object on this instance; no GL context
        // is involved until the compatibility layer draws it.
        super(null, depthView != null);
        this.device = device;
        this.handle = handle;
        this.passColors = colorViews.clone();
        this.passDepth = depthView;
        this.passLabel = passLabel;
    }

    /**
     * Creates the native pass on first use by a non-custom draw and applies
     * the state this pass recorded while it was lazy.  Clears were already
     * applied through the attachment views at pass open, so the native pass
     * is created without clears and never repeats them.
     */
    private void materialize() {
        if (this.closed || this.handle != 0L) {
            return;
        }
        final long[] colorHandles = new long[this.passColors.length];
        for (int i = 0; i < this.passColors.length; ++i) {
            colorHandles[i] = this.passColors[i] == null
                ? 0L
                : ((Dx11TextureView) this.passColors[i]).handle();
        }
        final long depthHandle = this.passDepth == null
            ? 0L
            : ((Dx11TextureView) this.passDepth).handle();
        final String label = this.passLabel == null ? "" : this.passLabel;
        // A multi-target compat pass materializes with every attachment, not
        // just the first one; holes stay holes.
        this.handle = Dx11Native.nativeCreateRenderPassMulti(
            this.device.nativeHandle(),
            colorHandles,
            depthHandle,
            label);
        Dx11RenderPipeline current = this.dx11Pipeline;
        if (current != null && current.isValid()) {
            Dx11Native.nativePassSetPipeline(this.handle, current.handle());
            this.appliedPipeline = current;
        }
        if (this.viewportApplied) {
            Dx11Native.nativePassSetViewport(
                this.handle,
                this.viewportX,
                this.viewportY,
                this.viewportWidth,
                this.viewportHeight);
        }
        if (this.scissorApplied) {
            Dx11Native.nativePassSetScissor(
                this.handle,
                this.scissorAppliedEnabled,
                this.scissorAppliedX,
                this.scissorAppliedY,
                this.scissorAppliedWidth,
                this.scissorAppliedHeight);
        }
        for (int slot = 0; slot < this.vertexBuffers.length; ++slot) {
            Dx11Buffer buffer = this.vertexBuffers[slot];
            if (buffer != null) {
                Dx11Native.nativePassSetVertexBuffer(this.handle, slot, buffer.handle());
            }
        }
        if (this.indexBuffer != null) {
            Dx11Native.nativePassSetIndexBuffer(
                this.handle,
                this.indexBuffer.handle(),
                this.indexType == VertexFormat.IndexType.INT);
        }
        if (this.blendFactorApplied) {
            Dx11Native.nativePassSetBlendFactor(
                this.handle,
                this.blendFactorR,
                this.blendFactorG,
                this.blendFactorB,
                this.blendFactorA);
        }
        if (this.srgbWriteApplied) {
            Dx11Native.nativePassSetSrgbWrite(this.handle, this.srgbWrite);
        }
        // Native pass creation changes shared context state (it binds render
        // targets and unbinds SRVs), so other cached passes must refresh.
        this.advanceBindingEpoch();
    }

    @Override
    public void pushDebugGroup(Supplier<String> label) {
        // D3D11 has no debug marker without an annotation extension.
    }

    @Override
    public void popDebugGroup() {
    }

    /**
     * Drops the cached native bindings when another pass, clear or present
     * operation has used the shared context since this pass last observed it.
     * D3D11 context state is global, so a pass may draw again with a different
     * pipeline, render targets, vertex buffers, SRVs or scissor rectangle
     * installed by someone else; the next draw has to restore this pass's own
     * state even when its Java-side arguments did not change.
     */
    private void refreshBindingEpoch() {
        if (this.seenBindingEpoch == bindingEpoch) {
            return;
        }
        this.seenBindingEpoch = bindingEpoch;
        this.contextStale = true;
        this.appliedUniforms.clear();
        this.appliedTextures.clear();
        this.appliedTexelBuffers.clear();
    }

    /**
     * Records that this pass changed shared context state.  Every pass that
     * observes the new epoch refreshes its caches before drawing again.
     */
    private void advanceBindingEpoch() {
        this.seenBindingEpoch = ++bindingEpoch;
        this.contextStale = false;
    }

    /**
     * Records a context change made outside any pass (a clear, a present, or
     * another native operation that binds resources directly).  Open passes
     * must reinstall their own pipeline and attachments before their next
     * draw.
     */
    static void noteSharedContextChange() {
        ++bindingEpoch;
    }

    /**
     * Restores this pass's pipeline and attachments after another context user
     * replaced them.  Only the pass's own resources are reinstalled; cached
     * uniform and texture bindings are already cleared by
     * {@link #refreshBindingEpoch()} and are re-issued by the caller.
     */
    private void syncContext() {
        if (!this.contextStale || this.handle == 0L) {
            return;
        }
        Dx11RenderPipeline current = this.dx11Pipeline;
        if (current != null && current.isValid()) {
            Dx11Native.nativePassSetPipeline(this.handle, current.handle());
            if (this.viewportApplied) {
                Dx11Native.nativePassSetViewport(
                    this.handle,
                    this.viewportX,
                    this.viewportY,
                    this.viewportWidth,
                    this.viewportHeight);
            }
            if (this.scissorApplied) {
                Dx11Native.nativePassSetScissor(
                    this.handle,
                    this.scissorAppliedEnabled,
                    this.scissorAppliedX,
                    this.scissorAppliedY,
                    this.scissorAppliedWidth,
                    this.scissorAppliedHeight);
            }
        }
        this.advanceBindingEpoch();
    }

    @Override
    public void setPipeline(RenderPipeline pipeline) {
        if (this.closed) {
            throw new IllegalStateException("Can't use a closed render pass");
        }
        this.refreshBindingEpoch();
        boolean samePipeline = this.pipelineInfo == pipeline
            && this.dx11Pipeline != null
            && this.dx11Pipeline.isValid();
        this.pipelineInfo = pipeline;
        if (GlCompatService.chainDrawHooks()) {
            GlRenderPipeline resolved = super.pipeline;
            if (resolved == null || resolved.info() != pipeline) {
                resolved = GlCompatService.resolveEnginePipeline(pipeline);
            }
            super.pipeline = resolved;
        } else {
            super.pipeline = null;
        }
        Dx11RenderPipeline next =
            samePipeline ? this.dx11Pipeline : this.device.getOrCompilePipeline(pipeline);
        this.dx11Pipeline = next;
        if (!next.isValid()) {
            LOGGER.error("[dx11] Pipeline {} is invalid", pipeline.getLocation());
            return;
        }
        if (this.handle == 0L) {
            // Defer the native pipeline until a non-custom draw materializes
            // this pass.  The native pipeline application resets the viewport
            // to the full target, so mirror that by dropping a previously
            // recorded viewport.
            this.viewportApplied = false;
            this.appliedPipeline = null;
            this.appliedUniforms.clear();
            this.appliedTextures.clear();
            this.appliedTexelBuffers.clear();
            this.appliedBindingsVersion = -1;
            return;
        }
        // The compat layer selects the pipeline before every draw.  Re-applying
        // the identical pipeline is 13 driver calls plus a native allocation,
        // and it also resets the viewport, so the caller has to set it again.
        // A foreign context user (another pass, clear, present) marks this
        // pass stale, and only then must the pipeline be reinstalled.
        if (!this.contextStale && this.appliedPipeline == next) {
            return;
        }
        // Opening or closing another pass replaces the render targets on the
        // native context, so a cached pass must reinstall its own pipeline and
        // attachments before the next draw.
        Dx11Native.nativePassSetPipeline(this.handle, next.handle());
        // The native side restores the full-target viewport on every
        // pipeline application.
        this.viewportApplied = false;
        this.appliedPipeline = next;
        // Slot mappings are per pipeline; start binding caches over.
        this.appliedUniforms.clear();
        this.appliedTextures.clear();
        this.appliedTexelBuffers.clear();
        this.appliedBindingsVersion = -1;
        this.advanceBindingEpoch();
    }

    @Override
    public void bindTexture(
        String name, @Nullable GpuTextureView view, @Nullable GpuSampler sampler) {
        this.refreshBindingEpoch();
        if (view == null && sampler == null) {
            if (this.passSamplers.remove(name) != null) {
                ++this.bindingsVersion;
            }
            return;
        }
        // A null sampler does not mean the view is absent: some callers bind
        // only the texture view and expect the pipeline's sampler (or a sampler
        // shared on the same register) to be used. Keep the view in that case
        // instead of dropping the whole binding.
        Dx11TextureView nextView = view == null ? null : (Dx11TextureView) view;
        Dx11Sampler nextSampler = sampler == null ? null : (Dx11Sampler) sampler;
        TextureViewAndSampler existing = this.passSamplers.get(name);
        if (existing != null
            && existing.view() == nextView
            && existing.sampler() == nextSampler) {
            return;
        }
        this.passSamplers.put(name, new TextureViewAndSampler(nextView, nextSampler));
        ++this.bindingsVersion;
    }

    @Override
    public void setUniform(String name, GpuBuffer buffer) {
        this.setUniform(name, buffer.slice());
    }

    @Override
    public void setUniform(String name, GpuBufferSlice slice) {
        if (this.closed) {
            throw new IllegalStateException("Can't use a closed render pass");
        }
        this.refreshBindingEpoch();
        super.uniforms.put(name, slice);
        GpuBufferSlice existing = this.passUniforms.get(name);
        if (existing != null
            && existing.buffer() == slice.buffer()
            && existing.offset() == slice.offset()
            && existing.length() == slice.length()) {
            return;
        }
        // Texel-buffer slices address arbitrary byte ranges; only constant
        // buffers require the uniform offset alignment. The pipeline may not
        // be set yet, so applyBindings performs the check on uniform slots.
        this.passUniforms.put(name, slice);
        ++this.bindingsVersion;
    }

    private void validateUniformOffset(GpuBufferSlice slice) {
        int alignment = this.device.getUniformOffsetAlignment();
        if (slice.offset() % alignment != 0L) {
            throw new IllegalArgumentException(
                "Uniform buffer offset must be aligned to " + alignment);
        }
    }

    /**
     * Drops a named pass binding. Used when a compatibility sampler loses its
     * backing buffer texture so no stale slice stays bound on later draws.
     */
    void clearUniform(String name) {
        this.refreshBindingEpoch();
        if (this.passUniforms.remove(name) != null) {
            super.uniforms.remove(name);
            this.appliedUniforms.remove(name);
            this.contextStale = true;
            ++this.bindingsVersion;
        }
    }

    @Override
    public void enableScissor(int x, int y, int width, int height) {
        this.refreshBindingEpoch();
        super.enableScissor(x, y, width, height);
        if (this.handle != 0L) {
            this.syncContext();
        }
        if (this.scissorApplied
            && this.scissorAppliedEnabled
            && this.scissorAppliedX == x
            && this.scissorAppliedY == y
            && this.scissorAppliedWidth == width
            && this.scissorAppliedHeight == height) {
            return;
        }
        if (this.handle != 0L) {
            Dx11Native.nativePassSetScissor(this.handle, true, x, y, width, height);
        }
        this.scissorApplied = true;
        this.scissorAppliedEnabled = true;
        this.scissorAppliedX = x;
        this.scissorAppliedY = y;
        this.scissorAppliedWidth = width;
        this.scissorAppliedHeight = height;
        if (this.handle != 0L) {
            this.advanceBindingEpoch();
        }
    }

    @Override
    public void disableScissor() {
        this.refreshBindingEpoch();
        super.disableScissor();
        if (this.handle != 0L) {
            this.syncContext();
        }
        if (this.scissorApplied && !this.scissorAppliedEnabled) {
            return;
        }
        if (this.handle != 0L) {
            Dx11Native.nativePassSetScissor(this.handle, false, 0, 0, 0, 0);
        }
        this.scissorApplied = true;
        this.scissorAppliedEnabled = false;
        if (this.handle != 0L) {
            this.advanceBindingEpoch();
        }
    }

    @Override
    public void setVertexBuffer(int slot, GpuBuffer buffer) {
        if (slot < 0 || slot >= this.vertexBuffers.length) {
            throw new IllegalArgumentException("Vertex buffer slot is out of range: " + slot);
        }
        this.refreshBindingEpoch();
        if (this.handle != 0L) {
            this.syncContext();
        }
        Dx11Buffer next = (Dx11Buffer) buffer;
        if (slot == 0) {
            super.vertexBuffers[0] = next;
        }
        Dx11Metrics.onBufferBind();
        if (this.vertexBuffers[slot] != next) {
            this.vertexBuffers[slot] = next;
            if (this.handle != 0L) {
                Dx11Native.nativePassSetVertexBuffer(
                    this.handle, slot, next == null ? 0L : next.handle());
                this.advanceBindingEpoch();
            }
        }
    }

    @Override
    public void setIndexBuffer(GpuBuffer buffer, VertexFormat.IndexType indexType) {
        this.refreshBindingEpoch();
        if (this.handle != 0L) {
            this.syncContext();
        }
        Dx11Buffer next = (Dx11Buffer) buffer;
        super.indexBuffer = next;
        super.indexType = indexType;
        Dx11Metrics.onBufferBind();
        if (this.indexBuffer != next || this.indexType != indexType) {
            this.indexBuffer = next;
            this.indexType = indexType;
            if (this.handle != 0L) {
                Dx11Native.nativePassSetIndexBuffer(
                    this.handle, next.handle(), indexType == VertexFormat.IndexType.INT);
                this.advanceBindingEpoch();
            }
        }
    }

    @Override
    public void drawIndexed(int baseVertex, int firstIndex, int indexCount, int instanceCount) {
        if (this.closed) {
            return;
        }
        Dx11Metrics.onDraw();
        Dx11Metrics.onIndexedDraw();
        Object customPass = this.customPass();
        if (customPass != null
            && this.drawCustomPass(
                customPass, true, firstIndex, indexCount, baseVertex, instanceCount)) {
            return;
        }
        if (this.tryChainDraw(true, firstIndex, indexCount, baseVertex, instanceCount)) {
            return;
        }
        this.nativeDrawIndexed(baseVertex, firstIndex, indexCount, instanceCount);
    }

    /** Issues an indexed draw against the native pass after applying bindings. */
    private void nativeDrawIndexed(
        int baseVertex, int firstIndex, int indexCount, int instanceCount) {
        if (this.closed) {
            return;
        }
        this.materialize();
        this.applyBindings();
        if (this.closed || this.handle == 0L) {
            return;
        }
        final long draw = ++this.drawCount;
        if (this.debugLogging && draw <= 20) {
            LOGGER.info(
                "[dx11] drawIndexed #{} pipeline={} baseVertex={} firstIndex={} count={} instances={}",
                draw,
                this.dx11Pipeline == null ? "?" : this.dx11Pipeline.info().getLocation(),
                baseVertex,
                firstIndex,
                indexCount,
                instanceCount);
        }
        Dx11Native.nativePassDrawIndexed(
            this.handle, firstIndex, indexCount, baseVertex, instanceCount);
    }

    @Override
    public <T> void drawMultipleIndexed(
        Collection<Draw<T>> draws,
        @Nullable GpuBuffer defaultIndexBuffer,
        VertexFormat.@Nullable IndexType defaultIndexType,
        Collection<String> uniformNames,
        T uniformOwner) {
        VertexFormat.IndexType fallbackType =
            defaultIndexType == null ? VertexFormat.IndexType.SHORT : defaultIndexType;
        for (Draw<T> draw : draws) {
            GpuBuffer drawIndexBuffer =
                draw.indexBuffer() == null ? defaultIndexBuffer : draw.indexBuffer();
            if (drawIndexBuffer != null) {
                this.setIndexBuffer(
                    drawIndexBuffer,
                    draw.indexType() == null ? fallbackType : draw.indexType());
            }
            this.setVertexBuffer(draw.slot(), draw.vertexBuffer());
            BiConsumer<T, UniformUploader> uploader = draw.uniformUploaderConsumer();
            if (uploader != null) {
                uploader.accept(uniformOwner, this::setUniform);
            }
            this.drawIndexed(0, draw.firstIndex(), draw.indexCount(), 1);
        }
    }

    @Override
    public void draw(int firstVertex, int vertexCount) {
        this.drawInstanced(firstVertex, vertexCount, 1);
    }

    @Override
    public void drawInstanced(int firstVertex, int vertexCount, int instanceCount) {
        if (this.closed) {
            return;
        }
        Dx11Metrics.onDraw();
        Object customPass = this.customPass();
        if (customPass != null
            && this.drawCustomPass(
                customPass, false, firstVertex, vertexCount, 0, instanceCount)) {
            return;
        }
        if (this.tryChainDraw(false, firstVertex, vertexCount, 0, instanceCount)) {
            return;
        }
        this.nativeDrawArrays(firstVertex, vertexCount, instanceCount);
    }

    /** Issues a non-indexed draw against the native pass after applying bindings. */
    private void nativeDrawArrays(int firstVertex, int vertexCount, int instanceCount) {
        if (this.closed) {
            return;
        }
        this.materialize();
        this.applyBindings();
        if (this.closed || this.handle == 0L) {
            return;
        }
        final long draw = ++this.drawCount;
        if (this.debugLogging && draw <= 20) {
            LOGGER.info(
                "[dx11] draw #{} pipeline={} firstVertex={} count={} instances={}",
                draw,
                this.dx11Pipeline == null ? "?" : this.dx11Pipeline.info().getLocation(),
                firstVertex,
                vertexCount,
                instanceCount);
        }
        Dx11Native.nativePassDraw(this.handle, firstVertex, vertexCount, instanceCount);
    }

    /**
     * Issues a batch of indexed draws (firstIndex, indexCount, baseVertex,
     * instanceCount per command) after one binding application and one JNI
     * call. The native side repeats the same validation and state setup the
     * single-draw path performs for each command.
     */
    private void nativeDrawIndexedBatch(int[] commands, int commandCount) {
        if (this.closed || commandCount <= 0) {
            return;
        }
        this.materialize();
        this.applyBindings();
        if (this.closed || this.handle == 0L) {
            return;
        }
        this.drawCount += commandCount;
        Dx11Native.nativePassDrawIndexedBatch(this.handle, commands, commandCount);
    }

    /** Non-indexed counterpart of {@link #nativeDrawIndexedBatch}. */
    private void nativeDrawArraysBatch(int[] commands, int commandCount) {
        if (this.closed || commandCount <= 0) {
            return;
        }
        this.materialize();
        this.applyBindings();
        if (this.closed || this.handle == 0L) {
            return;
        }
        this.drawCount += commandCount;
        Dx11Native.nativePassDrawBatch(this.handle, commands, commandCount);
    }

    /**
     * Routes an engine draw through the inherited GL encoder chain when a mod
     * mixin observes that chain, so draw hooks installed on the GL encoder or
     * render pass run. Raw GL draws the chain issues for this pass are captured
     * by a sink that re-issues them as native D3D11 draws with this pass's
     * pipeline and bindings.
     */
    private boolean tryChainDraw(
        boolean indexed, int first, int count, int baseVertex, int instanceCount) {
        if (this.closed || !GlCompatService.chainDrawHooks()) {
            return false;
        }
        GlCompatService.ChainDrawExecutor executor = GlCompatService.chainDrawExecutor();
        RenderPipeline info = this.pipelineInfo;
        Dx11RenderPipeline current = this.dx11Pipeline;
        if (executor == null || info == null || current == null || !current.isValid()) {
            return false;
        }
        GlRenderPipeline resolved = super.pipeline;
        if (resolved == null || resolved.info() != info) {
            resolved = GlCompatService.resolveEnginePipeline(info);
            if (resolved == null || resolved.info() != info) {
                return false;
            }
            super.pipeline = resolved;
        }
        super.vertexBuffers[0] = this.vertexBuffers[0];
        super.indexBuffer = this.indexBuffer;
        super.indexType = this.indexType == null
            ? VertexFormat.IndexType.INT
            : this.indexType;
        ChainDrawSink sink = this.chainDrawSink;
        RenderPipeline previousInfo = sink.info;
        sink.info = info;
        GlCompatService.EngineDrawSink previous =
            GlCompatService.pushEngineDrawSink(sink);
        try {
            return executor.executeDraw(
                this, indexed, first, count, baseVertex, instanceCount, super.indexType);
        } finally {
            GlCompatService.popEngineDrawSink(previous);
            sink.info = previousInfo;
        }
    }

    /** Native draw target for raw GL draws issued inside the chain executor. */
    private final class ChainDrawSink implements GlCompatService.EngineDrawSink {
        private @Nullable RenderPipeline info;

        @Override
        public boolean acceptsPipeline(RenderPipeline candidate) {
            return candidate == this.info;
        }

        @Override
        public void drawIndexed(
            int mode, int typeGL, int count, int firstIndex, int baseVertex, int instances) {
            if (count <= 0 || instances <= 0) {
                return;
            }
            Dx11RenderPass.this.nativeDrawIndexed(
                baseVertex, firstIndex, count, instances);
        }

        @Override
        public void drawArrays(int mode, int firstVertex, int vertexCount, int instances) {
            if (vertexCount <= 0 || instances <= 0) {
                return;
            }
            Dx11RenderPass.this.nativeDrawArrays(
                firstVertex, vertexCount, instances);
        }

        @Override
        public void drawIndexedBatch(int mode, int typeGL, int[] commands, int commandCount) {
            Dx11RenderPass.this.nativeDrawIndexedBatch(commands, commandCount);
        }

        @Override
        public void drawArraysBatch(int mode, int[] commands, int commandCount) {
            Dx11RenderPass.this.nativeDrawArraysBatch(commands, commandCount);
        }
    }

    /**
     * A shader layer adds the custom-pass accessors to {@link GlRenderPass}
     * with a mixin. They do not exist at compile time, so the getter is
     * resolved once from the class the pass extends.
     */
    private static final class CustomPassAccessor {
        static final @Nullable MethodHandle GETTER = lookup();

        private static @Nullable MethodHandle lookup() {
            try {
                return MethodHandles.publicLookup().findVirtual(
                    GlRenderPass.class, "iris$getCustomPass",
                    MethodType.methodType(Object.class));
            } catch (ReflectiveOperationException | SecurityException e) {
                return null;
            }
        }
    }

    private @Nullable Object customPass() {
        MethodHandle getter = CustomPassAccessor.GETTER;
        if (getter == null) {
            return null;
        }
        try {
            return getter.invoke(this);
        } catch (Throwable t) {
            if (!this.customPassWarningLogged) {
                this.customPassWarningLogged = true;
                LOGGER.warn("[dx11] Could not read custom pass state", t);
            }
            return null;
        }
    }

    /**
     * Routes a custom-pass draw through the GL compatibility layer. Returns
     * true when the draw was consumed (including the case where it had to be
     * skipped because no GL program is active); false only when the pass
     * should fall back to its normal D3D11 pipeline.
     */
    private boolean drawCustomPass(
        Object customPass,
        boolean indexed,
        int first,
        int count,
        int baseVertex,
        int instanceCount) {
        GlCompatService.CustomPassDrawer drawer = GlCompatService.customPassDrawer();
        if (drawer == null) {
            if (!this.customPassWarningLogged) {
                this.customPassWarningLogged = true;
                LOGGER.warn(
                    "[dx11] A mod installed a custom render pass, but the GL compatibility "
                        + "layer is not installed; the custom program cannot be drawn");
            }
            return false;
        }
        if (count <= 0 || instanceCount <= 0) {
            return true;
        }
        RenderPipeline info = this.pipelineInfo;
        GpuBuffer vertices = this.vertexBuffers[0];
        if (info == null || vertices == null) {
            if (!this.customPassWarningLogged) {
                this.customPassWarningLogged = true;
                LOGGER.warn(
                    "[dx11] Custom render pass draw before setPipeline/setVertexBuffer; skipped");
            }
            return true;
        }
        try {
            drawer.draw(
                customPass,
                info,
                this.passColors,
                this.passDepth,
                vertices,
                this.indexBuffer,
                this.indexType,
                indexed,
                first,
                count,
                baseVertex,
                instanceCount);
        } catch (RuntimeException e) {
            if (!this.customPassErrorLogged) {
                this.customPassErrorLogged = true;
                LOGGER.error(
                    "[dx11] Custom render pass draw failed; further failures are logged once", e);
            }
        }
        return true;
    }

    /**
     * Sets the D3D11 constant blend factor of this pass (GL {@code
     * glBlendColor}). The factor is stored per pass so a pass switch restores
     * its own value, and repeated draws with the same colour skip the native
     * call.
     */
    void setBlendFactor(float r, float g, float b, float a) {
        if (this.blendFactorApplied
            && Float.floatToIntBits(this.blendFactorR) == Float.floatToIntBits(r)
            && Float.floatToIntBits(this.blendFactorG) == Float.floatToIntBits(g)
            && Float.floatToIntBits(this.blendFactorB) == Float.floatToIntBits(b)
            && Float.floatToIntBits(this.blendFactorA) == Float.floatToIntBits(a)) {
            return;
        }
        this.blendFactorR = r;
        this.blendFactorG = g;
        this.blendFactorB = b;
        this.blendFactorA = a;
        this.blendFactorApplied = true;
        if (this.handle == 0L) {
            return;
        }
        Dx11Native.nativePassSetBlendFactor(this.handle, r, g, b, a);
        this.advanceBindingEpoch();
    }

    /**
     * Selects the sRGB render-target views of this pass's attachments (GL
     * {@code GL_FRAMEBUFFER_SRGB}). Only sRGB-capable textures have a second
     * view; the native side ignores the flag for every other target.
     */
    void setSrgbWrite(boolean enabled) {
        if (this.srgbWriteApplied && this.srgbWrite == enabled) {
            return;
        }
        this.srgbWrite = enabled;
        this.srgbWriteApplied = true;
        if (this.handle == 0L) {
            // Replayed when the lazy native pass materializes.
            return;
        }
        Dx11Native.nativePassSetSrgbWrite(this.handle, enabled);
        this.advanceBindingEpoch();
    }

    @Override
    public void close() {
        this.closed = true;
        if (this.handle != 0L) {
            Dx11Native.nativeDestroyRenderPass(this.handle);
            this.handle = 0L;
            // Destroying a native pass unbinds its targets and SRVs.
            this.seenBindingEpoch = ++bindingEpoch;
        }
    }

    @Override
    public void setViewport(int x, int y, int width, int height) {
        if (this.closed || width <= 0 || height <= 0) {
            return;
        }
        this.refreshBindingEpoch();
        if (this.handle != 0L) {
            this.syncContext();
        }
        if (this.viewportApplied
            && this.viewportX == x
            && this.viewportY == y
            && this.viewportWidth == width
            && this.viewportHeight == height) {
            return;
        }
        if (this.handle != 0L) {
            Dx11Native.nativePassSetViewport(this.handle, x, y, width, height);
        }
        this.viewportApplied = true;
        this.viewportX = x;
        this.viewportY = y;
        this.viewportWidth = width;
        this.viewportHeight = height;
        if (this.handle != 0L) {
            this.advanceBindingEpoch();
        }
    }

    private void applyBindings() {
        if (this.closed) {
            return;
        }
        if (this.handle == 0L) {
            this.materialize();
        }
        this.refreshBindingEpoch();
        Dx11RenderPipeline current = this.dx11Pipeline;
        if (current == null || !current.isValid()) {
            throw new IllegalStateException("Pipeline contains invalid shader program");
        }
        if (!this.contextStale && this.appliedBindingsVersion == this.bindingsVersion
            && !this.bindingsUseEngineResolution && this.appliedUniformsCurrent()) {
            return;
        }
        this.syncContext();
        boolean contextChanged = false;

        final boolean log = this.debugLogging && this.bindingLogCount < 3;
        if (log) {
            ++this.bindingLogCount;
            LOGGER.info(
                "[dx11] bindings for {}: pipeline uniforms={} pass uniforms={} pipeline textures={} pass textures={}",
                current.info().getLocation(),
                current.uniformSlots(),
                this.passUniforms.keySet(),
                current.textureSlots(),
                this.passSamplers.keySet());
        }
        logBindingResolution(current, this.pipelineInfo);

        // Upload every uniform the pass has set that the compiled shaders
        // actually reference.  Iterating the pipeline's declared uniform list
        // is not enough: vanilla binds uniforms that the pipeline itself does
        // not declare (notably "Globals" from RenderSystem.bindDefaultUniforms)
        // and only the compiled binding list knows about them.  The D3D12
        // backend does the same through pipeline.buildBindings().
        //
        // Unchanged (buffer, offset, length, revision) tuples skip the native
        // upload: the dynamic constant buffer already holds exactly those
        // bytes.  The revision catches in-place writes that keep the slice
        // identity, and mapped buffers are never cached.
        for (Map.Entry<String, GpuBufferSlice> entry : this.passUniforms.entrySet()) {
            String name = entry.getKey();
            GpuBufferSlice slice = entry.getValue();
            Dx11Buffer buffer = (Dx11Buffer) slice.buffer();
            TextureFormat texelFormat = current.texelFormat(name);
            if (texelFormat != null) {
                Integer slot = current.textureSlot(name);
                if (log) {
                    LOGGER.info(
                        "[dx11]   texel buffer '{}' slot={} format={}",
                        name, slot, texelFormat);
                }
                if (slot != null) {
                    // The native side re-uploads its texture only when the
                    // buffer version, slice or format changes.  Skip the call
                    // entirely when the same tuple is already bound on this
                    // slot; re-issuing it used to bump the shared binding
                    // epoch on every draw and forced all other passes to
                    // replay state.
                    Integer nativeFormat = current.texelNativeFormat(name);
                    int bindingFormat =
                        nativeFormat != null ? nativeFormat : texelFormat.ordinal();
                    long handle = buffer.isClosed() ? 0L : buffer.handle();
                    long revision = buffer.revision();
                    long offset = slice.offset();
                    long length = slice.length();
                    AppliedTexelBuffer applied = this.appliedTexelBuffers.get(name);
                    if (!buffer.requiresConsumerFlush()
                        && applied != null
                        && applied.slot == slot
                        && applied.handle == handle
                        && applied.revision == revision
                        && applied.format == bindingFormat
                        && applied.offset == offset
                        && applied.length == length) {
                        continue;
                    }
                    // A revision-only update replaces the texel texture's
                    // contents in place: the SRV object, slot and view stay
                    // identical, so no other pass's cached SRV becomes stale.
                    // Only a change to the view identity (or the first bind)
                    // touches shared slot state and advances the epoch.
                    boolean srvChanged = applied == null
                        || applied.slot != slot
                        || applied.handle != handle
                        || applied.format != bindingFormat
                        || applied.offset != offset
                        || applied.length != length;
                    if (handle == 0L) {
                        // The backing buffer is gone: detach the SRV so a
                        // freed or recreated store cannot stay visible.
                        Dx11Native.nativePassUnbindSrv(this.handle, slot);
                    } else {
                        Dx11Native.nativePassSetTexelBuffer(
                            this.handle, slot, handle, offset, length, bindingFormat);
                    }
                    if (applied == null) {
                        this.appliedTexelBuffers.put(
                            name, new AppliedTexelBuffer(
                                handle, revision, bindingFormat, slot, offset, length));
                    } else {
                        applied.handle = handle;
                        applied.revision = revision;
                        applied.format = bindingFormat;
                        applied.slot = slot;
                        applied.offset = offset;
                        applied.length = length;
                    }
                    if (srvChanged) {
                        contextChanged = true;
                    }
                }
                continue;
            }
            Integer slot = current.uniformSlot(name);
            if (log) {
                LOGGER.info("[dx11]   uniform '{}' slot={}", name, slot);
            }
            if (slot != null) {
                this.validateUniformOffset(slice);
                long revision = buffer.revision();
                AppliedUniform applied = this.appliedUniforms.get(name);
                if (applied != null
                    && !buffer.requiresConsumerFlush()
                    && applied.revision == revision
                    && applied.slice.buffer() == slice.buffer()
                    && applied.slice.offset() == slice.offset()
                    && applied.slice.length() == slice.length()) {
                    continue;
                }
                Dx11Metrics.onUniformBind();
                Dx11Native.nativePassSetUniform(
                    this.handle,
                    slot,
                    buffer.handle(),
                    slice.offset(),
                    slice.length());
                contextChanged = true;
                if (applied == null) {
                    this.appliedUniforms.put(name, new AppliedUniform(slice, revision));
                } else {
                    applied.slice = slice;
                    applied.revision = revision;
                }
            }
        }

        // Bind sampled textures and explicitly unbind slots that this pipeline
        // declares but the pass does not provide, so a stale binding from a
        // previous draw cannot leak in.  Unchanged (view, sampler) pairs skip
        // the four driver calls the native bind costs.
        boolean usesEngineResolution = false;
        for (Map.Entry<String, Integer> entry : current.textureSlots().entrySet()) {
            String name = entry.getKey();
            if (current.texelFormat(name) != null) {
                // A declared texel slot that the pass no longer supplies must
                // release its SRV too, or an earlier buffer slice stays bound
                // for the rest of this pass's lifetime.
                if (!this.passUniforms.containsKey(name)) {
                    AppliedTexelBuffer applied = this.appliedTexelBuffers.get(name);
                    if (applied == null || applied.handle != 0L
                        || applied.slot != entry.getValue()) {
                        Dx11Native.nativePassUnbindSrv(this.handle, entry.getValue());
                        if (applied == null) {
                            this.appliedTexelBuffers.put(
                                name, new AppliedTexelBuffer(
                                    0L, 0L, 0, entry.getValue(), 0L, 0L));
                        } else {
                            applied.handle = 0L;
                            applied.revision = 0L;
                            applied.format = 0;
                            applied.slot = entry.getValue();
                            applied.offset = 0L;
                            applied.length = 0L;
                        }
                        contextChanged = true;
                    }
                }
                continue;  // bound/unbound by the uniform loop
            }
            // >16-sampler programs group sampler states, so the sampler lives
            // at its own register instead of the texture's SRV slot.
            Integer samplerSlot = current.samplerSlot(name);
            int samplerRegister = samplerSlot == null ? entry.getValue() : samplerSlot;
            TextureViewAndSampler binding = this.passSamplers.get(name);
            if (binding == null && this.pipelineInfo != null) {
                usesEngineResolution = true;
                binding = resolveEngineSampler(this.pipelineInfo, name);
            }
            if (binding != null && binding.view() != null && binding.sampler() == null) {
                // The pass supplied a view without a sampler. Resolve one from
                // the engine pipeline state or a texture that shares the
                // grouped sampler register; leaving the sampler null would
                // sample with D3D11's default state instead of GL's.
                Dx11Sampler fallback = null;
                if (this.pipelineInfo != null) {
                    usesEngineResolution = true;
                    TextureViewAndSampler resolved =
                        resolveEngineSampler(this.pipelineInfo, name);
                    if (resolved != null) {
                        fallback = resolved.sampler();
                    }
                }
                if (fallback == null) {
                    fallback = this.sharedSampler(current, samplerRegister, name);
                }
                if (fallback != null) {
                    binding = new TextureViewAndSampler(binding.view(), fallback);
                }
            }
            if (log) {
                LOGGER.info(
                    "[dx11]   texture '{}' slot={} present={}",
                    name, entry.getValue(), binding != null);
            }
            boolean hasApplied = this.appliedTextures.containsKey(name);
            TextureViewAndSampler applied = this.appliedTextures.get(name);
            if (hasApplied && java.util.Objects.equals(applied, binding)) {
                continue;
            }
            if (binding != null) {
                Dx11Native.nativePassBindTexture(
                    this.handle,
                    entry.getValue(),
                    samplerRegister,
                    binding.view() == null ? 0L : binding.view().handle(),
                    binding.sampler() == null ? 0L : binding.sampler().handle());
            } else {
                // Declared but missing: keep the explicit SRV unbind so a
                // stale binding from an earlier draw or pass cannot leak in.
                // When the program's sampler states are grouped, several
                // textures share one sampler register; clearing it would break
                // the samplers that are present, so re-point the register at
                // one of those instead.
                Dx11Sampler shared = samplerSlot == null
                    ? null
                    : this.sharedSampler(current, samplerRegister, name);
                Dx11Native.nativePassBindTexture(
                    this.handle, entry.getValue(), samplerRegister, 0L,
                    shared == null ? 0L : shared.handle());
            }
            contextChanged = true;
            this.appliedTextures.put(name, binding);
        }
        // Uniform and SRV writes are context state too; another pass that draws
        // next must observe the new epoch and restore its own bindings.  If
        // every binding was already identical no native call was issued, so
        // leave the epoch alone and keep other cached passes valid.
        if (contextChanged) {
            this.advanceBindingEpoch();
        }
        this.bindingsUseEngineResolution = usesEngineResolution;
        this.appliedBindingsVersion = this.bindingsVersion;
    }

    /**
     * True when every pass uniform and texel binding still matches the native
     * state recorded by the last full application. Structural changes bump
     * {@link #bindingsVersion}; mapped buffers and changed buffer revisions
     * still require an upload even when the slice identity is unchanged, so
     * this check consults each buffer's live state.
     */
    private boolean appliedUniformsCurrent() {
        for (Map.Entry<String, GpuBufferSlice> entry : this.passUniforms.entrySet()) {
            GpuBufferSlice slice = entry.getValue();
            Dx11Buffer buffer = (Dx11Buffer) slice.buffer();
            if (buffer.requiresConsumerFlush()) {
                return false;
            }
            String name = entry.getKey();
            AppliedTexelBuffer texel = this.appliedTexelBuffers.get(name);
            if (texel != null) {
                if (texel.handle != buffer.handle()
                    || texel.revision != buffer.revision()
                    || texel.offset != slice.offset()
                    || texel.length != slice.length()) {
                    return false;
                }
                continue;
            }
            AppliedUniform uniform = this.appliedUniforms.get(name);
            if (uniform == null
                || uniform.revision != buffer.revision()
                || uniform.slice.buffer() != slice.buffer()
                || uniform.slice.offset() != slice.offset()
                || uniform.slice.length() != slice.length()) {
                return false;
            }
        }
        return true;
    }

    /**
     * Finds a present sampler that shares the given grouped sampler register,
     * or null when the register has no present owner.
     */
    private @Nullable Dx11Sampler sharedSampler(
        Dx11RenderPipeline current, int register, String missingName) {
        for (Map.Entry<String, Integer> other : current.textureSlots().entrySet()) {
            String otherName = other.getKey();
            if (otherName.equals(missingName) || current.texelFormat(otherName) != null) {
                continue;
            }
            Integer otherSlot = current.samplerSlot(otherName);
            if (otherSlot == null || otherSlot != register) {
                continue;
            }
            TextureViewAndSampler otherBinding = this.passSamplers.get(otherName);
            if (otherBinding != null && otherBinding.sampler() != null) {
                return otherBinding.sampler();
            }
        }
        return null;
    }

    /**
     * One dump per pipeline of what the compiled shaders actually expose and
     * what this pass supplies.  Pass uniforms are a shared pool and routinely
     * include blocks the current shader pair does not read, so a missing
     * reflected slot is normal.  A shader uniform block or texture that the
     * pass never supplies, on the other hand, is always a real mismatch.
     */
    /**
     * Resolves a shader texture slot the pass did not bind through the GL
     * program state of the pipeline (sampler unit assignment plus the texture
     * and sampler bound on that unit). Returns null when the slot has no GL
     * program mapping or the bound objects are not D3D11 resources.
     */
    private @Nullable TextureViewAndSampler resolveEngineSampler(
        RenderPipeline pipeline, String samplerName) {
        GlCompatService.EngineSamplerBinding resolved =
            GlCompatService.engineSamplerBinding(pipeline, samplerName);
        if (resolved == null) {
            return null;
        }
        if (!(resolved.view() instanceof Dx11TextureView view)
            || !(resolved.sampler() instanceof Dx11Sampler sampler)) {
            return null;
        }
        return new TextureViewAndSampler(view, sampler);
    }

    private void logBindingResolution(
        Dx11RenderPipeline current, @Nullable RenderPipeline pipeline) {
        // One primitive field read on the per-draw path.  The previous version
        // formatted the pipeline location and hashed it into a concurrent set
        // for every draw.
        if (!current.markBindingDiagnosticsLogged()) {
            return;
        }
        boolean compat = "gl4dx11-glcompat".equals(
            current.info().getLocation().getNamespace());
        // Vanilla pipelines fill the first 64 entries during startup and hid
        // every compat pipeline. Compat locations are the ones a shader-pack
        // investigation needs, so log those regardless of the global budget.
        if (!compat && VANILLA_DIAGNOSTICS.incrementAndGet() > 64) {
            return;
        }
        String location = current.info().getLocation().toString();
        LOGGER.info(
            "[dx11] binding resolution for {}: uniform slots={} texture slots={} passUniforms={} passTextures={}",
            location,
            current.uniformSlots(),
            current.textureSlots(),
            this.passUniforms.keySet(),
            this.passSamplers.keySet());
        for (String name : current.uniformSlots().keySet()) {
            if (!this.passUniforms.containsKey(name)) {
                LOGGER.warn(
                    "[dx11] shader uniform block '{}' in {} was never supplied by the pass",
                    name, location);
            }
        }
        for (String name : current.textureSlots().keySet()) {
            if (current.texelFormat(name) == null && !this.passSamplers.containsKey(name)
                && (pipeline == null || resolveEngineSampler(pipeline, name) == null)) {
                LOGGER.warn(
                    "[dx11] shader texture '{}' in {} was never bound by the pass",
                    name, location);
            }
        }
    }

    /** Mutable per-name uniform binding cache entry; reused across draws. */
    private static final class AppliedUniform {
        GpuBufferSlice slice;
        long revision;

        AppliedUniform(GpuBufferSlice slice, long revision) {
            this.slice = slice;
            this.revision = revision;
        }
    }

    /** Mutable per-name texel-buffer binding cache entry; reused across draws. */
    private static final class AppliedTexelBuffer {
        long handle;
        long revision;
        int format;
        int slot;
        long offset;
        long length;

        AppliedTexelBuffer(
            long handle, long revision, int format, int slot, long offset, long length) {
            this.handle = handle;
            this.revision = revision;
            this.format = format;
            this.slot = slot;
            this.offset = offset;
            this.length = length;
        }
    }

    private record TextureViewAndSampler(
        @Nullable Dx11TextureView view, @Nullable Dx11Sampler sampler) {
    }
}
