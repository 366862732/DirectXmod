package com.xgdt.dx12.mixin.sodium;

import java.util.List;
import java.util.Set;
import net.fabricmc.loader.api.FabricLoader;
import org.objectweb.asm.tree.ClassNode;
import org.spongepowered.asm.mixin.extensibility.IMixinConfigPlugin;
import org.spongepowered.asm.mixin.extensibility.IMixinInfo;

/** Applies Sodium compatibility mixins only when Sodium is installed. */
public final class SodiumMixinPlugin implements IMixinConfigPlugin {
    private static final boolean SODIUM_PRESENT =
        FabricLoader.getInstance().isModLoaded("sodium");
    private static final boolean SODIUM_EXTRA_PRESENT =
        FabricLoader.getInstance().isModLoaded("sodium-extra");

    @Override
    public void onLoad(String mixinPackage) {
    }

    @Override
    public String getRefMapperConfig() {
        return null;
    }

    @Override
    public boolean shouldApplyMixin(String targetClassName, String mixinClassName) {
        if (mixinClassName.endsWith("SodiumExtraFrameCounterMixin")) {
            return SODIUM_EXTRA_PRESENT;
        }
        return SODIUM_PRESENT;
    }

    @Override
    public void acceptTargets(Set<String> myTargets, Set<String> otherTargets) {
    }

    @Override
    public List<String> getMixins() {
        return null;
    }

    @Override
    public void preApply(String targetClassName, ClassNode targetClass, String mixinClassName,
        IMixinInfo mixinInfo) {
    }

    @Override
    public void postApply(String targetClassName, ClassNode targetClass, String mixinClassName,
        IMixinInfo mixinInfo) {
    }
}
