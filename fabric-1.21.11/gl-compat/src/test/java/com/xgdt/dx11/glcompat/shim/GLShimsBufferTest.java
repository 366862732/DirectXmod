package com.xgdt.dx11.glcompat.shim;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;

/**
 * GL name buffers may be heap-backed. Decoding must read the Java bytes, not
 * the array base offset returned by {@code MemoryUtil.memAddress}.
 */
class GLShimsBufferTest {
    @Test
    void decodesANullTerminatedHeapName() {
        ByteBuffer name = ByteBuffer.wrap("uModelView\0ignored".getBytes(StandardCharsets.UTF_8));
        assertEquals("uModelView", GLShims.byteBufferString(name));
    }

    @Test
    void decodesFromTheCurrentPosition() {
        ByteBuffer name = ByteBuffer.wrap("skip\0aPosition".getBytes(StandardCharsets.UTF_8));
        name.position(5);
        assertEquals("aPosition", GLShims.byteBufferString(name));
    }

    @Test
    void decodesADirectNameWithoutATerminator() {
        ByteBuffer name = ByteBuffer.allocateDirect(9);
        name.put("uFog\0tail".getBytes(StandardCharsets.UTF_8)).flip();
        assertEquals("uFog", GLShims.byteBufferString(name));
    }
}
