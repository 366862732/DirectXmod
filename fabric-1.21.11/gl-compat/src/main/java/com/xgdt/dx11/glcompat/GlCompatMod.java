package com.xgdt.dx11.glcompat;

import com.xgdt.dx11.dx11.GlCompatService;
import com.xgdt.dx11.dx11.GlSamplerNames;
import com.xgdt.dx11.dx11.GlTextureNames;
import com.xgdt.dx11.glcompat.install.MixinTransformerHook;
import net.fabricmc.api.ClientModInitializer;

/**
 * Client entrypoint for the GL compatibility layer.
 *
 * <p>The transformer hook installs in {@link GlCompatPreLaunch}; this
 * entrypoint only re-attempts installation as a safety net (loader versions
 * that initialise transformers later) and logs the final state.</p>
 */
public final class GlCompatMod implements ClientModInitializer {
    @Override
    public void onInitializeClient() {
        GlCompatConfig.load();
        GlCompatService.setProbesEnabled(GlCompatConfig.probes());
        if (!GlCompatConfig.enabled()) {
            return;
        }
        // Safety net for loader layouts where preLaunch ran before the core
        // probe was available; registration is idempotent.
        GlTextureNames.activate();
        GlSamplerNames.activate();
        MixinTransformerHook.install();
        if (MixinTransformerHook.isInstalled()) {
            GlCompatLog.info(
                "OpenGL compatibility layer active ({}); raw GL calls from mods are translated onto D3D11",
                GlCompatBuild.ID);
        } else {
            GlCompatLog.info("transformer hook not installed (see earlier log line for the reason)");
        }
    }
}
