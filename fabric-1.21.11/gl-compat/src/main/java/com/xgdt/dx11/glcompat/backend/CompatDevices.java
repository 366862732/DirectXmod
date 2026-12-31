package com.xgdt.dx11.glcompat.backend;

import com.mojang.blaze3d.opengl.GlCompatDevice;
import com.mojang.blaze3d.opengl.GlDevice;
import com.mojang.blaze3d.systems.GpuDevice;
import com.mojang.blaze3d.systems.RenderSystem;
import com.xgdt.dx11.dx11.Dx11State;
import com.xgdt.dx11.glcompat.GlCompatLog;
import org.jspecify.annotations.Nullable;

/**
 * Entry points substituted for {@code RenderSystem.getDevice()} /
 * {@code tryGetDevice()} in transformed classes.
 *
 * <p>When the D3D11 backend is active these return the {@link GlCompatDevice}
 * facade so mods that cast the device to {@code GlDevice} succeed. When it is
 * not active the original device is returned untouched, which keeps the
 * vanilla GL path (and the non-Windows/testing path) byte-for-byte
 * behaviourally identical.</p>
 */
public final class CompatDevices {
    private static volatile @Nullable GpuDevice facade;
    private static volatile @Nullable GpuDevice delegate;

    private CompatDevices() {
    }

    /** Replacement for {@code RenderSystem.getDevice()}. */
    public static GpuDevice getDevice() {
        GpuDevice real = RenderSystem.getDevice();
        if (!Dx11State.isActive()) {
            return real;
        }
        // The facade factory may already have installed the facade as
        // RenderSystem.DEVICE (the initRenderer path does exactly that).
        // Returning it unchanged prevents a second wrapper around ourselves.
        if (real instanceof GlCompatDevice) {
            return real;
        }
        GpuDevice current = facade;
        return current != null ? current : facadeFor(real);
    }

    /** Replacement for {@code RenderSystem.tryGetDevice()}. */
    public static @Nullable GpuDevice tryGetDevice() {
        GpuDevice real = RenderSystem.tryGetDevice();
        if (real == null || !Dx11State.isActive()) {
            return real;
        }
        if (real instanceof GlCompatDevice) {
            return real;
        }
        GpuDevice current = facade;
        return current != null ? current : facadeFor(real);
    }

    /**
     * Factory entry point used by the core's {@code GlDeviceFacades} registry:
     * the facade must be a real {@code GlDevice}, or the registry falls back to
     * the vanilla construction path.
     */
    public static @Nullable GlDevice glFacadeFor(GpuDevice real) {
        GpuDevice wrapped = facadeFor(real);
        return wrapped instanceof GlDevice gl ? gl : null;
    }

    /**
     * Returns the facade for a real device. Exposed for tests; the rewrite
     * targets only call {@link #getDevice()} / {@link #tryGetDevice()}.
     */
    public static synchronized GpuDevice facadeFor(GpuDevice real) {
        // Already a facade (the initRenderer path stores it in DEVICE before
        // mod hooks run): do not wrap it again, or delegation recurses.
        if (real instanceof GlDevice) {
            return real;
        }
        if (!Dx11State.isActive()) {
            return real;
        }
        delegate = real;
        GpuDevice current = facade;
        if (current == null) {
            try {
                current = GlCompatDevice.allocate();
                facade = current;
                GlCompatLog.info(
                    "GlDevice compatibility facade active (directStateAccess and GL texture names translated)");
            } catch (Throwable t) {
                // Falling back to the real device preserves the pre-fix
                // behaviour (a GlDevice cast fails) instead of taking the
                // whole launch down.
                GlCompatLog.warnOnce(
                    "facade-alloc",
                    "could not allocate the GlDevice compatibility facade; "
                        + "GlDevice casts from mods will keep failing ({})",
                    t.toString());
                return real;
            }
        }
        return current;
    }

    /**
     * The real device the facade delegates to. Resolved from the core's live
     * backend device, never from {@code RenderSystem.getDevice()}: after the
     * facade is installed the latter returns the facade itself.
     */
    public static @Nullable GpuDevice delegate() {
        GpuDevice real = Dx11State.activeDevice();
        if (real != null) {
            delegate = real;
        }
        return delegate;
    }

    /** Test hook: drops the cached facade/delegate. */
    static void resetForTest() {
        facade = null;
        delegate = null;
    }
}
