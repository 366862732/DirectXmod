package com.mojang.blaze3d.opengl;

import com.mojang.blaze3d.buffers.GpuBuffer;
import com.mojang.blaze3d.buffers.GpuBufferSlice;
import com.mojang.blaze3d.buffers.GpuFence;
import com.mojang.blaze3d.pipeline.RenderPipeline;
import com.mojang.blaze3d.platform.NativeImage;
import com.mojang.blaze3d.systems.CommandEncoder;
import com.mojang.blaze3d.systems.GpuQuery;
import com.mojang.blaze3d.systems.RenderPass;
import com.mojang.blaze3d.textures.GpuTexture;
import com.mojang.blaze3d.textures.GpuTextureView;
import com.mojang.blaze3d.vertex.VertexFormat;
import com.xgdt.dx11.dx11.Dx11CompatRenderPassFactory;
import java.nio.ByteBuffer;
import java.util.Objects;
import java.util.OptionalDouble;
import java.util.OptionalInt;
import java.util.function.Supplier;
import org.jspecify.annotations.Nullable;

/**
 * A {@link GlCommandEncoder} view over the active D3D11 command encoder.
 *
 * <p>Mods do not only cast the device: some mix into {@link GlCommandEncoder}
 * itself and add duck-interface invokers/accessors, then cast the encoder
 * returned by {@code GpuDevice.createCommandEncoder()} to that interface.
 * The pattern is generic: any mod that targets the GL encoder this way would
 * fail the same cast against the plain D3D11 encoder.</p>
 *
 * <p>Extending {@link GlCommandEncoder} makes the object satisfy those mixin
 * contracts: the mixin-added interface and its generated methods live on
 * {@link GlCommandEncoder}, so this subclass inherits them. Every real GPU
 * operation is overridden and delegated to the D3D11 encoder, so the inherited
 * GL bodies never touch a GL context. The inherited GL-only entry points that
 * mods may still call (the generated invokers, for example) run against the
 * shimmed {@code GlStateManager}, which is exactly what those mixins expect.</p>
 */
public final class GlCompatCommandEncoder extends GlCommandEncoder
    implements Dx11CompatRenderPassFactory {
    private final CommandEncoder delegate;

    /**
     * Allocates the encoder's own compat framebuffers through the facade's
     * {@link DirectStateAccess}; no GL context is required.
     */
    public GlCompatCommandEncoder(GlCompatDevice device, CommandEncoder delegate) {
        super(device);
        this.delegate = Objects.requireNonNull(delegate, "delegate");
    }

    /** The D3D11 encoder this view forwards real work to. */
    public CommandEncoder delegate() {
        return this.delegate;
    }

    @Override
    public RenderPass createRenderPass(
        Supplier<String> label, GpuTextureView colorView, OptionalInt clearColor) {
        return this.delegate.createRenderPass(label, colorView, clearColor);
    }

    @Override
    public RenderPass createRenderPass(
        Supplier<String> label,
        GpuTextureView colorView,
        OptionalInt clearColor,
        @Nullable GpuTextureView depthView,
        OptionalDouble clearDepth) {
        return this.delegate.createRenderPass(label, colorView, clearColor, depthView, clearDepth);
    }

    @Override
    public RenderPass createCompatRenderPass(
        Supplier<String> label,
        GpuTextureView[] colorViews,
        @Nullable GpuTextureView depthView) {
        if (this.delegate instanceof Dx11CompatRenderPassFactory factory) {
            return factory.createCompatRenderPass(label, colorViews, depthView);
        }
        GpuTextureView first = null;
        for (GpuTextureView view : colorViews) {
            if (view != null) {
                first = view;
                break;
            }
        }
        if (first == null) {
            throw new IllegalArgumentException("A render pass needs a color attachment");
        }
        return this.delegate.createRenderPass(
            label, first, OptionalInt.empty(), depthView, OptionalDouble.empty());
    }

    @Override
    public void clearColorTexture(GpuTexture texture, int color) {
        this.delegate.clearColorTexture(texture, color);
    }

    @Override
    public void clearColorAndDepthTextures(
        GpuTexture colorTexture, int color, GpuTexture depthTexture, double depth) {
        this.delegate.clearColorAndDepthTextures(colorTexture, color, depthTexture, depth);
    }

    @Override
    public void clearColorAndDepthTextures(
        GpuTexture colorTexture,
        int color,
        GpuTexture depthTexture,
        double depth,
        int x,
        int y,
        int width,
        int height) {
        this.delegate.clearColorAndDepthTextures(
            colorTexture, color, depthTexture, depth, x, y, width, height);
    }

    @Override
    public void clearDepthTexture(GpuTexture texture, double depth) {
        this.delegate.clearDepthTexture(texture, depth);
    }

    @Override
    public void writeToBuffer(GpuBufferSlice slice, ByteBuffer data) {
        this.delegate.writeToBuffer(slice, data);
    }

    @Override
    public GpuBuffer.MappedView mapBuffer(GpuBuffer buffer, boolean read, boolean write) {
        return this.delegate.mapBuffer(buffer, read, write);
    }

    @Override
    public GpuBuffer.MappedView mapBuffer(GpuBufferSlice slice, boolean read, boolean write) {
        return this.delegate.mapBuffer(slice, read, write);
    }

    @Override
    public void copyToBuffer(GpuBufferSlice source, GpuBufferSlice destination) {
        this.delegate.copyToBuffer(source, destination);
    }

    @Override
    public void writeToTexture(GpuTexture texture, NativeImage image) {
        this.delegate.writeToTexture(texture, image);
    }

    @Override
    public void writeToTexture(
        GpuTexture texture,
        NativeImage image,
        int mipLevel,
        int depthOrLayer,
        int x,
        int y,
        int width,
        int height,
        int sourceX,
        int sourceY) {
        this.delegate.writeToTexture(
            texture, image, mipLevel, depthOrLayer, x, y, width, height, sourceX, sourceY);
    }

    @Override
    public void writeToTexture(
        GpuTexture texture,
        ByteBuffer data,
        NativeImage.Format format,
        int mipLevel,
        int depthOrLayer,
        int x,
        int y,
        int width,
        int height) {
        this.delegate.writeToTexture(
            texture, data, format, mipLevel, depthOrLayer, x, y, width, height);
    }

    @Override
    public void copyTextureToBuffer(
        GpuTexture texture,
        GpuBuffer buffer,
        long offset,
        Runnable callback,
        int mipLevel) {
        this.delegate.copyTextureToBuffer(texture, buffer, offset, callback, mipLevel);
    }

    @Override
    public void copyTextureToBuffer(
        GpuTexture texture,
        GpuBuffer buffer,
        long offset,
        Runnable callback,
        int mipLevel,
        int x,
        int y,
        int width,
        int height) {
        this.delegate.copyTextureToBuffer(
            texture, buffer, offset, callback, mipLevel, x, y, width, height);
    }

    @Override
    public void copyTextureToTexture(
        GpuTexture source,
        GpuTexture destination,
        int mipLevel,
        int sourceX,
        int sourceY,
        int destinationX,
        int destinationY,
        int width,
        int height) {
        this.delegate.copyTextureToTexture(
            source, destination, mipLevel, sourceX, sourceY, destinationX, destinationY, width, height);
    }

    @Override
    public void presentTexture(GpuTextureView textureView) {
        this.delegate.presentTexture(textureView);
    }

    @Override
    public GpuFence createFence() {
        return this.delegate.createFence();
    }

    /**
     * Records the pipeline whose state the compatibility layer just applied,
     * mirroring vanilla's {@code GlCommandEncoder.applyPipelineState}.
     *
     * <p>A terrain renderer can call that method through the same encoder and
     * skip it when the pipeline is unchanged. A custom pass runs outside the
     * engine render-pass path, so without this bookkeeping the encoder would
     * still believe the previous terrain state was current and skip the
     * re-enable of depth test/write that the custom pass disabled.</p>
     */
    public void glcompat$setLastPipeline(@Nullable RenderPipeline pipeline) {
        this.lastPipeline = pipeline;
    }

    /**
     * Runs one engine draw through the inherited GL encoder chain so mod
     * mixins on {@code GlCommandEncoder}/{@code GlRenderPass} observe it.
     *
     * @param indexed true for an indexed draw
     * @param first first index (indexed) or first vertex (non-indexed)
     * @param count index or vertex count
     * @param baseVertex vertex offset added to indexed draws
     * @param indexType index element type for indexed draws
     */
    public void glcompat$executeDraw(
        GlRenderPass pass,
        boolean indexed,
        int first,
        int count,
        int baseVertex,
        int instanceCount,
        VertexFormat.IndexType indexType) {
        try {
            if (indexed) {
                this.executeDraw(pass, baseVertex, first, count, indexType, instanceCount);
            } else {
                this.executeDraw(pass, first, 0, count, null, instanceCount);
            }
        } finally {
            // The inherited encoder path applies pipeline state and binds a
            // program onto the GL emulation. The chain executor rolls that
            // state back after the draw, so the encoder's caches must not skip
            // re-applying it next time.
            this.lastPipeline = null;
            this.lastProgram = null;
        }
    }

    @Override
    public GpuQuery timerQueryBegin() {
        return this.delegate.timerQueryBegin();
    }

    @Override
    public void timerQueryEnd(GpuQuery query) {
        this.delegate.timerQueryEnd(query);
    }
}
