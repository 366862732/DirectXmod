package com.xgdt.dx11.dx11;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * GL texture swizzles are applied by rewriting sampled texture calls in HLSL,
 * because D3D11 has no swizzle state.  The rewrite must touch only real calls,
 * balance nested parentheses and comments, and leave comparison lookups and
 * malformed input untouched.
 */
class Dx11ShaderCompilerSwizzleTest {
    private static final int RED = 0x1903;
    private static final int GREEN = 0x1904;
    private static final int BLUE = 0x1905;
    private static final int ALPHA = 0x1906;
    private static final int ZERO = 0;
    private static final int ONE = 1;

    private static Map<String, int[]> swizzle(String name, int r, int g, int b, int a) {
        Map<String, int[]> map = new LinkedHashMap<>();
        map.put(name, new int[] {r, g, b, a});
        return map;
    }

    private static int occurrences(String text, String needle) {
        int count = 0;
        for (int at = text.indexOf(needle); at >= 0; at = text.indexOf(needle, at + 1)) {
            ++count;
        }
        return count;
    }

    @Test
    void identitySwizzleReturnsTheSameSource() {
        String hlsl = """
            Texture2D<float4> texA : register(t0);
            SamplerState texA_sampler : register(s0);
            float4 main(float2 uv : TEXCOORD0) : SV_Target
            {
                return texA.Sample(texA_sampler, uv);
            }
            """;
        String rewritten = Dx11ShaderCompiler.rewriteTextureSwizzles(
            hlsl, swizzle("texA", RED, GREEN, BLUE, ALPHA));
        assertSame(hlsl, rewritten, "identity swizzle must not rewrite anything");
    }

    @Test
    void sampleAndSampleLevelAreWrappedWithComponentRearrange() {
        String hlsl = """
            Texture2D<float4> texA : register(t0);
            SamplerState texA_sampler : register(s0);
            float4 main(float2 uv : TEXCOORD0) : SV_Target
            {
                float4 a = texA.Sample(texA_sampler, uv);
                float4 b = texA.SampleLevel(texA_sampler, uv * 2.0, 0.0);
                return a + b;
            }
            """;
        String rewritten = Dx11ShaderCompiler.rewriteTextureSwizzles(
            hlsl, swizzle("texA", BLUE, GREEN, RED, ONE));

        assertTrue(rewritten.contains("float4 _glswz_f_bgr1(float4 v);"), rewritten);
        assertTrue(rewritten.contains(
            "float4 _glswz_f_bgr1(float4 v) { return float4(v.z, v.y, v.x, 1.0); }"),
            rewritten);
        assertTrue(rewritten.contains(
            "_glswz_f_bgr1(texA.Sample(texA_sampler, uv))"), rewritten);
        assertTrue(rewritten.contains(
            "_glswz_f_bgr1(texA.SampleLevel(texA_sampler, uv * 2.0, 0.0))"), rewritten);
    }

    @Test
    void commentsAndNestedParenthesesDoNotUnbalanceTheCall() {
        String hlsl = """
            Texture2D<float4> texA : register(t0);
            SamplerState texA_sampler : register(s0);
            float4 main(float2 uv : TEXCOORD0) : SV_Target
            {
                // texA.Sample(texA_sampler, uv) in a line comment is not a call
                /* texA.Sample(texA_sampler, uv) in a block comment too */
                return texA.Sample(texA_sampler, (uv + /* ) */ float2(0.25, 0.5)));
            }
            """;
        String rewritten = Dx11ShaderCompiler.rewriteTextureSwizzles(
            hlsl, swizzle("texA", BLUE, GREEN, RED, ONE));

        assertTrue(rewritten.contains(
            "_glswz_f_bgr1(texA.Sample(texA_sampler, (uv + /* ) */ float2(0.25, 0.5))))"),
            rewritten);
        assertTrue(rewritten.contains("// texA.Sample(texA_sampler, uv) in a line comment"),
            "comments must be preserved verbatim");
        assertTrue(rewritten.contains("/* texA.Sample(texA_sampler, uv) in a block comment too */"),
            "comments must be preserved verbatim");
        assertEquals(1, occurrences(rewritten, "_glswz_f_bgr1(texA.Sample"),
            "only the live call is wrapped");
    }

    @Test
    void integerAndUnsignedTexturesUseMatchingLiterals() {
        String hlsl = """
            Texture2D<int4> texI : register(t0);
            Texture2D<uint4> texU : register(t1);
            SamplerState s0 : register(s0);
            SamplerState s1 : register(s1);
            float4 main(float2 uv : TEXCOORD0) : SV_Target
            {
                int4 i = texI.Sample(s0, uv);
                uint4 u = texU.Sample(s1, uv);
                return float4(i) + float4(u);
            }
            """;
        Map<String, int[]> map = new LinkedHashMap<>();
        map.put("texI", new int[] {GREEN, ZERO, RED, ONE});
        map.put("texU", new int[] {ONE, BLUE, ZERO, ALPHA});
        String rewritten = Dx11ShaderCompiler.rewriteTextureSwizzles(hlsl, map);

        assertTrue(rewritten.contains(
            "int4 _glswz_i_g0r1(int4 v) { return int4(v.y, 0, v.x, 1); }"), rewritten);
        assertTrue(rewritten.contains(
            "uint4 _glswz_u_1b0a(uint4 v) { return uint4(1u, v.z, 0u, v.w); }"), rewritten);
        assertTrue(rewritten.contains("_glswz_i_g0r1(texI.Sample(s0, uv))"), rewritten);
        assertTrue(rewritten.contains("_glswz_u_1b0a(texU.Sample(s1, uv))"), rewritten);
    }

    @Test
    void comparisonCallsAreLeftUntouchedAndGetNoWrapper() {
        String hlsl = """
            Texture2D<float4> shadowMap : register(t0);
            SamplerComparisonState shadow_sampler : register(s0);
            float4 main(float4 p : TEXCOORD0) : SV_Target
            {
                float s = shadowMap.SampleCmpLevelZero(shadow_sampler, p.xy, p.z);
                return float4(s, 0.0, 0.0, 1.0);
            }
            """;
        String rewritten = Dx11ShaderCompiler.rewriteTextureSwizzles(
            hlsl, swizzle("shadowMap", RED, RED, RED, ONE));
        assertSame(hlsl, rewritten);
        assertFalse(rewritten.contains("_glswz_"));
    }

    @Test
    void getDimensionsAndUnknownMethodsAreLeftUntouched() {
        String hlsl = """
            Texture2D<float4> texA : register(t0);
            SamplerState texA_sampler : register(s0);
            float4 main(float2 uv : TEXCOORD0) : SV_Target
            {
                uint w, h;
                texA.GetDimensions(w, h);
                float lod = texA.CalculateLevelOfDetail(texA_sampler, uv);
                return float4(w, h, lod, 1.0);
            }
            """;
        String rewritten = Dx11ShaderCompiler.rewriteTextureSwizzles(
            hlsl, swizzle("texA", BLUE, GREEN, RED, ONE));
        assertSame(hlsl, rewritten);
    }

    @Test
    void gatherRemapsTheGatheredSourceChannelInsteadOfWrappingNeighbours() {
        String gatherHlsl = """
            Texture2D<float4> texA : register(t0);
            SamplerState texA_sampler : register(s0);
            float4 main(float2 uv : TEXCOORD0) : SV_Target
            {
                float4 g = texA.Gather(texA_sampler, uv);
                float4 h = texA.GatherGreen(texA_sampler, uv);
                return g + h;
            }
            """;
        // Swizzle B,G,R,1 maps output R -> source B and output G -> source G.
        String gathered = Dx11ShaderCompiler.rewriteTextureSwizzles(
            gatherHlsl, swizzle("texA", BLUE, GREEN, RED, ONE));
        assertTrue(gathered.contains("texA.GatherBlue(texA_sampler, uv)"), gathered);
        assertTrue(gathered.contains("texA.GatherGreen(texA_sampler, uv)"), gathered);
        assertFalse(gathered.contains("_glswz_"), gathered);

        // A constant swizzle channel yields a constant gather result.
        String constants = Dx11ShaderCompiler.rewriteTextureSwizzles(
            gatherHlsl, swizzle("texA", ZERO, ONE, RED, GREEN));
        assertTrue(constants.contains("float4(0.0, 0.0, 0.0, 0.0)"), constants);
        assertTrue(constants.contains("float4(1.0, 1.0, 1.0, 1.0)"), constants);

        String malformed = """
            Texture2D<float4> texA : register(t0);
            float4 main(float2 uv : TEXCOORD0) : SV_Target
            {
                return texA.Sample(uv;
            }
            """;
        assertSame(malformed, Dx11ShaderCompiler.rewriteTextureSwizzles(
            malformed, swizzle("texA", BLUE, GREEN, RED, ONE)),
            "an unbalanced call must never produce broken HLSL");
    }

    @Test
    void sampleCmpIsNoOpForRgbSourcesAndConstantForZeroOrOne() {
        String cmp = """
            Texture2D<float4> shadowMap : register(t0);
            SamplerComparisonState shadow_sampler : register(s0);
            float4 main(float2 uv : TEXCOORD0, float ref : TEXCOORD1) : SV_Target
            {
                return float4(shadowMap.SampleCmpLevelZero(shadow_sampler, uv, ref), 0.0, 0.0, 1.0);
            }
            """;
        assertSame(cmp, Dx11ShaderCompiler.rewriteTextureSwizzles(
            cmp, swizzle("shadowMap", GREEN, RED, BLUE, ONE)));
        String zero = Dx11ShaderCompiler.rewriteTextureSwizzles(
            cmp, swizzle("shadowMap", ZERO, RED, BLUE, ONE));
        assertTrue(zero.contains("float4(0.0, 0.0, 0.0, 1.0)"), zero);
        String one = Dx11ShaderCompiler.rewriteTextureSwizzles(
            cmp, swizzle("shadowMap", ONE, RED, BLUE, ONE));
        assertTrue(one.contains("float4(1.0, 0.0, 0.0, 1.0)"), one);
    }

    @Test
    void stringLiteralsAreNotRewritten() {
        String hlsl = """
            Texture2D<float4> texA : register(t0);
            SamplerState texA_sampler : register(s0);
            float4 main(float2 uv : TEXCOORD0) : SV_Target
            {
                // "texA.Sample(texA_sampler, uv)" inside a string is text only
                string fake = "texA.Sample(texA_sampler, uv)";
                return texA.Sample(texA_sampler, uv);
            }
            """;
        String rewritten = Dx11ShaderCompiler.rewriteTextureSwizzles(
            hlsl, swizzle("texA", BLUE, GREEN, RED, ONE));
        assertEquals(1, occurrences(rewritten, "_glswz_f_bgr1(texA.Sample"),
            "only the live call is wrapped");
        assertTrue(rewritten.contains("string fake = \"texA.Sample(texA_sampler, uv)\";"),
            "string literal must stay verbatim");
    }

    @Test
    void sharedWrapperSurvivesAnUnusedTextureWithTheSameSwizzle() {
        String hlsl = """
            Texture2D<float4> usedTex : register(t0);
            Texture2D<float4> unusedTex : register(t1);
            SamplerState used_sampler : register(s0);
            float4 main(float2 uv : TEXCOORD0) : SV_Target
            {
                return usedTex.Sample(used_sampler, uv);
            }
            """;
        Map<String, int[]> map = new LinkedHashMap<>();
        map.put("usedTex", new int[] {BLUE, GREEN, RED, ONE});
        map.put("unusedTex", new int[] {BLUE, GREEN, RED, ONE});
        String rewritten = Dx11ShaderCompiler.rewriteTextureSwizzles(hlsl, map);

        assertTrue(rewritten.contains("float4 _glswz_f_bgr1(float4 v);"), rewritten);
        assertTrue(rewritten.contains(
            "float4 _glswz_f_bgr1(float4 v) { return float4(v.z, v.y, v.x, 1.0); }"),
            rewritten);
        assertTrue(rewritten.contains("_glswz_f_bgr1(usedTex.Sample(used_sampler, uv))"),
            rewritten);
    }

    @Test
    void multipleCallsAndUnusedTexturesShareWrapperNames() {
        String hlsl = """
            Texture2D<float4> texA : register(t0);
            Texture2D<float4> texB : register(t1);
            SamplerState s0 : register(s0);
            SamplerState s1 : register(s1);
            float4 main(float2 uv : TEXCOORD0) : SV_Target
            {
                return texA.Sample(s0, uv) + texB.Sample(s1, uv * 2.0);
            }
            """;
        Map<String, int[]> map = new LinkedHashMap<>();
        map.put("texA", new int[] {ALPHA, BLUE, GREEN, RED});
        map.put("texB", new int[] {ALPHA, BLUE, GREEN, RED});
        String rewritten = Dx11ShaderCompiler.rewriteTextureSwizzles(hlsl, map);

        assertEquals(1, occurrences(rewritten, "float4 _glswz_f_abgr(float4 v);"),
            "one prototype for the shared swizzle");
        assertTrue(rewritten.contains(
            "float4 _glswz_f_abgr(float4 v) { return float4(v.w, v.z, v.y, v.x); }"),
            rewritten);
        assertTrue(rewritten.contains("_glswz_f_abgr(texA.Sample(s0, uv))"), rewritten);
        assertTrue(rewritten.contains("_glswz_f_abgr(texB.Sample(s1, uv * 2.0))"), rewritten);
    }
}
