package com.xgdt.dx12.iris;

import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.textures.GpuTexture;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import com.xgdt.dx12.dx12.Dx12GpuTexture;
import com.xgdt.dx12.dx12.Dx12GpuTextureView;
import com.xgdt.dx12.dx12.Dx12Native;
import java.nio.ByteBuffer;
import net.irisshaders.iris.backend.IrisImage;
import net.irisshaders.iris.gl.texture.TextureType;

/** DX12-backed Iris custom image (shader-pack storage/raw texture). */
final class Dx12Image implements IrisImage {
    private final Dx12RenderBackend backend;
    private final String name;
    private final TextureType type;
    private final GpuFormat format;
    private final int width;
    private final int height;
    private final int depth;
    private final boolean storage;
    private final Dx12GpuTexture texture;
    private final Dx12GpuTextureView view;
    private boolean closed;

    Dx12Image(Dx12RenderBackend backend, String name, TextureType type, GpuFormat format,
        int width, int height, int depth, boolean storage) {
        if (width < 1 || height < 0 || depth < 0) {
            throw new IllegalArgumentException("invalid image extent: " + width + "x" + height
                + "x" + depth);
        }
        this.backend = backend;
        this.name = name;
        this.type = type;
        this.format = Dx12Formats.imageFormat(format);
        this.width = width;
        this.height = Math.max(1, height);
        this.depth = Math.max(1, depth);
        this.storage = storage;
        boolean volume = type == TextureType.TEXTURE_3D;
        int usage = GpuTexture.USAGE_TEXTURE_BINDING | GpuTexture.USAGE_COPY_DST;
        if (volume) {
            usage |= 64; // native: 3D texture
        }
        if (storage) {
            usage |= 32; // native: ALLOW_UNORDERED_ACCESS
            if (!volume) {
                usage |= GpuTexture.USAGE_RENDER_ATTACHMENT;
            }
        }
        try {
            this.texture = (Dx12GpuTexture) backend.device().createTexture(name, usage,
                this.format, this.width, this.height, volume ? this.depth : 1, 1);
            this.view = (Dx12GpuTextureView) backend.device().createTextureView(this.texture, 0, 1);
        } catch (RuntimeException e) {
            throw new IllegalStateException("Could not allocate Iris custom image " + name
                + " (" + type + " " + this.format + " " + width + "x" + this.height + "x"
                + this.depth + ")", e);
        }
    }

    @Override
    public TextureType getType() {
        return this.type;
    }

    @Override
    public int getWidth() {
        return this.width;
    }

    @Override
    public int getHeight() {
        return this.height;
    }

    @Override
    public int getDepth() {
        return this.depth;
    }

    @Override
    public long getView() {
        if (this.closed) {
            throw new IllegalStateException("image closed");
        }
        return this.view.handle();
    }

    @Override
    public void upload(ByteBuffer data) {
        if (this.closed) {
            throw new IllegalStateException("image closed");
        }
        Dx12RenderBackend backend = this.backend;
        backend.encoder().dx12EnsureOpen();
        boolean volume = this.type == TextureType.TEXTURE_3D;
        if (!volume) {
            ByteBuffer dup = data.duplicate();
            backend.encoder().writeToTexture(this.texture, dup, 0, 0, 0, 0, this.width, this.height);
            return;
        }
        int sliceBytes = this.width * this.height * Math.max(1, this.format.blockSize());
        ByteBuffer dup = data.duplicate();
        for (int z = 0; z < this.depth; z++) {
            int remaining = dup.remaining();
            if (remaining <= 0) {
                break;
            }
            int len = Math.min(sliceBytes, remaining);
            ByteBuffer slice = dup.slice();
            slice.limit(len);
            backend.encoder().writeToTexture(this.texture, slice, 0, z, 0, 0, this.width,
                this.height);
            dup.position(dup.position() + len);
        }
    }

    @Override
    public void clear() {
        if (this.closed) {
            return;
        }
        Dx12RenderBackend backend = this.backend;
        backend.encoder().dx12EnsureOpen();
        boolean volume = this.type == TextureType.TEXTURE_3D;
        if (this.storage) {
            if (volume) {
                // 3D storage images (voxel masks/LPV/wave sims) are cleared every
                // frame by Iris. Clearing via staging uploads churns hundreds of
                // 512 KiB UPLOAD buffers per frame and exhausts D3D12 memory
                // (0x8007000E). Clear on the GPU with a full-volume UAV instead.
                try {
                    Dx12Native.dx12ClearUavTexture(backend.encoder().nativeHandle(),
                        this.texture.handle());
                } catch (RuntimeException e) {
                    throw new IllegalStateException("clearUavTexture failed for image "
                        + this.name + " (" + this.type + " " + this.format + " " + this.width
                        + "x" + this.height + "x" + this.depth + ")", e);
                }
            } else {
                Dx12Native.dx12ClearColorTexture(backend.encoder().nativeHandle(),
                    this.texture.handle(), 0.0f, 0.0f, 0.0f, 0.0f);
            }
            return;
        }
        int sliceBytes = this.width * this.height * Math.max(1, this.format.blockSize());
        byte[] zeros = new byte[Math.max(1, sliceBytes)];
        if (!volume) {
            backend.encoder().writeToTexture(this.texture, ByteBuffer.wrap(zeros), 0, 0, 0, 0,
                this.width, this.height);
        } else {
            for (int z = 0; z < this.depth; z++) {
                backend.encoder().writeToTexture(this.texture, ByteBuffer.wrap(zeros), 0, z, 0, 0,
                    this.width, this.height);
            }
        }
    }

    @Override
    public void close() {
        if (this.closed) {
            return;
        }
        this.closed = true;
        this.view.close();
        this.texture.close();
    }
}
