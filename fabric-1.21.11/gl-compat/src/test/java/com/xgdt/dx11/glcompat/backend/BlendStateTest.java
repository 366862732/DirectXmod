package com.xgdt.dx11.glcompat.backend;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.mojang.blaze3d.pipeline.BlendFunction;
import com.mojang.blaze3d.platform.DestFactor;
import com.mojang.blaze3d.platform.SourceFactor;
import com.xgdt.dx11.dx11.GlCompatService;
import com.xgdt.dx11.glcompat.shim.GLShims;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * GL blending is per-draw-buffer state, but {@code glEnable/glDisable},
 * {@code glBlendFunc*}, {@code glBlendEquation*} and {@code glColorMask} apply
 * to <em>every</em> draw buffer and replace earlier {@code gl*Indexed}
 * overrides. A shader layer restores global blend state after programs with
 * buffer-blend overrides, so a stale override would otherwise leak into later
 * composite passes (for example a temporal history buffer).
 */
class BlendStateTest {
    private static final int GL_BLEND = 0x0BE2;
    private static final int GL_ZERO = 0;
    private static final int GL_ONE = 1;
    private static final int GL_SRC_ALPHA = 0x0302;
    private static final int GL_ONE_MINUS_SRC_ALPHA = 0x0303;
    private static final int GL_FUNC_ADD = 0x8006;
    private static final int GL_FUNC_REVERSE_SUBTRACT = 0x800B;
    private static final int GL_CONSTANT_COLOR = 0x8001;
    private static final int GL_ONE_MINUS_CONSTANT_COLOR = 0x8002;
    private static final int GL_CONSTANT_ALPHA = 0x8003;
    private static final int GL_ONE_MINUS_CONSTANT_ALPHA = 0x8004;

    private final GlEmulation emulation = GlEmulation.get();

    @BeforeEach
    void setUp() {
        emulation.resetForTest();
        GLShims.glDisable(GL_BLEND);
        GLShims.glBlendFuncSeparate(GL_ONE, GL_ZERO, GL_ONE, GL_ZERO);
        GLShims.glBlendEquation(GL_FUNC_ADD);
        GLShims.glColorMask(true, true, true, true);
    }

    @AfterEach
    void tearDown() {
        GLShims.glDisable(GL_BLEND);
        GLShims.glBlendFuncSeparate(GL_ONE, GL_ZERO, GL_ONE, GL_ZERO);
        GLShims.glBlendEquation(GL_FUNC_ADD);
        GLShims.glColorMask(true, true, true, true);
        emulation.resetForTest();
    }

    @Test
    void globalDisableClearsIndexedEnable() {
        GLShims.glEnablei(GL_BLEND, 1);
        assertTrue(emulation.isEnabledIndexed(GL_BLEND, 1));

        GLShims.glDisable(GL_BLEND);

        assertFalse(emulation.isEnabledIndexed(GL_BLEND, 1));
    }

    @Test
    void globalEnableClearsIndexedDisable() {
        GLShims.glDisablei(GL_BLEND, 1);
        assertFalse(emulation.isEnabledIndexed(GL_BLEND, 1));

        GLShims.glEnable(GL_BLEND);

        assertTrue(emulation.isEnabledIndexed(GL_BLEND, 1));
    }

    @Test
    void indexedEnableOnlyAffectsItsOwnBuffer() {
        GLShims.glDisable(GL_BLEND);

        GLShims.glEnablei(GL_BLEND, 2);

        assertFalse(emulation.isEnabledIndexed(GL_BLEND, 0));
        assertTrue(emulation.isEnabledIndexed(GL_BLEND, 2));
        assertFalse(emulation.effectiveBlendTargets(3).get(0).blend());
        assertTrue(emulation.effectiveBlendTargets(3).get(2).blend());
    }

    @Test
    void globalBlendFuncReplacesIndexedFunctions() {
        GLShims.glBlendFuncSeparatei(1, GL_ONE, GL_ONE_MINUS_SRC_ALPHA, GL_ONE, GL_ONE_MINUS_SRC_ALPHA);

        GLShims.glBlendFuncSeparate(GL_ONE, GL_ZERO, GL_ONE, GL_ZERO);

        List<GlCompatService.CompatBlendTarget> targets = emulation.effectiveBlendTargets(2);
        BlendFunction function = targets.get(1).function();
        assertNull(function);
        assertEquals(GL_FUNC_ADD, targets.get(1).equationColor());
        assertEquals(GL_FUNC_ADD, targets.get(1).equationAlpha());

        GLShims.glEnable(GL_BLEND);
        function = emulation.effectiveBlendTargets(2).get(1).function();
        assertNotNull(function);
        assertEquals(SourceFactor.ONE, function.sourceColor());
        assertEquals(DestFactor.ZERO, function.destColor());
    }

    @Test
    void globalBlendEquationReplacesIndexedEquation() {
        GLShims.glBlendEquationi(1, GL_FUNC_REVERSE_SUBTRACT);

        GLShims.glBlendEquation(GL_FUNC_ADD);

        assertEquals(GL_FUNC_ADD, emulation.effectiveBlendTargets(2).get(1).equationColor());
        assertEquals(GL_FUNC_ADD, emulation.effectiveBlendTargets(2).get(1).equationAlpha());
    }

    @Test
    void globalColorMaskReplacesIndexedMask() {
        GLShims.glColorMaski(1, false, false, false, false);
        assertEquals(0, emulation.effectiveBlendTargets(2).get(1).writeMask());

        GLShims.glColorMask(true, false, true, false);

        assertEquals(0b0101, emulation.effectiveBlendTargets(2).get(1).writeMask());
    }

    @Test
    void translucentBufferBlendDoesNotLeakIntoFollowingCompositeDraw() {
        // A gbuffers-style translucent program enables blending only on its
        // second draw buffer, with the usual
        // ONE / ONE_MINUS_SRC_ALPHA blend.
        GLShims.glEnablei(GL_BLEND, 1);
        GLShims.glBlendFuncSeparatei(1, GL_ONE, GL_ONE_MINUS_SRC_ALPHA, GL_ONE, GL_ONE_MINUS_SRC_ALPHA);
        assertTrue(emulation.effectiveBlendTargets(2).get(1).blend());

        // The shader layer restores the global state around the draw. The original global
        // blend was disabled, so the restore issues glDisable + glBlendFunc.
        GLShims.glDisable(GL_BLEND);
        GLShims.glBlendFuncSeparate(GL_ONE, GL_ZERO, GL_ONE, GL_ZERO);

        // The following two-target composite (TAA writes colortex0 and the
        // colortex5 history alpha) must have blending off on both slots.
        List<GlCompatService.CompatBlendTarget> targets = emulation.effectiveBlendTargets(2);
        assertFalse(targets.get(0).blend());
        assertFalse(targets.get(1).blend());
        assertNull(targets.get(1).function());
        assertEquals(0xF, targets.get(1).writeMask());
    }

    @Test
    void constantAlphaColorFactorsReplicateAlphaIntoRgb() {
        GLShims.glBlendColor(0.25f, 0.5f, 0.75f, 0.4f);
        GLShims.glEnable(GL_BLEND);
        GLShims.glBlendFuncSeparate(
            GL_CONSTANT_ALPHA, GL_ONE_MINUS_CONSTANT_ALPHA, GL_ONE, GL_ZERO);

        assertArrayEquals(
            new float[] {0.4f, 0.4f, 0.4f, 0.4f},
            emulation.effectiveBlendFactor(1),
            0.0f);
        BlendFunction function = emulation.effectiveBlendTargets(1).get(0).function();
        assertNotNull(function);
        assertEquals(SourceFactor.CONSTANT_ALPHA, function.sourceColor());
        assertEquals(DestFactor.ONE_MINUS_CONSTANT_ALPHA, function.destColor());
    }

    @Test
    void constantColorFactorsKeepRawBlendColor() {
        GLShims.glBlendColor(0.25f, 0.5f, 0.75f, 0.4f);
        GLShims.glEnable(GL_BLEND);
        GLShims.glBlendFuncSeparate(
            GL_CONSTANT_COLOR, GL_ONE_MINUS_CONSTANT_COLOR, GL_ONE, GL_ZERO);

        assertArrayEquals(
            new float[] {0.25f, 0.5f, 0.75f, 0.4f},
            emulation.effectiveBlendFactor(1),
            0.0f);
    }

    @Test
    void alphaChannelConstantColorDoesNotForceRawFactor() {
        // Alpha-channel factors read the A component in D3D11, which is the
        // same alpha value GL uses for both CONSTANT_COLOR and CONSTANT_ALPHA.
        GLShims.glBlendColor(0.25f, 0.5f, 0.75f, 0.4f);
        GLShims.glEnable(GL_BLEND);
        GLShims.glBlendFuncSeparate(
            GL_CONSTANT_ALPHA, GL_ONE_MINUS_CONSTANT_ALPHA,
            GL_CONSTANT_COLOR, GL_ONE_MINUS_CONSTANT_COLOR);

        assertArrayEquals(
            new float[] {0.4f, 0.4f, 0.4f, 0.4f},
            emulation.effectiveBlendFactor(1),
            0.0f);
    }

    @Test
    void mixedConstantColorAndAlphaFallsBackToRawBlendColor() {
        GLShims.glBlendColor(0.25f, 0.5f, 0.75f, 0.4f);
        GLShims.glEnable(GL_BLEND);
        GLShims.glBlendFuncSeparatei(
            0, GL_CONSTANT_ALPHA, GL_ONE_MINUS_CONSTANT_ALPHA, GL_ONE, GL_ZERO);
        GLShims.glBlendFuncSeparatei(
            1, GL_CONSTANT_COLOR, GL_ONE_MINUS_CONSTANT_COLOR, GL_ONE, GL_ZERO);
        GLShims.glEnablei(GL_BLEND, 1);

        assertArrayEquals(
            new float[] {0.25f, 0.5f, 0.75f, 0.4f},
            emulation.effectiveBlendFactor(2),
            0.0f);
    }

    @Test
    void disabledBufferConstantColorDoesNotContaminateConstantAlphaTarget() {
        GLShims.glBlendColor(0.25f, 0.5f, 0.75f, 0.4f);
        GLShims.glEnable(GL_BLEND);
        GLShims.glEnablei(GL_BLEND, 0);
        GLShims.glDisablei(GL_BLEND, 0);
        GLShims.glEnablei(GL_BLEND, 1);
        GLShims.glBlendFuncSeparatei(
            0, GL_CONSTANT_COLOR, GL_ONE_MINUS_CONSTANT_COLOR, GL_ONE, GL_ZERO);
        GLShims.glBlendFuncSeparatei(
            1, GL_CONSTANT_ALPHA, GL_ONE_MINUS_CONSTANT_ALPHA, GL_ONE, GL_ZERO);

        assertArrayEquals(
            new float[] {0.4f, 0.4f, 0.4f, 0.4f},
            emulation.effectiveBlendFactor(2),
            0.0f);
    }

    @Test
    void constantAlphaOnlyAppliesToEnabledRgbWrites() {
        GLShims.glBlendColor(0.25f, 0.5f, 0.75f, 0.4f);
        GLShims.glEnable(GL_BLEND);
        GLShims.glBlendFuncSeparatei(
            0, GL_CONSTANT_ALPHA, GL_ONE_MINUS_CONSTANT_ALPHA, GL_ONE, GL_ZERO);
        GLShims.glBlendFuncSeparatei(
            1, GL_CONSTANT_COLOR, GL_ONE_MINUS_CONSTANT_COLOR, GL_ONE, GL_ZERO);
        GLShims.glEnablei(GL_BLEND, 1);
        // Buffer 1 writes only alpha, so its RGB constant-color factors do
        // not require the raw factor vector.
        GLShims.glColorMaski(1, false, false, false, true);

        assertArrayEquals(
            new float[] {0.4f, 0.4f, 0.4f, 0.4f},
            emulation.effectiveBlendFactor(2),
            0.0f);
    }

    @Test
    void restoringGlobalStateThenEnablingUsesGlobalFuncOnEveryBuffer() {
        GLShims.glEnablei(GL_BLEND, 1);
        GLShims.glBlendFuncSeparatei(1, GL_ONE, GL_ONE_MINUS_SRC_ALPHA, GL_ONE, GL_ONE_MINUS_SRC_ALPHA);
        GLShims.glDisable(GL_BLEND);
        GLShims.glBlendFuncSeparate(GL_ONE, GL_ZERO, GL_ONE, GL_ZERO);

        GLShims.glEnable(GL_BLEND);

        List<GlCompatService.CompatBlendTarget> targets = emulation.effectiveBlendTargets(2);
        assertTrue(targets.get(1).blend());
        BlendFunction function = targets.get(1).function();
        assertNotNull(function);
        assertEquals(SourceFactor.ONE, function.sourceColor());
        assertEquals(DestFactor.ZERO, function.destColor());
        assertEquals(SourceFactor.ONE, targets.get(1).function().sourceAlpha());
        assertEquals(DestFactor.ZERO, targets.get(1).function().destAlpha());
    }
}
