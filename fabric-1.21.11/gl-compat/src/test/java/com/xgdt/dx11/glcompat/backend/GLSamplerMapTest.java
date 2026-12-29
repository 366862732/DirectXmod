package com.xgdt.dx11.glcompat.backend;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;

/** GL sampler state to D3D11 sampler description mapping. */
class GLSamplerMapTest {
    @Test
    void wrapModesMapToD3d11AddressModes() {
        assertEquals(1, GLSamplerMap.addressMode(GlEmulation.GL_REPEAT));
        assertEquals(2, GLSamplerMap.addressMode(GlEmulation.GL_MIRRORED_REPEAT));
        assertEquals(3, GLSamplerMap.addressMode(GlEmulation.GL_CLAMP));
        assertEquals(3, GLSamplerMap.addressMode(GlEmulation.GL_CLAMP_TO_EDGE));
        assertEquals(4, GLSamplerMap.addressMode(GlEmulation.GL_CLAMP_TO_BORDER));
        assertEquals(5, GLSamplerMap.addressMode(GlEmulation.GL_MIRROR_CLAMP_TO_EDGE));
    }

    @Test
    void filtersMapToD3d11FilterBits() {
        assertEquals(0x00, GLSamplerMap.filter(0x2600, 0x2600, 1.0f));
        assertEquals(0x04, GLSamplerMap.filter(0x2600, 0x2601, 1.0f));
        assertEquals(0x10, GLSamplerMap.filter(0x2601, 0x2600, 1.0f));
        assertEquals(0x14, GLSamplerMap.filter(0x2601, 0x2601, 1.0f));
        assertEquals(0x10, GLSamplerMap.filter(0x2701, 0x2600, 1.0f));
        assertEquals(0x01, GLSamplerMap.filter(0x2702, 0x2600, 1.0f));
        assertEquals(0x15, GLSamplerMap.filter(0x2703, 0x2601, 1.0f));
        assertEquals(0x55, GLSamplerMap.filter(0x2703, 0x2601, 8.0f));
        // GL only applies anisotropy to a linear minification path.
        assertEquals(0x00, GLSamplerMap.filter(0x2600, 0x2600, 8.0f));
        assertEquals(0x01, GLSamplerMap.filter(0x2702, 0x2600, 8.0f));
    }
}
