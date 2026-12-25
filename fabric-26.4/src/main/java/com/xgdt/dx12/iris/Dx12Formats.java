package com.xgdt.dx12.iris;

import com.mojang.renderpearl.api.GpuFormat;

/** Format and fixed-function translation helpers for the Iris DX12 backend. */
final class Dx12Formats {
    private Dx12Formats() {
    }

    /**
     * Map shader-pack formats that are not universally render-target capable on
     * D3D12 to a close supported format. Iris queries this through
     * RenderBackend#getRenderTargetFormat.
     */
    static GpuFormat renderTargetFormat(GpuFormat format) {
        String name = format.name();
        return switch (name) {
            case "IRIS_RGB565_UNORM", "IRIS_RGB5A1_UNORM", "IRIS_RGBA4_UNORM" -> GpuFormat.RGBA8_UNORM;
            case "IRIS_RGB9E5_FLOAT" -> GpuFormat.RGBA16_FLOAT;
            default -> format;
        };
    }

    /** Format for custom storage/raw images (must be UAV-capable). */
    static GpuFormat imageFormat(GpuFormat format) {
        String name = format.name();
        return switch (name) {
            case "IRIS_RGB565_UNORM", "IRIS_RGB5A1_UNORM", "IRIS_RGBA4_UNORM" -> GpuFormat.RGBA8_UNORM;
            case "IRIS_RGB9E5_FLOAT" -> GpuFormat.RGBA16_FLOAT;
            default -> format;
        };
    }

    static boolean isInteger(GpuFormat format) {
        return switch (format.componentType()) {
            case UINT_8, SINT_8, UINT_16, SINT_16, UINT_32, SINT_32 -> true;
            default -> false;
        };
    }

    /**
     * Convert a GL blend factor enum value (as stored in Iris BlendMode) to
     * the renderpearl BlendFactor ordinal expected by the native pipeline
     * descriptor encoder.
     */
    static int glBlendToMcOrdinal(int gl) {
        return switch (gl) {
            case 0 -> 14;        // ZERO
            case 1 -> 4;         // ONE
            case 768 -> 13;      // SRC_COLOR
            case 769 -> 10;      // ONE_MINUS_SRC_COLOR
            case 774 -> 3;       // DST_COLOR
            case 775 -> 8;       // ONE_MINUS_DST_COLOR
            case 770 -> 11;      // SRC_ALPHA
            case 771 -> 9;       // ONE_MINUS_SRC_ALPHA
            case 772 -> 2;       // DST_ALPHA
            case 773 -> 7;       // ONE_MINUS_DST_ALPHA
            case 776 -> 12;      // SRC_ALPHA_SATURATE
            case 32769 -> 1;     // CONSTANT_COLOR
            case 32770 -> 6;     // ONE_MINUS_CONSTANT_COLOR
            case 32771 -> 0;     // CONSTANT_ALPHA
            case 32772 -> 5;     // ONE_MINUS_CONSTANT_ALPHA
            default -> 4;        // ONE
        };
    }
}
