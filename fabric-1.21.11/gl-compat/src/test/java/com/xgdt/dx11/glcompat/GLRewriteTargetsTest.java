package com.xgdt.dx11.glcompat;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.xgdt.dx11.glcompat.install.GLRewriteTargets;
import org.junit.jupiter.api.Test;

/** Rewrite-table decisions: typed vs fallback vs leave-untouched. */
class GLRewriteTargetsTest {
    @Test
    void typedMethodsRouteToGlShims() {
        String expected = "com/xgdt/dx11/glcompat/shim/GLShims";
        assertEquals(expected, GLRewriteTargets.target("org/lwjgl/opengl/GL11", "glGetString", "(I)Ljava/lang/String;"));
        assertEquals(expected, GLRewriteTargets.target("org/lwjgl/opengl/GL20", "glUseProgram", "(I)V"));
        assertEquals(expected, GLRewriteTargets.target("org/lwjgl/opengl/GL30", "glBindFramebuffer", "(II)V"));
        assertEquals(expected, GLRewriteTargets.target("org/lwjgl/opengl/GL", "getCapabilities", "()Lorg/lwjgl/opengl/GLCapabilities;"));
        // Mods that resolve extension entry points manually must receive the
        // synthetic non-null provider instead of the generated fallback's
        // null.
        assertEquals(expected, GLRewriteTargets.target(
            "org/lwjgl/opengl/GL", "getFunctionProvider", "()Lorg/lwjgl/system/FunctionProvider;"));
        // the C and non-C owners share the typed table
        assertEquals(expected, GLRewriteTargets.target("org/lwjgl/opengl/GL11C", "glGetError", "()I"));
        // LWJGL's debug helper assumes a live GL context; route it to the
        // no-context shim so mods calling it during init do not crash.
        assertEquals(expected, GLRewriteTargets.target(
            "org/lwjgl/opengl/GLUtil", "setupDebugMessageCallback",
            "()Lorg/lwjgl/system/Callback;"));
        assertEquals(expected, GLRewriteTargets.target(
            "org/lwjgl/opengl/GLUtil", "setupDebugMessageCallback",
            "(Ljava/io/PrintStream;)Lorg/lwjgl/system/Callback;"));
        // Sodium's renderer hook queries the WGL context on Windows; there is
        // no WGL context behind the D3D11 backend, so the query must land on
        // the context-less shim instead of initializing LWJGL's native WGL
        // dispatch table.
        assertEquals(expected, GLRewriteTargets.target(
            "org/lwjgl/opengl/WGL", "wglGetCurrentContext", "()J"));
        assertEquals(expected, GLRewriteTargets.target(
            "org/lwjgl/opengl/WGL", "wglGetCurrentDC", "()J"));
        assertEquals(expected, GLRewriteTargets.target(
            "org/lwjgl/opengl/WGL", "wglMakeCurrent", "(JJ)Z"));
        assertEquals(expected, GLRewriteTargets.target(
            "org/lwjgl/opengl/WGL", "wglGetProcAddress", "(Ljava/lang/CharSequence;)J"));
        assertEquals(expected, GLRewriteTargets.target(
            "org/lwjgl/opengl/WGL", "wglGetProcAddress", "(Ljava/nio/ByteBuffer;)J"));
        // Untyped WGL entry points stay untouched; the function-provider
        // fallback resolves them from opengl32 when reachable.
        assertNull(GLRewriteTargets.target(
            "org/lwjgl/opengl/WGL", "wglCreateContext", "(J)J"));
    }

    @Test
    void volumeTextureEntryPointsStayOnTheTypedPath() {
        String expected = "com/xgdt/dx11/glcompat/shim/GLShims";
        assertEquals(expected, GLRewriteTargets.target(
            "org/lwjgl/opengl/GL30C", "glTexImage3D",
            "(IIIIIIIIILjava/nio/ByteBuffer;)V"));
        assertEquals(expected, GLRewriteTargets.target(
            "org/lwjgl/opengl/GL30C", "glTexSubImage3D",
            "(IIIIIIIIIILjava/nio/ByteBuffer;)V"));
        assertEquals(expected, GLRewriteTargets.target(
            "org/lwjgl/opengl/GL30C", "glTexImage3D",
            "(IIIIIIIIIJ)V"));
    }

    @Test
    void immutableBufferStorageEntryPointsRouteToTheTypedShims() {
        String expected = "com/xgdt/dx11/glcompat/shim/GLShims";
        // The ARB path allocates through this exact descriptor.
        assertEquals(expected, GLRewriteTargets.target(
            "org/lwjgl/opengl/ARBBufferStorage", "glBufferStorage", "(IJI)V"));
        // The initial-data overloads must also reach the shim: LWJGL's real
        // entry points have no function pointer without a GL context.
        assertEquals(expected, GLRewriteTargets.target(
            "org/lwjgl/opengl/ARBBufferStorage", "glBufferStorage",
            "(ILjava/nio/ByteBuffer;I)V"));
        assertEquals(expected, GLRewriteTargets.target(
            "org/lwjgl/opengl/GL44C", "glBufferStorage", "(IJI)V"));
    }

    @Test
    void untypedMethodsRouteToGeneratedFallbacks() {
        String target = GLRewriteTargets.target(
            "org/lwjgl/opengl/GL46", "glMultiDrawElementsIndirectCount",
            "(IIJJI)V");
        assertNotNullButFallback(target);
        // GLChecks has no typed surface: every call falls back
        String checks = GLRewriteTargets.target("org/lwjgl/opengl/GLChecks", "getBufferParameter", "(II)I");
        assertNotNullButFallback(checks);
    }

    private void assertNotNullButFallback(String target) {
        assertTrue(target != null && !target.endsWith("/GLShims"),
            "expected a generated fallback owner, got: " + target);
    }

    @Test
    void nonGlAndUnsupportedOwnersAreLeftUntouched() {
        assertNull(GLRewriteTargets.target("java/lang/System", "lineSeparator", "()Ljava/lang/String;"));
        assertNull(GLRewriteTargets.target("com/example/Mod", "helper", "(I)V"));
        assertNull(GLRewriteTargets.target("org/lwjgl/glfw/GLFW", "glfwCreateWindow", "(IILjava/lang/CharSequence;JJ)J"));
        // odd owners that only look like GL
        assertNull(GLRewriteTargets.target("org/lwjgl/opengl/Some/Nested", "x", "()V"));
        assertNull(GLRewriteTargets.target("org/lwjgl/opengl/GLNotAClass", "x", "()V"));
    }

    @Test
    void extensionOwnerEntryPointsRouteToShims() {
        String typed = "com/xgdt/dx11/glcompat/shim/GLShims";
        // Sampler names can be created through ARBSamplerObjects; an
        // unrewritten call dereferences the unset LWJGL capability pointer
        // and faults in lwjgl_opengl.dll before Java sees anything.
        assertEquals(typed, GLRewriteTargets.target(
            "org/lwjgl/opengl/ARBSamplerObjects", "glGenSamplers", "()I"));
        assertEquals(typed, GLRewriteTargets.target(
            "org/lwjgl/opengl/ARBSamplerObjects", "glGenSamplers", "(Ljava/nio/IntBuffer;)V"));
        assertEquals(typed, GLRewriteTargets.target(
            "org/lwjgl/opengl/ARBSamplerObjects", "glBindSampler", "(II)V"));
        assertEquals(typed, GLRewriteTargets.target(
            "org/lwjgl/opengl/ARBVertexArrayObject", "glBindVertexArray", "(I)V"));
        assertEquals(typed, GLRewriteTargets.target(
            "org/lwjgl/opengl/GL33C", "glDrawBuffer", "(I)V"));
        // Untyped entry points still go to the generated fallback: they must
        // never reach the native LWJGL owner.
        assertNotNullButFallback(GLRewriteTargets.target(
            "org/lwjgl/opengl/EXTFramebufferObject", "glBindFramebufferEXT", "(II)V"));
    }

    @Test
    void extensionHelpersAndGlxStayUntouched() {
        // Callback/factory helpers are not GL entry points; rewriting them to
        // a fallback would break the native callback machinery.
        assertNull(GLRewriteTargets.target(
            "org/lwjgl/opengl/GLDebugMessageCallback", "create",
            "(J)Lorg/lwjgl/opengl/GLDebugMessageCallback;"));
        assertNull(GLRewriteTargets.target(
            "org/lwjgl/opengl/GLDebugMessageCallback", "getMessage", "(IJ)Ljava/lang/String;"));
        // GLX is a separate API with its own native dispatch.
        assertNull(GLRewriteTargets.target(
            "org/lwjgl/opengl/GLX", "glXCreateContext", "(JJI)J"));
    }

    @Test
    void glfwSwapBuffersAndMakeContextCurrentAreIntercepted() {
        assertEquals(
            "com/xgdt/dx11/glcompat/shim/GLFWShims",
            GLRewriteTargets.target("org/lwjgl/glfw/GLFW", "glfwSwapBuffers", "(J)V"));
        assertEquals(
            "com/xgdt/dx11/glcompat/shim/GLFWShims",
            GLRewriteTargets.target("org/lwjgl/glfw/GLFW", "glfwMakeContextCurrent", "(J)V"));
    }
}
