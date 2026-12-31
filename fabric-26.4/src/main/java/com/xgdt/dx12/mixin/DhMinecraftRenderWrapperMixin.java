package com.xgdt.dx12.mixin;

import com.mojang.blaze3d.systems.RenderSystem;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Distant Horizons 识别 DX12 后端为 Vulkan 兼容 API。
 *
 * <p>DH 3.5.0 在 26.4 使用 Blaze3D 的 RenderPearl 路径（{@code [Blaze3D: X]/[Iris]-[X]}），
 * 它通过 {@code MinecraftRenderWrapper.getMcRenderingApi()} 把
 * {@code DeviceInfo.backendName()} 映射为 {@code EDhApiRenderingApi}：
 * 只认 {@code "OpenGL"} / {@code "Vulkan"}，其余一律返回 {@code UNKNOWN}。
 *
 * <p>本模组已经把 Iris 的 {@code GraphicsBackend} 报告为 {@code VULKAN}
 * （见 {@code com.xgdt.dx12.iris.mixin.GraphicsBackendMixin}），Iris 的 DH 兼容层
 * {@code IrisDhRenderDefinition} 因此返回 {@code [Iris]-[VULKAN]}。当 DH 与我们
 * 的 DX12 后端一起运行时，DH 看到的当前 API 却是 {@code UNKNOWN}，切换渲染定义时
 * 会抛 {@code IllegalStateException: unable to switch DH renderer ... does not match ...}。
 *
 * <p>因此这里在 DX12 后端下同样把 DH 的映射结果报告为 {@code VULKAN}，与 Iris 一致。
 * 使用 {@code @Pseudo} + 反射访问 DH 枚举，未安装 DH 时不产生任何依赖/报错。
 */
@Pseudo
@Mixin(targets = "com.seibel.distanthorizons.common.wrappers.minecraft.MinecraftRenderWrapper")
public abstract class DhMinecraftRenderWrapperMixin {
    private static final String DH_RENDERING_API_CLASS =
        "com.seibel.distanthorizons.api.enums.config.EDhApiRenderingApi";
    private static volatile Object gl4dx12$vulkanApi;

    @Inject(method = "getMcRenderingApi", at = @At("HEAD"), cancellable = true, remap = false)
    private void gl4dx12$reportVulkanApi(CallbackInfoReturnable<Object> cir) {
        String backendName = RenderSystem.getDevice().getDeviceInfo().backendName();
        if (!"DX12".equalsIgnoreCase(backendName)) {
            return;
        }
        Object vulkan = gl4dx12$vulkanApi();
        if (vulkan != null) {
            cir.setReturnValue(vulkan);
        }
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static Object gl4dx12$vulkanApi() {
        Object cached = gl4dx12$vulkanApi;
        if (cached != null) {
            return cached;
        }
        try {
            Class<?> apiClass = Class.forName(DH_RENDERING_API_CLASS);
            Object value = Enum.valueOf((Class<? extends Enum>) apiClass, "VULKAN");
            gl4dx12$vulkanApi = value;
            return value;
        } catch (Throwable ignored) {
            return null;
        }
    }
}
