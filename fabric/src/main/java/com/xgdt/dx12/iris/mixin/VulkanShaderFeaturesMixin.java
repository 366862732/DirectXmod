package com.xgdt.dx12.iris.mixin;

import com.mojang.renderpearl.backend.vulkan.init.FeatureSet;
import net.irisshaders.iris.vulkan.VulkanShaderFeatures;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Vulkan feature queries cast the device to VulkanDevice. On DX12 we do not
 * support geometry/tessellation shaders anyway, so report unsupported.
 */
@Mixin(value = VulkanShaderFeatures.class, remap = false)
public abstract class VulkanShaderFeaturesMixin {
    @Inject(method = "isSupported", at = @At("HEAD"), cancellable = true, remap = false)
    private static void dx12$isSupported(FeatureSet feature, CallbackInfoReturnable<Boolean> cir) {
        cir.setReturnValue(false);
    }
}
