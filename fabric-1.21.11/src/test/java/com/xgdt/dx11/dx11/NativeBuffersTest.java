package com.xgdt.dx11.dx11;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.ByteBuffer;
import org.junit.jupiter.api.Test;
import org.lwjgl.system.MemoryUtil;

/**
 * Native boundaries must never dereference the array base offset that
 * {@code MemoryUtil.memAddress} returns for a heap buffer. These tests pin the
 * normalization: heap buffers become direct bytes with the same contents,
 * direct buffers stay untouched.
 */
class NativeBuffersTest {
    @Test
    void heapBufferIsCopiedToAReadableNativeAddress() {
        byte[] bytes = new byte[64];
        for (int i = 0; i < bytes.length; ++i) {
            bytes[i] = (byte) i;
        }
        ByteBuffer heap = ByteBuffer.wrap(bytes, 16, 32);

        ByteBuffer direct = NativeBuffers.direct(heap);

        assertTrue(direct.isDirect());
        assertEquals(32, direct.remaining());
        ByteBuffer nativeView = MemoryUtil.memByteBuffer(
            MemoryUtil.memAddress(direct), direct.remaining());
        byte[] copied = new byte[32];
        nativeView.get(copied);
        byte[] expected = new byte[32];
        System.arraycopy(bytes, 16, expected, 0, 32);
        assertArrayEquals(expected, copied);
    }

    @Test
    void directBufferIsPassedThroughUnchanged() {
        ByteBuffer direct = ByteBuffer.allocateDirect(16);
        direct.put((byte) 7).flip();

        assertSame(direct, NativeBuffers.direct(direct));
    }

    @Test
    void copyStartsAtTheCurrentPosition() {
        byte[] bytes = new byte[8];
        for (int i = 0; i < bytes.length; ++i) {
            bytes[i] = (byte) (100 + i);
        }
        ByteBuffer heap = ByteBuffer.wrap(bytes);
        heap.position(3);

        ByteBuffer direct = NativeBuffers.direct(heap);

        assertEquals(5, direct.remaining());
        byte[] copied = new byte[5];
        direct.duplicate().get(copied);
        assertArrayEquals(new byte[] {103, 104, 105, 106, 107}, copied);
    }

    @Test
    void scratchIsReusedAndGrows() {
        ByteBuffer small = NativeBuffers.direct(ByteBuffer.wrap(new byte[8]));
        assertTrue(small.isDirect());
        assertEquals(8, small.remaining());

        ByteBuffer large = NativeBuffers.direct(ByteBuffer.wrap(new byte[8192]));
        assertTrue(large.isDirect());
        assertEquals(8192, large.remaining());

        // The scratch is intentionally reused, so the next call replaces the
        // previous view. Callers must consume it before the next upload.
        ByteBuffer smallAgain = NativeBuffers.direct(ByteBuffer.wrap(new byte[8]));
        assertEquals(8, smallAgain.remaining());
    }
}
