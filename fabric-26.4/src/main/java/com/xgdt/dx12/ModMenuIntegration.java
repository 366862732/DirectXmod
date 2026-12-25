package com.xgdt.dx12;

import com.xgdt.dx12.gui.Dx12VideoSettingsScreen;
import com.terraformersmc.modmenu.api.ConfigScreenFactory;
import com.terraformersmc.modmenu.api.ModMenuApi;
import net.minecraft.client.Minecraft;

/**
 * ModMenu integration: exposes the graphics enhancement settings as the mod's
 * config screen. ModMenu automatically adds a "Config" button on our mod's
 * entry in the mod list. No OptionsScreen mixin needed.
 */
public class ModMenuIntegration implements ModMenuApi {
    @Override
    public ConfigScreenFactory<?> getModConfigScreenFactory() {
        return parent -> {
            Minecraft minecraft = Minecraft.getInstance();
            return new Dx12VideoSettingsScreen(parent, minecraft, minecraft.options, true);
        };
    }
}
