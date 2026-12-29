package com.xgdt.dx11.dx11;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Map;
import org.junit.jupiter.api.Test;

/** Un-normalized integer vertex data must reach the shader as its raw value. */
class Dx11ShaderCompilerIntegerInputTest {
    private static final String VERTEX_HLSL = """
        struct SPIRV_Cross_Input
        {
            float2 mc_midTexCoord : TEXCOORD0;
            float4 at_midBlock : TEXCOORD1;
            float2 normalizedUv : TEXCOORD2;
            uint2 realInteger : TEXCOORD3;
        };

        SPIRV_Cross_Output main(SPIRV_Cross_Input stage_input)
        {
            float2 _30 = stage_input.mc_midTexCoord;
            float4 _31 = stage_input.at_midBlock;
            float2 _32 = stage_input.normalizedUv;
            uint2 _33 = stage_input.realInteger;
            return stage_output;
        }
        """;

    @Test
    void rawIntegerMembersAreCastBackToFloat() {
        String hlsl = Dx11ShaderCompiler.rewriteIntegerVertexInputs(
            VERTEX_HLSL,
            Map.of("mc_midTexCoord", 36, "at_midBlock", 32));  // R16G16_UINT, R8G8B8A8_SINT

        assertTrue(hlsl.contains("uint2 mc_midTexCoord : TEXCOORD0;"), hlsl);
        assertTrue(hlsl.contains("int4 at_midBlock : TEXCOORD1;"), hlsl);
        assertTrue(hlsl.contains(
            "float2 _30 = ((float2)stage_input.mc_midTexCoord);"), hlsl);
        assertTrue(hlsl.contains(
            "float4 _31 = ((float4)stage_input.at_midBlock);"), hlsl);
    }

    @Test
    void normalizedAndRealIntegerInputsAreUntouched() {
        String hlsl = Dx11ShaderCompiler.rewriteIntegerVertexInputs(
            VERTEX_HLSL,
            Map.of("mc_midTexCoord", 36, "at_midBlock", 32));

        assertTrue(hlsl.contains("float2 normalizedUv : TEXCOORD2;"), hlsl);
        assertTrue(hlsl.contains("float2 _32 = stage_input.normalizedUv;"), hlsl);
        assertTrue(hlsl.contains("uint2 realInteger : TEXCOORD3;"), hlsl);
        assertTrue(hlsl.contains("uint2 _33 = stage_input.realInteger;"), hlsl);
        assertFalse(hlsl.contains("((float2)stage_input.normalizedUv)"), hlsl);
    }

    @Test
    void absentAttributeLeavesTheShaderAlone() {
        String hlsl = Dx11ShaderCompiler.rewriteIntegerVertexInputs(
            VERTEX_HLSL, Map.of("notPresent", 36));

        assertTrue(hlsl.contains("float2 mc_midTexCoord : TEXCOORD0;"), hlsl);
        assertTrue(hlsl.contains("float2 _30 = stage_input.mc_midTexCoord;"), hlsl);
    }
}
