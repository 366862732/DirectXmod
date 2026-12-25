package com.xgdt.dx12.iris.mixin;

import net.irisshaders.iris.gl.IrisLimits;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(value = IrisLimits.class, remap = false)
public abstract class IrisLimitsMixin {
    @Inject(method = "maxColorAttachments", at = @At("HEAD"), cancellable = true, remap = false)
    private static void dx12$maxColorAttachments(CallbackInfoReturnable<Integer> cir) {
        cir.setReturnValue(8);
    }
}
