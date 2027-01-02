package com.xgdt.dx12.mixin;

import com.xgdt.dx12.dx12.Dx12PipelineWarmup;
import net.minecraft.client.renderer.ShaderManager;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Schedules DX12 warmup of lazy pipelines after a shader reload is applied. */
@Mixin(ShaderManager.class)
public class ShaderManagerApplyMixin {
    @Inject(method = "apply", at = @At("TAIL"), remap = false)
    private void dx12$warmupLazyPipelines(CallbackInfo ci) {
        Dx12PipelineWarmup.onShaderApply(this);
    }
}
