package com.xgdt.dx12.dx12;

import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.backend.common.BaseGpuBuffer;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import net.fabricmc.api.EnvType;
import net.fabricmc.api.Environment;

/**
 * D3D12-backed {@link GpuBuffer}.
 *
 * Mirrors the official {@code VulkanGpuBuffer.Direct}: the native side picks the
 * D3D12 heap type from the usage flags (UPLOAD for MAP_WRITE, READBACK for
 * MAP_READ, DEFAULT otherwise) and {@link #map} returns a direct ByteBuffer over
 * the persistently mapped memory.
 */
@Environment(EnvType.CLIENT)
public class Dx12GpuBuffer extends BaseGpuBuffer {
    /** Screenshot readback buffers that need their rows reversed when mapped. */
    private record FlipSpec(long rowBytes, int height) {
    }

    private static final Map<Long, FlipSpec> FLIP_ON_MAP = new ConcurrentHashMap<>();

    /** Called by the encoder for 26.4 screenshot copies (MC reads rows bottom-up). */
    public static void markFlipOnMap(long handle, long rowBytes, int height) {
        if (handle != 0L && rowBytes > 0L && height > 1) {
            FLIP_ON_MAP.put(handle, new FlipSpec(rowBytes, height));
        }
    }

    private final long handle;
    private boolean closed;

    public Dx12GpuBuffer(@Usage int usage, long size) {
        super(usage, size);
        this.handle = Dx12Native.dx12CreateBuffer(usage, size);
        if (this.handle == 0) {
            throw new IllegalStateException("dx12CreateBuffer returned a null handle");
        }
    }

    /** Native handle ({@code Dx12Object*} as long). */
    public long handle() {
        return this.handle;
    }

    @Override
    public GpuBufferSlice.MappedView map(long offset, long length, boolean read, boolean write) {
        if (length > Integer.MAX_VALUE) {
            throw new IllegalArgumentException("Mapping buffer slice larger than 2GB is not supported");
        }
        FlipSpec flipSpec = (read && !write && offset == 0L && length == this.size())
            ? FLIP_ON_MAP.remove(this.handle) : null;
        ByteBuffer data = Dx12Native.dx12MapBuffer(this.handle, offset, length, read, write);
        if (data == null) {
            throw new IllegalStateException("dx12MapBuffer returned null");
        }
        data.order(ByteOrder.LITTLE_ENDIAN);
        if (flipSpec != null && flipSpec.rowBytes() > 0L && flipSpec.height() > 1
            && flipSpec.rowBytes() * flipSpec.height() == length
            && length <= Integer.MAX_VALUE) {
            int rowBytes = (int) flipSpec.rowBytes();
            int height = flipSpec.height();
            ByteBuffer flipped = ByteBuffer.allocateDirect((int) length)
                .order(ByteOrder.LITTLE_ENDIAN);
            byte[] row = new byte[rowBytes];
            for (int y = 0; y < height; y++) {
                int srcRow = height - 1 - y;
                data.position(srcRow * rowBytes);
                data.get(row, 0, rowBytes);
                flipped.position(y * rowBytes);
                flipped.put(row, 0, rowBytes);
            }
            flipped.position(0);
            flipped.limit((int) length);
            Dx12Native.dx12UnmapBuffer(this.handle);
            return new GpuBufferSlice.MappedView(this.slice(offset, length), flipped, () -> { });
        }
        return new GpuBufferSlice.MappedView(this.slice(offset, length), data,
            () -> Dx12Native.dx12UnmapBuffer(this.handle));
    }

    @Override
    public void close() {
        if (this.closed) {
            return;
        }
        this.closed = true;
        FLIP_ON_MAP.remove(this.handle);
        Dx12Native.dx12DestroyResource(this.handle);
    }

    @Override
    public boolean isClosed() {
        return this.closed;
    }
}
