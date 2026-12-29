package com.xgdt.dx11.glcompat.backend;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.mojang.blaze3d.textures.AddressMode;
import com.mojang.blaze3d.textures.FilterMode;
import com.mojang.blaze3d.textures.GpuSampler;
import com.xgdt.dx11.dx11.GlSamplerNames;
import com.xgdt.dx11.glcompat.shim.GLShims;
import java.util.OptionalDouble;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Engine samplers are real {@code GlSampler} instances whose synthetic names
 * must resolve back to the owning device sampler. A renderer can bind a chunk
 * shader's sampler with raw {@code glBindSampler(unit, sampler.getId())}; if
 * that name falls through to the compat sampler registry the draw silently
 * uses the texture's fallback sampler instead of the one the mod selected.
 */
class GlSamplerBindingTest {
    private GlEmulation emulation;

    @BeforeEach
    void reset() {
        this.emulation = GlEmulation.get();
        this.emulation.resetForTest();
        GlSamplerNames.activate();
    }

    @AfterEach
    void tearDown() {
        this.emulation.resetForTest();
    }

    @Test
    void engineSamplerNamesResolveThroughBindSampler() {
        GpuSampler sampler = new TestSampler();
        int name = GlSamplerNames.allocate();
        GlSamplerNames.register(name, sampler);

        assertTrue(GLShims.glIsSampler(name));
        GLShims.glBindSampler(2, name);

        assertSame(sampler, this.emulation.boundSamplerForUnit(2));
        assertSame(sampler, this.emulation.samplerForBinding(null, name));

        // GL deletion must not destroy a sampler the engine owns; the engine
        // closes it when its own reference goes away.
        GLShims.glDeleteSamplers(name);
        assertTrue(GLShims.glIsSampler(name));
        assertSame(sampler, this.emulation.boundSamplerForUnit(2));

        GLShims.glBindSampler(2, 0);
        assertFalse(GLShims.glIsSampler(123456));
    }

    private static final class TestSampler extends GpuSampler {
        @Override
        public AddressMode getAddressModeU() {
            return AddressMode.CLAMP_TO_EDGE;
        }

        @Override
        public AddressMode getAddressModeV() {
            return AddressMode.CLAMP_TO_EDGE;
        }

        @Override
        public FilterMode getMinFilter() {
            return FilterMode.LINEAR;
        }

        @Override
        public FilterMode getMagFilter() {
            return FilterMode.LINEAR;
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
