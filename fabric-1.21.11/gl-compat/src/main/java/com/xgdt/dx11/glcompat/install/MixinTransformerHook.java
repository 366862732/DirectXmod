package com.xgdt.dx11.glcompat.install;

import com.xgdt.dx11.glcompat.GlCompatLog;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.concurrent.atomic.AtomicBoolean;
import org.spongepowered.asm.mixin.transformer.IMixinTransformer;

/**
 * Installs the GL call interception by wrapping Fabric Loader's Mixin class
 * transformer.
 *
 * <p>Knot delegates every class it defines to exactly one call site
 * ({@code KnotClassDelegate.getPostMixinClassByteArray} calls
 * {@code getMixinTransformer().transformClassBytes(name, name, bytes)}). The
 * loader holds that transformer in the private {@code mixinTransformer} field
 * of the package-private {@code KnotClassDelegate}, reachable from the mod
 * class loader (loader classes live on the parent tier). Replacing the field
 * with a delegating wrapper redirects every class transformation through the
 * wrapper, which rewrites {@code org.lwjgl.opengl} call sites after the real
 * mixins have applied.</p>
 *
 * <p>Everything here is guarded reflection: any unexpected loader layout
 * logs a warning and leaves the layer disabled instead of breaking the game.</p>
 */
public final class MixinTransformerHook {
    private static final AtomicBoolean INSTALLED = new AtomicBoolean(false);

    private MixinTransformerHook() {
    }

    public static boolean isInstalled() {
        return INSTALLED.get();
    }

    /** Idempotent install; safe to call from preLaunch and client init. */
    public static synchronized void install() {
        if (INSTALLED.get()) {
            return;
        }
        try {
            ClassLoader knot = MixinTransformerHook.class.getClassLoader();
            Object delegate = knotDelegate(knot);
            if (delegate == null) {
                GlCompatLog.warnOnce("delegate", "could not reach the Knot class loader delegate; layer disabled");
                return;
            }
            Field field = delegate.getClass().getDeclaredField("mixinTransformer");
            field.setAccessible(true);
            Object current = field.get(delegate);
            if (current instanceof GlCompatTransformer) {
                INSTALLED.set(true);
                return;
            }
            if (current == null) {
                // Transformers initialize on the first transformed class. Kick
                // them now so the wrapper wraps the real transformer, not null.
                initializeTransformers(knot);
                current = field.get(delegate);
                if (current == null) {
                    current = mixinServiceTransformer();
                }
            }
            if (current == null) {
                GlCompatLog.warnOnce("not-available", "Mixin transformer not available yet; layer disabled");
                return;
            }
            field.set(delegate, new GlCompatTransformer((IMixinTransformer) current, knot));
            INSTALLED.set(true);
            GlCompatLog.info("transformer hook installed (wrapping {})", current.getClass().getName());
        } catch (Throwable t) {
            GlCompatLog.warnOnce(
                "install-failed:" + t.getClass().getSimpleName(),
                "transformer hook could not install ({}); GL compatibility layer disabled",
                t.toString());
        }
    }

    private static Object knotDelegate(ClassLoader knot) throws ReflectiveOperationException {
        Method getDelegate = knot.getClass().getDeclaredMethod("getDelegate");
        getDelegate.setAccessible(true);
        return getDelegate.invoke(knot);
    }

    private static void initializeTransformers(ClassLoader knot) throws ReflectiveOperationException {
        Method initialize = knot.getClass().getMethod("initializeTransformers");
        initialize.setAccessible(true);
        try {
            initialize.invoke(knot);
        } catch (IllegalStateException alreadyInitialized) {
            // fine: the field read below picks up the transformer
        }
    }

    /** Fallback accessor used by older/newer loader layouts. */
    private static Object mixinServiceTransformer() throws ReflectiveOperationException {
        Class<?> service = Class.forName("net.fabricmc.loader.impl.launch.knot.MixinServiceKnot");
        Method getTransformer = service.getDeclaredMethod("getTransformer");
        getTransformer.setAccessible(true);
        return getTransformer.invoke(null);
    }
}
