package com.xgdt.dx12.iris.mixin;

import com.mojang.blaze3d.systems.RenderSystem;
import com.xgdt.dx12.iris.Dx12RenderBackend;
import net.irisshaders.iris.Iris;
import net.irisshaders.iris.backend.RenderBackend;
import net.irisshaders.iris.pipeline.GraphicsBackend;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Mutable;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(value = Iris.class, remap = false)
public abstract class IrisBackendMixin {
    @Shadow
    @Mutable
    private static RenderBackend renderBackend;

    @Inject(method = "initializeRenderBackend", at = @At("HEAD"), cancellable = true, remap = false)
    private static void dx12$initializeRenderBackend(CallbackInfo ci) {
        GraphicsBackend.initialize(RenderSystem.getDevice());
        renderBackend = new Dx12RenderBackend();
        Iris.logger.info("Iris DX12: initialized DirectX 12 render backend");
        ci.cancel();
    }
}
