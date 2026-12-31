package com.mojang.blaze3d.opengl;

import com.mojang.blaze3d.buffers.GpuBuffer;
import java.nio.ByteBuffer;
import java.util.function.Supplier;

/**
 * GL buffer-storage API surface for the D3D11-backed {@link GlCompatDevice}.
 *
 * <p>The D3D11 backend never creates {@link GlBuffer}s; a mod taking this
 * path cannot be served by translating a single call (it would have to own
 * the whole buffer object), so the operations fail explicitly instead of
 * returning objects that would break later. Mods that use the ordinary
 * {@code GpuDevice} buffer API keep working normally.</p>
 */
public final class GlCompatBufferStorage extends BufferStorage {
    public static final GlCompatBufferStorage INSTANCE = new GlCompatBufferStorage();

    private GlCompatBufferStorage() {
    }

    @Override
    public GlBuffer createBuffer(DirectStateAccess dsa, Supplier<String> label, int usage, long size) {
        throw unsupported();
    }

    @Override
    public GlBuffer createBuffer(
        DirectStateAccess dsa, Supplier<String> label, int usage, ByteBuffer data) {
        throw unsupported();
    }

    @Override
    public GlBuffer.GlMappedView mapBuffer(
        DirectStateAccess dsa, GlBuffer buffer, long offset, long length, int access) {
        throw unsupported();
    }

    private static UnsupportedOperationException unsupported() {
        return new UnsupportedOperationException(
            "GL buffer storage is not available on the DirectXMod D3D11 backend; "
                + "use the GpuDevice buffer API");
    }
}
