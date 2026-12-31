package com.xgdt.dx11.dx11;

import com.mojang.blaze3d.pipeline.RenderPipeline;
import com.mojang.blaze3d.textures.TextureFormat;
import java.util.List;
import net.fabricmc.api.EnvType;
import net.fabricmc.api.Environment;
import org.jspecify.annotations.Nullable;

/**
 * The result of translating one {@link RenderPipeline} to D3D11 HLSL.
 *
 * @param bindings         active resources in {@code b#} / {@code t#} order
 * @param vertexInputNames input variable names in vertex-format element order
 * @param semanticNames    HLSL semantics matching {@code vertexInputNames}
 * @param uniformSizes     initial size hint per constant-buffer slot
 * @param usesVertexId     whether the vertex stage reads the emulated
 *                         {@code gl_VertexID} system value
 */
@Environment(EnvType.CLIENT)
record Dx11CompiledShader(
    String vertexHlsl,
    String fragmentHlsl,
    List<Binding> bindings,
    List<String> vertexInputNames,
    List<String> semanticNames,
    int[] uniformSizes,
    boolean usesVertexId) {

    enum Type {
        UNIFORM_BUFFER,
        SAMPLED_IMAGE,
        TEXEL_BUFFER,
        STORAGE_IMAGE
    }

    /**
     * @param slot        SRV/constant-buffer register
     * @param samplerSlot D3D11 sampler register; differs from {@code slot} when
     *                    the pipeline groups samplers that share one state
     */
    record Binding(
        Type type, String name, int slot, int samplerSlot, @Nullable TextureFormat texelFormat,
        int nativeTexelFormat) {

        Binding(
            Type type, String name, int slot, int samplerSlot,
            @Nullable TextureFormat texelFormat) {
            this(type, name, slot, samplerSlot, texelFormat, -1);
        }

        Binding withNativeTexelFormat(int format) {
            return new Binding(
                this.type, this.name, this.slot, this.samplerSlot,
                this.texelFormat, format);
        }
    }
}
