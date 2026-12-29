package com.xgdt.dx11.dx11;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.mojang.blaze3d.textures.AddressMode;
import com.mojang.blaze3d.textures.FilterMode;
import com.mojang.blaze3d.textures.GpuSampler;
import java.util.HashSet;
import java.util.OptionalDouble;
import java.util.Set;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * The synthetic GL sampler registry mirrors {@link GlTextureNames}: names stay
 * invisible until the compatibility layer activates, resolve to the owning
 * engine sampler after activation, and never collide with compat-created GL
 * sampler names.
 */
class GlSamplerNamesTest {
    @BeforeEach
    void setUp() {
        GlSamplerNames.resetForTest();
    }

    @AfterEach
    void tearDown() {
        GlSamplerNames.resetForTest();
    }

    @Test
    void namesStayInvisibleUntilTheCompatLayerActivates() {
        GpuSampler sampler = new TestSampler();
        int name = GlSamplerNames.allocate();
        GlSamplerNames.register(name, sampler);

        assertFalse(GlSamplerNames.isActive());
        assertFalse(GlSamplerNames.contains(name));
        assertNull(GlSamplerNames.get(name));
        assertEquals(0, GlSamplerNames.size());
    }

    @Test
    void activeNamesResolveAndUnregister() {
        GlSamplerNames.activate();
        GpuSampler sampler = new TestSampler();
        int name = GlSamplerNames.allocate();
        GlSamplerNames.register(name, sampler);

        assertTrue(GlSamplerNames.isActive());
        assertTrue(GlSamplerNames.contains(name));
        assertSame(sampler, GlSamplerNames.get(name));
        assertEquals(1, GlSamplerNames.size());

        GlSamplerNames.unregister(name);
        assertFalse(GlSamplerNames.contains(name));
        assertNull(GlSamplerNames.get(name));
        assertEquals(0, GlSamplerNames.size());

        // Unknown names are ignored, never an error: engine shutdown races a
        // closing sampler against the last GL reference.
        GlSamplerNames.unregister(123456);
    }

    @Test
    void allocationNeverRepeatsAndAvoidsCompatSamplerNames() {
        Set<Integer> seen = new HashSet<>();
        for (int i = 0; i < 10_000; ++i) {
            int name = GlSamplerNames.allocate();
            assertTrue(name >= GlSamplerNames.FIRST_NAME, "name above the compat sampler range");
            assertTrue(seen.add(name), "duplicate synthetic name " + name);
        }
    }

    private static final class TestSampler extends GpuSampler {
        @Override
        public AddressMode getAddressModeU() {
            return AddressMode.REPEAT;
        }

        @Override
        public AddressMode getAddressModeV() {
            return AddressMode.REPEAT;
        }

        @Override
        public FilterMode getMinFilter() {
            return FilterMode.NEAREST;
        }

        @Override
        public FilterMode getMagFilter() {
            return FilterMode.NEAREST;
        }

        @Override
        public int getMaxAnisotropy() {
            return 1;
        }

        @Override
        public OptionalDouble getMaxLod() {
            return OptionalDouble.empty();
        }

        @Override
        public void close() {
        }
    }
}
