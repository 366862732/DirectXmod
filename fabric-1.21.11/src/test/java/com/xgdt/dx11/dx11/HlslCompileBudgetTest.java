package com.xgdt.dx11.dx11;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

/**
 * fxc optimizer time grows super-linearly with stage size, so the compile
 * path retranslates a stage from raw SPIR-V when the optimized HLSL crosses
 * the budget, and from compact to raw when the compact form still crosses its
 * higher budget.  The checks have to be exact at the boundaries and must not
 * treat normal large shader-pack stages as oversized.
 */
class HlslCompileBudgetTest {
    @Test
    void acceptsStagesAtOrBelowTheBudget() {
        int max = HlslCompileBudget.MAX_OPTIMIZED_HLSL_CHARS;
        assertFalse(HlslCompileBudget.exceeds(""));
        assertFalse(HlslCompileBudget.exceeds("x".repeat(max)));
    }

    @Test
    void rejectsStagesAboveTheBudget() {
        int max = HlslCompileBudget.MAX_OPTIMIZED_HLSL_CHARS;
        assertTrue(HlslCompileBudget.exceeds("x".repeat(max + 1)));
    }

    @Test
    void acceptsStagesAtOrBelowTheCompactBudget() {
        int max = HlslCompileBudget.MAX_COMPACT_HLSL_CHARS;
        assertFalse(HlslCompileBudget.exceedsCompact(""));
        assertFalse(HlslCompileBudget.exceedsCompact("x".repeat(max)));
    }

    @Test
    void rejectsStagesAboveTheCompactBudget() {
        int max = HlslCompileBudget.MAX_COMPACT_HLSL_CHARS;
        assertTrue(HlslCompileBudget.exceedsCompact("x".repeat(max + 1)));
    }

    @Test
    void budgetMatchesTheDocumented128KiB() {
        // The threshold is part of the compile policy: ordinary pack stages
        // are around 64 KiB, while large expanded stages can exceed 270 KiB.
        assertEquals(128 * 1024, HlslCompileBudget.limit());
        assertEquals(128 * 1024, HlslCompileBudget.MAX_OPTIMIZED_HLSL_CHARS);
        // The compact tier needs room above the performance limit for larger
        // stages: 1.5x is 192 KiB by default.
        assertEquals(192 * 1024, HlslCompileBudget.compactLimit());
        assertEquals(
            HlslCompileBudget.MAX_OPTIMIZED_HLSL_CHARS
                + HlslCompileBudget.MAX_OPTIMIZED_HLSL_CHARS / 2,
            HlslCompileBudget.MAX_COMPACT_HLSL_CHARS);
    }
}
