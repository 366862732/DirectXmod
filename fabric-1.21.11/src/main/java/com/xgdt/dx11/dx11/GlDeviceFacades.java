package com.xgdt.dx11.dx11;

import com.mojang.blaze3d.opengl.GlDevice;
import com.mojang.blaze3d.systems.GpuDevice;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Registration point for the optional GL compatibility layer's {@link GlDevice}
 * facade.
 *
 * <p>Vanilla {@code RenderSystem.initRenderer} constructs a {@code GlDevice} and
 * then finishes initializing the render system. The D3D11 backend cannot run
 * that constructor (it creates a GL context), so the core mixin used to cancel
 * the whole method. Cancelling the method also suppressed every mod hook on its
 * {@code RETURN}/{@code TAIL} point, which is where OpenGL-era mods initialize
 * their GL-side global state.</p>
 *
 * <p>The compatibility jar registers a factory here. When one is present the
 * mixin lets the vanilla body run and substitutes the facade for the
 * {@code new GlDevice(...)} expression, so the method completes normally and
 * all mod hooks fire. Without the optional jar no factory exists and the mixin
 * keeps its self-contained initialization path.</p>
 */
public final class GlDeviceFacades {
    private static final Logger LOGGER = LoggerFactory.getLogger("gl4dx11");

    /** Creates the facade for a live backend device, or null if it cannot. */
    @FunctionalInterface
    public interface Factory {
        @Nullable GlDevice create(GpuDevice device);
    }

    private static volatile @Nullable Factory factory;
    private static volatile @Nullable GlDevice facade;
    private static volatile @Nullable GpuDevice facadeDelegate;

    private GlDeviceFacades() {
    }

    /** Registers the factory. The first registration wins. */
    public static void register(Factory newFactory) {
        if (newFactory == null) {
            throw new NullPointerException("factory");
        }
        if (factory == newFactory) {
            return;
        }
        synchronized (GlDeviceFacades.class) {
            if (factory == null) {
                factory = newFactory;
                LOGGER.info("[dx11] GlDevice facade factory registered");
            } else if (factory != newFactory) {
                LOGGER.warn("[dx11] GlDevice facade factory already registered; keeping the first");
            }
        }
    }

    /** True once the optional compatibility jar has registered its factory. */
    public static boolean isRegistered() {
        return factory != null;
    }

    /**
     * Returns the facade for {@code device}, creating and caching it on first
     * use. Returns null when no factory is registered or the factory failed.
     */
    public static @Nullable GlDevice create(GpuDevice device) {
        Factory current = factory;
        if (current == null) {
            return null;
        }
        GlDevice cached = facade;
        if (cached != null && facadeDelegate == device) {
            return cached;
        }
        synchronized (GlDeviceFacades.class) {
            if (facade == null || facadeDelegate != device) {
                try {
                    GlDevice created = current.create(device);
                    if (created == null) {
                        return null;
                    }
                    facade = created;
                    facadeDelegate = device;
                } catch (Throwable t) {
                    LOGGER.warn("[dx11] could not create the GlDevice facade", t);
                    return null;
                }
            }
            return facade;
        }
    }

    /** Drops the registration and cache. Visible for tests. */
    static void resetForTest() {
        synchronized (GlDeviceFacades.class) {
            factory = null;
            facade = null;
            facadeDelegate = null;
        }
    }
}
