package com.xgdt.dx11.glcompat.backend;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.mojang.blaze3d.opengl.GlTexture;
import com.mojang.blaze3d.textures.GpuTexture;
import com.mojang.blaze3d.textures.TextureFormat;
import com.xgdt.dx11.dx11.GlTextureNames;
import com.xgdt.dx11.glcompat.shim.GLShims;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Engine textures (render-target attachments, atlases) must be usable from GL
 * code through their synthetic names without the compatibility layer ever
 * owning or destroying them.
 */
class EngineTextureAliasTest {
    private final GlEmulation emulation = GlEmulation.get();
    private final List<Integer> registered = new ArrayList<>();

    @BeforeAll
    static void activateNames() {
        GlTextureNames.activate();
    }

    @BeforeEach
    void setUp() {
        emulation.resetForTest();
    }

    @AfterEach
    void tearDown() {
        for (int name : this.registered) {
            GlTextureNames.unregister(name);
        }
        this.registered.clear();
        emulation.resetForTest();
    }

    @Test
    void engineNameResolvesToNonOwningAlias() {
        TestTexture texture = engineTexture(TextureFormat.RGBA8);

        CompatTexture alias = emulation.texture(texture.glId());

        assertNotNull(alias);
        assertTrue(alias.engineOwned, "engine textures are borrowed, not owned");
        assertTrue(alias.defined);
        assertTrue(alias.hasColor());
        assertFalse(alias.hasDepth());
        assertEquals(texture.getWidth(0), alias.width);
        assertEquals(texture.getHeight(0), alias.height);
        assertSame(alias, emulation.texture(texture.glId()), "alias is cached per name");

        alias.release();
        assertFalse(texture.isClosed(), "releasing the alias must not close the engine texture");
        assertNotNull(emulation.texture(texture.glId()), "a released alias re-resolves");
    }

    @Test
    void deletingAnEngineNameLeavesTheEngineTextureAlive() {
        TestTexture texture = engineTexture(TextureFormat.RGBA8);
        assertNotNull(emulation.texture(texture.glId()));

        emulation.deleteTexture(texture.glId());

        assertFalse(texture.isClosed());
        assertTrue(GlTextureNames.contains(texture.glId()), "the engine keeps its name");
        assertNotNull(emulation.texture(texture.glId()), "the alias is recreated on demand");
    }

    @Test
    void closingTheEngineTextureInvalidatesNameAndAlias() {
        TestTexture texture = engineTexture(TextureFormat.RGBA8);
        CompatTexture alias = emulation.texture(texture.glId());

        texture.close();

        assertFalse(alias.hasColor(), "closed engine textures stop being usable attachments");
        assertFalse(emulation.isTexture(texture.glId()));
        assertNull(emulation.resolveTexture(texture.glId()));
    }

    @Test
    void directStateAccessAttachesEngineTextures() {
        TestTexture color = engineTexture(TextureFormat.RGBA8);
        TestTexture depth = engineTexture(TextureFormat.DEPTH32);
        int framebufferId = emulation.genFramebuffer();

        emulation.bindFramebufferTextures(
            framebufferId, color.glId(), depth.glId(), 0, 0);

        CompatFramebuffer framebuffer = emulation.framebuffer(framebufferId);
        assertNotNull(framebuffer.colors[0]);
        assertNotNull(framebuffer.depth);
        assertTrue(framebuffer.hasColor());
        assertTrue(framebuffer.hasDepth());
        assertEquals(color.getWidth(0), framebuffer.width);

        depth.close();
        assertFalse(framebuffer.hasDepth());
        emulation.resolveTexture(depth.glId());
        assertNull(framebuffer.depth, "closing the engine texture detaches it");
        assertTrue(framebuffer.hasColor());
    }

    @Test
    void drawBuffersSelectAttachmentsIndependentlyOfSlots() {
        TestTexture color0 = engineTexture(TextureFormat.RGBA8);
        TestTexture color1 = engineTexture(TextureFormat.RGBA8);
        TestTexture color2 = engineTexture(TextureFormat.RGBA8);
        int framebufferId = emulation.genFramebuffer();
        emulation.bindFramebufferTextures(
            framebufferId, color0.glId(), 0, 0, 0);
        emulation.drawFboId = framebufferId;
        emulation.readFboId = framebufferId;

        emulation.framebufferTexture2D(
            GlEmulation.GL_FRAMEBUFFER, GlEmulation.GL_COLOR_ATTACHMENT0 + 1,
            color1.glId(), 0);
        emulation.framebufferTexture2D(
            GlEmulation.GL_FRAMEBUFFER, GlEmulation.GL_COLOR_ATTACHMENT0 + 2,
            color2.glId(), 0);

        // Slot 0 writes attachment 2, slot 1 writes attachment 0, slot 2 is a
        // gap. The D3D11 RTV array must preserve that order and the hole.
        emulation.drawBuffers(new int[] {
            GlEmulation.GL_COLOR_ATTACHMENT0 + 2,
            GlEmulation.GL_COLOR_ATTACHMENT0,
            GlEmulation.GL_NONE
        });

        CompatFramebuffer framebuffer = emulation.framebuffer(framebufferId);
        assertEquals(2, framebuffer.drawBufferAttachment(0));
        assertEquals(0, framebuffer.drawBufferAttachment(1));
        assertEquals(-1, framebuffer.drawBufferAttachment(2));
        assertEquals(2, framebuffer.activeDrawBufferCount(),
            "trailing GL_NONE must not add an RTV slot");
        assertEquals(GlEmulation.GL_FRAMEBUFFER_COMPLETE,
            GlEmulation.get().checkFramebufferStatus(GlEmulation.GL_FRAMEBUFFER));

        emulation.readBuffer(GlEmulation.GL_COLOR_ATTACHMENT0 + 2);
        assertEquals(2, framebuffer.readAttachment());
    }

    @Test
    void incompleteDrawAndReadBuffersAreReported() {
        TestTexture color0 = engineTexture(TextureFormat.RGBA8);
        int framebufferId = emulation.genFramebuffer();
        emulation.bindFramebufferTextures(
            framebufferId, color0.glId(), 0, 0, 0);
        emulation.drawFboId = framebufferId;
        emulation.readFboId = framebufferId;

        emulation.drawBuffers(new int[] {GlEmulation.GL_COLOR_ATTACHMENT0 + 1});
        assertEquals(GlEmulation.GL_FRAMEBUFFER_INCOMPLETE_DRAW_BUFFER,
            emulation.checkFramebufferStatus(GlEmulation.GL_FRAMEBUFFER));

        emulation.drawBuffers(new int[] {GlEmulation.GL_COLOR_ATTACHMENT0});
        emulation.readBuffer(GlEmulation.GL_COLOR_ATTACHMENT0 + 1);
        assertEquals(GlEmulation.GL_FRAMEBUFFER_INCOMPLETE_READ_BUFFER,
            emulation.checkFramebufferStatus(GlEmulation.GL_FRAMEBUFFER));
    }

    @Test
    void drawBufferLimitsMatchTheDevice() {
        assertEquals(CompatFramebuffer.MAX_COLOR_ATTACHMENTS,
            emulation.getInteger(GlEmulation.GL_MAX_DRAW_BUFFERS));
        assertEquals(CompatFramebuffer.MAX_COLOR_ATTACHMENTS,
            emulation.getInteger(GlEmulation.GL_MAX_COLOR_ATTACHMENTS));
    }

    @Test
    void glBindAndParametersReachTheEngineAlias() {
        TestTexture texture = engineTexture(TextureFormat.RGBA8);

        GLShims.glActiveTexture(0x84C0);  // GL_TEXTURE0
        GLShims.glBindTexture(GlEmulation.GL_TEXTURE_2D, texture.glId());

        assertTrue(GLShims.glIsTexture(texture.glId()));
        GLShims.glTexParameteri(
            GlEmulation.GL_TEXTURE_2D, GlEmulation.GL_TEXTURE_MIN_FILTER, GlEmulation.GL_LINEAR);
        assertEquals(GlEmulation.GL_LINEAR, emulation.texture(texture.glId()).minFilter);

        GLShims.glBindTexture(GlEmulation.GL_TEXTURE_2D, 0);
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
                "engine-test", format, 16, 16, 1, 1, name);
        }

        @Override
        public void close() {
            this.closed = true;
        }
    }
}
