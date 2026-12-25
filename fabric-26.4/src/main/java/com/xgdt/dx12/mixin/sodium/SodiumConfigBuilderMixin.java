package com.xgdt.dx12.mixin.sodium;

import java.util.function.Function;
import net.caffeinemc.mods.sodium.client.gui.SodiumConfigBuilder;
import net.minecraft.network.chat.Component;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

/**
 * Sodium builds its "Graphics API" option from vanilla {@code PreferredGraphicsApi}
 * with hard-coded "Default / OpenGL / Prefer Vulkan" labels. Our DX12 backend is
 * forced to DirectX 12 first, so report DirectX 12 in that option instead.
 */
@Mixin(value = SodiumConfigBuilder.class, remap = false)
public abstract class SodiumConfigBuilderMixin {
    @Redirect(
        method = "buildGeneralPage",
        at = @At(
            value = "INVOKE",
            target = "Lnet/caffeinemc/mods/sodium/api/config/structure/EnumOptionBuilder;nameProviderFrom([Lnet/minecraft/network/chat/Component;)Ljava/util/function/Function;",
            remap = false
        ),
        remap = false
    )
    private static Function<Object, Component> gl4dx12$graphicsApiName(Component[] ignored) {
        return value -> Component.literal("DirectX 12");
    }
}
