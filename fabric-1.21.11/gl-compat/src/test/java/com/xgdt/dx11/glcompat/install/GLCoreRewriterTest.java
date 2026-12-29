package com.xgdt.dx11.glcompat.install;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;

/**
 * LWJGL helpers in the excluded {@code org.lwjgl.*} package call
 * {@code GL.getCapabilities()} internally. Those calls must be served by the
 * synthetic capabilities shim instead of throwing "No GLCapabilities instance
 * set for the current thread".
 */
class GLCoreRewriterTest {
    private static final String GL_CLASS = "org/lwjgl/opengl/GL";
    private static final String SHIM_CLASS = "com/xgdt/dx11/glcompat/shim/GLShims";
    private static final String CAPS = "Lorg/lwjgl/opengl/GLCapabilities;";

    private byte[] sampleGlCore() {
        ClassWriter writer = new ClassWriter(0);
        writer.visit(Opcodes.V17, Opcodes.ACC_PUBLIC | Opcodes.ACC_FINAL,
            GL_CLASS, null, "java/lang/Object", null);
        writer.visitField(
            Opcodes.ACC_PRIVATE | Opcodes.ACC_STATIC | Opcodes.ACC_FINAL,
            "capabilitiesTLS", "Ljava/lang/ThreadLocal;", null, null).visitEnd();

        MethodVisitor getCaps = writer.visitMethod(
            Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "getCapabilities", "()" + CAPS, null, null);
        getCaps.visitCode();
        getCaps.visitInsn(Opcodes.ACONST_NULL);
        getCaps.visitInsn(Opcodes.ARETURN);
        getCaps.visitMaxs(1, 0);
        getCaps.visitEnd();

        MethodVisitor create = writer.visitMethod(
            Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "createCapabilities", "()" + CAPS, null, null);
        create.visitCode();
        create.visitInsn(Opcodes.ACONST_NULL);
        create.visitInsn(Opcodes.ARETURN);
        create.visitMaxs(1, 0);
        create.visitEnd();

        MethodVisitor createFlag = writer.visitMethod(
            Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "createCapabilities", "(Z)" + CAPS, null, null);
        createFlag.visitCode();
        createFlag.visitInsn(Opcodes.ACONST_NULL);
        createFlag.visitInsn(Opcodes.ARETURN);
        createFlag.visitMaxs(1, 1);
        createFlag.visitEnd();

        MethodVisitor setCaps = writer.visitMethod(
            Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "setCapabilities", "(" + CAPS + ")V", null, null);
        setCaps.visitCode();
        setCaps.visitInsn(Opcodes.RETURN);
        setCaps.visitMaxs(0, 1);
        setCaps.visitEnd();

        MethodVisitor provider = writer.visitMethod(
            Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "getFunctionProvider",
            "()Lorg/lwjgl/system/FunctionProvider;", null, null);
        provider.visitCode();
        provider.visitInsn(Opcodes.ACONST_NULL);
        provider.visitInsn(Opcodes.ARETURN);
        provider.visitMaxs(1, 0);
        provider.visitEnd();

        MethodVisitor check = writer.visitMethod(
            Opcodes.ACC_PRIVATE | Opcodes.ACC_STATIC, "checkCapabilities",
            "(" + CAPS + ")" + CAPS, null, null);
        check.visitCode();
        check.visitVarInsn(Opcodes.ALOAD, 0);
        check.visitInsn(Opcodes.ARETURN);
        check.visitMaxs(1, 1);
        check.visitEnd();

        writer.visitEnd();
        return writer.toByteArray();
    }

    private List<String> calls(byte[] bytes) {
        ClassNode node = new ClassNode();
        new ClassReader(bytes).accept(node, 0);
        List<String> found = new ArrayList<>();
        for (MethodNode method : node.methods) {
            for (AbstractInsnNode insn : method.instructions) {
                if (insn instanceof MethodInsnNode call) {
                    found.add(call.owner + "." + call.name + call.desc);
                }
            }
        }
        return found;
    }

    @Test
    void glControlMethodsRouteToShims() {
        byte[] patched = GLCoreRewriter.patch(sampleGlCore());
        List<String> calls = calls(patched);

        assertTrue(calls.contains(SHIM_CLASS + ".getCapabilities()" + CAPS), calls.toString());
        assertTrue(calls.contains(SHIM_CLASS + ".createCapabilities()" + CAPS), calls.toString());
        assertTrue(calls.contains(SHIM_CLASS + ".setCapabilities(" + CAPS + ")V"), calls.toString());
        assertTrue(calls.contains(
            SHIM_CLASS + ".getFunctionProvider()Lorg/lwjgl/system/FunctionProvider;"), calls.toString());
        // Two createCapabilities overloads keep their original descriptors and
        // both forward to the synthetic no-context shim.
        assertEquals(2, calls.stream()
            .filter(c -> c.equals(SHIM_CLASS + ".createCapabilities()" + CAPS)).count());

        ClassNode node = new ClassNode();
        new ClassReader(patched).accept(node, 0);
        assertEquals(GL_CLASS, node.name);
        MethodNode check = node.methods.stream()
            .filter(m -> m.name.equals("checkCapabilities")).findFirst().orElse(null);
        assertNotNull(check);
        assertTrue(calls(patched).stream().noneMatch(c -> c.contains("checkCapabilities")));
        assertFalse(node.methods.isEmpty());
    }

    @Test
    void classRecognitionMatchesDottedAndSlashNames() {
        assertTrue(GLCoreRewriter.isGlCoreClass("org.lwjgl.opengl.GL"));
        assertTrue(GLCoreRewriter.isGlCoreClass(GL_CLASS));
        assertFalse(GLCoreRewriter.isGlCoreClass("org.lwjgl.opengl.GL11"));
        assertFalse(GLCoreRewriter.isGlCoreClass(null));
    }
}
