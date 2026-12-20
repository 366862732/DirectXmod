package com.xgdt.dx12.mixin;

import com.xgdt.dx12.config.Dx12Config;
import net.minecraft.client.Camera;
import net.minecraft.client.DeltaTracker;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.fog.FogData;
import net.minecraft.client.renderer.fog.FogRenderer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * LOD 开启时把原版「视距雾」推到 LOD 的可见距离。
 *
 * <p>原版 {@code setupFog} 用 {@code renderDistance*16} 作为雾终点。视距 2 区块时
 * 雾在 32 格就完全变成天空色。平时站在地面看不出来（32 格内都是近景）；一旦飞到
 * 200 格高空往下看，脚下 150 格的街面/建筑已经远大于 32 格，于是整片被雾染成
 * 天空蓝——截图里「正下方的地形消失、只剩楼顶浮在空中」就是这个问题，不是几何
 * 没画出来（区块遮挡图的垂直范围已由 {@link SectionOcclusionGraphVerticalMixin}
 * 放宽）。
 *
 * <p>LOD 自己的雾在 2048 附近才收边，所以这里把原版雾终点也推到 4096（比几何
 * 半径更远，永远不会在本体地形上先起雾）。只在 LOD 开启时生效；失明/水下等
 * 短雾环境（它们把 {@code renderDistanceEnd} 设得比视距雾更短）保持原样。
 */
@Mixin(FogRenderer.class)
public class FogRendererLodMixin {

    /** 原版地形雾终点下限（方块）。远大于 LOD 几何半径 2048 和世界高度。 */
    private static final float LOD_FOG_EXTEND = 4096.0f;

    @Inject(method = "setupFog", at = @At("RETURN"), remap = false)
    private void dx12$extendLodFog(Camera camera, int renderDistance, DeltaTracker delta,
                                   float partialTick, ClientLevel level, boolean thickFog,
                                   CallbackInfoReturnable<FogData> cir) {
        if (!Dx12Config.getInstance().isLodActive()) {
            return;
        }
        FogData fog = cir.getReturnValue();
        if (fog == null) {
            return;
        }
        // 原版视距雾值 = renderDistance*16；只有它还在这个量级时才扩展。
        // 失明/黑暗等效果会把终点压到 5~10 格，不能把那种雾一起推远。
        float vanillaEnd = Math.max(1, renderDistance) * 16.0f;
        if (fog.renderDistanceEnd > vanillaEnd + 0.5f) {
            return;
        }
        fog.renderDistanceStart = Math.max(fog.renderDistanceStart, LOD_FOG_EXTEND - 64.0f);
        fog.renderDistanceEnd = Math.max(fog.renderDistanceEnd, LOD_FOG_EXTEND);
    }
}
