package com.xgdt.dx12.iris.mixin;

import com.mojang.renderpearl.api.device.GpuDevice;
import net.irisshaders.iris.pipeline.GraphicsBackend;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Mutable;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * DX12 is not an Iris GraphicsBackend enum value. Report VULKAN so Iris uses
 * explicit Vulkan-layout GLSL / push constants, while our Dx12RenderBackend
 * services all rendering through D3D12.
 */
@Mixin(value = GraphicsBackend.class, remap = false)
public abstract class GraphicsBackendMixin {
    @Shadow
    @Mutable
    private static GraphicsBackend active;

    @Inject(method = "initialize", at = @At("HEAD"), cancellable = true, remap = false)
    private static void dx12$initialize(GpuDevice device, CallbackInfo ci) {
        active = GraphicsBackend.VULKAN;
        ci.cancel();
    }

    @Inject(method = "fromName", at = @At("HEAD"), cancellable = true, remap = false)
    private static void dx12$fromName(String name, CallbackInfoReturnable<GraphicsBackend> cir) {
        if ("DX12".equalsIgnoreCase(name)) {
            cir.setReturnValue(GraphicsBackend.VULKAN);
        }
    }
}
