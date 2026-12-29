package com.xgdt.dx11.glcompat.backend;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.xgdt.dx11.glcompat.shim.GLShims;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.nio.ByteBuffer;
import java.nio.DoubleBuffer;
import java.nio.FloatBuffer;
import java.nio.IntBuffer;
import java.nio.LongBuffer;
import java.nio.ShortBuffer;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.lwjgl.opengl.GLCapabilities;
import org.lwjgl.opengl.GLDebugMessageCallbackI;

/**
 * Covers every (method, descriptor) pair GL 4.5 / DSA callers use that
 * could otherwise fall through to the generated stub. Reflection checks all
 * 117 required entry points so none can silently regress to a zero-returning
 * fallback.
 */
class GlApiCoverageTest {
    private static final String REQUIRED_PAIRS = """
        glClearTexImage (IIIILjava/nio/FloatBuffer;)V
glClearTexImage (IIIILjava/nio/IntBuffer;)V
glClearTexImage (IIIILjava/nio/ShortBuffer;)V
glClearTexSubImage (IIIIIIIIIILjava/nio/FloatBuffer;)V
glClearTexSubImage (IIIIIIIIIILjava/nio/IntBuffer;)V
glClearTexSubImage (IIIIIIIIIILjava/nio/ShortBuffer;)V
glCopyImageSubData (IIIIIIIIIIIIIII)V
glDebugMessageInsertARB (IIIILjava/lang/CharSequence;)V
glBlitNamedFramebuffer (IIIIIIIIIIII)V
glCheckNamedFramebufferStatus (II)I
glCopyNamedBufferSubData (IIJJJ)V
glCreateBuffers ()I
glCreateBuffers (Ljava/nio/IntBuffer;)V
glCreateFramebuffers ()I
glCreateFramebuffers (Ljava/nio/IntBuffer;)V
glCreateRenderbuffers ()I
glCreateRenderbuffers (Ljava/nio/IntBuffer;)V
glCreateTextures (I)I
glCreateTextures (ILjava/nio/IntBuffer;)V
glCreateVertexArrays ()I
glDisableVertexArrayAttrib (II)V
glEnableVertexArrayAttrib (II)V
glFlushMappedNamedBufferRange (IJJ)V
glGenerateTextureMipmap (I)V
glGetNamedBufferParameteri (II)I
glGetTextureImage (IIIILjava/nio/ByteBuffer;)V
glGetTextureLevelParameteri (III)I
glGetTextureParameterf (II)F
glGetTextureParameteri (II)I
glMapNamedBufferRange (IJJILjava/nio/ByteBuffer;)Ljava/nio/ByteBuffer;
glNamedBufferData (IJI)V
glNamedBufferData (ILjava/nio/ByteBuffer;I)V
glNamedBufferStorage (IJI)V
glNamedBufferStorage (ILjava/nio/ByteBuffer;I)V
glNamedFramebufferDrawBuffer (II)V
glNamedFramebufferDrawBuffers (I[I)V
glNamedFramebufferReadBuffer (II)V
glNamedFramebufferRenderbuffer (IIII)V
glNamedFramebufferTexture (IIII)V
glNamedFramebufferTextureLayer (IIIII)V
glNamedRenderbufferStorage (IIII)V
glNamedRenderbufferStorageMultisample (IIIII)V
glTextureParameterf (IIF)V
glTextureParameteri (III)V
glTextureParameteriv (IILjava/nio/IntBuffer;)V
glTextureStorage1D (IIII)V
glTextureStorage2D (IIIII)V
glTextureStorage2DMultisample (IIIIIZ)V
glTextureStorage3D (IIIIII)V
glTextureStorage3DMultisample (IIIIIIZ)V
glTextureSubImage1D (IIIIIILjava/nio/ByteBuffer;)V
glTextureSubImage2D (IIIIIIIILjava/nio/ByteBuffer;)V
glTextureSubImage3D (IIIIIIIIIILjava/nio/ByteBuffer;)V
glUnmapNamedBuffer (I)Z
glVertexArrayAttribBinding (III)V
glVertexArrayAttribFormat (IIIIZI)V
glVertexArrayAttribIFormat (IIIII)V
glVertexArrayBindingDivisor (III)V
glVertexArrayVertexBuffer (IIIJI)V
nglMapNamedBufferRange (IJJI)J
nglNamedBufferSubData (IJJJ)V
glGetTextureSubImage (IIIIIIIIIIIJ)V
glVertexAttribDivisorARB (II)V
glTexStorage1D (IIII)V
glTexStorage2D (IIIII)V
glTexStorage3D (IIIIII)V
glTexStorage2DMultisample (IIIIIZ)V
glTexStorage3DMultisample (IIIIIIZ)V
glTextureView (IIIIIIII)V
glBindVertexBuffer (IIJI)V
glVertexAttribBinding (II)V
glVertexAttribFormat (IIIZI)V
glVertexAttribIFormat (IIII)V
glVertexBindingDivisor (II)V
glLabelObjectEXT (IILjava/lang/CharSequence;)V
glInsertEventMarkerEXT (Ljava/lang/CharSequence;)V
glPopGroupMarkerEXT ()V
glPushGroupMarkerEXT (Ljava/lang/CharSequence;)V
glGetBoolean (I)Z
glGetPointer (I)J
glGetTexParameteri (II)I
glBlendEquationSeparate (II)V
glGetActiveAttrib (IILjava/nio/IntBuffer;Ljava/nio/IntBuffer;)Ljava/lang/String;
glGetActiveUniform (IIILjava/nio/IntBuffer;Ljava/nio/IntBuffer;)Ljava/lang/String;
glGetActiveUniform (IILjava/nio/IntBuffer;Ljava/nio/IntBuffer;)Ljava/lang/String;
glGetUniformi (II)I
glGetVertexAttribi (II)I
glGetFramebufferAttachmentParameteri (III)I
glGetIntegeri (II)I
glDeleteRenderbuffers (I)V
glDeleteRenderbuffers (Ljava/nio/IntBuffer;)V
glMapBufferRange (IJJILjava/nio/ByteBuffer;)Ljava/nio/ByteBuffer;
glGetActiveUniformBlockName (II)Ljava/lang/String;
glGetActiveUniformBlocki (III)I
glGetActiveUniformsi (III)I
glGetBufferParameteri (II)I
nglMapBufferRange (IJJI)J
glDrawElementsInstancedBaseVertex (IIIJII)V
glGetInteger64i (II)J
glGetTexParameterf (II)F
glTexImage1D (IIIIIIILjava/nio/ByteBuffer;)V
glTexImage2DMultisample (IIIIIZ)V
glTexImage3DMultisample (IIIIIIZ)V
glTexSubImage1D (IIIIIILjava/nio/ByteBuffer;)V
nglDrawElementsBaseVertex (IIIJI)V
glGenRenderbuffers (Ljava/nio/IntBuffer;)V
glGetFloati_v (II[F)V
glViewportIndexedf (IFFFF)V
nglMultiDrawElementsIndirect (IIJII)V
glClearNamedBufferSubData (IIJJIILjava/nio/ByteBuffer;)V
glDebugMessageCallback (Lorg/lwjgl/opengl/GLDebugMessageCallbackI;J)V
glDebugMessageControl (III[IZ)V
glDebugMessageInsert (IIIILjava/lang/CharSequence;)V
glGetObjectLabel (III)Ljava/lang/String;
glObjectLabel (IILjava/lang/CharSequence;)V
glPopDebugGroup ()V
glPushDebugGroup (IILjava/lang/CharSequence;)V
        """;

    @Test
    void allRequiredDescriptorsExistAsTypedShims() {
        Set<String> declared = new HashSet<>();
        for (Method method : GLShims.class.getDeclaredMethods()) {
            if (Modifier.isPublic(method.getModifiers())
                && Modifier.isStatic(method.getModifiers())) {
                declared.add(method.getName() + " " + descriptor(method));
            }
        }
        Set<String> missing = new java.util.LinkedHashSet<>();
        int count = 0;
        for (String line : REQUIRED_PAIRS.split("\n")) {
            String pair = line.trim();
            if (pair.isEmpty()) {
                continue;
            }
            ++count;
            if (!declared.contains(pair)) {
                missing.add(pair);
            }
        }
        assertEquals(117, count, "the required list must contain all 117 pairs");
        assertTrue(missing.isEmpty(), "missing typed shims: " + missing);
    }

    @Test
    void lwjglDebugCallbackHelpersAreNotShimmedAsGlEntryPoints() {
        Set<String> forbidden = Set.of("address", "create", "getMessage");
        for (Method method : GLShims.class.getDeclaredMethods()) {
            assertFalse(forbidden.contains(method.getName()),
                "GLDebugMessageCallback helper must stay on the LWJGL class: " + method);
        }
    }

    @Test
    void capabilitiesAdvertiseOnlyImplementedExtensions() {
        GLCapabilities capabilities = GLShims.getCapabilities();

        assertTrue(capabilities.OpenGL33);
        assertTrue(capabilities.GL_ARB_draw_buffers);
        assertTrue(capabilities.GL_ARB_draw_buffers_blend);
        assertTrue(capabilities.GL_ARB_buffer_storage);
        assertFalse(capabilities.GL_ARB_direct_state_access,
            "DSA must not be advertised until every entry point is implemented and verified");
        assertFalse(capabilities.OpenGL44);
        assertFalse(capabilities.OpenGL45);
    }

    @Test
    void singleSampleStorageIsReportedHonestly() {
        assertEquals(1, GlEmulation.get().getInteger(GlEmulation.GL_MAX_SAMPLES));
        assertEquals(0, GlEmulation.get().getInteger(GlEmulation.GL_SAMPLES));
        assertEquals(0, GlEmulation.get().getInteger(GlEmulation.GL_SAMPLE_BUFFERS));
        assertEquals(1024, GlEmulation.get().getInteger(0x82FC));
    }

    private static String descriptor(Method method) {
        StringBuilder result = new StringBuilder("(");
        for (Class<?> parameter : method.getParameterTypes()) {
            result.append(descriptor(parameter));
        }
        return result.append(')').append(descriptor(method.getReturnType())).toString();
    }

    private static String descriptor(Class<?> type) {
        if (type == void.class) {
            return "V";
        }
        if (type == boolean.class) {
            return "Z";
        }
        if (type == byte.class) {
            return "B";
        }
        if (type == char.class) {
            return "C";
        }
        if (type == short.class) {
            return "S";
        }
        if (type == int.class) {
            return "I";
        }
        if (type == long.class) {
            return "J";
        }
        if (type == float.class) {
            return "F";
        }
        if (type == double.class) {
            return "D";
        }
        if (type.isArray()) {
            return type.getName().replace('.', '/');
        }
        if (type == String.class) {
            return "Ljava/lang/String;";
        }
        if (type == CharSequence.class) {
            return "Ljava/lang/CharSequence;";
        }
        if (type == ByteBuffer.class) {
            return "Ljava/nio/ByteBuffer;";
        }
        if (type == ShortBuffer.class) {
            return "Ljava/nio/ShortBuffer;";
        }
        if (type == IntBuffer.class) {
            return "Ljava/nio/IntBuffer;";
        }
        if (type == LongBuffer.class) {
            return "Ljava/nio/LongBuffer;";
        }
        if (type == FloatBuffer.class) {
            return "Ljava/nio/FloatBuffer;";
        }
        if (type == DoubleBuffer.class) {
            return "Ljava/nio/DoubleBuffer;";
        }
        if (type == GLDebugMessageCallbackI.class) {
            return "Lorg/lwjgl/opengl/GLDebugMessageCallbackI;";
        }
        if (!type.isPrimitive()) {
            return "L" + type.getName().replace('.', '/') + ";";
        }
        throw new IllegalArgumentException("unhandled descriptor type " + Arrays.toString(new Class<?>[] {type}));
    }
}
