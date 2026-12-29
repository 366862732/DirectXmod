package com.xgdt.dx11.dx11;

import java.nio.ByteBuffer;
import org.lwjgl.system.MemoryUtil;

/**
 * Normalizes Java NIO buffers before they cross into native code.
 *
 * <p>{@link MemoryUtil#memAddress(ByteBuffer)} is only a native address for
 * direct buffers. For a heap buffer the underlying {@code Buffer.address}
 * field holds the array base offset (16 on HotSpot), so {@code memAddress}
 * returns {@code 16 + position}, which native code cannot dereference. GL
 * accepts heap client memory, so a heap buffer must be copied into direct
 * memory at the boundary instead of being forwarded as a bogus pointer.</p>
 */
public final class NativeBuffers {
    /**
     * Heap uploads are usually small and repeated on one thread; keep a
     * reusable scratch instead of allocating per call. Very large one-off
     * uploads are not retained, so a mod cannot pin an unbounded amount of
     * direct memory through the cache.
     */
    private static final int MAX_CACHED_BYTES = 16 * 1024 * 1024;

    private static final ThreadLocal<ByteBuffer> SCRATCH =
        ThreadLocal.withInitial(() -> ByteBuffer.allocateDirect(4096));

    private NativeBuffers() {
    }

    /**
     * Returns a direct buffer holding the remaining bytes of {@code data}.
     *
     * <p>Direct buffers are returned unchanged. For a heap source the result
     * is a reusable thread-local scratch buffer whose position is zero and
     * whose limit is the source's remaining byte count; it must be consumed
     * by the next native call and must not be retained.</p>
     */
    public static ByteBuffer direct(ByteBuffer data) {
        if (data.isDirect()) {
            return data;
        }
        int length = data.remaining();
        ByteBuffer copy;
        if (length > MAX_CACHED_BYTES) {
            copy = ByteBuffer.allocateDirect(length);
        } else {
            ByteBuffer scratch = SCRATCH.get();
            if (scratch.capacity() < length) {
                int grown = Math.max(length, scratch.capacity() * 2);
                scratch = ByteBuffer.allocateDirect(grown);
                SCRATCH.set(scratch);
            }
            copy = scratch;
        }
        copy.clear();
        copy.limit(length);
        copy.put(data.duplicate());
        copy.flip();
        return copy;
    }
}
