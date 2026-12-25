package com.xgdt.dx12.mixin;

import com.xgdt.dx12.dx12.Dx12Device;
import com.xgdt.dx12.dx12.Dx12FrameGenStats;
import net.minecraft.client.Minecraft;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * F3 的 {@code DebugEntryFps} 读取 {@code Minecraft.getFps()}。原生帧生成在
 * native 渲染线程额外 Present 生成帧，Minecraft 自己的 fps 字段只统计真实帧；
 * 这里在返回值处替换为包含生成帧的有效 FPS。
 */
@Mixin(Minecraft.class)
public class MinecraftFpsMixin {

    @Inject(method = "getFps", at = @At("RETURN"), cancellable = true, remap = false)
    private void dx12_effectiveFps(CallbackInfoReturnable<Integer> cir) {
        if (!Dx12Device.isInitialized()) {
            return;
        }
        int vanilla = cir.getReturnValueI();
        int effective = Dx12FrameGenStats.effectiveFps(vanilla);
        if (effective != vanilla) {
            cir.setReturnValue(effective);
        }
    }
}
