package com.xgdt.dx11.glcompat.install;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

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
 * Bytecode rewrite table: device accessors go to the compatibility entry
 * points with the same descriptor, GL calls keep going to the typed shims, and
 * the layer's own classes are never rewritten.
 */
class GLCallRewriterTest {
    private static final String DEVICE_DESC = "()Lcom/mojang/blaze3d/systems/GpuDevice;";
    private static final String RENDER_SYSTEM = "com/mojang/blaze3d/systems/RenderSystem";

    @Test
    void getDeviceIsRetargetedWithAnIdenticalDescriptor() {
        MethodInsnNode call = rewriteSingle(RENDER_SYSTEM, "getDevice", DEVICE_DESC);

        assertEquals("com/xgdt/dx11/glcompat/backend/CompatDevices", call.owner);
        assertEquals("getDevice", call.name);
        assertEquals(DEVICE_DESC, call.desc);
    }

    @Test
    void tryGetDeviceIsRetargeted() {
        MethodInsnNode call = rewriteSingle(RENDER_SYSTEM, "tryGetDevice", DEVICE_DESC);

        assertEquals("com/xgdt/dx11/glcompat/backend/CompatDevices", call.owner);
        assertEquals("tryGetDevice", call.name);
        assertEquals(DEVICE_DESC, call.desc);
    }

    @Test
    void otherRenderSystemCallsAreLeftAlone() {
        MethodInsnNode call = rewriteSingle(RENDER_SYSTEM, "initRenderer", "(J)V");

        assertEquals(RENDER_SYSTEM, call.owner);
        assertEquals("initRenderer", call.name);
    }

    @Test
    void glCallsStillGoToTheTypedShims() {
        MethodInsnNode call = rewriteSingle("org/lwjgl/opengl/GL11", "glBindTexture", "(II)V");

        assertNotNull(call);
        assertEquals("com/xgdt/dx11/glcompat/shim/GLShims", call.owner);
        assertEquals("glBindTexture", call.name);
        assertEquals("(II)V", call.desc);
    }

    @Test
    void ownClassesAndVanillaClassesAreClassifiedCorrectly() {
        assertFalse(GLRewriteRules.shouldRewrite("com/xgdt/dx11/glcompat/backend/CompatDevices"));
        assertFalse(GLRewriteRules.shouldRewrite("com/mojang/blaze3d/opengl/GlCompatDevice"));
        assertFalse(GLRewriteRules.shouldRewrite("org/lwjgl/opengl/GL11"));
        assertTrue(GLRewriteRules.shouldRewrite("net/minecraft/client/Minecraft"));
    }

    private static MethodInsnNode rewriteSingle(String owner, String name, String desc) {
        byte[] rewritten = GLCallRewriter.rewrite("test/CallSite", classWithCall(owner, name, desc));
        ClassNode node = new ClassNode();
        new ClassReader(rewritten).accept(node, 0);
        for (MethodNode method : node.methods) {
            for (AbstractInsnNode insn : method.instructions) {
                if (insn instanceof MethodInsnNode call && call.name.equals(name)) {
                    return call;
                }
            }
        }
        fail("rewritten class no longer contains the call");
        return null;
    }

    private static byte[] classWithCall(String owner, String name, String desc) {
        ClassWriter writer = new ClassWriter(0);
        writer.visit(Opcodes.V21, Opcodes.ACC_PUBLIC, "test/CallSite", null, "java/lang/Object", null);
        MethodVisitor method = writer.visitMethod(
            Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "call", "()V", null, null);
        method.visitCode();
        // The body is intentionally not stack-correct: the test only inspects
        // the retargeted constant pool reference, never executes the class.
        method.visitMethodInsn(Opcodes.INVOKESTATIC, owner, name, desc, false);
        method.visitInsn(Opcodes.RETURN);
        method.visitMaxs(0, 0);
        method.visitEnd();
        writer.visitEnd();
        return writer.toByteArray();
    }
}
