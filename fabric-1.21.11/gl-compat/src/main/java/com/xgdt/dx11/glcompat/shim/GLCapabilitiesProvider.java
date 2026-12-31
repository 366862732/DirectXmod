package com.xgdt.dx11.glcompat.shim;

import com.xgdt.dx11.dx11.GlCompatService;
import com.xgdt.dx11.glcompat.GlCompatLog;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.nio.ByteBuffer;
import java.util.Set;
import org.lwjgl.PointerBuffer;
import org.lwjgl.opengl.GLCapabilities;
import org.lwjgl.system.APIUtil;
import org.lwjgl.system.FunctionProvider;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.system.Platform;
import org.lwjgl.system.SharedLibrary;

/**
 * Builds a {@link GLCapabilities} without an OpenGL context.
 *
 * <p>LWJGL populates capabilities from a live context, which cannot exist on
 * the D3D11 path. Mods still query {@code GL.getCapabilities()} for version and
 * extension flags, sometimes from code that must run during
 * {@code RenderSystem.initRenderer}. The call-site rewrite serves this
 * synthetic instance instead of throwing "No GLCapabilities instance set for
 * the current thread".</p>
 *
 * <p>Version flags are derived from the set passed to the constructor, not
 * from the stub function addresses. The advertised baseline is the OpenGL 3.3
 * level Minecraft itself requires plus the few ARB extensions whose entry
 * points the typed shims implement: that keeps mods on the paths the compat
 * layer can serve, instead of letting a fake "OpenGL 4.5 + every extension"
 * profile route them into raw paths that only exist on a real GL driver.</p>
 */
public final class GLCapabilitiesProvider {
    private static final long DUMMY_ADDRESS = 0x1L;

    /**
     * Version names LWJGL uses to gate the core boolean flags.
     *
     * <p>The baseline stays at OpenGL 3.3 so mods do not route into raw 4.x
     * entry points. {@code GL_ARB_buffer_storage} is the one advertised
     * extension with a real shim: {@code glBufferStorage} allocates immutable
     * storage and the typed {@code glMapBufferRange} path maps it, which
     * persistent upload rings probe for. Without it they fall back to one
     * glBufferData + glCopyBufferSubData per upload.</p>
     */
    private static final Set<String> BASELINE_VERSIONS = Set.of(
        "OpenGL11", "OpenGL12", "OpenGL13",
        "OpenGL20", "OpenGL21",
        "OpenGL30", "OpenGL31", "OpenGL32", "OpenGL33",
        "GL_ARB_draw_buffers", "GL_ARB_draw_buffers_blend",
        "GL_ARB_buffer_storage");
    /** Compute is only advertised when the device is feature level 11.0+. */
    private static final Set<String> COMPUTE_VERSIONS = Set.of(
        "GL_ARB_compute_shader", "GL_ARB_shader_image_load_store");

    private static volatile boolean builtWithCompute;
    private static volatile GLCapabilities instance;
    /**
     * LWJGL's real {@code GL.getCapabilities()} reads the private per-thread
     * {@code capabilitiesTLS} field. Unrewritten LWJGL helpers still call it
     * on whatever thread a mod uses, so every synthetic lookup also seeds that
     * thread-local. Only the Java thread-local is populated: the native JNIEnv
     * address table is left untouched because this layer serves every entry
     * point through shims and the synthetic function addresses are
     * placeholders, not callable code.
     */
    private static final ThreadLocal<GLCapabilities> THREAD_CAPABILITIES =
        new ThreadLocal<>();
    /** Resolved {@code GL.capabilitiesTLS}, or null when LWJGL GL is unavailable. */
    private static volatile ThreadLocal<GLCapabilities> lwjglTls;
    private static volatile boolean lwjglTlsResolved;
    /**
     * Returned by {@code GL.getFunctionProvider()}: OpenGL extension entry
     * points resolve to NULL because no GL driver exists, while WGL queries
     * resolve against the system {@code opengl32.dll} so LWJGL's WGL helper
     * class can initialize its mandatory exports on Windows. Capabilities are
     * synthesized separately and advertise only the typed shim surface.
     */
    private static final FunctionProvider DISPATCH_FUNCTION_PROVIDER =
        new DispatchFunctionProvider();

    private GLCapabilitiesProvider() {
    }

    public static FunctionProvider functionProvider() {
        return DISPATCH_FUNCTION_PROVIDER;
    }

    public static GLCapabilities capabilities() {
        final boolean compute = GlCompatService.supportsCompute();
        GLCapabilities caps = instance;
        if (caps != null && builtWithCompute == compute) {
            installForCurrentThread(caps);
            return caps;
        }
        return create(compute);
    }

    private static synchronized GLCapabilities create(boolean compute) {
        GLCapabilities existing = instance;
        if (existing != null && builtWithCompute == compute) {
            return existing;
        }
        try {
            java.util.Set<String> versions = BASELINE_VERSIONS;
            if (compute) {
                versions = new java.util.HashSet<>(BASELINE_VERSIONS);
                versions.addAll(COMPUTE_VERSIONS);
                versions = Set.copyOf(versions);
            }
            Constructor<GLCapabilities> constructor = GLCapabilities.class.getDeclaredConstructor(
                FunctionProvider.class, Set.class, boolean.class, java.util.function.IntFunction.class);
            constructor.setAccessible(true);
            GLCapabilities created = constructor.newInstance(
                new StubFunctionProvider(compute),
                versions,
                false,
                (java.util.function.IntFunction<PointerBuffer>) PointerBuffer::allocateDirect);
            instance = created;
            builtWithCompute = compute;
            installForCurrentThread(created);
            return created;
        } catch (Throwable t) {
            GlCompatLog.warn(
                "could not synthesize GLCapabilities ({}); mods probing capabilities get null",
                t.toString());
            return null;
        }
    }

    /**
     * Equivalent of {@code GL.setCapabilities} on the emulated path. A null
     * argument leaves the synthetic capabilities seeded rather than clearing
     * them, so later helpers cannot observe a context-less thread on a backend
     * that has no concept of unbinding its device context.
     */
    public static void setCapabilities(GLCapabilities capabilities) {
        if (capabilities == null) {
            capabilities();
        } else {
            installForCurrentThread(capabilities);
        }
    }

    /**
     * Seeds real LWJGL per-thread capabilities so unrewritten
     * {@code org.lwjgl.*} helpers resolve the same synthetic object returned
     * by this layer's rewritten call sites.  Some runtimes have no LWJGL
     * native library loaded (unit tests); there the reflective lookup fails
     * once and is remembered, leaving rewritten call sites fully functional.
     */
    private static void installForCurrentThread(GLCapabilities caps) {
        if (THREAD_CAPABILITIES.get() == caps) {
            return;
        }
        ThreadLocal<GLCapabilities> tls = lwjglThreadCapabilities();
        if (tls == null) {
            return;
        }
        try {
            tls.set(caps);
            THREAD_CAPABILITIES.set(caps);
        } catch (Throwable t) {
            GlCompatLog.warnOnce(
                "caps-thread-" + t.getClass().getName(),
                "could not seed LWJGL thread capabilities ({}); unrewritten "
                    + "LWJGL capability lookups may still see no context",
                t.toString());
        }
    }

    private static ThreadLocal<GLCapabilities> lwjglThreadCapabilities() {
        if (lwjglTlsResolved) {
            return lwjglTls;
        }
        synchronized (GLCapabilitiesProvider.class) {
            if (lwjglTlsResolved) {
                return lwjglTls;
            }
            lwjglTlsResolved = true;
            try {
                Field field = org.lwjgl.opengl.GL.class.getDeclaredField("capabilitiesTLS");
                field.setAccessible(true);
                Object value = field.get(null);
                if (value instanceof ThreadLocal<?> raw) {
                    @SuppressWarnings("unchecked")
                    ThreadLocal<GLCapabilities> tls =
                        (ThreadLocal<GLCapabilities>) raw;
                    lwjglTls = tls;
                } else {
                    GlCompatLog.warnOnce(
                        "caps-tls-shape",
                        "LWJGL capabilities thread-local has unexpected type {}; "
                            + "unrewritten LWJGL capability lookups are not seeded",
                        value == null ? "null" : value.getClass().getName());
                }
            } catch (Throwable t) {
                GlCompatLog.warnOnce(
                    "caps-thread-" + t.getClass().getName(),
                    "could not seed LWJGL thread capabilities ({}); unrewritten "
                        + "LWJGL capability lookups may still see no context",
                    t.toString());
            }
            return lwjglTls;
        }
    }

    /**
     * Decodes a NUL-terminated function-name buffer into a plain string.
     * LWJGL passes a direct buffer and reads it with an explicit length, so
     * the terminator is part of the returned string.
     */
    private static String decodeFunctionName(ByteBuffer functionName) {
        String name = MemoryUtil.memASCII(functionName, functionName.remaining());
        int end = name.length();
        while (end > 0 && name.charAt(end - 1) == '\0') {
            --end;
        }
        return name.substring(0, end);
    }

    private static final class StubFunctionProvider implements FunctionProvider {
        private final boolean compute;

        private StubFunctionProvider(boolean compute) {
            this.compute = compute;
        }

        @Override
        public long getFunctionAddress(ByteBuffer functionName) {
            // Some clients gate compute on the entry-point pointer, not only
            // on the extension flag: report the dispatch entry points as
            // absent when the adapter is feature level 10.x.
            if (!this.compute) {
                String name = decodeFunctionName(functionName);
                if (name.equals("glDispatchCompute") || name.equals("glDispatchComputeIndirect")) {
                    return MemoryUtil.NULL;
                }
            }
            return DUMMY_ADDRESS;
        }
    }

    /**
     * FunctionProvider handed to code that asks LWJGL's {@code GL} class for
     * the library provider. GL entry points stay NULL (there is no GL driver),
     * but WGL names resolve from the real {@code opengl32.dll} on Windows.
     * Sodium's RenderSystem hook calls {@code WGL.wglGetCurrentContext()},
     * which makes LWJGL's {@code WGL.Functions} initialize its mandatory
     * entry points through this provider; returning NULL for those names
     * would abort class initialization before the context-less call can
     * return 0.
     */
    private static final class DispatchFunctionProvider implements FunctionProvider {
        private volatile SharedLibrary opengl32;
        private volatile boolean opengl32Resolved;

        @Override
        public long getFunctionAddress(ByteBuffer functionName) {
            String name = decodeFunctionName(functionName);
            if (!name.startsWith("wgl")) {
                return MemoryUtil.NULL;
            }
            SharedLibrary library = opengl32();
            if (library == null) {
                return MemoryUtil.NULL;
            }
            return library.getFunctionAddress(name);
        }

        private SharedLibrary opengl32() {
            if (!opengl32Resolved) {
                synchronized (this) {
                    if (!opengl32Resolved) {
                        if (Platform.get() == Platform.WINDOWS) {
                            try {
                                opengl32 = APIUtil.apiCreateLibrary("opengl32");
                            } catch (Throwable t) {
                                GlCompatLog.warnOnce(
                                    "wgl-provider",
                                    "could not load opengl32 for WGL probes ({}); "
                                        + "WGL entry points report absent",
                                    t.toString());
                            }
                        }
                        opengl32Resolved = true;
                    }
                }
            }
            return opengl32;
        }
    }
}
