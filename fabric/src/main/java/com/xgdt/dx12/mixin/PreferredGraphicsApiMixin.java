package com.xgdt.dx12.mixin;

import com.mojang.renderpearl.api.device.GpuBackend;
import com.xgdt.dx12.config.Dx12Config;
import com.xgdt.dx12.dx12.Dx12Backend;
import net.minecraft.client.PreferredGraphicsApi;
import net.minecraft.network.chat.Component;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * 把 DX12 后端插进原版的后端选择循环。
 *
 * <p>26.4 的 {@code options.txt} 默认写的是 {@code preferredGraphicsBackend:"vulkan"}，
 * 原版顺序会先起 Vulkan —— Vulkan 一旦创建成功，DX12 后端就永远没机会接管。
 * 所以这里不再按原版偏好重排成 {@code {dx12, gl, vulkan}}，而是**在原版返回的
 * 数组前面插入 DX12**：DX12 可用就用 DX12，不可用（DLL 缺失/设备创建失败）时
 * 抛 {@code BackendCreationException}，原版会按它自己的顺序继续尝试 Vulkan/GL。
 *
 * <p>{@code prefer_dx12=0} 时完全不动原版数组（尊重玩家在视频设置里选的 Vulkan）。
 */
@Mixin(PreferredGraphicsApi.class)
public abstract class PreferredGraphicsApiMixin {
    private static final Logger LOGGER = LoggerFactory.getLogger("gl4dx12-lod");

    @Inject(method = "caption", at = @At("HEAD"), cancellable = true)
    private void gl4dx12$caption(CallbackInfoReturnable<Component> cir) {
        if (Dx12Config.getInstance().isPreferDx12()) {
            cir.setReturnValue(Component.literal("DirectX 12"));
        }
    }

    @Inject(method = "getBackendsToTry", at = @At("RETURN"), cancellable = true)
    private void gl4dx12$injectDx12Backend(CallbackInfoReturnable<GpuBackend[]> cir) {
        GpuBackend[] vanilla = cir.getReturnValue();
        if (vanilla == null) {
            return;
        }
        if (!Dx12Config.getInstance().isPreferDx12()) {
            LOGGER.info("[dx12] prefer_dx12=0，使用原版后端顺序: {}", names(vanilla));
            return;
        }
        GpuBackend[] withDx12 = new GpuBackend[vanilla.length + 1];
        withDx12[0] = new Dx12Backend();
        System.arraycopy(vanilla, 0, withDx12, 1, vanilla.length);
        LOGGER.info("[dx12] 后端顺序: DX12 -> {}", names(vanilla));
        cir.setReturnValue(withDx12);
    }

    private static String names(GpuBackend[] backends) {
        StringBuilder sb = new StringBuilder();
        for (GpuBackend backend : backends) {
            if (sb.length() > 0) {
                sb.append(" -> ");
            }
            sb.append(backend.getName());
        }
        return sb.toString();
    }
}
