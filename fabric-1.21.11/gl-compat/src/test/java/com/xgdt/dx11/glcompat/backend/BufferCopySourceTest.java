package com.xgdt.dx11.glcompat.backend;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import org.junit.jupiter.api.Test;

/**
 * Retained client bytes for streaming copy-source storage.
 *
 * <p>A temporary upload store can be filled with {@code glBufferData} and
 * immediately consumed by {@code glCopyBufferSubData}. On a software
 * rasterizer the device-to-device copy dominates the frame, so the compat
 * layer keeps those client bytes and serves the copy as an upload into the
 * destination. These tests pin the contract that makes that safe: the bytes
 * must cover exactly the requested range and must disappear on any write.</p>
 */
class BufferCopySourceTest {
    private static ByteBuffer payload(int length) {
        ByteBuffer data = ByteBuffer.allocateDirect(length).order(ByteOrder.nativeOrder());
        for (int i = 0; i < length; ++i) {
            data.put(i, (byte) (i * 7 + 1));
        }
        return data;
    }

    @Test
    void streamingCopyHintsRetainTheirPayload() {
        assertTrue(GlEmulation.isCopySourceUsage(GlEmulation.GL_STREAM_COPY));
        assertTrue(GlEmulation.isCopySourceUsage(GlEmulation.GL_DYNAMIC_COPY));
    }

    @Test
    void drawSourceHintsDoNotRetainTheirPayload() {
        assertFalse(GlEmulation.isCopySourceUsage(GlEmulation.GL_STREAM_DRAW));
        assertFalse(GlEmulation.isCopySourceUsage(GlEmulation.GL_STREAM_READ));
        assertFalse(GlEmulation.isCopySourceUsage(GlEmulation.GL_DYNAMIC_DRAW));
        assertFalse(GlEmulation.isCopySourceUsage(GlEmulation.GL_DYNAMIC_READ));
        assertFalse(GlEmulation.isCopySourceUsage(GlEmulation.GL_STATIC_DRAW));
        assertFalse(GlEmulation.isCopySourceUsage(GlEmulation.GL_STATIC_READ));
        assertFalse(GlEmulation.isCopySourceUsage(0));
    }

    @Test
    void retainedBytesCoverTheUploadedRangeOnly() {
        CompatBuffer buffer = new CompatBuffer(1);
        ByteBuffer data = payload(64);

        GlEmulation.retainCopySource(buffer, GlEmulation.GL_STREAM_COPY, data);

        ByteBuffer whole = buffer.stagedCopyView(0, 64);
        assertNotNull(whole);
        byte[] expected = new byte[64];
        byte[] actual = new byte[64];
        data.duplicate().get(expected);
        whole.get(actual);
        assertArrayEquals(expected, actual);

        ByteBuffer middle = buffer.stagedCopyView(16, 8);
        assertNotNull(middle);
        assertEquals((byte) (16 * 7 + 1), middle.get(0));
    }

    @Test
    void retainedBytesRejectRangesOutsideThePayload() {
        CompatBuffer buffer = new CompatBuffer(1);
        GlEmulation.retainCopySource(buffer, GlEmulation.GL_STREAM_COPY, payload(32));

        assertNull(buffer.stagedCopyView(0, 33), "a copy past the payload is a device copy");
        assertNull(buffer.stagedCopyView(33, 1));
        assertNull(buffer.stagedCopyView(-1, 4));
        assertNull(buffer.stagedCopyView(0, 0));
    }

    @Test
    void payloadIsCopiedNotAliased() {
        CompatBuffer buffer = new CompatBuffer(1);
        ByteBuffer data = payload(16);

        GlEmulation.retainCopySource(buffer, GlEmulation.GL_STREAM_COPY, data);
        data.put(0, (byte) 0x7F);

        ByteBuffer view = buffer.stagedCopyView(0, 16);
        assertNotNull(view);
        assertEquals((byte) 1, view.get(0), "the client may reuse its buffer after glBufferData");
    }

    @Test
    void repeatedUploadsReuseTheRetainedAllocation() {
        CompatBuffer buffer = new CompatBuffer(1);
        GlEmulation.retainCopySource(buffer, GlEmulation.GL_STREAM_COPY, payload(1024));
        ByteBuffer first = buffer.stagedCopySource;
        assertNotNull(first);

        GlEmulation.retainCopySource(buffer, GlEmulation.GL_STREAM_COPY, payload(512));

        assertSame(first, buffer.stagedCopySource,
            "chunk uploads must not allocate a direct buffer per section");
        assertEquals(512, buffer.stagedCopySource.limit());
        assertNull(buffer.stagedCopyView(512, 1));
    }

    @Test
    void largerPayloadGrowsTheRetainedAllocation() {
        CompatBuffer buffer = new CompatBuffer(1);
        GlEmulation.retainCopySource(buffer, GlEmulation.GL_STREAM_COPY, payload(512));
        GlEmulation.retainCopySource(buffer, GlEmulation.GL_STREAM_COPY, payload(4096));

        assertNotNull(buffer.stagedCopyView(0, 4096));
    }

    @Test
    void oversizedPayloadIsNotRetained() {
        CompatBuffer buffer = new CompatBuffer(1);
        GlEmulation.retainCopySource(buffer, GlEmulation.GL_STREAM_COPY, payload(64));
        ByteBuffer huge = payload(GlEmulation.MAX_RETAINED_COPY_SOURCE_BYTES + 1);
        GlEmulation.retainCopySource(buffer, GlEmulation.GL_STREAM_COPY, huge);

        assertNull(buffer.stagedCopySource, "an oversized upload must release the retained bytes");
    }

    @Test
    void allocationWithoutClientBytesRetainsNothing() {
        CompatBuffer buffer = new CompatBuffer(1);
        GlEmulation.retainCopySource(buffer, GlEmulation.GL_STREAM_COPY, payload(64));

        GlEmulation.retainCopySource(buffer, GlEmulation.GL_STREAM_COPY, null);

        assertNull(buffer.stagedCopySource);
    }

    @Test
    void nonCopyUsageReleasesTheRetainedBytes() {
        CompatBuffer buffer = new CompatBuffer(1);
        GlEmulation.retainCopySource(buffer, GlEmulation.GL_STREAM_COPY, payload(64));

        GlEmulation.retainCopySource(buffer, GlEmulation.GL_STREAM_DRAW, payload(64));

        assertNull(buffer.stagedCopySource);
    }

    @Test
    void emptyingTheStoreDropsTheRetainedBytes() {
        CompatBuffer buffer = new CompatBuffer(1);
        GlEmulation.retainCopySource(buffer, GlEmulation.GL_STREAM_COPY, payload(64));

        buffer.clearStorage();

        assertNull(buffer.stagedCopySource, "stale client bytes must never outlive their store");
    }
}
