package com.xgdt.dx11.glcompat.backend;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.mojang.blaze3d.textures.TextureFormat;
import com.xgdt.dx11.dx11.GlTextureNames;
import com.xgdt.dx11.glcompat.shim.GLShims;
import com.xgdt.dx11.glcompat.state.GLError;
import java.nio.IntBuffer;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Renderbuffer and framebuffer object state: creation/deletion,
 * validation, metadata queries, attachment queries, named draw/read buffer
 * selection and framebuffer status.
 */
class GlRenderbufferFramebufferTest {
    private static final int GL_RENDERBUFFER = 0x8D41;
    private static final int GL_FRAMEBUFFER = 0x8D40;
    private static final int GL_READ_FRAMEBUFFER = 0x8CA8;
    private static final int GL_DRAW_FRAMEBUFFER = 0x8CA9;
    private static final int GL_NONE = 0;
    private static final int GL_COLOR_ATTACHMENT0 = 0x8CE0;
    private static final int GL_DEPTH_ATTACHMENT = 0x8D00;
    private static final int GL_STENCIL_ATTACHMENT = 0x8D20;
    private static final int GL_DEPTH_STENCIL_ATTACHMENT = 0x821A;
    private static final int GL_TEXTURE = 0x1702;
    private static final int GL_RENDERBUFFER_TYPE = 0x8D41;
    private static final int GL_RGBA = 0x1908;
    private static final int GL_RGBA8 = 0x8058;
    private static final int GL_DEPTH24_STENCIL8 = 0x88F0;

    private GlEmulation emulation;
    private final List<GlTestSupport.TestTexture> textures = new ArrayList<>();

    @BeforeAll
    static void activateNames() {
        GlTextureNames.activate();
    }

    @BeforeEach
    void setUp() {
        this.emulation = GlEmulation.get();
        this.emulation.resetForTest();
        GLError.clear();
    }

    @AfterEach
    void tearDown() {
        for (GlTestSupport.TestTexture texture : this.textures) {
            GlTestSupport.unregister(texture);
        }
        this.textures.clear();
        this.emulation.resetForTest();
        GLError.clear();
    }

    @Test
    void renderbufferCreationBindingAndDeletion() {
        int rb = GLShims.glGenRenderbuffers();
        assertTrue(rb > 0);
        assertTrue(GLShims.glIsRenderbuffer(rb));

        int[] array = new int[2];
        GLShims.glGenRenderbuffers(array);
        assertTrue(array[0] > 0 && array[1] > 0);
        assertTrue(GLShims.glIsRenderbuffer(array[0]));

        IntBuffer buffer = IntBuffer.allocate(2);
        GLShims.glCreateRenderbuffers(buffer);
        assertTrue(buffer.get(0) > 0 && buffer.get(1) > 0);
        int created = GLShims.glCreateRenderbuffers();
        assertTrue(GLShims.glIsRenderbuffer(created));

        GLShims.glBindRenderbuffer(GL_RENDERBUFFER, rb);
        assertEquals(rb, GLShims.glGetInteger(GlEmulation.GL_RENDERBUFFER_BINDING));
        GLShims.glBindRenderbuffer(0x1234, rb);
        assertEquals(GLError.INVALID_ENUM, GLError.pop());
        GLShims.glBindRenderbuffer(GL_RENDERBUFFER, 9999);
        assertEquals(GLError.INVALID_VALUE, GLError.pop());
        assertEquals(rb, GLShims.glGetInteger(GlEmulation.GL_RENDERBUFFER_BINDING));

        GLShims.glDeleteRenderbuffers(rb);
        assertFalse(GLShims.glIsRenderbuffer(rb));
        assertEquals(0, GLShims.glGetInteger(GlEmulation.GL_RENDERBUFFER_BINDING));
        GLShims.glDeleteRenderbuffers(new int[] {array[0]});
        assertFalse(GLShims.glIsRenderbuffer(array[0]));
        GLShims.glDeleteRenderbuffers(buffer);
        assertFalse(GLShims.glIsRenderbuffer(buffer.get(0)));
        GLShims.glDeleteRenderbuffers(9999);
        assertEquals(GLError.NO_ERROR, GLError.pop());
    }

    @Test
    void renderbufferStorageValidationAndMetadataQueries() {
        int rb = GLShims.glGenRenderbuffers();
        GLShims.glBindRenderbuffer(GL_RENDERBUFFER, rb);
        assertEquals(GL_RGBA, GLShims.glGetRenderbufferParameteri(GL_RENDERBUFFER, 0x8D44));
        assertEquals(0, GLShims.glGetRenderbufferParameteri(GL_RENDERBUFFER, 0x8D42));
        assertEquals(0, GLShims.glGetRenderbufferParameteri(GL_RENDERBUFFER, 0x8CAB));
        assertEquals(0, GLShims.glGetRenderbufferParameteri(GL_RENDERBUFFER, 0x8D54));
        assertEquals(0, GLShims.glGetRenderbufferParameteri(GL_RENDERBUFFER, 0x8D55));

        // Validation before the device check.
        GLShims.glRenderbufferStorage(0x1234, GL_RGBA8, 16, 16);
        assertEquals(GLError.INVALID_ENUM, GLError.pop());
        GLShims.glRenderbufferStorage(GL_RENDERBUFFER, GL_RGBA8, -1, 16);
        assertEquals(GLError.INVALID_VALUE, GLError.pop());
        GLShims.glRenderbufferStorage(GL_RENDERBUFFER, GL_RGBA8, 16, 16385);
        assertEquals(GLError.INVALID_VALUE, GLError.pop());
        GLShims.glRenderbufferStorage(GL_RENDERBUFFER, 0x1234, 16, 16);
        assertEquals(GLError.INVALID_ENUM, GLError.pop());
        GLShims.glRenderbufferStorage(GL_RENDERBUFFER, GL_RGBA8, 16, 16);
        assertEquals(GLError.NO_ERROR, GLError.pop(), "valid storage no-ops without a device");

        GLShims.glNamedRenderbufferStorage(9999, GL_RGBA8, 16, 16);
        assertEquals(GLError.INVALID_OPERATION, GLError.pop());
        GLShims.glGetNamedRenderbufferParameteri(9999, 0x8D42);
        assertEquals(GLError.INVALID_OPERATION, GLError.pop());

        // Seed defined metadata (the device-less allocation returned early).
        CompatRenderbuffer state = this.emulation.resolveRenderbuffer(rb);
        state.width = 64;
        state.height = 32;
        state.glInternalFormat = GL_RGBA8;
        state.defined = true;
        state.requestedSamples = 4;

        assertEquals(64, GLShims.glGetRenderbufferParameteri(GL_RENDERBUFFER, 0x8D42));
        assertEquals(32, GLShims.glGetRenderbufferParameteri(GL_RENDERBUFFER, 0x8D43));
        assertEquals(GL_RGBA8, GLShims.glGetRenderbufferParameteri(GL_RENDERBUFFER, 0x8D44));
        assertEquals(1, GLShims.glGetRenderbufferParameteri(GL_RENDERBUFFER, 0x8CAB),
            "single-sample backing reports one sample honestly");
        assertEquals(8, GLShims.glGetRenderbufferParameteri(GL_RENDERBUFFER, 0x8D50));
        assertEquals(8, GLShims.glGetRenderbufferParameteri(GL_RENDERBUFFER, 0x8D53));
        assertEquals(0, GLShims.glGetRenderbufferParameteri(GL_RENDERBUFFER, 0x8D54));
        assertEquals(64, GLShims.glGetNamedRenderbufferParameteri(rb, 0x8D42));

        IntBuffer out = IntBuffer.allocate(1);
        GLShims.glGetRenderbufferParameteriv(GL_RENDERBUFFER, 0x8D43, out);
        assertEquals(32, out.get(0));
        int[] array = new int[1];
        GLShims.glGetNamedRenderbufferParameteriv(rb, 0x8D44, array);
        assertEquals(GL_RGBA8, array[0]);

        GLShims.glGetRenderbufferParameteri(0x1234, 0x8D42);
        assertEquals(GLError.INVALID_ENUM, GLError.pop());
        GLShims.glGetRenderbufferParameteri(GL_RENDERBUFFER, 0x1234);
        assertEquals(GLError.INVALID_ENUM, GLError.pop());
        GLShims.glGetNamedRenderbufferParameteri(rb, 0x1234);
        assertEquals(GLError.INVALID_ENUM, GLError.pop());

        // Undefined but named renderbuffer reports GL_RGBA and zero samples.
        int empty = GLShims.glGenRenderbuffers();
        GLShims.glBindRenderbuffer(GL_RENDERBUFFER, empty);
        assertEquals(GL_RGBA, GLShims.glGetRenderbufferParameteri(GL_RENDERBUFFER, 0x8D44));
        assertEquals(0, GLShims.glGetRenderbufferParameteri(GL_RENDERBUFFER, 0x8CAB));
        GLShims.glBindRenderbuffer(GL_RENDERBUFFER, 0);
        GLShims.glGetRenderbufferParameteri(GL_RENDERBUFFER, 0x8D42);
        assertEquals(GLError.INVALID_OPERATION, GLError.pop());
    }

    @Test
    void renderbufferAttachmentQueriesAndDeletionDetaches() {
        int fbo = GLShims.glCreateFramebuffers();
        assertTrue(this.emulation.isFramebuffer(fbo));
        int[] fbos = new int[2];
        GLShims.glCreateFramebuffers(fbos);
        assertTrue(this.emulation.isFramebuffer(fbos[0]));
        GLShims.glDeleteFramebuffers(fbos);
        assertFalse(this.emulation.isFramebuffer(fbos[0]));
        assertFalse(this.emulation.isFramebuffer(fbos[1]));

        int rb = GLShims.glGenRenderbuffers();
        CompatRenderbuffer state = this.emulation.resolveRenderbuffer(rb);
        state.width = 64;
        state.height = 32;
        state.glInternalFormat = GL_RGBA8;
        state.defined = true;
        state.backing = backing(TextureFormat.RGBA8, 64, 32, GL_RGBA8,
            GLFormatMap.NATIVE_RGBA8);
        state.backing.nativeFormat = GLFormatMap.NATIVE_RGBA8;
        state.backing.format = TextureFormat.RGBA8;

        GLShims.glNamedFramebufferRenderbuffer(
            fbo, GL_COLOR_ATTACHMENT0, GL_RENDERBUFFER, rb);
        CompatFramebuffer framebuffer = this.emulation.framebuffer(fbo);
        assertNotNull(framebuffer.colors[0]);
        assertEquals(rb, framebuffer.colorRenderbuffers[0]);
        assertEquals(64, framebuffer.width);

        assertEquals(GL_RENDERBUFFER_TYPE,
            GLShims.glGetNamedFramebufferAttachmentParameteri(
                fbo, GL_COLOR_ATTACHMENT0, 0x8CD0));
        assertEquals(rb, GLShims.glGetNamedFramebufferAttachmentParameteri(
            fbo, GL_COLOR_ATTACHMENT0, 0x8CD1));
        assertEquals(8, GLShims.glGetNamedFramebufferAttachmentParameteri(
            fbo, GL_COLOR_ATTACHMENT0, 0x8212));
        assertEquals(8, GLShims.glGetNamedFramebufferAttachmentParameteri(
            fbo, GL_COLOR_ATTACHMENT0, 0x8215));
        assertEquals(1, GLShims.glGetNamedFramebufferAttachmentParameteri(
            fbo, GL_COLOR_ATTACHMENT0, 0x8CD9));
        assertEquals(0x2601, GLShims.glGetNamedFramebufferAttachmentParameteri(
            fbo, GL_COLOR_ATTACHMENT0, 0x8210));  // LINEAR
        assertEquals(0x1401, GLShims.glGetNamedFramebufferAttachmentParameteri(
            fbo, GL_COLOR_ATTACHMENT0, 0x8211));  // component type

        // Empty attachment: OBJECT_TYPE is GL_NONE, other queries error.
        assertEquals(GL_NONE, GLShims.glGetNamedFramebufferAttachmentParameteri(
            fbo, GL_COLOR_ATTACHMENT0 + 1, 0x8CD0));
        GLShims.glGetNamedFramebufferAttachmentParameteri(
            fbo, GL_COLOR_ATTACHMENT0 + 1, 0x8CD1);
        assertEquals(GLError.INVALID_OPERATION, GLError.pop());

        GLShims.glGetNamedFramebufferAttachmentParameteri(fbo, 0x1234, 0x8CD0);
        assertEquals(GLError.INVALID_ENUM, GLError.pop());
        GLShims.glGetNamedFramebufferAttachmentParameteri(
            fbo, GL_COLOR_ATTACHMENT0, 0x1234);
        assertEquals(GLError.INVALID_ENUM, GLError.pop());
        GLShims.glGetNamedFramebufferAttachmentParameteri(9999, GL_COLOR_ATTACHMENT0, 0x8CD0);
        assertEquals(GLError.INVALID_OPERATION, GLError.pop());
        assertEquals(0, GLShims.glGetFramebufferAttachmentParameteri(
            GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, 0x8CD0), "framebuffer 0 has no attachments");

        // Deleting the renderbuffer detaches it everywhere.
        GLShims.glDeleteRenderbuffers(rb);
        assertNull(framebuffer.colors[0]);
        assertEquals(GL_NONE, framebuffer.colorAttachmentTypes[0]);
        assertEquals(0, framebuffer.colorRenderbuffers[0]);

        GLShims.glDeleteFramebuffers(fbo);
        assertFalse(this.emulation.isFramebuffer(fbo));
    }

    @Test
    void engineTextureAttachmentsQueryTheirMetadata() {
        GlTestSupport.TestTexture color =
            GlTestSupport.engineTexture(TextureFormat.RGBA8, 32, 16, 1, 1);
        this.textures.add(color);
        CompatTexture alias = this.emulation.texture(color.glId());
        int fbo = GLShims.glGenFramebuffers();
        GLShims.glNamedFramebufferTexture(fbo, GL_COLOR_ATTACHMENT0, color.glId(), 0);

        assertEquals(GL_TEXTURE, GLShims.glGetNamedFramebufferAttachmentParameteri(
            fbo, GL_COLOR_ATTACHMENT0, 0x8CD0));
        assertEquals(color.glId(), GLShims.glGetNamedFramebufferAttachmentParameteri(
            fbo, GL_COLOR_ATTACHMENT0, 0x8CD1));
        assertEquals(0, GLShims.glGetNamedFramebufferAttachmentParameteri(
            fbo, GL_COLOR_ATTACHMENT0, 0x8CD2));
        assertEquals(8, GLShims.glGetNamedFramebufferAttachmentParameteri(
            fbo, GL_COLOR_ATTACHMENT0, 0x8212));

        // Unknown framebuffer raises; framebuffer 0 is ignored.
        GLShims.glNamedFramebufferTexture(9999, GL_COLOR_ATTACHMENT0, color.glId(), 0);
        assertEquals(GLError.INVALID_OPERATION, GLError.pop());
        GLShims.glNamedFramebufferTexture(0, GL_COLOR_ATTACHMENT0, color.glId(), 0);
        assertEquals(GLError.NO_ERROR, GLError.pop());
        assertEquals(GL_NONE, GLShims.glGetNamedFramebufferAttachmentParameteri(
            0, GL_COLOR_ATTACHMENT0, 0x8CD0));

        // Stencil attachment requires a stencil-capable texture.
        GLShims.glNamedFramebufferTexture(fbo, GL_STENCIL_ATTACHMENT, color.glId(), 0);
        assertEquals(GLError.INVALID_OPERATION, GLError.pop());
        assertNull(this.emulation.framebuffer(fbo).depth);

        GLShims.glNamedFramebufferTexture(fbo, GL_COLOR_ATTACHMENT0, 0, 0);
        assertEquals(GL_NONE, GLShims.glGetNamedFramebufferAttachmentParameteri(
            fbo, GL_COLOR_ATTACHMENT0, 0x8CD0));
        assertEquals(0, this.emulation.framebuffer(fbo).width);
        assertFalse(alias.engineOwned && alias.texture == null);
    }

    @Test
    void namedDrawAndReadBuffersValidateAtomically() {
        int fbo = GLShims.glGenFramebuffers();
        GLShims.glNamedFramebufferDrawBuffers(
            fbo, new int[] {GL_COLOR_ATTACHMENT0 + 1, GL_NONE, GL_COLOR_ATTACHMENT0 + 2});
        CompatFramebuffer framebuffer = this.emulation.framebuffer(fbo);
        assertEquals(GL_COLOR_ATTACHMENT0 + 1, framebuffer.drawBuffers[0]);
        assertEquals(GL_NONE, framebuffer.drawBuffers[1]);
        assertEquals(GL_COLOR_ATTACHMENT0 + 2, framebuffer.drawBuffers[2]);

        // Invalid slot in the middle must leave the previous state intact.
        GLShims.glNamedFramebufferDrawBuffers(
            fbo, new int[] {GL_COLOR_ATTACHMENT0, 0x1234, GL_NONE});
        assertEquals(GLError.INVALID_ENUM, GLError.pop());
        assertEquals(GL_COLOR_ATTACHMENT0 + 1, framebuffer.drawBuffers[0]);
        assertEquals(GL_NONE, framebuffer.drawBuffers[1]);
        assertEquals(GL_COLOR_ATTACHMENT0 + 2, framebuffer.drawBuffers[2]);

        GLShims.glNamedFramebufferDrawBuffer(fbo, GL_COLOR_ATTACHMENT0 + 3);
        assertEquals(GL_COLOR_ATTACHMENT0 + 3, framebuffer.drawBuffers[0]);
        assertEquals(GL_NONE, framebuffer.drawBuffers[1],
            "single draw buffer clears all later slots");
        assertEquals(GL_NONE, framebuffer.drawBuffers[2]);

        GLShims.glNamedFramebufferDrawBuffer(fbo, 0x1234);
        assertEquals(GLError.INVALID_ENUM, GLError.pop());
        GLShims.glNamedFramebufferReadBuffer(fbo, GL_COLOR_ATTACHMENT0 + 2);
        assertEquals(GL_COLOR_ATTACHMENT0 + 2, framebuffer.readBuffer);
        GLShims.glNamedFramebufferReadBuffer(fbo, 0x1234);
        assertEquals(GLError.INVALID_ENUM, GLError.pop());
        assertEquals(GL_COLOR_ATTACHMENT0 + 2, framebuffer.readBuffer);

        GLShims.glNamedFramebufferDrawBuffer(0, GL_NONE);
        assertEquals(GLError.INVALID_OPERATION, GLError.pop());
        GLShims.glNamedFramebufferDrawBuffers(0, new int[] {GL_NONE});
        assertEquals(GLError.INVALID_OPERATION, GLError.pop());
        GLShims.glNamedFramebufferReadBuffer(0, GL_NONE);
        assertEquals(GLError.INVALID_OPERATION, GLError.pop());

        GLShims.glNamedFramebufferDrawBuffer(9999, GL_NONE);
        assertEquals(GLError.INVALID_VALUE, GLError.pop());
        GLShims.glNamedFramebufferDrawBuffers(9999, new int[] {GL_NONE});
        assertEquals(GLError.INVALID_VALUE, GLError.pop());
        GLShims.glNamedFramebufferReadBuffer(9999, GL_NONE);
        assertEquals(GLError.INVALID_VALUE, GLError.pop());

        // Classic drawBuffers is also atomic.
        this.emulation.drawFboId = fbo;
        GLShims.glDrawBuffers(new int[] {GL_COLOR_ATTACHMENT0, 0x1234});
        assertEquals(GLError.INVALID_ENUM, GLError.pop());
        assertEquals(GL_COLOR_ATTACHMENT0 + 3, framebuffer.drawBuffers[0]);
    }

    @Test
    void renderbufferAttachValidationAndNamedBlit() {
        int fbo = GLShims.glGenFramebuffers();
        int rb = GLShims.glGenRenderbuffers();
        GLShims.glNamedFramebufferRenderbuffer(fbo, GL_COLOR_ATTACHMENT0, 0x1234, rb);
        assertEquals(GLError.INVALID_ENUM, GLError.pop());
        GLShims.glNamedFramebufferRenderbuffer(fbo, GL_COLOR_ATTACHMENT0, GL_RENDERBUFFER, 9999);
        assertEquals(GLError.INVALID_OPERATION, GLError.pop());
        GLShims.glNamedFramebufferRenderbuffer(9999, GL_COLOR_ATTACHMENT0, GL_RENDERBUFFER, rb);
        assertEquals(GLError.INVALID_OPERATION, GLError.pop());
        GLShims.glNamedFramebufferRenderbuffer(0, GL_COLOR_ATTACHMENT0, GL_RENDERBUFFER, rb);
        assertEquals(GLError.NO_ERROR, GLError.pop());

        // Classic entry point routes READ/DRAW framebuffer bindings.
        int readFbo = GLShims.glGenFramebuffers();
        int drawFbo = GLShims.glGenFramebuffers();
        this.emulation.readFboId = readFbo;
        this.emulation.drawFboId = drawFbo;
        CompatRenderbuffer state = this.emulation.resolveRenderbuffer(rb);
        state.width = 8;
        state.height = 8;
        state.glInternalFormat = GL_DEPTH24_STENCIL8;
        state.defined = true;
        state.backing = backing(TextureFormat.DEPTH32, 8, 8, GL_DEPTH24_STENCIL8,
            GLFormatMap.NATIVE_DEPTH24S8);
        GLShims.glFramebufferRenderbuffer(
            GL_READ_FRAMEBUFFER, GL_DEPTH_STENCIL_ATTACHMENT, GL_RENDERBUFFER, rb);
        assertNotNull(this.emulation.framebuffer(readFbo).depth);
        assertNull(this.emulation.framebuffer(drawFbo).depth);
        assertEquals(GL_RENDERBUFFER_TYPE, GLShims.glGetNamedFramebufferAttachmentParameteri(
            readFbo, GL_DEPTH_ATTACHMENT, 0x8CD0));
        assertEquals(24, GLShims.glGetNamedFramebufferAttachmentParameteri(
            readFbo, GL_DEPTH_ATTACHMENT, 0x8216));
        assertEquals(8, GLShims.glGetNamedFramebufferAttachmentParameteri(
            readFbo, GL_DEPTH_ATTACHMENT, 0x8217));

        GLShims.glFramebufferRenderbuffer(
            GL_DRAW_FRAMEBUFFER, GL_DEPTH_ATTACHMENT, GL_RENDERBUFFER, rb);
        assertNotNull(this.emulation.framebuffer(drawFbo).depth);

        // Named blit swaps framebuffers temporarily and restores bindings.
        int previousRead = this.emulation.readFboId;
        int previousDraw = this.emulation.drawFboId;
        GLShims.glBlitNamedFramebuffer(
            readFbo, drawFbo, 0, 0, 8, 8, 0, 0, 8, 8,
            GlEmulation.GL_COLOR_BUFFER_BIT | GlEmulation.GL_DEPTH_BUFFER_BIT,
            GlEmulation.GL_LINEAR);
        assertEquals(GLError.NO_ERROR, GLError.pop());
        assertEquals(previousRead, this.emulation.readFboId);
        assertEquals(previousDraw, this.emulation.drawFboId);
    }

    @Test
    void framebufferStatusCoversMissingIncompleteAndCompleteCases() {
        int fbo = GLShims.glGenFramebuffers();
        assertEquals(GlEmulation.GL_FRAMEBUFFER_COMPLETE,
            GLShims.glCheckNamedFramebufferStatus(0, GL_FRAMEBUFFER));
        assertEquals(GlEmulation.GL_FRAMEBUFFER_COMPLETE,
            GLShims.glCheckNamedFramebufferStatus(9999, GL_FRAMEBUFFER));
        assertEquals(GlEmulation.GL_FRAMEBUFFER_INCOMPLETE_MISSING_ATTACHMENT,
            GLShims.glCheckNamedFramebufferStatus(fbo, GL_FRAMEBUFFER));

        GLShims.glCheckNamedFramebufferStatus(fbo, 0x1234);
        assertEquals(GLError.INVALID_ENUM, GLError.pop());

        GlTestSupport.TestTexture color =
            GlTestSupport.engineTexture(TextureFormat.RGBA8, 16, 16, 1, 1);
        this.textures.add(color);
        GLShims.glNamedFramebufferTexture(fbo, GL_COLOR_ATTACHMENT0, color.glId(), 0);
        assertEquals(GlEmulation.GL_FRAMEBUFFER_COMPLETE,
            GLShims.glCheckNamedFramebufferStatus(fbo, GL_FRAMEBUFFER));

        // Draw buffer selecting a missing attachment.
        GLShims.glNamedFramebufferDrawBuffers(fbo, new int[] {GL_COLOR_ATTACHMENT0 + 1});
        assertEquals(GlEmulation.GL_FRAMEBUFFER_INCOMPLETE_DRAW_BUFFER,
            GLShims.glCheckNamedFramebufferStatus(fbo, GL_FRAMEBUFFER));
        GLShims.glNamedFramebufferDrawBuffers(fbo, new int[] {GL_COLOR_ATTACHMENT0});
        assertEquals(GlEmulation.GL_FRAMEBUFFER_COMPLETE,
            GLShims.glCheckNamedFramebufferStatus(fbo, GL_FRAMEBUFFER));

        // Read buffer selecting a missing attachment.
        GLShims.glNamedFramebufferReadBuffer(fbo, GL_COLOR_ATTACHMENT0 + 1);
        assertEquals(GlEmulation.GL_FRAMEBUFFER_INCOMPLETE_READ_BUFFER,
            GLShims.glCheckNamedFramebufferStatus(fbo, GL_FRAMEBUFFER));
        GLShims.glNamedFramebufferReadBuffer(fbo, GL_NONE);
        assertEquals(GlEmulation.GL_FRAMEBUFFER_COMPLETE,
            GLShims.glCheckNamedFramebufferStatus(fbo, GL_FRAMEBUFFER));

        // Closed/incomplete attachment.
        color.close();
        GLShims.glNamedFramebufferReadBuffer(fbo, GL_COLOR_ATTACHMENT0);
        assertEquals(GlEmulation.GL_FRAMEBUFFER_INCOMPLETE_ATTACHMENT,
            GLShims.glCheckNamedFramebufferStatus(fbo, GL_FRAMEBUFFER));

        // Classic status uses the bound framebuffer.
        this.emulation.drawFboId = fbo;
        assertEquals(GlEmulation.GL_FRAMEBUFFER_INCOMPLETE_ATTACHMENT,
            GLShims.glCheckFramebufferStatus(GL_FRAMEBUFFER));
        this.emulation.readFboId = fbo;
        assertEquals(GlEmulation.GL_FRAMEBUFFER_INCOMPLETE_ATTACHMENT,
            GLShims.glCheckFramebufferStatus(GL_READ_FRAMEBUFFER));
    }

    private static CompatTexture backing(
        TextureFormat format, int width, int height, int glInternalFormat, int nativeFormat) {
        GlTestSupport.TestTexture storage =
            new GlTestSupport.TestTexture(0, format, width, height, 1, 1);
        CompatTexture backing = new CompatTexture(-1);
        backing.texture = storage;
        backing.format = format;
        backing.glInternalFormat = glInternalFormat;
        backing.nativeFormat = nativeFormat;
        backing.deviceBytesPerPixel = GLFormatMap.deviceBytesPerPixel(format);
        backing.width = width;
        backing.height = height;
        backing.mipLevels = 1;
        backing.defined = true;
        backing.markLevelDefined(0);
        return backing;
    }
}
