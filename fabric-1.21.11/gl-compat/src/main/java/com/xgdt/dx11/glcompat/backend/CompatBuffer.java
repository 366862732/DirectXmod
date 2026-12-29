package com.xgdt.dx11.glcompat.backend;

import com.mojang.blaze3d.buffers.GpuBuffer;
import com.mojang.blaze3d.buffers.GpuBufferSlice;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import org.jspecify.annotations.Nullable;

/**
 * A GL buffer name backed by a {@link GpuBuffer}. The device buffer is created
 * on first {@code glBufferData} (GL semantics: the name exists earlier and is
 * unsized).
 */
public final class CompatBuffer {
    public final int id;
    public int lastTarget;
    public @Nullable GpuBuffer buffer;
    public long byteSize;
    /** GL usage from glBufferData, for informational queries. */
    public int glUsage;
    /**
     * CPU mirror for buffers the native backend keeps in a CPU shadow.
     *
     * <p>The native shadow is the authoritative CPU copy for uniform reads,
     * but it is only refreshed when a mapping is unmapped. Mods may hold a
     * persistent mapping open for the lifetime of the buffer, so writes
     * through that mapping would never reach the shadow. Mapping such buffers through this mirror keeps the writes in
     * Java memory and flushes them with {@code glFlushMappedBufferRange}
     * without opening a native mapping. Buffers without a native shadow stay
     * on the zero-copy native mapping path.</p>
     */
    public @Nullable ByteBuffer mirror;

    /**
     * Client bytes of the most recent {@code glBufferData} payload, valid for
     * {@code [0, stagedCopySource.limit())}.
     *
     * <p>Streaming copy-source storage ({@code GL_STREAM_COPY} /
     * {@code GL_DYNAMIC_COPY}) is by definition filled from client memory and
     * then read by a copy. A client can fill a temporary store with
     * {@code glBufferData} and then move it into an arena with
     * {@code glCopyBufferSubData}. Retaining the
     * uploaded bytes until the next write lets the copy be served as an
     * upload into the destination, replacing a device-to-device copy pass with
     * one memcpy. The cache is dropped by every write to the buffer, so it can
     * never serve stale bytes.</p>
     */
    public @Nullable ByteBuffer stagedCopySource;

    /** True when this buffer store was declared immutable. */
    public boolean immutable;
    /** GL_MAP_* storage flags passed to glBufferStorage, when immutable. */
    public int storageFlags;
    /**
     * True when {@link #buffer} is an engine-owned buffer addressed through a
     * synthetic GL name. Borrowed buffers are never closed by GL-side
     * deletion; the engine owns their lifetime.
     */
    public boolean borrowed;

    /** Cached 0..size uniform slice; rebuilt when the store or its size changes. */
    private @Nullable GpuBufferSlice uniformSlice;
    private @Nullable GpuBuffer uniformSliceBuffer;
    private long uniformSliceSize;

    public CompatBuffer(int id) {
        this.id = id;
    }

    /**
     * A cached slice of the whole store for uniform-block binding.  Rebuilding
     * the slice on every draw only allocated garbage; the pass compares the
     * slice's buffer, offset and length rather than the object identity.
     */
    public @Nullable GpuBufferSlice uniformSlice() {
        GpuBuffer storage = this.buffer;
        if (storage == null || storage.isClosed()) {
            return null;
        }
        long size = Math.min(this.byteSize, storage.size());
        if (size <= 0) {
            return null;
        }
        if (this.uniformSlice == null
            || this.uniformSliceBuffer != storage
            || this.uniformSliceSize != size) {
            this.uniformSlice = new GpuBufferSlice(storage, 0, size);
            this.uniformSliceBuffer = storage;
            this.uniformSliceSize = size;
        }
        return this.uniformSlice;
    }

    /**
     * A native-order view of the staged copy-source bytes covering
     * {@code [offset, offset + size)}, or null when those bytes are not
     * retained (the caller must then fall back to a device copy).
     */
    public @Nullable ByteBuffer stagedCopyView(long offset, long size) {
        ByteBuffer stored = this.stagedCopySource;
        if (stored == null || offset < 0 || size <= 0
            || offset > stored.limit() || size > stored.limit() - offset) {
            return null;
        }
        ByteBuffer view = stored.duplicate();
        view.position((int) offset);
        view.limit((int) (offset + size));
        return view.slice().order(ByteOrder.nativeOrder());
    }

    /**
     * Allocates a zeroed native-order mirror. Direct storage is required
     * because GL clients take the address of the mapped buffer and write it
     * through native helpers such as {@code MemoryUtil.memPutInt}.
     */
    public void allocateMirror(long size) {
        if (size <= 0 || size > Integer.MAX_VALUE) {
            this.mirror = null;
            return;
        }
        this.mirror = ByteBuffer.allocateDirect((int) size).order(ByteOrder.nativeOrder());
    }

    /**
     * A native-order view of {@code [offset, offset + size)} inside the
     * mirror, or null when the mirror is absent or the range is invalid.
     */
    public @Nullable ByteBuffer mirrorView(long offset, long size) {
        ByteBuffer storage = this.mirror;
        if (storage == null || offset < 0 || size <= 0
            || offset > storage.capacity() || size > storage.capacity() - offset) {
            return null;
        }
        ByteBuffer view = storage.duplicate();
        view.position((int) offset);
        view.limit((int) (offset + size));
        return view.slice().order(ByteOrder.nativeOrder());
    }

    /**
     * Drops the backend allocation while keeping the GL buffer name.
     *
     * <p>GL allows a buffer's data store to be resized to zero; D3D11 has no
     * zero-byte resource. An empty GL buffer is therefore represented by a
     * null {@link #buffer} and a zero {@link #byteSize}. The name still exists
     * ({@code glIsBuffer} is true) and can be reallocated later.</p>
     */
    public void clearStorage() {
        this.uniformSlice = null;
        this.uniformSliceBuffer = null;
        this.uniformSliceSize = 0;
        if (this.borrowed) {
            this.buffer = null;
            this.byteSize = 0;
            this.immutable = false;
            this.storageFlags = 0;
            this.mirror = null;
            this.stagedCopySource = null;
            return;
        }
        if (this.buffer != null && !this.buffer.isClosed()) {
            this.buffer.close();
        }
        this.buffer = null;
        this.byteSize = 0;
        this.immutable = false;
        this.storageFlags = 0;
        this.mirror = null;
        this.stagedCopySource = null;
    }

    public void release() {
        clearStorage();
    }
}
