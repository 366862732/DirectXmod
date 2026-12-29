package com.xgdt.dx11.glcompat.backend;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.xgdt.dx11.glcompat.shim.GLShims;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * GL_FRAMEBUFFER_SRGB is ordinary capability state with a GL default of
 * disabled, and clears must observe the per-draw-buffer colour write masks.
 */
class FramebufferSrgbAndClearStateTest {
    private static final int GL_FRAMEBUFFER_SRGB = 0x8DB9;

    private final GlEmulation emulation = GlEmulation.get();

    @BeforeEach
    void setUp() {
        emulation.resetForTest();
        GLShims.glColorMask(true, true, true, true);
    }

    @AfterEach
    void tearDown() {
        GLShims.glDisable(GL_FRAMEBUFFER_SRGB);
        GLShims.glColorMask(true, true, true, true);
        emulation.resetForTest();
    }

    @Test
    void srgbWriteIsDisabledByDefault() {
        assertFalse(emulation.isEnabled(GL_FRAMEBUFFER_SRGB));
        assertEquals(0, GLShims.glGetInteger(GL_FRAMEBUFFER_SRGB));
    }

    @Test
    void enableDisableAndQueryTrackSrgbWrite() {
        GLShims.glEnable(GL_FRAMEBUFFER_SRGB);
        assertTrue(emulation.isEnabled(GL_FRAMEBUFFER_SRGB));
        assertTrue(emulation.framebufferSrgbEnabled);
        assertEquals(1, GLShims.glGetInteger(GL_FRAMEBUFFER_SRGB));

        GLShims.glDisable(GL_FRAMEBUFFER_SRGB);
        assertFalse(emulation.isEnabled(GL_FRAMEBUFFER_SRGB));
        assertFalse(emulation.framebufferSrgbEnabled);
        assertEquals(0, GLShims.glGetInteger(GL_FRAMEBUFFER_SRGB));
    }

    @Test
    void resetRestoresTheGlDefault() {
        GLShims.glEnable(GL_FRAMEBUFFER_SRGB);

        emulation.resetForTest();

        assertFalse(emulation.framebufferSrgbEnabled);
    }

    @Test
    void clearMasksFollowGlobalAndIndexedColorMaskState() {
        assertEquals(0xF, emulation.effectiveColorMask(0));

        GLShims.glColorMask(false, true, false, true);
        assertEquals(0xA, emulation.effectiveColorMask(0));
        assertEquals(0xA, emulation.effectiveColorMask(3));

        GLShims.glColorMaski(1, true, false, true, false);
        assertEquals(0xA, emulation.effectiveColorMask(0));
        assertEquals(0x5, emulation.effectiveColorMask(1));

        // A non-indexed glColorMask replaces every indexed override.
        GLShims.glColorMask(true, true, true, true);
        assertEquals(0xF, emulation.effectiveColorMask(1));
    }

    @Test
    void srgbCapabilityIsNotIndexed() {
        GLShims.glEnablei(GL_FRAMEBUFFER_SRGB, 2);

        assertTrue(emulation.framebufferSrgbEnabled);
        assertTrue(emulation.isEnabledIndexed(GL_FRAMEBUFFER_SRGB, 0));
        assertTrue(emulation.isEnabledIndexed(GL_FRAMEBUFFER_SRGB, 5));
    }
}
