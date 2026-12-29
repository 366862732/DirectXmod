package com.xgdt.dx11.glcompat.backend;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.xgdt.dx11.glcompat.shim.GLShims;
import com.xgdt.dx11.glcompat.state.GLError;
import java.nio.FloatBuffer;
import java.nio.IntBuffer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Query and scalar-state entry points: glGetBoolean/glGetPointer,
 * indexed draw-buffer and blend queries, glGetIntegeri/glGetInteger64i
 * (uniform/indirect buffer bindings, VAO binding state), glGetVertexAttribi,
 * texture parameter queries including the border-colour conversion and
 * swizzle vector forms, glGetFloati_v / glViewportIndexedf and
 * glBlendEquationSeparate.
 */
class GlQueryStateTest {
    private static final int GL_TEXTURE_2D = 0x0DE1;
    private static final int GL_UNIFORM_BUFFER = 0x8A11;
    private static final int GL_DRAW_INDIRECT_BUFFER = 0x8F3F;
    private static final int GL_ARRAY_BUFFER = 0x8892;
    private static final int GL_DRAW_BUFFER = 0x0C01;
    private static final int GL_DRAW_BUFFER0 = 0x8825;
    private static final int GL_COLOR_ATTACHMENT0 = 0x8CE0;
    private static final int GL_NONE = 0;
    private static final int GL_BLEND_SRC_RGB = 0x80C9;
    private static final int GL_BLEND_DST_RGB = 0x80C8;
    private static final int GL_BLEND_SRC_ALPHA = 0x80CB;
    private static final int GL_BLEND_DST_ALPHA = 0x80CA;
    private static final int GL_BLEND_EQUATION_RGB = 0x8009;
    private static final int GL_BLEND_EQUATION_ALPHA = 0x883D;
    private static final int GL_FUNC_ADD = 0x8006;
    private static final int GL_FUNC_SUBTRACT = 0x800A;
    private static final int GL_FUNC_REVERSE_SUBTRACT = 0x800B;
    private static final int GL_ONE = 1;
    private static final int GL_ZERO = 0;
    private static final int GL_TEXTURE_BORDER_COLOR = 0x1004;
    private static final int GL_TEXTURE_SWIZZLE_RGBA = 0x8E46;
    private static final int GL_TEXTURE_SWIZZLE_R = 0x8E42;
    private static final int GL_TEXTURE_MIN_FILTER = 0x2801;
    private static final int GL_TEXTURE_LOD_BIAS = 0x8501;
    private static final int GL_FLOAT = 0x1406;
    private static final int GL_LINEAR = 0x2601;
    private static final int GL_RED = 0x1903;
    private static final int GL_GREEN = 0x1904;
    private static final int GL_VIEWPORT = 0x0BA2;
    private static final int GL_DEPTH_RANGE = 0x0B70;
    private static final int GL_BLEND_COLOR = 0x8005;
    private static final int GL_COLOR_CLEAR_VALUE = 0x0C22;
    private static final int GL_SCISSOR_BOX = 0x0C10;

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
    void booleanAndPointerQueriesCoverDebugCallbackState() {
        assertEquals(1024, GLShims.glGetInteger(0x82FC));
        assertTrue(GLShims.glGetBoolean(0x82FC), "non-zero integer query is true");
        assertFalse(GLShims.glGetBoolean(0x8244));
        assertEquals(0L, GLShims.glGetPointer(0x8244));
        assertEquals(0L, GLShims.glGetPointer(0x8245));

        GLShims.glDebugMessageCallback(null, 0xCAFEBABEL);
        assertEquals(0L, GLShims.glGetPointer(0x8244), "null callback clears the function pointer");
        assertEquals(0xCAFEBABEL, GLShims.glGetPointer(0x8245));
        assertFalse(GLShims.glGetBoolean(0x8244));
        assertTrue(GLShims.glGetBoolean(0x8245));

        this.emulation.setDebugCallback(0x12345678L, 0L);
        assertEquals(0x12345678L, GLShims.glGetPointer(0x8244));
        assertTrue(GLShims.glGetBoolean(0x8244));
        assertEquals(GLError.NO_ERROR, GLError.pop());

        assertEquals(0L, GLShims.glGetPointer(0x1234));
        assertEquals(GLError.INVALID_ENUM, GLError.pop());
        GLError.clear();
        GLShims.glDebugMessageCallback(null, 0L);
    }

    @Test
    void indexedDrawBufferQueriesHonourSlotsAndLegacyNames() {
        assertEquals(GL_COLOR_ATTACHMENT0, GLShims.glGetIntegeri(GL_DRAW_BUFFER, 0));
        assertEquals(GL_NONE, GLShims.glGetIntegeri(GL_DRAW_BUFFER, 1));
        assertEquals(GL_NONE, GLShims.glGetIntegeri(GL_DRAW_BUFFER0 + 1, 0));

        int framebuffer = this.emulation.genFramebuffer();
        this.emulation.drawFboId = framebuffer;
        this.emulation.namedFramebufferDrawBuffers(
            framebuffer, new int[] {GL_COLOR_ATTACHMENT0 + 2, GL_NONE, GL_COLOR_ATTACHMENT0 + 1});

        assertEquals(GL_COLOR_ATTACHMENT0 + 2, GLShims.glGetIntegeri(GL_DRAW_BUFFER, 0));
        assertEquals(GL_NONE, GLShims.glGetIntegeri(GL_DRAW_BUFFER, 1));
        assertEquals(GL_COLOR_ATTACHMENT0 + 1, GLShims.glGetIntegeri(GL_DRAW_BUFFER, 2));
        assertEquals(GL_COLOR_ATTACHMENT0 + 2, GLShims.glGetInteger(GL_DRAW_BUFFER));
        assertEquals(GL_COLOR_ATTACHMENT0 + 1, GLShims.glGetInteger(GL_DRAW_BUFFER0 + 2));

        IntBuffer out = IntBuffer.allocate(1);
        GLShims.glGetIntegeri_v(GL_DRAW_BUFFER, 2, out);
        assertEquals(GL_COLOR_ATTACHMENT0 + 1, out.get(0));

        GLShims.glGetIntegeri(GL_DRAW_BUFFER, CompatFramebuffer.MAX_COLOR_ATTACHMENTS);
        assertEquals(GLError.INVALID_VALUE, GLError.pop());
        GLShims.glGetIntegeri(GL_DRAW_BUFFER, -1);
        assertEquals(GLError.INVALID_VALUE, GLError.pop());
        GLError.clear();
    }

    @Test
    void indexedBlendQueriesFallBackToGlobalState() {
        GLShims.glBlendFuncSeparate(0x0302, 0x0303, 0x0304, 0x0305);
        GLShims.glBlendEquationSeparate(GL_FUNC_SUBTRACT, GL_FUNC_REVERSE_SUBTRACT);
        assertEquals(GL_FUNC_SUBTRACT, GLShims.glGetInteger(GL_BLEND_EQUATION_RGB));
        assertEquals(GL_FUNC_REVERSE_SUBTRACT, GLShims.glGetInteger(GL_BLEND_EQUATION_ALPHA));
        assertEquals(GL_FUNC_SUBTRACT, GLShims.glGetIntegeri(GL_BLEND_EQUATION_RGB, 2));
        assertEquals(GL_FUNC_REVERSE_SUBTRACT, GLShims.glGetIntegeri(GL_BLEND_EQUATION_ALPHA, 3));
        assertEquals(0x0302, GLShims.glGetIntegeri(GL_BLEND_SRC_RGB, 0));
        assertEquals(0x0303, GLShims.glGetIntegeri(GL_BLEND_DST_RGB, 1));
        assertEquals(0x0304, GLShims.glGetIntegeri(GL_BLEND_SRC_ALPHA, 2));
        assertEquals(0x0305, GLShims.glGetIntegeri(GL_BLEND_DST_ALPHA, 3));

        this.emulation.blendFuncSeparatei(1, 0x0300, 0x0301, 0x0306, 0x0307);
        this.emulation.blendEquationSeparatei(1, GL_FUNC_ADD, GL_FUNC_ADD);
        assertEquals(0x0300, GLShims.glGetIntegeri(GL_BLEND_SRC_RGB, 1));
        assertEquals(0x0301, GLShims.glGetIntegeri(GL_BLEND_DST_RGB, 1));
        assertEquals(0x0306, GLShims.glGetIntegeri(GL_BLEND_SRC_ALPHA, 1));
        assertEquals(0x0307, GLShims.glGetIntegeri(GL_BLEND_DST_ALPHA, 1));
        assertEquals(GL_FUNC_ADD, GLShims.glGetIntegeri(GL_BLEND_EQUATION_RGB, 1));
        assertEquals(GL_FUNC_ADD, GLShims.glGetIntegeri(GL_BLEND_EQUATION_ALPHA, 1));
        assertEquals(0x0302, GLShims.glGetIntegeri(GL_BLEND_SRC_RGB, 2),
            "override at slot 1 must not leak into slot 2");

        GLShims.glGetIntegeri(GL_BLEND_SRC_RGB, CompatFramebuffer.MAX_COLOR_ATTACHMENTS);
        assertEquals(GLError.INVALID_VALUE, GLError.pop());
        GLError.clear();
    }

    @Test
    void indexedUniformAndIndirectBufferQueries() {
        int buffer = this.emulation.genBuffer();
        this.emulation.buffer(buffer).byteSize = 512L;

        this.emulation.bindBufferBase(GL_UNIFORM_BUFFER, 2, buffer);
        assertEquals(buffer, GLShims.glGetIntegeri(0x8A28, 2));          // UNIFORM_BUFFER_BINDING
        assertEquals(0L, GLShims.glGetInteger64i(0x8A29, 2));            // UNIFORM_BUFFER_START
        assertEquals(512L, GLShims.glGetInteger64i(0x8A2A, 2));          // UNIFORM_BUFFER_SIZE

        this.emulation.bindBufferRange(GL_UNIFORM_BUFFER, 3, buffer, 64L, 128L);
        assertEquals(buffer, GLShims.glGetIntegeri(0x8A28, 3));
        assertEquals(64L, GLShims.glGetInteger64i(0x8A29, 3));
        assertEquals(128L, GLShims.glGetInteger64i(0x8A2A, 3));

        long[] start = new long[1];
        GLShims.glGetInteger64i_v(0x8A29, 3, start);
        assertEquals(64L, start[0]);
        IntBuffer binding = IntBuffer.allocate(1);
        GLShims.glGetIntegeri_v(0x8A28, 2, binding);
        assertEquals(buffer, binding.get(0));

        GLShims.glGetInteger64i(0x8A29, 16);
        assertEquals(GLError.INVALID_VALUE, GLError.pop());
        GLShims.glGetIntegeri(0x8A28, -1);
        assertEquals(GLError.INVALID_VALUE, GLError.pop());

        this.emulation.bindBuffer(GL_DRAW_INDIRECT_BUFFER, buffer);
        assertEquals(buffer, GLShims.glGetIntegeri(0x8F43, 0));         // DRAW_INDIRECT_BUFFER_BINDING
        assertEquals(0, GLShims.glGetIntegeri(0x8F43, 1));
        assertEquals(buffer, GLShims.glGetInteger(0x8F43));

        GLShims.glGetIntegeri(0x9999, 0);
        assertEquals(GLError.INVALID_ENUM, GLError.pop());
        GLError.clear();
    }

    @Test
    void vertexBindingAndAttribQueriesExposeTheNewModel() {
        int buffer = this.emulation.genBuffer();
        this.emulation.buffer(buffer).byteSize = 4096L;

        int vao = GLShims.glCreateVertexArrays();
        GLShims.glBindVertexArray(vao);
        GLShims.glVertexArrayAttribFormat(vao, 3, 4, GL_FLOAT, true, 12);
        GLShims.glVertexArrayAttribBinding(vao, 3, 1);
        GLShims.glVertexArrayVertexBuffer(vao, 1, buffer, 3_000_000_000L, 16);
        GLShims.glVertexArrayBindingDivisor(vao, 1, 3);
        GLShims.glEnableVertexArrayAttrib(vao, 3);

        assertEquals(1, GLShims.glGetVertexAttribi(3, 0x8622));          // ENABLED
        assertEquals(4, GLShims.glGetVertexAttribi(3, 0x8623));          // SIZE
        assertEquals(GL_FLOAT, GLShims.glGetVertexAttribi(3, 0x8625));     // TYPE
        assertEquals(1, GLShims.glGetVertexAttribi(3, 0x886A));          // NORMALIZED
        assertEquals(0, GLShims.glGetVertexAttribi(3, 0x88FD));          // INTEGER
        assertEquals(16, GLShims.glGetVertexAttribi(3, 0x8624));         // STRIDE (binding)
        assertEquals(3, GLShims.glGetVertexAttribi(3, 0x88FE));          // DIVISOR (binding)
        assertEquals(1, GLShims.glGetVertexAttribi(3, 0x82D4));          // VERTEX_ATTRIB_BINDING
        assertEquals(12, GLShims.glGetVertexAttribi(3, 0x82D5));         // RELATIVE_OFFSET
        assertEquals(buffer, GLShims.glGetVertexAttribi(3, 0x889F));     // ARRAY_BUFFER_BINDING

        assertEquals(1, GLShims.glGetIntegeri(0x8622, 3));
        assertEquals(4, GLShims.glGetIntegeri(0x8623, 3));
        assertEquals(16, GLShims.glGetIntegeri(0x8624, 3));
        assertEquals(GL_FLOAT, GLShims.glGetIntegeri(0x8625, 3));
        assertEquals(1, GLShims.glGetIntegeri(0x886A, 3));
        assertEquals(0, GLShims.glGetIntegeri(0x88FD, 3));
        assertEquals(3, GLShims.glGetIntegeri(0x88FE, 3));
        assertEquals(buffer, GLShims.glGetIntegeri(0x889F, 3));

        assertEquals(3, GLShims.glGetIntegeri(0x82D6, 1));               // VERTEX_BINDING_DIVISOR
        assertEquals(Integer.MAX_VALUE, GLShims.glGetIntegeri(0x82D7, 1));
        assertEquals(3_000_000_000L, GLShims.glGetInteger64i(0x82D7, 1));
        assertEquals(16, GLShims.glGetIntegeri(0x82D8, 1));              // VERTEX_BINDING_STRIDE
        assertEquals(buffer, GLShims.glGetIntegeri(0x8F4F, 1));          // VERTEX_BINDING_BUFFER
        assertEquals(12L, GLShims.glGetVertexAttribLi64(3, 0x82D5));

        IntBuffer out = IntBuffer.allocate(1);
        GLShims.glGetVertexAttribiv(3, 0x8623, out);
        assertEquals(4, out.get(0));
        int[] array = new int[1];
        GLShims.glGetVertexAttribiv(3, 0x88FE, array);
        assertEquals(3, array[0]);

        GLShims.glGetVertexAttribi(3, 0x1234);
        assertEquals(GLError.INVALID_ENUM, GLError.pop());
        GLShims.glGetVertexAttribi(-1, 0x8623);
        assertEquals(GLError.INVALID_VALUE, GLError.pop());
        GLShims.glGetVertexAttribLi64(16, 0x82D5);
        assertEquals(GLError.INVALID_VALUE, GLError.pop());
        GLShims.glGetIntegeri(0x82D7, 16);
        assertEquals(GLError.INVALID_VALUE, GLError.pop());
        GLError.clear();
        GLShims.glBindVertexArray(0);
    }

    @Test
    void textureBorderColorConvertsBothDirections() {
        int texture = this.emulation.genTexture();
        GLShims.glActiveTexture(0x84C0);
        GLShims.glBindTexture(GL_TEXTURE_2D, texture);

        GLShims.glTexParameterfv(
            GL_TEXTURE_2D, GL_TEXTURE_BORDER_COLOR, new float[] {0.25f, 1.5f, -2.0f, 0.5f});
        float[] floats = new float[4];
        GLShims.glGetTexParameterfv(GL_TEXTURE_2D, GL_TEXTURE_BORDER_COLOR, floats);
        assertArrayEquals(new float[] {0.25f, 1.0f, 0.0f, 0.5f}, floats, 1e-6f);
        assertEquals(0.25f, GLShims.glGetTexParameterf(GL_TEXTURE_2D, GL_TEXTURE_BORDER_COLOR));
        assertEquals(0.25f, GLShims.glGetTextureParameterf(texture, GL_TEXTURE_BORDER_COLOR));

        int[] ints = new int[4];
        GLShims.glGetTexParameteriv(GL_TEXTURE_2D, GL_TEXTURE_BORDER_COLOR, ints);
        assertEquals(536870911, ints[0], "(0.25 * 2^32 - 1) / 2 = 536870911");
        assertEquals(2147483647, ints[1], "clamped 1.0 maps to INT_MAX");
        assertEquals(0, ints[2], "clamped 0.0 maps to 0");
        assertEquals(1073741823, ints[3], "(0.5 * 2^32 - 1) / 2 rounds to 1073741823");
        int[] viaDsa = new int[4];
        GLShims.glGetTextureParameteriv(texture, GL_TEXTURE_BORDER_COLOR, viaDsa);
        assertArrayEquals(ints, viaDsa);

        GLShims.glTexParameteriv(
            GL_TEXTURE_2D, GL_TEXTURE_BORDER_COLOR,
            new int[] {0, Integer.MAX_VALUE, -1, 0x3FFFFFFF});
        GLShims.glGetTexParameterfv(GL_TEXTURE_2D, GL_TEXTURE_BORDER_COLOR, floats);
        assertEquals(2.3283064E-10f, floats[0], 1e-12f);
        assertEquals(1.0f, floats[1], 0.0f);
        assertEquals(0.0f, floats[2], 0.0f);
        assertEquals(0.5f, floats[3], 0.0f);
        GLShims.glGetTexParameteriv(GL_TEXTURE_2D, GL_TEXTURE_BORDER_COLOR, ints);
        assertEquals(0, ints[0]);
        assertEquals(Integer.MAX_VALUE, ints[1]);
        assertEquals(0, ints[2]);
        assertEquals(0x3FFFFFFF, ints[3]);
        assertEquals(0, GLShims.glGetTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_BORDER_COLOR));
        assertEquals(2.3283064E-10f, GLShims.glGetTexParameterf(GL_TEXTURE_2D, GL_TEXTURE_BORDER_COLOR),
            1e-12f);

        IntBuffer buffer = IntBuffer.allocate(4);
        GLShims.glGetTexParameteriv(GL_TEXTURE_2D, GL_TEXTURE_BORDER_COLOR, buffer);
        assertEquals(0, buffer.get(0));
        assertEquals(Integer.MAX_VALUE, buffer.get(1));
        assertEquals(0, buffer.get(2));
        assertEquals(0x3FFFFFFF, buffer.get(3));
    }

    @Test
    void textureSwizzleVectorQueriesValidateCounts() {
        int texture = this.emulation.genTexture();
        GLShims.glActiveTexture(0x84C0);
        GLShims.glBindTexture(GL_TEXTURE_2D, texture);

        GLShims.glTexParameteriv(
            GL_TEXTURE_2D, GL_TEXTURE_SWIZZLE_RGBA,
            new int[] {GL_ONE, GL_ZERO, GL_RED, GL_GREEN});
        int[] swizzle = new int[4];
        GLShims.glGetTexParameteriv(GL_TEXTURE_2D, GL_TEXTURE_SWIZZLE_RGBA, swizzle);
        assertArrayEquals(new int[] {GL_ONE, GL_ZERO, GL_RED, GL_GREEN}, swizzle);

        int[] dsa = new int[4];
        GLShims.glGetTextureParameteriv(texture, GL_TEXTURE_SWIZZLE_RGBA, dsa);
        assertArrayEquals(swizzle, dsa);
        assertEquals(GL_ONE, GLShims.glGetTextureParameteri(texture, GL_TEXTURE_SWIZZLE_RGBA),
            "scalar query returns the R component");
        assertEquals(GL_GREEN, GLShims.glGetTextureParameteri(texture, 0x8E45));

        GLShims.glTexParameteriv(GL_TEXTURE_2D, GL_TEXTURE_SWIZZLE_R, new int[] {GL_RED});
        assertEquals(GL_RED, GLShims.glGetTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_SWIZZLE_R));

        // Invalid component leaves the whole vector unchanged.
        GLShims.glTexParameteriv(
            GL_TEXTURE_2D, GL_TEXTURE_SWIZZLE_RGBA,
            new int[] {GL_ONE, 0x1234, GL_RED, GL_GREEN});
        assertEquals(GLError.INVALID_ENUM, GLError.pop());
        GLShims.glGetTexParameteriv(GL_TEXTURE_2D, GL_TEXTURE_SWIZZLE_RGBA, swizzle);
        assertEquals(GL_RED, swizzle[0]);
        assertEquals(GL_ZERO, swizzle[1]);
        assertArrayEquals(new int[] {GL_RED, GL_ZERO, GL_RED, GL_GREEN}, swizzle);

        // Direct backend vector query enforces the four-component minimum.
        int[] small = new int[2];
        this.emulation.getTextureParameteriv(texture, GL_TEXTURE_BORDER_COLOR, small, 0, 2);
        assertEquals(GLError.INVALID_VALUE, GLError.pop());
        this.emulation.getTextureParameteriv(texture, GL_TEXTURE_SWIZZLE_RGBA, null, 0, 4);
        assertEquals(GLError.INVALID_VALUE, GLError.pop());
        int[] values = new int[4];
        this.emulation.getTextureParameteriv(texture, GL_TEXTURE_SWIZZLE_RGBA, values, 0, 4);
        assertArrayEquals(new int[] {GL_RED, GL_ZERO, GL_RED, GL_GREEN}, values);
        assertEquals(GLError.NO_ERROR, GLError.pop());

        this.emulation.getTextureParameteriv(9999, GL_TEXTURE_SWIZZLE_RGBA, values, 0, 4);
        assertEquals(GLError.INVALID_VALUE, GLError.pop());
        assertArrayEquals(new int[] {0, 0, 0, 0}, values, "unknown texture zero-fills the vector");
        GLError.clear();
    }

    @Test
    void textureParameterScalarAndFloatQueriesRoundTrip() {
        int texture = this.emulation.genTexture();
        GLShims.glBindTexture(GL_TEXTURE_2D, texture);
        GLShims.glTextureParameteri(texture, GL_TEXTURE_MIN_FILTER, GL_LINEAR);
        GLShims.glTextureParameterf(texture, GL_TEXTURE_LOD_BIAS, 1.25f);
        assertEquals(GL_LINEAR, GLShims.glGetTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER));
        assertEquals(GL_LINEAR, GLShims.glGetTextureParameteri(texture, GL_TEXTURE_MIN_FILTER));
        assertEquals(1.25f, GLShims.glGetTexParameterf(GL_TEXTURE_2D, GL_TEXTURE_LOD_BIAS), 0.0f);
        assertEquals(1.25f, GLShims.glGetTextureParameterf(texture, GL_TEXTURE_LOD_BIAS), 0.0f);
        assertEquals(1, GLShims.glGetTextureParameteri(texture, GL_TEXTURE_LOD_BIAS),
            "integer query rounds the float state");

        GLShims.glTexParameterf(GL_TEXTURE_2D, GL_TEXTURE_LOD_BIAS, -0.5f);
        assertEquals(-0.5f, GLShims.glGetTextureParameterf(texture, GL_TEXTURE_LOD_BIAS), 0.0f);
        assertEquals(0, GLShims.glGetTextureParameteri(texture, GL_TEXTURE_LOD_BIAS));

        GLShims.glBindTexture(GL_TEXTURE_2D, 0);
        GLShims.glGetTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER);
        assertEquals(GLError.NO_ERROR, GLError.pop());
        GLShims.glGetTextureParameteri(9999, GL_TEXTURE_MIN_FILTER);
        assertEquals(GLError.INVALID_VALUE, GLError.pop());
        GLError.clear();
    }

    @Test
    void floatIndexedQueriesAndViewportIndexed() {
        GLShims.glViewport(1, 2, 300, 200);
        GLShims.glScissor(5, 6, 70, 80);
        this.emulation.blendColor(0.1f, 0.2f, 0.3f, 0.4f);
        GLShims.glClearColor(0.5f, 0.6f, 0.7f, 0.8f);
        this.emulation.depthRangeNear = 0.25;
        this.emulation.depthRangeFar = 0.75;

        float[] viewport = new float[4];
        GLShims.glGetFloati_v(GL_VIEWPORT, 0, viewport);
        assertArrayEquals(new float[] {1.0f, 2.0f, 300.0f, 200.0f}, viewport, 0.0f);
        float[] scissor = new float[4];
        GLShims.glGetFloati_v(GL_SCISSOR_BOX, 0, scissor);
        assertArrayEquals(new float[] {5.0f, 6.0f, 70.0f, 80.0f}, scissor, 0.0f);
        float[] blend = new float[4];
        GLShims.glGetFloati_v(GL_BLEND_COLOR, 0, blend);
        assertArrayEquals(new float[] {0.1f, 0.2f, 0.3f, 0.4f}, blend, 1e-6f);
        float[] clear = new float[4];
        GLShims.glGetFloati_v(GL_COLOR_CLEAR_VALUE, 0, clear);
        assertArrayEquals(new float[] {0.5f, 0.6f, 0.7f, 0.8f}, clear, 1e-6f);
        float[] range = new float[2];
        GLShims.glGetFloati_v(GL_DEPTH_RANGE, 0, range);
        assertArrayEquals(new float[] {0.25f, 0.75f}, range, 1e-6f);

        FloatBuffer buffer = FloatBuffer.allocate(4);
        GLShims.glGetFloati_v(GL_VIEWPORT, 0, buffer);
        assertEquals(1.0f, buffer.get(0));
        assertEquals(300.0f, buffer.get(2));
        assertEquals(300.0f, GLShims.glGetFloati(GL_VIEWPORT, 2));
        assertEquals(0.75f, GLShims.glGetFloati(GL_DEPTH_RANGE, 1));
        GLShims.glGetFloati(GL_VIEWPORT, 4);
        assertEquals(GLError.INVALID_VALUE, GLError.pop());
        GLShims.glGetFloati_v(GL_VIEWPORT, -1, viewport);
        assertEquals(GLError.INVALID_VALUE, GLError.pop());
        GLError.clear();

        GLShims.glViewportIndexedf(0, 10.4f, 20.6f, 640.2f, 480.9f);
        GLShims.glGetFloati_v(GL_VIEWPORT, 0, viewport);
        assertArrayEquals(new float[] {10.0f, 21.0f, 640.0f, 481.0f}, viewport, 0.0f);
        GLShims.glViewportIndexedf(2, 0, 0, 5, 5);
        GLShims.glGetFloati_v(GL_VIEWPORT, 0, viewport);
        assertEquals(640.0f, viewport[2], "only viewport 0 exists; index 2 is ignored");
        GLShims.glViewportIndexedf(-1, 0, 0, 5, 5);
        assertEquals(GLError.INVALID_VALUE, GLError.pop());
        GLError.clear();

        GLShims.glBlendEquationSeparate(GL_FUNC_ADD, GL_FUNC_SUBTRACT);
        assertEquals(GL_FUNC_ADD, this.emulation.getInteger(GL_BLEND_EQUATION_RGB));
        assertEquals(GL_FUNC_SUBTRACT, this.emulation.getInteger(GL_BLEND_EQUATION_ALPHA));
    }
}
