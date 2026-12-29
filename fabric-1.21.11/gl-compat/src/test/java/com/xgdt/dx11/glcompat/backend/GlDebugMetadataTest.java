package com.xgdt.dx11.glcompat.backend;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.xgdt.dx11.dx11.GlCompatService.ActiveAttributeInfo;
import com.xgdt.dx11.dx11.GlCompatService.ActiveUniformInfo;
import com.xgdt.dx11.dx11.GlCompatService.UniformBlockInfo;
import com.xgdt.dx11.dx11.ProgramHandleFixture;
import com.xgdt.dx11.glcompat.shim.GLShims;
import com.xgdt.dx11.glcompat.state.GLError;
import java.lang.ref.Reference;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.IntBuffer;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.lwjgl.PointerBuffer;
import org.lwjgl.system.MemoryUtil;

/**
 * Debug output, object labels, debug groups/markers and program
 * reflection metadata entry points.
 */
class GlDebugMetadataTest {
    private static final int GL_TEXTURE = 0x1702;

    private static final int GL_DEBUG_SOURCE_API = 0x8246;
    private static final int GL_DEBUG_SOURCE_APPLICATION = 0x824A;
    private static final int GL_DEBUG_TYPE_ERROR = 0x824C;
    private static final int GL_DEBUG_TYPE_OTHER = 0x8251;
    private static final int GL_DEBUG_TYPE_MARKER = 0x8268;
    private static final int GL_DEBUG_SEVERITY_HIGH = 0x9146;
    private static final int GL_DEBUG_SEVERITY_MEDIUM = 0x9147;
    private static final int GL_DEBUG_SEVERITY_LOW = 0x9148;
    private static final int GL_DEBUG_SEVERITY_NOTIFICATION = 0x826B;
    private static final int GL_DONT_CARE = 0x1100;
    private static final int GL_DEBUG_CALLBACK_FUNCTION = 0x8244;
    private static final int GL_DEBUG_CALLBACK_USER_PARAM = 0x8245;
    private static final int GL_MAX_LABEL_LENGTH = 0x82FC;

    private static final int GL_FLOAT = 0x1406;
    private static final int GL_INT = 0x1404;
    private static final int GL_FLOAT_VEC2 = 0x8B50;
    private static final int GL_FLOAT_VEC4 = 0x8B52;
    private static final int GL_FLOAT_MAT4 = 0x8B5C;
    private static final int GL_SAMPLER_2D = 0x8B5E;

    private static final int GL_UNIFORM_TYPE = 0x8A37;
    private static final int GL_UNIFORM_SIZE = 0x8A38;
    private static final int GL_UNIFORM_NAME_LENGTH = 0x8A39;
    private static final int GL_UNIFORM_BLOCK_INDEX = 0x8A3A;
    private static final int GL_UNIFORM_OFFSET = 0x8A3B;
    private static final int GL_UNIFORM_ARRAY_STRIDE = 0x8A3C;
    private static final int GL_UNIFORM_MATRIX_STRIDE = 0x8A3D;
    private static final int GL_UNIFORM_IS_ROW_MAJOR = 0x8A3E;
    private static final int GL_UNIFORM_ATOMIC_COUNTER_BUFFER_INDEX = 0x92DA;
    private static final int GL_UNIFORM_LOCATION = 0x930E;

    private static final int GL_UNIFORM_BLOCK_BINDING = 0x8A3F;
    private static final int GL_UNIFORM_BLOCK_DATA_SIZE = 0x8A40;
    private static final int GL_UNIFORM_BLOCK_NAME_LENGTH = 0x8A41;
    private static final int GL_UNIFORM_BLOCK_ACTIVE_UNIFORMS = 0x8A42;
    private static final int GL_UNIFORM_BLOCK_ACTIVE_UNIFORM_INDICES = 0x8A43;
    private static final int GL_UNIFORM_BLOCK_REFERENCED_BY_VERTEX_SHADER = 0x8A44;
    private static final int GL_UNIFORM_BLOCK_REFERENCED_BY_GEOMETRY_SHADER = 0x8A45;
    private static final int GL_UNIFORM_BLOCK_REFERENCED_BY_FRAGMENT_SHADER = 0x8A46;
    private static final int GL_UNIFORM_BLOCK_REFERENCED_BY_COMPUTE_SHADER = 0x90EC;

    private GlEmulation emulation;

    @BeforeEach
    void setUp() {
        this.emulation = GlEmulation.get();
        GLShims.glDebugMessageCallback(null, 0L);
        this.emulation.resetForTest();
        GLError.clear();
    }

    @AfterEach
    void tearDown() {
        GLShims.glDebugMessageCallback(null, 0L);
        this.emulation.resetForTest();
        GLError.clear();
    }

    @Test
    void debugCallbackPointerQueriesAndClear() {
        GLShims.glDebugMessageCallback(null, 0xCAFEBABEL);
        assertEquals(0L, GLShims.glGetPointer(GL_DEBUG_CALLBACK_FUNCTION));
        assertEquals(0xCAFEBABEL, GLShims.glGetPointer(GL_DEBUG_CALLBACK_USER_PARAM));
        assertFalse(GLShims.glGetBoolean(GL_DEBUG_CALLBACK_FUNCTION));
        assertTrue(GLShims.glGetBoolean(GL_DEBUG_CALLBACK_USER_PARAM));

        try {
            GLShims.glDebugMessageCallback(
                (source, type, id, severity, length, message, userParam) -> {}, 0x1234L);
            long address = GLShims.glGetPointer(GL_DEBUG_CALLBACK_FUNCTION);
            assertNotEquals(0L, address);
            assertEquals(0x1234L, GLShims.glGetPointer(GL_DEBUG_CALLBACK_USER_PARAM));
            assertTrue(GLShims.glGetBoolean(GL_DEBUG_CALLBACK_FUNCTION));
            assertTrue(GLShims.glGetBoolean(GL_DEBUG_CALLBACK_USER_PARAM));

            PointerBuffer pointer = PointerBuffer.allocateDirect(2);
            pointer.put(0, 0L);
            pointer.put(1, 0L);
            GLShims.glGetPointerv(GL_DEBUG_CALLBACK_FUNCTION, pointer);
            assertEquals(address, pointer.get(0));
            assertEquals(0, pointer.position());
            GLShims.glGetPointerv(GL_DEBUG_CALLBACK_USER_PARAM, pointer);
            assertEquals(0x1234L, pointer.get(0));
            GLShims.glGetPointerv(GL_DEBUG_CALLBACK_USER_PARAM, null);
            assertError(GLError.NO_ERROR);

            GLShims.glDebugMessageCallback(
                (source, type, id, severity, length, message, userParam) -> {}, 0x5678L);
            assertNotEquals(0L, GLShims.glGetPointer(GL_DEBUG_CALLBACK_FUNCTION));
            assertEquals(0x5678L, GLShims.glGetPointer(GL_DEBUG_CALLBACK_USER_PARAM));
            GLShims.glDebugMessageCallback(null, 0x9999L);
            assertEquals(0L, GLShims.glGetPointer(GL_DEBUG_CALLBACK_FUNCTION));
            assertEquals(0x9999L, GLShims.glGetPointer(GL_DEBUG_CALLBACK_USER_PARAM));
            assertFalse(GLShims.glGetBoolean(GL_DEBUG_CALLBACK_FUNCTION));
        } finally {
            GLShims.glDebugMessageCallback(null, 0L);
        }

        assertEquals(0L, GLShims.glGetPointer(0x1234));
        assertError(GLError.INVALID_ENUM);
        PointerBuffer pointer = PointerBuffer.allocateDirect(1);
        GLShims.glGetPointerv(0x1234, pointer);
        assertError(GLError.INVALID_ENUM);
    }

    @Test
    void debugMessageControlFiltersLastMatchAndClone() {
        GLShims.glDebugMessageControl(0, GL_DEBUG_TYPE_MARKER, GL_DEBUG_SEVERITY_NOTIFICATION, 1, true);
        assertError(GLError.INVALID_ENUM);
        GLShims.glDebugMessageControl(
            GL_DEBUG_SOURCE_APPLICATION, 0, GL_DEBUG_SEVERITY_NOTIFICATION, 1, true);
        assertError(GLError.INVALID_ENUM);
        GLShims.glDebugMessageControl(
            GL_DEBUG_SOURCE_APPLICATION, GL_DEBUG_TYPE_MARKER, 0, 1, true);
        assertError(GLError.INVALID_ENUM);
        assertTrue(this.emulation.debugControls().isEmpty());

        GLShims.glDebugMessageControl(
            GL_DEBUG_SOURCE_APPLICATION, GL_DEBUG_TYPE_MARKER,
            GL_DEBUG_SEVERITY_NOTIFICATION, 7, false);
        assertEquals(1, this.emulation.debugControls().size());
        GlEmulation.DebugControl first = this.emulation.debugControls().get(0);
        assertEquals(7, first.ids()[0]);
        assertFalse(first.enabled());

        IntBuffer ids = IntBuffer.wrap(new int[] {1, 2, 3});
        ids.position(1);
        GLShims.glDebugMessageControl(
            GL_DEBUG_SOURCE_API, GL_DEBUG_TYPE_ERROR, GL_DEBUG_SEVERITY_HIGH, ids, true);
        assertEquals(1, ids.position());
        GlEmulation.DebugControl second = this.emulation.debugControls().get(1);
        assertArrayEquals(new int[] {2, 3}, second.ids());
        assertTrue(second.enabled());

        GLShims.glDebugMessageControl(
            GL_DEBUG_SOURCE_API, GL_DEBUG_TYPE_ERROR, GL_DEBUG_SEVERITY_HIGH,
            (IntBuffer) null, true);
        assertEquals(0, this.emulation.debugControls().get(2).ids().length);
        GLShims.glDebugMessageControl(
            GL_DEBUG_SOURCE_API, GL_DEBUG_TYPE_ERROR, GL_DEBUG_SEVERITY_HIGH,
            IntBuffer.allocate(0), true);
        assertEquals(0, this.emulation.debugControls().get(3).ids().length);
        GLShims.glDebugMessageControl(
            GL_DEBUG_SOURCE_API, GL_DEBUG_TYPE_ERROR, GL_DEBUG_SEVERITY_HIGH,
            (int[]) null, true);
        assertEquals(0, this.emulation.debugControls().get(4).ids().length);

        int[] callerIds = {4, 5};
        GLShims.glDebugMessageControl(
            GL_DEBUG_SOURCE_API, GL_DEBUG_TYPE_OTHER, GL_DEBUG_SEVERITY_LOW, callerIds, true);
        callerIds[0] = 9;
        assertArrayEquals(new int[] {4, 5}, this.emulation.debugControls().get(5).ids());

        // Last matching control wins.
        GLShims.glDebugMessageControl(
            GL_DONT_CARE, GL_DONT_CARE, GL_DONT_CARE, new int[0], false);
        assertFalse(this.emulation.debugMessageEnabled(
            GL_DEBUG_SOURCE_APPLICATION, GL_DEBUG_TYPE_MARKER, 1, GL_DEBUG_SEVERITY_NOTIFICATION));
        GLShims.glDebugMessageControl(
            GL_DEBUG_SOURCE_APPLICATION, GL_DEBUG_TYPE_MARKER,
            GL_DEBUG_SEVERITY_NOTIFICATION, 7, true);
        assertTrue(this.emulation.debugMessageEnabled(
            GL_DEBUG_SOURCE_APPLICATION, GL_DEBUG_TYPE_MARKER, 7, GL_DEBUG_SEVERITY_NOTIFICATION));
        assertFalse(this.emulation.debugMessageEnabled(
            GL_DEBUG_SOURCE_APPLICATION, GL_DEBUG_TYPE_MARKER, 8, GL_DEBUG_SEVERITY_NOTIFICATION));
        GLShims.glDebugMessageControl(
            GL_DONT_CARE, GL_DONT_CARE, GL_DONT_CARE, new int[] {7}, false);
        assertFalse(this.emulation.debugMessageEnabled(
            GL_DEBUG_SOURCE_APPLICATION, GL_DEBUG_TYPE_MARKER, 7, GL_DEBUG_SEVERITY_NOTIFICATION));

        GLShims.glDebugMessageControl(
            GL_DONT_CARE, GL_DONT_CARE, GL_DONT_CARE, new int[0], true);
        for (int i = 0; i < 70; ++i) {
            GLShims.glDebugMessageControl(
                GL_DEBUG_SOURCE_APPLICATION, GL_DEBUG_TYPE_MARKER,
                GL_DEBUG_SEVERITY_NOTIFICATION, i, true);
        }
        List<GlEmulation.DebugControl> controls = this.emulation.debugControls();
        assertEquals(64, controls.size());
        assertEquals(6, controls.get(0).ids()[0]);
        assertEquals(69, controls.get(controls.size() - 1).ids()[0]);
        assertTrue(this.emulation.debugMessageEnabled(
            GL_DEBUG_SOURCE_APPLICATION, GL_DEBUG_TYPE_MARKER, 0, GL_DEBUG_SEVERITY_NOTIFICATION));
    }

    @Test
    void debugMessageInsertFilteringTruncationAndForms() {
        GLShims.glDebugMessageInsert(
            GL_DEBUG_SOURCE_APPLICATION, GL_DEBUG_TYPE_MARKER, 5,
            GL_DEBUG_SEVERITY_NOTIFICATION, "hello");
        assertEquals(1, this.emulation.debugMessages().size());
        GlEmulation.DebugMessage message = this.emulation.debugMessages().get(0);
        assertEquals(GL_DEBUG_SOURCE_APPLICATION, message.source());
        assertEquals(GL_DEBUG_TYPE_MARKER, message.type());
        assertEquals(5, message.id());
        assertEquals(GL_DEBUG_SEVERITY_NOTIFICATION, message.severity());
        assertEquals("hello", message.message());

        GLShims.glDebugMessageControl(
            GL_DONT_CARE, GL_DONT_CARE, GL_DONT_CARE, new int[0], false);
        GLShims.glDebugMessageInsert(
            GL_DEBUG_SOURCE_APPLICATION, GL_DEBUG_TYPE_MARKER, 5,
            GL_DEBUG_SEVERITY_NOTIFICATION, "filtered");
        assertEquals(1, this.emulation.debugMessages().size());
        GLShims.glDebugMessageControl(
            GL_DEBUG_SOURCE_APPLICATION, GL_DEBUG_TYPE_MARKER,
            GL_DEBUG_SEVERITY_NOTIFICATION, 5, true);
        GLShims.glDebugMessageInsert(
            GL_DEBUG_SOURCE_APPLICATION, GL_DEBUG_TYPE_MARKER, 5,
            GL_DEBUG_SEVERITY_NOTIFICATION, "allowed");
        assertEquals(2, this.emulation.debugMessages().size());
        assertEquals("allowed", this.emulation.debugMessages().get(1).message());
        GLShims.glDebugMessageInsert(
            GL_DEBUG_SOURCE_APPLICATION, GL_DEBUG_TYPE_MARKER, 6,
            GL_DEBUG_SEVERITY_NOTIFICATION, "other-id");
        assertEquals(2, this.emulation.debugMessages().size());
        GLShims.glDebugMessageControl(
            GL_DONT_CARE, GL_DONT_CARE, GL_DONT_CARE, new int[0], true);

        GLShims.glDebugMessageInsert(
            GL_DEBUG_SOURCE_API, GL_DEBUG_TYPE_ERROR, 9, GL_DEBUG_SEVERITY_HIGH,
            (CharSequence) null);
        assertEquals("", this.emulation.debugMessages().get(2).message());
        GLShims.glDebugMessageInsertARB(
            GL_DEBUG_SOURCE_API, GL_DEBUG_TYPE_ERROR, 9, GL_DEBUG_SEVERITY_HIGH,
            "arb-message");
        assertEquals("arb-message", this.emulation.debugMessages().get(3).message());
        GLShims.glDebugMessageInsert(
            GL_DEBUG_SOURCE_API, GL_DEBUG_TYPE_ERROR, 9, GL_DEBUG_SEVERITY_HIGH,
            cString("byte-message"));
        assertEquals("byte-message", this.emulation.debugMessages().get(4).message());
        GLShims.glDebugMessageInsertARB(
            GL_DEBUG_SOURCE_API, GL_DEBUG_TYPE_ERROR, 9, GL_DEBUG_SEVERITY_HIGH,
            cString("arb-bytes"));
        assertEquals("arb-bytes", this.emulation.debugMessages().get(5).message());
        GLShims.glDebugMessageInsert(
            GL_DEBUG_SOURCE_API, GL_DEBUG_TYPE_ERROR, 9, GL_DEBUG_SEVERITY_HIGH,
            (ByteBuffer) null);
        assertEquals("", this.emulation.debugMessages().get(6).message());

        StringBuilder longMessage = new StringBuilder();
        for (int i = 0; i < 1200; ++i) {
            longMessage.append('a');
        }
        GLShims.glDebugMessageInsert(
            GL_DEBUG_SOURCE_API, GL_DEBUG_TYPE_ERROR, 10, GL_DEBUG_SEVERITY_MEDIUM,
            longMessage.toString());
        String stored = this.emulation.debugMessages().get(7).message();
        assertEquals(1024, stored.length());
        assertEquals(longMessage.substring(0, 1024), stored);
    }

    @Test
    void debugMessageLogCapsAt256() {
        for (int i = 0; i < 260; ++i) {
            GLShims.glDebugMessageInsert(
                GL_DEBUG_SOURCE_APPLICATION, GL_DEBUG_TYPE_MARKER, i,
                GL_DEBUG_SEVERITY_NOTIFICATION, "m" + i);
        }
        List<GlEmulation.DebugMessage> messages = this.emulation.debugMessages();
        assertEquals(256, messages.size());
        assertEquals("m4", messages.get(0).message());
        assertEquals(4, messages.get(0).id());
        assertEquals("m259", messages.get(255).message());
        assertEquals(259, messages.get(255).id());
    }

    @Test
    void objectLabelsAndStringWriteSemantics() {
        GLShims.glObjectLabel(0, 5, "bad");
        assertError(GLError.INVALID_ENUM);
        GLShims.glObjectLabel(GL_TEXTURE, 0, "bad");
        assertError(GLError.INVALID_VALUE);
        GLShims.glGetObjectLabel(0, 5);
        assertError(GLError.INVALID_ENUM);
        GLShims.glGetObjectLabel(GL_TEXTURE, 0);
        assertError(GLError.INVALID_VALUE);

        assertEquals("", GLShims.glGetObjectLabel(GL_TEXTURE, 5));
        assertError(GLError.NO_ERROR);

        GLShims.glObjectLabel(GL_TEXTURE, 5, "hello");
        assertEquals("hello", GLShims.glGetObjectLabel(GL_TEXTURE, 5));
        assertEquals("hello", GLShims.glGetObjectLabel(GL_TEXTURE, 5, -1));
        assertEquals("hello", GLShims.glGetObjectLabel(GL_TEXTURE, 5, 32));
        assertEquals("hel", GLShims.glGetObjectLabel(GL_TEXTURE, 5, 3));
        assertEquals("", GLShims.glGetObjectLabel(GL_TEXTURE, 5, 0));
        assertEquals("", GLShims.glGetObjectLabel(GL_TEXTURE, 99));

        GLShims.glLabelObjectEXT(GL_TEXTURE, 6, cString("ext-label"));
        assertEquals("ext-label", GLShims.glGetObjectLabelEXT(GL_TEXTURE, 6, 32));
        GLShims.glObjectLabel(GL_TEXTURE, 6, (ByteBuffer) null);
        assertEquals("", GLShims.glGetObjectLabel(GL_TEXTURE, 6));
        GLShims.glObjectLabel(GL_TEXTURE, 6, "x");
        GLShims.glObjectLabel(GL_TEXTURE, 6, (CharSequence) null);
        assertEquals("", GLShims.glGetObjectLabel(GL_TEXTURE, 6));
        GLShims.glObjectLabel(GL_TEXTURE, 6, "x");
        GLShims.glObjectLabel(GL_TEXTURE, 6, "");
        assertEquals("", GLShims.glGetObjectLabel(GL_TEXTURE, 6));

        StringBuilder longLabel = new StringBuilder();
        for (int i = 0; i < 1100; ++i) {
            longLabel.append('L');
        }
        GLShims.glObjectLabel(GL_TEXTURE, 7, longLabel.toString());
        String truncated = GLShims.glGetObjectLabel(GL_TEXTURE, 7);
        assertEquals(1024, truncated.length());
        assertEquals(longLabel.substring(0, 1024), truncated);
        assertEquals(1024, GLShims.glGetObjectLabel(GL_TEXTURE, 7, -1).length());
        assertEquals(1024, GLShims.glGetObjectLabel(GL_TEXTURE, 7, 2000).length());
        assertEquals("LLLLL", GLShims.glGetObjectLabel(GL_TEXTURE, 7, 5));

        // Void forms write UTF-8 + NUL and report the byte count without NUL.
        GLShims.glObjectLabel(GL_TEXTURE, 8, "hello");
        IntBuffer length = IntBuffer.allocate(1);
        length.put(0, -1);
        ByteBuffer destination = ByteBuffer.allocate(8);
        GLShims.glGetObjectLabel(GL_TEXTURE, 8, length, destination);
        assertEquals(5, length.get(0));
        assertEquals(0, length.position());
        assertEquals(0, destination.position());
        assertArrayEquals(
            new byte[] {'h', 'e', 'l', 'l', 'o', 0}, bytes(destination, 0, 6));

        ByteBuffer small = ByteBuffer.allocate(4);
        int[] lengthArray = {-1};
        GLShims.glGetObjectLabel(GL_TEXTURE, 8, lengthArray, small);
        assertEquals(3, lengthArray[0]);
        assertArrayEquals(new byte[] {'h', 'e', 'l', 0}, bytes(small, 0, 4));

        IntBuffer zeroLength = IntBuffer.allocate(1);
        zeroLength.put(0, -1);
        GLShims.glGetObjectLabel(GL_TEXTURE, 8, zeroLength, null);
        assertEquals(0, zeroLength.get(0));
        ByteBuffer empty = ByteBuffer.allocate(0);
        GLShims.glGetObjectLabel(GL_TEXTURE, 8, zeroLength, empty);
        assertEquals(0, zeroLength.get(0));

        GLShims.glLabelObjectEXT(GL_TEXTURE, 8, "ext");
        GLShims.glGetObjectLabelEXT(GL_TEXTURE, 8, length, destination);
        assertEquals(3, length.get(0));
        assertArrayEquals(new byte[] {'e', 'x', 't', 0}, bytes(destination, 0, 4));
        GLShims.glGetObjectLabelEXT(GL_TEXTURE, 8, lengthArray, small);
        assertEquals(3, lengthArray[0]);

        GLShims.glObjectLabel(GL_TEXTURE, 9, "éx");
        ByteBuffer utf8 = ByteBuffer.allocate(8);
        GLShims.glGetObjectLabel(GL_TEXTURE, 9, lengthArray, utf8);
        assertEquals(3, lengthArray[0]);
        assertArrayEquals(
            new byte[] {(byte) 0xC3, (byte) 0xA9, 'x', 0}, bytes(utf8, 0, 4));
        ByteBuffer utf8Tight = ByteBuffer.allocate(3);
        GLShims.glGetObjectLabel(GL_TEXTURE, 9, lengthArray, utf8Tight);
        assertEquals(2, lengthArray[0]);
        assertArrayEquals(
            new byte[] {(byte) 0xC3, (byte) 0xA9, 0}, bytes(utf8Tight, 0, 3));

        GLShims.glGetObjectLabel(GL_TEXTURE, 999, length, destination);
        assertEquals(0, length.get(0));
        assertEquals(0, destination.get(0));

        // Pointer labels are validated in the backend.
        this.emulation.labelObjectPtr(0L, "bad");
        assertError(GLError.INVALID_VALUE);
        assertEquals("", this.emulation.getObjectPtrLabel(0L));
        assertError(GLError.INVALID_VALUE);
        this.emulation.labelObjectPtr(0x1234L, "ptr-label");
        assertEquals("ptr-label", this.emulation.getObjectPtrLabel(0x1234L));
        this.emulation.labelObjectPtr(0x1234L, "");
        assertEquals("", this.emulation.getObjectPtrLabel(0x1234L));
    }

    @Test
    void debugGroupsAndMarkers() {
        GLShims.glPopDebugGroup();
        assertError(GLError.STACK_UNDERFLOW);
        GLShims.glPopGroupMarkerEXT();
        assertError(GLError.STACK_UNDERFLOW);
        assertEquals(0, this.emulation.debugGroupDepth());

        GLShims.glPushDebugGroup(0, 1, "bad");
        assertError(GLError.INVALID_ENUM);
        GLShims.glPushDebugGroup(-1, 1, "bad");
        assertError(GLError.INVALID_ENUM);
        assertEquals(0, this.emulation.debugGroupDepth());

        GLShims.glPushDebugGroup(GL_DEBUG_SOURCE_APPLICATION, 1, "group");
        assertEquals(1, this.emulation.debugGroupDepth());
        GLShims.glPushDebugGroup(
            GL_DEBUG_SOURCE_APPLICATION, 2, cString("byte-group"));
        assertEquals(2, this.emulation.debugGroupDepth());
        GLShims.glPushDebugGroup(
            GL_DEBUG_SOURCE_APPLICATION, 3, (CharSequence) null);
        assertEquals(3, this.emulation.debugGroupDepth());
        GLShims.glPopDebugGroup();
        assertEquals(2, this.emulation.debugGroupDepth());

        GLShims.glPushGroupMarkerEXT("marker");
        assertEquals(3, this.emulation.debugGroupDepth());
        GLShims.glPushGroupMarkerEXT(cString("byte-marker"));
        assertEquals(4, this.emulation.debugGroupDepth());
        GLShims.glPopGroupMarkerEXT();
        assertEquals(3, this.emulation.debugGroupDepth());
        GLShims.glPopDebugGroup();
        GLShims.glPopDebugGroup();
        GLShims.glPopDebugGroup();
        assertEquals(0, this.emulation.debugGroupDepth());
        GLShims.glPopDebugGroup();
        assertError(GLError.STACK_UNDERFLOW);

        GLShims.glInsertEventMarkerEXT("event");
        GlEmulation.DebugMessage message = this.emulation.debugMessages().get(0);
        assertEquals(GL_DEBUG_SOURCE_APPLICATION, message.source());
        assertEquals(GL_DEBUG_TYPE_MARKER, message.type());
        assertEquals(0, message.id());
        assertEquals(GL_DEBUG_SEVERITY_NOTIFICATION, message.severity());
        assertEquals("event", message.message());
        GLShims.glInsertEventMarkerEXT(cString("byte-event"));
        assertEquals("byte-event", this.emulation.debugMessages().get(1).message());
        GLShims.glInsertEventMarkerEXT((CharSequence) null);
        assertEquals("", this.emulation.debugMessages().get(2).message());
        GLShims.glInsertEventMarkerEXT((ByteBuffer) null);
        assertEquals("", this.emulation.debugMessages().get(3).message());
    }

    @Test
    void activeUniformAndAttributeMetadata() {
        int program = createFixtureProgram();

        IntBuffer size = IntBuffer.allocate(2);
        size.position(1);
        size.put(1, -1);
        IntBuffer type = IntBuffer.allocate(2);
        type.position(1);
        type.put(1, -1);
        assertEquals("u_time", GLShims.glGetActiveUniform(program, 0, size, type));
        assertEquals(1, size.get(1));
        assertEquals(1, size.position());
        assertEquals(GL_FLOAT, type.get(1));
        assertEquals(1, type.position());

        assertEquals("u_t", GLShims.glGetActiveUniform(program, 0, 3, size, type));
        assertEquals("", GLShims.glGetActiveUniform(program, 0, 0, size, type));
        assertEquals("u_time", GLShims.glGetActiveUniform(program, 0, -1, size, type));
        assertEquals("", GLShims.glGetActiveUniform(program, 99, size, type));
        assertError(GLError.INVALID_VALUE);
        assertEquals("", GLShims.glGetActiveUniform(9999, 0, size, type));
        assertError(GLError.INVALID_VALUE);
        IntBuffer missingSize = IntBuffer.allocate(1);
        missingSize.put(0, -1);
        IntBuffer missingType = IntBuffer.allocate(1);
        missingType.put(0, -1);
        assertEquals("", GLShims.glGetActiveUniform(program, 99, missingSize, missingType));
        assertError(GLError.INVALID_VALUE);
        assertEquals(-1, missingSize.get(0));
        assertEquals(-1, missingType.get(0));

        IntBuffer length = IntBuffer.allocate(1);
        length.put(0, -1);
        IntBuffer voidSize = IntBuffer.allocate(1);
        IntBuffer voidType = IntBuffer.allocate(1);
        ByteBuffer name = ByteBuffer.allocate(32);
        GLShims.glGetActiveUniform(program, 1, length, voidSize, voidType, name);
        assertEquals(16, length.get(0));
        assertEquals(1, voidSize.get(0));
        assertEquals(GL_FLOAT_VEC4, voidType.get(0));
        assertEquals("Globals.lightDir", cStringText(name, 0));
        assertEquals(0, name.get(16));
        assertEquals(0, length.position());
        assertEquals(0, name.position());

        int[] intLength = {-1};
        int[] intSize = {-1};
        int[] intType = {-1};
        ByteBuffer intName = ByteBuffer.allocate(32);
        GLShims.glGetActiveUniform(
            program, 3, intLength, intSize, intType, intName);
        assertEquals(12, intLength[0]);
        assertEquals(4, intSize[0]);
        assertEquals(GL_FLOAT, intType[0]);
        assertEquals("u_weights[0]", cStringText(intName, 0));

        ByteBuffer smallName = ByteBuffer.allocate(4);
        GLShims.glGetActiveUniform(
            program, 0, length, voidSize, voidType, smallName);
        assertEquals(3, length.get(0));
        assertEquals("u_t", cStringText(smallName, 0));
        assertEquals(0, smallName.get(3));

        GLShims.glGetActiveUniform(
            program, 99, length, voidSize, voidType, name);
        assertError(GLError.INVALID_VALUE);
        assertEquals(0, length.get(0));
        assertEquals(0, voidSize.get(0));
        assertEquals(0, voidType.get(0));

        assertEquals("u_time", GLShims.glGetActiveUniformName(program, 0));
        assertEquals("u_t", GLShims.glGetActiveUniformName(program, 0, 3));
        assertEquals("", GLShims.glGetActiveUniformName(program, 0, 0));
        assertEquals("u_time", GLShims.glGetActiveUniformName(program, 0, -1));
        assertEquals("", GLShims.glGetActiveUniformName(program, 99));
        assertError(GLError.INVALID_VALUE);
        ByteBuffer uniformName = ByteBuffer.allocate(16);
        GLShims.glGetActiveUniformName(program, 0, length, uniformName);
        assertEquals(6, length.get(0));
        assertEquals("u_time", cStringText(uniformName, 0));
        GLShims.glGetActiveUniformName(program, 0, intLength, intName);
        assertEquals(6, intLength[0]);
        assertEquals("u_time", cStringText(intName, 0));
        GLShims.glGetActiveUniformName(program, 99, length, uniformName);
        assertError(GLError.INVALID_VALUE);
        assertEquals(0, length.get(0));

        // Active attributes use the same 4-argument and void shapes.
        IntBuffer attribSize = IntBuffer.allocate(1);
        IntBuffer attribType = IntBuffer.allocate(1);
        assertEquals("a_position", GLShims.glGetActiveAttrib(program, 0, attribSize, attribType));
        assertEquals(1, attribSize.get(0));
        assertEquals(GL_FLOAT, attribType.get(0));
        assertEquals("a_p", GLShims.glGetActiveAttrib(program, 0, 3, attribSize, attribType));
        assertEquals("", GLShims.glGetActiveAttrib(program, 0, 0, attribSize, attribType));
        assertEquals("a_position", GLShims.glGetActiveAttrib(program, 0, -1, attribSize, attribType));
        assertEquals("a_uv", GLShims.glGetActiveAttrib(program, 1, attribSize, attribType));
        assertEquals(GL_FLOAT_VEC2, attribType.get(0));
        assertEquals("", GLShims.glGetActiveAttrib(program, 99, attribSize, attribType));
        assertError(GLError.INVALID_VALUE);
        assertEquals("", GLShims.glGetActiveAttrib(9999, 0, attribSize, attribType));
        assertError(GLError.INVALID_VALUE);

        GLShims.glGetActiveAttrib(program, 1, length, voidSize, voidType, name);
        assertEquals(4, length.get(0));
        assertEquals(1, voidSize.get(0));
        assertEquals(GL_FLOAT_VEC2, voidType.get(0));
        assertEquals("a_uv", cStringText(name, 0));
        GLShims.glGetActiveAttrib(program, 0, intLength, intSize, intType, intName);
        assertEquals(10, intLength[0]);
        assertEquals(1, intSize[0]);
        assertEquals(GL_FLOAT, intType[0]);
        assertEquals("a_position", cStringText(intName, 0));
        ByteBuffer smallAttrib = ByteBuffer.allocate(4);
        GLShims.glGetActiveAttrib(program, 0, length, voidSize, voidType, smallAttrib);
        assertEquals(3, length.get(0));
        assertEquals("a_p", cStringText(smallAttrib, 0));
        GLShims.glGetActiveAttrib(program, 99, length, voidSize, voidType, name);
        assertError(GLError.INVALID_VALUE);
        assertEquals(0, length.get(0));
        assertEquals(0, voidSize.get(0));
        assertEquals(0, voidType.get(0));

        // Uniform block names.
        assertEquals("Globals", GLShims.glGetActiveUniformBlockName(program, 0));
        assertEquals("EmptyBlock", GLShims.glGetActiveUniformBlockName(program, 1));
        assertEquals("Glo", GLShims.glGetActiveUniformBlockName(program, 0, 3));
        assertEquals("", GLShims.glGetActiveUniformBlockName(program, 0, 0));
        assertEquals("Globals", GLShims.glGetActiveUniformBlockName(program, 0, -1));
        assertEquals("", GLShims.glGetActiveUniformBlockName(program, 5));
        assertError(GLError.INVALID_VALUE);
        assertEquals("", GLShims.glGetActiveUniformBlockName(9999, 0));
        assertError(GLError.INVALID_VALUE);
        ByteBuffer blockName = ByteBuffer.allocate(16);
        GLShims.glGetActiveUniformBlockName(program, 0, length, blockName);
        assertEquals(7, length.get(0));
        assertEquals("Globals", cStringText(blockName, 0));
        GLShims.glGetActiveUniformBlockName(program, 0, intLength, intName);
        assertEquals(7, intLength[0]);
        assertEquals("Globals", cStringText(intName, 0));
        ByteBuffer smallBlock = ByteBuffer.allocate(4);
        GLShims.glGetActiveUniformBlockName(program, 0, length, smallBlock);
        assertEquals(3, length.get(0));
        assertEquals("Glo", cStringText(smallBlock, 0));
        GLShims.glGetActiveUniformBlockName(program, 5, length, blockName);
        assertError(GLError.INVALID_VALUE);
        assertEquals(0, length.get(0));
    }

    @Test
    void uniformBlockQueriesAndBindings() {
        int program = createFixtureProgram();

        assertEquals(0, GLShims.glGetUniformBlockIndex(program, "Globals"));
        assertEquals(1, GLShims.glGetUniformBlockIndex(program, "EmptyBlock"));
        assertEquals(-1, GLShims.glGetUniformBlockIndex(program, "Missing"));
        assertEquals(-1, GLShims.glGetUniformBlockIndex(program, (CharSequence) null));
        assertEquals(0, GLShims.glGetUniformBlockIndex(program, cString("Globals")));
        assertEquals(-1, GLShims.glGetUniformBlockIndex(program, (ByteBuffer) null));
        assertEquals(-1, GLShims.glGetUniformBlockIndex(9999, "Globals"));
        assertError(GLError.INVALID_VALUE);
        assertEquals(-1, GLShims.glGetUniformBlockIndex(9999, cString("Globals")));
        assertError(GLError.INVALID_VALUE);

        GLShims.glUniformBlockBinding(program, 0, 3);
        assertError(GLError.NO_ERROR);
        assertEquals(3, GLShims.glGetActiveUniformBlocki(
            program, 0, GL_UNIFORM_BLOCK_BINDING));
        assertEquals(0, GLShims.glGetActiveUniformBlocki(
            program, 1, GL_UNIFORM_BLOCK_BINDING));
        GLShims.glUniformBlockBinding(9999, 0, 2);
        assertError(GLError.INVALID_VALUE);
        GLShims.glUniformBlockBinding(program, -1, 2);
        assertError(GLError.INVALID_VALUE);
        GLShims.glUniformBlockBinding(program, 2, 2);
        assertError(GLError.INVALID_VALUE);
        assertEquals(3, GLShims.glGetActiveUniformBlocki(
            program, 0, GL_UNIFORM_BLOCK_BINDING));

        assertEquals(64, GLShims.glGetActiveUniformBlocki(
            program, 0, GL_UNIFORM_BLOCK_DATA_SIZE));
        assertEquals(8, GLShims.glGetActiveUniformBlocki(
            program, 0, GL_UNIFORM_BLOCK_NAME_LENGTH));
        assertEquals(2, GLShims.glGetActiveUniformBlocki(
            program, 0, GL_UNIFORM_BLOCK_ACTIVE_UNIFORMS));
        assertEquals(1, GLShims.glGetActiveUniformBlocki(
            program, 0, GL_UNIFORM_BLOCK_REFERENCED_BY_VERTEX_SHADER));
        assertEquals(0, GLShims.glGetActiveUniformBlocki(
            program, 0, GL_UNIFORM_BLOCK_REFERENCED_BY_GEOMETRY_SHADER));
        assertEquals(1, GLShims.glGetActiveUniformBlocki(
            program, 0, GL_UNIFORM_BLOCK_REFERENCED_BY_FRAGMENT_SHADER));
        assertEquals(0, GLShims.glGetActiveUniformBlocki(
            program, 0, GL_UNIFORM_BLOCK_REFERENCED_BY_COMPUTE_SHADER));
        assertEquals(0, GLShims.glGetActiveUniformBlocki(
            program, 0, GL_UNIFORM_BLOCK_ACTIVE_UNIFORM_INDICES));
        assertEquals(0, GLShims.glGetActiveUniformBlocki(
            program, 1, GL_UNIFORM_BLOCK_ACTIVE_UNIFORMS));
        assertEquals(0, GLShims.glGetActiveUniformBlocki(
            program, 1, GL_UNIFORM_BLOCK_REFERENCED_BY_VERTEX_SHADER));
        assertEquals(1, GLShims.glGetActiveUniformBlocki(
            program, 1, GL_UNIFORM_BLOCK_REFERENCED_BY_FRAGMENT_SHADER));
        GLShims.glGetActiveUniformBlocki(program, 0, 0x1234);
        assertError(GLError.INVALID_ENUM);
        assertEquals(0, GLShims.glGetActiveUniformBlocki(9999, 0, GL_UNIFORM_BLOCK_DATA_SIZE));
        assertError(GLError.INVALID_VALUE);
        assertEquals(0, GLShims.glGetActiveUniformBlocki(program, 5, GL_UNIFORM_BLOCK_DATA_SIZE));
        assertError(GLError.INVALID_VALUE);

        int[] scalar = {-1};
        GLShims.glGetActiveUniformBlockiv(
            program, 0, GL_UNIFORM_BLOCK_DATA_SIZE, scalar);
        assertEquals(64, scalar[0]);
        IntBuffer scalarBuffer = IntBuffer.allocate(2);
        scalarBuffer.position(1);
        scalarBuffer.put(1, -1);
        GLShims.glGetActiveUniformBlockiv(
            program, 0, GL_UNIFORM_BLOCK_DATA_SIZE, scalarBuffer);
        assertEquals(64, scalarBuffer.get(1));
        assertEquals(1, scalarBuffer.position());

        int[] indices = {-1, -1, -1};
        GLShims.glGetActiveUniformBlockiv(
            program, 0, GL_UNIFORM_BLOCK_ACTIVE_UNIFORM_INDICES, indices);
        assertError(GLError.NO_ERROR);
        assertArrayEquals(new int[] {1, 2, -1}, indices);
        IntBuffer indexBuffer = IntBuffer.allocate(1);
        indexBuffer.put(0, -1);
        GLShims.glGetActiveUniformBlockiv(
            program, 0, GL_UNIFORM_BLOCK_ACTIVE_UNIFORM_INDICES, indexBuffer);
        assertEquals(1, indexBuffer.get(0));
        assertEquals(0, indexBuffer.position());
        IntBuffer twoIndices = IntBuffer.allocate(3);
        twoIndices.put(0, -1);
        twoIndices.put(1, -1);
        twoIndices.put(2, -1);
        GLShims.glGetActiveUniformBlockiv(
            program, 0, GL_UNIFORM_BLOCK_ACTIVE_UNIFORM_INDICES, twoIndices);
        assertEquals(1, twoIndices.get(0));
        assertEquals(2, twoIndices.get(1));
        assertEquals(-1, twoIndices.get(2));

        // Empty blocks produce no indices and no error.
        int[] emptyIndices = {-1, -1};
        GLShims.glGetActiveUniformBlockiv(
            program, 1, GL_UNIFORM_BLOCK_ACTIVE_UNIFORM_INDICES, emptyIndices);
        assertError(GLError.NO_ERROR);
        assertArrayEquals(new int[] {-1, -1}, emptyIndices);
        IntBuffer emptyBuffer = IntBuffer.allocate(2);
        emptyBuffer.put(0, -1);
        emptyBuffer.put(1, -1);
        GLShims.glGetActiveUniformBlockiv(
            program, 1, GL_UNIFORM_BLOCK_ACTIVE_UNIFORM_INDICES, emptyBuffer);
        assertError(GLError.NO_ERROR);
        assertEquals(-1, emptyBuffer.get(0));
        assertEquals(-1, emptyBuffer.get(1));

        GLShims.glGetActiveUniformBlockiv(
            9999, 0, GL_UNIFORM_BLOCK_ACTIVE_UNIFORM_INDICES, new int[] {-1});
        assertError(GLError.INVALID_VALUE);
        GLShims.glGetActiveUniformBlockiv(
            program, 5, GL_UNIFORM_BLOCK_ACTIVE_UNIFORM_INDICES, new int[] {-1});
        assertError(GLError.INVALID_VALUE);
        GLShims.glGetActiveUniformBlockiv(
            program, 0, GL_UNIFORM_BLOCK_ACTIVE_UNIFORM_INDICES, (int[]) null);
        GLShims.glGetActiveUniformBlockiv(
            program, 0, GL_UNIFORM_BLOCK_DATA_SIZE, (IntBuffer) null);
        assertError(GLError.NO_ERROR);
    }

    @Test
    void activeUniformIndexQueriesAndValidation() {
        int program = createFixtureProgram();

        assertEquals(GL_FLOAT, GLShims.glGetActiveUniformsi(program, 0, GL_UNIFORM_TYPE));
        assertEquals(1, GLShims.glGetActiveUniformsi(program, 0, GL_UNIFORM_SIZE));
        assertEquals(7, GLShims.glGetActiveUniformsi(program, 0, GL_UNIFORM_NAME_LENGTH));
        assertEquals(-1, GLShims.glGetActiveUniformsi(program, 0, GL_UNIFORM_BLOCK_INDEX));
        assertEquals(-1, GLShims.glGetActiveUniformsi(program, 0, GL_UNIFORM_OFFSET));
        assertEquals(-1, GLShims.glGetActiveUniformsi(program, 0, GL_UNIFORM_ARRAY_STRIDE));
        assertEquals(-1, GLShims.glGetActiveUniformsi(program, 0, GL_UNIFORM_MATRIX_STRIDE));
        assertEquals(0, GLShims.glGetActiveUniformsi(program, 0, GL_UNIFORM_IS_ROW_MAJOR));
        assertEquals(-1, GLShims.glGetActiveUniformsi(
            program, 0, GL_UNIFORM_ATOMIC_COUNTER_BUFFER_INDEX));
        assertEquals(0, GLShims.glGetActiveUniformsi(program, 0, GL_UNIFORM_LOCATION));

        assertEquals(GL_FLOAT_MAT4, GLShims.glGetActiveUniformsi(program, 2, GL_UNIFORM_TYPE));
        assertEquals(0, GLShims.glGetActiveUniformsi(program, 2, GL_UNIFORM_BLOCK_INDEX));
        assertEquals(16, GLShims.glGetActiveUniformsi(program, 2, GL_UNIFORM_OFFSET));
        assertEquals(0, GLShims.glGetActiveUniformsi(program, 2, GL_UNIFORM_ARRAY_STRIDE));
        assertEquals(16, GLShims.glGetActiveUniformsi(program, 2, GL_UNIFORM_MATRIX_STRIDE));
        assertEquals(1, GLShims.glGetActiveUniformsi(program, 2, GL_UNIFORM_IS_ROW_MAJOR));
        assertEquals(15, GLShims.glGetActiveUniformsi(program, 2, GL_UNIFORM_NAME_LENGTH));
        assertEquals(-1, GLShims.glGetActiveUniformsi(program, 2, GL_UNIFORM_LOCATION));

        assertEquals(4, GLShims.glGetActiveUniformsi(program, 3, GL_UNIFORM_SIZE));
        assertEquals(13, GLShims.glGetActiveUniformsi(program, 3, GL_UNIFORM_NAME_LENGTH));
        assertEquals(1, GLShims.glGetActiveUniformsi(program, 3, GL_UNIFORM_LOCATION));
        assertEquals(GL_SAMPLER_2D, GLShims.glGetActiveUniformsi(program, 4, GL_UNIFORM_TYPE));
        assertEquals(2, GLShims.glGetActiveUniformsi(program, 4, GL_UNIFORM_LOCATION));

        GLShims.glGetActiveUniformsi(program, 0, 0x1234);
        assertError(GLError.INVALID_ENUM);
        assertEquals(0, GLShims.glGetActiveUniformsi(9999, 0, GL_UNIFORM_TYPE));
        assertError(GLError.INVALID_VALUE);
        assertEquals(0, GLShims.glGetActiveUniformsi(program, 99, GL_UNIFORM_TYPE));
        assertError(GLError.INVALID_VALUE);

        int[] uniformIndices = {0, 1, 2};
        int[] types = {-1, -1, -1};
        GLShims.glGetActiveUniformsiv(program, uniformIndices, GL_UNIFORM_TYPE, types);
        assertArrayEquals(new int[] {GL_FLOAT, GL_FLOAT_VEC4, GL_FLOAT_MAT4}, types);
        int[] offsets = {-1, -1, -1};
        GLShims.glGetActiveUniformsiv(program, uniformIndices, GL_UNIFORM_OFFSET, offsets);
        assertArrayEquals(new int[] {-1, 0, 16}, offsets);

        IntBuffer indexBuffer = IntBuffer.wrap(new int[] {0, 2});
        IntBuffer output = IntBuffer.allocate(3);
        output.position(1);
        output.put(1, -1);
        output.put(2, -1);
        GLShims.glGetActiveUniformsiv(
            program, indexBuffer, GL_UNIFORM_OFFSET, output);
        assertEquals(0, indexBuffer.position());
        assertEquals(1, output.position());
        assertEquals(-1, output.get(1));
        assertEquals(16, output.get(2));

        assertEquals(0, GLShims.glGetUniformIndices(program, "u_time"));
        assertEquals(3, GLShims.glGetUniformIndices(program, "u_weights"));
        assertEquals(3, GLShims.glGetUniformIndices(program, "u_weights[0]"));
        assertEquals(4, GLShims.glGetUniformIndices(program, "u_tex"));
        assertEquals(-1, GLShims.glGetUniformIndices(program, "missing"));
        assertEquals(-1, GLShims.glGetUniformIndices(program, (CharSequence) null));
        assertEquals(-1, GLShims.glGetUniformIndices(9999, "u_time"));
        assertError(GLError.INVALID_VALUE);
        assertEquals(-1, this.emulation.getUniformIndex(program, null));
        assertEquals(-1, this.emulation.getUniformIndex(program, ""));
        assertError(GLError.NO_ERROR);

        CharSequence[] names = {"u_time", null, "u_weights", "missing"};
        IntBuffer nameIndices = IntBuffer.allocate(3);
        nameIndices.put(0, -1);
        nameIndices.put(1, -1);
        nameIndices.put(2, -1);
        GLShims.glGetUniformIndices(program, names, nameIndices);
        assertEquals(0, nameIndices.get(0));
        assertEquals(-1, nameIndices.get(1));
        assertEquals(3, nameIndices.get(2));
        assertEquals(0, nameIndices.position());
        IntBuffer shortIndices = IntBuffer.allocate(1);
        shortIndices.put(0, -1);
        GLShims.glGetUniformIndices(program, names, shortIndices);
        assertEquals(0, shortIndices.get(0));
        GLShims.glGetUniformIndices(program, (CharSequence[]) null, nameIndices);
        GLShims.glGetUniformIndices(program, names, (IntBuffer) null);

        ByteBuffer[] keepAlive = new ByteBuffer[] {
            cString("u_time"), cString("missing"), cString("u_weights")
        };
        PointerBuffer pointerNames = PointerBuffer.allocateDirect(4);
        pointerNames.put(MemoryUtil.memAddress(keepAlive[0]));
        pointerNames.put(MemoryUtil.memAddress(keepAlive[1]));
        pointerNames.put(MemoryUtil.memAddress(keepAlive[2]));
        pointerNames.put(0L);
        pointerNames.flip();
        int[] pointerIndices = {-1, -1, -1, -1};
        GLShims.glGetUniformIndices(program, pointerNames, pointerIndices);
        assertArrayEquals(new int[] {0, -1, 3, -1}, pointerIndices);
        IntBuffer pointerIndexBuffer = IntBuffer.allocate(2);
        pointerIndexBuffer.put(0, -1);
        pointerIndexBuffer.put(1, -1);
        GLShims.glGetUniformIndices(program, pointerNames, pointerIndexBuffer);
        assertEquals(0, pointerIndexBuffer.get(0));
        assertEquals(-1, pointerIndexBuffer.get(1));
        assertEquals(0, pointerIndexBuffer.position());
        GLShims.glGetUniformIndices(program, null, pointerIndices);
        GLShims.glGetUniformIndices(program, pointerNames, (IntBuffer) null);
        Reference.reachabilityFence(keepAlive);

        // Backend array validation for glGetActiveUniformsiv.
        this.emulation.getActiveUniformsiv(
            program, null, 0, GL_UNIFORM_TYPE, new int[1], 0);
        assertError(GLError.INVALID_VALUE);
        this.emulation.getActiveUniformsiv(
            program, new int[] {0}, 0, GL_UNIFORM_TYPE, null, 0);
        assertError(GLError.INVALID_VALUE);
        this.emulation.getActiveUniformsiv(
            program, new int[] {0}, -1, GL_UNIFORM_TYPE, new int[1], 0);
        assertError(GLError.INVALID_VALUE);
        this.emulation.getActiveUniformsiv(
            program, new int[] {0}, 1, GL_UNIFORM_TYPE, new int[1], -1);
        assertError(GLError.INVALID_VALUE);
        this.emulation.getActiveUniformsiv(
            program, new int[] {0}, 2, GL_UNIFORM_TYPE, new int[2], 0);
        assertError(GLError.INVALID_VALUE);
        this.emulation.getActiveUniformsiv(
            program, new int[] {0}, 1, GL_UNIFORM_TYPE, new int[1], 1);
        assertError(GLError.INVALID_VALUE);
    }

    @Test
    void uniformScratchReadbackAndWriteRoundtrip() {
        int program = createFixtureProgram();
        assertEquals(0, GLShims.glGetUniformLocation(program, "u_time"));
        assertEquals(16, GLShims.glGetUniformLocation(program, "u_color"));
        assertEquals(1_000_000, GLShims.glGetUniformLocation(program, "u_tex"));
        assertEquals(-1, GLShims.glGetUniformLocation(program, "missing"));
        assertEquals(-1, GLShims.glGetUniformLocation(9999, "u_time"));
        assertError(GLError.INVALID_VALUE);
        assertEquals(0, GLShims.glGetUniformLocation(program, cString("u_time")));
        assertEquals(-1, GLShims.glGetUniformLocation(program, cString("missing")));
        assertError(GLError.NO_ERROR);

        GLShims.glUseProgram(program);
        GLShims.glUniform1i(0, 0x11223344);
        assertEquals(0x11223344, GLShims.glGetUniformi(program, 0));
        assertEquals(Float.intBitsToFloat(0x11223344), GLShims.glGetUniformf(program, 0), 0.0f);
        GLShims.glUniform1i(-1, 5);
        assertEquals(0x11223344, GLShims.glGetUniformi(program, 0));
        GLShims.glUniform1i(1_000_000, 3);
        assertEquals(3, this.emulation.program(program).samplerUnits.get("u_tex"));
        GLShims.glUniform1i(1_000_001, 4);
        assertEquals(3, this.emulation.program(program).samplerUnits.get("u_tex"));
        assertEquals(0, GLShims.glGetUniformi(program, 1_000_000));
        assertEquals(0, GLShims.glGetUniformi(program, -1));
        assertEquals(0, GLShims.glGetUniformi(9999, 0));
        assertEquals(0, GLShims.glGetUniformi(program, 252));
        assertEquals(0, GLShims.glGetUniformi(program, 254));
        assertError(GLError.INVALID_OPERATION);
        assertEquals(0, GLShims.glGetUniformi(program, 256));
        assertError(GLError.INVALID_OPERATION);

        CompatProgram compat = this.emulation.program(program);
        this.emulation.uniformBytes(compat, 300, new byte[] {1, 2, 3, 4}, 4);
        assertTrue(compat.uniformScratch.length >= 304);
        assertTrue(compat.uniformBytes >= 304);
        assertTrue(compat.uniformDirty);
        assertEquals(0x04030201, GLShims.glGetUniformi(program, 300));
        assertEquals(Float.intBitsToFloat(0x04030201), GLShims.glGetUniformf(program, 300), 0.0f);

        int fresh = this.emulation.createProgram();
        this.emulation.program(fresh).linked = true;
        assertEquals(256, this.emulation.program(fresh).uniformScratch.length);
        assertEquals(0, GLShims.glGetUniformi(fresh, 252));
        assertEquals(0, GLShims.glGetUniformi(fresh, 253));
        assertError(GLError.INVALID_OPERATION);
        GLShims.glUseProgram(0);
    }

    private int createFixtureProgram() {
        int programId = this.emulation.createProgram();
        CompatProgram program = this.emulation.program(programId);
        program.linked = true;
        List<ActiveUniformInfo> activeUniforms = List.of(
            new ActiveUniformInfo("u_time", GL_FLOAT, 1, -1, -1, 0, 0, false, 0),
            new ActiveUniformInfo(
                "Globals.lightDir", GL_FLOAT_VEC4, 1, 0, 0, 0, 0, false, -1),
            new ActiveUniformInfo(
                "Globals.matrix", GL_FLOAT_MAT4, 1, 0, 16, 0, 16, true, -1),
            new ActiveUniformInfo("u_weights[0]", GL_FLOAT, 4, -1, -1, 0, 0, false, 1),
            new ActiveUniformInfo("u_tex", GL_SAMPLER_2D, 1, -1, -1, 0, 0, false, 2));
        List<ActiveAttributeInfo> activeAttributes = List.of(
            new ActiveAttributeInfo("a_position", GL_FLOAT, 1),
            new ActiveAttributeInfo("a_uv", GL_FLOAT_VEC2, 1));
        List<UniformBlockInfo> uniformBlocks = List.of(
            new UniformBlockInfo(0, "Globals", 64, true, true, false),
            new UniformBlockInfo(1, "EmptyBlock", 16, false, true, false));
        program.handle = ProgramHandleFixture.create(
            programId,
            List.of("a_position", "a_uv"),
            Map.of("u_time", 0),
            Map.of("u_color", 16),
            List.of("u_tex"),
            List.of("Globals", "EmptyBlock"),
            activeUniforms,
            activeAttributes,
            uniformBlocks);
        program.uniformBlockNames.add("Globals");
        program.uniformBlockNames.add("EmptyBlock");
        program.attributeLocations.put("a_position", 0);
        program.attributeLocations.put("a_uv", 1);
        return programId;
    }

    private static void assertError(int expected) {
        assertEquals(expected, GLError.pop());
    }

    private static ByteBuffer cString(String text) {
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        ByteBuffer buffer = ByteBuffer.allocateDirect(bytes.length + 1);
        buffer.put(bytes);
        buffer.put((byte) 0);
        buffer.flip();
        return buffer;
    }

    private static String cStringText(ByteBuffer buffer, int offset) {
        ByteBuffer source = buffer.duplicate();
        int length = 0;
        while (offset + length < source.limit()
            && source.get(offset + length) != 0) {
            ++length;
        }
        byte[] bytes = new byte[length];
        source.position(offset);
        source.get(bytes);
        return new String(bytes, StandardCharsets.UTF_8);
    }

    private static byte[] bytes(ByteBuffer buffer, int offset, int length) {
        byte[] result = new byte[length];
        ByteBuffer duplicate = buffer.duplicate();
        duplicate.position(offset);
        duplicate.get(result);
        return result;
    }
}
