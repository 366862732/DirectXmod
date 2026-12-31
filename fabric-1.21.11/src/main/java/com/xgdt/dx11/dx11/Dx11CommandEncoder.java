package com.xgdt.dx11.dx11;

import com.mojang.blaze3d.buffers.GpuBuffer;
import com.mojang.blaze3d.buffers.GpuBufferSlice;
import com.mojang.blaze3d.buffers.GpuFence;
import com.mojang.blaze3d.platform.NativeImage;
import com.mojang.blaze3d.systems.CommandEncoder;
import com.mojang.blaze3d.systems.GpuQuery;
import com.mojang.blaze3d.systems.RenderPass;
import com.mojang.blaze3d.textures.GpuTexture;
import com.mojang.blaze3d.textures.GpuTextureView;
import com.xgdt.dx11.config.Dx11Config;
import com.xgdt.dx11.metrics.Dx11Metrics;
import java.nio.ByteBuffer;
import java.util.OptionalDouble;
import java.util.OptionalInt;
import java.util.function.Supplier;
import org.jspecify.annotations.Nullable;
import org.lwjgl.system.MemoryUtil;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Immediate-mode command encoder.  D3D11 has no command lists on feature level
 * 10.x; every call executes on the device's immediate context.
 */
final class Dx11CommandEncoder implements CommandEncoder, Dx11CompatRenderPassFactory {
    private static final Logger LOGGER = LoggerFactory.getLogger("gl4dx11");

    private final Dx11Device device;
    private final boolean debugLogging = Dx11Config.debugLogging();
    private long presentCount;
    private long passCount;
    private long clearCount;
    /** Depth textures whose clear has already been logged (native handles). */
    private final java.util.Set<Long> loggedDepthClears = new java.util.HashSet<>();
    /** Failed texture-copy requests already logged, to bound log spam. */
    private final java.util.Set<String> loggedCopyFailures = new java.util.HashSet<>();

    Dx11CommandEncoder(Dx11Device device) {
        this.device = device;
    }

    @Override
    public RenderPass createRenderPass(
        Supplier<String> label, GpuTextureView colorView, OptionalInt clearColor) {
        return this.createRenderPass(label, colorView, clearColor, null, OptionalDouble.empty());
    }

    @Override
    public RenderPass createRenderPass(
        Supplier<String> label,
        GpuTextureView colorView,
        OptionalInt clearColor,
        @Nullable GpuTextureView depthView,
        OptionalDouble clearDepth) {
        if (colorView.isClosed()) {
            throw new IllegalStateException("Color texture is closed");
        }
        if (depthView != null && depthView.isClosed()) {
            throw new IllegalStateException("Depth texture is closed");
        }
        final long pass = ++this.passCount;
        String passLabel = passLabel(label);
        if (this.debugLogging && pass <= 20) {
            LOGGER.info("[dx11] render pass #{} '{}' {}x{} colorClear={} depth={}",
                pass, passLabel, colorView.getWidth(0), colorView.getHeight(0),
                clearColor.isPresent(), depthView != null);
        }
        // Render passes are created lazily.  A shader-pack pass that only
        // issues custom GL draws never needs an outer native pass; opening
        // one used to bind targets, unbind SRVs, timestamp an empty interval
        // and tear it all down again around the inner compat pass.  The
        // requested clears are applied immediately through the attachment
        // views (no context-state change), preserving clear ordering before
        // any custom or native draw in this pass.
        final long colorHandle = ((Dx11TextureView) colorView).handle();
        final long depthHandle = depthView == null ? 0L : ((Dx11TextureView) depthView).handle();
        final boolean hasClearColor = clearColor.isPresent();
        final boolean hasClearDepth = depthView != null && clearDepth.isPresent();
        if (hasClearColor || hasClearDepth) {
            Dx11Native.nativeClearRenderPassViews(
                this.device.nativeHandle(),
                colorHandle,
                hasClearColor,
                clearColor.orElse(0),
                depthHandle,
                hasClearDepth,
                clearDepth.orElse(0.0));
        }
        Dx11Metrics.onRenderPass();
        // Opening an engine pass resets the GL viewport to the full target.
        // This is a Java-side semantic hook and must run at open time, even
        // when the native pass is not materialized yet.
        GlCompatService.noteRenderPassOpened(colorView.getWidth(0), colorView.getHeight(0));
        return new Dx11RenderPass(
            this.device, 0L, new GpuTextureView[] {colorView}, depthView, passLabel);
    }

    @Override
    public RenderPass createCompatRenderPass(
        Supplier<String> label,
        GpuTextureView[] colorViews,
        @Nullable GpuTextureView depthView) {
        if (colorViews == null) {
            colorViews = new GpuTextureView[0];
        }
        if (colorViews.length > 8) {
            throw new IllegalArgumentException(
                "D3D11 supports at most 8 render targets, got " + colorViews.length);
        }
        boolean anyColor = false;
        long[] handles = new long[colorViews.length];
        for (int i = 0; i < colorViews.length; ++i) {
            GpuTextureView view = colorViews[i];
            if (view == null) {
                continue;
            }
            if (view.isClosed()) {
                throw new IllegalStateException("Color texture is closed");
            }
            handles[i] = ((Dx11TextureView) view).handle();
            anyColor = true;
        }
        if (!anyColor && depthView == null) {
            throw new IllegalArgumentException("A render pass needs a color or depth attachment");
        }
        if (depthView != null && depthView.isClosed()) {
            throw new IllegalStateException("Depth texture is closed");
        }
        final long pass = ++this.passCount;
        final String compatLabel = passLabel(label);
        if (this.debugLogging && pass <= 20) {
            LOGGER.info("[dx11] compat render pass #{} '{}' targets={} depth={}",
                pass, compatLabel, colorViews.length, depthView != null);
        }
        long handle = Dx11Native.nativeCreateRenderPassMulti(
            this.device.nativeHandle(),
            handles,
            depthView == null ? 0L : ((Dx11TextureView) depthView).handle(),
            compatLabel);
        Dx11Metrics.onRenderPass();
        return new Dx11RenderPass(this.device, handle, colorViews, depthView, compatLabel);
    }

    @Override
    public void clearColorTexture(GpuTexture texture, int color) {
        this.check(texture, "clearColorTexture");
        this.logClear("clearColorTexture", texture, color);
        Dx11Native.nativeClearColorTexture(
            this.device.nativeHandle(), ((Dx11Texture) texture).handle(), color);
        // The native clear binds the texture as a render target and can drop
        // its SRV binding, so every open pass must reinstall its own state.
        Dx11RenderPass.noteSharedContextChange();
    }

    @Override
    public void clearColorAndDepthTextures(
        GpuTexture colorTexture, int color, GpuTexture depthTexture, double depth) {
        this.check(colorTexture, "clearColorAndDepthTextures");
        this.check(depthTexture, "clearColorAndDepthTextures");
        this.logClear("clearColorAndDepthTextures", colorTexture, color);
        boolean ok = Dx11Native.nativeClearColorAndDepthTexture(
            this.device.nativeHandle(),
            ((Dx11Texture) colorTexture).handle(),
            color,
            ((Dx11Texture) depthTexture).handle(),
            depth);
        Dx11RenderPass.noteSharedContextChange();
        this.logDepthClear(depthTexture, depth, ok);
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
        this.check(colorTexture, "clearColorAndDepthTextures");
        this.check(depthTexture, "clearColorAndDepthTextures");
        this.logClear("clearColorAndDepthTexturesRegion", colorTexture, color);
        boolean ok = Dx11Native.nativeClearColorAndDepthTextureRegion(
            this.device.nativeHandle(),
            ((Dx11Texture) colorTexture).handle(),
            color,
            ((Dx11Texture) depthTexture).handle(),
            depth,
            x,
            y,
            width,
            height);
        Dx11RenderPass.noteSharedContextChange();
        this.logDepthClear(depthTexture, depth, ok);
    }

    @Override
    public void clearDepthTexture(GpuTexture texture, double depth) {
        this.check(texture, "clearDepthTexture");
        this.logClear("clearDepthTexture", texture);
        boolean ok = Dx11Native.nativeClearDepthTexture(
            this.device.nativeHandle(), ((Dx11Texture) texture).handle(), depth);
        Dx11RenderPass.noteSharedContextChange();
        this.logDepthClear(texture, depth, ok);
    }

    /**
     * Resolves a render-pass label for the native per-pass GPU profiler.  A
     * supplier may return null (vanilla's optional labels are not guaranteed),
     * and JNI would turn that into a NullPointerException, so normalize here.
     */
    private static String passLabel(Supplier<String> label) {
        if (label == null) {
            return "";
        }
        String text = label.get();
        return text == null ? "" : text;
    }

    /**
     * One line per distinct depth texture. A silent native failure leaves the
     * depth attachment at whatever the driver had, so the value and the
     * native result are both logged: a {@code 0.0} depth readback can then be
     * attributed to the clear or to the readback instead of being guessed.
     */
    private void logDepthClear(GpuTexture texture, double depth, boolean ok) {
        long handle = ((Dx11Texture) texture).handle();
        if (!ok) {
            LOGGER.warn(
                "[dx11] depth clear FAILED '{}' {}x{} value={}",
                texture.getLabel(), texture.getWidth(0), texture.getHeight(0), depth);
            return;
        }
        if (this.loggedDepthClears.size() >= 8 || !this.loggedDepthClears.add(handle)) {
            return;
        }
        LOGGER.info(
            "[dx11] depth clear '{}' {}x{} value={} ok=true",
            texture.getLabel(), texture.getWidth(0), texture.getHeight(0), depth);
    }

    @Override
    public void writeToBuffer(GpuBufferSlice slice, ByteBuffer data) {
        Dx11Buffer buffer = (Dx11Buffer) slice.buffer();
        if (data.remaining() > slice.length()) {
            throw new IllegalArgumentException(
                "Cannot write more data than the slice allows");
        }
        // GL client memory may be heap-backed; native code needs a real
        // pointer, not the array base offset that memAddress returns.
        ByteBuffer direct = NativeBuffers.direct(data);
        Dx11Native.nativeWriteToBuffer(
            buffer.handle(), slice.offset(), MemoryUtil.memAddress(direct), data.remaining());
        buffer.markWritten();
        Dx11Metrics.onUpload(data.remaining());
    }

    @Override
    public GpuBuffer.MappedView mapBuffer(GpuBuffer buffer, boolean read, boolean write) {
        return ((Dx11Buffer) buffer).map(0L, buffer.size(), read, write);
    }

    @Override
    public GpuBuffer.MappedView mapBuffer(GpuBufferSlice slice, boolean read, boolean write) {
        Dx11Buffer buffer = (Dx11Buffer) slice.buffer();
        return buffer.map(slice.offset(), slice.length(), read, write);
    }

    @Override
    public void copyToBuffer(GpuBufferSlice source, GpuBufferSlice destination) {
        Dx11Buffer destinationBuffer = (Dx11Buffer) destination.buffer();
        Dx11Native.nativeCopyBufferToBuffer(
            ((Dx11Buffer) source.buffer()).handle(),
            source.offset(),
            destinationBuffer.handle(),
            destination.offset(),
            source.length());
        destinationBuffer.markWritten();
        Dx11Metrics.onUpload(source.length());
    }

    @Override
    public void writeToTexture(GpuTexture texture, NativeImage image) {
        this.writeToTexture(
            texture, image, 0, 0, 0, 0, image.getWidth(), image.getHeight(), 0, 0);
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
        this.check(texture, "writeToTexture");
        int components = image.format().components();
        long address = image.getPointer()
            + ((long) sourceY * image.getWidth() + sourceX) * components;
        boolean ok = Dx11Native.nativeWriteToTexture(
            ((Dx11Texture) texture).handle(),
            mipLevel,
            depthOrLayer,
            x,
            y,
            width,
            height,
            address,
            image.getWidth() * components);
        if (!ok) {
            LOGGER.warn("[dx11] writeToTexture failed for {}", texture.getLabel());
        }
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
        this.check(texture, "writeToTexture");
        int components = format.components();
        if (width * height * components > data.remaining()) {
            throw new IllegalArgumentException("Copy would overrun the source buffer");
        }
        ByteBuffer direct = NativeBuffers.direct(data);
        boolean ok = Dx11Native.nativeWriteToTexture(
            ((Dx11Texture) texture).handle(),
            mipLevel,
            depthOrLayer,
            x,
            y,
            width,
            height,
            MemoryUtil.memAddress(direct),
            width * components);
        if (!ok) {
            LOGGER.warn("[dx11] writeToTexture(ByteBuffer) failed for {}", texture.getLabel());
        }
    }

    /**
     * Upload rows with an explicit source stride. The {@link NativeImage.Format}
     * overload can only express 1/2/3/4 component strides, which is wrong for
     * 16-bit, half-float, RG and 128-bit device formats; callers that convert
     * pixels themselves pass the real bytes-per-row here.
     */
    void writeToTexture(
        GpuTexture texture,
        ByteBuffer data,
        int sourceRowStride,
        int mipLevel,
        int depthOrLayer,
        int x,
        int y,
        int width,
        int height) {
        this.check(texture, "writeToTexture");
        if (sourceRowStride <= 0) {
            throw new IllegalArgumentException("Source row stride must be positive");
        }
        if ((long) sourceRowStride * height > data.remaining()) {
            throw new IllegalArgumentException("Copy would overrun the source buffer");
        }
        ByteBuffer direct = NativeBuffers.direct(data);
        boolean ok = Dx11Native.nativeWriteToTexture(
            ((Dx11Texture) texture).handle(),
            mipLevel,
            depthOrLayer,
            x,
            y,
            width,
            height,
            MemoryUtil.memAddress(direct),
            sourceRowStride);
        if (!ok) {
            LOGGER.warn("[dx11] writeToTexture(ByteBuffer) failed for {}", texture.getLabel());
        }
    }

    /**
     * Uploads a contiguous box of a volume texture. The source may be a single
     * depth slice or a whole sub-volume; {@code sourceRowStride} and
     * {@code sourceDepthPitch} describe the caller's layout exactly.
     */
    void writeToTexture3D(
        GpuTexture texture,
        ByteBuffer data,
        int sourceRowStride,
        int sourceDepthPitch,
        int mipLevel,
        int x,
        int y,
        int z,
        int width,
        int height,
        int depth) {
        this.check(texture, "writeToTexture3D");
        if (sourceRowStride <= 0 || sourceDepthPitch <= 0) {
            throw new IllegalArgumentException("Source pitches must be positive");
        }
        if ((long) sourceDepthPitch * depth > data.remaining()) {
            throw new IllegalArgumentException("Copy would overrun the source buffer");
        }
        ByteBuffer direct = NativeBuffers.direct(data);
        boolean ok = Dx11Native.nativeWriteToTexture3D(
            ((Dx11Texture) texture).handle(),
            mipLevel,
            x,
            y,
            z,
            width,
            height,
            depth,
            MemoryUtil.memAddress(direct),
            sourceRowStride,
            sourceDepthPitch);
        if (!ok) {
            LOGGER.warn("[dx11] writeToTexture3D failed for {}", texture.getLabel());
        }
    }

    @Override
    public void copyTextureToBuffer(
        GpuTexture texture,
        GpuBuffer buffer,
        long bufferOffset,
        Runnable callback,
        int mipLevel) {
        this.copyTextureToBuffer(
            texture,
            buffer,
            bufferOffset,
            callback,
            mipLevel,
            0,
            0,
            texture.getWidth(mipLevel),
            texture.getHeight(mipLevel));
    }

    @Override
    public void copyTextureToBuffer(
        GpuTexture texture,
        GpuBuffer buffer,
        long bufferOffset,
        Runnable callback,
        int mipLevel,
        int x,
        int y,
        int width,
        int height) {
        this.copyTextureToBufferRegion(
            texture, buffer, bufferOffset, mipLevel, 0, x, y, width, height);
        callback.run();
    }

    /**
     * Copies a 2D region of one mip level from an array layer or volume slice
     * into a tightly packed buffer. Returns false on native failure.
     */
    boolean copyTextureToBufferRegion(
        GpuTexture texture,
        GpuBuffer buffer,
        long bufferOffset,
        int mipLevel,
        int layer,
        int x,
        int y,
        int width,
        int height) {
        if (!(texture instanceof Dx11Texture dx11Texture)
            || !(buffer instanceof Dx11Buffer destinationBuffer)) {
            LOGGER.warn("[dx11] copyTextureToBuffer requires D3D11 resources");
            return false;
        }
        this.check(texture, "copyTextureToBuffer");
        boolean ok = Dx11Native.nativeCopyTextureToBuffer(
            dx11Texture.handle(),
            destinationBuffer.handle(),
            bufferOffset,
            mipLevel,
            layer,
            x,
            y,
            width,
            height);
        if (ok) {
            destinationBuffer.markWritten();
        } else {
            LOGGER.warn(
                "[dx11] copyTextureToBuffer failed for {} (mip={}, layer={}, {}x{} at {}, {})",
                texture.getLabel(), mipLevel, layer, width, height, x, y);
        }
        return ok;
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
        this.check(source, "copyTextureToTexture");
        this.check(destination, "copyTextureToTexture");
        boolean ok = Dx11Native.nativeCopyTextureToTexture(
            ((Dx11Texture) source).handle(),
            ((Dx11Texture) destination).handle(),
            mipLevel,
            sourceX,
            sourceY,
            destinationX,
            destinationY,
            width,
            height);
        if (!ok) {
            // A failed copy produces no error on its own, and the most likely
            // failure here is a depth copy that D3D11 only accepts as a whole
            // subresource. Log the geometry once per distinct request so the
            // log shows which swap pass could not be satisfied.
            String key = source.getLabel() + "->" + destination.getLabel() + "@"
                + sourceX + "," + sourceY + "," + destinationX + "," + destinationY
                + "," + width + "x" + height;
            if (this.loggedCopyFailures.size() < 8 && this.loggedCopyFailures.add(key)) {
                LOGGER.warn(
                    "[dx11] copyTextureToTexture failed '{}' -> '{}' mip={} src=({},{}) dst=({},{}) "
                        + "size={}x{} srcSize={}x{} dstSize={}x{} srcFmt={} dstFmt={}",
                    source.getLabel(), destination.getLabel(), mipLevel,
                    sourceX, sourceY, destinationX, destinationY, width, height,
                    source.getWidth(mipLevel), source.getHeight(mipLevel),
                    destination.getWidth(mipLevel), destination.getHeight(mipLevel),
                    source.getFormat(), destination.getFormat());
            }
        }
    }

    @Override
    public void presentTexture(GpuTextureView textureView) {
        if (textureView.isClosed()) {
            throw new IllegalStateException("Cannot present a closed texture view");
        }
        Dx11State.noteMainTarget(textureView);
        final long present = ++this.presentCount;
        GlCompatService.notePresented(textureView, present);
        if (this.debugLogging && present <= 5) {
            LOGGER.info("[dx11] presentTexture #{} '{}' {}x{} mips={}",
                present, textureView.texture().getLabel(),
                textureView.getWidth(0), textureView.getHeight(0), textureView.mipLevels());
        }
        String dumpDir = Dx11Device.debugDumpDir();
        if (present == 1 && dumpDir != null) {
            try {
                Dx11Native.nativeDumpTexture(
                    this.device.nativeHandle(),
                    ((Dx11Texture) textureView.texture()).handle(),
                    dumpDir + "/dx11-main-target.bmp");
                LOGGER.info("[dx11] Dumped main target to {}/dx11-main-target.bmp", dumpDir);
            } catch (RuntimeException e) {
                LOGGER.warn("[dx11] Could not dump the main target", e);
            }
        }
        boolean ok = Dx11Native.nativeBlitToBackBuffer(
            this.device.nativeHandle(), ((Dx11Texture) textureView.texture()).handle());
        if (!ok) {
            LOGGER.warn("[dx11] presentTexture failed");
        }
    }

    @Override
    public GpuFence createFence() {
        return new Dx11Fence(this.device);
    }

    @Override
    public GpuQuery timerQueryBegin() {
        return new Dx11Query(this.device);
    }

    @Override
    public void timerQueryEnd(GpuQuery query) {
        ((Dx11Query) query).end();
    }

    private void check(GpuTexture texture, String operation) {
        if (texture.isClosed()) {
            throw new IllegalStateException(operation + ": texture is closed");
        }
    }

    private void logClear(String operation, GpuTexture texture, int color) {
        final long clear = ++this.clearCount;
        if (this.debugLogging && clear <= 20) {
            LOGGER.info(
                "[dx11] clear #{} {} '{}' argb=#{}{}",
                clear, operation, texture.getLabel(),
                String.format("%08X", color),
                (color >>> 24) == 0xFF
                    ? String.format(" (r=%d g=%d b=%d)", (color >> 16) & 0xFF, (color >> 8) & 0xFF, color & 0xFF)
                    : "");
        }
    }

    private void logClear(String operation, GpuTexture texture) {
        final long clear = ++this.clearCount;
        if (this.debugLogging && clear <= 20) {
            LOGGER.info("[dx11] clear #{} {} '{}'", clear, operation, texture.getLabel());
        }
    }
}
