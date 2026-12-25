package com.xgdt.dx12.mixin.sodium;

import com.xgdt.dx12.dx12.Dx12SodiumExtraFps;
import net.fabricmc.api.EnvType;
import net.fabricmc.api.Environment;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

/**
 * Sodium Extra 的 FrameCounter 在 GameRenderer.render 每真实帧调用一次
 * {@code System.nanoTime()} 计算帧间隔。这里把时间源替换成按生成帧折算的
 * 虚拟时间，让 Sodium Extra 的 FPS / 平均帧率 / 1% low 识别生成帧。
 */
@Environment(EnvType.CLIENT)
@Mixin(targets = "me.flashyreese.mods.sodiumextra.client.FrameCounter")
public abstract class SodiumExtraFrameCounterMixin {

    @Redirect(
        method = "onFrame",
        at = @At(
            value = "INVOKE",
            target = "Ljava/lang/System;nanoTime()J"
        ),
        remap = false
    )
    private long gl4dx12$virtualNanoTime() {
        return Dx12SodiumExtraFps.virtualNow();
    }
}
