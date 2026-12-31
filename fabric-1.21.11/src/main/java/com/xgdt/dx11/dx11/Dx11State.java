package com.xgdt.dx11.dx11;

import com.mojang.blaze3d.shaders.ShaderSource;
import com.mojang.blaze3d.systems.GpuDevice;
import com.mojang.blaze3d.textures.GpuTextureView;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Process-wide owner of the D3D11 device used by the 1.21.11 mixins.
 *
 * <p>The vanilla renderer creates its {@code GlDevice} in
 * {@code RenderSystem.initRenderer}.  The D3D11 mixins replace that call and
 * route {@code flipFrame}/{@code updateVsync} here.  Keeping the state in one
 * class also makes the fullscreen/vsync ordering safe: {@code Window.setMode()}
 * can call {@code updateVsync} before the device exists.</p>
 */
public final class Dx11State {
    private static final Logger LOGGER = LoggerFactory.getLogger("gl4dx11");

    private static volatile @Nullable Dx11Device device;
    private static volatile @Nullable Boolean pendingVsync;
    // The ShaderSource vanilla handed to initRenderer. The GL compatibility
    // layer delegates unknown shader ids to it, so modded pipeline compiles and
    // vanilla pipeline compiles keep sharing one source.
    private static volatile @Nullable ShaderSource shaderSource;
    // The main render target of the current frame, recorded by
    // presentTexture. GL "framebuffer 0" from the compatibility layer draws
    // into it so mod GL output lands in the game's frame.
    private static volatile @Nullable GpuTextureView mainTarget;

    private Dx11State() {
    }

    public static boolean isActive() {
        Dx11Device current = device;
        return current != null && !current.isClosed();
    }

    /**
     * The live backend device, or null before initialization / after close.
     *
     * <p>Independent of {@code RenderSystem.getDevice()}: once the
     * compatibility layer substitutes its {@code GlDevice} facade, the
     * render-system accessor returns the facade, while core code that needs
     * the actual D3D11 implementation has to keep using this one.</p>
     */
    public static @Nullable GpuDevice activeDevice() {
        Dx11Device current = device;
        return current != null && !current.isClosed() ? current : null;
    }

    /**
     * Creates the D3D11 device and returns it as the {@code GpuDevice} that
     * {@code RenderSystem.DEVICE} must point at.
     */
    public static GpuDevice init(long windowHandle, @Nullable ShaderSource shaderSource) {
        Dx11Device current = device;
        if (current != null && !current.isClosed()) {
            return current;
        }
        Dx11Device created = Dx11Device.create(windowHandle, shaderSource);
        device = created;
        Dx11State.shaderSource = shaderSource;
        Boolean vsync = pendingVsync;
        if (vsync != null) {
            created.setVsync(vsync);
        }
        LOGGER.info("[dx11] Device ready: {}", created.getImplementationInformation());
        return created;
    }

    /**
     * The vanilla {@code ShaderSource} captured at device init, or null before
     * initialization. Used by {@code GlCompatService} to resolve vanilla
     * shaders after the compatibility layer injects its own sources.
     */
    public static @Nullable ShaderSource vanillaShaderSource() {
        return shaderSource;
    }

    /** Records the target presented this frame; queried for GL framebuffer 0. */
    public static void noteMainTarget(GpuTextureView view) {
        mainTarget = view;
    }

    /**
     * The game's main render target for the current frame, or null before the
     * first present. GL framebuffer 0 from the compatibility layer maps here.
     */
    public static @Nullable GpuTextureView currentMainTarget() {
        return mainTarget;
    }

    public static void flipFrame(long windowHandle) {
        Dx11Device current = device;
        if (current != null && !current.isClosed()) {
            current.flipFrame(windowHandle);
        }
    }

    public static void setVsync(boolean vsync) {
        pendingVsync = vsync;
        Dx11Device current = device;
        if (current != null && !current.isClosed()) {
            current.setVsync(vsync);
        }
    }

    /** Releases the device if it has not already been closed by Minecraft. */
    public static void close() {
        Dx11Device current = device;
        device = null;
        if (current != null) {
            current.close();
        }
    }
}
