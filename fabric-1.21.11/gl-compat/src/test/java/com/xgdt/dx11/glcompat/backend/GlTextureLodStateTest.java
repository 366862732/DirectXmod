package com.xgdt.dx11.glcompat.backend;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.xgdt.dx11.glcompat.shim.GLShims;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * GL texture LOD state. D3D11 samples a mip range carried by the SRV and
 * clamps LOD with the sampler, while GL keeps BASE_LEVEL/MAX_LEVEL/MIN_LOD/
 * MAX_LOD on the texture object. Textures uploaded without mip generation
 * commonly set MAX_LEVEL=0 and MAX_LOD=0; ignoring those values made the
 * shared sampler read uninitialised levels.
 */
class GlTextureLodStateTest {
    private static final int GL_NEAREST = 0x2600;
    private static final int GL_LINEAR = 0x2601;
    private static final int GL_NEAREST_MIPMAP_LINEAR = 0x2702;
    private static final int GL_LINEAR_MIPMAP_LINEAR = 0x2703;

    private final GlEmulation emulation = GlEmulation.get();

    @BeforeEach
    void setUp() {
        this.emulation.resetForTest();
    }

    @AfterEach
    void tearDown() {
        this.emulation.resetForTest();
    }

    private static CompatTexture texture(int mipLevels, int minFilter) {
        CompatTexture texture = new CompatTexture(1);
        texture.mipLevels = mipLevels;
        texture.minFilter = minFilter;
        // Defining the full chain makes every level available to filters.
        texture.markLevelDefined(mipLevels - 1);
        return texture;
    }

    @Test
    void nonMipmapFiltersNeverSelectAMipLevel() {
        for (int filter : new int[] {GL_NEAREST, GL_LINEAR}) {
            CompatTexture texture = texture(6, filter);
            assertFalse(CompatTexture.isMipmapFilter(filter));
            assertEquals(5, texture.effectiveMaxLevel());
            assertEquals(0.0f, texture.samplerMaxLod());
        }
    }

    @Test
    void mipmapFilterIsClampedToTheAllocatedChain() {
        CompatTexture texture = texture(6, GL_LINEAR_MIPMAP_LINEAR);
        assertTrue(CompatTexture.isMipmapFilter(texture.minFilter));
        assertEquals(5, texture.effectiveMaxLevel());
        // GL's default MAX_LOD is 1000; the chain has six levels (0..5).
        assertEquals(5.0f, texture.samplerMaxLod());
    }

    @Test
    void maxLevelLimitsBothTheViewAndTheSampler() {
        CompatTexture texture = texture(6, GL_NEAREST_MIPMAP_LINEAR);
        texture.maxLevel = 2;
        assertEquals(2, texture.effectiveMaxLevel());
        assertEquals(3, texture.samplingLevelCount());
        assertEquals(2.0f, texture.samplerMaxLod());
    }

    @Test
    void maxLevelZeroDisablesMipSampling() {
        CompatTexture texture = texture(6, GL_LINEAR_MIPMAP_LINEAR);
        texture.maxLevel = 0;
        assertEquals(0, texture.effectiveMaxLevel());
        assertEquals(1, texture.samplingLevelCount());
        assertEquals(0.0f, texture.samplerMaxLod());
    }

    @Test
    void baseLevelMakesTheLodRangeRelativeToTheView() {
        CompatTexture texture = texture(6, GL_LINEAR_MIPMAP_LINEAR);
        texture.baseLevel = 2;
        texture.maxLevel = 4;
        assertEquals(2, texture.effectiveBaseLevel());
        assertEquals(3, texture.samplingLevelCount());
        // Levels 2..4 -> the view has LOD 0..2, so GL's unbounded MAX_LOD
        // becomes 2 relative to the most detailed level in the SRV.
        assertEquals(2.0f, texture.samplerMaxLod());
    }

    @Test
    void maxLodBelowTheChainIsPreserved() {
        CompatTexture texture = texture(6, GL_LINEAR_MIPMAP_LINEAR);
        texture.maxLod = 1.5f;
        assertEquals(1.5f, texture.samplerMaxLod());
    }

    @Test
    void baseLevelIsClampedToMaxLevel() {
        CompatTexture texture = texture(4, GL_LINEAR_MIPMAP_LINEAR);
        texture.maxLevel = 1;
        texture.baseLevel = 3;
        assertEquals(1, texture.effectiveBaseLevel());
        assertEquals(1, texture.samplingLevelCount());
        assertEquals(0.0f, texture.samplerMaxLod());
    }

    @Test
    void glTexParameterTracksTheMipAndLodState() {
        int id = GLShims.glGenTextures();
        GLShims.glBindTexture(GlEmulation.GL_TEXTURE_2D, id);
        GLShims.glTexParameteri(
            GlEmulation.GL_TEXTURE_2D, GlEmulation.GL_TEXTURE_MAX_LEVEL, 0);
        GLShims.glTexParameteri(
            GlEmulation.GL_TEXTURE_2D, GlEmulation.GL_TEXTURE_BASE_LEVEL, 0);
        GLShims.glTexParameteri(
            GlEmulation.GL_TEXTURE_2D, GlEmulation.GL_TEXTURE_MIN_LOD, 1);
        GLShims.glTexParameterf(
            GlEmulation.GL_TEXTURE_2D, GlEmulation.GL_TEXTURE_MAX_LOD, 2.5f);
        GLShims.glTexParameteri(
            GlEmulation.GL_TEXTURE_2D, GlEmulation.GL_TEXTURE_WRAP_R, 0x812F);

        CompatTexture texture = this.emulation.texture(id);
        assertEquals(0, texture.maxLevel);
        assertEquals(0, texture.baseLevel);
        assertEquals(1.0f, texture.minLod);
        assertEquals(2.5f, texture.maxLod);
        assertEquals(0x812F, texture.wrapR);
    }

    @Test
    void undefinedMipLevelsAreNotSampled() {
        CompatTexture texture = new CompatTexture(1);
        texture.mipLevels = 6;
        texture.minFilter = GL_LINEAR_MIPMAP_LINEAR;
        assertEquals(0, texture.effectiveMaxLevel());
        assertEquals(0.0f, texture.samplerMaxLod());
        assertEquals(1, texture.samplingLevelCount());

        texture.markLevelDefined(0);
        assertEquals(0, texture.effectiveMaxLevel());
        texture.markLevelDefined(2);
        assertEquals(2, texture.effectiveMaxLevel());
        assertEquals(2.0f, texture.samplerMaxLod());
        // A later level 0 upload must not lower the highest defined level.
        texture.markLevelDefined(0);
        assertEquals(2, texture.effectiveMaxLevel());
    }

    @Test
    void explicitLodRangeIsRelativeToBaseLevel() {
        CompatTexture texture = texture(6, GL_LINEAR_MIPMAP_LINEAR);
        texture.baseLevel = 2;
        texture.maxLevel = 5;
        texture.maxLod = 1.5f;
        texture.minLod = 0.5f;
        assertEquals(1.5f, texture.samplerMaxLod());
        assertEquals(0.5f, texture.samplerMinLod());
    }
}
