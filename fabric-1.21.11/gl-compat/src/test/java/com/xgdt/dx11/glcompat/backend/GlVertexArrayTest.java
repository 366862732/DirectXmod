package com.xgdt.dx11.glcompat.backend;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.xgdt.dx11.glcompat.shim.GLShims;
import com.xgdt.dx11.glcompat.state.GLError;
import java.nio.IntBuffer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Vertex-array state: DSA creation, attribute formats, binding points,
 * divisors, classic ARB_vertex_attrib_binding entry points and validation.
 */
class GlVertexArrayTest {
    private static final int GL_ARRAY_BUFFER = 0x8892;
    private static final int GL_ELEMENT_ARRAY_BUFFER = 0x8893;
    private static final int GL_FLOAT = 0x1406;
    private static final int GL_INT = 0x1404;
    private static final int GL_UNSIGNED_INT = 0x1405;
    private static final int GL_DOUBLE = 0x140A;
    private static final int GL_BYTE = 0x1400;
    private static final int GL_HALF_FLOAT = 0x140B;
    private static final int GL_ELEMENT_ARRAY_BUFFER_BINDING = 0x8895;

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
    void createBindDeleteAndDefaultArray() {
        int a = GLShims.glCreateVertexArrays();
        int b = GLShims.glCreateVertexArrays();
        assertNotEquals(a, b);
        assertTrue(GLShims.glIsVertexArray(a));
        assertTrue(GLShims.glIsVertexArray(b));

        int[] arrayForm = new int[2];
        GLShims.glCreateVertexArrays(arrayForm);
        assertTrue(arrayForm[0] > 0 && arrayForm[1] > 0);
        assertNotEquals(arrayForm[0], arrayForm[1]);
        assertNotEquals(a, arrayForm[0]);

        IntBuffer bufferForm = IntBuffer.allocate(2);
        GLShims.glCreateVertexArrays(bufferForm);
        assertTrue(bufferForm.get(0) > 0);
        assertTrue(bufferForm.get(1) > 0);
        assertNotEquals(bufferForm.get(0), bufferForm.get(1));

        GLShims.glBindVertexArray(a);
        assertEquals(a, this.emulation.currentVertexArray().id);
        assertEquals(a, GLShims.glGetInteger(0x85B5));  // GL_VERTEX_ARRAY_BINDING

        GLShims.glBindVertexArray(9999);
        assertEquals(GLError.INVALID_OPERATION, GLError.pop());
        assertEquals(a, this.emulation.currentVertexArray().id, "failed bind keeps previous VAO");

        GLShims.glDeleteVertexArrays(a);
        assertFalse(this.emulation.isVertexArray(a));
        assertEquals(0, this.emulation.currentVertexArray().id,
            "deleting the bound VAO reverts to the default array");
        GLShims.glDeleteVertexArrays(new int[] {b});
        assertFalse(this.emulation.isVertexArray(b));

        GLShims.glBindVertexArray(0);
        assertEquals(0, this.emulation.currentVertexArray().id);
        assertNotNull(this.emulation.currentVertexArray());
    }

    @Test
    void dsaEnableDisableAndAttributeFormats() {
        int vao = GLShims.glCreateVertexArrays();
        GLShims.glEnableVertexArrayAttrib(vao, 2);
        CompatVertexArray array = this.emulation.vertexArrayForUpdate(vao);
        assertTrue(array.enabled[2]);
        GLShims.glDisableVertexArrayAttrib(vao, 2);
        assertFalse(array.enabled[2]);

        GLShims.glEnableVertexArrayAttrib(vao, CompatVertexArray.MAX_ATTRIBS);
        assertEquals(GLError.INVALID_VALUE, GLError.pop());
        GLShims.glEnableVertexArrayAttrib(vao, -1);
        assertEquals(GLError.INVALID_VALUE, GLError.pop());
        GLShims.glEnableVertexArrayAttrib(9999, 0);
        assertEquals(GLError.INVALID_OPERATION, GLError.pop());

        GLShims.glVertexArrayAttribFormat(vao, 1, 4, GL_FLOAT, true, 24);
        assertEquals(4, array.count[1]);
        assertEquals(GL_FLOAT, array.glType[1]);
        assertTrue(array.normalized[1]);
        assertFalse(array.intType[1]);
        assertEquals(24L, array.offset[1]);

        GLShims.glVertexArrayAttribIFormat(vao, 3, 2, GL_INT, 8);
        assertEquals(2, array.count[3]);
        assertEquals(GL_INT, array.glType[3]);
        assertFalse(array.normalized[3], "integer attributes are never normalized");
        assertTrue(array.intType[3]);
        assertEquals(8L, array.offset[3]);

        // Invalid size / negative offset -> INVALID_VALUE.
        GLShims.glVertexArrayAttribFormat(vao, 1, 0, GL_FLOAT, false, 0);
        assertEquals(GLError.INVALID_VALUE, GLError.pop());
        GLShims.glVertexArrayAttribFormat(vao, 1, 5, GL_FLOAT, false, 0);
        assertEquals(GLError.INVALID_VALUE, GLError.pop());
        GLShims.glVertexArrayAttribFormat(vao, 1, 4, GL_FLOAT, false, -1);
        assertEquals(GLError.INVALID_VALUE, GLError.pop());
        GLShims.glVertexArrayAttribFormat(vao, CompatVertexArray.MAX_ATTRIBS, 4, GL_FLOAT, false, 0);
        assertEquals(GLError.INVALID_VALUE, GLError.pop());

        // Invalid type -> INVALID_ENUM; integer format rejects float/double.
        GLShims.glVertexArrayAttribFormat(vao, 1, 4, 0x1234, false, 0);
        assertEquals(GLError.INVALID_ENUM, GLError.pop());
        GLShims.glVertexArrayAttribIFormat(vao, 1, 4, GL_FLOAT, 0);
        assertEquals(GLError.INVALID_ENUM, GLError.pop());
        GLShims.glVertexArrayAttribIFormat(vao, 1, 4, GL_DOUBLE, 0);
        assertEquals(GLError.INVALID_VALUE, GLError.pop());
        GLShims.glVertexArrayAttribFormat(vao, 1, 4, GL_DOUBLE, false, 0);
        assertEquals(GLError.NO_ERROR, GLError.pop(), "double float format is approximated with a warning");
        GLShims.glVertexArrayAttribFormat(vao, 1, 4, GL_BYTE, false, 0);
        assertEquals(GLError.NO_ERROR, GLError.pop());
        GLShims.glVertexArrayAttribFormat(vao, 1, 3, GL_HALF_FLOAT, false, 0);
        assertEquals(GLError.NO_ERROR, GLError.pop());
        GLShims.glVertexArrayAttribIFormat(vao, 1, 4, GL_UNSIGNED_INT, 0);
        assertEquals(GLError.NO_ERROR, GLError.pop());

        // Failed formats must not overwrite the previously stored format.
        GLShims.glVertexArrayAttribFormat(vao, 3, 2, GL_FLOAT, true, 12);
        GLShims.glVertexArrayAttribFormat(vao, 3, 5, GL_FLOAT, true, 12);
        assertEquals(GLError.INVALID_VALUE, GLError.pop());
        assertEquals(2, array.count[3]);
        assertEquals(GL_FLOAT, array.glType[3]);
        assertFalse(array.intType[3]);
    }

    @Test
    void bindingsDivisorsAndElementBuffer() {
        int buffer = this.emulation.genBuffer();
        int index = this.emulation.genBuffer();
        this.emulation.buffer(buffer).byteSize = 1024;
        this.emulation.buffer(index).byteSize = 256;
        int vao = GLShims.glCreateVertexArrays();

        GLShims.glVertexArrayAttribBinding(vao, 4, 2);
        GLShims.glVertexArrayBindingDivisor(vao, 2, 5);
        GLShims.glVertexArrayVertexBuffer(vao, 2, buffer, 128L, 32);
        GLShims.glVertexArrayElementBuffer(vao, index);

        CompatVertexArray array = this.emulation.vertexArrayForUpdate(vao);
        assertEquals(2, array.attribBinding[4]);
        assertEquals(5, array.bindingDivisor[2]);
        assertEquals(buffer, array.bindingBuffer[2]);
        assertEquals(128L, array.bindingOffset[2]);
        assertEquals(32, array.bindingStride[2]);
        assertEquals(index, array.elementBuffer);

        GLShims.glVertexArrayAttribBinding(vao, 4, 16);
        assertEquals(GLError.INVALID_VALUE, GLError.pop());
        GLShims.glVertexArrayAttribBinding(vao, 16, 2);
        assertEquals(GLError.INVALID_VALUE, GLError.pop());
        GLShims.glVertexArrayBindingDivisor(vao, 16, 1);
        assertEquals(GLError.INVALID_VALUE, GLError.pop());
        GLShims.glVertexArrayBindingDivisor(vao, 2, -1);
        assertEquals(GLError.INVALID_VALUE, GLError.pop());
        assertEquals(5, array.bindingDivisor[2]);

        GLShims.glVertexArrayVertexBuffer(vao, 2, buffer, -1L, 16);
        assertEquals(GLError.INVALID_VALUE, GLError.pop());
        GLShims.glVertexArrayVertexBuffer(vao, 2, buffer, 0L, -1);
        assertEquals(GLError.INVALID_VALUE, GLError.pop());
        GLShims.glVertexArrayVertexBuffer(vao, 16, buffer, 0L, 16);
        assertEquals(GLError.INVALID_VALUE, GLError.pop());
        GLShims.glVertexArrayVertexBuffer(vao, 2, 9999, 0L, 16);
        assertEquals(GLError.INVALID_VALUE, GLError.pop());
        assertEquals(128L, array.bindingOffset[2], "failed bind leaves previous binding state");
        GLShims.glVertexArrayVertexBuffer(vao, 2, 0, 0L, 0);
        assertEquals(GLError.NO_ERROR, GLError.pop());
        assertNull(array.bindingBuffer[2]);

        GLShims.glVertexArrayElementBuffer(vao, 9999);
        assertEquals(GLError.INVALID_VALUE, GLError.pop());
        assertEquals(index, array.elementBuffer);
        GLShims.glVertexArrayElementBuffer(9999, index);
        assertEquals(GLError.INVALID_OPERATION, GLError.pop());
        GLShims.glVertexArrayElementBuffer(vao, 0);
        assertEquals(GLError.NO_ERROR, GLError.pop());
        assertNull(array.elementBuffer);
    }

    @Test
    void classicVertexAttribBindingEntryPoints() {
        int buffer = this.emulation.genBuffer();
        int vao = GLShims.glCreateVertexArrays();
        GLShims.glBindVertexArray(vao);
        GLShims.glBindBuffer(GL_ARRAY_BUFFER, buffer);

        GLShims.glVertexAttribFormat(0, 3, GL_FLOAT, false, 4);
        GLShims.glVertexAttribBinding(0, 1);
        GLShims.glBindVertexBuffer(1, buffer, 64L, 20);
        GLShims.glVertexBindingDivisor(1, 2);

        CompatVertexArray array = this.emulation.vertexArrayForUpdate(vao);
        assertEquals(3, array.count[0]);
        assertEquals(GL_FLOAT, array.glType[0]);
        assertEquals(4L, array.offset[0]);
        assertEquals(1, array.attribBinding[0]);
        assertEquals(buffer, array.bindingBuffer[1]);
        assertEquals(64L, array.bindingOffset[1]);
        assertEquals(20, array.bindingStride[1]);
        assertEquals(2, array.bindingDivisor[1]);

        // glVertexAttribDivisor updates the binding point the attribute uses.
        GLShims.glVertexAttribDivisor(0, 7);
        assertEquals(7, array.bindingDivisor[1]);
        assertEquals(0, array.bindingDivisor[0]);
        GLShims.glVertexAttribDivisor(0, -1);
        assertEquals(GLError.INVALID_VALUE, GLError.pop());
        assertEquals(7, array.bindingDivisor[1]);
        GLShims.glVertexAttribDivisor(16, 1);
        assertEquals(GLError.INVALID_VALUE, GLError.pop());
        GLShims.glVertexAttribDivisorARB(0, 3);
        assertEquals(3, array.bindingDivisor[1]);

        GLShims.glVertexAttribIFormat(2, 4, GL_UNSIGNED_INT, 0);
        assertTrue(array.intType[2]);
        assertEquals(4, array.count[2]);

        // Classic glVertexAttribPointer resets the attribute to binding=index,
        // relative offset 0, binding offset=pointer, but keeps the divisor.
        GLShims.glVertexAttribPointer(0, 2, GL_FLOAT, true, 8, 12L);
        assertEquals(2, array.count[0]);
        assertEquals(GL_FLOAT, array.glType[0]);
        assertTrue(array.normalized[0]);
        assertFalse(array.intType[0]);
        assertEquals(0, array.attribBinding[0]);
        assertEquals(0L, array.offset[0]);
        assertEquals(buffer, array.bindingBuffer[0]);
        assertEquals(12L, array.bindingOffset[0]);
        assertEquals(8, array.bindingStride[0]);
        assertEquals(3, array.bindingDivisor[1], "divisor on old binding point is preserved");

        GLShims.glVertexAttribPointer(0, 2, GL_FLOAT, true, 8, 12L);
        assertEquals(GLError.NO_ERROR, GLError.pop());

        GLShims.glBindVertexBuffer(16, buffer, 0, 0);
        assertEquals(GLError.INVALID_VALUE, GLError.pop());
        GLShims.glBindVertexBuffer(0, 9999, 0, 0);
        assertEquals(GLError.INVALID_VALUE, GLError.pop());
        GLShims.glVertexAttribBinding(0, -1);
        assertEquals(GLError.INVALID_VALUE, GLError.pop());
        GLShims.glVertexBindingDivisor(-1, 1);
        assertEquals(GLError.INVALID_VALUE, GLError.pop());

        // DSA updates to the default array name 0 reach the default VAO.
        GLShims.glVertexArrayAttribBinding(0, 0, 3);
        assertEquals(3, this.emulation.defaultVertexArray.attribBinding[0]);

        GLShims.glBindVertexArray(0);
        GLShims.glBindBuffer(GL_ARRAY_BUFFER, 0);
    }

    @Test
    void backendCreateVertexArraysValidatesRange() {
        int[] out = new int[3];
        this.emulation.createVertexArrays(2, out, 1);
        assertTrue(out[1] > 0 && out[2] > 0);
        assertEquals(0, out[0]);
        this.emulation.createVertexArrays(2, out, 2);
        assertEquals(GLError.INVALID_VALUE, GLError.pop());
        this.emulation.createVertexArrays(1, null, 0);
        assertEquals(GLError.INVALID_VALUE, GLError.pop());
        this.emulation.createVertexArrays(-1, out, 0);
        assertEquals(GLError.INVALID_VALUE, GLError.pop());
        this.emulation.createVertexArrays(1, out, -1);
        assertEquals(GLError.INVALID_VALUE, GLError.pop());
    }

    @Test
    void elementArrayBindingIsScopedToTheVertexArray() {
        int first = GLShims.glCreateVertexArrays();
        int second = GLShims.glCreateVertexArrays();
        int buffer = this.emulation.genBuffer();
        GLShims.glBindVertexArray(first);
        GLShims.glBindBuffer(GL_ELEMENT_ARRAY_BUFFER, buffer);
        assertNull(this.emulation.indexBufferForCurrentArray() == null ? null
            : this.emulation.indexBufferForCurrentArray().buffer, "only metadata was seeded");

        GLShims.glBindVertexArray(second);
        assertEquals(0, GLShims.glGetInteger(GL_ELEMENT_ARRAY_BUFFER_BINDING));
        GLShims.glBindVertexArray(first);
        assertEquals(buffer, GLShims.glGetInteger(GL_ELEMENT_ARRAY_BUFFER_BINDING));
        GLShims.glBindVertexArray(0);
    }
}
