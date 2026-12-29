package com.xgdt.dx11.glcompat.install;

import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.VarInsnNode;

/**
 * Patches LWJGL's {@code org.lwjgl.opengl.GL} control surface so every
 * capability lookup goes through this layer's shims.
 *
 * <p>Rewriting mod call sites is not enough on its own: LWJGL helper classes
 * such as {@code GLUtil} live in the excluded {@code org.lwjgl.*} package and
 * call {@code GL.getCapabilities()} from their own bytecode. On the D3D11 path
 * no real GL context exists, so the lookup throws "No GLCapabilities instance
 * set for the current thread" before any mod-visible GL call runs. Replacing
 * the bodies of the four static control methods here keeps those helpers on
 * the synthetic capability set regardless of which thread or loader path
 * reaches them. The class is only patched when it is loaded through Knot; if it
 * was initialized earlier the shims and thread-local seeding still cover
 * rewritten call sites.</p>
 */
final class GLCoreRewriter {
    private static final String GL_CLASS = "org/lwjgl/opengl/GL";
    private static final String SHIM_CLASS = "com/xgdt/dx11/glcompat/shim/GLShims";
    private static final String CAPS_DESC = "Lorg/lwjgl/opengl/GLCapabilities;";
    private static final String FUNCTION_PROVIDER_DESC = "Lorg/lwjgl/system/FunctionProvider;";

    private GLCoreRewriter() {
    }

    static boolean isGlCoreClass(String name) {
        if (name == null) {
            return false;
        }
        return name.equals(GL_CLASS) || name.equals(GL_CLASS.replace('/', '.'));
    }

    static byte[] patch(byte[] bytes) {
        ClassNode node = new ClassNode();
        new ClassReader(bytes).accept(node, 0);
        boolean changed = false;
        for (MethodNode method : node.methods) {
            if (method.name.equals("getCapabilities")
                && method.desc.equals("()" + CAPS_DESC)) {
                replace(method,
                    new MethodInsnNode(
                        Opcodes.INVOKESTATIC, SHIM_CLASS, "getCapabilities",
                        "()" + CAPS_DESC, false),
                    new InsnNode(Opcodes.ARETURN));
                changed = true;
            } else if (method.name.equals("createCapabilities")
                && method.desc.endsWith(")" + CAPS_DESC)) {
                // All overloads share the synthetic capabilities result; the
                // arguments only configure a real driver capability scan.
                replace(method,
                    new MethodInsnNode(
                        Opcodes.INVOKESTATIC, SHIM_CLASS, "createCapabilities",
                        "()" + CAPS_DESC, false),
                    new InsnNode(Opcodes.ARETURN));
                changed = true;
            } else if (method.name.equals("getFunctionProvider")
                && method.desc.equals("()" + FUNCTION_PROVIDER_DESC)) {
                replace(method,
                    new MethodInsnNode(
                        Opcodes.INVOKESTATIC, SHIM_CLASS, "getFunctionProvider",
                        "()" + FUNCTION_PROVIDER_DESC, false),
                    new InsnNode(Opcodes.ARETURN));
                changed = true;
            } else if (method.name.equals("setCapabilities")
                && method.desc.equals("(" + CAPS_DESC + ")V")) {
                replace(method,
                    new VarInsnNode(Opcodes.ALOAD, 0),
                    new MethodInsnNode(
                        Opcodes.INVOKESTATIC, SHIM_CLASS, "setCapabilities",
                        "(" + CAPS_DESC + ")V", false),
                    new InsnNode(Opcodes.RETURN));
                changed = true;
            }
        }
        if (!changed) {
            return bytes;
        }
        ClassWriter writer = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        node.accept(writer);
        return writer.toByteArray();
    }

    private static void replace(MethodNode method, AbstractInsnNode... body) {
        method.instructions.clear();
        method.tryCatchBlocks.clear();
        if (method.localVariables != null) {
            method.localVariables.clear();
        }
        for (AbstractInsnNode insn : body) {
            method.instructions.add(insn);
        }
    }
}
