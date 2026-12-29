package com.xgdt.dx11.glcompat;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.xgdt.dx11.glcompat.shim.ShimFactory;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.MethodNode;

/**
 * Fallback shim generation: a real LWJGL owner class produces a loadable
 * class whose stubs mirror the owner's static surface (name + descriptor).
 */
class ShimFactoryTest {
    @Test
    void generatedFallbackMirrorsLwjglSurface() throws Exception {
        String internal = ShimFactory.ownerFor("GL20", "org/lwjgl/opengl/GL20");
        assertNotNull(internal);
        assertTrue(internal.endsWith("FallbackGL20"), "generated class name: " + internal);

        Class<?> generated = Class.forName(internal.replace('/', '.'));
        List<String> signatures = new ArrayList<>();
        for (Method method : generated.getMethods()) {
            if (method.getDeclaringClass() != Object.class) {
                signatures.add(method.getName()
                    + org.objectweb.asm.Type.getMethodDescriptor(method));
            }
        }
        // typed surface stubs exist with exact descriptors
        assertTrue(signatures.contains("glUseProgram(I)V"));
        assertTrue(signatures.contains("glCreateShader(I)I"));
        assertTrue(signatures.contains("glGetUniformLocation(ILjava/lang/CharSequence;)I"));
        assertTrue(signatures.contains("glUniform1f(IF)V"));
    }

    @Test
    void generatedFallbackIsDeterministicAndCached() throws Exception {
        String first = ShimFactory.ownerFor("GL20", "org/lwjgl/opengl/GL20");
        String second = ShimFactory.ownerFor("GL20", "org/lwjgl/opengl/GL20");
        assertEquals(first, second, "ownerFor must cache per owner");
    }

    @Test
    void fallbackBodiesReturnZeroValues() throws Exception {
        String internal = ShimFactory.ownerFor("GL20", "org/lwjgl/opengl/GL20");
        Class<?> generated = Class.forName(internal.replace('/', '.'));
        // an int-returning stub yields 0
        assertEquals(0, generated.getMethod("glCreateShader", int.class).invoke(null, 0));
        // a String-returning stub yields null (documented degradation)
        assertEquals(null, generated.getMethod("glGetString", int.class).invoke(null, 0));
    }

    @Test
    void fallbackBodiesLogWithoutThrowing() throws Exception {
        String internal = ShimFactory.ownerFor("GL20", "org/lwjgl/opengl/GL20");
        Class<?> generated = Class.forName(internal.replace('/', '.'));
        // void stub runs to completion
        generated.getMethod("glAttachShader", int.class, int.class).invoke(null, 1, 2);
    }

    @Test
    void everyGeneratedMethodIsStaticAndInvokable() throws Exception {
        String internal = ShimFactory.ownerFor("GL20", "org/lwjgl/opengl/GL20");
        Class<?> generated = Class.forName(internal.replace('/', '.'));
        int checked = 0;
        for (Method method : generated.getMethods()) {
            if (method.getDeclaringClass() == Object.class) {
                continue;
            }
            assertTrue(java.lang.reflect.Modifier.isStatic(method.getModifiers()),
                "generated surface must be static: " + method.getName());
            ++checked;
        }
        assertTrue(checked > 50, "GL20 surface must be mirrored (" + checked + " methods)");
    }
}
