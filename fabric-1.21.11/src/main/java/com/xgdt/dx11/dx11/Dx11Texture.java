package com.xgdt.dx11.dx11;

import com.mojang.blaze3d.opengl.GlTexture;
import com.mojang.blaze3d.textures.GpuTextureView;
import com.mojang.blaze3d.textures.TextureFormat;
import org.jspecify.annotations.Nullable;

/**
 * {@link GlTexture} backed by a native {@code ID3D11Texture2D}.
 *
 * <p>Extends {@link GlTexture} because many OpenGL-era mods cast Mojang's
 * {@code GpuTexture} to {@code GlTexture} and read its numeric GL name. Every
 * engine texture carries a synthetic name registered in {@link GlTextureNames};
 * the optional GL compatibility layer resolves that name onto this native
 * texture, so the cast and the name both work without a real GL context.</p>
 *
 * <p>The native format ordinal matches {@link TextureFormat#ordinal()} for
 * the color formats the engine uses: 0 = RGBA8, 1 = RED8, 2 = RED8I.
 * Engine {@link TextureFormat#DEPTH32} targets are created as native 23
 * (D3D11 D24_UNORM_S8_UINT) so they also carry a stencil plane for the GL
 * compatibility layer; engine-facing metadata stays DEPTH32.
 * The GL compatibility layer may request a format the vanilla enum cannot
 * name (4 = R32F, 5 = RGB10_A2, 6 = R11F_G11F_B10F);
 * {@link NativeFormatInfo} exposes that ordinal and its real pixel size while
 * {@link #getFormat()} reports a compatible enum for engine metadata.</p>
 */
final class Dx11Texture extends GlTexture implements Dx11Resource, NativeFormatInfo {
    private final Dx11Device device;
    /** Storage handle; replaced when GL redefines an engine texture's format. */
    private long handle;
    private int nativeFormatOrdinal;
    private int nativeBytesPerPixel;
    private final boolean is3D;
    /** Views created from this texture; their native views follow redefinitions. */
    private final java.util.List<Dx11TextureView> views = new java.util.ArrayList<>();
    /** Reusable full-size copy for a texture sampled while bound as a UAV. */
    @Nullable Dx11Texture computeSnapshot;
    @Nullable GpuTextureView computeSnapshotView;
    /**
     * Reusable full-size copy for a texture sampled while it is also a draw
     * target.  D3D11 forbids binding one resource as RTV/DSV and SRV at the
     * same time; the draw samples this copy instead.
     */
    @Nullable Dx11Texture drawSnapshot;
    @Nullable GpuTextureView drawSnapshotView;

    Dx11Texture(
        Dx11Device device,
        @Nullable String label,
        int usage,
        TextureFormat format,
        int width,
        int height,
        int depthOrLayers,
        int mipLevels
    ) {
        this(device, label, usage, format,
            format == TextureFormat.DEPTH32
                ? Dx11Native.NATIVE_FORMAT_DEPTH24S8
                : format.ordinal(),
            format.pixelSize(),
            width, height, depthOrLayers, mipLevels, false);
    }

    Dx11Texture(
        Dx11Device device,
        @Nullable String label,
        int usage,
        TextureFormat format,
        int nativeFormatOrdinal,
        int nativeBytesPerPixel,
        int width,
        int height,
        int depthOrLayers,
        int mipLevels
    ) {
        this(device, label, usage, format, nativeFormatOrdinal, nativeBytesPerPixel,
            width, height, depthOrLayers, mipLevels, false);
    }

    Dx11Texture(
        Dx11Device device,
        @Nullable String label,
        int usage,
        TextureFormat format,
        int nativeFormatOrdinal,
        int nativeBytesPerPixel,
        int width,
        int height,
        int depthOrLayers,
        int mipLevels,
        boolean is3D
    ) {
        // Vanilla asks animated sprites for one mip level more than the frame
        // size can hold (the extra level is a zero-sized level on GL). D3D11
        // rejects MipLevels above floor(log2(max(width, height))) + 1, so clamp
        // the chain and keep the GpuTexture metadata in sync with the native
        // resource. Nothing reads past the last real level.
        //
        // The last argument is the synthetic GL name. Names are reserved for
        // every engine texture even when the compatibility layer is absent:
        // the class hierarchy is static and a later compat install must never
        // observe a duplicate name.
        super(usage, label == null ? "Unnamed" : label, format, width, height, depthOrLayers,
            clampMipLevels(width, is3D ? Math.max(height, depthOrLayers) : height, mipLevels),
            GlTextureNames.allocate());
        this.device = device;
        this.nativeFormatOrdinal = nativeFormatOrdinal;
        this.nativeBytesPerPixel = nativeBytesPerPixel;
        this.is3D = is3D;
        final int effectiveMipLevels = getMipLevels();
        final String textureLabel = label == null ? "Unnamed" : label;
        try {
            this.handle = is3D
                ? Dx11Native.nativeCreateTexture3D(
                    device.nativeHandle(), usage, nativeFormatOrdinal, width, height,
                    depthOrLayers, effectiveMipLevels)
                : Dx11Native.nativeCreateTexture(
                    device.nativeHandle(), usage, nativeFormatOrdinal, width, height,
                    depthOrLayers, effectiveMipLevels);
        } catch (RuntimeException e) {
            GlTextureNames.unregister(this.glId());
            throw new IllegalStateException(
                "Could not create D3D11 texture '" + textureLabel + "' "
                    + width + "x" + height + "x" + depthOrLayers
                    + " mips=" + effectiveMipLevels + " usage=" + usage
                    + " format=" + nativeFormatOrdinal,
                e);
        }
        if (this.handle == 0L) {
            GlTextureNames.unregister(this.glId());
            throw new IllegalStateException(
                "Could not create D3D11 texture '" + textureLabel + "' "
                    + width + "x" + height + "x" + depthOrLayers
                    + " mips=" + effectiveMipLevels + " usage=" + usage
                    + " format=" + nativeFormatOrdinal);
        }
        GlTextureNames.register(this.glId(), this);
        device.register(this);
    }

    private static int clampMipLevels(int width, int height, int mipLevels) {
        if (width <= 0 || height <= 0 || mipLevels <= 0) {
            return mipLevels;
        }
        final int maxMipLevels =
            Integer.SIZE - Integer.numberOfLeadingZeros(Math.max(width, height));
        return Math.min(mipLevels, maxMipLevels);
    }

    long handle() {
        return this.handle;
    }

    void addView(Dx11TextureView view) {
        this.views.add(view);
    }

    void removeView(Dx11TextureView view) {
        this.views.remove(view);
    }

    /**
     * Replaces this texture's native storage with a new resource of the given
     * format and (same) size.  The native side rebuilds its own and every
     * view's handles under the same pointers, so open render passes keep
     * valid attachments and the Java texture identity stays stable.
     */
    void redefineStorage(
        int nativeFormatOrdinal,
        int nativeBytesPerPixel,
        int width,
        int height,
        int mipLevels) {
        if (this.closed) {
            throw new IllegalStateException("Cannot redefine a closed texture");
        }
        if (this.is3D) {
            throw new IllegalStateException("Cannot redefine a volume texture");
        }
        final int effectiveMipLevels = clampMipLevels(width, height, mipLevels);
        final String textureLabel = this.getLabel();
        try {
            Dx11Native.nativeRedefineTexture(
                this.handle, nativeFormatOrdinal, width, height, effectiveMipLevels);
        } catch (RuntimeException e) {
            throw new IllegalStateException(
                "Could not redefine D3D11 texture '" + textureLabel + "' "
                    + width + "x" + height + " format=" + nativeFormatOrdinal, e);
        }
        this.nativeFormatOrdinal = nativeFormatOrdinal;
        this.nativeBytesPerPixel = nativeBytesPerPixel;
        if (this.computeSnapshotView != null && !this.computeSnapshotView.isClosed()) {
            this.computeSnapshotView.close();
        }
        this.computeSnapshotView = null;
        if (this.computeSnapshot != null) {
            this.computeSnapshot.close();
            this.computeSnapshot = null;
        }
        if (this.drawSnapshotView != null && !this.drawSnapshotView.isClosed()) {
            this.drawSnapshotView.close();
        }
        this.drawSnapshotView = null;
        if (this.drawSnapshot != null) {
            this.drawSnapshot.close();
            this.drawSnapshot = null;
        }
    }

    /** Whether this is a real volume texture ({@code ID3D11Texture3D}). */
    boolean is3D() {
        return this.is3D;
    }

    @Override
    public int nativeFormatOrdinal() {
        return this.nativeFormatOrdinal;
    }

    @Override
    public int nativeBytesPerPixel() {
        return this.nativeBytesPerPixel;
    }

    @Override
    public void close() {
        if (!this.closed) {
            this.closed = true;
            if (this.computeSnapshotView != null && !this.computeSnapshotView.isClosed()) {
                this.computeSnapshotView.close();
            }
            this.computeSnapshotView = null;
            if (this.computeSnapshot != null) {
                this.computeSnapshot.close();
                this.computeSnapshot = null;
            }
            if (this.drawSnapshotView != null && !this.drawSnapshotView.isClosed()) {
                this.drawSnapshotView.close();
            }
            this.drawSnapshotView = null;
            if (this.drawSnapshot != null) {
                this.drawSnapshot.close();
                this.drawSnapshot = null;
            }
            GlTextureNames.unregister(this.glId());
            this.device.unregister(this);
            Dx11Native.nativeDestroyTexture(this.handle);
        }
    }

    @Override
    public boolean isClosed() {
        return this.closed;
    }

    @Override
    public long nativeHandle() {
        return this.handle;
    }

    @Override
    public void destroyNative() {
        close();
    }
}
