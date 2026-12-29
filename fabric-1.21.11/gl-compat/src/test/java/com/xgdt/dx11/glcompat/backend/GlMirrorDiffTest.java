package com.xgdt.dx11.glcompat.backend;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import org.junit.jupiter.api.Test;

/**
 * Span detection for mirrored mapped-buffer uploads: the tail scan must stop
 * at the last modified byte so unchanged suffix bytes are not counted in the
 * upload span.
 */
class GlMirrorDiffTest {
    private static ByteBuffer buffer(int length) {
        ByteBuffer bytes =
            ByteBuffer.allocateDirect(length).order(ByteOrder.nativeOrder());
        for (int i = 0; i < length; ++i) {
            bytes.put(i, (byte) (i * 13 + 7));
        }
        return bytes;
    }

    @Test
    void lastByteAtEndIsIncluded() {
        ByteBuffer live = buffer(64);
        ByteBuffer snapshot = buffer(64);
        live.put(47, (byte) (live.get(47) + 1));

        assertEquals(48, GlEmulation.mirrorDiffEnd(live, snapshot, 0, 64));
    }

    @Test
    void unchangedTailIsTrimmedWordWiseAndByteWise() {
        ByteBuffer live = buffer(64);
        ByteBuffer snapshot = buffer(64);
        live.put(9, (byte) (live.get(9) + 1));
        live.put(10, (byte) (live.get(10) + 1));

        assertEquals(11, GlEmulation.mirrorDiffEnd(live, snapshot, 0, 64));
        assertEquals(11, GlEmulation.mirrorDiffEnd(live, snapshot, 8, 64));
        assertEquals(11, GlEmulation.mirrorDiffEnd(live, snapshot, 9, 40));
    }

    @Test
    void mismatchAtFirstByteKeepsSingleByteSpan() {
        ByteBuffer live = buffer(32);
        ByteBuffer snapshot = buffer(32);
        live.put(5, (byte) (live.get(5) + 1));

        assertEquals(6, GlEmulation.mirrorDiffEnd(live, snapshot, 5, 32));
    }

    @Test
    void mismatchAtFinalByteOfUnalignedRange() {
        ByteBuffer live = buffer(31);
        ByteBuffer snapshot = buffer(31);
        live.put(20, (byte) (live.get(20) + 1));

        assertEquals(21, GlEmulation.mirrorDiffEnd(live, snapshot, 3, 31));
    }
}
