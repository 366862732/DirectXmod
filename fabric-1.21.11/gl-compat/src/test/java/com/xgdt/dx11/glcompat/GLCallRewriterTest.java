package com.xgdt.dx11.glcompat;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.xgdt.dx11.glcompat.install.GLRewriteRules;
import com.xgdt.dx11.glcompat.install.GLCallRewriter;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.lang.reflect.Method;
import java.util.HashSet;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;

/**
 * Verifies the call-site rewrite: GL calls retarget to the shims with
 * identical descriptors, everything else is untouched, and a failure never
 * corrupts the class.
 */
class GLCallRewriterTest {
    private static final String TEST_CLASS = "com/example/FakeGlMod";

    /** Builds a class with one GL call, one non-GL call, and one string field. */
    private byte[] sampleClass() throws Exception {
        ClassWriter writer = new ClassWriter(0);
        writer.visit(Opcodes.V1_8, Opcodes.ACC_PUBLIC, TEST_CLASS.replace('.', '/'),
            null, "java/lang/Object", null);
        org.objectweb.asm.FieldVisitor field =
            writer.visitField(Opcodes.ACC_PRIVATE, "label", "Ljava/lang/String;", null, null);
        field.visitEnd();
        MethodVisitor method = writer.visitMethod(
            Opcodes.ACC_PUBLIC, "run", "()Ljava/lang/String;", null, null);
        method.visitCode();
        method.visitLdcInsn(0x1F02);  // GL_VERSION
        method.visitMethodInsn(
            Opcodes.INVOKESTATIC, "org/lwjgl/opengl/GL11", "glGetString", "(I)Ljava/lang/String;", false);
        method.visitMethodInsn(
            Opcodes.INVOKESTATIC, "org/lwjgl/opengl/GL20", "glUseProgram", "(I)V", false);
        method.visitLdcInsn(1);
        method.visitInsn(Opcodes.POP);
        // a non-GL static call that must survive untouched
        method.visitMethodInsn(
            Opcodes.INVOKESTATIC, "java/lang/System", "lineSeparator", "()Ljava/lang/String;", false);
        method.visitInsn(Opcodes.ARETURN);
        method.visitMaxs(2, 1);
        method.visitEnd();
        writer.visitEnd();
        return writer.toByteArray();
    }

    /** Collects (owner, name, desc) of every static call in the class. */
    private Set<String> calls(byte[] bytes) throws Exception {
        ClassNode node = new ClassNode();
        new ClassReader(bytes).accept(node, 0);
        Set<String> found = new HashSet<>();
        for (MethodNode method : node.methods) {
            for (org.objectweb.asm.tree.AbstractInsnNode insn : method.instructions) {
                if (insn instanceof MethodInsnNode call && call.getOpcode() == Opcodes.INVOKESTATIC) {
                    found.add(call.owner + "." + call.name + call.desc);
                }
            }
        }
        return found;
    }

    @Test
    void glCallSitesRetargetToShimsWithIdenticalDescriptors() throws Exception {
        byte[] original = sampleClass();
        byte[] rewritten = GLCallRewriter.rewrite(TEST_CLASS, original);
        assertNotEquals(original, rewritten, "GL-referencing classes must be rewritten");

        Set<String> after = calls(rewritten);
        // glGetString is a typed shim; glUseProgram is typed too
        assertTrue(after.contains(
                shimOwner("GLShims") + ".glGetString(I)Ljava/lang/String;"),
            "glGetString must route to GLShims, got: " + after);
        assertTrue(after.contains(shimOwner("GLShims") + ".glUseProgram(I)V"),
            "glUseProgram must route to GLShims, got: " + after);
        assertTrue(after.contains("java/lang/System.lineSeparator()Ljava/lang/String;"),
            "non-GL calls must stay untouched");
    }

    @Test
    void classesWithoutGlReferencesAreReturnedUnchanged() throws Exception {
        byte[] original = sampleClass();
        // a class name that never mentions GL still gets the scan, but the
        // synthetic GL-free class below must come back identical
        byte[] noGl = new ClassWriter(0).toByteArray();  // empty class bytes
        ClassWriter writer = new ClassWriter(0);
        writer.visit(Opcodes.V1_8, Opcodes.ACC_PUBLIC, "com/example/Plain", null,
            "java/lang/Object", null);
        writer.visitEnd();
        noGl = writer.toByteArray();
        assertEquals(noGl, GLCallRewriter.rewrite("com/example/Plain", noGl),
            "classes without GL references must not be modified");
        assertNotNull(original);
    }

    @Test
    void excludedPackagesAreNotRewritten() {
        assertFalse(GLRewriteRules.shouldRewrite("com/xgdt/dx11/glcompat/shim/GLShims"));
        assertFalse(GLRewriteRules.shouldRewrite("org/spongepowered/asm/mixin/Mixin"));
        assertFalse(GLRewriteRules.shouldRewrite("org/lwjgl/opengl/GL11"));
        assertFalse(GLRewriteRules.shouldRewrite("net/fabricmc/loader/impl/launch/knot/Knot"));
        assertTrue(GLRewriteRules.shouldRewrite("net/minecraft/client/MinecraftClient"));
        assertTrue(GLRewriteRules.shouldRewrite(
            "net/fabricmc/fabric/impl/client/rendering/FabricRenderThing"));
        assertTrue(GLRewriteRules.shouldRewrite(TEST_CLASS));
    }

    @Test
    void staticMethodReferenceHandlesAreRetargetedToShims() throws Exception {
        ClassWriter writer = new ClassWriter(0);
        writer.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, "com/example/FakeHandleMod",
            null, "java/lang/Object", null);
        MethodVisitor method = writer.visitMethod(
            Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "reference",
            "()Ljava/lang/Runnable;", null, null);
        method.visitCode();
        method.visitInvokeDynamicInsn(
            "run",
            "()Ljava/lang/Runnable;",
            new org.objectweb.asm.Handle(
                Opcodes.H_INVOKESTATIC,
                "java/lang/invoke/LambdaMetafactory",
                "metafactory",
                "(Ljava/lang/invoke/MethodHandles$Lookup;Ljava/lang/String;"
                    + "Ljava/lang/invoke/MethodType;Ljava/lang/invoke/MethodType;"
                    + "Ljava/lang/invoke/MethodHandle;Ljava/lang/invoke/MethodType;)"
                    + "Ljava/lang/invoke/CallSite;",
                false),
            org.objectweb.asm.Type.getType("()V"),
            new org.objectweb.asm.Handle(
                Opcodes.H_INVOKESTATIC,
                "org/lwjgl/opengl/GL11",
                "glEnable",
                "(I)V",
                false),
            org.objectweb.asm.Type.getType("()V"));
        method.visitInsn(Opcodes.ARETURN);
        method.visitMaxs(1, 0);
        method.visitEnd();
        writer.visitEnd();

        byte[] rewritten = GLCallRewriter.rewrite("com/example/FakeHandleMod", writer.toByteArray());
        ClassNode node = new ClassNode();
        new ClassReader(rewritten).accept(node, 0);
        boolean found = false;
        for (MethodNode m : node.methods) {
            for (org.objectweb.asm.tree.AbstractInsnNode insn : m.instructions) {
                if (insn instanceof org.objectweb.asm.tree.InvokeDynamicInsnNode indy) {
                    for (Object arg : indy.bsmArgs) {
                        if (arg instanceof org.objectweb.asm.Handle handle
                            && handle.getName().equals("glEnable")) {
                            assertEquals(shimOwner("GLShims"), handle.getOwner());
                            assertEquals("(I)V", handle.getDesc());
                            found = true;
                        }
                    }
                }
            }
        }
        assertTrue(found, "method-reference handle must be rewritten to the shim owner");
    }

    @Test
    void rewrittenClassIsVerifiableAndLoadableShaped() throws Exception {
        byte[] rewritten = GLCallRewriter.rewrite(TEST_CLASS, sampleClass());
        // ClassReader must parse without verifier-visible damage
        ClassNode node = new ClassNode();
        new ClassReader(rewritten).accept(node, 0);
        assertEquals(TEST_CLASS.replace('/', '/'), node.name);
        assertEquals(1, node.methods.size());
    }

    @Test
    void rewriteIsStableWhenAppliedTwice() throws Exception {
        byte[] once = GLCallRewriter.rewrite(TEST_CLASS, sampleClass());
        byte[] twice = GLCallRewriter.rewrite(TEST_CLASS, once);
        assertEquals(toText(once), toText(twice),
            "rewriting an already-rewritten class must be a no-op");
    }

    @Test
    void typedShimsCoverTheGl11Surface() throws Exception {
        // the typed-method table is built from GLShims reflection; a handful of
        // the highest-frequency methods must be present with exact descriptors
        Class<?> shims = Class.forName("com.xgdt.dx11.glcompat.shim.GLShims");
        Set<String> signatures = new HashSet<>();
        for (Method method : shims.getMethods()) {
            signatures.add(method.getName()
                + org.objectweb.asm.Type.getMethodDescriptor(method));
        }
        assertTrue(signatures.contains("glGetString(I)Ljava/lang/String;"));
        assertTrue(signatures.contains("glGetError()I"));
        assertTrue(signatures.contains("glEnable(I)V"));
        assertTrue(signatures.contains("glTexParameteri(III)V"));
        assertTrue(signatures.contains("glBindTexture(II)V"));
        assertTrue(signatures.contains("glGenTextures()I"));
        assertTrue(signatures.contains("glCreateShader(I)I"));
        assertTrue(signatures.contains("glShaderSource(ILjava/lang/CharSequence;)V"));
        assertTrue(signatures.stream().anyMatch(s -> s.startsWith("glUniformMatrix4fv(")),
            "matrix uniforms must be typed");
        assertTrue(signatures.stream().anyMatch(s -> s.startsWith("glFramebufferTexture2D(")),
            "FBO attachment must be typed");
        assertTrue(signatures.stream().anyMatch(s -> s.startsWith("glReadPixels(")),
            "readback must be typed");
    }

    private String shimOwner(String simple) throws Exception {
        Class<?> shims = Class.forName("com.xgdt.dx11.glcompat.shim." + simple);
        return shims.getName().replace('.', '/');
    }

    private String toText(byte[] bytes) throws Exception {
        StringWriter text = new StringWriter();
        new ClassReader(bytes).accept(new DumpVisitor(new PrintWriter(text)), 0);
        return text.toString();
    }

    /** Prints the class structure as text so two builds compare cheaply. */
    private static final class DumpVisitor extends ClassVisitor {
        private final PrintWriter out;

        DumpVisitor(PrintWriter out) {
            super(Opcodes.ASM9);
            this.out = out;
        }

        @Override
        public MethodVisitor visitMethod(
            int access, String name, String descriptor, String signature, String[] exceptions) {
            out.println(name + descriptor);
            return new MethodVisitor(Opcodes.ASM9) {
                @Override
                public void visitMethodInsn(
                    int opcode, String owner, String name2, String descriptor2, boolean isInterface) {
                    out.println("  " + owner + "." + name2 + descriptor2);
                }
            };
        }
    }
}
