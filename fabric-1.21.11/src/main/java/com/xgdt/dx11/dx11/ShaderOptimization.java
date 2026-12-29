package com.xgdt.dx11.dx11;

import net.fabricmc.api.EnvType;
import net.fabricmc.api.Environment;
import org.lwjgl.util.shaderc.Shaderc;

/**
 * SPIR-V optimization policy used for a stage.
 *
 * <p>All three levels are semantics-preserving; they differ only in how hard
 * the optimizer is allowed to expand code structure.  Shader packs contain
 * pixel stages that the full performance pipeline expands past
 * {@link HlslCompileBudget}, because it inlines every function at the entry
 * point.  {@link #COMPACT} runs every performance pass except that exhaustive
 * inlining step through the native SPIRV-Tools optimizer, which shrinks and
 * simplifies the module (CSE, SSA, dead-code elimination, simplification,
 * loop unrolling) while keeping the call structure SPIRV-Cross turns into
 * bounded HLSL.  {@link #NONE} is the last resort: raw glslang output with no
 * SPIRV-Tools passes.</p>
 */
@Environment(EnvType.CLIENT)
enum ShaderOptimization {
    PERFORMANCE("performance", Shaderc.shaderc_optimization_level_performance),
    COMPACT("compact", Shaderc.shaderc_optimization_level_zero),
    NONE("none", Shaderc.shaderc_optimization_level_zero);

    private final String label;
    private final int shadercLevel;

    ShaderOptimization(String label, int shadercLevel) {
        this.label = label;
        this.shadercLevel = shadercLevel;
    }

    String label() {
        return this.label;
    }

    int shadercLevel() {
        return this.shadercLevel;
    }

    /**
     * Parses {@code DX11_SHADER_OPT} ({@code performance|compact|none}).  Used
     * for A/B testing a machine where one pipeline wins; production leaves it
     * unset and the per-stage budget picks the level automatically.
     */
    static ShaderOptimization fromEnvironment() {
        String value = System.getenv("DX11_SHADER_OPT");
        if (value == null) {
            return null;
        }
        String normalized = value.trim().toLowerCase(java.util.Locale.ROOT);
        for (ShaderOptimization level : values()) {
            if (level.label.equals(normalized)) {
                return level;
            }
        }
        return null;
    }
}
