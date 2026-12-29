package com.xgdt.dx11.glcompat.backend;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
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
import com.xgdt.dx11.dx11.NativeFormatInfo;
import com.xgdt.dx11.glcompat.shim.GLShims;
import com.xgdt.dx11.glcompat.state.GLError;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.IntBuffer;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Stencil-capable depth storage, GL stencil state, texture swizzles and
 * D24S8 packed conversion used by portal rendering passes.
 */
class GlStencilSwizzleTest {
    private static final int GL_TEXTURE_2D = 0x0DE1;
    private static final int GL_RED = 0x1903;
    private static final int GL_GREEN = 0x1904;
    private static final int GL_BLUE = 0x1905;
    private static final int GL_ALPHA = 0x1906;
    private static final int GL_TEXTURE_SWIZZLE_R = 0x8E42;
    private static final int GL_TEXTURE_SWIZZLE_G = 0x8E43;
    private static final int GL_TEXTURE_SWIZZLE_B = 0x8E44;
    private static final int GL_TEXTURE_SWIZZLE_A = 0x8E45;
    private static final int GL_TEXTURE_SWIZZLE_RGBA = 0x8E46;
    private static final int GL_STENCIL_TEST = 0x0B90;
    private static final int GL_STENCIL_CLEAR_VALUE = 0x0B91;
    private static final int GL_STENCIL_FUNC = 0x0B92;
    private static final int GL_STENCIL_VALUE_MASK = 0x0B93;
    private static final int GL_STENCIL_FAIL = 0x0B94;
    private static final int GL_STENCIL_PASS_DEPTH_FAIL = 0x0B95;
    private static final int GL_STENCIL_PASS_DEPTH_PASS = 0x0B96;
    private static final int GL_STENCIL_REF = 0x0B97;
    private static final int GL_STENCIL_WRITEMASK = 0x0B98;
    private static final int GL_BACK = 0x0405;
    private static final int GL_FRONT_AND_BACK = 0x0408;
    private static final int GL_KEEP = 0x1E00;
    private static final int GL_REPLACE = 0x1E01;
    private static final int GL_INVERT = 0x150A;
    private static final int GL_EQUAL = 0x0202;
    private static final int GL_ALWAYS = 0x0207;

    private final GlEmulation emulation = GlEmulation.get();
    private final List<Integer> registeredNames = new ArrayList<>();

    @BeforeAll
    static void activateEngineNames() {
        GlTextureNames.activate();
    }

    @BeforeEach
    void setUp() {
        GLError.clear();
        this.emulation.resetForTest();
    }

    @AfterEach
    void tearDown() {
        for (int name : this.registeredNames) {
            GlTextureNames.unregister(name);
        }
        this.registeredNames.clear();
        GLError.clear();
        this.emulation.resetForTest();
    }

    private GlTexture engineTexture(TextureFormat format, int nativeFormat) {
        int name = GlTextureNames.allocate();
        GlTexture texture = new TestEngineTexture(name, format, nativeFormat);
        GlTextureNames.register(name, texture);
        this.registeredNames.add(name);
        return texture;
    }

    private static final class TestEngineTexture extends GlTexture implements NativeFormatInfo {
        private final int nativeFormat;

        TestEngineTexture(int name, TextureFormat format, int nativeFormat) {
            super(GpuTexture.USAGE_TEXTURE_BINDING | GpuTexture.USAGE_RENDER_ATTACHMENT,
                "engine-stencil-test", format, 16, 16, 1, 1, name);
            this.nativeFormat = nativeFormat;
        }

        @Override
        public int nativeFormatOrdinal() {
            return this.nativeFormat;
        }

        @Override
        public int nativeBytesPerPixel() {
            return 4;
        }

        @Override
        public void close() {
            this.closed = true;
        }
    }

    @Test
    void depth24Stencil8MapsToNativeOrdinal23() {
        assertEquals(23, GLFormatMap.NATIVE_DEPTH24S8);
        assertEquals(23, GLFormatMap.nativeFormatOrdinal(GLFormatMap.GL_DEPTH24_STENCIL8));
        assertEquals(TextureFormat.DEPTH32,
            GLFormatMap.deviceFormat(GLFormatMap.GL_DEPTH24_STENCIL8));
        assertEquals(4, GLFormatMap.deviceBytesPerPixel(GLFormatMap.GL_DEPTH24_STENCIL8));
        assertEquals(GLFormatMap.KIND_DEPTH, GLFormatMap.uploadKind(GLFormatMap.GL_DEPTH24_STENCIL8));
        assertEquals(GLFormatMap.KIND_DEPTH, GLFormatMap.uploadKind(GLFormatMap.GL_DEPTH_STENCIL));
        assertEquals(GLFormatMap.GL_DEPTH24_STENCIL8,
            GLFormatMap.glInternalFormat(GLFormatMap.NATIVE_DEPTH24S8));
        assertEquals(24, GLFormatMap.channelBits(GLFormatMap.NATIVE_DEPTH24S8, 0));
        assertEquals(0, GLFormatMap.channelBits(GLFormatMap.NATIVE_DEPTH24S8, 1));
    }

    @Test
    void uploadConvertsPackedDepth24Stencil8ToDeviceLayout() {
        int depth24 = 0x123456;
        int stencil = 0xAB;
        ByteBuffer source = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN);
        source.putInt((depth24 << 8) | stencil).position(0);
        ByteBuffer destination = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN);

        GLFormatMap.convertRow(source, destination, 1, GLFormatMap.GL_UNSIGNED_INT_24_8,
            GLFormatMap.KIND_DEPTH, TextureFormat.DEPTH32, GLFormatMap.NATIVE_DEPTH24S8);

        destination.position(0);
        assertEquals(depth24 | (stencil << 24), destination.getInt());
    }

    @Test
    void uploadConvertsFloatDepthTo24BitUnorm() {
        ByteBuffer source = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN);
        source.putFloat(0.5f).position(0);
        ByteBuffer destination = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN);

        GLFormatMap.convertRow(source, destination, 1, GLFormatMap.GL_FLOAT,
            GLFormatMap.KIND_DEPTH, TextureFormat.DEPTH32, GLFormatMap.NATIVE_DEPTH24S8);

        destination.position(0);
        int word = destination.getInt();
        assertEquals(0x800000, word & 0xFFFFFF, "0.5 rounds to half of 24-bit range");
        assertEquals(0, word >>> 24, "depth-only upload leaves stencil zero");
    }

    @Test
    void readbackConvertsDeviceLayoutToPackedGlWord() {
        int depth24 = 0x123456;
        int stencil = 0xAB;
        ByteBuffer source = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN);
        source.putInt(depth24 | (stencil << 24)).position(0);
        ByteBuffer destination = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN);

        GlEmulation.convertDeviceRow(source, destination, 1, GLFormatMap.GL_DEPTH_STENCIL,
            GLFormatMap.GL_UNSIGNED_INT_24_8, GLFormatMap.KIND_DEPTH,
            GLFormatMap.NATIVE_DEPTH24S8, 4);

        destination.position(0);
        assertEquals((depth24 << 8) | stencil, destination.getInt());
    }

    @Test
    void readbackConvertsDeviceDepthToFloat() {
        ByteBuffer source = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN);
        source.putInt(0x00800000).position(0);
        ByteBuffer destination = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN);

        GlEmulation.convertDeviceRow(source, destination, 1, GLFormatMap.GL_DEPTH_COMPONENT,
            GLFormatMap.GL_FLOAT, GLFormatMap.KIND_DEPTH,
            GLFormatMap.NATIVE_DEPTH24S8, 4);

        destination.position(0);
        assertEquals(8388608 / 16777215.0f, destination.getFloat(), 1e-7f);
    }

    @Test
    void stencilStateShimsTrackSharedFaceState() {
        assertFalse(this.emulation.getInteger(GL_STENCIL_TEST) != 0);
        GLShims.glEnable(GL_STENCIL_TEST);
        assertTrue(GLShims.glIsEnabled(GL_STENCIL_TEST));
        assertEquals(1, this.emulation.getInteger(GL_STENCIL_TEST));

        GLShims.glStencilFunc(GL_EQUAL, 0x1AB, 0x0F);
        GLShims.glStencilOp(GL_KEEP, GL_REPLACE, GL_INVERT);
        GLShims.glStencilMask(0x3C);
        assertEquals(GL_EQUAL, this.emulation.getInteger(GL_STENCIL_FUNC));
        assertEquals(0xAB, this.emulation.getInteger(GL_STENCIL_REF), "ref is 8-bit");
        assertEquals(0x0F, this.emulation.getInteger(GL_STENCIL_VALUE_MASK));
        assertEquals(GL_KEEP, this.emulation.getInteger(GL_STENCIL_FAIL));
        assertEquals(GL_REPLACE, this.emulation.getInteger(GL_STENCIL_PASS_DEPTH_FAIL));
        assertEquals(GL_INVERT, this.emulation.getInteger(GL_STENCIL_PASS_DEPTH_PASS));
        assertEquals(0x3C, this.emulation.getInteger(GL_STENCIL_WRITEMASK));

        GLShims.glStencilFuncSeparate(GL_BACK, GL_ALWAYS, 7, 0xFF);
        GLShims.glStencilOpSeparate(GL_BACK, GL_REPLACE, GL_KEEP, GL_KEEP);
        GLShims.glStencilMaskSeparate(GL_BACK, 0x81);
        assertEquals(GL_ALWAYS, this.emulation.getInteger(GL_STENCIL_FUNC));
        assertEquals(7, this.emulation.getInteger(GL_STENCIL_REF));
        assertEquals(GL_REPLACE, this.emulation.getInteger(GL_STENCIL_FAIL));
        assertEquals(0x81, this.emulation.getInteger(GL_STENCIL_WRITEMASK));

        GLShims.glStencilFunc(GL_EQUAL, 0x12, 0xFF);
        GLShims.glClearStencil(0x1A5);
        assertEquals(0xA5, this.emulation.getInteger(GL_STENCIL_CLEAR_VALUE));

        GLShims.glDisable(GL_STENCIL_TEST);
        assertFalse(GLShims.glIsEnabled(GL_STENCIL_TEST));
        GLError.clear();
    }

    @Test
    void texParameterivSetsAndReadsTextureSwizzle() {
        int texture = GLShims.glGenTextures();
        GLShims.glBindTexture(GL_TEXTURE_2D, texture);

        int[] rgba = {GL_BLUE, GL_GREEN, GL_RED, 1};
        GLShims.glTexParameteriv(GL_TEXTURE_2D, GL_TEXTURE_SWIZZLE_RGBA, rgba);

        CompatTexture state = this.emulation.texture(texture);
        assertArrayEquals(rgba, state.swizzle());
        IntBuffer read = IntBuffer.allocate(4);
        GLShims.glGetTexParameteriv(GL_TEXTURE_2D, GL_TEXTURE_SWIZZLE_RGBA, read);
        assertArrayEquals(rgba, read.array());
        assertTrue(CompatTexture.isIdentitySwizzle(new int[] {
            GL_RED, GL_GREEN, GL_BLUE, GL_ALPHA}));
        assertFalse(CompatTexture.isIdentitySwizzle(state.swizzle()));

        GLShims.glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_SWIZZLE_R, GL_ALPHA);
        assertEquals(GL_ALPHA, state.swizzleR);
        int[] one = new int[1];
        GLShims.glGetTexParameteriv(GL_TEXTURE_2D, GL_TEXTURE_SWIZZLE_R, one);
        assertEquals(GL_ALPHA, one[0]);

        GLShims.glTexParameteriv(GL_TEXTURE_2D, GL_TEXTURE_SWIZZLE_G,
            IntBuffer.wrap(new int[] {0}));
        assertEquals(0, state.swizzleG);

        GLError.clear();
        GLShims.glTexParameteriv(GL_TEXTURE_2D, GL_TEXTURE_SWIZZLE_G,
            new int[] {0x1234});
        assertEquals(GLError.INVALID_ENUM, GLError.pop());
        assertEquals(0, state.swizzleG, "invalid component must not change state");

        GLShims.glTexParameteriv(GL_TEXTURE_2D, GL_TEXTURE_SWIZZLE_RGBA,
            new int[] {GL_RED, GL_GREEN, GL_BLUE, 7});
        assertEquals(GLError.INVALID_ENUM, GLError.pop());
        assertEquals(GL_ALPHA, state.swizzleR,
            "rejected RGBA vector must not partially apply");
        GLShims.glBindTexture(GL_TEXTURE_2D, 0);
    }

    @Test
    void stencilAttachmentRequiresAStencilCapableTexture() {
        GlTexture depthStencil = engineTexture(TextureFormat.DEPTH32, GLFormatMap.NATIVE_DEPTH24S8);
        GlTexture depthOnly = engineTexture(TextureFormat.DEPTH32, GLFormatMap.NATIVE_DEPTH32);
        CompatTexture depthStencilAlias = this.emulation.texture(depthStencil.glId());
        CompatTexture depthOnlyAlias = this.emulation.texture(depthOnly.glId());
        assertTrue(depthStencilAlias.hasStencil());
        assertFalse(depthOnlyAlias.hasStencil());

        int fb = this.emulation.genFramebuffer();
        this.emulation.drawFboId = fb;
        this.emulation.framebufferTexture2D(GlEmulation.GL_FRAMEBUFFER,
            GlEmulation.GL_STENCIL_ATTACHMENT, depthStencil.glId(), 0);
        CompatFramebuffer framebuffer = this.emulation.framebuffer(fb);
        assertSame(depthStencilAlias, framebuffer.depth,
            "stencil attachment attaches the combined D24S8 texture as the depth attachment");
        assertTrue(framebuffer.hasStencil());

        GLError.clear();
        this.emulation.framebufferTexture2D(GlEmulation.GL_FRAMEBUFFER,
            GlEmulation.GL_STENCIL_ATTACHMENT, depthOnly.glId(), 0);
        assertEquals(GLError.INVALID_OPERATION, GLError.pop(),
            "a depth-only texture cannot supply stencil");
        assertSame(depthStencilAlias, framebuffer.depth);
    }

    @Test
    void stencilAttachmentRejectsASecondDifferentTexture() {
        GlTexture first = engineTexture(TextureFormat.DEPTH32, GLFormatMap.NATIVE_DEPTH24S8);
        GlTexture second = engineTexture(TextureFormat.DEPTH32, GLFormatMap.NATIVE_DEPTH24S8);
        CompatTexture firstAlias = this.emulation.texture(first.glId());

        int fb = this.emulation.genFramebuffer();
        this.emulation.drawFboId = fb;
        GLError.clear();
        this.emulation.framebufferTexture2D(GlEmulation.GL_FRAMEBUFFER,
            GlEmulation.GL_STENCIL_ATTACHMENT, first.glId(), 0);
        this.emulation.framebufferTexture2D(GlEmulation.GL_FRAMEBUFFER,
            GlEmulation.GL_STENCIL_ATTACHMENT, second.glId(), 0);
        assertSame(firstAlias, this.emulation.framebuffer(fb).depth);
        // Detaching the stencil attachment does not drop the shared texture.
        this.emulation.framebufferTexture2D(GlEmulation.GL_FRAMEBUFFER,
            GlEmulation.GL_STENCIL_ATTACHMENT, 0, 0);
        assertSame(firstAlias, this.emulation.framebuffer(fb).depth);
    }
}
