package com.xgdt.dx11.glcompat.shim;

import com.xgdt.dx11.glcompat.GlCompatLog;
import com.xgdt.dx11.glcompat.install.GLRewriteTargets;
import com.xgdt.dx11.glcompat.shim.gen.GenHolder;
import java.lang.invoke.MethodHandles;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Label;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;

/**
 * Generated fallback shims for the GL long tail.
 *
 * <p>One class is generated per referenced GL owner (GL11, GL20, ...), created
 * on demand from the owner's full LWJGL method surface: every public static
 * method gets a descriptor-identical stub that logs once and returns the
 * type's zero value (null for references). Mods probing unimplemented
 * features therefore see harmless returns instead of crashes; what they do
 * with a null/zero is their own degradation path, exactly like on drivers
 * missing an extension.</p>
 */
public final class ShimFactory {
    private static final String GEN_PACKAGE_INTERNAL = "com/xgdt/dx11/glcompat/shim/gen";
    private static final MethodHandles.Lookup LOOKUP = MethodHandles.lookup();
    private static final Map<String, String> GENERATED = new ConcurrentHashMap<>();
    private static final Object LOCK = new Object();

    private ShimFactory() {
    }

    /** Internal name of the fallback shim class for one GL owner. */
    public static String ownerFor(String simpleOwner, String ownerInternal) {
        String internal = GENERATED.get(simpleOwner);
        if (internal != null) {
            return internal;
        }
        synchronized (LOCK) {
            internal = GENERATED.get(simpleOwner);
            if (internal != null) {
                return internal;
            }
            internal = GEN_PACKAGE_INTERNAL + "/Fallback" + simpleOwner;
            try {
                byte[] bytes = generate(internal, ownerInternal);
                GenHolder.LOOKUP.defineClass(bytes);
                GENERATED.put(simpleOwner, internal);
                return internal;
            } catch (Throwable t) {
                // last resort: point the calls back at the original owner, so
                // the game behaves exactly like without the layer
                GlCompatLog.warnOnce(
                    "gen" + simpleOwner,
                    "could not generate fallback shim for {}: {}; calls stay unfiltered",
                    simpleOwner, t.toString());
                GENERATED.put(simpleOwner, ownerInternal);
                return ownerInternal;
            }
        }
    }

    private static byte[] generate(String internalName, String ownerInternal) {
        Set<Method> methods = collectSurface(ownerInternal);
        String ownerName = ownerInternal.substring(ownerInternal.lastIndexOf('/') + 1);
        ClassWriter writer = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        writer.visit(Opcodes.V1_8, Opcodes.ACC_PUBLIC | Opcodes.ACC_FINAL, internalName,
            null, "java/lang/Object", null);
        for (Method method : methods) {
            String desc = Type.getMethodDescriptor(method);
            MethodVisitor visitor = writer.visitMethod(
                Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC | Opcodes.ACC_SYNTHETIC,
                method.getName(), desc, null, null);
            visitor.visitCode();
            visitor.visitLdcInsn(ownerName + "." + method.getName());
            visitor.visitLdcInsn("unsupported GL call " + ownerName + "." + method.getName()
                + " (compat layer fallback); no-op");
            // varargs: push an empty Object[] (ANEWARRAY pops the array length)
            visitor.visitInsn(Opcodes.ICONST_0);
            visitor.visitTypeInsn(Opcodes.ANEWARRAY, "java/lang/Object");
            visitor.visitMethodInsn(
                Opcodes.INVOKESTATIC,
                "com/xgdt/dx11/glcompat/GlCompatLog",
                "warnOnce",
                "(Ljava/lang/String;Ljava/lang/String;[Ljava/lang/Object;)V",
                false);
            Type returnType = Type.getReturnType(desc);
            switch (returnType.getSort()) {
                case Type.VOID -> visitor.visitInsn(Opcodes.RETURN);
                case Type.BOOLEAN, Type.CHAR, Type.BYTE, Type.SHORT, Type.INT -> {
                    visitor.visitInsn(Opcodes.ICONST_0);
                    visitor.visitInsn(Opcodes.IRETURN);
                }
                case Type.LONG -> {
                    visitor.visitInsn(Opcodes.LCONST_0);
                    visitor.visitInsn(Opcodes.LRETURN);
                }
                case Type.FLOAT -> {
                    visitor.visitInsn(Opcodes.FCONST_0);
                    visitor.visitInsn(Opcodes.FRETURN);
                }
                case Type.DOUBLE -> {
                    visitor.visitInsn(Opcodes.DCONST_0);
                    visitor.visitInsn(Opcodes.DRETURN);
                }
                default -> {
                    visitor.visitInsn(Opcodes.ACONST_NULL);
                    visitor.visitInsn(Opcodes.ARETURN);
                }
            }
            visitor.visitMaxs(0, 0);
            visitor.visitEnd();
        }
        writer.visitEnd();
        return writer.toByteArray();
    }

    /** Public static methods of the LWJGL owner class (the whole inherited surface). */
    private static Set<Method> collectSurface(String ownerInternal) {
        java.util.LinkedHashSet<Method> methods = new java.util.LinkedHashSet<>();
        Class<?> owner = GLRewriteTargets.lwjglClass(ownerInternal);
        if (owner == null) {
            return methods;
        }
        for (Method method : owner.getMethods()) {
            if (Modifier.isStatic(method.getModifiers())) {
                methods.add(method);
            }
        }
        return methods;
    }
}
