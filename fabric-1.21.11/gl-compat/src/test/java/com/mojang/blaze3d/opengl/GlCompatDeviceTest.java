package com.mojang.blaze3d.opengl;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Field;
import org.junit.jupiter.api.Test;

/**
 * The facade must be allocatable without a GL context (it is a {@link GlDevice}
 * only so mod casts succeed) and must answer the GL-only entry points without
 * touching the skipped {@link GlDevice} constructor fields.
 */
class GlCompatDeviceTest {
    @Test
    void facadeIsAllocatedWithoutGlAndServesGlOnlyAccessors() {
        GlCompatDevice device = GlCompatDevice.allocate();

        assertInstanceOf(GlDevice.class, device);
        assertSame(GlCompatDirectStateAccess.INSTANCE, device.directStateAccess());
        assertSame(GlCompatVertexArrayCache.INSTANCE, device.vertexArrayCache());
        assertSame(GlCompatBufferStorage.INSTANCE, device.getBufferStorage());
        assertSame(GlCompatDebugLabel.INSTANCE, device.debugLabels());
        assertTrue(device.getEnabledExtensions().isEmpty());
        assertEquals(16, device.getMaxSupportedAnisotropy());
        assertFalse(device.debugLabels().exists());
    }

    @Test
    void compiledPipelinesExposeANonNullProgram() throws Exception {
        Field field = GlCompatDevice.class.getDeclaredField("COMPAT_PIPELINE_PROGRAM");
        field.setAccessible(true);
        GlProgram program = (GlProgram) field.get(null);

        assertNotNull(program, "mods dereference GlRenderPipeline.program()");
        assertEquals(0, program.getProgramId(), "program id 0 is the GL no-program sentinel");
        GlRenderPipeline pipeline = new GlRenderPipeline(null, program);
        assertSame(program, pipeline.program());
        assertTrue(pipeline.isValid(), "a compiled pipeline must still report valid");
    }
}
