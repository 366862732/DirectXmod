package com.xgdt.dx11.glcompat.backend;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.xgdt.dx11.glcompat.shim.GLShims;
import com.xgdt.dx11.glcompat.state.GLError;
import java.nio.ByteBuffer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Zero-sized GL buffer storage.
 *
 * <p>GL keeps a buffer name when {@code glBufferData} is called with size zero;
 * only the data store is removed. D3D11 has no zero-byte resource, so the
 * compatibility layer must represent that state without asking the backend for
 * an invalid allocation. A temporary upload store can be resized to zero after
 * its copies have been queued, but the rule is part of the GL contract and any
 * mod can use it.</p>
 */
class GlEmulationEmptyBufferTest {
    private GlEmulation emulation;

    @BeforeEach
    void reset() {
        this.emulation = GlEmulation.get();
        this.emulation.resetForTest();
        GLError.clear();
    }

    @Test
    void zeroSizedBufferDataKeepsTheNameButRemovesTheStore() {
        int id = this.emulation.genBuffer();
        this.emulation.bindBuffer(GlEmulation.GL_ARRAY_BUFFER, id);

        GLShims.glBufferData(
            GlEmulation.GL_ARRAY_BUFFER, 0L, GlEmulation.GL_STREAM_DRAW);

        CompatBuffer buffer = this.emulation.buffer(id);
        assertNotNull(buffer);
        assertEquals(0L, buffer.byteSize);
        assertNull(buffer.buffer, "an empty GL buffer has no D3D11 allocation");
        assertTrue(GLShims.glIsBuffer(id), "the GL name must survive");
        assertEquals(GLError.NO_ERROR, GLError.pop());
    }

    @Test
    void zeroSizedBufferDataFromAnEmptyByteBufferIsAlsoEmpty() {
        int id = this.emulation.genBuffer();
        this.emulation.bindBuffer(GlEmulation.GL_ARRAY_BUFFER, id);

        GLShims.glBufferData(
            GlEmulation.GL_ARRAY_BUFFER, ByteBuffer.allocateDirect(0),
            GlEmulation.GL_STATIC_DRAW);

        CompatBuffer buffer = this.emulation.buffer(id);
        assertEquals(0L, buffer.byteSize);
        assertNull(buffer.buffer);
        assertEquals(GLError.NO_ERROR, GLError.pop());
    }

    @Test
    void zeroLengthBufferCopyIsANoOp() {
        CompatBuffer source = this.emulation.buffer(this.emulation.genBuffer());
        CompatBuffer destination = this.emulation.buffer(this.emulation.genBuffer());

        this.emulation.copyBufferSubData(source, destination, 0L, 0L, 0L);

        assertEquals(GLError.NO_ERROR, GLError.pop());
    }

    @Test
    void negativeBufferSizeRaisesInvalidValueWithoutReplacingTheStore() {
        int id = this.emulation.genBuffer();
        this.emulation.bindBuffer(GlEmulation.GL_ARRAY_BUFFER, id);
        CompatBuffer buffer = this.emulation.buffer(id);
        buffer.byteSize = 16L;

        GLShims.glBufferData(
            GlEmulation.GL_ARRAY_BUFFER, -1L, GlEmulation.GL_STREAM_DRAW);

        assertEquals(GLError.INVALID_VALUE, GLError.pop());
        assertEquals(16L, buffer.byteSize);
    }

    @Test
    void emptyBufferSubDataIsANoOp() {
        int id = this.emulation.genBuffer();
        this.emulation.bindBuffer(GlEmulation.GL_ARRAY_BUFFER, id);
        CompatBuffer buffer = this.emulation.buffer(id);

        GLShims.glBufferSubData(
            GlEmulation.GL_ARRAY_BUFFER, 0L, ByteBuffer.allocateDirect(0));

        assertEquals(GLError.NO_ERROR, GLError.pop());
        assertEquals(0L, buffer.byteSize);
    }
}
