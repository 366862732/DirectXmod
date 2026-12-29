package com.xgdt.dx11.glcompat.backend;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.mojang.blaze3d.buffers.GpuBuffer;
import com.xgdt.dx11.dx11.Dx11Native;
import org.junit.jupiter.api.Test;

/**
 * Buffer usage mapping for the GL compatibility layer.
 *
 * <p>D3D11 constant buffers are an exclusive binding class: the
 * {@code D3D11_BIND_CONSTANT_BUFFER} flag cannot be combined with vertex or
 * index bindings. GL buffer objects are target-agnostic, so the compat layer
 * must request a CPU shadow for uniform-capable storage instead of the
 * exclusive bind flag. These tests pin that mapping without needing a GPU.</p>
 */
class GlEmulationBufferUsageTest {
    /** Mirrors the native guard: no mixed buffer may ask for the UBO bind flag. */
    private static void assertNoExclusiveUniformFlag(int usage) {
        assertEquals(0, usage & GpuBuffer.USAGE_UNIFORM,
            "compat buffers must never request the exclusive D3D11 constant-buffer bind flag");
    }

    @Test
    void shadowHintDoesNotCollideWithMojangUsageBits() {
        int mojangBits = GpuBuffer.USAGE_MAP_READ
            | GpuBuffer.USAGE_MAP_WRITE
            | GpuBuffer.USAGE_HINT_CLIENT_STORAGE
            | GpuBuffer.USAGE_COPY_DST
            | GpuBuffer.USAGE_COPY_SRC
            | GpuBuffer.USAGE_VERTEX
            | GpuBuffer.USAGE_INDEX
            | GpuBuffer.USAGE_UNIFORM
            | GpuBuffer.USAGE_UNIFORM_TEXEL_BUFFER;
        assertEquals(0, Dx11Native.USAGE_CPU_SHADOW & mojangBits);
    }

    @Test
    void arrayBufferKeepsBothGeometryBindingsAndAddsAUniformShadow() {
        int usage = GlEmulation.deviceUsageFor(GlEmulation.GL_ARRAY_BUFFER, 1024, false, 0);

        // GL buffer objects are target-agnostic. A shared quad index buffer
        // can be allocated through GL_ARRAY_BUFFER and then bound as the
        // element array buffer, so storage from either target must carry both
        // D3D11 bind flags.
        assertTrue((usage & GpuBuffer.USAGE_VERTEX) != 0);
        assertTrue((usage & GpuBuffer.USAGE_INDEX) != 0);
        assertTrue((usage & Dx11Native.USAGE_CPU_SHADOW) != 0);
        assertNoExclusiveUniformFlag(usage);
    }

    @Test
    void elementArrayBufferKeepsBothGeometryBindingsAndAddsAUniformShadow() {
        int usage = GlEmulation.deviceUsageFor(GlEmulation.GL_ELEMENT_ARRAY_BUFFER, 1024, false, 0);

        assertTrue((usage & GpuBuffer.USAGE_INDEX) != 0);
        assertTrue((usage & GpuBuffer.USAGE_VERTEX) != 0);
        assertTrue((usage & Dx11Native.USAGE_CPU_SHADOW) != 0);
        assertNoExclusiveUniformFlag(usage);
    }

    @Test
    void everyStorageTargetCanServeAsVertexAndIndexStorage() {
        int[] targets = {
            GlEmulation.GL_ARRAY_BUFFER,
            GlEmulation.GL_ELEMENT_ARRAY_BUFFER,
            0x8F36,  // GL_COPY_READ_BUFFER
            0x8F37,  // GL_COPY_WRITE_BUFFER
            0x88EB,  // GL_PIXEL_PACK_BUFFER
            0x88EC   // GL_PIXEL_UNPACK_BUFFER
        };
        for (int target : targets) {
            int usage = GlEmulation.deviceUsageFor(target, 1024, false, 0);
            assertTrue((usage & GpuBuffer.USAGE_VERTEX) != 0,
                "target 0x" + Integer.toHexString(target) + " must allow vertex binding");
            assertTrue((usage & GpuBuffer.USAGE_INDEX) != 0,
                "target 0x" + Integer.toHexString(target) + " must allow index binding");
        }
    }

    @Test
    void uniformBufferIsServedFromTheCpuShadowOnly() {
        int usage = GlEmulation.deviceUsageFor(GlEmulation.GL_UNIFORM_BUFFER, 1024, false, 0);

        assertEquals(Dx11Native.USAGE_CPU_SHADOW, usage);
        assertNoExclusiveUniformFlag(usage);
    }

    @Test
    void oversizedUniformBufferStillUsesTheShadow() {
        // A D3D11 constant buffer cannot exceed 64 KiB.  The uniform path
        // copies from the shadow into the pipeline's own bounded buffer, so
        // an oversized GL uniform block must not ask for a constant resource.
        int usage = GlEmulation.deviceUsageFor(
            GlEmulation.GL_UNIFORM_BUFFER, 128L * 1024L, false, 0);

        assertEquals(Dx11Native.USAGE_CPU_SHADOW, usage);
    }

    @Test
    void persistentMappedStorageStaysDynamicWithoutACpuShadow() {
        // A 16 MiB immutable store created with GL_MAP_WRITE_BIT is typical
        // for a persistent upload ring. It must be a mappable D3D11 resource
        // (so glMapBufferRange can hand out a persistent CPU pointer) and
        // must not keep a second 16 MiB CPU copy.
        int usage = GlEmulation.deviceUsageFor(
            GlEmulation.GL_ARRAY_BUFFER, 16L * 1024L * 1024L, false,
            GlEmulation.GL_DYNAMIC_DRAW);

        assertTrue((usage & GpuBuffer.USAGE_MAP_WRITE) != 0,
            "persistent storage must be created as a mappable DYNAMIC resource");
        assertFalse((usage & Dx11Native.USAGE_CPU_SHADOW) != 0,
            "a multi-megabyte upload ring must not be duplicated on the CPU");
        assertTrue((usage & GpuBuffer.USAGE_VERTEX) != 0);
        assertTrue((usage & GpuBuffer.USAGE_INDEX) != 0);
    }

    @Test
    void largeVertexArenaDoesNotDuplicateItsStorageOnTheCpu() {
        int usage = GlEmulation.deviceUsageFor(
            GlEmulation.GL_ARRAY_BUFFER, 64L * 1024L + 1L, false, 0);

        assertTrue((usage & GpuBuffer.USAGE_VERTEX) != 0);
        assertFalse((usage & Dx11Native.USAGE_CPU_SHADOW) != 0);
    }

    @Test
    void shadowBoundaryMatchesTheMaximumUniformBlockSize() {
        assertTrue((GlEmulation.deviceUsageFor(
            GlEmulation.GL_ARRAY_BUFFER, 64L * 1024L, false, 0)
            & Dx11Native.USAGE_CPU_SHADOW) != 0);
        assertFalse((GlEmulation.deviceUsageFor(
            GlEmulation.GL_ARRAY_BUFFER, 64L * 1024L + 1L, false, 0)
            & Dx11Native.USAGE_CPU_SHADOW) != 0);
    }

    @Test
    void mapReadIsPreservedForEveryTarget() {
        int[] targets = {
            GlEmulation.GL_ARRAY_BUFFER,
            GlEmulation.GL_ELEMENT_ARRAY_BUFFER,
            GlEmulation.GL_UNIFORM_BUFFER,
            0x8F36  // GL_COPY_READ_BUFFER and other non-vertex targets
        };
        for (int target : targets) {
            int usage = GlEmulation.deviceUsageFor(target, 1024, true, 0);
            assertTrue((usage & GpuBuffer.USAGE_MAP_READ) != 0,
                "mapRead must survive target mapping for 0x" + Integer.toHexString(target));
        }
    }

    @Test
    void storageClassFollowsTheDeclaredWritePattern() {
        // Large static or immutable stores are written once and then only
        // copied from or into.  They stay GPU-resident DEFAULT resources so
        // region copies are legal and no CPU duplicate is kept.
        for (int hint : new int[] {
            GlEmulation.GL_STATIC_DRAW,
            GlEmulation.GL_STATIC_COPY,
            0  // immutable storage (glBufferStorage without a hint)
        }) {
            int usage = GlEmulation.deviceUsageFor(
                GlEmulation.GL_ARRAY_BUFFER, 1L << 20, false, hint);
            assertEquals(0, usage & GpuBuffer.USAGE_MAP_WRITE,
                "hint 0x" + Integer.toHexString(hint) + " must stay GPU-resident");
            assertEquals(0, usage & Dx11Native.USAGE_CPU_SHADOW,
                "large arenas must not be duplicated in CPU memory");
            assertTrue((usage & GpuBuffer.USAGE_COPY_DST) != 0,
                "static storage must accept region copies");
        }

        // Stream and dynamic hints describe stores that are rewritten while
        // earlier draws may still read them, so they keep the map path.
        for (int hint : new int[] {
            GlEmulation.GL_STREAM_DRAW,
            GlEmulation.GL_STREAM_COPY,
            GlEmulation.GL_DYNAMIC_DRAW,
            GlEmulation.GL_DYNAMIC_COPY
        }) {
            int usage = GlEmulation.deviceUsageFor(
                GlEmulation.GL_ARRAY_BUFFER, 1L << 20, false, hint);
            assertTrue((usage & GpuBuffer.USAGE_MAP_WRITE) != 0,
                "hint 0x" + Integer.toHexString(hint) + " must use the map path");
            assertEquals(0, usage & Dx11Native.USAGE_CPU_SHADOW,
                "large arenas must not be duplicated in CPU memory");
        }

        // Small stores stay mappable and shadowed whatever the hint says, so
        // any partial update can restore the bytes outside its range.
        for (int hint : new int[] {
            GlEmulation.GL_STATIC_DRAW,
            GlEmulation.GL_STREAM_DRAW,
            0
        }) {
            int usage = GlEmulation.deviceUsageFor(
                GlEmulation.GL_ARRAY_BUFFER, 1024, false, hint);
            assertTrue((usage & GpuBuffer.USAGE_MAP_WRITE) != 0,
                "small stores must stay mappable");
            assertTrue((usage & Dx11Native.USAGE_CPU_SHADOW) != 0,
                "small stores must keep their CPU shadow");
        }
    }

    @Test
    void noTargetEverRequestsTheExclusiveUniformBinding() {
        int[] targets = {
            GlEmulation.GL_ARRAY_BUFFER,
            GlEmulation.GL_ELEMENT_ARRAY_BUFFER,
            GlEmulation.GL_UNIFORM_BUFFER,
            0x8F36,  // GL_COPY_READ_BUFFER
            0x8F37,  // GL_COPY_WRITE_BUFFER
            0x88EB,  // GL_PIXEL_PACK_BUFFER
            0x88EC   // GL_PIXEL_UNPACK_BUFFER
        };
        long[] sizes = {16L, 1024L, 64L * 1024L, 64L * 1024L + 1L, 1L << 20};
        for (int target : targets) {
            for (long size : sizes) {
                assertNoExclusiveUniformFlag(
                    GlEmulation.deviceUsageFor(target, size, false, 0));
                assertNoExclusiveUniformFlag(
                    GlEmulation.deviceUsageFor(target, size, true, 0));
            }
        }
    }
}
