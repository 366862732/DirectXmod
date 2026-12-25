package com.xgdt.dx12.compat;

import com.xgdt.dx12.config.Dx12Config;
import com.xgdt.dx12.dx12.Dx12Backend;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;
import net.caffeinemc.mods.sodium.api.config.ConfigEntryPoint;
import net.caffeinemc.mods.sodium.api.config.StorageEventHandler;
import net.caffeinemc.mods.sodium.api.config.option.ControlValueFormatter;
import net.caffeinemc.mods.sodium.api.config.option.OptionImpact;
import net.caffeinemc.mods.sodium.api.config.structure.BooleanOptionBuilder;
import net.caffeinemc.mods.sodium.api.config.structure.ConfigBuilder;
import net.caffeinemc.mods.sodium.api.config.structure.EnumOptionBuilder;
import net.caffeinemc.mods.sodium.api.config.structure.IntegerOptionBuilder;
import net.caffeinemc.mods.sodium.api.config.structure.ModOptionsBuilder;
import net.caffeinemc.mods.sodium.api.config.structure.OptionGroupBuilder;
import net.caffeinemc.mods.sodium.api.config.structure.OptionPageBuilder;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;

/**
 * Sodium 0.9+ 配置界面集成。
 *
 * <p>在安装 Sodium 时通过 {@code sodium:config_api_user} entrypoint 加载，
 * 直接向 Sodium 注册“图形增强”选项页及全部选项，不再跳转到自定义设置界面。
 */
public final class SodiumConfigIntegration implements ConfigEntryPoint {
    private static final Identifier ICON = Identifier.fromNamespaceAndPath("dx12mod", "icon.png");
    private static final StorageEventHandler NO_OP_STORAGE = () -> { };

    @Override
    public void registerConfigLate(ConfigBuilder builder) {
        ModOptionsBuilder options = builder.registerOwnModOptions()
            .setName("DirectX 12")
            .setNonTintedIcon(ICON)
            .setColorTheme(builder.createColorTheme().setBaseThemeRGB(0x2E86C1));

        options.addPage(buildEnhancementsPage(builder));
    }

    private static OptionPageBuilder buildEnhancementsPage(ConfigBuilder builder) {
        Dx12Config cfg = Dx12Config.getInstance();

        IntegerOptionBuilder renderScale = builder.createIntegerOption(id("render_scale"))
            .setName(Component.translatable("options.gl4dx12.render_scale"))
            .setTooltip(Component.translatable("options.gl4dx12.render_scale.tooltip"))
            .setDefaultValue(100)
            .setRange(50, 100, 1)
            .setValueFormatter(percentFormatter())
            .setStorageHandler(NO_OP_STORAGE)
            .setBinding(cfg::setRenderScale, cfg::getRenderScale);

        EnumOptionBuilder<UpscaleMode> upscaleMode = enumOption(builder, "upscale_mode",
            UpscaleMode.class, "options.gl4dx12.upscale_mode", UpscaleMode.BILINEAR,
            UpscaleMode::label, UpscaleMode::value, UpscaleMode::fromValue,
            cfg::getUpscaleMode, value -> {
                cfg.setUpscaleMode(value);
                Dx12Backend.pushUpscaleParams();
            });

        IntegerOptionBuilder upscaleSharpness = builder.createIntegerOption(id("upscale_sharpness"))
            .setName(Component.translatable("options.gl4dx12.upscale_sharpness"))
            .setTooltip(Component.translatable("options.gl4dx12.upscale_sharpness.tooltip"))
            .setDefaultValue(60)
            .setRange(0, 100, 1)
            .setValueFormatter(percentFormatter())
            .setStorageHandler(NO_OP_STORAGE)
            .setBinding(value -> {
                cfg.setUpscaleSharpness(value);
                Dx12Backend.pushUpscaleParams();
            }, cfg::getUpscaleSharpness);

        BooleanOptionBuilder frameGen = toggle(builder, "frame_gen",
            "options.gl4dx12.frame_gen", 50, cfg::getFrameGen,
            value -> {
                cfg.setFrameGen(value ? 1 : 0);
                Dx12Backend.pushFrameGenParams();
            });

        IntegerOptionBuilder frameGenFrames = builder.createIntegerOption(id("frame_gen_frames"))
            .setName(Component.translatable("options.gl4dx12.frame_gen_frames"))
            .setTooltip(Component.translatable("options.gl4dx12.frame_gen_frames.tooltip"))
            .setDefaultValue(1)
            .setRange(1, 5, 1)
            .setValueFormatter(value -> Component.translatable(
                "options.gl4dx12.frame_gen_frames." + (value + 1) + "x"))
            .setStorageHandler(NO_OP_STORAGE)
            .setBinding(value -> {
                cfg.setFrameGenFrames(value);
                Dx12Backend.pushFrameGenParams();
            }, cfg::getFrameGenFrames);

        IntegerOptionBuilder frameGenStrength = builder.createIntegerOption(id("frame_gen_strength"))
            .setName(Component.translatable("options.gl4dx12.frame_gen_strength"))
            .setTooltip(Component.translatable("options.gl4dx12.frame_gen_strength.tooltip"))
            .setDefaultValue(50)
            .setRange(0, 100, 1)
            .setValueFormatter(percentFormatter())
            .setStorageHandler(NO_OP_STORAGE)
            .setBinding(value -> {
                cfg.setFrameGenStrength(value);
                Dx12Backend.pushFrameGenParams();
            }, cfg::getFrameGenStrength);

        BooleanOptionBuilder dlssSr = toggle(builder, "dlss_sr",
            "options.gl4dx12.dlss_sr", 0, cfg::getDlssSr,
            value -> {
                cfg.setDlssSr(value ? 1 : 0);
                Dx12Backend.pushDlssConfig();
            });

        EnumOptionBuilder<DlssQuality> dlssQuality = enumOption(builder, "dlss_quality",
            DlssQuality.class, "options.gl4dx12.dlss_quality", DlssQuality.QUALITY,
            DlssQuality::label, DlssQuality::value, DlssQuality::fromValue,
            cfg::getDlssQuality, value -> {
                cfg.setDlssQuality(value);
                Dx12Backend.pushDlssConfig();
            });

        EnumOptionBuilder<DlssPreset> dlssPreset = enumOption(builder, "dlss_preset",
            DlssPreset.class, "options.gl4dx12.dlss_preset", DlssPreset.K,
            DlssPreset::label, DlssPreset::value, DlssPreset::fromValue,
            cfg::getDlssPreset, value -> {
                cfg.setDlssPreset(value);
                Dx12Backend.pushDlssConfig();
            });

        BooleanOptionBuilder dlssFg = toggle(builder, "dlss_fg",
            "options.gl4dx12.dlss_fg", 0, cfg::getDlssFg,
            value -> {
                cfg.setDlssFg(value ? 1 : 0);
                Dx12Backend.pushDlssConfig();
            });

        EnumOptionBuilder<DlssFgFrames> dlssFgFrames = enumOption(builder, "dlss_fg_frames",
            DlssFgFrames.class, "options.gl4dx12.dlss_fg_frames", DlssFgFrames.X2,
            DlssFgFrames::label, DlssFgFrames::value, DlssFgFrames::fromValue,
            cfg::getDlssFgFrames, value -> {
                cfg.setDlssFgFrames(value);
                Dx12Backend.pushDlssConfig();
            });

        BooleanOptionBuilder xessSr = toggle(builder, "xess_sr",
            "options.gl4dx12.xess_sr", 0, cfg::getXessSr,
            value -> {
                cfg.setXessSr(value ? 1 : 0);
                if (value) {
                    cfg.setDlssSr(0);
                    cfg.setDlssFg(0);
                    Dx12Backend.pushDlssConfig();
                }
                Dx12Backend.pushXessConfig();
            });

        EnumOptionBuilder<XessQuality> xessQuality = enumOption(builder, "xess_quality",
            XessQuality.class, "options.gl4dx12.xess_quality", XessQuality.QUALITY,
            XessQuality::label, XessQuality::value, XessQuality::fromValue,
            cfg::getXessQuality, value -> {
                cfg.setXessQuality(value);
                Dx12Backend.pushXessConfig();
            });

        BooleanOptionBuilder lodEnabled = toggle(builder, "lod_enabled",
            "options.gl4dx12.lod_enabled", 0, cfg::getLodEnabled,
            value -> cfg.setLodEnabled(value ? 1 : 0));

        IntegerOptionBuilder lodDistance = builder.createIntegerOption(id("lod_distance"))
            .setName(Component.translatable("options.gl4dx12.lod_distance"))
            .setTooltip(Component.translatable("options.gl4dx12.lod_distance.tooltip"))
            .setDefaultValue(256)
            .setRange(Dx12Config.LOD_DISTANCE_MIN, Dx12Config.LOD_DISTANCE_MAX, 32)
            .setValueFormatter(value -> value >= Dx12Config.LOD_DISTANCE_MAX
                ? Component.translatable("options.gl4dx12.lod_distance.unlimited")
                : Component.translatable("options.gl4dx12.lod_distance.chunks", value))
            .setStorageHandler(NO_OP_STORAGE)
            .setBinding(cfg::setLodDistance, cfg::getLodDistance);

        EnumOptionBuilder<LodQuality> lodQuality = enumOption(builder, "lod_quality",
            LodQuality.class, "options.gl4dx12.lod_quality", LodQuality.MEDIUM,
            LodQuality::label, LodQuality::value, LodQuality::fromValue,
            cfg::getLodQuality, value -> cfg.setLodQuality(value));

        OptionGroupBuilder upscalingGroup = builder.createOptionGroup()
            .setName(Component.translatable("options.gl4dx12.group.upscaling"))
            .addOption(renderScale)
            .addOption(upscaleMode)
            .addOption(upscaleSharpness)
            .addOption(frameGen)
            .addOption(frameGenFrames)
            .addOption(frameGenStrength)
            .addOption(dlssSr)
            .addOption(dlssQuality)
            .addOption(dlssPreset)
            .addOption(dlssFg)
            .addOption(dlssFgFrames)
            .addOption(xessSr)
            .addOption(xessQuality);

        OptionGroupBuilder lodGroup = builder.createOptionGroup()
            .setName(Component.translatable("options.gl4dx12.group.lod"))
            .addOption(lodEnabled)
            .addOption(lodDistance)
            .addOption(lodQuality);

        return builder.createOptionPage()
            .setName(Component.translatable("options.gl4dx12.sodium.enhancements"))
            .addOptionGroup(upscalingGroup)
            .addOptionGroup(lodGroup);
    }

    private static Identifier id(String path) {
        return Identifier.fromNamespaceAndPath("gl4dx12", path);
    }

    private static ControlValueFormatter percentFormatter() {
        return value -> Component.literal(value + "%");
    }

    private static BooleanOptionBuilder toggle(ConfigBuilder builder, String id, String labelKey,
        int defaultValue, Supplier<Integer> getter, Consumer<Boolean> setter) {
        String base = id;
        return builder.createBooleanOption(id(id))
            .setName(Component.translatable(labelKey))
            .setTooltip(Component.translatable("options.gl4dx12." + base + ".tooltip"))
            .setDefaultValue(defaultValue != 0)
            .setImpact(OptionImpact.MEDIUM)
            .setStorageHandler(NO_OP_STORAGE)
            .setBinding(setter, () -> getter.get() != 0);
    }

    private static <E extends Enum<E>> EnumOptionBuilder<E> enumOption(ConfigBuilder builder,
        String id, Class<E> enumClass, String nameKey, E defaultValue,
        Function<E, Component> labeler, Function<E, Integer> toValue,
        Function<Integer, E> fromValue, Supplier<Integer> getter, Consumer<Integer> setter) {
        return builder.createEnumOption(id(id), enumClass)
            .setName(Component.translatable(nameKey))
            .setTooltip(Component.translatable("options.gl4dx12." + id + ".tooltip"))
            .setDefaultValue(defaultValue)
            .setImpact(OptionImpact.MEDIUM)
            .setElementNameProvider(labeler)
            .setStorageHandler(NO_OP_STORAGE)
            .setBinding(value -> setter.accept(toValue.apply(value)),
                () -> fromValue.apply(getter.get()));
    }

    private enum UpscaleMode {
        BILINEAR(0), CAS(1);

        private final int value;

        UpscaleMode(int value) {
            this.value = value;
        }

        int value() {
            return this.value;
        }

        static UpscaleMode fromValue(int value) {
            return value == 1 ? CAS : BILINEAR;
        }

        Component label() {
            return Component.translatable(this == CAS
                ? "options.gl4dx12.upscale_mode.cas"
                : "options.gl4dx12.upscale_mode.bilinear");
        }
    }

    private enum DlssQuality {
        DLAA(0), QUALITY(1), BALANCED(2), PERFORMANCE(3), ULTRA_PERFORMANCE(4), CUSTOM(5);

        private final int value;

        DlssQuality(int value) {
            this.value = value;
        }

        int value() {
            return this.value;
        }

        static DlssQuality fromValue(int value) {
            for (DlssQuality q : values()) {
                if (q.value == value) {
                    return q;
                }
            }
            return QUALITY;
        }

        Component label() {
            return switch (this) {
                case DLAA -> Component.literal("DLAA");
                case QUALITY -> Component.translatable("options.gl4dx12.quality.quality");
                case BALANCED -> Component.translatable("options.gl4dx12.quality.balanced");
                case PERFORMANCE -> Component.translatable("options.gl4dx12.quality.performance");
                case ULTRA_PERFORMANCE -> Component.translatable("options.gl4dx12.quality.ultra_performance");
                case CUSTOM -> Component.translatable("options.gl4dx12.quality.custom");
            };
        }
    }

    private enum DlssPreset {
        DEFAULT(0), J(10), K(11), L(12), M(13);

        private final int value;

        DlssPreset(int value) {
            this.value = value;
        }

        int value() {
            return this.value;
        }

        static DlssPreset fromValue(int value) {
            for (DlssPreset p : values()) {
                if (p.value == value) {
                    return p;
                }
            }
            return K;
        }

        Component label() {
            return this == DEFAULT
                ? Component.translatable("options.gl4dx12.dlss_preset.default")
                : Component.literal(this.name());
        }
    }

    private enum DlssFgFrames {
        X2(1), X3(2), X4(3), X5(4), X6(5);

        private final int value;

        DlssFgFrames(int value) {
            this.value = value;
        }

        int value() {
            return this.value;
        }

        static DlssFgFrames fromValue(int value) {
            for (DlssFgFrames f : values()) {
                if (f.value == value) {
                    return f;
                }
            }
            return X2;
        }

        Component label() {
            return Component.translatable(switch (this) {
                case X2 -> "options.gl4dx12.dlss_fg_frames.2x";
                case X3 -> "options.gl4dx12.dlss_fg_frames.3x";
                case X4 -> "options.gl4dx12.dlss_fg_frames.4x";
                case X5 -> "options.gl4dx12.dlss_fg_frames.5x";
                case X6 -> "options.gl4dx12.dlss_fg_frames.6x";
            });
        }
    }

    private enum XessQuality {
        AA(0), QUALITY(1), BALANCED(2), PERFORMANCE(3), ULTRA_PERFORMANCE(4);

        private final int value;

        XessQuality(int value) {
            this.value = value;
        }

        int value() {
            return this.value;
        }

        static XessQuality fromValue(int value) {
            for (XessQuality q : values()) {
                if (q.value == value) {
                    return q;
                }
            }
            return QUALITY;
        }

        Component label() {
            return switch (this) {
                case AA -> Component.literal("AA");
                case QUALITY -> Component.translatable("options.gl4dx12.quality.quality");
                case BALANCED -> Component.translatable("options.gl4dx12.quality.balanced");
                case PERFORMANCE -> Component.translatable("options.gl4dx12.quality.performance");
                case ULTRA_PERFORMANCE -> Component.translatable("options.gl4dx12.quality.ultra_performance");
            };
        }
    }

    private enum LodQuality {
        LOW(0), MEDIUM(1), HIGH(2);

        private final int value;

        LodQuality(int value) {
            this.value = value;
        }

        int value() {
            return this.value;
        }

        static LodQuality fromValue(int value) {
            for (LodQuality q : values()) {
                if (q.value == value) {
                    return q;
                }
            }
            return MEDIUM;
        }

        Component label() {
            return Component.translatable(switch (this) {
                case LOW -> "options.gl4dx12.lod_quality.low";
                case MEDIUM -> "options.gl4dx12.lod_quality.medium";
                case HIGH -> "options.gl4dx12.lod_quality.high";
            });
        }
    }
}
