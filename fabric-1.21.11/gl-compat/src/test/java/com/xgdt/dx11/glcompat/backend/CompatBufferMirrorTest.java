package com.xgdt.dx11.glcompat.backend;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.mojang.blaze3d.buffers.GpuBuffer;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import org.junit.jupiter.api.Test;

/**
 * The CPU mirror used for mapped writes to native-shadowed buffers.
 *
 * <p>Mapping a buffer that the native backend shadows must not open a native
 * mapping: uniform reads come from the shadow, which is only refreshed on
 * unmap, and persistent mappings may never unmap. The
 * mirror keeps those writes in Java memory until an explicit flush.</p>
 */
class CompatBufferMirrorTest {
    @Test
    void mirrorIsZeroedAndNativeOrder() {
        CompatBuffer buffer = new CompatBuffer(7);

        buffer.allocateMirror(16);

        ByteBuffer mirror = buffer.mirror;
        assertNotNull(mirror);
        assertEquals(16, mirror.capacity());
        assertEquals(ByteOrder.nativeOrder(), mirror.order());
        for (int i = 0; i < 16; ++i) {
            assertEquals(0, mirror.get(i));
        }
    }

    @Test
    void mirrorViewStartsAtTheRequestedOffset() {
        CompatBuffer buffer = new CompatBuffer(7);
        buffer.allocateMirror(16);

        ByteBuffer view = buffer.mirrorView(4, 8);

        assertNotNull(view);
        assertEquals(8, view.remaining());
        assertEquals(ByteOrder.nativeOrder(), view.order());
        view.putInt(0, 0x01020304);
        assertEquals(0x01020304, buffer.mirror.getInt(4));
    }

    @Test
    void mirrorViewRejectsRangesOutsideTheStorage() {
        CompatBuffer buffer = new CompatBuffer(7);
        buffer.allocateMirror(8);

        assertNull(buffer.mirrorView(-1, 4));
        assertNull(buffer.mirrorView(0, 9));
        assertNull(buffer.mirrorView(6, 4));
        assertNull(buffer.mirrorView(0, 0));
    }

    @Test
    void releasingTheStorageDropsTheMirror() {
        CompatBuffer buffer = new CompatBuffer(7);
        buffer.allocateMirror(8);

        buffer.clearStorage();

        assertNull(buffer.mirror, "a stale mirror must never outlive its data store");
    }

    @Test
    void mirrorPolicyMatchesTheNativeShadowRule() {
        // GL_UNIFORM_BUFFER storage always keeps a native shadow.
        assertTrue(GlEmulation.hasCpuShadow(
            GlEmulation.deviceUsageFor(GlEmulation.GL_UNIFORM_BUFFER, 1024, false, 0)));

        // Uniform-block-sized storage of any target keeps a shadow.
        assertTrue(GlEmulation.hasCpuShadow(
            GlEmulation.deviceUsageFor(GlEmulation.GL_ARRAY_BUFFER, 1024, false, 0)));

        // Large geometry buffers stay shadow-free.
        assertFalse(GlEmulation.hasCpuShadow(
            GlEmulation.deviceUsageFor(GlEmulation.GL_ARRAY_BUFFER, 1 << 20, false, 0)));

        // A read-mapped buffer still needs a CPU copy for glMapBuffer reads.
        assertTrue(GlEmulation.hasCpuShadow(
            GlEmulation.deviceUsageFor(GlEmulation.GL_ARRAY_BUFFER, 1 << 20, true, 0)));
        assertTrue((GlEmulation.deviceUsageFor(
            GlEmulation.GL_ARRAY_BUFFER, 1 << 20, true, 0) & GpuBuffer.USAGE_MAP_READ) != 0);
    }

    @Test
    void staticStorageStaysGpuResidentWhileStreamsKeepTheMapPath() {
        // Large static storage is written once and then copied from or into;
        // keeping it DEFAULT avoids a CPU duplicate and allows region copies.
        int staticArena = GlEmulation.deviceUsageFor(
            GlEmulation.GL_ARRAY_BUFFER, 1 << 20, false, GlEmulation.GL_STATIC_DRAW);
        assertFalse(GlEmulation.hasCpuShadow(staticArena));
        assertEquals(0, staticArena & GpuBuffer.USAGE_MAP_WRITE);

        // Streamed geometry is rewritten in flight and keeps the map path.
        int stream = GlEmulation.deviceUsageFor(
            GlEmulation.GL_ARRAY_BUFFER, 1 << 20, false, GlEmulation.GL_STREAM_DRAW);
        assertEquals(GpuBuffer.USAGE_MAP_WRITE, stream & GpuBuffer.USAGE_MAP_WRITE);
        assertFalse(GlEmulation.hasCpuShadow(stream));

        // Small static storage stays mappable and shadowed so it can back a
        // uniform block later.
        int smallStatic = GlEmulation.deviceUsageFor(
            GlEmulation.GL_ARRAY_BUFFER, 1024, false, GlEmulation.GL_STATIC_DRAW);
        assertTrue(GlEmulation.hasCpuShadow(smallStatic));
        assertEquals(GpuBuffer.USAGE_MAP_WRITE, smallStatic & GpuBuffer.USAGE_MAP_WRITE);
    }
}
