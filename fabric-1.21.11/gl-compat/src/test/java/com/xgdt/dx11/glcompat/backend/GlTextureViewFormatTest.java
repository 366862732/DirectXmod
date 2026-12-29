package com.xgdt.dx11.glcompat.backend;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.mojang.blaze3d.textures.TextureFormat;
import com.xgdt.dx11.dx11.GlTextureNames;
import com.xgdt.dx11.glcompat.shim.GLShims;
import com.xgdt.dx11.glcompat.state.GLError;
import java.nio.ByteBuffer;
import java.nio.FloatBuffer;
import java.nio.IntBuffer;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.lwjgl.system.MemoryUtil;

/**
 * Texture views, DSA texture storage/creation, level metadata, packed
 * readback validation, clearTexImage/clearTexSubImage and copyImageSubData.
 */
class GlTextureViewFormatTest {
    private static final int GL_TEXTURE_1D = 0x0DE0;
    private static final int GL_TEXTURE_2D = 0x0DE1;
    private static final int GL_TEXTURE_3D = 0x806F;
    private static final int GL_TEXTURE_1D_ARRAY = 0x8C18;
    private static final int GL_TEXTURE_2D_ARRAY = 0x8C1A;
    private static final int GL_TEXTURE_RECTANGLE = 0x84F5;
    private static final int GL_TEXTURE_CUBE_MAP = 0x8513;
    private static final int GL_TEXTURE_CUBE_MAP_ARRAY = 0x9009;
    private static final int GL_TEXTURE_2D_MULTISAMPLE = 0x9100;
    private static final int GL_TEXTURE_2D_MULTISAMPLE_ARRAY = 0x9102;
    private static final int GL_TEXTURE_BUFFER = 0x8C2A;

    private static final int GL_RED = 0x1903;
    private static final int GL_RGBA = 0x1908;
    private static final int GL_RGB8 = 0x8051;
    private static final int GL_RGBA8 = 0x8058;
    private static final int GL_RGB10_A2 = 0x8059;
    private static final int GL_RGB16 = 0x8054;
    private static final int GL_RGBA16 = 0x805B;
    private static final int GL_RGB16F = 0x881B;
    private static final int GL_RGBA16F = 0x881A;
    private static final int GL_RGB32F = 0x8815;
    private static final int GL_RGBA32F = 0x8814;
    private static final int GL_RGBA8_SNORM = 0x8F97;
    private static final int GL_RGBA16_SNORM = 0x8F9B;
    private static final int GL_SRGB8_ALPHA8 = 0x8C43;
    private static final int GL_R11F_G11F_B10F = 0x8C3A;
    private static final int GL_DEPTH_COMPONENT = 0x1902;
    private static final int GL_DEPTH_COMPONENT16 = 0x81A5;
    private static final int GL_DEPTH_COMPONENT24 = 0x81A6;
    private static final int GL_DEPTH_COMPONENT32 = 0x81A7;
    private static final int GL_DEPTH_COMPONENT32F = 0x8CAC;
    private static final int GL_DEPTH24_STENCIL8 = 0x88F0;
    private static final int GL_DEPTH_STENCIL = 0x84F9;

    private static final int GL_UNSIGNED_BYTE = 0x1401;
    private static final int GL_FLOAT = 0x1406;

    private static final int GL_TEXTURE_WIDTH = 0x1000;
    private static final int GL_TEXTURE_HEIGHT = 0x1001;
    private static final int GL_TEXTURE_DEPTH = 0x8071;
    private static final int GL_TEXTURE_INTERNAL_FORMAT = 0x1003;
    private static final int GL_RED_SIZE = 0x805C;
    private static final int GL_GREEN_SIZE = 0x805D;
    private static final int GL_BLUE_SIZE = 0x805E;
    private static final int GL_ALPHA_SIZE = 0x805F;
    private static final int GL_DEPTH_SIZE = 0x884A;
    private static final int GL_STENCIL_SIZE = 0x88F1;
    private static final int GL_TEXTURE_IMMUTABLE_FORMAT = 0x912F;
    private static final int GL_TEXTURE_IMMUTABLE_LEVELS = 0x82DF;
    private static final int GL_TEXTURE_VIEW_MIN_LEVEL = 0x82DB;
    private static final int GL_TEXTURE_VIEW_NUM_LEVELS = 0x82DC;
    private static final int GL_TEXTURE_VIEW_MIN_LAYER = 0x82DD;
    private static final int GL_TEXTURE_VIEW_NUM_LAYERS = 0x82DE;
    private static final int GL_TEXTURE_SAMPLES = 0x9106;
    private static final int GL_TEXTURE_FIXED_SAMPLE_LOCATIONS = 0x9107;
    private static final int GL_TEXTURE_COMPRESSED_IMAGE_SIZE = 0x86A0;
    private static final int GL_TEXTURE_COMPRESSED = 0x86A1;
    private static final int GL_TEXTURE_SHARED_SIZE = 0x8C3F;
    private static final int GL_TEXTURE_ALPHA_TYPE = 0x8C13;
    private static final int GL_TEXTURE_DEPTH_TYPE = 0x8C16;
    private static final int GL_TEXTURE_IMAGE_FORMAT = 0x80E4;
    private static final int GL_TEXTURE_IMAGE_TYPE = 0x80E5;

    private GlEmulation emulation;
    private final List<GlTestSupport.TestTexture> engineTextures = new ArrayList<>();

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
        for (GlTestSupport.TestTexture texture : this.engineTextures) {
            GlTestSupport.unregister(texture);
        }
        this.engineTextures.clear();
        this.emulation.resetForTest();
        GLError.clear();
    }

    @Test
    void viewCompatibleFormatMatrix() {
        assertTrue(GLFormatMap.viewCompatible(GL_RGBA8, GL_RGBA8));
        assertTrue(GLFormatMap.viewCompatible(GL_RGBA16F, GL_RGBA16F));
        assertTrue(GLFormatMap.viewCompatible(GL_DEPTH24_STENCIL8, GL_DEPTH_STENCIL));
        assertTrue(GLFormatMap.viewCompatible(GL_DEPTH_STENCIL, GL_DEPTH24_STENCIL8));

        assertFalse(GLFormatMap.viewCompatible(0, 0));
        assertFalse(GLFormatMap.viewCompatible(GL_RGBA8, GL_SRGB8_ALPHA8));
        assertFalse(GLFormatMap.viewCompatible(GL_SRGB8_ALPHA8, GL_RGBA8));
        assertFalse(GLFormatMap.viewCompatible(GL_RGBA8, GL_RGBA8_SNORM));
        assertFalse(GLFormatMap.viewCompatible(GL_RGBA8, GL_RGB8));
        assertFalse(GLFormatMap.viewCompatible(GL_RGBA8, GL_RGBA16));
        assertFalse(GLFormatMap.viewCompatible(GL_RGBA8, GL_RGBA16F));
        assertFalse(GLFormatMap.viewCompatible(GL_RGBA16, GL_RGBA16F));
        assertFalse(GLFormatMap.viewCompatible(GL_RGBA16, GL_RGBA16_SNORM));
        assertFalse(GLFormatMap.viewCompatible(GL_RGB16, GL_RGBA16));
        assertFalse(GLFormatMap.viewCompatible(GL_RGB16F, GL_RGBA16F));
        assertFalse(GLFormatMap.viewCompatible(GL_RGB32F, GL_RGBA32F));
        assertFalse(GLFormatMap.viewCompatible(GL_DEPTH24_STENCIL8, GL_DEPTH_COMPONENT24));
        assertFalse(GLFormatMap.viewCompatible(GL_DEPTH_COMPONENT16, GL_DEPTH_COMPONENT24));
        assertFalse(GLFormatMap.viewCompatible(GL_DEPTH_COMPONENT32, GL_DEPTH_COMPONENT32F));
        assertFalse(GLFormatMap.viewCompatible(GL_RGB10_A2, GL_RGBA8));
        assertFalse(GLFormatMap.viewCompatible(GL_R11F_G11F_B10F, GL_RGB16F));
        assertFalse(GLFormatMap.viewCompatible(GL_RGBA, GL_RGBA8), "unsized legacy formats are not view formats");
        assertFalse(GLFormatMap.viewCompatible(GL_RGBA8, GL_DEPTH24_STENCIL8));

        // Same native storage ordinal is necessary but not sufficient: the
        // component-count/width class must also match.
        assertEquals(GLFormatMap.nativeFormatOrdinal(GL_RGB16),
            GLFormatMap.nativeFormatOrdinal(GL_RGBA16));
        assertEquals(GLFormatMap.nativeFormatOrdinal(GL_RGB16F),
            GLFormatMap.nativeFormatOrdinal(GL_RGBA16F));
        assertEquals(GLFormatMap.nativeFormatOrdinal(GL_RGB32F),
            GLFormatMap.nativeFormatOrdinal(GL_RGBA32F));
        assertEquals(GLFormatMap.NATIVE_SRGB8, GLFormatMap.nativeFormatOrdinal(GL_SRGB8_ALPHA8));
        assertNotEquals(GLFormatMap.nativeFormatOrdinal(GL_RGBA8),
            GLFormatMap.nativeFormatOrdinal(GL_SRGB8_ALPHA8));
        assertEquals(-1, GLFormatMap.nativeFormatOrdinal(0x1234));
    }

    @Test
    void createTexturesValidatesAndRecordsTargets() {
        int[] targets = {
            GL_TEXTURE_1D, GL_TEXTURE_1D_ARRAY, GL_TEXTURE_2D, GL_TEXTURE_2D_ARRAY,
            GL_TEXTURE_3D, GL_TEXTURE_RECTANGLE, GL_TEXTURE_CUBE_MAP,
            GL_TEXTURE_CUBE_MAP_ARRAY, GL_TEXTURE_2D_MULTISAMPLE,
            GL_TEXTURE_2D_MULTISAMPLE_ARRAY, GL_TEXTURE_BUFFER,
        };
        int previous = 0;
        for (int target : targets) {
            int id = GLShims.glCreateTextures(target);
            assertTrue(id > 0);
            assertNotEquals(previous, id);
            previous = id;
            assertTrue(GLShims.glIsTexture(id));
            assertEquals(target, this.emulation.resolveTexture(id).textureTarget);
            assertEquals(GLError.NO_ERROR, GLError.pop());
        }

        assertEquals(0, GLShims.glCreateTextures(0x1234));
        assertEquals(GLError.INVALID_ENUM, GLError.pop());

        int[] array = {77, 78};
        GLShims.glCreateTextures(0x1234, array);
        assertEquals(GLError.INVALID_ENUM, GLError.pop());
        assertEquals(77, array[0]);
        assertEquals(78, array[1]);

        GLShims.glCreateTextures(GL_TEXTURE_2D_ARRAY, array);
        assertEquals(GLError.NO_ERROR, GLError.pop());
        assertTrue(array[0] > 0 && array[1] > 0);
        assertNotEquals(array[0], array[1]);
        assertEquals(GL_TEXTURE_2D_ARRAY,
            this.emulation.resolveTexture(array[0]).textureTarget);
        assertEquals(GL_TEXTURE_2D_ARRAY,
            this.emulation.resolveTexture(array[1]).textureTarget);

        IntBuffer buffer = IntBuffer.allocate(2);
        GLShims.glCreateTextures(GL_TEXTURE_CUBE_MAP, buffer);
        assertEquals(GLError.NO_ERROR, GLError.pop());
        assertTrue(buffer.get(0) > 0 && buffer.get(1) > 0);
        assertEquals(GL_TEXTURE_CUBE_MAP,
            this.emulation.resolveTexture(buffer.get(0)).textureTarget);

        IntBuffer untouched = IntBuffer.allocate(1);
        untouched.put(0, 55);
        GLShims.glCreateTextures(0x1234, untouched);
        assertEquals(GLError.INVALID_ENUM, GLError.pop());
        assertEquals(55, untouched.get(0));
    }

    @Test
    void dsaTextureStorageValidation() {
        GLShims.glTextureStorage2D(9999, 1, GL_RGBA8, 16, 16);
        assertEquals(GLError.INVALID_VALUE, GLError.pop());
        GLShims.glTextureStorage1D(9999, 1, GL_RGBA8, 16);
        assertEquals(GLError.INVALID_VALUE, GLError.pop());
        GLShims.glTextureStorage3D(9999, 1, GL_RGBA8, 16, 16, 16);
        assertEquals(GLError.INVALID_VALUE, GLError.pop());
        GLShims.glTextureStorage2DMultisample(9999, 1, GL_RGBA8, 16, 16, true);
        assertEquals(GLError.INVALID_VALUE, GLError.pop());
        GLShims.glTextureStorage3DMultisample(9999, 1, GL_RGBA8, 16, 16, 2, true);
        assertEquals(GLError.INVALID_VALUE, GLError.pop());

        int tex = GLShims.glCreateTextures(GL_TEXTURE_2D);
        // Device-less valid storage validates and returns without recording.
        GLShims.glTextureStorage2D(tex, 1, GL_RGBA8, 16, 16);
        assertEquals(GLError.NO_ERROR, GLError.pop());
        assertFalse(this.emulation.resolveTexture(tex).defined);

        // Width/depth/format validation happens before the device check.
        GLShims.glTextureStorage2D(tex, 1, GL_RGBA8, 0, 16);
        assertEquals(GLError.INVALID_VALUE, GLError.pop());
        GLShims.glTextureStorage2D(tex, 1, GL_RGBA8, 16, -1);
        assertEquals(GLError.INVALID_VALUE, GLError.pop());
        GLShims.glTextureStorage3D(tex, 1, GL_RGBA8, 16, 16, 0);
        assertEquals(GLError.INVALID_VALUE, GLError.pop());
        GLShims.glTextureStorage2D(tex, 1, 0x1234, 16, 16);
        assertEquals(GLError.INVALID_ENUM, GLError.pop());
        GLShims.glTextureStorage2DMultisample(tex, 4, GL_RGBA8, 16, 16, true);
        assertEquals(GLError.NO_ERROR, GLError.pop());
        GLShims.glTextureStorage3DMultisample(tex, 4, GL_RGBA8, 16, 16, 4, true);
        assertEquals(GLError.NO_ERROR, GLError.pop());

        // Immutable storage rejects a second storage definition.
        CompatTexture state = this.emulation.resolveTexture(tex);
        state.defined = true;
        state.immutable = true;
        GLShims.glTextureStorage2D(tex, 1, GL_RGBA8, 16, 16);
        assertEquals(GLError.INVALID_OPERATION, GLError.pop());
        assertFalse(this.emulation.textureStorageNamed(
            tex, GL_TEXTURE_2D, 1, GL_RGBA8, 16, 16, 1, 1, true));
        assertEquals(GLError.INVALID_OPERATION, GLError.pop());

        // Classic glTexStorage validates target and immutable redefinition.
        int bound = GLShims.glCreateTextures(GL_TEXTURE_2D);
        GLShims.glBindTexture(GL_TEXTURE_2D, bound);
        GLShims.glTexStorage2D(GL_TEXTURE_2D, 1, GL_RGBA8, 16, 16);
        assertEquals(GLError.NO_ERROR, GLError.pop());
        this.emulation.resolveTexture(bound).defined = true;
        GLShims.glTexStorage2D(GL_TEXTURE_2D, 1, GL_RGBA8, 16, 16);
        assertEquals(GLError.INVALID_OPERATION, GLError.pop());
        GLShims.glTexStorage2DMultisample(GL_TEXTURE_2D, 1, GL_RGBA8, 16, 16, true);
        assertEquals(GLError.INVALID_ENUM, GLError.pop());
        GLShims.glTexStorage3DMultisample(GL_TEXTURE_2D, 1, GL_RGBA8, 16, 16, 2, true);
        assertEquals(GLError.INVALID_ENUM, GLError.pop());
        GLShims.glBindTexture(GL_TEXTURE_2D, 0);

        // Array targets preserve explicit depth/layers in metadata on a device.
        int array = GLShims.glCreateTextures(GL_TEXTURE_2D_ARRAY);
        GLShims.glTextureStorage2D(array, 1, GL_RGBA8, 16, 16);
        assertEquals(GLError.NO_ERROR, GLError.pop());
    }

    @Test
    void textureViewSharesStorageAndOffsetsMipLevels() {
        GlTestSupport.TestTexture engine =
            GlTestSupport.engineTexture(TextureFormat.RGBA8, 64, 64, 1, 4);
        this.engineTextures.add(engine);
        CompatTexture root = this.emulation.texture(engine.glId());
        assertEquals(GL_RGBA8, root.glInternalFormat);

        int viewId = GLShims.glCreateTextures(GL_TEXTURE_2D);
        GLShims.glTextureView(viewId, GL_TEXTURE_2D, engine.glId(), GL_RGBA8, 1, 2, 0, 1);
        assertEquals(GLError.NO_ERROR, GLError.pop());
        CompatTexture view = this.emulation.resolveTexture(viewId);
        assertTrue(view.isView());
        assertSame(root, view.viewRoot);
        assertEquals(1, view.viewBaseMip);
        assertEquals(2, view.mipLevels);
        assertEquals(64, view.width);
        assertSame(root.gpuTexture(), view.gpuTexture());
        assertEquals(2, view.highestDefinedLevel);

        assertEquals(32, GLShims.glGetTextureLevelParameteri(viewId, 0, GL_TEXTURE_WIDTH));
        assertEquals(32, GLShims.glGetTextureLevelParameteri(viewId, 0, GL_TEXTURE_HEIGHT));
        assertEquals(16, GLShims.glGetTextureLevelParameteri(viewId, 1, GL_TEXTURE_WIDTH));
        assertEquals(16, GLShims.glGetTextureLevelParameteri(viewId, 1, GL_TEXTURE_HEIGHT));
        assertEquals(GL_RGBA8,
            GLShims.glGetTextureLevelParameteri(viewId, 0, GL_TEXTURE_INTERNAL_FORMAT));
        assertEquals(1, GLShims.glGetTextureLevelParameteri(
            viewId, 0, GL_TEXTURE_VIEW_MIN_LEVEL));
        assertEquals(2, GLShims.glGetTextureLevelParameteri(
            viewId, 0, GL_TEXTURE_VIEW_NUM_LEVELS));
        assertEquals(0, GLShims.glGetTextureLevelParameteri(
            viewId, 0, GL_TEXTURE_VIEW_MIN_LAYER));
        assertEquals(1, GLShims.glGetTextureLevelParameteri(
            viewId, 0, GL_TEXTURE_VIEW_NUM_LAYERS));
        assertEquals(0, GLShims.glGetTextureLevelParameteri(
            viewId, 0, GL_TEXTURE_IMMUTABLE_FORMAT));
        assertEquals(1, GLShims.glGetTextureParameteri(viewId, GL_TEXTURE_VIEW_MIN_LEVEL));
        assertEquals(2, GLShims.glGetTextureParameteri(viewId, GL_TEXTURE_VIEW_NUM_LEVELS));
        assertEquals(1, GLShims.glGetTextureParameteri(viewId, GL_TEXTURE_VIEW_NUM_LAYERS));

        GLShims.glGetTextureLevelParameteri(viewId, 2, GL_TEXTURE_WIDTH);
        assertEquals(GLError.INVALID_VALUE, GLError.pop());
        GLShims.glGetTextureLevelParameteri(viewId, -1, GL_TEXTURE_WIDTH);
        assertEquals(GLError.INVALID_VALUE, GLError.pop());
        GLShims.glGetTextureLevelParameteri(viewId, 0, 0x1234);
        assertEquals(GLError.INVALID_ENUM, GLError.pop());

        // A view of a view flattens through to the root and adds mip bases.
        int view2Id = GLShims.glCreateTextures(GL_TEXTURE_2D);
        GLShims.glTextureView(view2Id, GL_TEXTURE_2D, viewId, GL_RGBA8, 1, 1, 0, 1);
        assertEquals(GLError.NO_ERROR, GLError.pop());
        CompatTexture view2 = this.emulation.resolveTexture(view2Id);
        assertSame(root, view2.viewRoot);
        assertEquals(2, view2.viewBaseMip);
        assertEquals(1, view2.mipLevels);
        assertEquals(16, GLShims.glGetTextureLevelParameteri(view2Id, 0, GL_TEXTURE_WIDTH));
        assertEquals(1, view2.highestDefinedLevel);
        assertEquals(2, GLShims.glGetTextureParameteri(view2Id, GL_TEXTURE_VIEW_MIN_LEVEL));
        assertEquals(1, GLShims.glGetTextureParameteri(view2Id, GL_TEXTURE_VIEW_NUM_LEVELS));

        GLShims.glDeleteTextures(viewId);
        assertSame(root, view2.viewRoot, "deleting an intermediate view keeps the flattened root");
        assertEquals(16, GLShims.glGetTextureLevelParameteri(view2Id, 0, GL_TEXTURE_WIDTH));
    }

    @Test
    void textureViewValidationAndIncompatibleFormatPreservesTarget() {
        GlTestSupport.TestTexture engine =
            GlTestSupport.engineTexture(TextureFormat.RGBA8, 64, 64, 1, 4);
        this.engineTextures.add(engine);
        int rootId = engine.glId();

        int v = GLShims.glCreateTextures(GL_TEXTURE_2D);
        GLShims.glTextureView(0, GL_TEXTURE_2D, rootId, GL_RGBA8, 0, 1, 0, 1);
        assertEquals(GLError.INVALID_VALUE, GLError.pop());
        GLShims.glTextureView(v, GL_TEXTURE_2D, v, GL_RGBA8, 0, 1, 0, 1);
        assertEquals(GLError.INVALID_VALUE, GLError.pop());
        GLShims.glTextureView(v, GL_TEXTURE_2D, 9999, GL_RGBA8, 0, 1, 0, 1);
        assertEquals(GLError.INVALID_VALUE, GLError.pop());
        GLShims.glTextureView(v, 0x1234, rootId, GL_RGBA8, 0, 1, 0, 1);
        assertEquals(GLError.INVALID_ENUM, GLError.pop());

        int undefined = GLShims.glCreateTextures(GL_TEXTURE_2D);
        GLShims.glTextureView(v, GL_TEXTURE_2D, undefined, GL_RGBA8, 0, 1, 0, 1);
        assertEquals(GLError.INVALID_OPERATION, GLError.pop());

        GLShims.glTextureView(v, GL_TEXTURE_2D, rootId, GL_RGBA8, -1, 1, 0, 1);
        assertEquals(GLError.INVALID_VALUE, GLError.pop());
        GLShims.glTextureView(v, GL_TEXTURE_2D, rootId, GL_RGBA8, 4, 1, 0, 1);
        assertEquals(GLError.INVALID_VALUE, GLError.pop());
        GLShims.glTextureView(v, GL_TEXTURE_2D, rootId, GL_RGBA8, 0, -1, 0, 1);
        assertEquals(GLError.INVALID_VALUE, GLError.pop());
        GLShims.glTextureView(v, GL_TEXTURE_2D, rootId, GL_RGBA8, 2, 3, 0, 1);
        assertEquals(GLError.INVALID_VALUE, GLError.pop());
        GLShims.glTextureView(v, GL_TEXTURE_2D, rootId, GL_RGBA8, 0, 1, -1, 1);
        assertEquals(GLError.INVALID_VALUE, GLError.pop());
        GLShims.glTextureView(v, GL_TEXTURE_2D, rootId, GL_RGBA8, 0, 1, 0, -1);
        assertEquals(GLError.INVALID_VALUE, GLError.pop());
        GLShims.glTextureView(v, GL_TEXTURE_2D, rootId, GL_RGBA8, 0, 1, 1, 1);
        assertEquals(GLError.INVALID_VALUE, GLError.pop());
        GLShims.glTextureView(v, GL_TEXTURE_2D, rootId, GL_RGBA8, 0, 1, 0, 2);
        assertEquals(GLError.INVALID_VALUE, GLError.pop());

        // Incompatible format: error without consuming or replacing the target name.
        CompatTexture before = this.emulation.resolveTexture(v);
        GLShims.glTextureView(v, GL_TEXTURE_2D, rootId, GL_SRGB8_ALPHA8, 0, 1, 0, 1);
        assertEquals(GLError.INVALID_OPERATION, GLError.pop());
        assertSame(before, this.emulation.resolveTexture(v));
        assertFalse(before.isView());

        GLShims.glTextureView(v, GL_TEXTURE_2D, rootId, GL_RGBA16F, 0, 1, 0, 1);
        assertEquals(GLError.INVALID_OPERATION, GLError.pop());
        assertSame(before, this.emulation.resolveTexture(v));

        // A valid view replaces the name.
        GLShims.glTextureView(v, GL_TEXTURE_2D, rootId, GL_RGBA8, 0, 2, 0, 1);
        assertEquals(GLError.NO_ERROR, GLError.pop());
        CompatTexture view = this.emulation.resolveTexture(v);
        assertTrue(view.isView());
        assertSame(this.emulation.resolveTexture(rootId), view.viewRoot);
    }

    @Test
    void textureViewArrayLayersAreValidatedAndApproximatedHonestly() {
        CompatTexture root = ownedTexture(
            GL_TEXTURE_2D_ARRAY, TextureFormat.RGBA8, 32, 32, 4, 3,
            GL_RGBA8, GLFormatMap.NATIVE_RGBA8);
        int viewId = GLShims.glCreateTextures(GL_TEXTURE_2D_ARRAY);
        GLShims.glTextureView(viewId, GL_TEXTURE_2D_ARRAY, root.id, GL_RGBA8, 1, 2, 1, 2);
        assertEquals(GLError.NO_ERROR, GLError.pop());
        CompatTexture view = this.emulation.resolveTexture(viewId);
        assertSame(root, view.viewRoot);
        assertEquals(GL_TEXTURE_2D_ARRAY, view.textureTarget);
        assertEquals(4, view.depth);
        assertEquals(4, GLShims.glGetTextureLevelParameteri(
            viewId, 0, GL_TEXTURE_VIEW_NUM_LAYERS));
        assertEquals(0, GLShims.glGetTextureLevelParameteri(
            viewId, 0, GL_TEXTURE_VIEW_MIN_LAYER));

        int bad = GLShims.glCreateTextures(GL_TEXTURE_2D_ARRAY);
        GLShims.glTextureView(bad, GL_TEXTURE_2D_ARRAY, root.id, GL_RGBA8, 0, 1, 4, 1);
        assertEquals(GLError.INVALID_VALUE, GLError.pop());
        GLShims.glTextureView(bad, GL_TEXTURE_2D_ARRAY, root.id, GL_RGBA8, 0, 1, 0, 5);
        assertEquals(GLError.INVALID_VALUE, GLError.pop());
        GLShims.glTextureView(bad, GL_TEXTURE_2D_ARRAY, root.id, GL_RGBA8, 0, 1, 3, 2);
        assertEquals(GLError.INVALID_VALUE, GLError.pop());

        // A mismatched view target is warned and keeps the root target metadata.
        GLShims.glTextureView(bad, GL_TEXTURE_2D, root.id, GL_RGBA8, 0, 1, 0, 1);
        assertEquals(GLError.NO_ERROR, GLError.pop());
        assertEquals(GL_TEXTURE_2D_ARRAY, this.emulation.resolveTexture(bad).textureTarget);
    }

    @Test
    void viewLifetimeKeepsRootStorageUntilLastViewIsDeleted() {
        CompatTexture root = ownedTexture(
            GL_TEXTURE_2D, TextureFormat.RGBA8, 32, 32, 1, 4,
            GL_RGBA8, GLFormatMap.NATIVE_RGBA8);
        GlTestSupport.TestTexture storage = (GlTestSupport.TestTexture) root.texture;
        int rootId = root.id;

        int viewId = GLShims.glCreateTextures(GL_TEXTURE_2D);
        GLShims.glTextureView(viewId, GL_TEXTURE_2D, rootId, GL_RGBA8, 1, 2, 0, 1);
        assertEquals(GLError.NO_ERROR, GLError.pop());
        CompatTexture view = this.emulation.resolveTexture(viewId);
        assertSame(storage, view.gpuTexture());

        // Redefining the root refreshes attached views' metadata and storage.
        GlTestSupport.TestTexture replacement =
            new GlTestSupport.TestTexture(0, TextureFormat.RGBA8, 64, 64, 1, 5);
        storage.close();
        root.texture = replacement;
        root.width = 64;
        root.height = 64;
        root.mipLevels = 5;
        root.highestDefinedLevel = 4;
        root.refreshViews();
        assertSame(replacement, view.gpuTexture());
        assertEquals(64, view.width);
        assertEquals(4, view.mipLevels);
        assertEquals(3, view.highestDefinedLevel);

        // Deleting the root retires storage while views remain alive.
        GLShims.glDeleteTextures(rootId);
        assertTrue(root.retired);
        assertFalse(replacement.isClosed());
        assertSame(replacement, view.gpuTexture());
        assertTrue(this.emulation.isTexture(viewId));

        // Deleting the last view releases the retired root storage.
        GLShims.glDeleteTextures(viewId);
        assertTrue(replacement.isClosed());
        assertTrue(storage.isClosed());
        assertFalse(this.emulation.isTexture(viewId));
    }

    @Test
    void absoluteMipDimensionsSaturateForHighLevels() {
        GlTestSupport.TestTexture engine =
            GlTestSupport.engineTexture(TextureFormat.RGBA8, 64, 64, 1, 32);
        this.engineTextures.add(engine);
        int viewId = GLShims.glCreateTextures(GL_TEXTURE_2D);
        GLShims.glTextureView(viewId, GL_TEXTURE_2D, engine.glId(), GL_RGBA8, 30, 2, 0, 1);
        assertEquals(GLError.NO_ERROR, GLError.pop());
        assertEquals(1, GLShims.glGetTextureLevelParameteri(viewId, 0, GL_TEXTURE_WIDTH));
        assertEquals(1, GLShims.glGetTextureLevelParameteri(viewId, 0, GL_TEXTURE_HEIGHT));
        assertEquals(1, GLShims.glGetTextureLevelParameteri(viewId, 1, GL_TEXTURE_WIDTH));
        assertEquals(1, GLShims.glGetTextureLevelParameteri(viewId, 1, GL_TEXTURE_HEIGHT));
        GLShims.glGetTextureLevelParameteri(viewId, 2, GL_TEXTURE_WIDTH);
        assertEquals(GLError.INVALID_VALUE, GLError.pop());

        // Readback region validation uses the view's absolute mip dimensions.
        ByteBuffer pixels = ByteBuffer.allocateDirect(4);
        long ptr = MemoryUtil.memAddress(pixels);
        GLShims.glGetTextureSubImage(viewId, 0, 1, 0, 0, 1, 1, 1,
            GL_RGBA, GL_UNSIGNED_BYTE, 4, ptr);
        assertEquals(GLError.INVALID_VALUE, GLError.pop());
        GLShims.glGetTextureSubImage(viewId, 0, 0, 0, 0, 1, 1, 1,
            GL_RGBA, GL_UNSIGNED_BYTE, 4, ptr);
        assertEquals(GLError.NO_ERROR, GLError.pop());
    }

    @Test
    void levelParameterQueriesCoverMip3DAndFormatFields() {
        CompatTexture tex = ownedTexture(
            GL_TEXTURE_3D, TextureFormat.RGBA8, 32, 16, 8, 4,
            GL_RGBA8, GLFormatMap.NATIVE_RGBA8);
        tex.immutable = true;
        tex.requestedSamples = 4;
        int id = tex.id;

        assertEquals(32, GLShims.glGetTextureLevelParameteri(id, 0, GL_TEXTURE_WIDTH));
        assertEquals(8, GLShims.glGetTextureLevelParameteri(id, 1, GL_TEXTURE_HEIGHT));
        assertEquals(8, GLShims.glGetTextureLevelParameteri(id, 2, GL_TEXTURE_WIDTH));
        assertEquals(8, GLShims.glGetTextureLevelParameteri(id, 0, GL_TEXTURE_DEPTH));
        assertEquals(4, GLShims.glGetTextureLevelParameteri(id, 1, GL_TEXTURE_DEPTH));
        assertEquals(2, GLShims.glGetTextureLevelParameteri(id, 2, GL_TEXTURE_DEPTH));
        assertEquals(1, GLShims.glGetTextureLevelParameteri(id, 3, GL_TEXTURE_DEPTH));
        assertEquals(GL_RGBA8,
            GLShims.glGetTextureLevelParameteri(id, 0, GL_TEXTURE_INTERNAL_FORMAT));
        assertEquals(4, GLShims.glGetTextureLevelParameteri(id, 0, GL_TEXTURE_SAMPLES));
        assertEquals(1, GLShims.glGetTextureLevelParameteri(
            id, 0, GL_TEXTURE_FIXED_SAMPLE_LOCATIONS));
        assertEquals(0, GLShims.glGetTextureLevelParameteri(
            id, 0, GL_TEXTURE_COMPRESSED_IMAGE_SIZE));
        assertEquals(0, GLShims.glGetTextureLevelParameteri(id, 0, GL_TEXTURE_COMPRESSED));
        assertEquals(0, GLShims.glGetTextureLevelParameteri(id, 0, GL_TEXTURE_SHARED_SIZE));
        assertEquals(1, GLShims.glGetTextureLevelParameteri(
            id, 0, GL_TEXTURE_IMMUTABLE_FORMAT));
        assertEquals(4, GLShims.glGetTextureLevelParameteri(
            id, 0, GL_TEXTURE_IMMUTABLE_LEVELS));
        assertEquals(0, GLShims.glGetTextureLevelParameteri(
            id, 0, GL_TEXTURE_VIEW_MIN_LEVEL));
        assertEquals(0, GLShims.glGetTextureLevelParameteri(
            id, 0, GL_TEXTURE_VIEW_NUM_LEVELS));
        assertEquals(0, GLShims.glGetTextureLevelParameteri(
            id, 0, GL_TEXTURE_VIEW_MIN_LAYER));
        assertEquals(8, GLShims.glGetTextureLevelParameteri(
            id, 0, GL_TEXTURE_VIEW_NUM_LAYERS));
        assertEquals(8, GLShims.glGetTextureLevelParameteri(id, 0, GL_RED_SIZE));
        assertEquals(8, GLShims.glGetTextureLevelParameteri(id, 0, GL_GREEN_SIZE));
        assertEquals(8, GLShims.glGetTextureLevelParameteri(id, 0, GL_BLUE_SIZE));
        assertEquals(8, GLShims.glGetTextureLevelParameteri(id, 0, GL_ALPHA_SIZE));
        assertEquals(0, GLShims.glGetTextureLevelParameteri(id, 0, GL_DEPTH_SIZE));
        assertEquals(0, GLShims.glGetTextureLevelParameteri(id, 0, GL_STENCIL_SIZE));
        assertEquals(0x1401, GLShims.glGetTextureLevelParameteri(
            id, 0, GL_TEXTURE_ALPHA_TYPE));
        assertEquals(0x1401, GLShims.glGetTextureLevelParameteri(
            id, 0, GL_TEXTURE_DEPTH_TYPE));
        assertEquals(GL_RGBA8,
            GLShims.glGetTextureLevelParameteri(id, 0, GL_TEXTURE_IMAGE_FORMAT));
        assertEquals(0x1401, GLShims.glGetTextureLevelParameteri(
            id, 0, GL_TEXTURE_IMAGE_TYPE));

        GLShims.glGetTextureLevelParameteri(9999, 0, GL_TEXTURE_WIDTH);
        assertEquals(GLError.INVALID_VALUE, GLError.pop());
        GLShims.glGetTextureLevelParameteri(id, -1, GL_TEXTURE_WIDTH);
        assertEquals(GLError.INVALID_VALUE, GLError.pop());
        GLShims.glGetTextureLevelParameteri(id, 4, GL_TEXTURE_WIDTH);
        assertEquals(GLError.INVALID_VALUE, GLError.pop());
        GLShims.glGetTextureLevelParameteri(id, 0, 0x1234);
        assertEquals(GLError.INVALID_ENUM, GLError.pop());

        // Depth formats report their depth/stencil channel sizes.
        CompatTexture depth = ownedTexture(
            GL_TEXTURE_2D, TextureFormat.DEPTH32, 16, 16, 1, 1,
            GL_DEPTH24_STENCIL8, GLFormatMap.NATIVE_DEPTH24S8);
        assertEquals(24, GLShims.glGetTextureLevelParameteri(depth.id, 0, GL_DEPTH_SIZE));
        assertEquals(8, GLShims.glGetTextureLevelParameteri(depth.id, 0, GL_STENCIL_SIZE));
        assertEquals(0, GLShims.glGetTextureLevelParameteri(depth.id, 0, GL_RED_SIZE));
        assertEquals(0, GLShims.glGetTextureLevelParameteri(depth.id, 0, GL_ALPHA_SIZE));

        CompatTexture depth16 = ownedTexture(
            GL_TEXTURE_2D, TextureFormat.DEPTH32, 16, 16, 1, 1,
            GL_DEPTH_COMPONENT16, GLFormatMap.NATIVE_DEPTH32);
        assertEquals(16, GLShims.glGetTextureLevelParameteri(depth16.id, 0, GL_DEPTH_SIZE));
        assertEquals(0, GLShims.glGetTextureLevelParameteri(depth16.id, 0, GL_STENCIL_SIZE));

        CompatTexture depth32 = ownedTexture(
            GL_TEXTURE_2D, TextureFormat.DEPTH32, 16, 16, 1, 1,
            GL_DEPTH_COMPONENT32F, GLFormatMap.NATIVE_DEPTH32);
        assertEquals(32, GLShims.glGetTextureLevelParameteri(depth32.id, 0, GL_DEPTH_SIZE));
        assertEquals(0, GLShims.glGetTextureLevelParameteri(depth32.id, 0, GL_STENCIL_SIZE));
    }

    @Test
    void packedImageSizeReflectsPackState() {
        this.emulation.packAlignment = 4;
        this.emulation.packRowLength = 0;
        this.emulation.packImageHeight = 0;
        this.emulation.packSkipPixels = 0;
        this.emulation.packSkipRows = 0;
        this.emulation.packSkipImages = 0;

        assertEquals(24, this.emulation.packedImageSize(
            3, 2, 1, GL_RGBA, GL_UNSIGNED_BYTE));
        this.emulation.packRowLength = 5;
        assertEquals(32, this.emulation.packedImageSize(
            3, 2, 1, GL_RGBA, GL_UNSIGNED_BYTE));
        this.emulation.packRowLength = 0;
        this.emulation.packAlignment = 8;
        assertEquals(28, this.emulation.packedImageSize(
            3, 2, 1, GL_RGBA, GL_UNSIGNED_BYTE));

        this.emulation.packAlignment = 4;
        this.emulation.packRowLength = 3;
        this.emulation.packImageHeight = 4;
        this.emulation.packSkipImages = 1;
        this.emulation.packSkipRows = 1;
        this.emulation.packSkipPixels = 2;
        // rowStride=12, sliceStride=48, start=48+12+8=68,
        // last row offset=12, last slice=48, last row bytes=12 => 140.
        assertEquals(140, this.emulation.packedImageSize(
            3, 2, 2, GL_RGBA, GL_UNSIGNED_BYTE));

        assertEquals(0, this.emulation.packedImageSize(0, 2, 1, GL_RGBA, GL_UNSIGNED_BYTE));
        assertEquals(0, this.emulation.packedImageSize(3, -1, 1, GL_RGBA, GL_UNSIGNED_BYTE));
        assertEquals(0, this.emulation.packedImageSize(3, 2, 0, GL_RGBA, GL_UNSIGNED_BYTE));
    }

    @Test
    void textureReadbackValidatesViewsPackedSizeAndPointers() {
        GlTestSupport.TestTexture engine =
            GlTestSupport.engineTexture(TextureFormat.RGBA8, 64, 64, 1, 4);
        this.engineTextures.add(engine);
        int viewId = GLShims.glCreateTextures(GL_TEXTURE_2D);
        GLShims.glTextureView(viewId, GL_TEXTURE_2D, engine.glId(), GL_RGBA8, 1, 2, 0, 1);
        assertEquals(GLError.NO_ERROR, GLError.pop());

        FloatBuffer destination = FloatBuffer.allocate(4);
        destination.put(0, 12.5f);
        GLShims.glGetTextureImage(viewId, 2, GL_RGBA, GL_FLOAT, destination);
        assertEquals(GLError.INVALID_VALUE, GLError.pop());
        assertEquals(12.5f, destination.get(0), "failed readback leaves destination untouched");
        GLShims.glGetTextureImage(viewId, -1, GL_RGBA, GL_FLOAT, destination);
        assertEquals(GLError.INVALID_VALUE, GLError.pop());
        assertEquals(12.5f, destination.get(0));

        GLShims.glGetTextureImage(9999, 0, GL_RGBA, GL_UNSIGNED_BYTE, ByteBuffer.allocate(16));
        assertEquals(GLError.INVALID_VALUE, GLError.pop());
        int undefined = GLShims.glCreateTextures(GL_TEXTURE_2D);
        GLShims.glGetTextureImage(undefined, 0, GL_RGBA, GL_UNSIGNED_BYTE, ByteBuffer.allocate(16));
        assertEquals(GLError.INVALID_OPERATION, GLError.pop());

        // Pointer overload: negative size/null pointer -> INVALID_VALUE;
        // too-small buffer -> INVALID_OPERATION; exact packed size -> no error.
        ByteBuffer scratch = ByteBuffer.allocateDirect(16384);
        long ptr = MemoryUtil.memAddress(scratch);
        GLShims.glGetTextureImage(viewId, 0, GL_RGBA, GL_UNSIGNED_BYTE, -1, ptr);
        assertEquals(GLError.INVALID_VALUE, GLError.pop());
        GLShims.glGetTextureImage(viewId, 0, GL_RGBA, GL_UNSIGNED_BYTE, 16, 0L);
        assertEquals(GLError.INVALID_VALUE, GLError.pop());
        GLShims.glGetTextureImage(viewId, 0, GL_RGBA, GL_UNSIGNED_BYTE, 16, ptr);
        assertEquals(GLError.INVALID_OPERATION, GLError.pop());

        this.emulation.packAlignment = 4;
        this.emulation.packRowLength = 64;
        this.emulation.packSkipRows = 1;
        // 32 rows at rowStride 256 after one skipped row, last row 128 bytes.
        long packed = 32L * 256 + 128;
        assertEquals(packed, this.emulation.packedImageSize(
            32, 32, 1, GL_RGBA, GL_UNSIGNED_BYTE));
        GLShims.glGetTextureImage(viewId, 0, GL_RGBA, GL_UNSIGNED_BYTE,
            (int) packed - 1, ptr);
        assertEquals(GLError.INVALID_OPERATION, GLError.pop());
        GLShims.glGetTextureImage(viewId, 0, GL_RGBA, GL_UNSIGNED_BYTE,
            (int) packed, ptr);
        assertEquals(GLError.NO_ERROR, GLError.pop());

        this.emulation.packRowLength = 0;
        this.emulation.packSkipRows = 0;
        // Sub-image validation.
        GLShims.glGetTextureSubImage(viewId, 0, 0, 0, 0, 1, 1, 1,
            GL_RGBA, GL_UNSIGNED_BYTE, -1, ptr);
        assertEquals(GLError.INVALID_VALUE, GLError.pop());
        GLShims.glGetTextureSubImage(viewId, 0, 0, 0, 0, 1, 1, 1,
            GL_RGBA, GL_UNSIGNED_BYTE, 4, 0L);
        assertEquals(GLError.INVALID_VALUE, GLError.pop());
        GLShims.glGetTextureSubImage(viewId, 0, 0, 0, 0, 1, 1, 1,
            GL_RGBA, GL_UNSIGNED_BYTE, 3, ptr);
        assertEquals(GLError.INVALID_OPERATION, GLError.pop());
        GLShims.glGetTextureSubImage(viewId, 0, 32, 0, 0, 1, 1, 1,
            GL_RGBA, GL_UNSIGNED_BYTE, 4, ptr);
        assertEquals(GLError.INVALID_VALUE, GLError.pop());
        GLShims.glGetTextureSubImage(viewId, 0, 0, 0, 1, 1, 1, 1,
            GL_RGBA, GL_UNSIGNED_BYTE, 4, ptr);
        assertEquals(GLError.INVALID_VALUE, GLError.pop());
        GLShims.glGetTextureSubImage(viewId, 0, 0, 0, 0, 0, 1, 1,
            GL_RGBA, GL_UNSIGNED_BYTE, 0, ptr);
        assertEquals(GLError.NO_ERROR, GLError.pop());
        GLShims.glGetTextureSubImage(viewId, 0, 0, 0, 0, 1, 1, 1,
            GL_RGBA, GL_UNSIGNED_BYTE, 4, ptr);
        assertEquals(GLError.NO_ERROR, GLError.pop());

        // Typed sub-image path validates bounds before touching the buffer.
        FloatBuffer sub = FloatBuffer.allocate(4);
        sub.put(0, 3.5f);
        GLShims.glGetTextureSubImage(viewId, 0, 0, 0, 0, 1, 1, 1,
            GL_RGBA, GL_FLOAT, sub);
        assertEquals(GLError.NO_ERROR, GLError.pop());
        assertEquals(3.5f, sub.get(0), "device-less readback leaves destination untouched");
        GLShims.glGetTextureSubImage(viewId, 0, 33, 0, 0, 1, 1, 1,
            GL_RGBA, GL_FLOAT, sub);
        assertEquals(GLError.INVALID_VALUE, GLError.pop());
        assertEquals(3.5f, sub.get(0));
    }

    @Test
    void clearTexImageAndSubImageValidateRegionsAndData() {
        GLShims.glClearTexImage(9999, 0, GL_RGBA, GL_UNSIGNED_BYTE, (ByteBuffer) null);
        assertEquals(GLError.INVALID_VALUE, GLError.pop());
        GLShims.glClearTexSubImage(9999, 0, 0, 0, 0, 1, 1, 1,
            GL_RGBA, GL_UNSIGNED_BYTE, (ByteBuffer) null);
        assertEquals(GLError.INVALID_VALUE, GLError.pop());

        int undefined = GLShims.glCreateTextures(GL_TEXTURE_2D);
        GLShims.glClearTexImage(undefined, 0, GL_RGBA, GL_UNSIGNED_BYTE, (ByteBuffer) null);
        assertEquals(GLError.INVALID_OPERATION, GLError.pop());
        GLShims.glClearTexImage(undefined, 1, GL_RGBA, GL_UNSIGNED_BYTE, (ByteBuffer) null);
        assertEquals(GLError.INVALID_VALUE, GLError.pop());
        GLShims.glClearTexSubImage(undefined, 0, 0, 0, 0, 1, 1, 1,
            GL_RGBA, GL_UNSIGNED_BYTE, (ByteBuffer) null);
        assertEquals(GLError.INVALID_OPERATION, GLError.pop());

        CompatTexture closed = ownedTexture(
            GL_TEXTURE_2D, TextureFormat.RGBA8, 16, 16, 1, 1,
            GL_RGBA8, GLFormatMap.NATIVE_RGBA8);
        closed.texture.close();
        GLShims.glClearTexImage(closed.id, 0, GL_RGBA, GL_UNSIGNED_BYTE, (ByteBuffer) null);
        assertEquals(GLError.INVALID_OPERATION, GLError.pop());

        GlTestSupport.TestTexture engine =
            GlTestSupport.engineTexture(TextureFormat.RGBA8, 64, 64, 1, 4);
        this.engineTextures.add(engine);
        int rootId = engine.glId();
        int viewId = GLShims.glCreateTextures(GL_TEXTURE_2D);
        GLShims.glTextureView(viewId, GL_TEXTURE_2D, rootId, GL_RGBA8, 1, 2, 0, 1);
        assertEquals(GLError.NO_ERROR, GLError.pop());

        GLShims.glClearTexImage(viewId, 0, GL_RGBA, GL_UNSIGNED_BYTE, (ByteBuffer) null);
        assertEquals(GLError.NO_ERROR, GLError.pop());
        GLShims.glClearTexImage(viewId, 2, GL_RGBA, GL_UNSIGNED_BYTE, (ByteBuffer) null);
        assertEquals(GLError.INVALID_VALUE, GLError.pop());
        GLShims.glClearTexImage(viewId, 0, GL_RGBA, GL_UNSIGNED_BYTE,
            ByteBuffer.allocate(3));
        assertEquals(GLError.INVALID_VALUE, GLError.pop());
        GLShims.glClearTexImage(viewId, 0, GL_RGBA, GL_UNSIGNED_BYTE,
            ByteBuffer.allocate(4));
        assertEquals(GLError.NO_ERROR, GLError.pop());

        GLShims.glClearTexSubImage(viewId, 0, 0, 0, 0, 32, 32, 1,
            GL_RGBA, GL_UNSIGNED_BYTE, (ByteBuffer) null);
        assertEquals(GLError.NO_ERROR, GLError.pop());
        GLShims.glClearTexSubImage(viewId, 0, 0, 0, 0, 33, 32, 1,
            GL_RGBA, GL_UNSIGNED_BYTE, (ByteBuffer) null);
        assertEquals(GLError.INVALID_VALUE, GLError.pop());
        GLShims.glClearTexSubImage(viewId, 0, -1, 0, 0, 1, 1, 1,
            GL_RGBA, GL_UNSIGNED_BYTE, (ByteBuffer) null);
        assertEquals(GLError.INVALID_VALUE, GLError.pop());
        GLShims.glClearTexSubImage(viewId, 0, 0, 0, 0, -1, 1, 1,
            GL_RGBA, GL_UNSIGNED_BYTE, (ByteBuffer) null);
        assertEquals(GLError.INVALID_VALUE, GLError.pop());
        GLShims.glClearTexSubImage(viewId, 0, 0, 0, 1, 1, 1, 1,
            GL_RGBA, GL_UNSIGNED_BYTE, (ByteBuffer) null);
        assertEquals(GLError.INVALID_VALUE, GLError.pop());
        GLShims.glClearTexSubImage(viewId, 0, 0, 0, 1, 1, 1, 0,
            GL_RGBA, GL_UNSIGNED_BYTE, (ByteBuffer) null);
        assertEquals(GLError.NO_ERROR, GLError.pop(), "zero-size clear is a no-op");
        GLShims.glClearTexSubImage(viewId, 0, 0, 0, 0, 0, 1, 1,
            GL_RGBA, GL_UNSIGNED_BYTE, (ByteBuffer) null);
        assertEquals(GLError.NO_ERROR, GLError.pop());
        GLShims.glClearTexSubImage(viewId, 0, 0, 0, 0, 1, 1, 1,
            GL_RGBA, GL_UNSIGNED_BYTE, ByteBuffer.allocate(3));
        assertEquals(GLError.INVALID_VALUE, GLError.pop());
        GLShims.glClearTexSubImage(viewId, 0, 0, 0, 0, 1, 1, 1,
            GL_RGBA, GL_UNSIGNED_BYTE, ByteBuffer.allocate(4));
        assertEquals(GLError.NO_ERROR, GLError.pop());

        // 3D mip depth validation uses the mip-shifted depth.
        CompatTexture volume = ownedTexture(
            GL_TEXTURE_3D, TextureFormat.RGBA8, 32, 16, 8, 4,
            GL_RGBA8, GLFormatMap.NATIVE_RGBA8);
        GLShims.glClearTexSubImage(volume.id, 2, 0, 0, 1, 1, 1, 1,
            GL_RGBA, GL_UNSIGNED_BYTE, (ByteBuffer) null);
        assertEquals(GLError.NO_ERROR, GLError.pop());
        GLShims.glClearTexSubImage(volume.id, 2, 0, 0, 2, 1, 1, 1,
            GL_RGBA, GL_UNSIGNED_BYTE, (ByteBuffer) null);
        assertEquals(GLError.INVALID_VALUE, GLError.pop());
        GLShims.glClearTexSubImage(volume.id, 2, 0, 0, 1, 1, 1, 2,
            GL_RGBA, GL_UNSIGNED_BYTE, (ByteBuffer) null);
        assertEquals(GLError.INVALID_VALUE, GLError.pop());
        GLShims.glClearTexSubImage(volume.id, 2, 8, 0, 0, 1, 1, 1,
            GL_RGBA, GL_UNSIGNED_BYTE, (ByteBuffer) null);
        assertEquals(GLError.INVALID_VALUE, GLError.pop());
        GLShims.glClearTexSubImage(volume.id, 2, 7, 3, 0, 1, 1, 1,
            GL_RGBA, GL_UNSIGNED_BYTE, (ByteBuffer) null);
        assertEquals(GLError.NO_ERROR, GLError.pop());

        // Array layers are unchanged by mip level.
        CompatTexture array = ownedTexture(
            GL_TEXTURE_2D_ARRAY, TextureFormat.RGBA8, 16, 16, 4, 2,
            GL_RGBA8, GLFormatMap.NATIVE_RGBA8);
        GLShims.glClearTexSubImage(array.id, 1, 0, 0, 3, 1, 1, 1,
            GL_RGBA, GL_UNSIGNED_BYTE, (ByteBuffer) null);
        assertEquals(GLError.NO_ERROR, GLError.pop());
        GLShims.glClearTexSubImage(array.id, 1, 0, 0, 3, 1, 1, 2,
            GL_RGBA, GL_UNSIGNED_BYTE, (ByteBuffer) null);
        assertEquals(GLError.INVALID_VALUE, GLError.pop());
    }

    @Test
    void copyImageSubDataValidatesFormatsBoundsAndSkipsUnsupportedLayouts() {
        GLShims.glCopyImageSubData(9999, GL_TEXTURE_2D, 0, 0, 0, 0,
            8888, GL_TEXTURE_2D, 0, 0, 0, 0, 1, 1, 1);
        assertEquals(GLError.INVALID_VALUE, GLError.pop());

        GlTestSupport.TestTexture rgbaEngine =
            GlTestSupport.engineTexture(TextureFormat.RGBA8, 64, 64, 1, 4);
        GlTestSupport.TestTexture redEngine =
            GlTestSupport.engineTexture(TextureFormat.RED8, 64, 64, 1, 4);
        this.engineTextures.add(rgbaEngine);
        this.engineTextures.add(redEngine);
        int src = rgbaEngine.glId();
        int red = redEngine.glId();

        int undefined = GLShims.glCreateTextures(GL_TEXTURE_2D);
        GLShims.glCopyImageSubData(src, GL_TEXTURE_2D, 0, 0, 0, 0,
            undefined, GL_TEXTURE_2D, 0, 0, 0, 0, 1, 1, 1);
        assertEquals(GLError.INVALID_OPERATION, GLError.pop());
        GLShims.glCopyImageSubData(undefined, GL_TEXTURE_2D, 0, 0, 0, 0,
            src, GL_TEXTURE_2D, 0, 0, 0, 0, 1, 1, 1);
        assertEquals(GLError.INVALID_OPERATION, GLError.pop());

        GLShims.glCopyImageSubData(src, GL_TEXTURE_2D, 4, 0, 0, 0,
            src, GL_TEXTURE_2D, 0, 0, 0, 0, 1, 1, 1);
        assertEquals(GLError.INVALID_VALUE, GLError.pop());
        GLShims.glCopyImageSubData(src, GL_TEXTURE_2D, 0, 0, 0, 0,
            src, GL_TEXTURE_2D, 4, 0, 0, 0, 1, 1, 1);
        assertEquals(GLError.INVALID_VALUE, GLError.pop());
        GLShims.glCopyImageSubData(src, GL_TEXTURE_2D, 0, -1, 0, 0,
            src, GL_TEXTURE_2D, 0, 0, 0, 0, 1, 1, 1);
        assertEquals(GLError.INVALID_VALUE, GLError.pop());
        GLShims.glCopyImageSubData(src, GL_TEXTURE_2D, 0, 0, 0, 0,
            src, GL_TEXTURE_2D, 0, 0, 0, 0, 65, 1, 1);
        assertEquals(GLError.INVALID_VALUE, GLError.pop());
        GLShims.glCopyImageSubData(src, GL_TEXTURE_2D, 0, 0, 0, 0,
            src, GL_TEXTURE_2D, 0, 0, 0, 0, 1, 1, 2);
        assertEquals(GLError.INVALID_VALUE, GLError.pop());

        // View absolute mip bounds: base mip 1 at level 0 is 32x32.
        int view = GLShims.glCreateTextures(GL_TEXTURE_2D);
        GLShims.glTextureView(view, GL_TEXTURE_2D, src, GL_RGBA8, 1, 2, 0, 1);
        assertEquals(GLError.NO_ERROR, GLError.pop());
        GLShims.glCopyImageSubData(view, GL_TEXTURE_2D, 0, 0, 0, 0,
            view, GL_TEXTURE_2D, 0, 0, 0, 0, 33, 1, 1);
        assertEquals(GLError.INVALID_VALUE, GLError.pop());
        GLShims.glCopyImageSubData(view, GL_TEXTURE_2D, 0, 0, 0, 0,
            view, GL_TEXTURE_2D, 0, 0, 0, 0, 32, 32, 1);
        assertEquals(GLError.NO_ERROR, GLError.pop());
        GLShims.glCopyImageSubData(view, GL_TEXTURE_2D, 1, 0, 0, 0,
            src, GL_TEXTURE_2D, 2, 0, 0, 0, 16, 16, 1);
        assertEquals(GLError.NO_ERROR, GLError.pop());

        // Zero-size copy returns before format mismatch checks.
        GLShims.glCopyImageSubData(src, GL_TEXTURE_2D, 0, 0, 0, 0,
            red, GL_TEXTURE_2D, 0, 0, 0, 0, 0, 1, 1);
        assertEquals(GLError.NO_ERROR, GLError.pop());
        // Native format mismatch raises INVALID_OPERATION.
        GLShims.glCopyImageSubData(src, GL_TEXTURE_2D, 0, 0, 0, 0,
            red, GL_TEXTURE_2D, 0, 0, 0, 0, 1, 1, 1);
        assertEquals(GLError.INVALID_OPERATION, GLError.pop());

        // Depth-aspect mismatch with identical native storage format.
        CompatTexture color = ownedTexture(
            GL_TEXTURE_2D, TextureFormat.RGBA8, 16, 16, 1, 1,
            GL_RGBA8, GLFormatMap.NATIVE_RGBA8);
        CompatTexture fakeDepth = ownedTexture(
            GL_TEXTURE_2D, TextureFormat.RGBA8, 16, 16, 1, 1,
            GL_RGBA8, GLFormatMap.NATIVE_RGBA8);
        fakeDepth.format = TextureFormat.DEPTH32;
        GLShims.glCopyImageSubData(color.id, GL_TEXTURE_2D, 0, 0, 0, 0,
            fakeDepth.id, GL_TEXTURE_2D, 0, 0, 0, 0, 1, 1, 1);
        assertEquals(GLError.INVALID_OPERATION, GLError.pop());

        // 3D/layered/nonzero-z/differing absolute mips warn and skip (no error).
        CompatTexture volumeA = ownedTexture(
            GL_TEXTURE_3D, TextureFormat.RGBA8, 8, 8, 4, 2,
            GL_RGBA8, GLFormatMap.NATIVE_RGBA8);
        CompatTexture volumeB = ownedTexture(
            GL_TEXTURE_3D, TextureFormat.RGBA8, 8, 8, 4, 2,
            GL_RGBA8, GLFormatMap.NATIVE_RGBA8);
        GLShims.glCopyImageSubData(volumeA.id, GL_TEXTURE_3D, 0, 0, 0, 0,
            volumeB.id, GL_TEXTURE_3D, 0, 0, 0, 0, 1, 1, 1);
        assertEquals(GLError.NO_ERROR, GLError.pop());

        CompatTexture volumeRed = ownedTexture(
            GL_TEXTURE_3D, TextureFormat.RED8, 8, 8, 4, 2,
            GL_RGBA8, GLFormatMap.NATIVE_RED8);
        GLShims.glCopyImageSubData(volumeA.id, GL_TEXTURE_3D, 0, 0, 0, 0,
            volumeRed.id, GL_TEXTURE_3D, 0, 0, 0, 0, 1, 1, 1);
        assertEquals(GLError.INVALID_OPERATION, GLError.pop(),
            "format check runs before unsupported-layout skip");

        CompatTexture arrayA = ownedTexture(
            GL_TEXTURE_2D_ARRAY, TextureFormat.RGBA8, 8, 8, 4, 2,
            GL_RGBA8, GLFormatMap.NATIVE_RGBA8);
        CompatTexture arrayB = ownedTexture(
            GL_TEXTURE_2D_ARRAY, TextureFormat.RGBA8, 8, 8, 4, 2,
            GL_RGBA8, GLFormatMap.NATIVE_RGBA8);
        GLShims.glCopyImageSubData(arrayA.id, GL_TEXTURE_2D_ARRAY, 0, 0, 0, 0,
            arrayB.id, GL_TEXTURE_2D_ARRAY, 0, 0, 0, 0, 1, 1, 2);
        assertEquals(GLError.NO_ERROR, GLError.pop());
        GLShims.glCopyImageSubData(arrayA.id, GL_TEXTURE_2D_ARRAY, 0, 0, 0, 1,
            arrayB.id, GL_TEXTURE_2D_ARRAY, 0, 0, 0, 1, 1, 1, 1);
        assertEquals(GLError.NO_ERROR, GLError.pop());

        // Same absolute mip level through a view vs root proceeds to copy.
        GLShims.glCopyImageSubData(view, GL_TEXTURE_2D, 0, 0, 0, 0,
            src, GL_TEXTURE_2D, 1, 0, 0, 0, 1, 1, 1);
        assertEquals(GLError.NO_ERROR, GLError.pop());
        // Differing absolute mip levels are warned and skipped.
        GLShims.glCopyImageSubData(view, GL_TEXTURE_2D, 0, 0, 0, 0,
            src, GL_TEXTURE_2D, 0, 0, 0, 0, 1, 1, 1);
        assertEquals(GLError.NO_ERROR, GLError.pop());
    }

    @Test
    void generateMipmapValidatesTextureAndViews() {
        this.emulation.generateMipmap(9999);
        assertEquals(GLError.INVALID_VALUE, GLError.pop());

        GlTestSupport.TestTexture engine =
            GlTestSupport.engineTexture(TextureFormat.RGBA8, 64, 64, 1, 4);
        this.engineTextures.add(engine);
        int view = GLShims.glCreateTextures(GL_TEXTURE_2D);
        GLShims.glTextureView(view, GL_TEXTURE_2D, engine.glId(), GL_RGBA8, 0, 2, 0, 1);
        GLShims.glGenerateTextureMipmap(view);
        assertEquals(GLError.INVALID_OPERATION, GLError.pop());

        GLShims.glGenerateTextureMipmap(engine.glId());
        assertEquals(GLError.NO_ERROR, GLError.pop());

        int undefined = GLShims.glCreateTextures(GL_TEXTURE_2D);
        GLShims.glGenerateTextureMipmap(undefined);
        assertEquals(GLError.NO_ERROR, GLError.pop());
    }

    private CompatTexture ownedTexture(
        int target, TextureFormat format, int width, int height, int depth, int mipLevels,
        int glInternalFormat, int nativeFormat) {
        int id = this.emulation.genTexture();
        CompatTexture texture = this.emulation.resolveTexture(id);
        GlTestSupport.TestTexture storage =
            new GlTestSupport.TestTexture(0, format, width, height, depth, mipLevels);
        texture.texture = storage;
        texture.format = format;
        texture.glInternalFormat = glInternalFormat;
        texture.nativeFormat = nativeFormat;
        texture.deviceBytesPerPixel = GLFormatMap.deviceBytesPerPixel(format);
        texture.width = width;
        texture.height = height;
        texture.depth = depth;
        texture.mipLevels = mipLevels;
        texture.defined = true;
        texture.highestDefinedLevel = mipLevels - 1;
        texture.textureTarget = target;
        texture.is3D = target == GL_TEXTURE_3D;
        texture.is1D = target == GL_TEXTURE_1D || target == GL_TEXTURE_1D_ARRAY;
        texture.cube = target == GL_TEXTURE_CUBE_MAP || target == GL_TEXTURE_CUBE_MAP_ARRAY;
        return texture;
    }
}
