package com.xgdt.dx11.glcompat.backend;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.mojang.blaze3d.opengl.GlTexture;
import com.mojang.blaze3d.textures.GpuTexture;
import com.mojang.blaze3d.textures.TextureFormat;
import com.xgdt.dx11.dx11.GlTextureNames;
import com.xgdt.dx11.glcompat.shim.GLShims;
import com.xgdt.dx11.glcompat.state.GLError;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Depth-only framebuffers: glDrawBuffer(GL_NONE) with a depth attachment must
 * be complete and drawable. A depth texture bound while the draw buffer is
 * still GL_COLOR_ATTACHMENT0 must not report
 * GL_FRAMEBUFFER_INCOMPLETE_DRAW_BUFFER (0x8CDB) once GL_NONE is selected.
 */
class DepthOnlyFramebufferTest {
    private static final int GL_COLOR_ATTACHMENT1 =
        CompatFramebuffer.GL_COLOR_ATTACHMENT0 + 1;
    private static final int GL_NONE = CompatFramebuffer.GL_NONE;

    private final GlEmulation emulation = GlEmulation.get();
    private final List<Integer> registered = new ArrayList<>();

    @BeforeAll
    static void activateNames() {
        GlTextureNames.activate();
    }

    @BeforeEach
    void setUp() {
        this.emulation.resetForTest();
    }

    @AfterEach
    void tearDown() {
        for (int name : this.registered) {
            GlTextureNames.unregister(name);
        }
        this.registered.clear();
        this.emulation.resetForTest();
    }

    @Test
    void depthOnlyFramebufferNeedsDrawBufferNone() {
        TestTexture depth = engineTexture(TextureFormat.DEPTH32);
        int framebuffer = GLShims.glGenFramebuffers();
        GLShims.glBindFramebuffer(GlEmulation.GL_FRAMEBUFFER, framebuffer);
        GLShims.glFramebufferTexture2D(
            GlEmulation.GL_FRAMEBUFFER,
            GlEmulation.GL_DEPTH_ATTACHMENT,
            GlEmulation.GL_TEXTURE_2D,
            depth.glId(),
            0);

        // GL's default draw buffer is GL_COLOR_ATTACHMENT0; with no color
        // attachment that produces GL_FRAMEBUFFER_INCOMPLETE_DRAW_BUFFER.
        assertEquals(
            GlEmulation.GL_FRAMEBUFFER_INCOMPLETE_DRAW_BUFFER,
            GLShims.glCheckFramebufferStatus(GlEmulation.GL_FRAMEBUFFER));

        GLShims.glDrawBuffer(GL_NONE);
        GLShims.glReadBuffer(GL_NONE);

        assertEquals(
            GlEmulation.GL_FRAMEBUFFER_COMPLETE,
            GLShims.glCheckFramebufferStatus(GlEmulation.GL_FRAMEBUFFER));
        CompatFramebuffer compat = this.emulation.framebuffer(framebuffer);
        assertEquals(GL_NONE, compat.drawBuffers[0]);
        assertEquals(0, compat.activeDrawBufferCount());
        assertEquals(GL_NONE, compat.readBuffer);
        assertTrue(compat.hasDepth());
    }

    @Test
    void drawBufferSetsSlotZeroAndClearsLaterSlots() {
        TestTexture color0 = engineTexture(TextureFormat.RGBA8);
        TestTexture color1 = engineTexture(TextureFormat.RGBA8);
        int framebuffer = GLShims.glGenFramebuffers();
        GLShims.glBindFramebuffer(GlEmulation.GL_FRAMEBUFFER, framebuffer);
        GLShims.glFramebufferTexture2D(
            GlEmulation.GL_FRAMEBUFFER,
            GlEmulation.GL_COLOR_ATTACHMENT0,
            GlEmulation.GL_TEXTURE_2D,
            color0.glId(),
            0);
        GLShims.glFramebufferTexture2D(
            GlEmulation.GL_FRAMEBUFFER,
            GL_COLOR_ATTACHMENT1,
            GlEmulation.GL_TEXTURE_2D,
            color1.glId(),
            0);
        GLShims.glDrawBuffers(new int[] {
            GlEmulation.GL_COLOR_ATTACHMENT0, GL_COLOR_ATTACHMENT1
        });

        CompatFramebuffer compat = this.emulation.framebuffer(framebuffer);
        assertEquals(2, compat.activeDrawBufferCount());

        GLShims.glDrawBuffer(GL_COLOR_ATTACHMENT1);
        assertEquals(GL_COLOR_ATTACHMENT1, compat.drawBuffers[0]);
        assertEquals(GL_NONE, compat.drawBuffers[1]);
        assertEquals(1, compat.activeDrawBufferCount());
        assertEquals(
            GlEmulation.GL_FRAMEBUFFER_COMPLETE,
            GLShims.glCheckFramebufferStatus(GlEmulation.GL_FRAMEBUFFER));

        // GL_NONE with attached color is still complete; the attachment just
        // is not a draw target.
        GLShims.glDrawBuffer(GL_NONE);
        assertEquals(GL_NONE, compat.drawBuffers[0]);
        assertEquals(0, compat.activeDrawBufferCount());
        assertEquals(
            GlEmulation.GL_FRAMEBUFFER_COMPLETE,
            GLShims.glCheckFramebufferStatus(GlEmulation.GL_FRAMEBUFFER));
    }

    @Test
    void invalidDrawBufferModeIsRejectedWithoutChangingState() {
        int framebuffer = GLShims.glGenFramebuffers();
        GLShims.glBindFramebuffer(GlEmulation.GL_FRAMEBUFFER, framebuffer);
        GLError.clear();

        GLShims.glDrawBuffer(0x1234);

        assertEquals(GLError.INVALID_ENUM, GLShims.glGetError());
        assertEquals(
            GlEmulation.GL_COLOR_ATTACHMENT0,
            this.emulation.framebuffer(framebuffer).drawBuffers[0]);
    }

    @Test
    void samplerArrayAndQueryOverloadsAreEmulated() {
        int[] samplers = new int[2];
        GLShims.glGenSamplers(samplers);
        assertTrue(GLShims.glIsSampler(samplers[0]));
        assertTrue(GLShims.glIsSampler(samplers[1]));

        GLShims.glSamplerParameteri(
            samplers[0], GlEmulation.GL_TEXTURE_WRAP_S, GlEmulation.GL_CLAMP_TO_EDGE);
        assertEquals(
            GlEmulation.GL_CLAMP_TO_EDGE,
            GLShims.glGetSamplerParameteri(samplers[0], GlEmulation.GL_TEXTURE_WRAP_S));
        int[] ints = new int[1];
        GLShims.glGetSamplerParameteriv(samplers[0], GlEmulation.GL_TEXTURE_WRAP_S, ints);
        assertEquals(GlEmulation.GL_CLAMP_TO_EDGE, ints[0]);

        GLShims.glSamplerParameterIiv(
            samplers[0], GlEmulation.GL_TEXTURE_WRAP_S, new int[] {GlEmulation.GL_NEAREST});
        assertEquals(
            GlEmulation.GL_NEAREST,
            GLShims.glGetSamplerParameterIi(samplers[0], GlEmulation.GL_TEXTURE_WRAP_S));

        GLShims.glDeleteSamplers(samplers);
        assertTrue(!GLShims.glIsSampler(samplers[0]));
        assertTrue(!GLShims.glIsSampler(samplers[1]));
    }

    private TestTexture engineTexture(TextureFormat format) {
        int name = GlTextureNames.allocate();
        TestTexture texture = new TestTexture(name, format);
        GlTextureNames.register(name, texture);
        this.registered.add(name);
        return texture;
    }

    private static final class TestTexture extends GlTexture {
        TestTexture(int name, TextureFormat format) {
            super(GpuTexture.USAGE_TEXTURE_BINDING | GpuTexture.USAGE_RENDER_ATTACHMENT,
                "depth-only-test", format, 16, 16, 1, 1, name);
        }

        @Override
        public void close() {
            this.closed = true;
        }
    }
}
