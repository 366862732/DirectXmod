package com.xgdt.dx11.dx11;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.mojang.blaze3d.textures.TextureFormat;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Programs such as shader-pack composite passes can use more active samplers
 * than D3D11 has sampler registers. Samplers that share one state are grouped
 * onto a single register, so the shader's SamplerState declarations no longer
 * use the texture's t# index.
 */
class Dx11ShaderCompilerSamplerTest {
    private static final String TWO_SAMPLERS = """
        Texture2D<float4> texA : register(t0);
        Texture2D<float4> texB : register(t1);
        SamplerState texA_sampler : register(s0);
        SamplerState texB_sampler : register(s1);

        float4 main(float2 uv : TEXCOORD0) : SV_Target
        {
            return texA.Sample(texA_sampler, uv) + texB.Sample(texB_sampler, uv);
        }
        """;

    private static Dx11CompiledShader.Binding sampled(String name, int slot, int samplerSlot) {
        return new Dx11CompiledShader.Binding(
            Dx11CompiledShader.Type.SAMPLED_IMAGE, name, slot, samplerSlot, null);
    }

    @Test
    void sharedSamplerRegisterKeepsOneDeclaration() {
        String hlsl = Dx11ShaderCompiler.rewriteSamplerRegisters(
            TWO_SAMPLERS, List.of(sampled("texA", 0, 3), sampled("texB", 1, 3)));

        assertTrue(hlsl.contains("SamplerState texA_sampler : register(s3);"), hlsl);
        assertFalse(hlsl.contains("SamplerState texB_sampler"),
            "fxc rejects two declarations on one register with X4500: " + hlsl);
        assertTrue(hlsl.contains("texB.Sample(texA_sampler, uv)"),
            "uses of the merged declaration must follow the surviving sampler: " + hlsl);
        assertTrue(hlsl.contains("Texture2D<float4> texA : register(t0);"),
            "SRV registers keep their slot");
        assertTrue(hlsl.contains("Texture2D<float4> texB : register(t1);"));
    }

    @Test
    void comparisonSamplersAreNotMergedIntoRegularSamplers() {
        String hlsl = """
            Texture2D<float4> color : register(t0);
            Texture2D<float4> shadowMap : register(t1);
            SamplerState color_sampler : register(s0);
            SamplerComparisonState shadow_sampler : register(s1);

            float4 main(float2 uv : TEXCOORD0, float ref : TEXCOORD1) : SV_Target
            {
                return color.Sample(color_sampler, uv)
                    + shadowMap.SampleCmp(shadow_sampler, uv, ref).xxxx;
            }
            """;
        String rewritten = Dx11ShaderCompiler.rewriteSamplerRegisters(
            hlsl, List.of(sampled("color", 0, 5), sampled("shadowMap", 1, 5)));

        assertTrue(rewritten.contains("SamplerState color_sampler : register(s5);"), rewritten);
        assertTrue(rewritten.contains(
            "SamplerComparisonState shadow_sampler : register(s5);"), rewritten);
        assertTrue(rewritten.contains("color.Sample(color_sampler, uv)"), rewritten);
        assertTrue(rewritten.contains("shadowMap.SampleCmp(shadow_sampler, uv, ref)"),
            "a comparison sampler is not interchangeable with a regular sampler: "
                + rewritten);
    }

    @Test
    void comparisonSamplerDeclarationsAreRewrittenToo() {
        String hlsl = """
            Texture2D<float4> shadowMap : register(t4);
            SamplerComparisonState shadow_sampler : register(s4);

            float4 main(float2 uv : TEXCOORD0, float ref : TEXCOORD1) : SV_Target
            {
                return shadowMap.SampleCmp(shadow_sampler, uv, ref).xxxx;
            }
            """;
        String rewritten = Dx11ShaderCompiler.rewriteSamplerRegisters(
            hlsl, List.of(sampled("shadowMap", 4, 1)));

        assertTrue(rewritten.contains(
            "SamplerComparisonState shadow_sampler : register(s1);"), rewritten);
        assertTrue(rewritten.contains("Texture2D<float4> shadowMap : register(t4);"));
    }

    @Test
    void identityPlanLeavesHlslUntouched() {
        assertEquals(
            TWO_SAMPLERS,
            Dx11ShaderCompiler.rewriteSamplerRegisters(
                TWO_SAMPLERS, List.of(sampled("texA", 0, 0), sampled("texB", 1, 1))));
    }

    @Test
    void uniformAndTexelBufferRegistersAreNotRewritten() {
        String hlsl = """
            Texture2D<int4> cows : register(t0);
            SamplerState only_sampler : register(s1);
            cbuffer Globals : register(b0) { float4 Color; };

            float4 main(float2 uv : TEXCOORD0) : SV_Target
            {
                return cows.Load(int3(0, 0, 0)) + float4(only_sampler.Sample(cows, uv).xyz, 1.0);
            }
            """;
        List<Dx11CompiledShader.Binding> bindings = List.of(
            new Dx11CompiledShader.Binding(
                Dx11CompiledShader.Type.UNIFORM_BUFFER, "Globals", 0, 0, null),
            new Dx11CompiledShader.Binding(
                Dx11CompiledShader.Type.TEXEL_BUFFER, "cows", 0, 0, TextureFormat.RGBA8),
            sampled("only", 1, 7));
        String rewritten = Dx11ShaderCompiler.rewriteSamplerRegisters(hlsl, bindings);

        assertTrue(rewritten.contains("cbuffer Globals : register(b0)"));
        assertTrue(rewritten.contains("Texture2D<int4> cows : register(t0)"));
        assertTrue(rewritten.contains("only_sampler : register(s7);"),
            "the sampled-image binding's plan register applies");
        assertFalse(rewritten.contains("register(s1);"), "no sampler keeps the SRV slot");
    }
}
