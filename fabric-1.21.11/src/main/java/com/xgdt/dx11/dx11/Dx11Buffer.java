package com.xgdt.dx11.dx11;

import com.mojang.blaze3d.buffers.GpuBuffer;
import com.mojang.blaze3d.opengl.GlBuffer;
import java.nio.ByteBuffer;
import java.util.function.Supplier;
import org.jspecify.annotations.Nullable;
import org.lwjgl.system.MemoryUtil;

/**
 * {@link GpuBuffer} backed by a native {@code ID3D11Buffer}.
 *
 * <p>Extending {@link GlBuffer} gives the buffer a real GL name for mods that
 * cast engine buffers to the GL type and pass the handle into raw GL calls.
 * The compatibility layer registers that name as a borrowed view of this
 * buffer, so GL buffer bindings (element, indirect, uniform) resolve to the
 * same D3D11 resource. The native handle is kept separately.</p>
 *
 * <p>Mapped views expose only the requested slice, mirroring the vanilla GL
 * backend even though D3D11 maps whole buffers.</p>
 */
final class Dx11Buffer extends GlBuffer implements Dx11Resource {
    private final Dx11Device device;
    private final long nativeHandle;
    private final boolean compatNameRegistered;
    private @Nullable Dx11MappedView mappedView;
    // Bumped whenever the CPU-visible contents change.  Render-pass binding
    // caches use it to notice that the same (buffer, offset, length) slice now
    // holds different bytes and must be re-uploaded.
    private long revision;

    private static int allocateGlName(long size) {
        return GlCompatService.allocateEngineBufferId(size);
    }

    private static @Nullable Supplier<String> labelSupplier(@Nullable String label) {
        return label == null ? null : () -> label;
    }

    Dx11Buffer(Dx11Device device, @Nullable String label, int usage, long size) {
        super(labelSupplier(label), null, usage, size, allocateGlName(size), null);
        if (size <= 0L || size > Integer.MAX_VALUE) {
            throw new IllegalArgumentException("Invalid buffer size: " + size);
        }
        this.device = device;
        this.nativeHandle = Dx11Native.nativeCreateBuffer(
            device.nativeHandle(), usage, (int) size, 0L, 0);
        if (this.nativeHandle == 0L) {
            throw new IllegalStateException("Could not create D3D11 buffer");
        }
        this.compatNameRegistered = GlCompatService.registerEngineBuffer(this.handle, this, size);
        device.register(this);
    }

    /**
     * Creates {@code size} bytes of storage and copies only {@code initial},
     * which may be shorter. GL allocates the full declared store; the D3D11
     * resource has to have the same byte length.
     */
    Dx11Buffer(
        Dx11Device device, @Nullable String label, int usage, long size,
        @Nullable ByteBuffer initial) {
        super(labelSupplier(label), null, usage, size, allocateGlName(size), null);
        if (size <= 0L || size > Integer.MAX_VALUE) {
            throw new IllegalArgumentException("Invalid buffer size: " + size);
        }
        this.device = device;
        final int initialSize = initial == null ? 0 : initial.remaining();
        long address = 0L;
        if (initialSize > 0) {
            address = MemoryUtil.memAddress(NativeBuffers.direct(initial));
        }
        this.nativeHandle = Dx11Native.nativeCreateBuffer(
            device.nativeHandle(), usage, (int) size, address, initialSize);
        if (this.nativeHandle == 0L) {
            throw new IllegalStateException("Could not create D3D11 buffer");
        }
        if (initialSize > 0) {
            com.xgdt.dx11.metrics.Dx11Metrics.onUpload(initialSize);
        }
        this.compatNameRegistered = GlCompatService.registerEngineBuffer(this.handle, this, size);
        device.register(this);
    }

    Dx11Buffer(Dx11Device device, @Nullable String label, int usage, ByteBuffer data) {
        super(labelSupplier(label), null, usage, data.remaining(),
            allocateGlName(data.remaining()), null);
        if (data.remaining() <= 0) {
            throw new IllegalArgumentException("Invalid buffer size: " + data.remaining());
        }
        this.device = device;
        ByteBuffer direct = NativeBuffers.direct(data);
        this.nativeHandle = Dx11Native.nativeCreateBuffer(
            device.nativeHandle(), usage, data.remaining(),
            MemoryUtil.memAddress(direct), data.remaining());
        if (this.nativeHandle == 0L) {
            throw new IllegalStateException("Could not create D3D11 buffer");
        }
        com.xgdt.dx11.metrics.Dx11Metrics.onUpload(data.remaining());
        this.compatNameRegistered =
            GlCompatService.registerEngineBuffer(this.handle, this, data.remaining());
        device.register(this);
    }

    long handle() {
        return this.nativeHandle;
    }

    /** The synthetic GL buffer name carried by the inherited {@link GlBuffer}. */
    int glName() {
        return this.handle;
    }

    long revision() {
        return this.revision;
    }

    void markWritten() {
        ++this.revision;
    }

    /**
     * Publishes changed spans of the active native write mapping and bumps
     * the revision only when bytes actually changed.
     */
    boolean flushMapped(long offset, long size) {
        boolean changed = Dx11Native.nativeFlushMappedBuffer(this.nativeHandle, offset, size);
        if (changed) {
            ++this.revision;
        }
        return changed;
    }

    boolean isMapped() {
        return this.mappedView != null && !this.mappedView.isClosed();
    }

    /**
     * True when a consumer must ask the native layer to scan the live mapping
     * for writes that the Java side has not been told about.  Explicit-flush
     * mappings publish every changed range through {@link #flushMapped}, which
     * bumps the revision, so their bindings follow the normal revision cache.
     */
    boolean requiresConsumerFlush() {
        return this.mappedView != null && !this.mappedView.isClosed()
            && this.mappedView.autoFlush();
    }

    Dx11MappedView map(long offset, long size, boolean read, boolean write) {
        return this.map(offset, size, read, write, true);
    }

    Dx11MappedView map(
        long offset, long size, boolean read, boolean write, boolean autoFlush) {
        if (this.closed) {
            throw new IllegalStateException("Buffer is closed");
        }
        if (this.mappedView != null && !this.mappedView.isClosed()) {
            throw new IllegalStateException("Buffer is already mapped");
        }
        ByteBuffer data = Dx11Native.nativeMapBuffer(
            this.nativeHandle, offset, size, read, write, autoFlush);
        if (data == null) {
            throw new IllegalStateException("Could not map buffer");
        }
        Dx11MappedView view = new Dx11MappedView(this, data, write, size, autoFlush);
        this.mappedView = view;
        return view;
    }

    void onUnmapped(Dx11MappedView view) {
        if (this.mappedView == view) {
            this.mappedView = null;
        }
        if (Dx11Native.nativeUnmapBuffer(this.nativeHandle)) {
            ++this.revision;
        }
    }

    void discardMappedView(Dx11MappedView view) {
        if (this.mappedView == view) {
            this.mappedView = null;
        }
        Dx11Native.nativeDiscardMappedBuffer(this.nativeHandle);
    }

    @Override
    public void close() {
        if (!this.closed) {
            this.closed = true;
            if (this.mappedView != null && !this.mappedView.isClosed()) {
                this.mappedView.close();
            }
            this.device.unregister(this);
            Dx11Native.nativeDestroyBuffer(this.nativeHandle);
            if (this.compatNameRegistered) {
                GlCompatService.unregisterEngineBuffer(this.handle);
            }
            MEMORY_POOl.free((long) this.handle);
        }
    }

    @Override
    public boolean isClosed() {
        return this.closed;
    }

    @Override
    public long nativeHandle() {
        return this.nativeHandle;
    }

    @Override
    public void destroyNative() {
        close();
    }
}
