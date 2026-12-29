package com.xgdt.dx11.glcompat.shim;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;
import org.lwjgl.opengl.GLCapabilities;

/**
 * Mods can call {@code GL.getCapabilities()} from their {@code initRenderer}
 * hook. There is no GL context on the D3D11 path, so
 * the call-site rewrite must still produce a usable capabilities object or the
 * hook that was just made reachable would crash one line later.
 */
class GLCapabilitiesProviderTest {
    @Test
    void syntheticCapabilitiesAreAvailableWithoutAContext() {
        GLCapabilities capabilities = GLShims.getCapabilities();

        assertNotNull(capabilities);
        assertSame(capabilities, GLShims.getCapabilities());
        assertTrue(capabilities.OpenGL33, "the baseline Minecraft GL level must be reported");
        // GL 3.3 entry points are populated (as non-null stubs) so feature
        // probes that compare them against MemoryUtil.NULL see the baseline.
        assertTrue(capabilities.glVertexAttribDivisor != 0L);
        // GL 4.x is not advertised: those pointers stay null and
        // version-gated compute probes take the fallback path.
        assertTrue(capabilities.glDispatchCompute == 0L);
        assertTrue(!capabilities.OpenGL44,
            "OpenGL 4.4 must stay off so the CORE buffer-storage path is not chosen");
    }

    private static boolean realLwjglGlAvailable() {
        try {
            Class.forName("org.lwjgl.opengl.GL");
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    @Test
    void rewrittenCapabilitiesLookupSeedsRealLwjglThreadState() throws Exception {
        assumeTrue(realLwjglGlAvailable(),
            "LWJGL OpenGL natives are not available in this test runtime");
        GLCapabilities capabilities = GLShims.getCapabilities();
        assertSame(capabilities, org.lwjgl.opengl.GL.getCapabilities(),
            "unrewritten LWJGL helpers must see the synthetic capabilities");

        AtomicReference<GLCapabilities> workerCaps = new AtomicReference<>();
        AtomicReference<Throwable> failure = new AtomicReference<>();
        Thread worker = new Thread(() -> {
            try {
                GLCapabilities created = GLShims.createCapabilities();
                workerCaps.set(created);
                assertSame(created, org.lwjgl.opengl.GL.getCapabilities(),
                    "each mod thread must seed its own LWJGL capabilities slot");
            } catch (Throwable t) {
                failure.set(t);
            }
        }, "glcompat-caps-test");
        worker.start();
        worker.join(5000);
        assertFalse(worker.isAlive(), "worker thread must finish within the join timeout");
        if (failure.get() != null) {
            throw new AssertionError("worker capabilities lookup failed", failure.get());
        }
        assertNotNull(workerCaps.get());
    }

    @Test
    void functionProviderIsSyntheticAndNeverNull() {
        org.lwjgl.system.FunctionProvider provider = GLShims.getFunctionProvider();

        assertNotNull(provider);
        assertSame(provider, GLShims.getFunctionProvider());
        // There is no OpenGL driver: manual extension probes must see NULL,
        // not a dangling dummy address or an exception.
        assertTrue(provider.getFunctionAddress("glGenVertexArraysAPPLE") == 0L);
        java.nio.ByteBuffer name = org.lwjgl.system.MemoryUtil.memASCII("glBindVertexArrayAPPLE");
        assertTrue(provider.getFunctionAddress(name) == 0L);
        org.lwjgl.system.MemoryUtil.memFree(name);
    }

    @Test
    void arbBufferStorageIsAdvertisedForPersistentUploadRings() {
        GLCapabilities capabilities = GLShims.getCapabilities();

        // Persistent upload rings probe this extension and otherwise fall
        // back to one glBufferData + glCopyBufferSubData per upload. The typed
        // glBufferStorage/glMapBufferRange shims implement the path it
        // unlocks.
        assertTrue(capabilities.GL_ARB_buffer_storage);
    }
}
