package com.xgdt.dx11.dx11;

import com.mojang.blaze3d.opengl.GlTextureView;

/**
 * {@link GlTextureView} backed by a native {@code ID3D11ShaderResourceView}.
 *
 * <p>Extends {@link GlTextureView} for the same reason {@link Dx11Texture}
 * extends {@code GlTexture}: OpenGL-era mods do not only call raw LWJGL, they
 * also cast Mojang's render objects to the GL classes. A mod may read a render
 * target's color texture view, cast it to {@code GlTextureView} and call
 * {@code getFbo(dsa, depthTexture)} to bind the target. The cast then succeeds
 * and the FBO id comes from the compatibility layer's
 * {@code DirectStateAccess} bridge.</p>
 *
 * <p>The native D3D11 view still backs the object; {@link #close()} is
 * overridden so {@code GlTextureView}'s GL framebuffer deletion never runs.
 * The synthetic GL name lives on the owning {@link Dx11Texture}.</p>
 */
final class Dx11TextureView extends GlTextureView implements Dx11Resource {
    private final Dx11Device device;
    private long handle;
    private boolean closed;

    Dx11TextureView(Dx11Device device, Dx11Texture texture, int baseMipLevel, int mipLevels) {
        super(texture, baseMipLevel, mipLevels);
        this.device = device;
        this.handle = Dx11Native.nativeCreateTextureView(
            device.nativeHandle(), texture.handle(), baseMipLevel, mipLevels);
        if (this.handle == 0L) {
            throw new IllegalStateException("Could not create D3D11 texture view");
        }
        texture.addView(this);
        device.register(this);
    }

    long handle() {
        return this.handle;
    }

    @Override
    public void close() {
        if (!this.closed) {
            this.closed = true;
            if (this.texture() instanceof Dx11Texture texture) {
                texture.removeView(this);
            }
            this.device.unregister(this);
            Dx11Native.nativeDestroyTextureView(this.handle);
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
