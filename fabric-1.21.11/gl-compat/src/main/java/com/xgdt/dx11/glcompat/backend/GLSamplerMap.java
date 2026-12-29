package com.xgdt.dx11.glcompat.backend;

/**
 * Translates the GL sampler state tracked by the compatibility layer into
 * native D3D11 sampler description values.  The numeric values are the
 * Direct3D 11 enums ({@code D3D11_TEXTURE_ADDRESS_*} and the base
 * {@code D3D11_FILTER} min/mag/mip bits); the native layer just stores them in
 * {@code D3D11_SAMPLER_DESC} and adds the comparison bit for shadow samplers.
 */
public final class GLSamplerMap {
    public static final int D3D_ADDRESS_WRAP = 1;
    public static final int D3D_ADDRESS_MIRROR = 2;
    public static final int D3D_ADDRESS_CLAMP = 3;
    public static final int D3D_ADDRESS_BORDER = 4;
    public static final int D3D_ADDRESS_MIRROR_ONCE = 5;

    public static final int D3D_FILTER_ANISOTROPIC = 0x55;
    public static final int D3D_FILTER_MIN_LINEAR = 0x10;
    public static final int D3D_FILTER_MAG_LINEAR = 0x04;
    public static final int D3D_FILTER_MIP_LINEAR = 0x01;

    private GLSamplerMap() {
    }

    /** Maps a GL_TEXTURE_WRAP_* value to D3D11_TEXTURE_ADDRESS_* */
    public static int addressMode(int glWrap) {
        return switch (glWrap) {
            case GlEmulation.GL_REPEAT -> D3D_ADDRESS_WRAP;
            case GlEmulation.GL_MIRRORED_REPEAT -> D3D_ADDRESS_MIRROR;
            case GlEmulation.GL_CLAMP, GlEmulation.GL_CLAMP_TO_EDGE -> D3D_ADDRESS_CLAMP;
            case GlEmulation.GL_CLAMP_TO_BORDER -> D3D_ADDRESS_BORDER;
            case GlEmulation.GL_MIRROR_CLAMP_TO_EDGE -> D3D_ADDRESS_MIRROR_ONCE;
            // Unknown/non-GL values preserve the historical REPEAT fallback.
            default -> D3D_ADDRESS_WRAP;
        };
    }

    /** Maps GL minification/magnification filters to a D3D11_FILTER base value. */
    public static int filter(int minFilter, int magFilter, float maxAnisotropy) {
        int anisotropy = Math.max(1, Math.round(maxAnisotropy));
        // D3D11's anisotropic filter replaces the min/mag/mip combination.
        // GL only applies anisotropy to a linear minification path; any
        // GL_NEAREST* min filter stays point sampled in minification.
        if (anisotropy > 1 && isMinLinear(minFilter)) {
            return D3D_FILTER_ANISOTROPIC;
        }
        int filter = 0;
        if (isMinLinear(minFilter)) {
            filter |= D3D_FILTER_MIN_LINEAR;
        }
        if (isMagLinear(magFilter)) {
            filter |= D3D_FILTER_MAG_LINEAR;
        }
        if (isMipLinear(minFilter)) {
            filter |= D3D_FILTER_MIP_LINEAR;
        }
        return filter;
    }

    /** True for the GL minification filters that use linear minification. */
    public static boolean isMinLinear(int filter) {
        return filter == GlEmulation.GL_LINEAR
            || filter == GlEmulation.GL_LINEAR_MIPMAP_NEAREST
            || filter == GlEmulation.GL_LINEAR_MIPMAP_LINEAR;
    }

    /** True for the GL magnification filter GL_LINEAR. */
    public static boolean isMagLinear(int filter) {
        return filter == GlEmulation.GL_LINEAR;
    }

    /** True for the GL mipmap filters whose mip transitions are linear. */
    public static boolean isMipLinear(int minFilter) {
        return minFilter == GlEmulation.GL_NEAREST_MIPMAP_LINEAR
            || minFilter == GlEmulation.GL_LINEAR_MIPMAP_LINEAR;
    }

    /** Legacy Minecraft AddressMode approximation for non-D3D devices/tests. */
    public static com.mojang.blaze3d.textures.AddressMode fallbackAddressMode(int glWrap) {
        return glWrap == GlEmulation.GL_REPEAT || glWrap == GlEmulation.GL_MIRRORED_REPEAT
            ? com.mojang.blaze3d.textures.AddressMode.REPEAT
            : com.mojang.blaze3d.textures.AddressMode.CLAMP_TO_EDGE;
    }
}
