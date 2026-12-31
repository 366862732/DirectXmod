package com.xgdt.dx11.glcompat;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import com.xgdt.dx11.glcompat.backend.GLFormatMap;
import com.xgdt.dx11.glcompat.state.GLError;
import java.nio.ByteBuffer;
import org.junit.jupiter.api.Test;

/** Error queue semantics and pixel format translation. */
class GLErrorAndFormatTest {
    @Test
    void errorQueuePopsInOrderAndDefaultsToNoError() {
        GLError.clear();
        assertEquals(GLError.NO_ERROR, GLError.pop());
        GLError.raise(GLError.INVALID_ENUM);
        GLError.raise(GLError.INVALID_OPERATION);
        assertEquals(GLError.INVALID_ENUM, GLError.pop());
        assertEquals(GLError.INVALID_OPERATION, GLError.pop());
        assertEquals(GLError.NO_ERROR, GLError.pop());
        GLError.clear();
    }

    @Test
    void errorQueueIsCapped() {
        GLError.clear();
        for (int i = 0; i < 500; ++i) {
            GLError.raise(GLError.INVALID_VALUE);
        }
        for (int i = 0; i < 500; ++i) {
            GLError.pop();  // queue holds at most CAP; tail pops return NO_ERROR
        }
        assertEquals(GLError.NO_ERROR, GLError.pop());
        GLError.clear();
    }

    @Test
    void deviceFormatsMapOntoTheFourSupportedTargets() {
        assertEquals(com.mojang.blaze3d.textures.TextureFormat.RGBA8,
            GLFormatMap.deviceFormat(GLFormatMap.GL_RGBA8));
        assertEquals(com.mojang.blaze3d.textures.TextureFormat.RGBA8,
            GLFormatMap.deviceFormat(GLFormatMap.GL_RGBA16F), "float formats approximate to RGBA8");
        assertEquals(com.mojang.blaze3d.textures.TextureFormat.RED8,
            GLFormatMap.deviceFormat(GLFormatMap.GL_R8));
        assertEquals(com.mojang.blaze3d.textures.TextureFormat.DEPTH32,
            GLFormatMap.deviceFormat(GLFormatMap.GL_DEPTH_COMPONENT24));
        assertEquals(null, GLFormatMap.deviceFormat(0x1234), "unknown formats rejected");
    }

    @Test
    void wideAuxiliaryColorTargetsAreAccepted() {
        // Shader packs choose these for their render targets; rejecting them
        // made the shader layer report an incomplete framebuffer and disable
        // the pack.
        assertEquals(com.mojang.blaze3d.textures.TextureFormat.RGBA8,
            GLFormatMap.deviceFormat(GLFormatMap.GL_RGB16));
        assertEquals(com.mojang.blaze3d.textures.TextureFormat.RGBA8,
            GLFormatMap.deviceFormat(GLFormatMap.GL_RGB8_SNORM));
        assertEquals(com.mojang.blaze3d.textures.TextureFormat.RGBA8,
            GLFormatMap.deviceFormat(GLFormatMap.GL_RGBA8_SNORM));
        assertEquals(GLFormatMap.KIND_RGB, GLFormatMap.uploadKind(GLFormatMap.GL_RGB16));
        assertEquals(6, GLFormatMap.clientBytesPerPixel(
            GLFormatMap.GL_UNSIGNED_SHORT, GLFormatMap.uploadKind(GLFormatMap.GL_RGB16)));
        assertEquals(GLFormatMap.KIND_RGB,
            GLFormatMap.uploadKind(GLFormatMap.GL_RGB8_SNORM));
        assertEquals(GLFormatMap.KIND_RGBA,
            GLFormatMap.uploadKind(GLFormatMap.GL_RGBA8_SNORM));
        org.junit.jupiter.api.Assertions.assertFalse(
            GLFormatMap.isPrecisionLoss(GLFormatMap.GL_RGB16),
            "RGBA16 now has a real native format");
    }

    @Test
    void wideAndSignedFormatsUseRealNativeStorage() {
        assertEquals(GLFormatMap.NATIVE_RGBA16, GLFormatMap.nativeFormatOrdinal(GLFormatMap.GL_RGBA16));
        assertEquals(8, GLFormatMap.deviceBytesPerPixel(GLFormatMap.GL_RGBA16));
        assertEquals(GLFormatMap.NATIVE_RGBA16, GLFormatMap.nativeFormatOrdinal(GLFormatMap.GL_RGB16),
            "RGB16 is promoted to RGBA16 storage");
        assertEquals(GLFormatMap.NATIVE_RG16F, GLFormatMap.nativeFormatOrdinal(GLFormatMap.GL_RG16F));
        assertEquals(4, GLFormatMap.deviceBytesPerPixel(GLFormatMap.GL_RG16F));
        assertEquals(GLFormatMap.NATIVE_RGBA16F, GLFormatMap.nativeFormatOrdinal(GLFormatMap.GL_RGBA16F));
        assertEquals(GLFormatMap.NATIVE_RGBA16F, GLFormatMap.nativeFormatOrdinal(GLFormatMap.GL_RGB16F),
            "RGB16F is promoted to RGBA16F storage");
        assertEquals(8, GLFormatMap.deviceBytesPerPixel(GLFormatMap.GL_RGB16F));
        assertEquals(GLFormatMap.NATIVE_RG32F, GLFormatMap.nativeFormatOrdinal(GLFormatMap.GL_RG32F));
        assertEquals(8, GLFormatMap.deviceBytesPerPixel(GLFormatMap.GL_RG32F));
        assertEquals(GLFormatMap.NATIVE_RGBA32F, GLFormatMap.nativeFormatOrdinal(GLFormatMap.GL_RGB32F));
        assertEquals(16, GLFormatMap.deviceBytesPerPixel(GLFormatMap.GL_RGB32F));
        assertEquals(GLFormatMap.NATIVE_R16F, GLFormatMap.nativeFormatOrdinal(GLFormatMap.GL_R16F));
        assertEquals(2, GLFormatMap.deviceBytesPerPixel(GLFormatMap.GL_R16F));
        assertEquals(GLFormatMap.NATIVE_RGBA8_SNORM,
            GLFormatMap.nativeFormatOrdinal(GLFormatMap.GL_RGB8_SNORM),
            "RGB8_SNORM is promoted to RGBA8_SNORM storage");
        assertEquals(GLFormatMap.NATIVE_RG8, GLFormatMap.nativeFormatOrdinal(GLFormatMap.GL_RG8));
        assertEquals(2, GLFormatMap.deviceBytesPerPixel(GLFormatMap.GL_RG8));
        assertEquals(GLFormatMap.NATIVE_R16_SNORM,
            GLFormatMap.nativeFormatOrdinal(GLFormatMap.GL_R16_SNORM));
        assertEquals(GLFormatMap.NATIVE_RGBA16_SNORM,
            GLFormatMap.nativeFormatOrdinal(GLFormatMap.GL_RGBA16_SNORM));
        assertEquals(GLFormatMap.NATIVE_RGBA16_SNORM,
            GLFormatMap.nativeFormatOrdinal(GLFormatMap.GL_RGB16_SNORM),
            "RGB16_SNORM is promoted to RGBA16_SNORM storage");
        assertEquals(8, GLFormatMap.deviceBytesPerPixel(GLFormatMap.GL_RGB16_SNORM));
        assertEquals(8, GLFormatMap.deviceBytesPerPixel(GLFormatMap.GL_RGBA16_SNORM));
        assertEquals(GLFormatMap.KIND_RG, GLFormatMap.uploadKind(GLFormatMap.GL_RG16F));
        assertEquals(GLFormatMap.GL_RGBA16,
            GLFormatMap.glInternalFormat(GLFormatMap.NATIVE_RGBA16));
        assertFalse(GLFormatMap.isPrecisionLoss(GLFormatMap.GL_RGBA16F));
        assertFalse(GLFormatMap.isPrecisionLoss(GLFormatMap.GL_RGB8_SNORM));
    }

    @Test
    void srgbFormatsUseTypelessNativeStorageAndRawBytes() {
        // GL stores sRGB texels raw and only applies the transfer function when
        // sampling or rendering; the native resource must therefore keep the
        // same bytes and select the sRGB view per pass.
        assertEquals(com.mojang.blaze3d.textures.TextureFormat.RGBA8,
            GLFormatMap.deviceFormat(GLFormatMap.GL_SRGB8_ALPHA8));
        assertEquals(GLFormatMap.NATIVE_SRGB8,
            GLFormatMap.nativeFormatOrdinal(GLFormatMap.GL_SRGB8));
        assertEquals(GLFormatMap.NATIVE_SRGB8,
            GLFormatMap.nativeFormatOrdinal(GLFormatMap.GL_SRGB8_ALPHA8));
        assertEquals(4, GLFormatMap.deviceBytesPerPixel(GLFormatMap.GL_SRGB8_ALPHA8));
        assertEquals(GLFormatMap.KIND_RGB, GLFormatMap.uploadKind(GLFormatMap.GL_SRGB8));
        assertEquals(GLFormatMap.KIND_RGBA, GLFormatMap.uploadKind(GLFormatMap.GL_SRGB8_ALPHA8));
        assertEquals(GLFormatMap.GL_SRGB8_ALPHA8,
            GLFormatMap.glInternalFormat(GLFormatMap.NATIVE_SRGB8));
        assertEquals(8, GLFormatMap.channelBits(GLFormatMap.NATIVE_SRGB8, 0));
        assertEquals(8, GLFormatMap.channelBits(GLFormatMap.NATIVE_SRGB8, 3));
        assertFalse(GLFormatMap.isPrecisionLoss(GLFormatMap.GL_SRGB8_ALPHA8));

        ByteBuffer source = ByteBuffer.allocate(4);
        source.put((byte) 10).put((byte) 20).put((byte) 30).put((byte) 40).position(0);
        ByteBuffer device = ByteBuffer.allocate(4);
        GLFormatMap.convertRow(source, device, 1, GLFormatMap.GL_UNSIGNED_BYTE,
            GLFormatMap.KIND_RGBA, com.mojang.blaze3d.textures.TextureFormat.RGBA8,
            GLFormatMap.NATIVE_SRGB8);
        device.position(0);
        assertEquals(10, device.get() & 0xFF);
        assertEquals(20, device.get() & 0xFF);
        assertEquals(30, device.get() & 0xFF);
        assertEquals(40, device.get() & 0xFF);
    }

    @Test
    void rgba16UploadWritesLittleEndianUnorm16() {
        ByteBuffer source = ByteBuffer.allocate(4);
        source.put((byte) 0).put((byte) 128).put((byte) 255).put((byte) 255).position(0);
        ByteBuffer device = ByteBuffer.allocate(8).order(java.nio.ByteOrder.LITTLE_ENDIAN);
        GLFormatMap.convertRow(source, device, 1, GLFormatMap.GL_UNSIGNED_BYTE,
            GLFormatMap.KIND_RGBA, com.mojang.blaze3d.textures.TextureFormat.RGBA8,
            GLFormatMap.NATIVE_RGBA16);
        device.position(0);
        assertEquals(0, device.getShort() & 0xFFFF);
        assertEquals(32896, device.getShort() & 0xFFFF);
        assertEquals(65535, device.getShort() & 0xFFFF);
        assertEquals(65535, device.getShort() & 0xFFFF);
    }

    @Test
    void volumeFormatsKeepRealStorage() {
        // A pack can bind a 64^3 R8 volume as an integer image and a 3D
        // RGBA16F light volume as a sampled texture. Both must keep their real
        // storage; a RED8I/RGBA8 approximation silently breaks the pack.
        assertEquals(GLFormatMap.NATIVE_R8UI,
            GLFormatMap.nativeFormatOrdinal(GLFormatMap.GL_R8UI));
        assertEquals(1, GLFormatMap.deviceBytesPerPixel(GLFormatMap.GL_R8UI));
        assertEquals(GLFormatMap.KIND_RED, GLFormatMap.uploadKind(GLFormatMap.GL_R8UI));
        assertEquals(GLFormatMap.GL_R8UI,
            GLFormatMap.glInternalFormat(GLFormatMap.NATIVE_R8UI));
        assertEquals(GLFormatMap.NATIVE_RGBA16F,
            GLFormatMap.nativeFormatOrdinal(GLFormatMap.GL_RGBA16F));
        assertEquals(8, GLFormatMap.deviceBytesPerPixel(GLFormatMap.GL_RGBA16F),
            "a 3D colortex volume needs its real 8-byte texels");
        assertEquals(GLFormatMap.NATIVE_R8UI,
            GLFormatMap.nativeFormatOrdinal(GLFormatMap.GL_R8UI));
    }

    @Test
    void rgba32uiTexelBufferFormatKeepsRaw32BitStorage() {
        assertEquals(com.mojang.blaze3d.textures.TextureFormat.RGBA8,
            GLFormatMap.deviceFormat(GLFormatMap.GL_RGBA32UI));
        assertEquals(GLFormatMap.NATIVE_RGBA32UI,
            GLFormatMap.nativeFormatOrdinal(GLFormatMap.GL_RGBA32UI));
        assertEquals(16, GLFormatMap.deviceBytesPerPixel(GLFormatMap.GL_RGBA32UI));
        assertEquals(GLFormatMap.GL_RGBA32UI,
            GLFormatMap.glInternalFormat(GLFormatMap.NATIVE_RGBA32UI));
        assertEquals(32, GLFormatMap.channelBits(GLFormatMap.NATIVE_RGBA32UI, 0));
        assertEquals(32, GLFormatMap.channelBits(GLFormatMap.NATIVE_RGBA32UI, 3));

        ByteBuffer source = ByteBuffer.allocate(16).order(java.nio.ByteOrder.LITTLE_ENDIAN);
        source.putInt(0xFFFFFFFF).putInt(0x80000000).putInt(0x7FFFFFFF).putInt(0).position(0);
        ByteBuffer device = ByteBuffer.allocate(16).order(java.nio.ByteOrder.LITTLE_ENDIAN);
        GLFormatMap.convertRow(source, device, 1, GLFormatMap.GL_UNSIGNED_INT,
            GLFormatMap.KIND_RGBA, com.mojang.blaze3d.textures.TextureFormat.RGBA8,
            GLFormatMap.NATIVE_RGBA32UI);
        device.position(0);
        assertEquals(0xFFFFFFFF, device.getInt());
        assertEquals(0x80000000, device.getInt());
        assertEquals(0x7FFFFFFF, device.getInt());
        assertEquals(0, device.getInt());
    }

    @Test
    void rg32uiTargetKeepsRaw32BitStorage() {
        assertEquals(com.mojang.blaze3d.textures.TextureFormat.RGBA8,
            GLFormatMap.deviceFormat(GLFormatMap.GL_RG32UI));
        assertEquals(GLFormatMap.NATIVE_RG32UI,
            GLFormatMap.nativeFormatOrdinal(GLFormatMap.GL_RG32UI));
        assertEquals(8, GLFormatMap.deviceBytesPerPixel(GLFormatMap.GL_RG32UI));
        assertEquals(GLFormatMap.GL_RG32UI,
            GLFormatMap.glInternalFormat(GLFormatMap.NATIVE_RG32UI));
        assertEquals(32, GLFormatMap.channelBits(GLFormatMap.NATIVE_RG32UI, 0));
        assertEquals(32, GLFormatMap.channelBits(GLFormatMap.NATIVE_RG32UI, 1));
        assertEquals(0, GLFormatMap.channelBits(GLFormatMap.NATIVE_RG32UI, 2));
        assertEquals(GLFormatMap.KIND_RG, GLFormatMap.uploadKind(GLFormatMap.GL_RG32UI));

        ByteBuffer source = ByteBuffer.allocate(8).order(java.nio.ByteOrder.LITTLE_ENDIAN);
        source.putInt(0xFFFFFFFF).putInt(0x80000000).position(0);
        ByteBuffer device = ByteBuffer.allocate(8).order(java.nio.ByteOrder.LITTLE_ENDIAN);
        GLFormatMap.convertRow(source, device, 1, GLFormatMap.GL_UNSIGNED_INT,
            GLFormatMap.KIND_RG, com.mojang.blaze3d.textures.TextureFormat.RGBA8,
            GLFormatMap.NATIVE_RG32UI);
        device.position(0);
        assertEquals(0xFFFFFFFF, device.getInt());
        assertEquals(0x80000000, device.getInt());
    }

    @Test
    void r8uiUploadPassesBytesThroughUnchanged() {
        ByteBuffer source = ByteBuffer.allocate(4);
        source.put((byte) 1).put((byte) 128).put((byte) 200).put((byte) 255).position(0);
        ByteBuffer device = ByteBuffer.allocate(4);
        GLFormatMap.convertRow(source, device, 4, GLFormatMap.GL_UNSIGNED_BYTE,
            GLFormatMap.KIND_RED, com.mojang.blaze3d.textures.TextureFormat.RED8I,
            GLFormatMap.NATIVE_R8UI);
        device.position(0);
        assertEquals(1, device.get() & 0xFF);
        assertEquals(128, device.get() & 0xFF);
        assertEquals(200, device.get() & 0xFF);
        assertEquals(255, device.get() & 0xFF);
    }

    @Test
    void rgb16UploadPromotesAlphaToOne() {
        ByteBuffer source = ByteBuffer.allocate(6);
        source.putShort((short) 0xFFFF).putShort((short) 0x8000).putShort((short) 0).position(0);
        ByteBuffer device = ByteBuffer.allocate(8).order(java.nio.ByteOrder.LITTLE_ENDIAN);
        GLFormatMap.convertRow(source, device, 1, GLFormatMap.GL_UNSIGNED_SHORT,
            GLFormatMap.KIND_RGB, com.mojang.blaze3d.textures.TextureFormat.RGBA8,
            GLFormatMap.NATIVE_RGBA16);
        device.position(0);
        assertEquals(65535, device.getShort() & 0xFFFF);
        assertEquals(32768, device.getShort() & 0xFFFF);
        assertEquals(0, device.getShort() & 0xFFFF);
        assertEquals(65535, device.getShort() & 0xFFFF, "promoted alpha is opaque");
    }

    @Test
    void rg16fUploadWritesHalfFloats() {
        ByteBuffer source = ByteBuffer.allocate(8).order(java.nio.ByteOrder.LITTLE_ENDIAN);
        source.putFloat(1.0f).putFloat(-2.0f).position(0);
        ByteBuffer device = ByteBuffer.allocate(4).order(java.nio.ByteOrder.LITTLE_ENDIAN);
        GLFormatMap.convertRow(source, device, 1, GLFormatMap.GL_FLOAT,
            GLFormatMap.KIND_RG, com.mojang.blaze3d.textures.TextureFormat.RGBA8,
            GLFormatMap.NATIVE_RG16F);
        device.position(0);
        assertEquals(0x3C00, device.getShort() & 0xFFFF);
        assertEquals(0xC000, device.getShort() & 0xFFFF);
    }

    @Test
    void rgba8SnormUploadWritesSignedBytes() {
        ByteBuffer source = ByteBuffer.allocate(16).order(java.nio.ByteOrder.LITTLE_ENDIAN);
        source.putFloat(-1.0f).putFloat(0.0f).putFloat(1.0f).putFloat(0.5f).position(0);
        ByteBuffer device = ByteBuffer.allocate(4);
        GLFormatMap.convertRow(source, device, 1, GLFormatMap.GL_FLOAT,
            GLFormatMap.KIND_RGBA, com.mojang.blaze3d.textures.TextureFormat.RGBA8,
            GLFormatMap.NATIVE_RGBA8_SNORM);
        device.position(0);
        assertEquals((byte) -127, device.get());
        assertEquals((byte) 0, device.get());
        assertEquals((byte) 127, device.get());
        assertEquals((byte) 64, device.get());
    }

    @Test
    void floatToHalfRoundTripsCommonValues() {
        for (float value : new float[] {0.0f, 1.0f, -1.0f, 0.5f, -2.0f, 65504.0f, 0.0001f}) {
            short half = GLFormatMap.floatToHalf(value);
            assertEquals(value, GLFormatMap.floatFromHalf(half), Math.abs(value) * 1e-3f + 1e-7f);
        }
        assertEquals(0x3C00, GLFormatMap.floatToHalf(1.0f) & 0xFFFF);
        assertEquals(0xC000, GLFormatMap.floatToHalf(-2.0f) & 0xFFFF);
        assertEquals(0x7C00, GLFormatMap.floatToHalf(Float.POSITIVE_INFINITY) & 0xFFFF);
    }

    @Test
    void r32fUsesItsOwnNativeOrdinalAndPixelSize() {
        assertEquals(com.mojang.blaze3d.textures.TextureFormat.RED8,
            GLFormatMap.deviceFormat(GLFormatMap.GL_R32F),
            "the engine-facing metadata is a single-channel color format");
        assertEquals(GLFormatMap.NATIVE_R32F,
            GLFormatMap.nativeFormatOrdinal(GLFormatMap.GL_R32F));
        assertEquals(4, GLFormatMap.deviceBytesPerPixel(GLFormatMap.GL_R32F));
        assertEquals(GLFormatMap.KIND_RED,
            GLFormatMap.uploadKind(GLFormatMap.GL_R32F));
    }

    @Test
    void rgb10a2UsesThePackedDxgiFormat() {
        assertEquals(com.mojang.blaze3d.textures.TextureFormat.RGBA8,
            GLFormatMap.deviceFormat(GLFormatMap.GL_RGB10_A2),
            "the engine-facing metadata is still a four-channel color format");
        assertEquals(GLFormatMap.NATIVE_RGB10A2,
            GLFormatMap.nativeFormatOrdinal(GLFormatMap.GL_RGB10_A2));
        assertEquals(4, GLFormatMap.deviceBytesPerPixel(GLFormatMap.GL_RGB10_A2));
        assertEquals(GLFormatMap.KIND_RGBA,
            GLFormatMap.uploadKind(GLFormatMap.GL_RGB10_A2));
        assertEquals(4, GLFormatMap.clientBytesPerPixel(
            GLFormatMap.GL_UNSIGNED_INT_2_10_10_10_REV, GLFormatMap.KIND_RGBA));
    }

    @Test
    void r11fG11fB10fUsesThePackedFloatDxgiFormat() {
        assertEquals(GLFormatMap.NATIVE_R11F_G11F_B10F,
            GLFormatMap.nativeFormatOrdinal(GLFormatMap.GL_R11F_G11F_B10F));
        assertEquals(4, GLFormatMap.deviceBytesPerPixel(GLFormatMap.GL_R11F_G11F_B10F));
        assertEquals(false, GLFormatMap.isPrecisionLoss(GLFormatMap.GL_R11F_G11F_B10F),
            "the native packed-float format stores the full precision");
        assertEquals(4, GLFormatMap.clientBytesPerPixel(
            GLFormatMap.GL_UNSIGNED_INT_10F_11F_11F_REV, GLFormatMap.KIND_RGB));
    }

    @Test
    void packedRgb10a2WordsPassThroughUnchanged() {
        int word = 0b11_1111111111_0000000001_1010101010;  // A=3 B=1 G=170 R=682
        ByteBuffer source = ByteBuffer.allocate(4).putInt(word).position(0);
        ByteBuffer device = ByteBuffer.allocate(4);
        GLFormatMap.convertRow(source, device, 1,
            GLFormatMap.GL_UNSIGNED_INT_2_10_10_10_REV, GLFormatMap.KIND_RGBA,
            com.mojang.blaze3d.textures.TextureFormat.RGBA8, GLFormatMap.NATIVE_RGB10A2);
        device.position(0);
        assertEquals(word, device.getInt());
    }

    @Test
    void floatUploadPacksIntoRgb10a2() {
        ByteBuffer source = ByteBuffer.allocate(4 * 4);
        source.putFloat(1.0f).putFloat(0.5f).putFloat(0.0f).putFloat(1.0f).position(0);
        ByteBuffer device = ByteBuffer.allocate(4);
        GLFormatMap.convertRow(source, device, 1, GLFormatMap.GL_FLOAT,
            GLFormatMap.KIND_RGBA, com.mojang.blaze3d.textures.TextureFormat.RGBA8,
            GLFormatMap.NATIVE_RGB10A2);
        device.position(0);
        int expected = 1023 | (512 << 10) | (0 << 20) | (3 << 30);
        assertEquals(expected, device.getInt());
    }

    @Test
    void r11fPackRoundTripsPrimaryColors() {
        ByteBuffer source = ByteBuffer.allocate(3 * 4);
        source.putFloat(1.0f).putFloat(0.5f).putFloat(1.0f).position(0);
        ByteBuffer device = ByteBuffer.allocate(4);
        GLFormatMap.convertRow(source, device, 1, GLFormatMap.GL_FLOAT,
            GLFormatMap.KIND_RGB, com.mojang.blaze3d.textures.TextureFormat.RGBA8,
            GLFormatMap.NATIVE_R11F_G11F_B10F);
        device.position(0);
        int word = device.getInt();
        assertEquals(1.0f, GLFormatMap.decodeUnsignedFloat(word & 0x7FF, 6, 5), 0.0f);
        assertEquals(0.5f, GLFormatMap.decodeUnsignedFloat((word >>> 11) & 0x7FF, 6, 5), 0.0f);
        assertEquals(1.0f, GLFormatMap.decodeUnsignedFloat((word >>> 22) & 0x3FF, 5, 5), 0.0f);
        assertEquals(15 << 6, word & 0x7FF, "1.0 uses exponent 15 and a zero mantissa");
    }

    @Test
    void packedR11fWordsPassThroughUnchanged() {
        int word = 0b1010101010_01010101010_10101010101;
        ByteBuffer source = ByteBuffer.allocate(4).putInt(word).position(0);
        ByteBuffer device = ByteBuffer.allocate(4);
        GLFormatMap.convertRow(source, device, 1,
            GLFormatMap.GL_UNSIGNED_INT_10F_11F_11F_REV, GLFormatMap.KIND_RGB,
            com.mojang.blaze3d.textures.TextureFormat.RGBA8,
            GLFormatMap.NATIVE_R11F_G11F_B10F);
        device.position(0);
        assertEquals(word, device.getInt());
    }

    @Test
    void r32fUploadKeepsExactFloats() {
        ByteBuffer source = ByteBuffer.allocate(2 * 4);
        source.putFloat(0.25f).putFloat(-3.5f).position(0);
        ByteBuffer device = ByteBuffer.allocate(2 * 4);
        GLFormatMap.convertRow(source, device, 2, GLFormatMap.GL_FLOAT,
            GLFormatMap.KIND_RED, com.mojang.blaze3d.textures.TextureFormat.RED8,
            GLFormatMap.NATIVE_R32F);
        device.position(0);
        assertEquals(0.25f, device.getFloat(), 0.0f);
        assertEquals(-3.5f, device.getFloat(), 0.0f);
    }

    @Test
    void red8UploadWritesOneBytePerPixel() {
        ByteBuffer source = ByteBuffer.allocate(2);
        source.put((byte) 0x40).put((byte) 0x80).position(0);
        ByteBuffer device = ByteBuffer.allocate(2);
        GLFormatMap.convertRow(source, device, 2, GLFormatMap.GL_UNSIGNED_BYTE,
            GLFormatMap.KIND_RED, com.mojang.blaze3d.textures.TextureFormat.RED8);
        device.position(0);
        assertEquals((byte) 0x40, device.get());
        assertEquals((byte) 0x80, device.get());
    }

    @Test
    void clientBytesPerPixelMatchesKindAndType() {
        assertEquals(4, GLFormatMap.clientBytesPerPixel(GLFormatMap.GL_UNSIGNED_BYTE, GLFormatMap.KIND_RGBA));
        assertEquals(3, GLFormatMap.clientBytesPerPixel(GLFormatMap.GL_UNSIGNED_BYTE, GLFormatMap.KIND_RGB));
        assertEquals(1, GLFormatMap.clientBytesPerPixel(GLFormatMap.GL_UNSIGNED_BYTE, GLFormatMap.KIND_RED));
        assertEquals(16, GLFormatMap.clientBytesPerPixel(GLFormatMap.GL_FLOAT, GLFormatMap.KIND_RGBA));
        assertEquals(6, GLFormatMap.clientBytesPerPixel(GLFormatMap.GL_HALF_FLOAT, GLFormatMap.KIND_RGB));
        assertEquals(4, GLFormatMap.clientBytesPerPixel(GLFormatMap.GL_FLOAT, GLFormatMap.KIND_DEPTH));
    }

    @Test
    void rgbaUploadRowPassesThrough() {
        ByteBuffer source = ByteBuffer.allocate(2 * 4);
        source.put((byte) 255).put((byte) 0).put((byte) 0).put((byte) 128);
        source.put((byte) 10).put((byte) 20).put((byte) 30).put((byte) 255);
        source.position(0);
        ByteBuffer device = ByteBuffer.allocate(2 * 4);
        GLFormatMap.convertRow(source, device, 2, GLFormatMap.GL_UNSIGNED_BYTE,
            GLFormatMap.KIND_RGBA, com.mojang.blaze3d.textures.TextureFormat.RGBA8);
        device.position(0);
        assertEquals((byte) 255, device.get());
        assertEquals((byte) 0, device.get());
        assertEquals((byte) 0, device.get());
        assertEquals((byte) 128, device.get());
        assertEquals((byte) 10, device.get());
    }

    @Test
    void rgbUploadExpandsWithOpaqueAlpha() {
        ByteBuffer source = ByteBuffer.allocate(2 * 3);
        source.put((byte) 1).put((byte) 2).put((byte) 3);
        source.put((byte) 4).put((byte) 5).put((byte) 6);
        source.position(0);
        ByteBuffer device = ByteBuffer.allocate(2 * 4);
        GLFormatMap.convertRow(source, device, 2, GLFormatMap.GL_UNSIGNED_BYTE,
            GLFormatMap.KIND_RGB, com.mojang.blaze3d.textures.TextureFormat.RGBA8);
        device.position(3);
        assertEquals((byte) 255, device.get(), "RGB expansion must produce alpha 255");
        device.position(4);
        assertEquals((byte) 4, device.get());
    }

    @Test
    void luminanceUploadReplicatesAcrossChannels() {
        ByteBuffer source = ByteBuffer.allocate(1);
        source.put((byte) 128).position(0);
        ByteBuffer device = ByteBuffer.allocate(4);
        GLFormatMap.convertRow(source, device, 1, GLFormatMap.GL_UNSIGNED_BYTE,
            GLFormatMap.KIND_LUMINANCE, com.mojang.blaze3d.textures.TextureFormat.RGBA8);
        device.position(0);
        assertEquals((byte) 128, device.get());
        assertEquals((byte) 128, device.get());
        assertEquals((byte) 128, device.get());
        assertEquals((byte) 255, device.get(), "luminance expansion sets alpha 255");
    }

    @Test
    void floatUploadConvertsToBytes() {
        ByteBuffer source = ByteBuffer.allocate(4);
        source.putFloat(1.0f).position(0);
        ByteBuffer device = ByteBuffer.allocate(4);
        GLFormatMap.convertRow(source, device, 1, GLFormatMap.GL_FLOAT,
            GLFormatMap.KIND_RED, com.mojang.blaze3d.textures.TextureFormat.RGBA8);
        device.position(0);
        assertEquals((byte) 255, device.get(), "1.0f must clamp to 255");
        assertEquals((byte) 0, device.get());
        assertEquals((byte) 0, device.get());
        assertEquals((byte) 255, device.get());
    }

    @Test
    void halfFloatDecodesExactly() {
        assertEquals(1.0f, GLFormatMap.floatFromHalf((short) 0x3C00), 1e-6);
        assertEquals(0.5f, GLFormatMap.floatFromHalf((short) 0x3800), 1e-6);
        assertEquals(2.0f, GLFormatMap.floatFromHalf((short) 0x4000), 1e-6);
        assertEquals(-1.0f, GLFormatMap.floatFromHalf((short) 0xBC00), 1e-6);
        assertEquals(0.0f, GLFormatMap.floatFromHalf((short) 0x0000), 1e-6);
    }
}
