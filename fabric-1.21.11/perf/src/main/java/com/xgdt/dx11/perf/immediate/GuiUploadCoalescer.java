package com.xgdt.dx11.perf.immediate;

import com.mojang.blaze3d.buffers.GpuBuffer;
import com.mojang.blaze3d.buffers.GpuBufferSlice;
import com.mojang.blaze3d.systems.CommandEncoder;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;
import org.lwjgl.system.MemoryUtil;

/**
 * Render-thread staging and coalescing for {@code GuiRenderer.recordDraws}.
 *
 * <p>When {@link ImmediateFlags#guiOptimization()} is on, the mixin opens a
 * capture scope around one {@code recordDraws} call.  Write-only
 * {@code mapBuffer} calls inside it are answered with a staging-backed view
 * instead of touching the real mapping.  The staged ranges are grouped by
 * backing {@link GpuBuffer} and each contiguous run is packed into one
 * {@code writeToBuffer} call when the scope closes.</p>
 *
 * <p>The capture state, scratch buffers, upload slots, run slots and staged
 * view are all retained per render thread and reused across frames.</p>
 */
public final class GuiUploadCoalescer {
    private static final int INITIAL_STAGING_BYTES = 64 * 1024;
    private static final ThreadLocal<Capture> CAPTURE =
        ThreadLocal.withInitial(Capture::new);

    private GuiUploadCoalescer() {
    }

    /** Opens a capture scope for one {@code recordDraws} call. */
    public static void begin() {
        Capture capture = CAPTURE.get();
        capture.reset();
        if (ImmediateFlags.guiOptimization()) {
            capture.active = true;
        }
    }

    /**
     * Stages a write-only mapping, or returns {@code null} when the caller
     * must perform the original mapping itself.
     *
     * <p>A non-write mapping, or any mapping outside an active capture, is
     * left untouched.  An unusual write mapping (non-positive length, more
     * than {@code int} bytes, or exceeding the staging window) first flushes
     * earlier staged writes and then returns {@code null} so ordering is
     * preserved.</p>
     */
    public static GpuBuffer.MappedView intercept(
        CommandEncoder encoder,
        GpuBufferSlice slice,
        boolean read,
        boolean write) {
        Capture capture = CAPTURE.get();
        if (!capture.active || read || !write || slice == null || slice.buffer() == null) {
            return null;
        }
        capture.encoder = encoder;
        long offset = slice.offset();
        long length = slice.length();
        if (offset < 0
            || length <= 0
            || length > Integer.MAX_VALUE
            || length > Integer.MAX_VALUE - capture.stagingUsed) {
            capture.flush();
            return null;
        }
        return capture.stage(slice);
    }

    /**
     * Flushes all staged uploads and clears the scope.  No-op when the capture
     * was not active.
     */
    public static void flush() {
        Capture capture = CAPTURE.get();
        if (!capture.active) {
            return;
        }
        try {
            capture.flush();
        } finally {
            capture.reset();
        }
    }

    /** Clears an active capture after an exception without flushing it. */
    public static void resetIfActive() {
        Capture capture = CAPTURE.get();
        if (capture.active) {
            capture.reset();
        }
    }

    /** One staged mesh upload; pooled inside the capture. */
    private static final class Upload {
        GpuBuffer buffer;
        long offset;
        int length;
        int stagingOffset;
    }

    /**
     * Staging-backed mapped view returned to {@code recordDraws}.  {@code close}
     * does nothing; all staged bytes are packed into contiguous upload runs
     * when the capture flushes.  The instance is reused between meshes, and
     * vanilla calls {@code data()} and {@code close()} before the next
     * mapping.
     */
    private static final class StagedMappedView implements GpuBuffer.MappedView {
        private final Capture capture;

        StagedMappedView(Capture capture) {
            this.capture = capture;
        }

        @Override
        public ByteBuffer data() {
            return this.capture.dataView();
        }

        @Override
        public void close() {
        }
    }

    private static final class Capture {
        private boolean active;
        private CommandEncoder encoder;
        private ByteBuffer staging =
            ByteBuffer.allocateDirect(INITIAL_STAGING_BYTES).order(ByteOrder.nativeOrder());
        private ByteBuffer stagingView = this.staging.duplicate();
        private ByteBuffer pack =
            ByteBuffer.allocateDirect(INITIAL_STAGING_BYTES).order(ByteOrder.nativeOrder());
        private int stagingUsed;
        private int dataOffset;
        private int dataLength;
        private final StagedMappedView mappedView = new StagedMappedView(this);

        private Upload[] uploads = new Upload[64];
        private int uploadCount;
        private Upload[] run = new Upload[64];

        private GpuBuffer[] seenBuffers = new GpuBuffer[8];
        private int seenBufferCount;

        void reset() {
            this.active = false;
            this.encoder = null;
            clearUploads();
            this.stagingUsed = 0;
            this.dataOffset = 0;
            this.dataLength = 0;
        }

        private void clearUploads() {
            for (int i = 0; i < this.uploadCount; i++) {
                this.uploads[i].buffer = null;
            }
            this.uploadCount = 0;
        }

        GpuBuffer.MappedView stage(GpuBufferSlice slice) {
            int length = (int) slice.length();
            int stagingOffset = this.stagingUsed;
            ensureStaging(stagingOffset + length);
            Upload upload = nextUpload();
            upload.buffer = slice.buffer();
            upload.offset = slice.offset();
            upload.length = length;
            upload.stagingOffset = stagingOffset;
            this.stagingUsed = stagingOffset + length;
            this.dataOffset = stagingOffset;
            this.dataLength = length;
            return this.mappedView;
        }

        private ByteBuffer dataView() {
            ByteBuffer view = this.stagingView;
            view.limit(view.capacity());
            view.position(this.dataOffset);
            view.limit(this.dataOffset + this.dataLength);
            return view;
        }

        private Upload nextUpload() {
            int index = this.uploadCount;
            if (index == this.uploads.length) {
                this.uploads = Arrays.copyOf(this.uploads, index * 2);
            }
            Upload upload = this.uploads[index];
            if (upload == null) {
                upload = new Upload();
                this.uploads[index] = upload;
            }
            this.uploadCount = index + 1;
            return upload;
        }

        private void ensureStaging(int required) {
            if (required <= this.staging.capacity()) {
                return;
            }
            int capacity = Math.max(INITIAL_STAGING_BYTES, this.staging.capacity());
            while (capacity < required) {
                int grown = capacity << 1;
                capacity = grown > 0 ? grown : required;
            }
            ByteBuffer replacement =
                ByteBuffer.allocateDirect(capacity).order(ByteOrder.nativeOrder());
            if (this.stagingUsed > 0) {
                ByteBuffer src = this.staging.duplicate();
                src.position(0).limit(this.stagingUsed);
                ByteBuffer dst = replacement.duplicate();
                dst.position(0).limit(this.stagingUsed);
                MemoryUtil.memCopy(src, dst);
            }
            this.staging = replacement;
            this.stagingView = replacement.duplicate();
        }

        void flush() {
            if (this.uploadCount == 0) {
                this.encoder = null;
                this.stagingUsed = 0;
                return;
            }
            CommandEncoder currentEncoder = this.encoder;
            if (currentEncoder == null) {
                clearUploads();
                this.stagingUsed = 0;
                return;
            }
            this.seenBufferCount = 0;
            try {
                flushBuffers(currentEncoder);
            } finally {
                for (int i = 0; i < this.seenBufferCount; i++) {
                    this.seenBuffers[i] = null;
                }
                this.seenBufferCount = 0;
                clearUploads();
                this.stagingUsed = 0;
                this.encoder = null;
            }
        }

        private void flushBuffers(CommandEncoder currentEncoder) {
            for (int i = 0; i < this.uploadCount; i++) {
                GpuBuffer buffer = this.uploads[i].buffer;
                boolean seen = false;
                for (int s = 0; s < this.seenBufferCount; s++) {
                    if (this.seenBuffers[s] == buffer) {
                        seen = true;
                        break;
                    }
                }
                if (seen) {
                    continue;
                }
                if (this.seenBufferCount == this.seenBuffers.length) {
                    this.seenBuffers = Arrays.copyOf(
                        this.seenBuffers, this.seenBufferCount * 2);
                }
                this.seenBuffers[this.seenBufferCount++] = buffer;
                flushBuffer(currentEncoder, buffer);
            }
        }

        private void flushBuffer(CommandEncoder currentEncoder, GpuBuffer buffer) {
            int runCount = 0;
            long start = 0L;
            long end = 0L;
            for (int i = 0; i < this.uploadCount; i++) {
                Upload upload = this.uploads[i];
                if (upload.buffer != buffer) {
                    continue;
                }
                long uploadEnd = upload.offset + upload.length;
                if (runCount > 0
                    && (upload.offset < start
                        || upload.offset > end
                        || uploadEnd - start > Integer.MAX_VALUE)) {
                    flushRun(currentEncoder, buffer, start, end - start, runCount);
                    runCount = 0;
                }
                if (runCount == 0) {
                    start = upload.offset;
                    end = uploadEnd;
                } else if (uploadEnd > end) {
                    end = uploadEnd;
                }
                if (runCount == this.run.length) {
                    this.run = Arrays.copyOf(this.run, this.run.length * 2);
                }
                this.run[runCount++] = upload;
            }
            if (runCount > 0) {
                flushRun(currentEncoder, buffer, start, end - start, runCount);
            }
        }

        private void ensurePack(int required) {
            if (required <= this.pack.capacity()) {
                return;
            }
            int capacity = Math.max(INITIAL_STAGING_BYTES, this.pack.capacity());
            while (capacity < required) {
                int grown = capacity << 1;
                capacity = grown > 0 ? grown : required;
            }
            this.pack =
                ByteBuffer.allocateDirect(capacity).order(ByteOrder.nativeOrder());
        }

        private void flushRun(
            CommandEncoder currentEncoder,
            GpuBuffer buffer,
            long start,
            long length,
            int runCount) {
            int runLength = (int) length;
            ensurePack(runLength);
            ByteBuffer src = this.stagingView;
            ByteBuffer dst = this.pack;
            int srcCapacity = src.capacity();
            for (int i = 0; i < runCount; i++) {
                Upload upload = this.run[i];
                int relative = (int) (upload.offset - start);
                src.limit(srcCapacity);
                src.position(upload.stagingOffset);
                src.limit(upload.stagingOffset + upload.length);
                dst.limit(dst.capacity());
                dst.position(relative);
                dst.limit(relative + upload.length);
                MemoryUtil.memCopy(src, dst);
            }
            dst.limit(runLength);
            dst.position(0);
            currentEncoder.writeToBuffer(buffer.slice(start, length), dst);
        }
    }
}
