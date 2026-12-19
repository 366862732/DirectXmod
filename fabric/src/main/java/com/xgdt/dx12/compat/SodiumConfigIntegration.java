package com.xgdt.dx12.compat;

import com.xgdt.dx12.gui.Dx12SettingsScreen;
import com.xgdt.dx12.gui.Dx12ShaderPackScreen;
import com.xgdt.dx12.gui.Dx12VideoSettingsScreen;
import net.caffeinemc.mods.sodium.api.config.ConfigEntryPoint;
import net.caffeinemc.mods.sodium.api.config.structure.ConfigBuilder;
import net.caffeinemc.mods.sodium.api.config.structure.ModOptionsBuilder;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;

/**
 * Sodium 0.9+ 配置界面联动。
 *
 * <p>仅在安装了 Sodium 时由 {@code sodium:config_api_user} entrypoint 加载。
 * 存在 Sodium 时原版视频设置入口由 Sodium 接管（见 {@code GuiSetScreenMixin}），
 * 本类把 gl4dx12 自己的设置页以外部页面形式注册进 Sodium 的“视频设置”界面。
 */
public final class SodiumConfigIntegration implements ConfigEntryPoint {
    private static final Identifier ICON = Identifier.fromNamespaceAndPath("dx12mod", "icon.png");

    @Override
    public void registerConfigLate(ConfigBuilder builder) {
        ModOptionsBuilder options = builder.registerOwnModOptions()
            .setName("DirectX 12")
            .setNonTintedIcon(ICON)
            .setColorTheme(builder.createColorTheme().setBaseThemeRGB(0x2E86C1));

        options.addPage(builder.createExternalPage()
            .setName(Component.translatable("options.gl4dx12.sodium.video"))
            .setScreenConsumer(SodiumConfigIntegration::openVideoSettings));
        options.addPage(builder.createExternalPage()
            .setName(Component.translatable("options.gl4dx12.sodium.shader_packs"))
            .setScreenConsumer(parent -> openScreen(new Dx12ShaderPackScreen(parent))));
        options.addPage(builder.createExternalPage()
            .setName(Component.translatable("options.gl4dx12.sodium.settings"))
            .setScreenConsumer(parent -> openScreen(new Dx12SettingsScreen(parent))));
    }

    private static void openVideoSettings(Screen parent) {
        Minecraft minecraft = Minecraft.getInstance();
        openScreen(new Dx12VideoSettingsScreen(parent, minecraft, minecraft.options));
    }

    private static void openScreen(Screen screen) {
        Minecraft.getInstance().gui.setScreen(screen);
    }
}
