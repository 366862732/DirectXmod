package com.mojang.blaze3d.opengl;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.mojang.blaze3d.textures.GpuTexture;
import com.mojang.blaze3d.textures.TextureFormat;
import com.xgdt.dx11.dx11.GlTextureNames;
import com.xgdt.dx11.glcompat.backend.CompatFramebuffer;
import com.xgdt.dx11.glcompat.backend.CompatTexture;
import com.xgdt.dx11.glcompat.backend.GlEmulation;
import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.objectweb.asm.Type;

/**
 * {@code GlDevice.directStateAccess()} bridge: engine textures are attached to
 * compatibility framebuffers by their synthetic names, and direct blits do not
 * disturb the currently bound framebuffers.
 */
class GlCompatDirectStateAccessTest {
    private final List<Integer> registered = new ArrayList<>();

    @BeforeAll
    static void activateNames() {
        GlTextureNames.activate();
    }

    @AfterEach
    void tearDown() {
        for (int name : this.registered) {
            GlTextureNames.unregister(name);
        }
        this.registered.clear();
    }

    @Test
    void createAndAttachFrameBufferUsesTheCompatRegistry() {
        TestTexture color = engineTexture(TextureFormat.RGBA8);
        TestTexture depth = engineTexture(TextureFormat.DEPTH32);

        int framebufferId = GlCompatDirectStateAccess.INSTANCE.createFrameBufferObject();
        assertTrue(framebufferId > 0);

        GlCompatDirectStateAccess.INSTANCE.bindFrameBufferTextures(
            framebufferId, color.glId(), depth.glId(), 0, 0);

        CompatFramebuffer framebuffer = GlEmulation.get().framebuffer(framebufferId);
        assertNotNull(framebuffer.colors[0]);
        assertNotNull(framebuffer.depth);
        assertEquals(color.glId(), framebuffer.colors[0].id);
        assertEquals(depth.glId(), framebuffer.depth.id);
        assertTrue(framebuffer.hasColor());
        assertTrue(framebuffer.hasDepth());
        assertEquals(color.getWidth(0), framebuffer.width);
        assertEquals(color.getHeight(0), framebuffer.height);

        CompatTexture alias = GlEmulation.get().texture(color.glId());
        assertTrue(alias.engineOwned);
    }

    @Test
    void everyDirectStateAccessOverrideIsPublic() throws Exception {
        for (Method contract : DirectStateAccess.class.getDeclaredMethods()) {
            if (Modifier.isStatic(contract.getModifiers())
                || !Modifier.isAbstract(contract.getModifiers())) {
                continue;
            }
            Method implementation = GlCompatDirectStateAccess.class.getDeclaredMethod(
                contract.getName(), contract.getParameterTypes());
            assertTrue(Modifier.isPublic(implementation.getModifiers()),
                contract.getName() + " must be public: Fabric's runtime mappings put the "
                    + "superclass in net.minecraft, where package-private methods cannot be "
                    + "overridden from the compat package");
        }
    }

    @Test
    void accessWidenerCoversEveryDirectStateAccessMethod() throws Exception {
        Set<String> accessibleDescriptors = new HashSet<>();
        try (InputStream in = GlCompatDirectStateAccessTest.class
            .getResourceAsStream("/glcompat.accesswidener")) {
            assertNotNull(in, "glcompat.accesswidener must be packaged with the mod");
            BufferedReader reader = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8));
            String line;
            while ((line = reader.readLine()) != null) {
                String trimmed = line.trim();
                if (!trimmed.startsWith("accessible method ")) {
                    continue;
                }
                String[] tokens = trimmed.split("\\s+");
                accessibleDescriptors.add(tokens[tokens.length - 1]);
            }
        }

        for (Method contract : DirectStateAccess.class.getDeclaredMethods()) {
            if (Modifier.isStatic(contract.getModifiers())
                || !Modifier.isAbstract(contract.getModifiers())) {
                continue;
            }
            String descriptor = Type.getMethodDescriptor(contract);
            assertTrue(accessibleDescriptors.contains(descriptor),
                "the access widener must widen " + contract.getName() + descriptor
                    + "; otherwise the public compat method is not an override under "
                    + "runtime mappings");
        }
    }

    @Test
    void glTextureViewGetFboUsesTheSameCompatBridge() {
        TestTexture color = engineTexture(TextureFormat.RGBA8);
        TestTexture depth = engineTexture(TextureFormat.DEPTH32);
        TestView view = new TestView(color);

        int framebufferId = view.getFbo(GlCompatDirectStateAccess.INSTANCE, depth);

        CompatFramebuffer framebuffer = GlEmulation.get().framebuffer(framebufferId);
        assertNotNull(framebuffer.colors[0]);
        assertNotNull(framebuffer.depth);
        assertEquals(color.glId(), framebuffer.colors[0].id);
        assertEquals(depth.glId(), framebuffer.depth.id);
        assertEquals(framebufferId, view.getFbo(GlCompatDirectStateAccess.INSTANCE, depth),
            "the view caches its FBO per depth texture");
    }

    @Test
    void directBlitRestoresTheBoundFramebuffers() {
        GlEmulation emulation = GlEmulation.get();
        int previousDraw = emulation.drawFboId;
        int previousRead = emulation.readFboId;

        GlCompatDirectStateAccess.INSTANCE.blitFrameBuffers(
            0, 0, 0, 0, 16, 16, 0, 0, 16, 16, GlEmulation.GL_COLOR_BUFFER_BIT, GlEmulation.GL_LINEAR);

        assertEquals(previousDraw, emulation.drawFboId);
        assertEquals(previousRead, emulation.readFboId);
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
                "dsa-test", format, 16, 16, 1, 1, name);
        }

        @Override
        public void close() {
            this.closed = true;
        }
    }

    private static final class TestView extends GlTextureView {
        TestView(GlTexture texture) {
            super(texture, 0, 1);
        }

        @Override
        public void close() {
        }
    }
}
