package com.xgdt.dx11.glcompat.backend;

import com.mojang.blaze3d.textures.GpuTexture;
import com.mojang.blaze3d.textures.TextureFormat;
import com.xgdt.dx11.dx11.NativeFormatInfo;
import com.xgdt.dx11.glcompat.GlCompatLog;
import com.xgdt.dx11.glcompat.state.GLError;

/**
 * Maps OpenGL pixel formats onto the formats the D3D11 device exposes.
 *
 * <p>The vanilla {@link TextureFormat} enum covers RGBA8, RED8, RED8I and
 * DEPTH32. The compat layer additionally exposes R32F, RGB10_A2 and
 * R11F_G11F_B10F, which the native backend understands under their own
 * ordinals. Such a texture reports the closest vanilla enum for engine
 * metadata while {@link NativeFormatInfo} carries the real native format and
 * pixel size. RGB10_A2 and R11F_G11F_B10F are stored at their real packed
 * precision: losing those formats to an RGBA8 approximation made a shader
 * layer report an incomplete draw framebuffer and disable every shader
 * pack.</p>
 */
public final class GLFormatMap {
    // GL internal formats
    public static final int GL_RED = 0x1903;
    public static final int GL_RGB = 0x1907;
    public static final int GL_RGBA = 0x1908;
    public static final int GL_LUMINANCE = 0x1909;
    public static final int GL_LUMINANCE_ALPHA = 0x190A;
    public static final int GL_RG = 0x8227;
    public static final int GL_BGR = 0x80E0;
    public static final int GL_BGRA = 0x80E1;
    public static final int GL_DEPTH_COMPONENT = 0x1902;
    public static final int GL_DEPTH_COMPONENT16 = 0x81A5;
    public static final int GL_DEPTH_COMPONENT24 = 0x81A6;
    public static final int GL_DEPTH_COMPONENT32 = 0x81A7;
    public static final int GL_DEPTH_COMPONENT32F = 0x8CAC;
    public static final int GL_R8 = 0x8229;
    public static final int GL_R16 = 0x822A;
    public static final int GL_RG8 = 0x822B;
    public static final int GL_RG16 = 0x822C;
    public static final int GL_R16F = 0x822D;
    public static final int GL_R32F = 0x822E;
    public static final int GL_RG16F = 0x822F;
    public static final int GL_RG32F = 0x8230;
    public static final int GL_RGB8 = 0x8051;
    public static final int GL_RGBA8 = 0x8058;
    public static final int GL_RGB10_A2 = 0x8059;
    public static final int GL_RGB16 = 0x8054;
    public static final int GL_RGBA16 = 0x805B;
    public static final int GL_R8_SNORM = 0x8F94;
    public static final int GL_R8I = 0x8231;
    public static final int GL_R8UI = 0x8232;
    public static final int GL_RGBA8UI = 0x8D7C;
    public static final int GL_RGBA32UI = 0x8D70;
    public static final int GL_RG32UI = 0x823C;
    public static final int GL_RG8_SNORM = 0x8F95;
    public static final int GL_RGB8_SNORM = 0x8F96;
    public static final int GL_RGBA8_SNORM = 0x8F97;
    public static final int GL_R16_SNORM = 0x8F98;
    public static final int GL_RG16_SNORM = 0x8F99;
    public static final int GL_RGB16_SNORM = 0x8F9A;
    public static final int GL_RGBA16_SNORM = 0x8F9B;
    public static final int GL_SRGB8 = 0x8C41;
    public static final int GL_SRGB8_ALPHA8 = 0x8C43;
    public static final int GL_RGB16F = 0x881B;
    public static final int GL_RGBA16F = 0x881A;
    public static final int GL_RGB32F = 0x8815;
    public static final int GL_RGBA32F = 0x8814;
    public static final int GL_DEPTH24_STENCIL8 = 0x88F0;
    public static final int GL_DEPTH_STENCIL = 0x84F9;
    public static final int GL_R11F_G11F_B10F = 0x8C3A;
    // GL pixel types
    public static final int GL_UNSIGNED_BYTE = 0x1401;
    public static final int GL_BYTE = 0x1400;
    public static final int GL_UNSIGNED_SHORT = 0x1403;
    public static final int GL_SHORT = 0x1402;
    public static final int GL_UNSIGNED_INT = 0x1405;
    public static final int GL_INT = 0x1404;
    public static final int GL_FLOAT = 0x1406;
    public static final int GL_HALF_FLOAT = 0x140B;
    public static final int GL_DOUBLE = 0x140A;
    public static final int GL_UNSIGNED_INT_24_8 = 0x84FA;
    public static final int GL_UNSIGNED_INT_2_10_10_10_REV = 0x8368;
    public static final int GL_UNSIGNED_INT_10F_11F_11F_REV = 0x8C3B;
    // upload layout kinds
    public static final int KIND_RGBA = 0;
    public static final int KIND_RGB = 1;
    public static final int KIND_RED = 2;
    public static final int KIND_LUMINANCE = 3;
    public static final int KIND_LUMINANCE_ALPHA = 4;
    public static final int KIND_DEPTH = 5;
    public static final int KIND_RG = 6;
    public static final int KIND_BGR = 7;
    public static final int KIND_BGRA = 8;
    // native format ordinals (0-3 match TextureFormat.ordinal())
    public static final int NATIVE_RGBA8 = 0;
    public static final int NATIVE_RED8 = 1;
    public static final int NATIVE_RED8I = 2;
    public static final int NATIVE_DEPTH32 = 3;
    public static final int NATIVE_R32F = 4;
    public static final int NATIVE_RGB10A2 = 5;
    public static final int NATIVE_R11F_G11F_B10F = 6;
    public static final int NATIVE_RGBA16 = 7;
    public static final int NATIVE_RG16F = 8;
    public static final int NATIVE_RGBA16F = 9;
    public static final int NATIVE_RG32F = 10;
    public static final int NATIVE_RGBA32F = 11;
    public static final int NATIVE_R16F = 12;
    public static final int NATIVE_RG16 = 13;
    public static final int NATIVE_R16 = 14;
    public static final int NATIVE_RG8 = 15;
    public static final int NATIVE_RGBA8_SNORM = 16;
    public static final int NATIVE_R8_SNORM = 17;
    public static final int NATIVE_RG8_SNORM = 18;
    public static final int NATIVE_R16_SNORM = 19;
    public static final int NATIVE_RG16_SNORM = 20;
    public static final int NATIVE_RGBA16_SNORM = 21;
    public static final int NATIVE_R8UI = 22;
    /** D3D11 D24_UNORM_S8_UINT with R24_UNORM_X8_TYPELESS sampling. */
    public static final int NATIVE_DEPTH24S8 = 23;
    /** Typeless R8G8B8A8 with linear and sRGB views (GL_SRGB8[_ALPHA8]). */
    public static final int NATIVE_SRGB8 = 24;
    /** R8G8B8A8_UINT (GL_RGBA8UI; unsigned integer texel buffers). */
    public static final int NATIVE_RGBA8UI = 25;
    /** R32G32B32A32_UINT (GL_RGBA32UI; unsigned 32-bit integer texel buffers). */
    public static final int NATIVE_RGBA32UI = 26;
    /** R32G32_UINT (GL_RG32UI; two-component 32-bit unsigned integer target). */
    public static final int NATIVE_RG32UI = 27;
    /** R32_UINT (GL_R32UI; scalar 32-bit unsigned integer texel buffer). */
    public static final int NATIVE_R32UI = 28;
    /** R32G32B32A32_SINT (GL_RGBA32I; signed 32-bit integer texel buffer). */
    public static final int NATIVE_RGBA32I = 29;
    /** R32G32_SINT (GL_RG32I; 2x32-bit signed integer texel buffer). */
    public static final int NATIVE_RG32I = 30;
    /** R32_SINT (GL_R32I; scalar 32-bit signed integer texel buffer). */
    public static final int NATIVE_R32I = 31;

    private GLFormatMap() {
    }

    /**
     * The device texture format a GL internal format lands in, or null when
     * unsupported (an error is raised and the call degrades). This is the
     * engine-facing metadata; use {@link #nativeFormatOrdinal(int)} for the
     * real storage format.
     */
    public static TextureFormat deviceFormat(int internalFormat) {
        return switch (internalFormat) {
            case GL_RGB, GL_RGBA, GL_RGB8, GL_RGBA8, GL_RGBA8UI, GL_RGBA32UI, GL_RG32UI, GL_RGB10_A2,
                GL_SRGB8, GL_SRGB8_ALPHA8,
                GL_RGB16, GL_RGBA16, GL_RGB8_SNORM, GL_RGBA8_SNORM,
                GL_RGB16F, GL_RGBA16F, GL_RGB32F, GL_RGBA32F, GL_R11F_G11F_B10F,
                GL_RG8, GL_RG16, GL_RG16F, GL_RG32F,
                GL_RG8_SNORM, GL_RG16_SNORM,
                GL_RGB16_SNORM, GL_RGBA16_SNORM -> TextureFormat.RGBA8;
            case GL_R8, GL_R16, GL_R16F, GL_R16_SNORM, GL_R8_SNORM -> TextureFormat.RED8;
            // Integer single-channel textures have no vanilla enum of their
            // own; RED8I is the closest metadata (the native ordinal selects
            // the real signed/unsigned storage).
            case GL_R8I, GL_R8UI -> TextureFormat.RED8I;
            // R32F is a single-channel color format. RED8 is the closest
            // vanilla metadata; the native ordinal below selects R32_FLOAT.
            case GL_R32F -> TextureFormat.RED8;
            case GL_DEPTH_COMPONENT, GL_DEPTH_COMPONENT16, GL_DEPTH_COMPONENT24,
                GL_DEPTH_COMPONENT32, GL_DEPTH_COMPONENT32F, GL_DEPTH24_STENCIL8,
                GL_DEPTH_STENCIL -> TextureFormat.DEPTH32;
            default -> null;
        };
    }

    /** Native storage ordinal for a GL internal format, or -1 when unsupported. */
    public static int nativeFormatOrdinal(int internalFormat) {
        return switch (internalFormat) {
            case GL_R32F -> NATIVE_R32F;
            case GL_RGB10_A2 -> NATIVE_RGB10A2;
            case GL_R11F_G11F_B10F -> NATIVE_R11F_G11F_B10F;
            case GL_RGBA16, GL_RGB16 -> NATIVE_RGBA16;
            case GL_RG16F -> NATIVE_RG16F;
            case GL_RGBA16F, GL_RGB16F -> NATIVE_RGBA16F;
            case GL_RG32F -> NATIVE_RG32F;
            case GL_RGBA32F, GL_RGB32F -> NATIVE_RGBA32F;
            case GL_R16F -> NATIVE_R16F;
            case GL_RG16 -> NATIVE_RG16;
            case GL_R16 -> NATIVE_R16;
            case GL_RG8 -> NATIVE_RG8;
            case GL_RGBA8_SNORM, GL_RGB8_SNORM -> NATIVE_RGBA8_SNORM;
            case GL_R8_SNORM -> NATIVE_R8_SNORM;
            case GL_RG8_SNORM -> NATIVE_RG8_SNORM;
            case GL_R16_SNORM -> NATIVE_R16_SNORM;
            case GL_RG16_SNORM -> NATIVE_RG16_SNORM;
            case GL_RGBA16_SNORM, GL_RGB16_SNORM -> NATIVE_RGBA16_SNORM;
            case GL_R8I -> NATIVE_RED8I;
            case GL_R8UI -> NATIVE_R8UI;
            case GL_RGBA8UI -> NATIVE_RGBA8UI;
            case GL_RGBA32UI -> NATIVE_RGBA32UI;
            case GL_RG32UI -> NATIVE_RG32UI;
            case GL_SRGB8, GL_SRGB8_ALPHA8 -> NATIVE_SRGB8;
            case GL_DEPTH24_STENCIL8, GL_DEPTH_STENCIL -> NATIVE_DEPTH24S8;
            default -> {
                TextureFormat format = deviceFormat(internalFormat);
                yield format == null ? -1 : format.ordinal();
            }
        };
    }

    /**
     * The GL internal format that best describes native storage. Engine
     * textures are created without a GL format, so the compatibility layer
     * derives one for {@code glGetTexLevelParameteri}.
     */
    public static int glInternalFormat(int nativeFormat) {
        return switch (nativeFormat) {
            case NATIVE_RGBA8 -> GL_RGBA8;
            case NATIVE_RED8 -> GL_R8;
            case NATIVE_RED8I -> GL_R8I;
            case NATIVE_R8UI -> GL_R8UI;
            case NATIVE_RGBA8UI -> GL_RGBA8UI;
            case NATIVE_RGBA32UI -> GL_RGBA32UI;
            case NATIVE_RG32UI -> GL_RG32UI;
            case NATIVE_DEPTH32 -> GL_DEPTH_COMPONENT32F;
            case NATIVE_DEPTH24S8 -> GL_DEPTH24_STENCIL8;
            case NATIVE_SRGB8 -> GL_SRGB8_ALPHA8;
            case NATIVE_R32F -> GL_R32F;
            case NATIVE_RGB10A2 -> GL_RGB10_A2;
            case NATIVE_R11F_G11F_B10F -> GL_R11F_G11F_B10F;
            case NATIVE_RGBA16 -> GL_RGBA16;
            case NATIVE_RG16F -> GL_RG16F;
            case NATIVE_RGBA16F -> GL_RGBA16F;
            case NATIVE_RG32F -> GL_RG32F;
            case NATIVE_RGBA32F -> GL_RGBA32F;
            case NATIVE_R16F -> GL_R16F;
            case NATIVE_RG16 -> GL_RG16;
            case NATIVE_R16 -> GL_R16;
            case NATIVE_RG8 -> GL_RG8;
            case NATIVE_RGBA8_SNORM -> GL_RGBA8_SNORM;
            case NATIVE_R8_SNORM -> GL_R8_SNORM;
            case NATIVE_RG8_SNORM -> GL_RG8_SNORM;
            case NATIVE_R16_SNORM -> GL_R16_SNORM;
            case NATIVE_RG16_SNORM -> GL_RG16_SNORM;
            case NATIVE_RGBA16_SNORM -> GL_RGBA16_SNORM;
            default -> 0;
        };
    }

    /** Bits per component reported by glGetTexLevelParameteri for one channel. */
    public static int channelBits(int nativeFormat, int channel) {
        return switch (nativeFormat) {
            case NATIVE_RGBA8, NATIVE_RGBA8_SNORM, NATIVE_RGBA8UI -> 8;
            case NATIVE_RED8, NATIVE_RED8I, NATIVE_R8UI, NATIVE_R8_SNORM -> channel == 0 ? 8 : 0;
            case NATIVE_RGB10A2 -> switch (channel) {
                case 0, 1, 2 -> 10;
                case 3 -> 2;
                default -> 0;
            };
            case NATIVE_R11F_G11F_B10F -> switch (channel) {
                case 0, 1 -> 11;
                case 2 -> 10;
                default -> 0;
            };
            case NATIVE_RGBA16, NATIVE_RGBA16F, NATIVE_RGBA16_SNORM -> 16;
            case NATIVE_RG16F, NATIVE_RG16, NATIVE_RG16_SNORM -> channel < 2 ? 16 : 0;
            case NATIVE_R16F, NATIVE_R16, NATIVE_R16_SNORM -> channel == 0 ? 16 : 0;
            case NATIVE_RG32F, NATIVE_RG32UI -> channel < 2 ? 32 : 0;
            case NATIVE_RGBA32F, NATIVE_RGBA32UI -> 32;
            case NATIVE_R32F -> channel == 0 ? 32 : 0;
            case NATIVE_RG8, NATIVE_RG8_SNORM -> channel < 2 ? 8 : 0;
            case NATIVE_DEPTH32 -> channel == 0 ? 32 : 0;
            case NATIVE_DEPTH24S8 -> channel == 0 ? 24 : 0;
            case NATIVE_SRGB8 -> 8;
            default -> 0;
        };
    }

    /** Native storage ordinal of an existing device texture. */
    public static int nativeFormatOrdinal(GpuTexture texture) {
        if (texture instanceof NativeFormatInfo info) {
            return info.nativeFormatOrdinal();
        }
        return texture.getFormat().ordinal();
    }

    /**
     * True when a texture view may reinterpret storage created with
     * {@code originalFormat} as {@code viewFormat} without changing the
     * stored bytes or sampling semantics this backend can express.
     *
     * <p>GL's texture-view compatibility classes require the same component
     * count and component bit width.  On top of that, this backend can only
     * honour reinterprets whose native storage ordinal is identical: D3D11
     * shader-resource views are created with the root texture's concrete
     * format, so accepting e.g. an SNORM view of a UNORM root would report a
     * format the GPU does not actually sample.</p>
     */
    public static boolean viewCompatible(int originalFormat, int viewFormat) {
        if (originalFormat == viewFormat) {
            return originalFormat != 0;
        }
        int originalClass = viewFormatClass(originalFormat);
        int viewClass = viewFormatClass(viewFormat);
        if (originalClass == 0 || originalClass != viewClass) {
            return false;
        }
        int originalNative = nativeFormatOrdinal(originalFormat);
        int viewNative = nativeFormatOrdinal(viewFormat);
        return originalNative >= 0 && originalNative == viewNative;
    }

    /**
     * GL texture-view format compatibility class (component count + bit
     * width, with packed and depth/stencil formats isolated in their own
     * classes).  0 marks unsupported formats.
     */
    private static int viewFormatClass(int format) {
        return switch (format) {
            case GL_R8, GL_R8_SNORM, GL_R8I, GL_R8UI -> 0x0108;
            case GL_R16, GL_R16F, GL_R16_SNORM -> 0x0110;
            case GL_R32F -> 0x0120;
            case GL_RG8, GL_RG8_SNORM -> 0x0208;
            case GL_RG16, GL_RG16F, GL_RG16_SNORM -> 0x0210;
            case GL_RG32F, GL_RG32UI -> 0x0220;
            case GL_RGB8, GL_RGB8_SNORM, GL_SRGB8 -> 0x0308;
            case GL_RGB16, GL_RGB16F, GL_RGB16_SNORM -> 0x0310;
            case GL_RGB32F -> 0x0320;
            case GL_RGBA8, GL_RGBA8_SNORM, GL_RGBA8UI, GL_SRGB8_ALPHA8 -> 0x0408;
            case GL_RGBA16, GL_RGBA16F, GL_RGBA16_SNORM -> 0x0410;
            case GL_RGBA32F, GL_RGBA32UI -> 0x0420;
            case GL_RGB10_A2 -> 0x1001;
            case GL_R11F_G11F_B10F -> 0x1002;
            case GL_DEPTH_COMPONENT, GL_DEPTH_COMPONENT16 -> 0x2001;
            case GL_DEPTH_COMPONENT24 -> 0x2002;
            case GL_DEPTH_COMPONENT32 -> 0x2003;
            case GL_DEPTH_COMPONENT32F -> 0x2004;
            case GL_DEPTH24_STENCIL8, GL_DEPTH_STENCIL -> 0x2005;
            // Multisample/unsized legacy formats are not valid view formats.
            default -> 0;
        };
    }

    /** Native bytes per pixel for a GL internal format, or 0 when unsupported. */
    public static int deviceBytesPerPixel(int internalFormat) {
        return switch (internalFormat) {
            case GL_R32F, GL_RGB10_A2, GL_R11F_G11F_B10F, GL_RG16F, GL_RG16, GL_RGBA8_SNORM,
                GL_RGBA8, GL_RGBA8UI, GL_RGB8, GL_RGB, GL_RGBA, GL_SRGB8,
                GL_SRGB8_ALPHA8, GL_RGB8_SNORM -> 4;
            case GL_R8, GL_R8_SNORM, GL_R8I, GL_R8UI -> 1;
            case GL_R16, GL_R16F, GL_R16_SNORM, GL_RG8, GL_RG8_SNORM -> 2;
            case GL_RGBA16, GL_RGB16, GL_RGBA16F, GL_RGB16F, GL_RG32F, GL_RG32UI,
                GL_RGB16_SNORM, GL_RGBA16_SNORM -> 8;
            case GL_RGBA32F, GL_RGB32F, GL_RGBA32UI -> 16;
            case GL_RG16_SNORM -> 4;
            case GL_DEPTH_COMPONENT, GL_DEPTH_COMPONENT16, GL_DEPTH_COMPONENT24,
                GL_DEPTH_COMPONENT32, GL_DEPTH_COMPONENT32F, GL_DEPTH24_STENCIL8,
                GL_DEPTH_STENCIL -> 4;
            default -> 0;
        };
    }

    /** Native bytes per pixel of an existing device texture. */
    public static int deviceBytesPerPixel(GpuTexture texture) {
        if (texture instanceof NativeFormatInfo info) {
            return info.nativeBytesPerPixel();
        }
        return texture.getFormat().pixelSize();
    }

    /** How upload bytes must be laid out before going into the device format. */
    public static int uploadKind(int internalFormat) {
        return switch (internalFormat) {
            case GL_RGB, GL_RGB8, GL_SRGB8, GL_RGB16, GL_RGB8_SNORM,
                GL_RGB16F, GL_RGB32F, GL_R11F_G11F_B10F -> KIND_RGB;
            case GL_BGR -> KIND_BGR;
            case GL_BGRA -> KIND_BGRA;
            case GL_RED, GL_R8, GL_R16, GL_R16F, GL_R32F, GL_R8_SNORM, GL_R16_SNORM,
                GL_R8I, GL_R8UI -> KIND_RED;
            case GL_RG, GL_RG8, GL_RG16, GL_RG16F, GL_RG32F, GL_RG32UI,
                GL_RG8_SNORM, GL_RG16_SNORM -> KIND_RG;
            case GL_LUMINANCE -> KIND_LUMINANCE;
            case GL_LUMINANCE_ALPHA -> KIND_LUMINANCE_ALPHA;
            case GL_DEPTH_COMPONENT, GL_DEPTH_COMPONENT16, GL_DEPTH_COMPONENT24,
                GL_DEPTH_COMPONENT32, GL_DEPTH_COMPONENT32F, GL_DEPTH24_STENCIL8,
                GL_DEPTH_STENCIL -> KIND_DEPTH;
            default -> KIND_RGBA;
        };
    }

    /** Bytes per pixel of the CLIENT-side layout for the given GL type/kind. */
    public static int clientBytesPerPixel(int type, int kind) {
        // Packed pixel types carry a whole RGBA (or RGB) texel in one 32-bit
        // word regardless of the component count the format names.
        if (type == GL_UNSIGNED_INT_2_10_10_10_REV || type == GL_UNSIGNED_INT_10F_11F_11F_REV) {
            return 4;
        }
        if (kind == KIND_DEPTH) {
            return switch (type) {
                case GL_FLOAT, GL_UNSIGNED_INT_24_8, GL_UNSIGNED_INT -> 4;
                case GL_UNSIGNED_SHORT, GL_SHORT -> 2;
                default -> 4;
            };
        }
        return switch (type) {
            case GL_UNSIGNED_BYTE, GL_BYTE -> componentCount(kind);
            case GL_UNSIGNED_SHORT, GL_SHORT -> componentCount(kind) * 2;
            case GL_UNSIGNED_INT, GL_INT, GL_FLOAT -> componentCount(kind) * 4;
            case GL_HALF_FLOAT -> componentCount(kind) * 2;
            default -> componentCount(kind) * 4;
        };
    }

    public static int componentCount(int kind) {
        return switch (kind) {
            case KIND_RGB, KIND_BGR -> 3;
            case KIND_RED, KIND_LUMINANCE -> 1;
            case KIND_LUMINANCE_ALPHA, KIND_RG -> 2;
            case KIND_DEPTH -> 1;
            default -> 4;
        };
    }

    /** Bytes one pixel occupies in the RGBA8 (or DEPTH32 float) texture. */
    public static int deviceBytesPerPixel(TextureFormat format) {
        return format.pixelSize();
    }

    /**
     * True when this internal format loses precision in RGBA8.
     *
     * <p>sRGB formats are not approximations any more: the native resource is
     * typeless R8G8B8A8 and the shader/attachment views select the sRGB
     * interpretation, so the stored bytes are identical to the GL texture.</p>
     */
    public static boolean isPrecisionLoss(int internalFormat) {
        return false;
    }

    /** Converts one row of client bytes into device bytes. */
    public static void convertRow(
        java.nio.ByteBuffer srcIn, java.nio.ByteBuffer dstOut,
        int width, int type, int kind, TextureFormat deviceFormat) {
        convertRow(srcIn, dstOut, width, type, kind, deviceFormat, deviceFormat.ordinal());
    }

    /**
     * Converts one row of client bytes into device bytes. Reads
     * {@code srcLength} bytes from srcIn starting at its position and writes
     * exactly {@code width * deviceBytesPerPixel} bytes into dstOut.
     *
     * <p>D3D11 resources store multi-byte components little-endian, so the
     * destination buffer must carry that order (the compat layer allocates it
     * accordingly).</p>
     */
    public static void convertRow(
        java.nio.ByteBuffer srcIn, java.nio.ByteBuffer dstOut,
        int width, int type, int kind, TextureFormat deviceFormat, int nativeFormatOrdinal) {
        int components = componentCount(kind);
        if (nativeFormatOrdinal == NATIVE_RGB10A2) {
            convertRowRgb10A2(srcIn, dstOut, width, type, kind);
            return;
        }
        if (nativeFormatOrdinal == NATIVE_R11F_G11F_B10F) {
            convertRowR11F(srcIn, dstOut, width, type, kind);
            return;
        }
        if (nativeFormatOrdinal == NATIVE_R32F) {
            // GL_R32F keeps the first (red) component as an IEEE float.
            // Normalized fixed-point client types are converted to [0,1] /
            // [-1,1] before being stored as floats; only GL_FLOAT and half
            // pass through unnormalized.
            for (int x = 0; x < width; ++x) {
                float value = readComponent(srcIn, type);
                skipRemaining(srcIn, type, components - 1);
                dstOut.putFloat(value);
            }
            return;
        }
        if (nativeFormatOrdinal == NATIVE_DEPTH24S8) {
            // GL_DEPTH24_STENCIL8 -> D3D11 D24_UNORM_S8_UINT.  The GL packed
            // type keeps depth in bits 8..31 and stencil in bits 0..7, while
            // D3D11 keeps depth in the low 24 bits and stencil in the high 8.
            for (int x = 0; x < width; ++x) {
                if (type == GL_UNSIGNED_INT_24_8) {
                    int word = srcIn.getInt();
                    int depth24 = (word >>> 8) & 0xFFFFFF;
                    int stencil = word & 0xFF;
                    dstOut.putInt(depth24 | (stencil << 24));
                } else {
                    float value = readComponent(srcIn, type);
                    skipRemaining(srcIn, type, components - 1);
                    double clamped = Math.max(0.0, Math.min(1.0, value));
                    int depth24 = (int) Math.round(clamped * 16777215.0);
                    dstOut.putInt(Math.max(0, Math.min(0xFFFFFF, depth24)));
                }
            }
            return;
        }
        if (deviceFormat == TextureFormat.DEPTH32) {
            // depth: pass 32-bit values through as floats
            for (int x = 0; x < width; ++x) {
                float value = readComponent(srcIn, type);
                skipRemaining(srcIn, type, components - 1);
                dstOut.putFloat(value);
            }
            return;
        }
        if (nativeFormatOrdinal == NATIVE_R8UI) {
            // Integer storage preserves raw integer client values (clamped to
            // the representable range), never normalized float conversion.
            long[] raw = new long[4];
            for (int x = 0; x < width; ++x) {
                readRawIntegerChannels(srcIn, type, kind, raw);
                dstOut.put((byte) Math.max(0L, Math.min(255L, raw[0])));
            }
            return;
        }
        if (nativeFormatOrdinal == NATIVE_RGBA8UI) {
            // RGBA8UI keeps four raw unsigned bytes per texel. Client rows with
            // fewer components are padded by the kind expansion (alpha = 1)
            // and wider kinds advance by their full stride.
            long[] raw = new long[4];
            for (int x = 0; x < width; ++x) {
                readRawIntegerChannels(srcIn, type, kind, raw);
                for (int i = 0; i < 4; ++i) {
                    dstOut.put((byte) Math.max(0L, Math.min(255L, raw[i])));
                }
            }
            return;
        }
        if (nativeFormatOrdinal == NATIVE_RGBA32UI) {
            // RGBA32UI keeps four raw unsigned 32-bit components per texel.
            long[] raw = new long[4];
            for (int x = 0; x < width; ++x) {
                readRawIntegerChannels(srcIn, type, kind, raw);
                for (int i = 0; i < 4; ++i) {
                    dstOut.putInt((int) Math.max(0L, Math.min(0xFFFFFFFFL, raw[i])));
                }
            }
            return;
        }
        if (nativeFormatOrdinal == NATIVE_RG32UI) {
            // RG32UI keeps two raw unsigned 32-bit components per texel.
            long[] raw = new long[4];
            for (int x = 0; x < width; ++x) {
                readRawIntegerChannels(srcIn, type, kind, raw);
                for (int i = 0; i < 2; ++i) {
                    dstOut.putInt((int) Math.max(0L, Math.min(0xFFFFFFFFL, raw[i])));
                }
            }
            return;
        }
        if (nativeFormatOrdinal == NATIVE_RED8I) {
            long[] raw = new long[4];
            for (int x = 0; x < width; ++x) {
                readRawIntegerChannels(srcIn, type, kind, raw);
                dstOut.put((byte) Math.max(-128L, Math.min(127L, raw[0])));
            }
            return;
        }
        if (deviceFormat == TextureFormat.RED8
            && nativeFormatOrdinal == NATIVE_RED8) {
            for (int x = 0; x < width; ++x) {
                float r = readComponent(srcIn, type);
                skipRemaining(srcIn, type, components - 1);
                dstOut.put((byte) clampByte(r));
            }
            return;
        }
        int destinationChannels = nativeChannels(nativeFormatOrdinal);
        if (destinationChannels > 0) {
            convertRowTyped(srcIn, dstOut, width, type, kind,
                nativeFormatOrdinal, destinationChannels);
            return;
        }
        float[] channels = new float[4];
        for (int x = 0; x < width; ++x) {
            readChannels(srcIn, type, kind, channels);
            dstOut.put((byte) clampByte(channels[0]));
            dstOut.put((byte) clampByte(channels[1]));
            dstOut.put((byte) clampByte(channels[2]));
            dstOut.put((byte) clampByte(channels[3]));
        }
    }

    /** Destination component count for typed native formats. */
    private static int nativeChannels(int nativeFormatOrdinal) {
        return switch (nativeFormatOrdinal) {
            case NATIVE_RGBA16, NATIVE_RGBA16F, NATIVE_RGBA32F,
                NATIVE_RGBA8_SNORM, NATIVE_RGBA16_SNORM, NATIVE_SRGB8 -> 4;
            case NATIVE_RG16F, NATIVE_RG32F, NATIVE_RG32UI, NATIVE_RG16, NATIVE_RG8,
                NATIVE_RG8_SNORM, NATIVE_RG16_SNORM -> 2;
            case NATIVE_R16F, NATIVE_R16, NATIVE_R8_SNORM, NATIVE_R16_SNORM -> 1;
            default -> 0;
        };
    }

    /**
     * Writes the requested number of components in the native storage layout.
     * UNORM16/SNORM8/SNORM16/half/float formats are all stored by value, so
     * uploads convert from the client type once instead of relying on D3D11
     * format conversion (which only exists for render-target binds).
     */
    private static void convertRowTyped(
        java.nio.ByteBuffer src, java.nio.ByteBuffer dst,
        int width, int type, int kind, int nativeFormatOrdinal, int destinationChannels) {
        float[] channels = new float[4];
        for (int x = 0; x < width; ++x) {
            readChannels(src, type, kind, channels);
            for (int i = 0; i < destinationChannels; ++i) {
                float value = channels[i];
                switch (nativeFormatOrdinal) {
                    case NATIVE_RGBA16, NATIVE_RG16, NATIVE_R16 ->
                        dst.putShort((short) quantize(value, 65535));
                    case NATIVE_RGBA8_SNORM, NATIVE_RG8_SNORM, NATIVE_R8_SNORM ->
                        dst.put((byte) snorm(value, 127));
                    case NATIVE_RGBA16_SNORM, NATIVE_RG16_SNORM, NATIVE_R16_SNORM ->
                        dst.putShort((short) snorm(value, 32767));
                    case NATIVE_RGBA16F, NATIVE_RG16F, NATIVE_R16F ->
                        dst.putShort(floatToHalf(value));
                    case NATIVE_RGBA32F, NATIVE_RG32F -> dst.putFloat(value);
                    default -> dst.put((byte) clampByte(value));
                }
            }
        }
    }

    /** Reads one client pixel into RGBA float slots. */
    private static void readChannels(
        java.nio.ByteBuffer src, int type, int kind, float[] out) {
        float r = 0;
        float g = 0;
        float b = 0;
        float a = 1;
        switch (kind) {
            case KIND_RGBA -> {
                r = readComponent(src, type);
                g = readComponent(src, type);
                b = readComponent(src, type);
                a = readComponent(src, type);
            }
            case KIND_BGRA -> {
                b = readComponent(src, type);
                g = readComponent(src, type);
                r = readComponent(src, type);
                a = readComponent(src, type);
            }
            case KIND_RGB -> {
                r = readComponent(src, type);
                g = readComponent(src, type);
                b = readComponent(src, type);
            }
            case KIND_BGR -> {
                b = readComponent(src, type);
                g = readComponent(src, type);
                r = readComponent(src, type);
            }
            case KIND_RG -> {
                r = readComponent(src, type);
                g = readComponent(src, type);
            }
            case KIND_RED -> r = readComponent(src, type);
            case KIND_LUMINANCE -> r = g = b = readComponent(src, type);
            case KIND_LUMINANCE_ALPHA -> {
                r = g = b = readComponent(src, type);
                a = readComponent(src, type);
            }
            default -> {
                GlCompatLog.warnOnce("kind" + kind, "unknown upload kind {}", kind);
                GLError.raise(GLError.INVALID_ENUM);
            }
        }
        out[0] = r;
        out[1] = g;
        out[2] = b;
        out[3] = a;
    }

    /**
     * GL_RGB10_A2 -> DXGI_FORMAT_R10G10B10A2_UNORM. The bit layout of
     * GL_UNSIGNED_INT_2_10_10_10_REV matches the DXGI word exactly (R in the
     * low 10 bits, A in the high 2), so the type passes through untouched.
     */
    private static void convertRowRgb10A2(
        java.nio.ByteBuffer src, java.nio.ByteBuffer dst,
        int width, int type, int kind) {
        if (type == GL_UNSIGNED_INT_2_10_10_10_REV) {
            for (int x = 0; x < width; ++x) {
                for (int i = 0; i < 4; ++i) {
                    dst.put(src.get());
                }
            }
            return;
        }
        float[] channels = new float[4];
        for (int x = 0; x < width; ++x) {
            readChannels(src, type, kind, channels);
            dst.putInt(quantize(channels[0], 1023)
                | (quantize(channels[1], 1023) << 10)
                | (quantize(channels[2], 1023) << 20)
                | (quantize(channels[3], 3) << 30));
        }
    }

    /**
     * GL_R11F_G11F_B10F -> DXGI_FORMAT_R11G11B10_FLOAT. As with RGB10_A2 the
     * packed GL type shares DXGI's layout, so
     * GL_UNSIGNED_INT_10F_11F_11F_REV is a direct word copy; float and half
     * input is rounded into the 5-bit-exponent fields.
     */
    private static void convertRowR11F(
        java.nio.ByteBuffer src, java.nio.ByteBuffer dst,
        int width, int type, int kind) {
        if (type == GL_UNSIGNED_INT_10F_11F_11F_REV) {
            for (int x = 0; x < width; ++x) {
                for (int i = 0; i < 4; ++i) {
                    dst.put(src.get());
                }
            }
            return;
        }
        float[] channels = new float[4];
        for (int x = 0; x < width; ++x) {
            readChannels(src, type, kind, channels);
            dst.putInt(encodeUnsignedFloat(channels[0], 6, 5)
                | (encodeUnsignedFloat(channels[1], 6, 5) << 11)
                | (encodeUnsignedFloat(channels[2], 5, 5) << 22));
        }
    }

    /** Signed normalized encoding with GL's symmetric range. */
    private static int snorm(float value, int max) {
        int scaled = (int) (Math.max(-1.0f, Math.min(1.0f, value)) * max
            + (value >= 0.0f ? 0.5f : -0.5f));
        return Math.max(-max - 1, Math.min(max, scaled));
    }

    /** Round a normalized float into an unsigned integer field. */
    private static int quantize(float value, int max) {
        int scaled = (int) (Math.max(0.0f, Math.min(1.0f, value)) * max + 0.5f);
        return Math.min(max, scaled);
    }

    /**
     * Encode a non-negative float into an unsigned mini-float field
     * (R11G11B10_FLOAT rules: negative values clamp to zero, values above the
     * format's range become infinity, round-to-nearest ties-to-even).
     */
    private static int encodeUnsignedFloat(float value, int mantissaBits, int exponentBits) {
        if (!(value > 0.0f)) {
            return 0;
        }
        int bits = Float.floatToRawIntBits(value);
        int exponent = (bits >>> 23) & 0xFF;
        int mantissa = bits & 0x7FFFFF;
        int maxExponent = (1 << exponentBits) - 1;
        if (exponent == 0xFF) {
            return maxExponent << mantissaBits;
        }
        int bias = (1 << (exponentBits - 1)) - 1;
        int newExponent = exponent - 127 + bias;
        if (newExponent <= 0) {
            return 0;
        }
        if (newExponent >= maxExponent) {
            return maxExponent << mantissaBits;
        }
        int shift = 23 - mantissaBits;
        int newMantissa = mantissa >>> shift;
        int remainder = mantissa & ((1 << shift) - 1);
        int half = 1 << (shift - 1);
        if (remainder > half || (remainder == half && (newMantissa & 1) != 0)) {
            ++newMantissa;
            if (newMantissa == (1 << mantissaBits)) {
                newMantissa = 0;
                ++newExponent;
                if (newExponent >= maxExponent) {
                    return maxExponent << mantissaBits;
                }
            }
        }
        return (newExponent << mantissaBits) | newMantissa;
    }

    /** Decode an unsigned mini-float field back to a float. */
    public static float decodeUnsignedFloat(int bits, int mantissaBits, int exponentBits) {
        int exponent = (bits >>> mantissaBits) & ((1 << exponentBits) - 1);
        int mantissa = bits & ((1 << mantissaBits) - 1);
        int maxExponent = (1 << exponentBits) - 1;
        int bias = (1 << (exponentBits - 1)) - 1;
        if (exponent == 0) {
            return mantissa == 0 ? 0.0f : Math.scalb((float) mantissa, 1 - bias - mantissaBits);
        }
        if (exponent == maxExponent) {
            return Float.POSITIVE_INFINITY;
        }
        int floatExponent = exponent - bias + 127;
        return Float.intBitsToFloat((floatExponent << 23) | (mantissa << (23 - mantissaBits)));
    }

    /** Reads one raw integer component from the client buffer. */
    private static long readRawChannel(java.nio.ByteBuffer src, int type) {
        return switch (type) {
            case GL_UNSIGNED_BYTE -> src.get() & 0xFFL;
            case GL_BYTE -> src.get();
            case GL_UNSIGNED_SHORT -> src.getShort() & 0xFFFFL;
            case GL_SHORT -> src.getShort();
            case GL_UNSIGNED_INT -> src.getInt() & 0xFFFFFFFFL;
            case GL_INT -> src.getInt();
            case GL_FLOAT -> Math.round(src.getFloat());
            case GL_HALF_FLOAT -> Math.round(floatFromHalf(src.getShort()));
            default -> {
                GlCompatLog.warnOnce("rawtype" + type,
                    "unsupported integer pixel type 0x{}", Integer.toHexString(type));
                yield 0L;
            }
        };
    }

    /**
     * Reads one client pixel into raw integer channels using the same kind
     * expansion as floating-point uploads: missing components read 0 except
     * alpha, which defaults to 1.
     */
    private static void readRawIntegerChannels(
        java.nio.ByteBuffer src, int type, int kind, long[] out) {
        long r = 0;
        long g = 0;
        long b = 0;
        long a = 1;
        switch (kind) {
            case KIND_RGBA -> {
                r = readRawChannel(src, type);
                g = readRawChannel(src, type);
                b = readRawChannel(src, type);
                a = readRawChannel(src, type);
            }
            case KIND_BGRA -> {
                b = readRawChannel(src, type);
                g = readRawChannel(src, type);
                r = readRawChannel(src, type);
                a = readRawChannel(src, type);
            }
            case KIND_RGB -> {
                r = readRawChannel(src, type);
                g = readRawChannel(src, type);
                b = readRawChannel(src, type);
            }
            case KIND_BGR -> {
                b = readRawChannel(src, type);
                g = readRawChannel(src, type);
                r = readRawChannel(src, type);
            }
            case KIND_RG -> {
                r = readRawChannel(src, type);
                g = readRawChannel(src, type);
            }
            case KIND_RED -> r = readRawChannel(src, type);
            case KIND_LUMINANCE -> r = g = b = readRawChannel(src, type);
            case KIND_LUMINANCE_ALPHA -> {
                r = g = b = readRawChannel(src, type);
                a = readRawChannel(src, type);
            }
            default -> {
                GlCompatLog.warnOnce("rawkind" + kind, "unknown upload kind {}", kind);
                GLError.raise(GLError.INVALID_ENUM);
            }
        }
        out[0] = r;
        out[1] = g;
        out[2] = b;
        out[3] = a;
    }

    private static int readRawIntegerComponent(java.nio.ByteBuffer src, int type) {
        return switch (type) {
            case GL_UNSIGNED_BYTE -> src.get() & 0xFF;
            case GL_BYTE -> src.get();
            case GL_UNSIGNED_SHORT -> src.getShort() & 0xFFFF;
            case GL_SHORT -> src.getShort();
            case GL_UNSIGNED_INT -> {
                long value = src.getInt() & 0xFFFFFFFFL;
                yield value > Integer.MAX_VALUE ? Integer.MAX_VALUE : (int) value;
            }
            case GL_INT -> src.getInt();
            case GL_FLOAT -> Math.round(src.getFloat());
            case GL_HALF_FLOAT -> Math.round(floatFromHalf(src.getShort()));
            default -> {
                GlCompatLog.warnOnce("itype" + type, "unsupported integer pixel type 0x{}", Integer.toHexString(type));
                yield 0;
            }
        };
    }

    /** Reads one client component as an unsigned value for 32-bit integer formats. */
    private static long readRawUnsignedComponent(java.nio.ByteBuffer src, int type) {
        return switch (type) {
            case GL_UNSIGNED_BYTE -> src.get() & 0xFFL;
            case GL_BYTE -> src.get();
            case GL_UNSIGNED_SHORT -> src.getShort() & 0xFFFFL;
            case GL_SHORT -> src.getShort();
            case GL_UNSIGNED_INT -> src.getInt() & 0xFFFFFFFFL;
            case GL_INT -> src.getInt();
            case GL_FLOAT -> Math.round(src.getFloat());
            case GL_HALF_FLOAT -> Math.round(floatFromHalf(src.getShort()));
            default -> {
                GlCompatLog.warnOnce("utype" + type,
                    "unsupported integer pixel type 0x{}", Integer.toHexString(type));
                yield 0L;
            }
        };
    }

    /** Reads one component exactly for floating-point internal formats. */
    private static float readFloatComponent(java.nio.ByteBuffer src, int type) {
        return switch (type) {
            case GL_UNSIGNED_BYTE -> src.get() & 0xFF;
            case GL_BYTE -> src.get();
            case GL_UNSIGNED_SHORT -> src.getShort() & 0xFFFF;
            case GL_SHORT -> src.getShort();
            case GL_UNSIGNED_INT -> Integer.toUnsignedLong(src.getInt());
            case GL_INT -> src.getInt();
            case GL_FLOAT -> src.getFloat();
            case GL_HALF_FLOAT -> floatFromHalf(src.getShort());
            default -> {
                GlCompatLog.warnOnce("type" + type, "unsupported pixel type 0x{}", Integer.toHexString(type));
                yield 0.0f;
            }
        };
    }

    private static float readComponent(java.nio.ByteBuffer src, int type) {
        return switch (type) {
            case GL_UNSIGNED_BYTE -> (src.get() & 0xFF) / 255.0f;
            case GL_BYTE -> src.get() / 127.0f;
            case GL_UNSIGNED_SHORT -> (src.getShort() & 0xFFFF) / 65535.0f;
            case GL_SHORT -> src.getShort() / 32767.0f;
            case GL_UNSIGNED_INT -> (src.getInt() & 0xFFFFFFFFL) / 4294967295.0f;
            case GL_INT -> src.getInt() / 2147483647.0f;
            case GL_FLOAT -> src.getFloat();
            case GL_HALF_FLOAT -> floatFromHalf(src.getShort());
            default -> {
                GlCompatLog.warnOnce("type" + type, "unsupported pixel type 0x{}", Integer.toHexString(type));
                yield 0.0f;
            }
        };
    }

    private static void skipRemaining(java.nio.ByteBuffer src, int type, int count) {
        int step = switch (type) {
            case GL_UNSIGNED_BYTE, GL_BYTE -> 1;
            case GL_UNSIGNED_SHORT, GL_SHORT, GL_HALF_FLOAT -> 2;
            default -> 4;
        };
        for (int i = 0; i < count; ++i) {
            src.position(src.position() + step);
        }
    }

    private static int clampByte(float value) {
        int scaled = (int) (value * 255.0f + 0.5f);
        return Math.max(0, Math.min(255, scaled));
    }

    /** IEEE-754 half precision to float. */
    public static float floatFromHalf(short half) {
        int sign = (half & 0x8000) << 16;
        int exponent = (half >>> 10) & 0x1F;
        int mantissa = half & 0x3FF;
        int bits;
        if (exponent == 0) {
            if (mantissa == 0) {
                bits = sign;
            } else {
                // subnormal: normalize
                exponent = 127 - 15 + 1;
                while ((mantissa & 0x400) == 0) {
                    mantissa <<= 1;
                    --exponent;
                }
                mantissa &= 0x3FF;
                bits = sign | (exponent << 23) | (mantissa << 13);
            }
        } else if (exponent == 0x1F) {
            bits = sign | 0x7F800000 | (mantissa << 13);
        } else {
            bits = sign | ((exponent - 15 + 127) << 23) | (mantissa << 13);
        }
        return Float.intBitsToFloat(bits);
    }

    /** IEEE-754 float to half precision, round-to-nearest ties-to-even. */
    public static short floatToHalf(float value) {
        int bits = Float.floatToRawIntBits(value);
        int sign = (bits >>> 16) & 0x8000;
        int exponent = (bits >>> 23) & 0xFF;
        int mantissa = bits & 0x7FFFFF;
        if (exponent == 0xFF) {
            // Infinities keep their infinity; NaNs stay NaN.
            return (short) (sign | 0x7C00 | (mantissa != 0 ? 0x200 : 0));
        }
        int halfExponent = exponent - 127 + 15;
        if (halfExponent >= 0x1F) {
            return (short) (sign | 0x7C00);
        }
        if (halfExponent <= 0) {
            if (halfExponent < -10) {
                return (short) sign;
            }
            mantissa |= 0x800000;
            int shift = 14 - halfExponent;
            int halfMantissa = mantissa >>> shift;
            int remainder = mantissa & ((1 << shift) - 1);
            int halfway = 1 << (shift - 1);
            if (remainder > halfway || (remainder == halfway && (halfMantissa & 1) != 0)) {
                ++halfMantissa;
            }
            return (short) (sign | halfMantissa);
        }
        int halfMantissa = mantissa >>> 13;
        int remainder = mantissa & 0x1FFF;
        int result = sign | (halfExponent << 10) | halfMantissa;
        if (remainder > 0x1000 || (remainder == 0x1000 && (halfMantissa & 1) != 0)) {
            ++result;
        }
        return (short) result;
    }
}
