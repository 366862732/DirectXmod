package com.xgdt.dx11.glcompat.backend;

import com.mojang.blaze3d.textures.GpuTexture;
import org.jspecify.annotations.Nullable;

/**
 * A GL renderbuffer object backed by an owned compatibility texture.  D3D11
 * has no separate renderbuffer resource; the backing texture is used exactly
 * like an attached texture (its views become render targets), while the
 * renderbuffer name and attachment type stay visible to GL queries.
 */
public final class CompatRenderbuffer {
    public final int id;
    public int width;
    public int height;
    /** Requested sample count; the compatibility layer allocates one sample. */
    public int requestedSamples = 1;
    public int glInternalFormat;
    public boolean defined;
    /** Backing storage; the renderbuffer owns and releases it. */
    public @Nullable CompatTexture backing;

    public CompatRenderbuffer(int id) {
        this.id = id;
    }

    public @Nullable GpuTexture texture() {
        return this.backing == null ? null : this.backing.texture;
    }

    public void clearStorage() {
        if (this.backing != null) {
            this.backing.release();
            this.backing = null;
        }
        this.width = 0;
        this.height = 0;
        this.glInternalFormat = 0;
        this.defined = false;
    }

    public void release() {
        clearStorage();
    }
}
