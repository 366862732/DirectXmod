package com.xgdt.dx11.glcompat.backend;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.xgdt.dx11.dx11.GlCompatService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Shader layers size their sampler-unit pool from
 * {@code GL_MAX_TEXTURE_IMAGE_UNITS}.
 * D3D11 binds 128 SRVs but only 16 samplers, so the GL limit must describe the
 * SRV capacity it can expose; otherwise shader packs with more than 16
 * samplers are refused before a single pixel is drawn.
 */
class GlTextureUnitLimitTest {
    private GlEmulation emulation;

    @BeforeEach
    void reset() {
        this.emulation = GlEmulation.get();
        this.emulation.resetForTest();
    }

    @AfterEach
    void tearDown() {
        this.emulation.resetForTest();
    }

    @Test
    void fragmentAndCombinedTextureUnitLimitsCoverShaderPackSamplers() {
        int units = this.emulation.getInteger(GlEmulation.GL_MAX_TEXTURE_IMAGE_UNITS);
        assertEquals(GlCompatService.MAX_TEXTURE_UNITS, units);
        assertTrue(units >= 24, "a composite stage may declare 24 samplers");
        assertEquals(units,
            this.emulation.getInteger(GlEmulation.GL_MAX_VERTEX_TEXTURE_IMAGE_UNITS));
        assertEquals(units,
            this.emulation.getInteger(GlEmulation.GL_MAX_COMBINED_TEXTURE_IMAGE_UNITS));
        assertEquals(GlCompatService.MAX_SAMPLER_SLOTS, 16,
            "D3D11 still has 16 sampler registers; grouping is what makes 24 work");
    }

    @Test
    void everyReportedUnitCanBeMadeActive() {
        for (int unit = 0; unit < GlCompatService.MAX_TEXTURE_UNITS; ++unit) {
            this.emulation.activeTexture(0x84C0 + unit);
            assertEquals(unit, this.emulation.activeTextureUnit());
        }
    }
}
