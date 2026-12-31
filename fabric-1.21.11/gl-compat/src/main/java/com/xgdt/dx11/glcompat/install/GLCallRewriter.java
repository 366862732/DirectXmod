package com.xgdt.dx11.glcompat.install;

import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import org.objectweb.asm.Handle;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.InvokeDynamicInsnNode;
import org.objectweb.asm.tree.LdcInsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;

/**
 * Rewrites static OpenGL/GLFW call sites in a parsed class.
 *
 * <p>{@code invokestatic org/lwjgl/opengl/GL20.glUseProgram(I)V} becomes
 * {@code invokestatic com/xgdt/dx11/glcompat/shim/<target>.glUseProgram(I)V}
 * with an identical descriptor, where {@code <target>} is either the typed
 * {@link com.xgdt.dx11.glcompat.shim.GLShims} class (methods with real D3D
 * emulation) or a generated fallback class for the long tail (no-ops that log
 * once). Because descriptors are preserved, the rewrite is purely a constant
 * pool retarget: stack shape, frames and maxs are untouched.</p>
 */
public final class GLCallRewriter {
    private static final String GL_PACKAGE = "org/lwjgl/opengl/";
    private static final String GLFW_CLASS = "org/lwjgl/glfw/GLFW";
    private static final String RENDER_SYSTEM = "com/mojang/blaze3d/systems/RenderSystem";
    private static final String SHIM_PACKAGE = "com/xgdt/dx11/glcompat/shim/";
    /** Fast scan needles; raw bytecode search before any ASM work. */
    private static final byte[][] NEEDLES = {
        utf8(GL_PACKAGE),
        utf8(GLFW_CLASS),
        utf8(RENDER_SYSTEM),
    };

    private GLCallRewriter() {
    }

    /** Returns rewritten bytes, or the input unchanged when nothing matched. */
    public static byte[] rewrite(String className, byte[] bytes) {
        if (!mayReferenceGL(bytes)) {
            return bytes;
        }
        ClassNode node = new ClassNode();
        new org.objectweb.asm.ClassReader(bytes).accept(node, 0);
        boolean changed = rewriteNode(node);
        if (!changed) {
            return bytes;
        }
        ClassWriter0 writer = new ClassWriter0();
        node.accept(writer);
        return writer.toByteArray();
    }

    private static boolean mayReferenceGL(byte[] bytes) {
        for (byte[] needle : NEEDLES) {
            if (indexOf(bytes, needle) >= 0) {
                return true;
            }
        }
        return false;
    }

    private static boolean rewriteNode(ClassNode node) {
        boolean changed = false;
        for (MethodNode method : node.methods) {
            for (AbstractInsnNode insn : method.instructions) {
                if (insn instanceof MethodInsnNode call) {
                    if (call.getOpcode() != Opcodes.INVOKESTATIC) {
                        continue;
                    }
                    String target = GLRewriteTargets.target(call.owner, call.name, call.desc);
                    if (target == null || target.equals(call.owner)) {
                        continue;
                    }
                    call.owner = target;
                    changed = true;
                } else if (insn instanceof InvokeDynamicInsnNode indy) {
                    for (int i = 0; i < indy.bsmArgs.length; ++i) {
                        if (indy.bsmArgs[i] instanceof Handle handle) {
                            Handle replacement = rewriteHandle(handle);
                            if (replacement != null) {
                                indy.bsmArgs[i] = replacement;
                                changed = true;
                            }
                        }
                    }
                } else if (insn instanceof LdcInsnNode ldc && ldc.cst instanceof Handle handle) {
                    Handle replacement = rewriteHandle(handle);
                    if (replacement != null) {
                        ldc.cst = replacement;
                        changed = true;
                    }
                }
            }
        }
        return changed;
    }

    /**
     * Method references ({@code GL11::glEnable}) put the call target in a
     * {@code Handle} constant instead of a {@code MethodInsnNode}. Shim methods
     * preserve the descriptor, so swapping the owner is stack-neutral here
     * too. Non-static handles need receiver adaptation and stay untouched.
     */
    private static Handle rewriteHandle(Handle handle) {
        if (handle.getTag() != Opcodes.H_INVOKESTATIC) {
            return null;
        }
        String target = GLRewriteTargets.target(handle.getOwner(), handle.getName(), handle.getDesc());
        if (target == null || target.equals(handle.getOwner())) {
            return null;
        }
        return new Handle(
            handle.getTag(), target, handle.getName(), handle.getDesc(), handle.isInterface());
    }

    /** Minimal ClassWriter with no frame recomputation (descriptors unchanged). */
    private static final class ClassWriter0 extends org.objectweb.asm.ClassWriter {
        ClassWriter0() {
            super(0);
        }

        @Override
        protected String getCommonSuperClass(String type1, String type2) {
            // Never called without frame recomputation, but stay safe.
            return "java/lang/Object";
        }
    }

    private static int indexOf(byte[] haystack, byte[] needle) {
        if (needle.length > haystack.length) {
            return -1;
        }
        outer:
        for (int i = 0; i <= haystack.length - needle.length; ++i) {
            for (int j = 0; j < needle.length; ++j) {
                if (haystack[i + j] != needle[j]) {
                    continue outer;
                }
            }
            return i;
        }
        return -1;
    }

    private static byte[] utf8(String text) {
        return text.getBytes(java.nio.charset.StandardCharsets.UTF_8);
    }
}
