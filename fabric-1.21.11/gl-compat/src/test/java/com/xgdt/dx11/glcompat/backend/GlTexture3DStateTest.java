package com.xgdt.dx11.glcompat.backend;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import com.xgdt.dx11.glcompat.shim.GLShims;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * GL state that only matters for volume textures: the image-height/skip-images
 * unpack parameters and the safe no-device path for glTexImage3D. Without them
 * a pack that selects {@code TEXTURE_3D} silently uploads nothing.
 */
class GlTexture3DStateTest {
    private final GlEmulation emulation = GlEmulation.get();

    @BeforeEach
    void setUp() {
        this.emulation.resetForTest();
    }

    @Test
    void unpackImageStateIsTracked() {
        GLShims.glPixelStorei(GlEmulation.GL_UNPACK_IMAGE_HEIGHT, 7);
        GLShims.glPixelStorei(GlEmulation.GL_UNPACK_SKIP_IMAGES, 3);
        assertEquals(7, this.emulation.unpackImageHeight);
        assertEquals(3, this.emulation.unpackSkipImages);
        GLShims.glPixelStorei(GlEmulation.GL_UNPACK_IMAGE_HEIGHT, 0);
        GLShims.glPixelStorei(GlEmulation.GL_UNPACK_SKIP_IMAGES, 0);
    }

    @Test
    void volumeDefinitionWithoutADeviceStaysIncomplete() {
        int id = this.emulation.genTexture();
        this.emulation.bindTexture(GlEmulation.GL_TEXTURE_3D, id);
        assertFalse(this.emulation.texImage3D(
            GlEmulation.GL_TEXTURE_3D, 0, GLFormatMap.GL_R8UI, 64, 64, 64,
            0, GLFormatMap.GL_RED, GLFormatMap.GL_UNSIGNED_BYTE, null));
        CompatTexture texture = this.emulation.texture(id);
        assertFalse(texture.defined, "no device means no D3D11 volume");
        assertEquals(1, texture.depth, "an undefined texture keeps the GL default depth");
        assertFalse(texture.is3D);
        this.emulation.deleteTexture(id);
    }
}
