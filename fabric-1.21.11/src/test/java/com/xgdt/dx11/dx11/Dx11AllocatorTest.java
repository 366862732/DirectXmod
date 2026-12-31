package com.xgdt.dx11.dx11;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;

import com.mojang.blaze3d.opengl.GlSampler;
import org.junit.jupiter.api.Test;

/**
 * The engine's GL wrapper objects must be constructible without running
 * Mojang's GL constructors (there is no GL context on the D3D11 path). This is
 * the same constructor-free allocation the {@code GlDevice} facade already
 * relies on.
 */
class Dx11AllocatorTest {
    @Test
    void allocatesWithoutInvokingTheConstructor() {
        NeedsArguments instance = Dx11Allocator.allocate(NeedsArguments.class);

        assertNotNull(instance);
        // The constructor throws before assigning; a constructed instance
        // would therefore have value 42 and the test would fail.
        assertEquals(0, instance.value);
    }

    @Test
    void allocatesTheEngineSamplerWithoutItsGlConstructor() {
        Dx11Sampler sampler = Dx11Allocator.allocate(Dx11Sampler.class);

        // GlSampler's constructor would allocate a real GL sampler object and
        // fail without a context; allocation must skip it while keeping the
        // class hierarchy mods cast to.
        assertInstanceOf(GlSampler.class, sampler);
        assertInstanceOf(Dx11Sampler.class, sampler);
    }

    private static final class NeedsArguments {
        private int value;

        private NeedsArguments(int value) {
            this.value = 42;
            throw new AssertionError("constructor must not run");
        }
    }
}
