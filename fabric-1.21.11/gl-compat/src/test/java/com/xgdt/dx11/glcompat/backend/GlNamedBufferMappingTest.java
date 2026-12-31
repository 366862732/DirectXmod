package com.xgdt.dx11.glcompat.backend;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.xgdt.dx11.glcompat.shim.GLShims;
import com.xgdt.dx11.glcompat.state.GLError;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.DoubleBuffer;
import java.nio.FloatBuffer;
import java.nio.IntBuffer;
import java.nio.LongBuffer;
import java.nio.ShortBuffer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.lwjgl.system.MemoryUtil;

/**
 * Named buffer, DSA storage/mapping, buffer query and clear-buffer entry
 * points: validation ordering, typed readback conversion, 64-bit parameters
 * and mirror helpers.
 */
class GlNamedBufferMappingTest {
    private static final int GL_ARRAY_BUFFER = 0x8892;
    private static final int GL_ELEMENT_ARRAY_BUFFER = 0x8893;
    private static final int GL_COPY_READ_BUFFER = 0x8F36;
    private static final int GL_COPY_WRITE_BUFFER = 0x8F37;
    private static final int GL_STATIC_DRAW = 0x88E4;
    private static final int GL_DYNAMIC_DRAW = 0x88E8;
    private static final int GL_READ_ONLY = 0x88B8;
    private static final int GL_WRITE_ONLY = 0x88B9;
    private static final int GL_READ_WRITE = 0x88BA;
    private static final int GL_MAP_READ_BIT = 0x0001;
    private static final int GL_MAP_WRITE_BIT = 0x0002;
    private static final int GL_MAP_PERSISTENT_BIT = 0x0040;
    private static final int GL_MAP_COHERENT_BIT = 0x0080;
    private static final int GL_DYNAMIC_STORAGE_BIT = 0x0100;
    private static final int GL_BUFFER_SIZE = 0x8764;
    private static final int GL_BUFFER_USAGE = 0x8765;
    private static final int GL_BUFFER_ACCESS = 0x88BB;
    private static final int GL_BUFFER_ACCESS_FLAGS = 0x911F;
    private static final int GL_BUFFER_MAPPED = 0x88BC;
    private static final int GL_BUFFER_MAP_LENGTH = 0x9120;
    private static final int GL_BUFFER_MAP_OFFSET = 0x9121;
    private static final int GL_BUFFER_IMMUTABLE_STORAGE = 0x821F;
    private static final int GL_BUFFER_STORAGE_FLAGS = 0x8220;
    private static final int GL_RGBA8 = 0x8058;
    private static final int GL_RGBA = 0x1908;
    private static final int GL_UNSIGNED_BYTE = 0x1401;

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
    void createBuffersFormsGenerateDistinctNames() {
        int first = GLShims.glCreateBuffers();
        int second = GLShims.glCreateBuffers();
        assertTrue(first > 0 && second > 0);
        assertTrue(first != second);
        assertTrue(GLShims.glIsBuffer(first));
        assertTrue(GLShims.glIsBuffer(second));

        int[] array = new int[3];
        GLShims.glCreateBuffers(array);
        assertTrue(array[0] > 0 && array[1] > 0 && array[2] > 0);
        assertTrue(array[0] != array[1] && array[1] != array[2] && array[0] != array[2]);
        assertTrue(GLShims.glIsBuffer(array[2]));

        IntBuffer buffer = IntBuffer.allocate(2);
        GLShims.glCreateBuffers(buffer);
        assertTrue(buffer.get(0) > 0 && buffer.get(1) > 0);
        assertTrue(buffer.get(0) != buffer.get(1));
        assertTrue(GLShims.glIsBuffer(buffer.get(1)));

        GLShims.glCreateBuffers((int[]) null);
        GLShims.glCreateBuffers((IntBuffer) null);

        GLShims.glDeleteBuffers(first);
        assertFalse(GLShims.glIsBuffer(first));
        GLShims.glDeleteBuffers(new int[] {second});
        assertFalse(GLShims.glIsBuffer(second));
        GLShims.glDeleteBuffers(IntBuffer.wrap(array));
        assertFalse(GLShims.glIsBuffer(array[0]));
        assertFalse(GLShims.glIsBuffer(array[2]));
    }

    @Test
    void namedBufferDataAndStorageValidateBeforeTouchingStorage() {
        GLShims.glNamedBufferData(0, 16, GL_STATIC_DRAW);
        assertEquals(GLError.INVALID_OPERATION, GLError.pop());
        GLShims.glNamedBufferData(9999, 16, GL_STATIC_DRAW);
        assertEquals(GLError.INVALID_VALUE, GLError.pop());
        GLShims.glNamedBufferData(9999, (ByteBuffer) null, GL_STATIC_DRAW);
        assertEquals(GLError.INVALID_VALUE, GLError.pop());

        int id = GLShims.glCreateBuffers();
        GLShims.glNamedBufferData(id, -4, GL_STATIC_DRAW);
        assertEquals(GLError.INVALID_VALUE, GLError.pop());
        assertEquals(0L, this.emulation.buffer(id).byteSize);

        CompatBuffer seeded = GlTestSupport.seedBuffer(this.emulation, 16);
        GlTestSupport.TestGpuBuffer nativeBuffer =
            (GlTestSupport.TestGpuBuffer) seeded.buffer;
        assertNotNull(seeded.mirror);
        GLShims.glNamedBufferData(seeded.id, 0, GL_STATIC_DRAW);
        assertEquals(GLError.NO_ERROR, GLError.pop());
        assertTrue(nativeBuffer.closed);
        assertNull(seeded.buffer);
        assertEquals(0L, seeded.byteSize);
        assertNull(seeded.mirror);
        assertTrue(GLShims.glIsBuffer(seeded.id));

        CompatBuffer nullData = GlTestSupport.seedBuffer(this.emulation, 16);
        GLShims.glNamedBufferData(nullData.id, (ByteBuffer) null, GL_STATIC_DRAW);
        assertEquals(GLError.NO_ERROR, GLError.pop());
        assertNull(nullData.buffer);
        assertEquals(0L, nullData.byteSize);

        GLShims.glNamedBufferStorage(0, 16, GL_MAP_WRITE_BIT);
        assertEquals(GLError.INVALID_OPERATION, GLError.pop());
        GLShims.glNamedBufferStorage(9999, 16, GL_MAP_WRITE_BIT);
        assertEquals(GLError.INVALID_VALUE, GLError.pop());

        int fresh = GLShims.glCreateBuffers();
        GLShims.glNamedBufferStorage(fresh, 0, GL_MAP_WRITE_BIT);
        assertEquals(GLError.INVALID_VALUE, GLError.pop());
        GLShims.glNamedBufferStorage(fresh, -8, GL_MAP_WRITE_BIT);
        assertEquals(GLError.INVALID_VALUE, GLError.pop());
        GLShims.glNamedBufferStorage(fresh, ByteBuffer.allocate(0), GL_MAP_WRITE_BIT);
        assertEquals(GLError.INVALID_VALUE, GLError.pop());

        CompatBuffer existing = GlTestSupport.seedBuffer(this.emulation, 32);
        GLShims.glNamedBufferStorage(existing.id, 32, GL_MAP_WRITE_BIT);
        assertEquals(GLError.INVALID_OPERATION, GLError.pop());
        assertEquals(32L, existing.byteSize);

        CompatBuffer immutable = this.emulation.buffer(fresh);
        immutable.immutable = true;
        GLShims.glNamedBufferStorage(fresh, 32, GL_MAP_WRITE_BIT);
        assertEquals(GLError.INVALID_OPERATION, GLError.pop());

        CompatBuffer classic = GlTestSupport.seedBuffer(this.emulation, 32);
        GLShims.glBindBuffer(GL_ARRAY_BUFFER, classic.id);
        GLShims.glBufferStorage(GL_ARRAY_BUFFER, 0, GL_MAP_WRITE_BIT);
        assertEquals(GLError.INVALID_VALUE, GLError.pop());
        GLShims.glBufferStorage(GL_ARRAY_BUFFER, 32, GL_MAP_WRITE_BIT);
        assertEquals(GLError.INVALID_OPERATION, GLError.pop());
        GLShims.glBufferStorage(GL_ARRAY_BUFFER, ByteBuffer.allocate(0), GL_MAP_WRITE_BIT);
        assertEquals(GLError.INVALID_VALUE, GLError.pop());
        GLError.clear();
    }

    @Test
    void namedBufferSubDataValidatesAndReadbackConvertsLittleEndian() {
        GLShims.glNamedBufferSubData(0, 0, ByteBuffer.allocate(4));
        assertEquals(GLError.INVALID_OPERATION, GLError.pop());
        GLShims.glNamedBufferSubData(9999, 0, ByteBuffer.allocate(4));
        assertEquals(GLError.INVALID_VALUE, GLError.pop());

        CompatBuffer buffer = GlTestSupport.seedBuffer(this.emulation, 32);
        ByteBuffer mirror = buffer.mirrorView(0, 32);
        assertNotNull(mirror);
        for (int i = 0; i < 32; ++i) {
            mirror.put(i, (byte) i);
        }

        // Byte-buffer readback copies the mirror and preserves caller position.
        ByteBuffer out = ByteBuffer.allocate(20);
        out.position(4);
        GLShims.glGetNamedBufferSubData(buffer.id, 2, out);
        assertEquals(GLError.NO_ERROR, GLError.pop());
        assertEquals(4, out.position(), "caller position is preserved");
        for (int i = 0; i < 16; ++i) {
            assertEquals((byte) (i + 2), out.get(i + 4));
        }

        // Typed readback decodes little-endian values.
        short[] shorts = new short[16];
        GLShims.glGetNamedBufferSubData(buffer.id, 0, shorts);
        assertEquals(0x0100, shorts[0] & 0xFFFF);
        assertEquals(0x1F1E, shorts[15] & 0xFFFF);

        int[] ints = new int[8];
        GLShims.glGetNamedBufferSubData(buffer.id, 0, ints);
        assertEquals(0x03020100, ints[0]);
        assertEquals(0x1F1E1D1C, ints[7]);

        long[] longs = new long[4];
        GLShims.glGetNamedBufferSubData(buffer.id, 0, longs);
        assertEquals(0x0706050403020100L, longs[0]);
        assertEquals(0x1F1E1D1C1B1A1918L, longs[3]);

        float[] floats = new float[8];
        GLShims.glGetNamedBufferSubData(buffer.id, 0, floats);
        assertEquals(Float.intBitsToFloat(0x03020100), floats[0], 0.0f);
        assertEquals(Float.intBitsToFloat(0x1F1E1D1C), floats[7], 0.0f);

        double[] doubles = new double[4];
        GLShims.glGetNamedBufferSubData(buffer.id, 0, doubles);
        assertEquals(Double.longBitsToDouble(0x0706050403020100L), doubles[0], 0.0);
        assertEquals(Double.longBitsToDouble(0x1F1E1D1C1B1A1918L), doubles[3], 0.0);

        ShortBuffer shortBuffer = ShortBuffer.allocate(2);
        GLShims.glGetNamedBufferSubData(buffer.id, 0, shortBuffer);
        assertEquals(0x0100, shortBuffer.get(0) & 0xFFFF);
        assertEquals(0x0302, shortBuffer.get(1) & 0xFFFF);

        IntBuffer intBuffer = IntBuffer.allocate(2);
        intBuffer.position(1);
        intBuffer.put(0, 0x55555555);
        GLShims.glGetNamedBufferSubData(buffer.id, 0, intBuffer);
        assertEquals(1, intBuffer.position(), "typed buffer position is preserved");
        assertEquals(0x55555555, intBuffer.get(0));
        assertEquals(0x03020100, intBuffer.get(1));

        FloatBuffer floatBuffer = FloatBuffer.allocate(1);
        GLShims.glGetNamedBufferSubData(buffer.id, 0, floatBuffer);
        assertEquals(Float.intBitsToFloat(0x03020100), floatBuffer.get(0), 0.0f);

        DoubleBuffer doubleBuffer = DoubleBuffer.allocate(1);
        GLShims.glGetNamedBufferSubData(buffer.id, 0, doubleBuffer);
        assertEquals(Double.longBitsToDouble(0x0706050403020100L), doubleBuffer.get(0), 0.0);

        LongBuffer longBuffer = LongBuffer.allocate(1);
        GLShims.glGetNamedBufferSubData(buffer.id, 0, longBuffer);
        assertEquals(0x0706050403020100L, longBuffer.get(0));

        // Errors must leave the destination untouched.
        IntBuffer sentinel = IntBuffer.allocate(2);
        sentinel.put(0, 0x11111111);
        sentinel.put(1, 0x22222222);
        GLShims.glGetNamedBufferSubData(9999, 0, sentinel);
        assertEquals(GLError.INVALID_VALUE, GLError.pop());
        assertEquals(0x11111111, sentinel.get(0));
        assertEquals(0x22222222, sentinel.get(1));

        GLShims.glGetNamedBufferSubData(buffer.id, -4, sentinel);
        assertEquals(GLError.INVALID_VALUE, GLError.pop());
        GLShims.glGetNamedBufferSubData(buffer.id, 28, sentinel);
        assertEquals(GLError.INVALID_VALUE, GLError.pop());
        assertEquals(0x11111111, sentinel.get(0));

        int[] intSentinel = new int[] {7, 8};
        GLShims.glGetNamedBufferSubData(buffer.id, 30, intSentinel);
        assertEquals(GLError.INVALID_VALUE, GLError.pop());
        assertArrayEquals(new int[] {7, 8}, intSentinel);

        CompatBuffer unbacked = this.emulation.buffer(this.emulation.genBuffer());
        unbacked.byteSize = 32;
        IntBuffer unbackedOut = IntBuffer.allocate(1);
        unbackedOut.put(0, 0x33333333);
        GLShims.glGetNamedBufferSubData(unbacked.id, 0, unbackedOut);
        assertEquals(GLError.INVALID_OPERATION, GLError.pop());
        assertEquals(0x33333333, unbackedOut.get(0));

        // Direct byte-buffer readback error paths.
        ByteBuffer directOut = ByteBuffer.allocate(4);
        directOut.putInt(0, 0x44444444);
        GLShims.glGetNamedBufferSubData(unbacked.id, 0, directOut);
        assertEquals(GLError.INVALID_OPERATION, GLError.pop());
        assertEquals(0x44444444, directOut.getInt(0));
        GLShims.glGetNamedBufferSubData(buffer.id, 32, ByteBuffer.allocate(0));
        assertEquals(GLError.NO_ERROR, GLError.pop());
        GLShims.glGetNamedBufferSubData(buffer.id, 33, ByteBuffer.allocate(0));
        assertEquals(GLError.INVALID_VALUE, GLError.pop());

        // Native pointer variants validate before delegating.
        GLShims.nglNamedBufferSubData(buffer.id, 0, 0, 0L);
        assertEquals(GLError.NO_ERROR, GLError.pop());
        GLShims.nglNamedBufferSubData(buffer.id, 0, 4, 0L);
        assertEquals(GLError.INVALID_VALUE, GLError.pop());
        GLShims.nglNamedBufferSubData(buffer.id, 0, (long) Integer.MAX_VALUE + 1L, 1L);
        assertEquals(GLError.INVALID_VALUE, GLError.pop());

        ByteBuffer direct = ByteBuffer.allocateDirect(4).order(ByteOrder.LITTLE_ENDIAN);
        long address = MemoryUtil.memAddress(direct);
        GLShims.nglNamedBufferSubData(buffer.id, 0, 4, address);
        assertEquals(GLError.NO_ERROR, GLError.pop());
        GLShims.nglNamedBufferSubData(9999, 0, 4, address);
        assertEquals(GLError.INVALID_VALUE, GLError.pop());

        GLShims.nglGetNamedBufferSubData(buffer.id, 0, -1, address);
        assertEquals(GLError.INVALID_VALUE, GLError.pop());
        GLShims.nglGetNamedBufferSubData(buffer.id, 0, 4, 0L);
        assertEquals(GLError.INVALID_VALUE, GLError.pop());
        GLShims.nglGetNamedBufferSubData(buffer.id, 0, 0, 0L);
        assertEquals(GLError.NO_ERROR, GLError.pop());
        GLShims.nglGetNamedBufferSubData(buffer.id, 0, 4, address);
        assertEquals(GLError.NO_ERROR, GLError.pop());
        assertEquals(0x03020100, direct.getInt(0));
        GLError.clear();
    }

    @Test
    void copyNamedBufferSubDataValidation() {
        CompatBuffer source = GlTestSupport.seedBuffer(this.emulation, 32);
        CompatBuffer destination = GlTestSupport.seedBuffer(this.emulation, 32);

        GLShims.glCopyNamedBufferSubData(0, destination.id, 0, 0, 4);
        assertEquals(GLError.INVALID_OPERATION, GLError.pop());
        GLShims.glCopyNamedBufferSubData(source.id, 0, 0, 0, 4);
        assertEquals(GLError.INVALID_OPERATION, GLError.pop());
        GLShims.glCopyNamedBufferSubData(9999, destination.id, 0, 0, 4);
        assertEquals(GLError.INVALID_VALUE, GLError.pop());
        GLShims.glCopyNamedBufferSubData(source.id, 9999, 0, 0, 4);
        assertEquals(GLError.INVALID_VALUE, GLError.pop());

        GLShims.glCopyNamedBufferSubData(source.id, destination.id, -1, 0, 4);
        assertEquals(GLError.INVALID_VALUE, GLError.pop());
        GLShims.glCopyNamedBufferSubData(source.id, destination.id, 0, -1, 4);
        assertEquals(GLError.INVALID_VALUE, GLError.pop());
        GLShims.glCopyNamedBufferSubData(source.id, destination.id, 0, 0, -1);
        assertEquals(GLError.INVALID_VALUE, GLError.pop());
        GLShims.glCopyNamedBufferSubData(source.id, destination.id, 30, 0, 4);
        assertEquals(GLError.INVALID_VALUE, GLError.pop());
        GLShims.glCopyNamedBufferSubData(source.id, destination.id, 0, 30, 4);
        assertEquals(GLError.INVALID_VALUE, GLError.pop());

        GLShims.glCopyNamedBufferSubData(source.id, destination.id, 4, 4, 0);
        assertEquals(GLError.NO_ERROR, GLError.pop(), "zero-size copy is a no-op");

        GLShims.glCopyNamedBufferSubData(source.id, destination.id, 0, 0, 4);
        assertEquals(GLError.INVALID_VALUE, GLError.pop(),
            "non-zero copy without an encoder fails");

        GLShims.glBindBuffer(GL_COPY_READ_BUFFER, source.id);
        GLShims.glBindBuffer(GL_COPY_WRITE_BUFFER, destination.id);
        GLShims.glCopyBufferSubData(GL_COPY_READ_BUFFER, GL_COPY_WRITE_BUFFER, 0, 0, 0);
        assertEquals(GLError.NO_ERROR, GLError.pop());
        GLShims.glCopyBufferSubData(GL_COPY_READ_BUFFER, GL_COPY_WRITE_BUFFER, 0, 0, 4);
        assertEquals(GLError.INVALID_VALUE, GLError.pop());
        GLShims.glCopyBufferSubData(GL_COPY_READ_BUFFER, GL_COPY_WRITE_BUFFER, 30, 0, 4);
        assertEquals(GLError.INVALID_VALUE, GLError.pop());
        GLError.clear();
    }

    @Test
    void mapBufferValidationOrderingAndShimForms() {
        CompatBuffer buffer = GlTestSupport.seedBuffer(this.emulation, 32);

        // Invalid access enum is checked before the buffer.
        assertNull(this.emulation.mapBuffer(null, 0x1234, 0, 16));
        assertEquals(GLError.INVALID_ENUM, GLError.pop());
        assertNull(this.emulation.mapBuffer(buffer, 0x1234, 0, 16));
        assertEquals(GLError.INVALID_ENUM, GLError.pop());

        assertNull(this.emulation.mapBuffer(null, GL_READ_WRITE, 0, 16));
        assertEquals(GLError.INVALID_VALUE, GLError.pop());
        assertNull(this.emulation.mapBuffer(buffer, GL_READ_WRITE, 0, 0));
        assertEquals(GLError.INVALID_VALUE, GLError.pop());
        assertNull(this.emulation.mapBuffer(buffer, GL_READ_WRITE, 0, -1));
        assertEquals(GLError.INVALID_VALUE, GLError.pop());
        assertNull(this.emulation.mapBuffer(buffer, GL_READ_WRITE, -1, 4));
        assertEquals(GLError.INVALID_VALUE, GLError.pop());
        assertNull(this.emulation.mapBuffer(buffer, GL_READ_WRITE, 33, 4));
        assertEquals(GLError.INVALID_VALUE, GLError.pop());
        assertNull(this.emulation.mapBuffer(buffer, GL_READ_WRITE, 30, 4));
        assertEquals(GLError.INVALID_VALUE, GLError.pop());

        // Range map requires read or write bits.
        assertNull(this.emulation.mapBufferRange(buffer, 0, 16, 0));
        assertEquals(GLError.INVALID_OPERATION, GLError.pop());
        assertNull(this.emulation.mapBufferRange(
            buffer, 0, 16, GL_MAP_PERSISTENT_BIT | GL_MAP_COHERENT_BIT));
        assertEquals(GLError.INVALID_OPERATION, GLError.pop());
        assertNull(this.emulation.mapBufferRange(null, 0, 16, GL_MAP_READ_BIT));
        assertEquals(GLError.INVALID_VALUE, GLError.pop());
        assertNull(this.emulation.mapBufferRange(buffer, 0, 0, GL_MAP_READ_BIT));
        assertEquals(GLError.INVALID_VALUE, GLError.pop());

        // Immutable storage flags restrict mapping access.
        buffer.immutable = true;
        buffer.storageFlags = GL_MAP_READ_BIT | GL_DYNAMIC_STORAGE_BIT;
        assertNull(this.emulation.mapBufferRange(buffer, 0, 16, GL_MAP_WRITE_BIT));
        assertEquals(GLError.INVALID_OPERATION, GLError.pop());
        assertNull(this.emulation.mapBufferRange(
            buffer, 0, 16, GL_MAP_READ_BIT | GL_MAP_WRITE_BIT));
        assertEquals(GLError.INVALID_OPERATION, GLError.pop());
        // Read access is allowed but no encoder exists headlessly.
        assertNull(this.emulation.mapBufferRange(buffer, 0, 16, GL_MAP_READ_BIT));
        assertEquals(GLError.INVALID_VALUE, GLError.pop());

        buffer.storageFlags = GL_MAP_WRITE_BIT;
        assertNull(this.emulation.mapBufferRange(buffer, 0, 16, GL_MAP_READ_BIT));
        assertEquals(GLError.INVALID_OPERATION, GLError.pop());
        buffer.storageFlags = GL_MAP_READ_BIT | GL_MAP_WRITE_BIT;
        assertNull(this.emulation.mapBufferRange(
            buffer, 0, 16, GL_MAP_READ_BIT | GL_MAP_WRITE_BIT));
        assertEquals(GLError.INVALID_VALUE, GLError.pop());
        buffer.immutable = false;
        buffer.storageFlags = 0;

        // Classic shim: unbound or unbacked buffers return null with no error.
        assertNull(GLShims.glMapBuffer(GL_ARRAY_BUFFER, GL_READ_WRITE));
        assertEquals(GLError.NO_ERROR, GLError.pop());

        CompatBuffer unbacked = this.emulation.buffer(this.emulation.genBuffer());
        unbacked.byteSize = 32;
        GLShims.glBindBuffer(GL_ARRAY_BUFFER, unbacked.id);
        assertNull(GLShims.glMapBuffer(GL_ARRAY_BUFFER, GL_READ_WRITE));
        assertEquals(GLError.NO_ERROR, GLError.pop());
        assertNull(GLShims.glMapBuffer(GL_ARRAY_BUFFER, GL_READ_WRITE, 8, null));
        assertEquals(GLError.NO_ERROR, GLError.pop());

        GLShims.glBindBuffer(GL_ARRAY_BUFFER, buffer.id);
        assertNull(GLShims.glMapBuffer(GL_ARRAY_BUFFER, 0x1234));
        assertEquals(GLError.INVALID_ENUM, GLError.pop());
        assertNull(GLShims.glMapBuffer(GL_ARRAY_BUFFER, GL_READ_ONLY));
        assertEquals(GLError.INVALID_VALUE, GLError.pop());
        assertNull(GLShims.glMapBuffer(GL_ARRAY_BUFFER, GL_WRITE_ONLY, null));
        assertEquals(GLError.INVALID_VALUE, GLError.pop());
        assertNull(GLShims.glMapBuffer(GL_ARRAY_BUFFER, GL_READ_WRITE, 8, null));
        assertEquals(GLError.INVALID_VALUE, GLError.pop());

        // Range shims honour oldBuffer by ignoring it and validate the target.
        GLShims.glBindBuffer(GL_ARRAY_BUFFER, 0);
        assertNull(GLShims.glMapBufferRange(GL_ARRAY_BUFFER, 0, 16, GL_MAP_READ_BIT));
        assertEquals(GLError.INVALID_VALUE, GLError.pop());
        assertNull(GLShims.glMapBufferRange(
            GL_ARRAY_BUFFER, 0, 16, GL_MAP_READ_BIT, ByteBuffer.allocate(4)));
        assertEquals(GLError.INVALID_VALUE, GLError.pop());
        assertEquals(0L, GLShims.nglMapBufferRange(
            GL_ARRAY_BUFFER, 0, 16, GL_MAP_READ_BIT));
        assertEquals(GLError.INVALID_VALUE, GLError.pop());

        GLShims.glBindBuffer(GL_ARRAY_BUFFER, buffer.id);
        assertNull(GLShims.glMapBufferRange(GL_ARRAY_BUFFER, 0, 16, 0));
        assertEquals(GLError.INVALID_OPERATION, GLError.pop());
        assertNull(GLShims.glMapBufferRange(
            GL_ARRAY_BUFFER, 0, 16, GL_MAP_READ_BIT, ByteBuffer.allocate(4)));
        assertEquals(GLError.INVALID_VALUE, GLError.pop());
        assertEquals(0L, GLShims.nglMapBufferRange(
            GL_ARRAY_BUFFER, 0, 16, GL_MAP_READ_BIT));
        assertEquals(GLError.INVALID_VALUE, GLError.pop());

        // Named map entry points.
        assertNull(GLShims.glMapNamedBuffer(0, GL_READ_WRITE));
        assertEquals(GLError.INVALID_OPERATION, GLError.pop());
        assertNull(GLShims.glMapNamedBuffer(9999, GL_READ_WRITE));
        assertEquals(GLError.INVALID_VALUE, GLError.pop());
        assertNull(GLShims.glMapNamedBuffer(buffer.id, 0x1234));
        assertEquals(GLError.INVALID_ENUM, GLError.pop());
        assertNull(GLShims.glMapNamedBuffer(buffer.id, GL_READ_WRITE));
        assertEquals(GLError.INVALID_VALUE, GLError.pop());
        assertNull(GLShims.glMapNamedBuffer(buffer.id, GL_READ_WRITE, null));
        assertEquals(GLError.INVALID_VALUE, GLError.pop());
        assertNull(GLShims.glMapNamedBuffer(buffer.id, GL_READ_WRITE, 8L, null));
        assertEquals(GLError.INVALID_VALUE, GLError.pop());

        assertNull(GLShims.glMapNamedBufferRange(0, 0, 16, GL_MAP_READ_BIT));
        assertEquals(GLError.INVALID_OPERATION, GLError.pop());
        assertNull(GLShims.glMapNamedBufferRange(9999, 0, 16, GL_MAP_READ_BIT));
        assertEquals(GLError.INVALID_VALUE, GLError.pop());
        assertNull(GLShims.glMapNamedBufferRange(buffer.id, 0, 0, GL_MAP_READ_BIT));
        assertEquals(GLError.INVALID_VALUE, GLError.pop());
        assertNull(GLShims.glMapNamedBufferRange(buffer.id, 0, 16, 0));
        assertEquals(GLError.INVALID_OPERATION, GLError.pop());
        assertNull(GLShims.glMapNamedBufferRange(
            buffer.id, 0, 16, GL_MAP_READ_BIT, ByteBuffer.allocate(4)));
        assertEquals(GLError.INVALID_VALUE, GLError.pop());
        assertEquals(0L, GLShims.nglMapNamedBufferRange(
            buffer.id, 0, 16, GL_MAP_READ_BIT));
        assertEquals(GLError.INVALID_VALUE, GLError.pop());
        assertEquals(0L, GLShims.nglMapNamedBufferRange(
            0, 0, 16, GL_MAP_READ_BIT));
        assertEquals(GLError.INVALID_OPERATION, GLError.pop());
        assertEquals(0L, GLShims.nglMapNamedBufferRange(
            9999, 0, 16, GL_MAP_READ_BIT));
        assertEquals(GLError.INVALID_VALUE, GLError.pop());
        GLError.clear();
    }

    @Test
    void flushAndUnmapWithoutOpenMappingRaiseInvalidOperation() {
        CompatBuffer buffer = GlTestSupport.seedBuffer(this.emulation, 32);

        this.emulation.flushMappedBufferRange(buffer, 0, 16);
        assertEquals(GLError.INVALID_OPERATION, GLError.pop());
        this.emulation.flushMappedBufferRange(null, 0, 16);
        assertEquals(GLError.INVALID_OPERATION, GLError.pop());
        assertFalse(this.emulation.unmapBuffer(buffer));
        assertEquals(GLError.INVALID_OPERATION, GLError.pop());
        assertFalse(this.emulation.unmapBuffer(null));
        assertEquals(GLError.INVALID_OPERATION, GLError.pop());

        GLShims.glFlushMappedNamedBufferRange(0, 0, 16);
        assertEquals(GLError.INVALID_OPERATION, GLError.pop());
        GLShims.glFlushMappedNamedBufferRange(9999, 0, 16);
        assertEquals(GLError.INVALID_VALUE, GLError.pop());
        GLShims.glFlushMappedNamedBufferRange(buffer.id, 0, 16);
        assertEquals(GLError.INVALID_OPERATION, GLError.pop());

        assertFalse(GLShims.glUnmapNamedBuffer(0));
        assertEquals(GLError.INVALID_OPERATION, GLError.pop());
        assertFalse(GLShims.glUnmapNamedBuffer(9999));
        assertEquals(GLError.INVALID_VALUE, GLError.pop());
        assertFalse(GLShims.glUnmapNamedBuffer(buffer.id));
        assertEquals(GLError.INVALID_OPERATION, GLError.pop());

        // Classic unmap with no bound buffer is false with no error.
        assertFalse(GLShims.glUnmapBuffer(GL_ARRAY_BUFFER));
        assertEquals(GLError.NO_ERROR, GLError.pop());

        CompatBuffer unbacked = this.emulation.buffer(this.emulation.genBuffer());
        unbacked.byteSize = 32;
        GLShims.glBindBuffer(GL_ARRAY_BUFFER, unbacked.id);
        assertFalse(GLShims.glUnmapBuffer(GL_ARRAY_BUFFER));
        assertEquals(GLError.INVALID_OPERATION, GLError.pop());
        GLShims.glFlushMappedBufferRange(GL_ARRAY_BUFFER, 0, 16);
        assertEquals(GLError.INVALID_OPERATION, GLError.pop());

        GLShims.glBindBuffer(GL_ARRAY_BUFFER, buffer.id);
        assertFalse(GLShims.glUnmapBuffer(GL_ARRAY_BUFFER));
        assertEquals(GLError.INVALID_OPERATION, GLError.pop());
        GLShims.glFlushMappedBufferRange(GL_ARRAY_BUFFER, 0, 16);
        assertEquals(GLError.INVALID_OPERATION, GLError.pop());
        GLError.clear();
    }

    @Test
    void bufferParametersExpose64BitSizesAndStorageFlags() {
        int id = GLShims.glCreateBuffers();
        CompatBuffer buffer = this.emulation.buffer(id);
        buffer.byteSize = 5_000_000_000L;
        buffer.glUsage = GL_DYNAMIC_DRAW;

        assertEquals(Integer.MAX_VALUE, GLShims.glGetNamedBufferParameteri(id, GL_BUFFER_SIZE));
        assertEquals(5_000_000_000L, namedParam64(id, GL_BUFFER_SIZE));
        assertEquals(GL_DYNAMIC_DRAW, GLShims.glGetNamedBufferParameteri(id, GL_BUFFER_USAGE));
        assertEquals(GL_DYNAMIC_DRAW, namedParam64(id, GL_BUFFER_USAGE));
        assertEquals(GL_READ_WRITE, GLShims.glGetNamedBufferParameteri(id, GL_BUFFER_ACCESS));
        assertEquals(3, GLShims.glGetNamedBufferParameteri(id, GL_BUFFER_ACCESS_FLAGS));
        assertEquals(0, GLShims.glGetNamedBufferParameteri(id, GL_BUFFER_MAPPED));
        assertEquals(0, GLShims.glGetNamedBufferParameteri(id, GL_BUFFER_MAP_LENGTH));
        assertEquals(0, GLShims.glGetNamedBufferParameteri(id, GL_BUFFER_MAP_OFFSET));
        assertEquals(0, GLShims.glGetNamedBufferParameteri(id, GL_BUFFER_IMMUTABLE_STORAGE));
        assertEquals(0, GLShims.glGetNamedBufferParameteri(id, GL_BUFFER_STORAGE_FLAGS));

        int[] intOut = new int[] {-1};
        GLShims.glGetNamedBufferParameteriv(id, GL_BUFFER_SIZE, intOut);
        assertEquals(Integer.MAX_VALUE, intOut[0]);
        IntBuffer intBuffer = IntBuffer.allocate(1);
        GLShims.glGetNamedBufferParameteriv(id, GL_BUFFER_USAGE, intBuffer);
        assertEquals(GL_DYNAMIC_DRAW, intBuffer.get(0));

        long[] longOut = new long[] {-1L};
        GLShims.glGetNamedBufferParameteri64v(id, GL_BUFFER_SIZE, longOut);
        assertEquals(5_000_000_000L, longOut[0]);
        LongBuffer longBuffer = LongBuffer.allocate(1);
        GLShims.glGetNamedBufferParameteri64v(id, GL_BUFFER_SIZE, longBuffer);
        assertEquals(5_000_000_000L, longBuffer.get(0));

        GLShims.glBindBuffer(GL_ARRAY_BUFFER, id);
        assertEquals(Integer.MAX_VALUE, GLShims.glGetBufferParameteri(GL_ARRAY_BUFFER, GL_BUFFER_SIZE));
        int[] classicOut = new int[1];
        GLShims.glGetBufferParameteriv(GL_ARRAY_BUFFER, GL_BUFFER_USAGE, classicOut);
        assertEquals(GL_DYNAMIC_DRAW, classicOut[0]);
        long[] classicLong = new long[1];
        GLShims.glGetBufferParameteri64v(GL_ARRAY_BUFFER, GL_BUFFER_SIZE, classicLong);
        assertEquals(5_000_000_000L, classicLong[0]);
        LongBuffer classicLongBuffer = LongBuffer.allocate(1);
        GLShims.glGetBufferParameteri64v(GL_ARRAY_BUFFER, GL_BUFFER_SIZE, classicLongBuffer);
        assertEquals(5_000_000_000L, classicLongBuffer.get(0));

        buffer.immutable = true;
        buffer.storageFlags = GL_MAP_READ_BIT | GL_MAP_WRITE_BIT
            | GL_MAP_PERSISTENT_BIT | GL_DYNAMIC_STORAGE_BIT;
        assertEquals(1, GLShims.glGetNamedBufferParameteri(id, GL_BUFFER_IMMUTABLE_STORAGE));
        assertEquals(1, namedParam64(id, GL_BUFFER_IMMUTABLE_STORAGE));
        assertEquals(buffer.storageFlags,
            GLShims.glGetNamedBufferParameteri(id, GL_BUFFER_STORAGE_FLAGS));
        assertEquals(buffer.storageFlags,
            namedParam64(id, GL_BUFFER_STORAGE_FLAGS));
        assertEquals(GL_READ_WRITE, GLShims.glGetNamedBufferParameteri(id, GL_BUFFER_ACCESS));
        assertEquals(3, GLShims.glGetNamedBufferParameteri(id, GL_BUFFER_ACCESS_FLAGS));

        buffer.storageFlags = GL_MAP_READ_BIT;
        assertEquals(GL_READ_ONLY, GLShims.glGetNamedBufferParameteri(id, GL_BUFFER_ACCESS));
        assertEquals(1, GLShims.glGetNamedBufferParameteri(id, GL_BUFFER_ACCESS_FLAGS));
        buffer.storageFlags = GL_MAP_WRITE_BIT;
        assertEquals(GL_WRITE_ONLY, GLShims.glGetNamedBufferParameteri(id, GL_BUFFER_ACCESS));
        assertEquals(2, GLShims.glGetNamedBufferParameteri(id, GL_BUFFER_ACCESS_FLAGS));

        GLShims.glGetNamedBufferParameteri(id, 0x1234);
        assertEquals(GLError.INVALID_ENUM, GLError.pop());
        GLShims.glGetNamedBufferParameteri64v(id, 0x1234, new long[1]);
        assertEquals(GLError.INVALID_ENUM, GLError.pop());
        GLShims.glGetNamedBufferParameteri(0, GL_BUFFER_SIZE);
        assertEquals(GLError.INVALID_OPERATION, GLError.pop());
        GLShims.glGetNamedBufferParameteri(9999, GL_BUFFER_SIZE);
        assertEquals(GLError.INVALID_VALUE, GLError.pop());
        GLShims.glGetNamedBufferParameteri64v(0, GL_BUFFER_SIZE, new long[1]);
        assertEquals(GLError.INVALID_OPERATION, GLError.pop());
        GLShims.glGetNamedBufferParameteri64v(9999, GL_BUFFER_SIZE, new long[1]);
        assertEquals(GLError.INVALID_VALUE, GLError.pop());
        assertEquals(0, this.emulation.getBufferParameteri(GL_ARRAY_BUFFER, null, GL_BUFFER_SIZE));
        assertEquals(GLError.INVALID_OPERATION, GLError.pop());
        assertEquals(0L, this.emulation.getBufferParameteri64(GL_ARRAY_BUFFER, null, GL_BUFFER_SIZE));
        assertEquals(GLError.INVALID_OPERATION, GLError.pop());
        GLShims.glBindBuffer(GL_ARRAY_BUFFER, 0);
        GLShims.glGetBufferParameteri(GL_ARRAY_BUFFER, GL_BUFFER_SIZE);
        assertEquals(GLError.INVALID_OPERATION, GLError.pop());
        GLError.clear();
    }

    @Test
    void clearBufferSubDataWritesPatternAndValidates() {
        CompatBuffer buffer = GlTestSupport.seedBuffer(this.emulation, 16);
        ByteBuffer mirror = buffer.mirrorView(0, 16);
        assertNotNull(mirror);
        for (int i = 0; i < 16; ++i) {
            mirror.put(i, (byte) 0xAA);
        }
        byte[] pattern = new byte[] {0x11, 0x22, 0x33, 0x44};

        this.emulation.clearBufferSubData(
            buffer, GL_RGBA8, 4, 8, GL_RGBA, GL_UNSIGNED_BYTE,
            ByteBuffer.wrap(pattern));
        assertEquals(GLError.NO_ERROR, GLError.pop());
        assertArrayEquals(
            new byte[] {
                (byte) 0xAA, (byte) 0xAA, (byte) 0xAA, (byte) 0xAA,
                0x11, 0x22, 0x33, 0x44, 0x11, 0x22, 0x33, 0x44,
                (byte) 0xAA, (byte) 0xAA, (byte) 0xAA, (byte) 0xAA},
            bytes(mirror, 0, 16));

        // Null data clears to zero.
        this.emulation.clearBufferSubData(
            buffer, GL_RGBA8, 0, 4, GL_RGBA, GL_UNSIGNED_BYTE, null);
        assertEquals(GLError.NO_ERROR, GLError.pop());
        assertArrayEquals(new byte[] {0, 0, 0, 0}, bytes(mirror, 0, 4));

        // Zero-size clear leaves the range untouched.
        for (int i = 0; i < 16; ++i) {
            mirror.put(i, (byte) 0x55);
        }
        byte[] beforeZeroSize = bytes(mirror, 0, 16);
        this.emulation.clearBufferSubData(
            buffer, GL_RGBA8, 4, 0, GL_RGBA, GL_UNSIGNED_BYTE, ByteBuffer.wrap(pattern));
        assertEquals(GLError.NO_ERROR, GLError.pop());
        assertArrayEquals(beforeZeroSize, bytes(mirror, 0, 16));
        assertEquals((byte) 0x55, mirror.get(4));

        // Validation: null buffer, unbacked buffer, invalid ranges.
        this.emulation.clearBufferSubData(
            null, GL_RGBA8, 0, 4, GL_RGBA, GL_UNSIGNED_BYTE, null);
        assertEquals(GLError.INVALID_VALUE, GLError.pop());
        CompatBuffer unbacked = this.emulation.buffer(this.emulation.genBuffer());
        unbacked.byteSize = 16;
        this.emulation.clearBufferSubData(
            unbacked, GL_RGBA8, 0, 4, GL_RGBA, GL_UNSIGNED_BYTE, null);
        assertEquals(GLError.INVALID_VALUE, GLError.pop());
        this.emulation.clearBufferSubData(
            buffer, GL_RGBA8, -1, 4, GL_RGBA, GL_UNSIGNED_BYTE, null);
        assertEquals(GLError.INVALID_VALUE, GLError.pop());
        this.emulation.clearBufferSubData(
            buffer, GL_RGBA8, 0, -1, GL_RGBA, GL_UNSIGNED_BYTE, null);
        assertEquals(GLError.INVALID_VALUE, GLError.pop());
        this.emulation.clearBufferSubData(
            buffer, GL_RGBA8, 17, 4, GL_RGBA, GL_UNSIGNED_BYTE, null);
        assertEquals(GLError.INVALID_VALUE, GLError.pop());
        this.emulation.clearBufferSubData(
            buffer, GL_RGBA8, 14, 4, GL_RGBA, GL_UNSIGNED_BYTE, null);
        assertEquals(GLError.INVALID_VALUE, GLError.pop());

        // Named and classic shims.
        GLShims.glClearNamedBufferSubData(
            0, GL_RGBA8, 0, 4, GL_RGBA, GL_UNSIGNED_BYTE, (ByteBuffer) null);
        assertEquals(GLError.INVALID_OPERATION, GLError.pop());
        GLShims.glClearNamedBufferSubData(
            9999, GL_RGBA8, 0, 4, GL_RGBA, GL_UNSIGNED_BYTE, (ByteBuffer) null);
        assertEquals(GLError.INVALID_VALUE, GLError.pop());

        GLShims.glClearNamedBufferSubData(
            buffer.id, GL_RGBA8, 0, 4, GL_RGBA, GL_UNSIGNED_BYTE,
            new int[] {0x44332211});
        assertEquals(GLError.NO_ERROR, GLError.pop());
        assertArrayEquals(new byte[] {0x11, 0x22, 0x33, 0x44}, bytes(mirror, 0, 4));

        GLShims.glClearNamedBufferData(
            buffer.id, GL_RGBA8, GL_RGBA, GL_UNSIGNED_BYTE,
            ByteBuffer.wrap(new byte[] {0x77, 0x66, 0x55, 0x44}));
        assertEquals(GLError.NO_ERROR, GLError.pop());
        for (int i = 0; i < 16; i += 4) {
            assertArrayEquals(
                new byte[] {0x77, 0x66, 0x55, 0x44}, bytes(mirror, i, 4));
        }
        GLShims.glClearNamedBufferData(
            0, GL_RGBA8, GL_RGBA, GL_UNSIGNED_BYTE, (ByteBuffer) null);
        assertEquals(GLError.INVALID_OPERATION, GLError.pop());
        GLShims.glClearNamedBufferData(
            9999, GL_RGBA8, GL_RGBA, GL_UNSIGNED_BYTE, (ByteBuffer) null);
        assertEquals(GLError.INVALID_VALUE, GLError.pop());

        GLShims.glClearBufferData(
            GL_ARRAY_BUFFER, GL_RGBA8, GL_RGBA, GL_UNSIGNED_BYTE, (ByteBuffer) null);
        assertEquals(GLError.INVALID_OPERATION, GLError.pop());
        GLShims.glBindBuffer(GL_ARRAY_BUFFER, buffer.id);
        GLShims.glClearBufferData(
            GL_ARRAY_BUFFER, GL_RGBA8, GL_RGBA, GL_UNSIGNED_BYTE,
            ByteBuffer.wrap(new byte[] {0x01, 0x02, 0x03, 0x04}));
        assertEquals(GLError.NO_ERROR, GLError.pop());
        assertArrayEquals(new byte[] {0x01, 0x02, 0x03, 0x04}, bytes(mirror, 12, 4));
        GLShims.glClearBufferSubData(
            GL_ARRAY_BUFFER, GL_RGBA8, 2, 2, GL_RGBA, GL_UNSIGNED_BYTE,
            ByteBuffer.wrap(new byte[] {0x09, 0x08, 0x07, 0x06}));
        assertEquals(GLError.NO_ERROR, GLError.pop());
        assertArrayEquals(new byte[] {0x09, 0x08, 0x01, 0x02}, bytes(mirror, 2, 4));

        // Chunked clear across the 64 KiB internal buffer boundary.
        CompatBuffer large = GlTestSupport.seedBuffer(this.emulation, 70_000);
        ByteBuffer largeMirror = large.mirrorView(0, 70_000);
        assertNotNull(largeMirror);
        for (int i = 0; i < 70_000; ++i) {
            largeMirror.put(i, (byte) 0x7F);
        }
        this.emulation.clearBufferSubData(
            large, GL_RGBA8, 0, 70_000, GL_RGBA, GL_UNSIGNED_BYTE,
            ByteBuffer.wrap(new byte[] {0x11, 0x22, 0x33, 0x44}));
        assertEquals(GLError.NO_ERROR, GLError.pop());
        assertArrayEquals(new byte[] {0x11, 0x22, 0x33, 0x44}, bytes(largeMirror, 0, 4));
        assertArrayEquals(
            new byte[] {0x11, 0x22, 0x33, 0x44}, bytes(largeMirror, 65_536, 4));
        assertArrayEquals(
            new byte[] {0x11, 0x22, 0x33, 0x44}, bytes(largeMirror, 69_996, 4));
        GLError.clear();
    }

    @Test
    void mirrorAndStagedCopyHelpersValidateRanges() {
        CompatBuffer buffer = new CompatBuffer(1);
        buffer.allocateMirror(0);
        assertNull(buffer.mirror);
        buffer.allocateMirror(-4);
        assertNull(buffer.mirror);
        buffer.allocateMirror((long) Integer.MAX_VALUE + 1L);
        assertNull(buffer.mirror);

        buffer.allocateMirror(8);
        assertNotNull(buffer.mirror);
        assertEquals(8, buffer.mirror.capacity());
        assertEquals(ByteOrder.nativeOrder(), buffer.mirror.order());
        assertEquals(0, buffer.mirror.get(0));

        ByteBuffer view = buffer.mirrorView(2, 3);
        assertNotNull(view);
        assertEquals(3, view.capacity());
        assertEquals(ByteOrder.nativeOrder(), view.order());
        view.put(0, (byte) 0x5A);
        assertEquals((byte) 0x5A, buffer.mirror.get(2));

        assertNull(buffer.mirrorView(-1, 2));
        assertNull(buffer.mirrorView(0, 0));
        assertNull(buffer.mirrorView(0, -1));
        assertNull(buffer.mirrorView(9, 1));
        assertNull(buffer.mirrorView(6, 3));

        CompatBuffer empty = new CompatBuffer(2);
        assertNull(empty.mirrorView(0, 1));

        ByteBuffer staged = ByteBuffer.allocateDirect(8).order(ByteOrder.LITTLE_ENDIAN);
        for (int i = 0; i < 8; ++i) {
            staged.put(i, (byte) i);
        }
        buffer.stagedCopySource = staged;
        ByteBuffer copy = buffer.stagedCopyView(2, 4);
        assertNotNull(copy);
        assertEquals(4, copy.capacity());
        assertEquals(ByteOrder.nativeOrder(), copy.order());
        assertEquals((byte) 2, copy.get(0));
        assertEquals((byte) 5, copy.get(3));
        assertNull(buffer.stagedCopyView(-1, 2));
        assertNull(buffer.stagedCopyView(0, 0));
        assertNull(buffer.stagedCopyView(0, -1));
        assertNull(buffer.stagedCopyView(9, 1));
        assertNull(buffer.stagedCopyView(6, 3));
        buffer.stagedCopySource = null;
        assertNull(buffer.stagedCopyView(0, 1));

        GlTestSupport.TestGpuBuffer backend = new GlTestSupport.TestGpuBuffer(
            com.mojang.blaze3d.buffers.GpuBuffer.USAGE_COPY_SRC, 8);
        buffer.buffer = backend;
        buffer.byteSize = 8;
        buffer.immutable = true;
        buffer.storageFlags = GL_MAP_READ_BIT;
        buffer.stagedCopySource = staged;
        buffer.clearStorage();
        assertTrue(backend.closed);
        assertNull(buffer.buffer);
        assertEquals(0L, buffer.byteSize);
        assertFalse(buffer.immutable);
        assertEquals(0, buffer.storageFlags);
        assertNull(buffer.mirror);
        assertNull(buffer.stagedCopySource);
    }

    private static long namedParam64(int buffer, int pname) {
        long[] out = new long[1];
        GLShims.glGetNamedBufferParameteri64v(buffer, pname, out);
        return out[0];
    }

    private static byte[] bytes(ByteBuffer buffer, int offset, int length) {
        byte[] result = new byte[length];
        ByteBuffer duplicate = buffer.duplicate();
        duplicate.position(offset);
        duplicate.get(result);
        return result;
    }
}
