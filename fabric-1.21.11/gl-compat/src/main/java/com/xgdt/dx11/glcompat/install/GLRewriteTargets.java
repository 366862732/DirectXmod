package com.xgdt.dx11.glcompat.install;

import com.xgdt.dx11.glcompat.shim.GLShims;
import com.xgdt.dx11.glcompat.shim.GLFWShims;
import com.xgdt.dx11.glcompat.shim.ShimFactory;
import java.lang.reflect.Method;
import java.util.HashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Call-site rewrite table.
 *
 * <p>Maps a symbolic GL/GLFW reference (owner, name, descriptor) to the shim
 * class that implements it: the typed {@link GLShims} for the surface with
 * real D3D emulation, {@link GLFWShims} for the three GLFW calls a
 * context-less game must survive, and generated per-owner fallback classes for
 * everything else. The typed-method table is built once by reflection over the
 * shim class, so descriptors always match exactly.</p>
 */
public final class GLRewriteTargets {
    private static final String GL_PACKAGE = "org/lwjgl/opengl/";
    private static final String GLFW_CLASS = "org/lwjgl/glfw/GLFW";
    private static final String RENDER_SYSTEM = "com/mojang/blaze3d/systems/RenderSystem";
    private static final String COMPAT_DEVICES = "com/xgdt/dx11/glcompat/backend/CompatDevices";
    private static final String GPU_DEVICE_DESC = "()Lcom/mojang/blaze3d/systems/GpuDevice;";
    /** Owners eligible for typed shims: GL, GL11..GL46 and their C variants. */
    private static final Set<String> GL_OWNERS = buildGlOwners();
    /** LWJGL class name behind each GL owner, for fallback surface reflection. */
    private static final Map<String, Class<?>> OWNER_CLASSES = new ConcurrentHashMap<>();
    /** name + desc keys of GLShims; built lazily on first rewrite. */
    private static volatile Set<String> typedKeys;

    private GLRewriteTargets() {
    }

    private static Set<String> buildGlOwners() {
        Set<String> owners = new HashSet<>();
        owners.add("GL");
        for (int version = 11; version <= 46; ++version) {
            owners.add("GL" + version);
            owners.add("GL" + version + "C");
        }
        owners.add("GLChecks");
        // ARB aliases mods use directly for per-draw-buffer blending and
        // immutable buffer storage. Only the aliases whose entry points have
        // typed shims are listed; unrelated ARB extensions stay untouched so
        // their absence is still visible.
        owners.add("ARBDrawBuffersBlend");
        owners.add("ARBBufferStorage");
        return owners;
    }

    /**
     * Internal owner name for the shim that should serve this call, or null to
     * leave the call site untouched.
     */
    public static String target(String owner, String name, String desc) {
        // Device accessor rewrite: every non-core call site gets the GlDevice
        // facade while the D3D11 backend is active. Same descriptor as the
        // original, so this is a pure constant-pool retarget.
        if (owner.equals(RENDER_SYSTEM)) {
            boolean accessor = name.equals("getDevice") || name.equals("tryGetDevice");
            return accessor && desc.equals(GPU_DEVICE_DESC) ? COMPAT_DEVICES : null;
        }
        if (owner.equals(GLFW_CLASS)) {
            return GLFWShims.handles(name, desc) ? internal(GLFWShims.class) : null;
        }
        if (!owner.startsWith(GL_PACKAGE)) {
            return null;
        }
        String simple = owner.substring(GL_PACKAGE.length());
        if (simple.isEmpty() || simple.indexOf('/') >= 0 || simple.indexOf('$') >= 0) {
            return null;
        }
        // LWJGL helper classes are not GL entry-point owners, but a few of
        // their methods assume a live GL context. Route the ones with typed
        // shims (GLUtil.setupDebugMessageCallback, WGL context queries) to
        // the shim surface too.
        if (simple.equals("GLUtil")) {
            return isTyped(name, desc) ? internal(GLShims.class) : null;
        }
        if (simple.equals("WGL")) {
            return isTyped(name, desc) ? internal(GLShims.class) : null;
        }
        if (!GL_OWNERS.contains(simple)
            && (simple.startsWith("GLX") || !isGlEntryPointName(name))) {
            return null;
        }
        if (isTyped(name, desc)) {
            return internal(GLShims.class);
        }
        return ShimFactory.ownerFor(simple, owner);
    }

    /**
     * True for a GL entry-point method name ({@code glFoo} / {@code nglFoo}).
     *
     * <p>Extension classes outside the small core owner list (for example
     * {@code ARBSamplerObjects.glGenSamplers()}) still dispatch through the
     * native LWJGL capability pointers when called unrewritten. That pointer
     * is only populated for a real GL context, so on the D3D11 path the call
     * faults inside {@code lwjgl_opengl.dll}. Routing every entry-point method
     * on any top-level {@code org.lwjgl.opengl} owner to shims closes that
     * hole. Helper/factory methods ({@code GLDebugMessageCallback.create},
     * {@code GL.getCapabilities}) are not entry points and stay untouched
     * unless the owner already has an explicit contract. GLX is a different
     * API and is excluded.</p>
     */
    private static boolean isGlEntryPointName(String name) {
        if (name.startsWith("ngl")) {
            return name.length() > 3 && isEntryPointLetter(name.charAt(3));
        }
        if (name.startsWith("gl")) {
            return name.length() > 2 && isEntryPointLetter(name.charAt(2));
        }
        return false;
    }

    private static boolean isEntryPointLetter(char c) {
        return c >= 'A' && c <= 'Z' && c != 'X';
    }

    private static String internal(Class<?> shim) {
        return shim.getName().replace('.', '/');
    }

    private static boolean isTyped(String name, String desc) {
        Set<String> keys = typedKeys;
        if (keys == null) {
            keys = buildTypedKeys();
            typedKeys = keys;
        }
        return keys.contains(name + desc);
    }

    private static Set<String> buildTypedKeys() {
        Set<String> keys = new HashSet<>();
        try {
            for (Method method : GLShims.class.getMethods()) {
                keys.add(method.getName() + org.objectweb.asm.Type.getMethodDescriptor(method));
            }
        } catch (Throwable t) {
            GLRewriteRules.noteRewriteFailure("GLShims", t);
        }
        return Set.copyOf(keys);
    }

    /** Reflection target for a generated fallback surface (LWJGL owner class). */
    public static Class<?> lwjglClass(String owner) {
        try {
            return OWNER_CLASSES.computeIfAbsent(owner, key -> {
                try {
                    return Class.forName(key.replace('/', '.'));
                } catch (ClassNotFoundException e) {
                    return null;
                }
            });
        } catch (Throwable t) {
            return null;
        }
    }
}
