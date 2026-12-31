package com.xgdt.dx11.glcompat;

import com.xgdt.dx11.dx11.GlCompatService;
import com.xgdt.dx11.dx11.GlDeviceFacades;
import com.xgdt.dx11.dx11.GlSamplerNames;
import com.xgdt.dx11.dx11.GlTextureNames;
import com.xgdt.dx11.glcompat.backend.CompatDevices;
import com.xgdt.dx11.glcompat.install.MixinTransformerHook;
import net.fabricmc.loader.api.entrypoint.PreLaunchEntrypoint;

/**
 * {@code preLaunch} entrypoint.
 *
 * <p>Fabric runs this before the game starts and before any mod client
 * entrypoint, which is what makes the interception complete: every mod class
 * loads after this point, so every mod OpenGL call site gets rewritten.
 * Installing inside {@code onInitializeClient} would miss mods that initialise
 * before us.</p>
 *
 * <p>The D3D11 probe runs here as well (it is idempotent and cached in the
 * core): when the probe fails, the vanilla OpenGL renderer stays in charge and
 * the compatibility layer must not install, leaving the GL path untouched.</p>
 */
public final class GlCompatPreLaunch implements PreLaunchEntrypoint {
    @Override
    public void onPreLaunch() {
        GlCompatLog.info("build {} features={}", GlCompatBuild.ID, GlCompatBuild.FEATURES);
        GlCompatConfig.load();
        GlCompatService.setProbesEnabled(GlCompatConfig.probes());
        if (!GlCompatConfig.enabled()) {
            GlCompatLog.info("disabled by configuration; not installing");
            return;
        }
        // Decide via the same probe the core uses for backend selection. On
        // non-Windows or probe-failure machines nothing happens here and the
        // vanilla GL path runs exactly as without this jar.
        try {
            Class<?> config = Class.forName("com.xgdt.dx11.config.Dx11Config");
            boolean requested = (boolean) config.getMethod("isDx11Requested").invoke(null);
            if (!requested) {
                GlCompatLog.info("D3D11 backend not requested; not installing");
                return;
            }
            config.getMethod("ensureProbe").invoke(null);
            boolean ok = (boolean) config.getMethod("probeOk").invoke(null);
            if (!ok) {
                GlCompatLog.info("D3D11 probe failed; vanilla OpenGL stays in charge; not installing");
                return;
            }
        } catch (ReflectiveOperationException e) {
            GlCompatLog.warn("could not query the core backend probe ({}); not installing", e.toString());
            return;
        }
        // Engine textures and samplers expose synthetic GL names from this
        // point on; the compat backend resolves those names to the D3D11
        // objects.
        GlTextureNames.activate();
        GlSamplerNames.activate();
        // Let RenderSystem.initRenderer complete normally with this layer's
        // GlDevice facade substituted for the vanilla construction. That keeps
        // every mod's RETURN/TAIL hook on initRenderer alive, including the
        // hooks that initialize GL-side global state.
        GlDeviceFacades.register(CompatDevices::glFacadeFor);
        MixinTransformerHook.install();
    }
}
