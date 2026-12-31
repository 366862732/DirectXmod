package com.xgdt.dx11.dx11;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.mojang.blaze3d.opengl.GlTexture;
import com.mojang.blaze3d.textures.GpuTexture;
import com.mojang.blaze3d.textures.TextureFormat;
import java.util.HashSet;
import java.util.Set;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * The synthetic GL name registry: names only resolve while the compatibility
 * layer is installed, allocation never repeats, and unregistering drops the
 * mapping without touching the texture.
 */
class GlTextureNamesTest {
    @BeforeEach
    void setUp() {
        GlTextureNames.resetForTest();
    }

    @AfterEach
    void tearDown() {
        GlTextureNames.resetForTest();
    }

    @Test
    void namesStayInvisibleUntilTheCompatLayerActivates() {
        GlTexture texture = new TestTexture(GlTextureNames.allocate());
        GlTextureNames.register(texture.glId(), texture);

        assertFalse(GlTextureNames.isActive());
        assertFalse(GlTextureNames.contains(texture.glId()));
        assertNull(GlTextureNames.get(texture.glId()));
        assertEquals(0, GlTextureNames.size());
    }

    @Test
    void activeNamesResolveAndUnregister() {
        GlTextureNames.activate();
        GlTexture texture = new TestTexture(GlTextureNames.allocate());
        GlTextureNames.register(texture.glId(), texture);

        assertTrue(GlTextureNames.isActive());
        assertTrue(GlTextureNames.contains(texture.glId()));
        assertSame(texture, GlTextureNames.get(texture.glId()));
        assertEquals(1, GlTextureNames.size());

        GlTextureNames.unregister(texture.glId());
        assertFalse(GlTextureNames.contains(texture.glId()));
        assertNull(GlTextureNames.get(texture.glId()));
        assertEquals(0, GlTextureNames.size());

        // Unknown names are ignored, never an error: engine shutdown races a
        // closing texture against the last GL reference.
        GlTextureNames.unregister(123456);
    }

    @Test
    void allocationNeverRepeatsAndAvoidsModTextureNames() {
        Set<Integer> seen = new HashSet<>();
        for (int i = 0; i < 10_000; ++i) {
            int name = GlTextureNames.allocate();
            assertTrue(name >= GlTextureNames.FIRST_NAME, "name above the mod GL range");
            assertTrue(seen.add(name), "duplicate synthetic name " + name);
        }
    }

    private static final class TestTexture extends GlTexture {
        TestTexture(int name) {
            super(GpuTexture.USAGE_TEXTURE_BINDING, "test", TextureFormat.RGBA8, 1, 1, 1, 1, name);
        }

        @Override
        public void close() {
            this.closed = true;
        }
    }
}
