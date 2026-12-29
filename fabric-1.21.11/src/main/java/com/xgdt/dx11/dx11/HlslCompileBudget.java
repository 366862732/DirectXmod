package com.xgdt.dx11.dx11;

import net.fabricmc.api.EnvType;
import net.fabricmc.api.Environment;

/**
 * Bounds the HLSL that fxc is asked to optimize.
 *
 * <p>SPIRV-Tools' performance pipeline inlines aggressively.  On ordinary
 * shaders that produces compact, fast HLSL, but a small number of shader-pack
 * stages expand to several times their source shape.  fxc's optimizer time
 * grows super-linearly with function size, so a stage that took seconds to
 * compile before optimization can take minutes afterwards even though both
 * forms are semantically identical.</p>
 *
 * <p>The budget is measured on the exact string handed to
 * {@code D3DCompile}, not on the GLSL or SPIR-V size: inlining happens while
 * SPIRV-Cross emits HLSL, so the SPIR-V byte count does not predict fxc's
 * input.  A stage over the performance budget is retranslated with
 * {@link ShaderOptimization#COMPACT} (the performance passes without
 * exhaustive entry-point inlining).  Compact HLSL keeps a higher acceptance
 * limit because the compact form can be somewhat larger than raw glslang
 * output on stages whose raw form already exceeds the performance budget;
 * only a stage that is still oversized drops to
 * {@link ShaderOptimization#NONE} raw glslang output.</p>
 */
@Environment(EnvType.CLIENT)
final class HlslCompileBudget {
    /**
     * Largest HLSL stage fxc is given at {@code /O3}.  The largest ordinary
     * shader-pack stage observed is about 64 KiB; 128 KiB leaves room for
     * genuinely large but well-behaved shaders while catching the optimizer
     * expansions that make compilation unbounded.
     *
     * <p>{@code DX11_HLSL_BUDGET} overrides the limit in characters for A/B
     * testing: raising it keeps the performance pipeline on stages that would
     * otherwise be retranslated, at the cost of a longer one-time fxc run.</p>
     */
    private static final String LIMIT_ENV = "DX11_HLSL_BUDGET";
    static final int MAX_OPTIMIZED_HLSL_CHARS = readLimit();
    /**
     * Largest HLSL stage the compact optimizer may hand fxc. Large shader
     * pack stages can exceed the 128 KiB performance budget, so a compact
     * stage needs room above that; 1.5x the performance budget is 192 KiB,
     * still bounded for fxc at O2.
     */
    static final int MAX_COMPACT_HLSL_CHARS =
        MAX_OPTIMIZED_HLSL_CHARS + MAX_OPTIMIZED_HLSL_CHARS / 2;

    private static int readLimit() {
        String value = System.getenv(LIMIT_ENV);
        if (value != null) {
            try {
                int parsed = Integer.parseInt(value.trim());
                if (parsed >= 16 * 1024 && parsed <= 4 * 1024 * 1024) {
                    return parsed;
                }
            } catch (NumberFormatException ignored) {
                // Fall through to the default.
            }
        }
        return 128 * 1024;
    }

    static int limit() {
        return MAX_OPTIMIZED_HLSL_CHARS;
    }

    static int compactLimit() {
        return MAX_COMPACT_HLSL_CHARS;
    }

    static boolean exceeds(String hlsl) {
        return hlsl.length() > MAX_OPTIMIZED_HLSL_CHARS;
    }

    static boolean exceedsCompact(String hlsl) {
        return hlsl.length() > MAX_COMPACT_HLSL_CHARS;
    }

    private HlslCompileBudget() {
    }
}
