package com.xgdt.dx11.dx11;

/**
 * Native storage metadata for textures whose D3D11 format cannot be expressed
 * by the vanilla {@code TextureFormat} enum.
 *
 * <p>The GL compatibility layer creates textures for GL internal formats such
 * as {@code GL_R32F}; its device format has no enum constant in the vanilla
 * API, so the texture carries the real native ordinal and pixel size here
 * while reporting a compatible enum value ({@code RED8}) for the engine's
 * metadata. Native consumers query this interface instead of assuming the
 * enum's pixel size.</p>
 */
public interface NativeFormatInfo {
    /** Format ordinal understood by the native D3D11 texture creation code. */
    int nativeFormatOrdinal();

    /** Bytes one pixel occupies in the native texture. */
    int nativeBytesPerPixel();
}
