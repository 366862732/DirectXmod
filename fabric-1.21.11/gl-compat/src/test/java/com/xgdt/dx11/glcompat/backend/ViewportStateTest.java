package com.xgdt.dx11.glcompat.backend;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;

import com.xgdt.dx11.dx11.GlCompatService;
import com.xgdt.dx11.glcompat.shim.GLShims;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * The GL viewport is tracked for raw-GL draws, and opening an engine render
 * pass resets it to the full target just like {@code GlCommandEncoder} does.
 */
class ViewportStateTest {
    private final GlEmulation emulation = GlEmulation.get();

    @BeforeEach
    void setUp() {
        emulation.resetForTest();
    }

    @AfterEach
    void tearDown() {
        emulation.resetForTest();
    }

    @Test
    void glViewportIsTracked() {
        GLShims.glViewport(32, 16, 640, 360);

        assertArrayEquals(new int[] {32, 16, 640, 360}, emulation.viewport);
    }

    @Test
    void openingARenderPassResetsToTheFullTarget() {
        GLShims.glViewport(32, 16, 640, 360);

        GlCompatService.noteRenderPassOpened(1920, 1080);

        assertArrayEquals(new int[] {0, 0, 1920, 1080}, emulation.viewport);
    }

    @Test
    void degeneratePassTargetLeavesTheViewportAlone() {
        GLShims.glViewport(10, 20, 30, 40);

        GlCompatService.noteRenderPassOpened(0, 0);

        assertArrayEquals(new int[] {10, 20, 30, 40}, emulation.viewport);
    }

    @Test
    void explicitViewportAfterASmallerPassTargetWins() {
        // A render pass over a smaller target resets the viewport; the next
        // explicit full-size viewport request must still reach the emulation.
        GLShims.glViewport(0, 0, 854, 480);
        GlCompatService.noteRenderPassOpened(128, 128);
        assertArrayEquals(new int[] {0, 0, 128, 128}, emulation.viewport);

        GLShims.glViewport(0, 0, 854, 480);

        assertArrayEquals(new int[] {0, 0, 854, 480}, emulation.viewport);
    }
}
