package com.xgdt.dx11.glcompat.backend;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.mojang.blaze3d.opengl.GlStateManager;
import com.mojang.blaze3d.textures.TextureFormat;
import com.xgdt.dx11.dx11.GlTextureNames;
import com.xgdt.dx11.glcompat.shim.GLShims;
import com.xgdt.dx11.glcompat.state.GLError;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * GlStateManager caches the texture unit, 2D texture bindings, fixed-function
 * state and framebuffer bindings, and skips a GL call when its cache already
 * matches the requested value. Raw GL calls from renderers and shader layers
 * bypass that cache; the emulation must mirror every change back into it so
 * the next engine call cannot be skipped while the real GL state differs.
 */
class GlStateManagerCacheSyncTest {
    private static final int GL_TEXTURE0 = 0x84C0;
    private static final int GL_TEXTURE_2D = GlEmulation.GL_TEXTURE_2D;
    private static final int GL_TEXTURE_CUBE_MAP = GlEmulation.GL_TEXTURE_CUBE_MAP;
    private static final int GL_LEQUAL = 0x0203;
    private static final int GL_SRC_ALPHA = 0x0302;
    private static final int GL_ONE_MINUS_SRC_ALPHA = 0x0303;
    private static final int GL_OR_REVERSE = 0x150B;
    private static final int GL_COPY = 0x1503;

    private final GlEmulation emulation = GlEmulation.get();

    @BeforeAll
    static void activateNames() {
        GlTextureNames.activate();
    }

    @BeforeEach
    void setUp() {
        GLError.clear();
        this.emulation.resetForTest();
    }

    @AfterEach
    void tearDown() {
        GLError.clear();
        this.emulation.resetForTest();
    }

    @Test
    void rawTextureUnitAndBindingCallsUpdateGlStateManagerCache() {
        int atlas = this.emulation.genTexture();
        int light = this.emulation.genTexture();

        GLShims.glActiveTexture(GL_TEXTURE0 + 2);
        GLShims.glBindTexture(GL_TEXTURE_2D, atlas);

        assertEquals(2, GlStateManager.activeTexture);
        assertEquals(atlas, GlStateManager.TEXTURES[2].binding);
        assertEquals(atlas, this.emulation.boundTextureId(2, GL_TEXTURE_2D));

        // A raw unbind on the active unit must clear the cache as well.
        // Otherwise the cache still claims the old texture and the next engine
        // bind of that texture is skipped.
        GLShims.glBindTexture(GL_TEXTURE_2D, 0);
        assertEquals(0, GlStateManager.TEXTURES[2].binding);
        assertEquals(0, this.emulation.boundTextureId(2, GL_TEXTURE_2D));
        assertNotEquals(atlas, GlStateManager.TEXTURES[2].binding);

        // Re-binding through the shim records both sides again.
        GLShims.glActiveTexture(GL_TEXTURE0);
        GLShims.glBindTexture(GL_TEXTURE_2D, light);
        assertEquals(0, GlStateManager.activeTexture);
        assertEquals(light, GlStateManager.TEXTURES[0].binding);
        assertEquals(light, this.emulation.boundTextureId(0, GL_TEXTURE_2D));
    }

    @Test
    void non2dTargetsDoNotOverwrite2dCache() {
        int atlas = this.emulation.genTexture();
        int cube = this.emulation.genTexture();

        GLShims.glActiveTexture(GL_TEXTURE0 + 4);
        GLShims.glBindTexture(GL_TEXTURE_2D, atlas);
        GLShims.glBindTexture(GL_TEXTURE_CUBE_MAP, cube);

        assertEquals(atlas, GlStateManager.TEXTURES[4].binding);
        assertEquals(atlas, this.emulation.boundTextureId(4, GL_TEXTURE_2D));
        assertEquals(cube, this.emulation.boundTextureId(4, GL_TEXTURE_CUBE_MAP));
    }

    @Test
    void outOfRangeActiveUnitInvalidatesActiveTextureCache() {
        GLShims.glActiveTexture(GL_TEXTURE0 + 13);

        assertEquals(13, this.emulation.activeTextureUnit());
        assertEquals(-1, GlStateManager.activeTexture,
            "an unrepresentable unit must force the next _activeTexture to call GL");

        GLShims.glActiveTexture(GL_TEXTURE0 + 1);
        assertEquals(1, this.emulation.activeTextureUnit());
        assertEquals(1, GlStateManager.activeTexture);
    }

    @Test
    void directStateAccessBindTextureUnitUpdatesEmulationAndCache() {
        int texture2d = GLShims.glCreateTextures(GL_TEXTURE_2D);
        int texture3d = GLShims.glCreateTextures(GlEmulation.GL_TEXTURE_3D);

        GLShims.glBindTextureUnit(3, texture2d);
        assertEquals(texture2d, this.emulation.boundTextureId(3, GL_TEXTURE_2D));
        assertEquals(texture2d, GlStateManager.TEXTURES[3].binding);
        assertEquals(0, this.emulation.activeTextureUnit(),
            "glBindTextureUnit must not change the active texture unit");

        GLShims.glBindTextureUnit(3, texture3d);
        assertEquals(texture3d, this.emulation.boundTextureId(3, GlEmulation.GL_TEXTURE_3D));
        assertEquals(texture2d, this.emulation.boundTextureId(3, GL_TEXTURE_2D),
            "binding another target leaves the unit's 2D binding alone");

        GLShims.glBindTextureUnit(3, 0);
        assertEquals(0, this.emulation.boundTextureId(3, GL_TEXTURE_2D));
        assertEquals(0, this.emulation.boundTextureId(3, GlEmulation.GL_TEXTURE_3D));
        assertEquals(0, GlStateManager.TEXTURES[3].binding);

        GLShims.glBindTextureUnit(3, 424242);
        assertEquals(GLError.INVALID_VALUE, GLError.pop());
    }

    @Test
    void rejectedBindKeepsCacheOnActualBinding() {
        int texture = this.emulation.genTexture();
        GLShims.glBindTexture(GL_TEXTURE_2D, texture);
        assertEquals(texture, GlStateManager.TEXTURES[0].binding);

        GLShims.glBindTexture(GL_TEXTURE_2D, 424242);

        assertEquals(GLError.INVALID_VALUE, GLError.pop());
        assertEquals(texture, this.emulation.boundTextureId(0, GL_TEXTURE_2D));
        assertEquals(texture, GlStateManager.TEXTURES[0].binding);
    }

    @Test
    void deletingBoundTextureClearsEmulationAndCache() {
        int texture = this.emulation.genTexture();
        GLShims.glActiveTexture(GL_TEXTURE0 + 1);
        GLShims.glBindTexture(GL_TEXTURE_2D, texture);

        GLShims.glDeleteTextures(texture);

        assertEquals(0, this.emulation.boundTextureId(1, GL_TEXTURE_2D));
        assertEquals(0, GlStateManager.TEXTURES[1].binding);
    }

    @Test
    void deletingBoundEngineTextureClearsAliasBindingAndCache() {
        GlTestSupport.TestTexture engineTexture =
            GlTestSupport.engineTexture(TextureFormat.RGBA8, 4, 4, 1, 1);
        try {
            int name = engineTexture.glId();
            GLShims.glActiveTexture(GL_TEXTURE0 + 2);
            GLShims.glBindTexture(GL_TEXTURE_2D, name);
            assertEquals(name, GlStateManager.TEXTURES[2].binding);

            GLShims.glDeleteTextures(name);

            assertEquals(0, this.emulation.boundTextureId(2, GL_TEXTURE_2D));
            assertEquals(0, GlStateManager.TEXTURES[2].binding);
        } finally {
            GlTestSupport.unregister(engineTexture);
        }
    }

    @Test
    void fixedFunctionStateChangesUpdateGlStateManagerCaches() {
        GLShims.glDisable(GlEmulation.GL_DEPTH_TEST_CAP);
        assertFalse(GlStateManager.DEPTH.mode.enabled);
        GLShims.glDepthFunc(GL_LEQUAL);
        assertEquals(GL_LEQUAL, GlStateManager.DEPTH.func);
        GLShims.glDepthMask(false);
        assertFalse(GlStateManager.DEPTH.mask);

        GLShims.glEnable(GlEmulation.GL_CULL_FACE_CAP);
        assertTrue(GlStateManager.CULL.enable.enabled);
        GLShims.glDisable(GlEmulation.GL_CULL_FACE_CAP);
        assertFalse(GlStateManager.CULL.enable.enabled);

        GLShims.glEnable(GlEmulation.GL_SCISSOR_TEST_CAP);
        assertTrue(GlStateManager.SCISSOR.mode.enabled);
        GLShims.glDisable(GlEmulation.GL_SCISSOR_TEST_CAP);
        assertFalse(GlStateManager.SCISSOR.mode.enabled);

        GLShims.glEnable(GlEmulation.GL_BLEND_CAP);
        GLShims.glBlendFuncSeparate(
            GL_SRC_ALPHA, GL_ONE_MINUS_SRC_ALPHA, GL_SRC_ALPHA, GL_ONE_MINUS_SRC_ALPHA);
        assertTrue(GlStateManager.BLEND.mode.enabled);
        assertEquals(GL_SRC_ALPHA, GlStateManager.BLEND.srcRgb);
        assertEquals(GL_ONE_MINUS_SRC_ALPHA, GlStateManager.BLEND.dstRgb);
        assertEquals(GL_SRC_ALPHA, GlStateManager.BLEND.srcAlpha);
        assertEquals(GL_ONE_MINUS_SRC_ALPHA, GlStateManager.BLEND.dstAlpha);

        GLShims.glColorMask(false, true, false, true);
        assertFalse(GlStateManager.COLOR_MASK.red);
        assertTrue(GlStateManager.COLOR_MASK.green);
        assertFalse(GlStateManager.COLOR_MASK.blue);
        assertTrue(GlStateManager.COLOR_MASK.alpha);

        GLShims.glEnable(GlEmulation.GL_POLYGON_OFFSET_FILL_CAP);
        GLShims.glPolygonOffset(1.5f, -2.0f);
        assertTrue(GlStateManager.POLY_OFFSET.fill.enabled);
        assertEquals(1.5f, GlStateManager.POLY_OFFSET.factor);
        assertEquals(-2.0f, GlStateManager.POLY_OFFSET.units);

        GLShims.glEnable(GlEmulation.GL_COLOR_LOGIC_OP_CAP);
        GLShims.glLogicOp(GL_OR_REVERSE);
        assertTrue(GlStateManager.COLOR_LOGIC.enable.enabled);
        assertEquals(GL_OR_REVERSE, GlStateManager.COLOR_LOGIC.op);
    }

    @Test
    void framebufferBindingsAndDeletionUpdateGlStateManagerCache() {
        int first = this.emulation.genFramebuffer();
        int second = this.emulation.genFramebuffer();

        GLShims.glBindFramebuffer(GlEmulation.GL_DRAW_FRAMEBUFFER, first);
        assertEquals(first, GlStateManager.writeFbo);
        assertEquals(0, GlStateManager.readFbo);

        GLShims.glBindFramebuffer(GlEmulation.GL_READ_FRAMEBUFFER, second);
        assertEquals(second, GlStateManager.readFbo);
        assertEquals(first, GlStateManager.writeFbo);

        GLShims.glBindFramebuffer(GlEmulation.GL_FRAMEBUFFER, second);
        assertEquals(second, GlStateManager.readFbo);
        assertEquals(second, GlStateManager.writeFbo);

        GLShims.glDeleteFramebuffers(second);
        assertEquals(0, this.emulation.readFboId);
        assertEquals(0, this.emulation.drawFboId);
        assertEquals(0, GlStateManager.readFbo);
        assertEquals(0, GlStateManager.writeFbo);
    }

    @Test
    void resetForTestRestoresGlStateManagerCacheDefaults() {
        int texture = this.emulation.genTexture();
        int framebuffer = this.emulation.genFramebuffer();
        GLShims.glActiveTexture(GL_TEXTURE0 + 5);
        GLShims.glBindTexture(GL_TEXTURE_2D, texture);
        GLShims.glDisable(GlEmulation.GL_DEPTH_TEST_CAP);
        GLShims.glDepthFunc(GL_LEQUAL);
        GLShims.glDepthMask(false);
        GLShims.glEnable(GlEmulation.GL_BLEND_CAP);
        GLShims.glBlendFuncSeparate(
            GL_SRC_ALPHA, GL_ONE_MINUS_SRC_ALPHA, GL_SRC_ALPHA, GL_ONE_MINUS_SRC_ALPHA);
        GLShims.glEnable(GlEmulation.GL_CULL_FACE_CAP);
        GLShims.glEnable(GlEmulation.GL_SCISSOR_TEST_CAP);
        GLShims.glEnable(GlEmulation.GL_POLYGON_OFFSET_FILL_CAP);
        GLShims.glPolygonOffset(2.0f, 3.0f);
        GLShims.glEnable(GlEmulation.GL_COLOR_LOGIC_OP_CAP);
        GLShims.glLogicOp(GL_OR_REVERSE);
        GLShims.glColorMask(false, false, false, false);
        GLShims.glBindFramebuffer(GlEmulation.GL_FRAMEBUFFER, framebuffer);

        this.emulation.resetForTest();

        assertEquals(0, GlStateManager.activeTexture);
        for (GlStateManager.TextureState state : GlStateManager.TEXTURES) {
            assertEquals(0, state.binding);
        }
        assertEquals(0, GlStateManager.readFbo);
        assertEquals(0, GlStateManager.writeFbo);
        assertTrue(GlStateManager.DEPTH.mode.enabled);
        assertEquals(0x0201, GlStateManager.DEPTH.func);
        assertTrue(GlStateManager.DEPTH.mask);
        assertFalse(GlStateManager.BLEND.mode.enabled);
        assertEquals(1, GlStateManager.BLEND.srcRgb);
        assertEquals(0, GlStateManager.BLEND.dstRgb);
        assertEquals(1, GlStateManager.BLEND.srcAlpha);
        assertEquals(0, GlStateManager.BLEND.dstAlpha);
        assertFalse(GlStateManager.CULL.enable.enabled);
        assertFalse(GlStateManager.SCISSOR.mode.enabled);
        assertFalse(GlStateManager.POLY_OFFSET.fill.enabled);
        assertEquals(0.0f, GlStateManager.POLY_OFFSET.factor);
        assertEquals(0.0f, GlStateManager.POLY_OFFSET.units);
        assertFalse(GlStateManager.COLOR_LOGIC.enable.enabled);
        assertEquals(GL_COPY, GlStateManager.COLOR_LOGIC.op);
        assertTrue(GlStateManager.COLOR_MASK.red);
        assertTrue(GlStateManager.COLOR_MASK.green);
        assertTrue(GlStateManager.COLOR_MASK.blue);
        assertTrue(GlStateManager.COLOR_MASK.alpha);
    }
}
