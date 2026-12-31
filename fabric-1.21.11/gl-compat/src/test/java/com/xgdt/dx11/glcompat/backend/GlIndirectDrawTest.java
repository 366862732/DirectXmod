package com.xgdt.dx11.glcompat.backend;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import com.xgdt.dx11.glcompat.shim.GLShims;
import com.xgdt.dx11.glcompat.state.GLError;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.IntBuffer;
import java.nio.LongBuffer;
import java.nio.ShortBuffer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.lwjgl.system.MemoryUtil;

/**
 * Indirect/instanced draws, client-memory index staging, element-buffer
 * restoration and the integer/64-bit vertex-attribute query entry points.
 */
class GlIndirectDrawTest {
    private static final int GL_TRIANGLES = 0x0004;
    private static final int GL_UNSIGNED_BYTE = 0x1401;
    private static final int GL_UNSIGNED_SHORT = 0x1403;
    private static final int GL_UNSIGNED_INT = 0x1405;
    private static final int GL_FLOAT = 0x1406;
    private static final int GL_ARRAY_BUFFER = 0x8892;
    private static final int GL_DRAW_INDIRECT_BUFFER = 0x8F3F;
    private static final int GL_DRAW_INDIRECT_BUFFER_BINDING = 0x8F43;

    private static final int GL_VERTEX_ATTRIB_ARRAY_ENABLED = 0x8622;
    private static final int GL_VERTEX_ATTRIB_ARRAY_SIZE = 0x8623;
    private static final int GL_VERTEX_ATTRIB_ARRAY_STRIDE = 0x8624;
    private static final int GL_VERTEX_ATTRIB_ARRAY_TYPE = 0x8625;
    private static final int GL_VERTEX_ATTRIB_ARRAY_NORMALIZED = 0x886A;
    private static final int GL_VERTEX_ATTRIB_ARRAY_INTEGER = 0x88FD;
    private static final int GL_VERTEX_ATTRIB_ARRAY_DIVISOR = 0x88FE;
    private static final int GL_VERTEX_ATTRIB_BINDING = 0x82D4;
    private static final int GL_VERTEX_ATTRIB_RELATIVE_OFFSET = 0x82D5;
    private static final int GL_VERTEX_ATTRIB_ARRAY_BUFFER_BINDING = 0x889F;
    private static final int GL_VERTEX_BINDING_OFFSET = 0x82D7;

    private GlEmulation emulation;

    @BeforeEach
    void setUp() {
        this.emulation = GlEmulation.get();
        this.emulation.resetForTest();
        GLError.clear();
    }

    @AfterEach
    void tearDown() {
        this.emulation.resetForTest();
        GLError.clear();
    }

    @Test
    void drawArraysIndirectClientFormsAndValidation() {
        GLShims.glDrawArraysIndirect(0x9999, directInts(3, 1, 0, 0));
        assertError(GLError.INVALID_ENUM);
        GLShims.nglDrawArraysIndirect(0x9999, 0L);
        assertError(GLError.INVALID_ENUM);

        GLShims.glDrawArraysIndirect(GL_TRIANGLES, 0L);
        assertError(GLError.INVALID_VALUE);
        GLShims.nglDrawArraysIndirect(GL_TRIANGLES, 0L);
        assertError(GLError.INVALID_VALUE);
        GLShims.glDrawArraysIndirect(GL_TRIANGLES, (ByteBuffer) null);
        assertError(GLError.INVALID_VALUE);
        GLShims.glDrawArraysIndirect(GL_TRIANGLES, (IntBuffer) null);
        assertError(GLError.INVALID_VALUE);
        GLShims.glDrawArraysIndirect(GL_TRIANGLES, (int[]) null);
        assertError(GLError.INVALID_VALUE);

        // Zero count or zero instance count skips the draw without an error.
        GLShims.glDrawArraysIndirect(GL_TRIANGLES, directInts(0, 1, 0, 0));
        assertError(GLError.NO_ERROR);
        GLShims.glDrawArraysIndirect(GL_TRIANGLES, directInts(3, 0, 0, 0));
        assertError(GLError.NO_ERROR);

        // A real command reaches beginDraw; without a linked program it is a
        // silent skip. Non-zero baseInstance only warns.
        ByteBuffer command = directInts(3, 2, 4, 5);
        GLShims.glDrawArraysIndirect(GL_TRIANGLES, command.duplicate());
        assertError(GLError.NO_ERROR);
        GLShims.glDrawArraysIndirect(GL_TRIANGLES, command.duplicate());
        assertError(GLError.NO_ERROR);

        GLShims.glDrawArraysIndirect(GL_TRIANGLES, IntBuffer.wrap(new int[] {0, 1, 0, 0}));
        assertError(GLError.NO_ERROR);
        GLShims.glDrawArraysIndirect(GL_TRIANGLES, new int[] {0, 1, 0, 0});
        assertError(GLError.NO_ERROR);
        GLShims.nglDrawArraysIndirect(GL_TRIANGLES, MemoryUtil.memAddress(command));
        assertError(GLError.NO_ERROR);
    }

    @Test
    void indirectBufferBindingAndOffsetSemantics() {
        CompatBuffer indirect = GlTestSupport.seedBuffer(this.emulation, 32);
        writeInts(indirect, 0, 0, 1, 0, 0);
        GLShims.glBindBuffer(GL_DRAW_INDIRECT_BUFFER, indirect.id);
        assertEquals(indirect.id, GLShims.glGetIntegeri(GL_DRAW_INDIRECT_BUFFER_BINDING, 0));

        GLShims.glDrawArraysIndirect(GL_TRIANGLES, 0L);
        assertError(GLError.NO_ERROR);
        GLShims.nglDrawArraysIndirect(GL_TRIANGLES, 0L);
        assertError(GLError.NO_ERROR);

        // A real command at offset 0 and a zero command at offset 16.
        writeInts(indirect, 0, 3, 1, 0, 7);
        writeInts(indirect, 16, 0, 1, 0, 0);
        GLShims.glDrawArraysIndirect(GL_TRIANGLES, 0L);
        assertError(GLError.NO_ERROR);
        GLShims.glDrawArraysIndirect(GL_TRIANGLES, 16L);
        assertError(GLError.NO_ERROR);

        GLShims.glDrawArraysIndirect(GL_TRIANGLES, 17L);
        assertError(GLError.INVALID_VALUE);
        GLShims.glDrawArraysIndirect(GL_TRIANGLES, -1L);
        assertError(GLError.INVALID_VALUE);

        // While a buffer is bound, a raw pointer argument is an offset.
        ByteBuffer client = directInts(0, 1, 0, 0);
        GLShims.glDrawArraysIndirect(GL_TRIANGLES, MemoryUtil.memAddress(client));
        assertError(GLError.INVALID_VALUE);

        // Typed client shims detach the bound indirect buffer and restore it.
        GLShims.glDrawArraysIndirect(GL_TRIANGLES, client.duplicate());
        assertError(GLError.NO_ERROR);
        assertEquals(indirect.id, this.emulation.boundBuffer(GL_DRAW_INDIRECT_BUFFER).id);

        // A backed buffer with no shadow cannot be read: warn and skip.
        indirect.mirror = null;
        GLShims.glDrawArraysIndirect(GL_TRIANGLES, 0L);
        assertError(GLError.NO_ERROR);

        // An unbacked indirect buffer fails even when a mirror exists.
        CompatBuffer unbacked = this.emulation.buffer(this.emulation.genBuffer());
        unbacked.byteSize = 32;
        unbacked.allocateMirror(32);
        GLShims.glBindBuffer(GL_DRAW_INDIRECT_BUFFER, unbacked.id);
        GLShims.glDrawArraysIndirect(GL_TRIANGLES, 0L);
        assertError(GLError.INVALID_OPERATION);

        GLShims.glBindBuffer(GL_DRAW_INDIRECT_BUFFER, 0);
        GLShims.glDrawArraysIndirect(GL_TRIANGLES, MemoryUtil.memAddress(client));
        assertError(GLError.NO_ERROR);
    }

    @Test
    void multiDrawArraysIndirectValidationAndStrides() {
        int[] twoCommands = {0, 1, 0, 0, 0, 1, 0, 0};
        ByteBuffer two = directInts(twoCommands);

        GLShims.glMultiDrawArraysIndirect(0x9999, two.duplicate(), 2, 0);
        assertError(GLError.INVALID_ENUM);
        GLShims.nglMultiDrawArraysIndirect(0x9999, 0L, 2, 0);
        assertError(GLError.INVALID_ENUM);
        GLShims.glMultiDrawArraysIndirect(GL_TRIANGLES, two.duplicate(), -1, 0);
        assertError(GLError.INVALID_VALUE);
        GLShims.glMultiDrawArraysIndirect(GL_TRIANGLES, two.duplicate(), 2, -1);
        assertError(GLError.INVALID_VALUE);
        GLShims.glMultiDrawArraysIndirect(GL_TRIANGLES, 0L, 0, 0);
        assertError(GLError.NO_ERROR);
        GLShims.glMultiDrawArraysIndirect(GL_TRIANGLES, (ByteBuffer) null, 1, 0);
        assertError(GLError.INVALID_VALUE);

        GLShims.glMultiDrawArraysIndirect(GL_TRIANGLES, two.duplicate(), 2, 0);
        assertError(GLError.NO_ERROR);
        GLShims.glMultiDrawArraysIndirect(GL_TRIANGLES, two.duplicate(), 2, 16);
        assertError(GLError.NO_ERROR);

        // Explicit stride: second command begins at byte 24.
        ByteBuffer strided = directZero(40);
        strided.putInt(4, 1);
        strided.putInt(28, 1);
        GLShims.glMultiDrawArraysIndirect(GL_TRIANGLES, strided, 2, 24);
        assertError(GLError.NO_ERROR);

        GLShims.glMultiDrawArraysIndirect(
            GL_TRIANGLES, IntBuffer.wrap(twoCommands), 2, 0);
        assertError(GLError.NO_ERROR);
        GLShims.glMultiDrawArraysIndirect(GL_TRIANGLES, twoCommands, 2, 0);
        assertError(GLError.NO_ERROR);

        CompatBuffer indirect = GlTestSupport.seedBuffer(this.emulation, 32);
        writeInts(indirect, 0, 0, 1, 0, 0);
        writeInts(indirect, 16, 0, 1, 0, 0);
        GLShims.glBindBuffer(GL_DRAW_INDIRECT_BUFFER, indirect.id);
        GLShims.glMultiDrawArraysIndirect(GL_TRIANGLES, 0L, 2, 0);
        assertError(GLError.NO_ERROR);
        GLShims.glMultiDrawArraysIndirect(GL_TRIANGLES, 0L, 3, 16);
        assertError(GLError.INVALID_VALUE);
        GLShims.glMultiDrawArraysIndirect(GL_TRIANGLES, 16L, 2, 0);
        assertError(GLError.INVALID_VALUE);
        GLShims.glMultiDrawArraysIndirect(GL_TRIANGLES, 0L, 2, Integer.MAX_VALUE);
        assertError(GLError.INVALID_VALUE);

        GLShims.glBindBuffer(GL_DRAW_INDIRECT_BUFFER, 0);
    }

    @Test
    void drawElementsIndirectParsesCommandsAndValidates() {
        int[] command = {3, 1, 0, 0, 0};

        GLShims.glDrawElementsIndirect(0x9999, GL_UNSIGNED_SHORT, directInts(command));
        assertError(GLError.INVALID_ENUM);
        GLShims.glDrawElementsIndirect(GL_TRIANGLES, GL_FLOAT, directInts(command));
        assertError(GLError.INVALID_ENUM);
        GLShims.glDrawElementsIndirect(GL_TRIANGLES, GL_UNSIGNED_SHORT, 0L);
        assertError(GLError.INVALID_VALUE);
        GLShims.nglDrawElementsIndirect(GL_TRIANGLES, GL_UNSIGNED_SHORT, 0L);
        assertError(GLError.INVALID_VALUE);
        GLShims.glDrawElementsIndirect(GL_TRIANGLES, GL_UNSIGNED_SHORT, (ByteBuffer) null);
        assertError(GLError.INVALID_VALUE);
        GLShims.glDrawElementsIndirect(GL_TRIANGLES, GL_UNSIGNED_SHORT, (IntBuffer) null);
        assertError(GLError.INVALID_VALUE);
        GLShims.glDrawElementsIndirect(GL_TRIANGLES, GL_UNSIGNED_SHORT, (int[]) null);
        assertError(GLError.INVALID_VALUE);

        GLShims.glDrawElementsIndirect(
            GL_TRIANGLES, GL_UNSIGNED_SHORT, directInts(0, 1, 0, 0, 0));
        assertError(GLError.NO_ERROR);
        GLShims.glDrawElementsIndirect(
            GL_TRIANGLES, GL_UNSIGNED_SHORT, directInts(3, 0, 0, 0, 0));
        assertError(GLError.NO_ERROR);

        // Parsed non-zero commands reach the indexed-draw checks.
        GLShims.glDrawElementsIndirect(
            GL_TRIANGLES, GL_UNSIGNED_BYTE, directInts(command));
        assertError(GLError.INVALID_OPERATION);
        GLShims.glDrawElementsIndirect(
            GL_TRIANGLES, GL_UNSIGNED_SHORT, directInts(command));
        assertError(GLError.INVALID_OPERATION);

        CompatBuffer index = GlTestSupport.seedBuffer(this.emulation, 64);
        this.emulation.recordIndexBuffer(this.emulation.currentVertexArray, index.id);
        GLShims.glDrawElementsIndirect(
            GL_TRIANGLES, GL_UNSIGNED_SHORT, directInts(command));
        assertError(GLError.NO_ERROR);
        GLShims.glDrawElementsIndirect(
            GL_TRIANGLES, GL_UNSIGNED_INT, directInts(command));
        assertError(GLError.NO_ERROR);

        GLShims.glDrawElementsIndirect(
            GL_TRIANGLES, GL_UNSIGNED_SHORT, directInts(command).duplicate());
        assertError(GLError.NO_ERROR);
        GLShims.glDrawElementsIndirect(
            GL_TRIANGLES, GL_UNSIGNED_SHORT, IntBuffer.wrap(command));
        assertError(GLError.NO_ERROR);
        GLShims.glDrawElementsIndirect(GL_TRIANGLES, GL_UNSIGNED_SHORT, command);
        assertError(GLError.NO_ERROR);

        // Non-zero baseInstance warns but still draws.
        GLShims.glDrawElementsIndirect(
            GL_TRIANGLES, GL_UNSIGNED_SHORT, directInts(3, 1, 0, 0, 9));
        assertError(GLError.NO_ERROR);

        CompatBuffer indirect = GlTestSupport.seedBuffer(this.emulation, 64);
        writeInts(indirect, 0, 0, 1, 0, 0, 0);
        writeInts(indirect, 24, 3, 1, 2, 0, 0);
        GLShims.glBindBuffer(GL_DRAW_INDIRECT_BUFFER, indirect.id);
        GLShims.glDrawElementsIndirect(GL_TRIANGLES, GL_UNSIGNED_SHORT, 24L);
        assertError(GLError.NO_ERROR);
        GLShims.glDrawElementsIndirect(GL_TRIANGLES, GL_UNSIGNED_SHORT, 45L);
        assertError(GLError.INVALID_VALUE);

        // With no element buffer bound, a zero-count command still skips and
        // a non-zero command reports the missing index buffer.
        this.emulation.recordIndexBuffer(this.emulation.currentVertexArray, 0);
        GLShims.glDrawElementsIndirect(GL_TRIANGLES, GL_UNSIGNED_SHORT, 0L);
        assertError(GLError.NO_ERROR);
        GLShims.glDrawElementsIndirect(GL_TRIANGLES, GL_UNSIGNED_SHORT, 24L);
        assertError(GLError.INVALID_OPERATION);

        GLShims.glBindBuffer(GL_DRAW_INDIRECT_BUFFER, 0);
    }

    @Test
    void multiDrawElementsIndirectClientAndBoundBuffer() {
        int[] twoCommands = {0, 1, 0, 0, 0, 0, 1, 0, 0, 0};

        GLShims.glMultiDrawElementsIndirect(
            0x9999, GL_UNSIGNED_SHORT, directInts(twoCommands), 2, 0);
        assertError(GLError.INVALID_ENUM);
        GLShims.glMultiDrawElementsIndirect(
            GL_TRIANGLES, GL_FLOAT, directInts(twoCommands), 2, 0);
        assertError(GLError.INVALID_ENUM);
        GLShims.glMultiDrawElementsIndirect(
            GL_TRIANGLES, GL_UNSIGNED_SHORT, directInts(twoCommands), -1, 0);
        assertError(GLError.INVALID_VALUE);
        GLShims.glMultiDrawElementsIndirect(
            GL_TRIANGLES, GL_UNSIGNED_SHORT, directInts(twoCommands), 2, -1);
        assertError(GLError.INVALID_VALUE);
        GLShims.glMultiDrawElementsIndirect(
            GL_TRIANGLES, GL_UNSIGNED_SHORT, 0L, 0, 0);
        assertError(GLError.NO_ERROR);
        GLShims.glMultiDrawElementsIndirect(
            GL_TRIANGLES, GL_UNSIGNED_SHORT, (ByteBuffer) null, 1, 0);
        assertError(GLError.INVALID_VALUE);

        GLShims.glMultiDrawElementsIndirect(
            GL_TRIANGLES, GL_UNSIGNED_SHORT, directInts(twoCommands), 2, 0);
        assertError(GLError.NO_ERROR);
        GLShims.glMultiDrawElementsIndirect(
            GL_TRIANGLES, GL_UNSIGNED_SHORT, directInts(twoCommands), 2, 20);
        assertError(GLError.NO_ERROR);

        ByteBuffer strided = directZero(48);
        strided.putInt(4, 1);
        strided.putInt(32, 1);
        GLShims.glMultiDrawElementsIndirect(
            GL_TRIANGLES, GL_UNSIGNED_SHORT, strided, 2, 28);
        assertError(GLError.NO_ERROR);

        GLShims.glMultiDrawElementsIndirect(
            GL_TRIANGLES, GL_UNSIGNED_SHORT, IntBuffer.wrap(twoCommands), 2, 0);
        assertError(GLError.NO_ERROR);
        GLShims.glMultiDrawElementsIndirect(
            GL_TRIANGLES, GL_UNSIGNED_SHORT, twoCommands, 2, 0);
        assertError(GLError.NO_ERROR);

        CompatBuffer indirect = GlTestSupport.seedBuffer(this.emulation, 40);
        writeInts(indirect, 0, 0, 1, 0, 0, 0);
        writeInts(indirect, 20, 0, 1, 0, 0, 0);
        GLShims.glBindBuffer(GL_DRAW_INDIRECT_BUFFER, indirect.id);
        GLShims.glMultiDrawElementsIndirect(
            GL_TRIANGLES, GL_UNSIGNED_SHORT, 0L, 2, 0);
        assertError(GLError.NO_ERROR);
        GLShims.glMultiDrawElementsIndirect(
            GL_TRIANGLES, GL_UNSIGNED_SHORT, 4L, 2, 0);
        assertError(GLError.INVALID_VALUE);
        GLShims.glMultiDrawElementsIndirect(
            GL_TRIANGLES, GL_UNSIGNED_SHORT, 0L, 2, 21);
        assertError(GLError.INVALID_VALUE);

        // A non-zero command with no index buffer proves the command was read.
        writeInts(indirect, 0, 3, 1, 0, 0, 0);
        GLShims.glMultiDrawElementsIndirect(
            GL_TRIANGLES, GL_UNSIGNED_SHORT, 0L, 1, 0);
        assertError(GLError.INVALID_OPERATION);

        CompatBuffer index = GlTestSupport.seedBuffer(this.emulation, 64);
        this.emulation.recordIndexBuffer(this.emulation.currentVertexArray, index.id);
        GLShims.glMultiDrawElementsIndirect(
            GL_TRIANGLES, GL_UNSIGNED_SHORT, 0L, 1, 0);
        assertError(GLError.NO_ERROR);

        // Typed client forms detach the bound buffer and restore it; raw long
        // forms keep treating the argument as an offset.
        GLShims.glMultiDrawElementsIndirect(
            GL_TRIANGLES, GL_UNSIGNED_SHORT, directInts(twoCommands), 2, 0);
        assertError(GLError.NO_ERROR);
        assertEquals(indirect.id, this.emulation.boundBuffer(GL_DRAW_INDIRECT_BUFFER).id);
        GLShims.nglMultiDrawElementsIndirect(
            GL_TRIANGLES, GL_UNSIGNED_SHORT,
            MemoryUtil.memAddress(directInts(twoCommands)), 2, 0);
        assertError(GLError.INVALID_VALUE);
        GLShims.glBindBuffer(GL_DRAW_INDIRECT_BUFFER, 0);
    }

    @Test
    void clientIndirectShimsDetachAndRestoreBoundBuffer() {
        // A 16-byte bound buffer makes any non-detached pointer argument fail
        // the offset bounds check, proving that client shims detach it.
        CompatBuffer indirect = GlTestSupport.seedBuffer(this.emulation, 16);
        writeInts(indirect, 0, 0, 1, 0, 0);
        GLShims.glBindBuffer(GL_DRAW_INDIRECT_BUFFER, indirect.id);

        ByteBuffer arraysCommand = directInts(0, 1, 0, 0);
        GLShims.glDrawArraysIndirect(GL_TRIANGLES, arraysCommand);
        assertError(GLError.NO_ERROR);
        assertEquals(indirect.id, this.emulation.boundBuffer(GL_DRAW_INDIRECT_BUFFER).id);
        GLShims.glDrawArraysIndirect(GL_TRIANGLES, IntBuffer.wrap(new int[] {0, 1, 0, 0}));
        assertError(GLError.NO_ERROR);
        GLShims.glDrawArraysIndirect(GL_TRIANGLES, new int[] {0, 1, 0, 0});
        assertError(GLError.NO_ERROR);
        assertEquals(indirect.id, this.emulation.boundBuffer(GL_DRAW_INDIRECT_BUFFER).id);

        GLShims.glDrawElementsIndirect(
            GL_TRIANGLES, GL_UNSIGNED_SHORT, directInts(0, 1, 0, 0, 0));
        assertError(GLError.NO_ERROR);
        GLShims.glDrawElementsIndirect(
            GL_TRIANGLES, GL_UNSIGNED_SHORT, IntBuffer.wrap(new int[] {0, 1, 0, 0, 0}));
        assertError(GLError.NO_ERROR);
        GLShims.glDrawElementsIndirect(
            GL_TRIANGLES, GL_UNSIGNED_SHORT, new int[] {0, 1, 0, 0, 0});
        assertError(GLError.NO_ERROR);
        assertEquals(indirect.id, this.emulation.boundBuffer(GL_DRAW_INDIRECT_BUFFER).id);

        GLShims.glMultiDrawArraysIndirect(
            GL_TRIANGLES, directInts(0, 1, 0, 0), 1, 0);
        assertError(GLError.NO_ERROR);
        GLShims.glMultiDrawArraysIndirect(
            GL_TRIANGLES, IntBuffer.wrap(new int[] {0, 1, 0, 0}), 1, 0);
        assertError(GLError.NO_ERROR);
        GLShims.glMultiDrawArraysIndirect(
            GL_TRIANGLES, new int[] {0, 1, 0, 0}, 1, 0);
        assertError(GLError.NO_ERROR);
        assertEquals(indirect.id, this.emulation.boundBuffer(GL_DRAW_INDIRECT_BUFFER).id);

        GLShims.glMultiDrawElementsIndirect(
            GL_TRIANGLES, GL_UNSIGNED_SHORT, directInts(0, 1, 0, 0, 0), 1, 0);
        assertError(GLError.NO_ERROR);
        GLShims.glMultiDrawElementsIndirect(
            GL_TRIANGLES, GL_UNSIGNED_SHORT, IntBuffer.wrap(new int[] {0, 1, 0, 0, 0}), 1, 0);
        assertError(GLError.NO_ERROR);
        GLShims.glMultiDrawElementsIndirect(
            GL_TRIANGLES, GL_UNSIGNED_SHORT, new int[] {0, 1, 0, 0, 0}, 1, 0);
        assertError(GLError.NO_ERROR);
        assertEquals(indirect.id, this.emulation.boundBuffer(GL_DRAW_INDIRECT_BUFFER).id);

        // Raw long forms do not detach; the pointer is treated as an offset.
        GLShims.glDrawArraysIndirect(GL_TRIANGLES, MemoryUtil.memAddress(arraysCommand));
        assertError(GLError.INVALID_VALUE);
        GLShims.nglDrawArraysIndirect(GL_TRIANGLES, MemoryUtil.memAddress(arraysCommand));
        assertError(GLError.INVALID_VALUE);
        assertEquals(indirect.id, this.emulation.boundBuffer(GL_DRAW_INDIRECT_BUFFER).id);

        // Binding is restored even when the draw raises an error.
        GLShims.glDrawArraysIndirect(0x9999, arraysCommand);
        assertError(GLError.INVALID_ENUM);
        assertEquals(indirect.id, this.emulation.boundBuffer(GL_DRAW_INDIRECT_BUFFER).id);

        GLShims.glBindBuffer(GL_DRAW_INDIRECT_BUFFER, 0);
    }

    @Test
    void indexedDrawValidationAndBaseVertexForms() {
        CompatBuffer index = GlTestSupport.seedBuffer(this.emulation, 64);
        CompatVertexArray vao = this.emulation.currentVertexArray;

        GLShims.glDrawArraysInstanced(0x9999, 0, 3, 1);
        assertError(GLError.INVALID_ENUM);
        GLShims.glDrawArraysInstanced(GL_TRIANGLES, 0, -1, 1);
        assertError(GLError.INVALID_VALUE);
        GLShims.glDrawArraysInstanced(GL_TRIANGLES, 0, 3, -1);
        assertError(GLError.INVALID_VALUE);
        GLShims.glDrawArraysInstanced(GL_TRIANGLES, 0, 0, 1);
        assertError(GLError.NO_ERROR);
        GLShims.glDrawArraysInstanced(GL_TRIANGLES, 0, 3, 2);
        assertError(GLError.NO_ERROR);

        this.emulation.drawElementsCore(0x9999, 3, GL_UNSIGNED_SHORT, 0, 0, 1);
        assertError(GLError.INVALID_ENUM);
        this.emulation.drawElementsCore(GL_TRIANGLES, 3, GL_FLOAT, 0, 0, 1);
        assertError(GLError.INVALID_ENUM);
        this.emulation.drawElementsCore(GL_TRIANGLES, -1, GL_UNSIGNED_SHORT, 0, 0, 1);
        assertError(GLError.INVALID_VALUE);
        this.emulation.drawElementsCore(GL_TRIANGLES, 3, GL_UNSIGNED_SHORT, 0, 0, -1);
        assertError(GLError.INVALID_VALUE);
        this.emulation.drawElementsCore(GL_TRIANGLES, 0, GL_UNSIGNED_SHORT, 0, 0, 1);
        assertError(GLError.NO_ERROR);
        this.emulation.drawElementsCore(GL_TRIANGLES, 3, GL_UNSIGNED_BYTE, 0, 0, 1);
        assertError(GLError.INVALID_OPERATION);
        this.emulation.drawElementsCore(GL_TRIANGLES, 3, GL_UNSIGNED_SHORT, 0, 0, 1);
        assertError(GLError.INVALID_OPERATION);

        this.emulation.recordIndexBuffer(vao, index.id);
        this.emulation.drawElementsCore(GL_TRIANGLES, 3, GL_UNSIGNED_SHORT, 0, 0, 1);
        assertError(GLError.NO_ERROR);
        this.emulation.drawElementsCore(GL_TRIANGLES, 3, GL_UNSIGNED_INT, 0, 0, 1);
        assertError(GLError.NO_ERROR);

        // Negative byte offsets fail before mode/type validation; positive
        // non-multiples truncate to an index.
        this.emulation.drawElements(GL_TRIANGLES, 3, GL_UNSIGNED_SHORT, -1L, 0, 1);
        assertError(GLError.INVALID_VALUE);
        this.emulation.drawElements(0x9999, 3, GL_UNSIGNED_SHORT, -2L, 0, 1);
        assertError(GLError.INVALID_VALUE);
        this.emulation.drawElements(GL_TRIANGLES, 3, GL_UNSIGNED_SHORT, 5L, 0, 1);
        assertError(GLError.NO_ERROR);
        this.emulation.drawElements(GL_TRIANGLES, 3, GL_UNSIGNED_INT, 7L, 0, 1);
        assertError(GLError.NO_ERROR);
        this.emulation.drawElements(0x9999, 3, GL_UNSIGNED_SHORT, 0L, 0, 1);
        assertError(GLError.INVALID_ENUM);
        this.emulation.drawElements(GL_TRIANGLES, 3, GL_FLOAT, 0L, 0, 1);
        assertError(GLError.INVALID_ENUM);

        GLShims.nglDrawElementsBaseVertex(GL_TRIANGLES, 3, GL_UNSIGNED_SHORT, 0L, 2);
        assertError(GLError.NO_ERROR);
        GLShims.glDrawElementsBaseVertex(GL_TRIANGLES, 3, GL_UNSIGNED_SHORT, 0L, 2);
        assertError(GLError.NO_ERROR);
        GLShims.glDrawElementsInstancedBaseVertex(
            GL_TRIANGLES, 3, GL_UNSIGNED_SHORT, 0L, 2, 4);
        assertError(GLError.NO_ERROR);
        GLShims.glDrawElementsInstanced(
            GL_TRIANGLES, 3, GL_UNSIGNED_SHORT, 0L, 4);
        assertError(GLError.NO_ERROR);

        // Null typed buffers derive a zero count and skip without error.
        GLShims.glDrawElementsBaseVertex(
            GL_TRIANGLES, GL_UNSIGNED_SHORT, (ByteBuffer) null, 2);
        assertError(GLError.NO_ERROR);
        GLShims.glDrawElementsInstanced(
            GL_TRIANGLES, GL_UNSIGNED_SHORT, (ByteBuffer) null, 4);
        assertError(GLError.NO_ERROR);
        GLShims.glDrawElementsInstancedBaseVertex(
            GL_TRIANGLES, GL_UNSIGNED_SHORT, (ByteBuffer) null, 2, 4);
        assertError(GLError.NO_ERROR);

        // Typed client forms stage indices and restore the prior element buffer.
        GLShims.glDrawElementsBaseVertex(
            GL_TRIANGLES, GL_UNSIGNED_SHORT, directShorts((short) 0, (short) 1), 2);
        assertError(GLError.NO_ERROR);
        assertEquals(Integer.valueOf(index.id), vao.elementBuffer);
        GLShims.glDrawElementsInstanced(
            GL_TRIANGLES, GL_UNSIGNED_SHORT, directShorts((short) 0, (short) 1), 4);
        assertError(GLError.NO_ERROR);
        assertEquals(Integer.valueOf(index.id), vao.elementBuffer);
        GLShims.glDrawElementsInstancedBaseVertex(
            GL_TRIANGLES, GL_UNSIGNED_SHORT, directShorts((short) 0, (short) 1), 2, 4);
        assertError(GLError.NO_ERROR);
        assertEquals(Integer.valueOf(index.id), vao.elementBuffer);
    }

    @Test
    void clientIndexDrawsStageAndRestoreElementBuffer() {
        CompatVertexArray vao = this.emulation.currentVertexArray;

        GLShims.glDrawElements(GL_TRIANGLES, 2, GL_UNSIGNED_SHORT, (ByteBuffer) null);
        assertError(GLError.INVALID_VALUE);
        this.emulation.drawElementsClient(
            GL_TRIANGLES, 2, GL_UNSIGNED_SHORT, null, 0, 1);
        assertError(GLError.INVALID_VALUE);
        this.emulation.drawElementsClient(
            0x9999, 2, GL_UNSIGNED_SHORT, directShorts((short) 0, (short) 1), 0, 1);
        assertError(GLError.INVALID_ENUM);
        this.emulation.drawElementsClient(
            GL_TRIANGLES, 2, GL_FLOAT, directShorts((short) 0, (short) 1), 0, 1);
        assertError(GLError.INVALID_ENUM);
        this.emulation.drawElementsClient(
            GL_TRIANGLES, -1, GL_UNSIGNED_SHORT, directShorts((short) 0, (short) 1), 0, 1);
        assertError(GLError.INVALID_VALUE);
        this.emulation.drawElementsClient(
            GL_TRIANGLES, 2, GL_UNSIGNED_SHORT, directShorts((short) 0, (short) 1), 0, -1);
        assertError(GLError.INVALID_VALUE);
        this.emulation.drawElementsClient(
            GL_TRIANGLES, 0, GL_UNSIGNED_SHORT, null, 0, 1);
        assertError(GLError.NO_ERROR);
        this.emulation.drawElementsClient(
            GL_TRIANGLES, 2, GL_UNSIGNED_SHORT, ByteBuffer.allocateDirect(2), 0, 1);
        assertError(GLError.INVALID_OPERATION);

        // No prior element buffer: staging must restore null.
        assertNull(vao.elementBuffer);
        GLShims.glDrawElements(GL_TRIANGLES, directBytes(1, 2, 3));
        assertError(GLError.NO_ERROR);
        assertNull(vao.elementBuffer);
        GLShims.glDrawElements(GL_TRIANGLES, (ByteBuffer) null);
        assertError(GLError.NO_ERROR);
        GLShims.glDrawElements(
            GL_TRIANGLES, 2, GL_UNSIGNED_SHORT, directShorts((short) 0, (short) 1));
        assertError(GLError.NO_ERROR);
        assertNull(vao.elementBuffer);
        GLShims.glDrawElements(GL_TRIANGLES, ShortBuffer.wrap(new short[] {0, 1}));
        assertError(GLError.NO_ERROR);
        assertNull(vao.elementBuffer);
        GLShims.glDrawElements(GL_TRIANGLES, IntBuffer.wrap(new int[] {0, 1, 2}));
        assertError(GLError.NO_ERROR);
        assertNull(vao.elementBuffer);
        GLShims.glDrawElements(GL_TRIANGLES, (ShortBuffer) null);
        assertError(GLError.NO_ERROR);
        GLShims.glDrawElements(GL_TRIANGLES, (IntBuffer) null);
        assertError(GLError.NO_ERROR);

        GLShims.glDrawElementsInstanced(
            GL_TRIANGLES, GL_UNSIGNED_SHORT, directShorts((short) 0, (short) 1), -1);
        assertError(GLError.INVALID_VALUE);

        CompatBuffer previous = GlTestSupport.seedBuffer(this.emulation, 32);
        this.emulation.recordIndexBuffer(vao, previous.id);
        GLShims.glDrawElements(GL_TRIANGLES, directBytes(1, 2, 3));
        assertError(GLError.NO_ERROR);
        assertEquals(Integer.valueOf(previous.id), vao.elementBuffer);
        GLShims.glDrawElementsInstanced(
            GL_TRIANGLES, GL_UNSIGNED_SHORT, directShorts((short) 0, (short) 1), 3);
        assertError(GLError.NO_ERROR);
        assertEquals(Integer.valueOf(previous.id), vao.elementBuffer);
        GLShims.glDrawElementsInstanced(
            GL_TRIANGLES, ShortBuffer.wrap(new short[] {0, 1}), 3);
        assertError(GLError.NO_ERROR);
        assertEquals(Integer.valueOf(previous.id), vao.elementBuffer);
        GLShims.glDrawElementsInstanced(
            GL_TRIANGLES, IntBuffer.wrap(new int[] {0, 1}), 3);
        assertError(GLError.NO_ERROR);
        assertEquals(Integer.valueOf(previous.id), vao.elementBuffer);
        GLShims.glDrawElementsInstanced(GL_TRIANGLES, directBytes(1, 2, 3), 3);
        assertError(GLError.NO_ERROR);
        assertEquals(Integer.valueOf(previous.id), vao.elementBuffer);
    }

    @Test
    void vertexAttribQueryEntryPoints() {
        CompatVertexArray vao = this.emulation.currentVertexArray;
        CompatBuffer buffer = GlTestSupport.seedBuffer(this.emulation, 128);
        GLShims.glBindBuffer(GL_ARRAY_BUFFER, buffer.id);
        GLShims.glVertexAttribPointer(0, 3, GL_FLOAT, false, 12, 4L);
        GLShims.glEnableVertexAttribArray(0);
        GLShims.glVertexAttribDivisorARB(0, 2);
        GLShims.glVertexAttribIPointer(1, 4, GL_UNSIGNED_INT, 0, 8L);

        assertEquals(1, GLShims.glGetVertexAttribi(0, GL_VERTEX_ATTRIB_ARRAY_ENABLED));
        assertEquals(3, GLShims.glGetVertexAttribi(0, GL_VERTEX_ATTRIB_ARRAY_SIZE));
        assertEquals(12, GLShims.glGetVertexAttribi(0, GL_VERTEX_ATTRIB_ARRAY_STRIDE));
        assertEquals(GL_FLOAT, GLShims.glGetVertexAttribi(0, GL_VERTEX_ATTRIB_ARRAY_TYPE));
        assertEquals(0, GLShims.glGetVertexAttribi(0, GL_VERTEX_ATTRIB_ARRAY_NORMALIZED));
        assertEquals(0, GLShims.glGetVertexAttribi(0, GL_VERTEX_ATTRIB_ARRAY_INTEGER));
        assertEquals(2, GLShims.glGetVertexAttribi(0, GL_VERTEX_ATTRIB_ARRAY_DIVISOR));
        assertEquals(0, GLShims.glGetVertexAttribi(0, GL_VERTEX_ATTRIB_BINDING));
        assertEquals(0, GLShims.glGetVertexAttribi(0, GL_VERTEX_ATTRIB_RELATIVE_OFFSET));
        assertEquals(buffer.id,
            GLShims.glGetVertexAttribi(0, GL_VERTEX_ATTRIB_ARRAY_BUFFER_BINDING));
        assertEquals(1, GLShims.glGetVertexAttribi(1, GL_VERTEX_ATTRIB_ARRAY_INTEGER));
        assertEquals(4, GLShims.glGetVertexAttribi(1, GL_VERTEX_ATTRIB_ARRAY_SIZE));

        IntBuffer out = IntBuffer.allocate(1);
        out.put(0, -1);
        GLShims.glGetVertexAttribIiv(0, GL_VERTEX_ATTRIB_ARRAY_SIZE, out);
        assertEquals(3, out.get(0));
        assertEquals(0, out.position());
        int[] array = new int[] {-1};
        GLShims.glGetVertexAttribIiv(0, GL_VERTEX_ATTRIB_ARRAY_DIVISOR, array);
        assertEquals(2, array[0]);
        GLShims.glGetVertexAttribIuiv(0, GL_VERTEX_ATTRIB_ARRAY_TYPE, out);
        assertEquals(GL_FLOAT, out.get(0));
        GLShims.glGetVertexAttribIuiv(0, GL_VERTEX_ATTRIB_ARRAY_ENABLED, array);
        assertEquals(1, array[0]);
        GLShims.glGetVertexAttribiv(0, GL_VERTEX_ATTRIB_ARRAY_STRIDE, out);
        assertEquals(12, out.get(0));

        // 64-bit relative offset and binding offset queries keep the full value.
        vao.offset[0] = 5_000_000_000L;
        assertEquals(Integer.MAX_VALUE,
            GLShims.glGetVertexAttribi(0, GL_VERTEX_ATTRIB_RELATIVE_OFFSET));
        assertEquals(5_000_000_000L,
            GLShims.glGetVertexAttribLi64(0, GL_VERTEX_ATTRIB_RELATIVE_OFFSET));
        assertEquals(5_000_000_000L,
            GLShims.glGetVertexAttribLui64(0, GL_VERTEX_ATTRIB_RELATIVE_OFFSET));
        LongBuffer longOut = LongBuffer.allocate(1);
        longOut.put(0, -1L);
        GLShims.glGetVertexAttribLi64v(0, GL_VERTEX_ATTRIB_RELATIVE_OFFSET, longOut);
        assertEquals(5_000_000_000L, longOut.get(0));
        assertEquals(0, longOut.position());
        long[] longArray = new long[] {-1L};
        GLShims.glGetVertexAttribLi64v(0, GL_VERTEX_ATTRIB_RELATIVE_OFFSET, longArray);
        assertEquals(5_000_000_000L, longArray[0]);
        GLShims.glGetVertexAttribLui64v(0, GL_VERTEX_ATTRIB_RELATIVE_OFFSET, longOut);
        assertEquals(5_000_000_000L, longOut.get(0));
        GLShims.glGetVertexAttribLui64v(0, GL_VERTEX_ATTRIB_RELATIVE_OFFSET, longArray);
        assertEquals(5_000_000_000L, longArray[0]);
        assertEquals(3, GLShims.glGetVertexAttribLi64(0, GL_VERTEX_ATTRIB_ARRAY_SIZE));

        vao.bindingOffset[2] = 6_000_000_000L;
        assertEquals(Integer.MAX_VALUE, GLShims.glGetIntegeri(GL_VERTEX_BINDING_OFFSET, 2));
        assertEquals(6_000_000_000L,
            GLShims.glGetInteger64i(GL_VERTEX_BINDING_OFFSET, 2));
        LongBuffer integerOut = LongBuffer.allocate(1);
        GLShims.glGetInteger64i_v(GL_VERTEX_BINDING_OFFSET, 2, integerOut);
        assertEquals(6_000_000_000L, integerOut.get(0));
        long[] integerArray = new long[1];
        GLShims.glGetInteger64i_v(GL_VERTEX_BINDING_OFFSET, 2, integerArray);
        assertEquals(6_000_000_000L, integerArray[0]);

        GLShims.glGetVertexAttribi(16, GL_VERTEX_ATTRIB_ARRAY_SIZE);
        assertError(GLError.INVALID_VALUE);
        GLShims.glGetVertexAttribi(-1, GL_VERTEX_ATTRIB_ARRAY_SIZE);
        assertError(GLError.INVALID_VALUE);
        GLShims.glGetVertexAttribLi64(16, GL_VERTEX_ATTRIB_RELATIVE_OFFSET);
        assertError(GLError.INVALID_VALUE);
        GLShims.glGetVertexAttribi(0, 0x1234);
        assertError(GLError.INVALID_ENUM);
        GLShims.glGetVertexAttribLi64(0, 0x1234);
        assertError(GLError.INVALID_ENUM);

        GLShims.glBindBuffer(GL_ARRAY_BUFFER, 0);
    }

    private static void assertError(int expected) {
        assertEquals(expected, GLError.pop());
    }

    private static ByteBuffer directInts(int... values) {
        ByteBuffer buffer = ByteBuffer.allocateDirect(values.length * 4)
            .order(ByteOrder.LITTLE_ENDIAN);
        for (int value : values) {
            buffer.putInt(value);
        }
        buffer.flip();
        return buffer;
    }

    private static ByteBuffer directZero(int bytes) {
        return ByteBuffer.allocateDirect(bytes).order(ByteOrder.LITTLE_ENDIAN);
    }

    private static ByteBuffer directBytes(int... values) {
        ByteBuffer buffer = ByteBuffer.allocateDirect(values.length);
        for (int value : values) {
            buffer.put((byte) value);
        }
        buffer.flip();
        return buffer;
    }

    private static ByteBuffer directShorts(short... values) {
        ByteBuffer buffer = ByteBuffer.allocateDirect(values.length * 2)
            .order(ByteOrder.LITTLE_ENDIAN);
        for (short value : values) {
            buffer.putShort(value);
        }
        buffer.flip();
        return buffer;
    }

    private static void writeInts(CompatBuffer buffer, int offset, int... values) {
        ByteBuffer view = buffer.mirrorView(offset, values.length * 4);
        if (view == null) {
            throw new IllegalArgumentException("buffer has no mirror range");
        }
        view = view.duplicate().order(ByteOrder.LITTLE_ENDIAN);
        for (int i = 0; i < values.length; ++i) {
            view.putInt(i * 4, values[i]);
        }
    }
}
