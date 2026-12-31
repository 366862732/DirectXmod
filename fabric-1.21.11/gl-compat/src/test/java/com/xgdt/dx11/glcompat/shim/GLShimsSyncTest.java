package com.xgdt.dx11.glcompat.shim;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.IntBuffer;
import org.junit.jupiter.api.Test;

/**
 * GL sync object queries.
 *
 * <p>Callers treat a query that does not report exactly one returned value as
 * a fatal error. The sync shim must write that count into the LWJGL length
 * out-parameter instead of leaving the zero-initialised buffer untouched.</p>
 */
class GLShimsSyncTest {
    private static final int GL_SYNC_CONDITION = 0x9111;
    private static final int GL_OBJECT_TYPE = 0x9112;
    private static final int GL_SYNC_STATUS = 0x9114;
    private static final int GL_SYNC_FLAGS = 0x9115;
    private static final int GL_SYNC_FENCE = 0x9116;
    private static final int GL_SYNC_GPU_COMMANDS_COMPLETE = 0x9117;
    private static final int GL_SIGNALED = 0x9119;

    @Test
    void getSyncReportsOneValueAndASignalledStatus() {
        long sync = GLShims.glFenceSync(GL_SYNC_GPU_COMMANDS_COMPLETE, 0);
        try {
            // Mirrors a zero-initialised length buffer: the length starts at zero
            // and the shim must overwrite it with the number of values.
            IntBuffer count = IntBuffer.allocate(1);

            int status = GLShims.glGetSynci(sync, GL_SYNC_STATUS, count);

            assertEquals(1, count.get(0), "GL must report exactly one value");
            assertEquals(GL_SIGNALED, status, "the D3D11 fence must be signalled");
        } finally {
            GLShims.glDeleteSync(sync);
        }
        assertFalse(GLShims.glIsSync(sync), "a deleted fence is no longer valid");
    }

    @Test
    void getSyncivWritesBothTheLengthAndTheValue() {
        long sync = GLShims.glFenceSync(GL_SYNC_GPU_COMMANDS_COMPLETE, 0);
        try {
            IntBuffer length = IntBuffer.allocate(1);
            IntBuffer values = IntBuffer.allocate(1);

            GLShims.glGetSynciv(sync, GL_OBJECT_TYPE, length, values);

            assertEquals(1, length.get(0));
            assertEquals(GL_SYNC_FENCE, values.get(0));
        } finally {
            GLShims.glDeleteSync(sync);
        }
    }

    @Test
    void getSyncReportsTheStaticSyncProperties() {
        long sync = GLShims.glFenceSync(GL_SYNC_GPU_COMMANDS_COMPLETE, 0);
        try {
            IntBuffer count = IntBuffer.allocate(1);

            assertEquals(
                GL_SYNC_GPU_COMMANDS_COMPLETE,
                GLShims.glGetSynci(sync, GL_SYNC_CONDITION, count));
            assertEquals(
                GL_SYNC_FENCE, GLShims.glGetSynci(sync, GL_OBJECT_TYPE, count));
            assertEquals(0, GLShims.glGetSynci(sync, GL_SYNC_FLAGS, count));
            assertEquals(1, count.get(0));
        } finally {
            GLShims.glDeleteSync(sync);
        }
    }

    @Test
    void waitSyncReturnsASuccessCode() {
        long sync = GLShims.glFenceSync(GL_SYNC_GPU_COMMANDS_COMPLETE, 0);
        try {
            int result = GLShims.glClientWaitSync(sync, 0, 1_000_000L);
            assertTrue(result == 0x911A || result == 0x911C,
                "wait must report already-signalled or condition-satisfied");
        } finally {
            GLShims.glDeleteSync(sync);
        }
    }
}
