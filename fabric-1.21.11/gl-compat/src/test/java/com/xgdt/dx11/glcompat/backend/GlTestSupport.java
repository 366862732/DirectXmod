package com.xgdt.dx11.glcompat.backend;

import com.mojang.blaze3d.buffers.GpuBuffer;
import com.mojang.blaze3d.opengl.GlTexture;
import com.mojang.blaze3d.textures.GpuTexture;
import com.mojang.blaze3d.textures.TextureFormat;
import com.xgdt.dx11.dx11.GlTextureNames;

/** Shared headless fixtures for the compatibility behavior tests. */
final class GlTestSupport {
    private GlTestSupport() {
    }

    static final class TestGpuBuffer extends GpuBuffer {
        boolean closed;

        TestGpuBuffer(int usage, long size) {
            super(usage, size);
        }

        @Override
        public boolean isClosed() {
            return this.closed;
        }

        @Override
        public void close() {
            this.closed = true;
        }
    }

    static final class TestTexture extends GlTexture {
        TestTexture(
            int name, TextureFormat format, int width, int height,
            int depthOrLayers, int mipLevels) {
            super(GpuTexture.USAGE_TEXTURE_BINDING | GpuTexture.USAGE_RENDER_ATTACHMENT
                    | GpuTexture.USAGE_COPY_SRC | GpuTexture.USAGE_COPY_DST,
                "engine-test", format, width, height, depthOrLayers, mipLevels, name);
        }

        @Override
        public void close() {
            this.closed = true;
        }
    }

    /** Allocates and registers an engine texture under a synthetic GL name. */
    static TestTexture engineTexture(
        TextureFormat format, int width, int height, int depthOrLayers, int mipLevels) {
        int name = GlTextureNames.allocate();
        TestTexture texture = new TestTexture(
            name, format, width, height, depthOrLayers, mipLevels);
        GlTextureNames.register(name, texture);
        return texture;
    }

    static void unregister(TestTexture texture) {
        if (texture != null) {
            GlTextureNames.unregister(texture.glId());
        }
    }

    /** Seeds a buffer name with a fake native buffer, size and CPU mirror. */
    static CompatBuffer seedBuffer(GlEmulation emulation, int size) {
        int id = emulation.genBuffer();
        CompatBuffer buffer = emulation.buffer(id);
        buffer.byteSize = size;
        buffer.buffer = new TestGpuBuffer(
            GpuBuffer.USAGE_MAP_READ | GpuBuffer.USAGE_MAP_WRITE
                | GpuBuffer.USAGE_COPY_SRC | GpuBuffer.USAGE_COPY_DST
                | GpuBuffer.USAGE_VERTEX | GpuBuffer.USAGE_INDEX,
            size);
        buffer.allocateMirror(size);
        return buffer;
    }
}
