package com.xgdt.dx11.dx11;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.IntBuffer;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

class Dx11IntermediaryShaderModuleTest {
    private static final String TERRAIN_HLSL = """
        struct SPIRV_Cross_Input
        {
            float3 Position : POSITION;
            float4 Color : TEXCOORD0;
            float2 UV0 : TEXCOORD1;
            int2 UV2 : TEXCOORD2;
            float3 Normal : TEXCOORD3;
        };

        struct SPIRV_Cross_Output
        {
            float4 gl_Position : SV_Position;
        };

        SPIRV_Cross_Output main(SPIRV_Cross_Input stage_input)
        {
            float3 Position = stage_input.Position;
            float4 Color = stage_input.Color;
            float2 UV0 = stage_input.UV0;
            int2 UV2 = stage_input.UV2;
            float3 Normal = stage_input.Normal;
            SPIRV_Cross_Output stage_output;
            return stage_output;
        }
        """;

    @Test
    void dropsVertexInputsMissingFromTheCompactFormat() {
        String stripped = Dx11IntermediaryShaderModule.removeInputMembers(
            TERRAIN_HLSL, Set.of("Normal"), null, Set.of(), true);

        assertTrue(stripped.contains("Position : POSITION"));
        assertTrue(stripped.contains("Color : TEXCOORD0"));
        assertTrue(stripped.contains("UV0 : TEXCOORD1"));
        assertTrue(stripped.contains("UV2 : TEXCOORD2"));
        assertFalse(stripped.contains("Normal : TEXCOORD3"));
        assertFalse(stripped.contains("stage_input.Normal"));
        assertTrue(stripped.contains("SPIRV_Cross_Output main(SPIRV_Cross_Input stage_input)"));
    }

    @Test
    void keepsSystemValueInputsWhenStrippingVertexAttributes() {
        String hlsl = """
            struct SPIRV_Cross_Input
            {
                uint gl_VertexID : SV_VertexID;
                float3 Normal : TEXCOORD0;
            };

            SPIRV_Cross_Output main(SPIRV_Cross_Input stage_input)
            {
                uint id = stage_input.gl_VertexID;
                float3 normal = stage_input.Normal;
                SPIRV_Cross_Output stage_output;
                return stage_output;
            }
            """;

        String stripped = Dx11IntermediaryShaderModule.removeInputMembers(
            hlsl, Set.of("Normal", "gl_VertexID"), null, Set.of(), true);

        assertTrue(stripped.contains("gl_VertexID : SV_VertexID"));
        assertTrue(stripped.contains("stage_input.gl_VertexID"));
        assertFalse(stripped.contains("Normal : TEXCOORD0"));
        assertFalse(stripped.contains("stage_input.Normal"));
    }

    private static final String VERTEX_OUTPUTS = """
        struct SPIRV_Cross_Output
        {
            float iris_FogFragCoord : TEXCOORD0;
            float2 texCoord : TEXCOORD1;
            float3 sunVec : TEXCOORD2;
            float3 upVec : TEXCOORD3;
            float3 eastVec : TEXCOORD4;
            float4 gl_Position : SV_Position;
        };
        """;

    private static final String FRAGMENT_INPUTS = """
        struct SPIRV_Cross_Input
        {
            float2 texCoord : TEXCOORD1;
            float3 sunVec : TEXCOORD2;
            float3 upVec : TEXCOORD3;
            float4 gl_FragCoord : SV_Position;
        };
        """;

    @Test
    void mirrorsPrecedingVertexOutputsIntoTheFragmentInputSignature() {
        String mirrored = Dx11IntermediaryShaderModule.mirrorVertexOutputs(
            VERTEX_OUTPUTS, FRAGMENT_INPUTS);

        assertTrue(mirrored.contains("float iris_FogFragCoord : TEXCOORD0;"), mirrored);
        assertTrue(
            mirrored.indexOf("float iris_FogFragCoord : TEXCOORD0;")
                < mirrored.indexOf("float2 texCoord : TEXCOORD1;"),
            "the missing TEXCOORD0 must precede the fragment's first input: " + mirrored);
        assertTrue(mirrored.contains("float2 texCoord : TEXCOORD1;"), mirrored);
        assertTrue(mirrored.contains("float3 sunVec : TEXCOORD2;"), mirrored);
        assertTrue(mirrored.contains("float3 upVec : TEXCOORD3;"), mirrored);
        assertFalse(mirrored.contains("eastVec"),
            "outputs after the last fragment input do not affect packing: " + mirrored);
        assertEquals(1, countOccurrences(mirrored, "SV_Position"), mirrored);
        assertTrue(mirrored.indexOf("float4 gl_FragCoord : SV_Position;")
            > mirrored.indexOf("float3 upVec : TEXCOORD3;"), mirrored);
        assertEquals(mirrored, Dx11IntermediaryShaderModule.mirrorVertexOutputs(
            VERTEX_OUTPUTS, mirrored), "mirroring must be idempotent");
    }

    @Test
    void insertsMembersForGapsBeforeLaterFragmentInputs() {
        String vertex = """
            struct SPIRV_Cross_Output
            {
                float4 color : TEXCOORD0;
                float2 uv : TEXCOORD1;
                float3 normal : TEXCOORD2;
                float4 gl_Position : SV_Position;
            };
            """;
        String fragment = """
            struct SPIRV_Cross_Input
            {
                float4 color : TEXCOORD0;
                float3 normal : TEXCOORD2;
            };
            """;

        String mirrored = Dx11IntermediaryShaderModule.mirrorVertexOutputs(vertex, fragment);

        assertTrue(mirrored.indexOf("float2 uv : TEXCOORD1;")
            < mirrored.indexOf("float3 normal : TEXCOORD2;"), mirrored);
        assertTrue(mirrored.contains("float4 color : TEXCOORD0;"), mirrored);
    }

    @Test
    void preservesFragmentInterpolationModifiers() {
        String fragment = """
            struct SPIRV_Cross_Input
            {
                float3 flatNormal : TEXCOORD1;
                float4 gl_FragCoord : SV_Position;
            };
            """.replace("float3 flatNormal", "nointerpolation float3 flatNormal");
        String vertex = """
            struct SPIRV_Cross_Output
            {
                float fog : TEXCOORD0;
                float3 normal : TEXCOORD1;
                float4 gl_Position : SV_Position;
            };
            """;

        String mirrored = Dx11IntermediaryShaderModule.mirrorVertexOutputs(vertex, fragment);

        assertTrue(mirrored.contains("nointerpolation float3 flatNormal : TEXCOORD1;"), mirrored);
        assertTrue(mirrored.contains("float fog : TEXCOORD0;"), mirrored);
    }

    @Test
    void allocatesOutputLocationsAfterMultiLocationFootprints() {
        List<Dx11IntermediaryShaderModule.SpvVariable> outputs = List.of(
            variable("uv", 1),
            variable("scene_pos", 1),
            variable("tint", 1),
            variable("material_mask", 1),
            variable("tbn", 3),
            variable("light_levels", 1),
            variable("vanilla_ao", 1));

        assertArrayEquals(new int[] {0, 1, 2, 3, 4, 7, 8},
            Dx11IntermediaryShaderModule.outputBaseLocations(outputs),
            "a mat3 must reserve three locations so the next varying starts at 7");
    }

    @Test
    void matrixFootprintUsesTheHlslColumnCount() {
        assertEquals(3, Dx11IntermediaryShaderModule.matrixLocationCount(2, 3),
            "float2x3 expands to three TEXCOORD semantics");
        assertEquals(4, Dx11IntermediaryShaderModule.matrixLocationCount(2, 4),
            "float2x4 expands to four TEXCOORD semantics");
        assertEquals(3, Dx11IntermediaryShaderModule.matrixLocationCount(3, 3),
            "float3x3 expands to three TEXCOORD semantics");
        assertEquals(1, Dx11IntermediaryShaderModule.matrixLocationCount(1, 4),
            "a vector takes one semantic");
    }

    @Test
    void allocatesOutputLocationsAfterStructFootprints() {
        List<Dx11IntermediaryShaderModule.SpvVariable> outputs = List.of(
            variable("ambient_color", 1),
            variable("clouds_params", 11),
            variable("fog_params", 3),
            variable("aurora_data", 2));

        assertArrayEquals(new int[] {0, 1, 12, 15},
            Dx11IntermediaryShaderModule.outputBaseLocations(outputs),
            "struct and matrix varyings must reserve their expanded semantics");
    }

    @Test
    void ordersFragmentOutputsByDeclaredLocation() {
        // SPIRV-Cross can list the location-1 output before the location-0
        // output.  A deferred pass writes the lit scene at location 0
        // and clears another target at location 1; reflection order must not
        // swap those render targets.
        ByteBuffer words = ByteBuffer.allocateDirect(3 * 4).order(ByteOrder.nativeOrder());
        IntBuffer spirv = words.asIntBuffer();
        spirv.put(0, 1);
        spirv.put(1, 0);
        List<Dx11IntermediaryShaderModule.SpvVariable> outputs = List.of(
            variable("colortex3_clear", 0, 1),
            variable("fragment_color", 1, 1));

        List<Dx11IntermediaryShaderModule.SpvVariable> ordered =
            Dx11IntermediaryShaderModule.sortedOutputsByLocation(outputs, spirv);

        assertEquals(List.of("fragment_color", "colortex3_clear"),
            ordered.stream().map(Dx11IntermediaryShaderModule.SpvVariable::name).toList());
        assertArrayEquals(new int[] {0, 1},
            Dx11IntermediaryShaderModule.outputBaseLocations(ordered),
            "location 0 must stay render target 0");
    }

    @Test
    void ordersOutputsBeforeAllocatingMatrixFootprints() {
        ByteBuffer words = ByteBuffer.allocateDirect(4 * 4).order(ByteOrder.nativeOrder());
        IntBuffer spirv = words.asIntBuffer();
        spirv.put(0, 4);
        spirv.put(1, 0);
        spirv.put(2, 1);
        spirv.put(3, 2);
        List<Dx11IntermediaryShaderModule.SpvVariable> outputs = List.of(
            variable("tint", 0, 1),
            variable("scene_pos", 1, 1),
            variable("tbn", 2, 3),
            variable("light_levels", 3, 1));

        List<Dx11IntermediaryShaderModule.SpvVariable> ordered =
            Dx11IntermediaryShaderModule.sortedOutputsByLocation(outputs, spirv);

        assertArrayEquals(new int[] {0, 1, 4, 5},
            Dx11IntermediaryShaderModule.outputBaseLocations(ordered),
            "a matrix must reserve its footprint after the earlier varyings");
    }

    @Test
    void injectsVertexIdOffsetIntoUnsignedSystemInput() {
        String hlsl = """
            struct SPIRV_Cross_Input
            {
                uint gl_VertexIndex : SV_VertexID;
            };

            struct SPIRV_Cross_Output
            {
                float4 gl_Position : SV_Position;
            };

            static int gl_VertexIndex;

            SPIRV_Cross_Output main(SPIRV_Cross_Input stage_input)
            {
                gl_VertexIndex = int(stage_input.gl_VertexIndex);
                SPIRV_Cross_Output stage_output;
                return stage_output;
            }
            """;

        Dx11IntermediaryShaderModule.VertexIdRewrite rewrite =
            Dx11IntermediaryShaderModule.rewriteVertexIdOffset(hlsl);

        assertTrue(rewrite.usesVertexId());
        assertTrue(rewrite.hlsl().contains(
            "cbuffer Dx11SystemVertexOffset : register(b13)"));
        assertTrue(rewrite.hlsl().contains("uint _dx11VertexIdOffset;"));
        assertTrue(rewrite.hlsl().contains("uint _dx11VertexIdRaw : SV_VertexID;"));
        assertFalse(rewrite.hlsl().contains("stage_input.gl_VertexIndex"));
        assertTrue(rewrite.hlsl().contains(
            "int((stage_input._dx11VertexIdRaw + _dx11VertexIdOffset))"),
            rewrite.hlsl());
    }

    @Test
    void wrapsSignedVertexIdInUnsignedOffsetArithmetic() {
        String hlsl = """
            struct SPIRV_Cross_Input
            {
                int gl_VertexIndex : SV_VertexID;
            };

            SPIRV_Cross_Output main(SPIRV_Cross_Input stage_input)
            {
                int id = stage_input.gl_VertexIndex;
                SPIRV_Cross_Output stage_output;
                return stage_output;
            }
            """;

        Dx11IntermediaryShaderModule.VertexIdRewrite rewrite =
            Dx11IntermediaryShaderModule.rewriteVertexIdOffset(hlsl);

        assertTrue(rewrite.usesVertexId());
        assertTrue(rewrite.hlsl().contains(
            "int(uint(stage_input._dx11VertexIdRaw) + _dx11VertexIdOffset)"),
            rewrite.hlsl());
        assertFalse(rewrite.hlsl().contains("stage_input.gl_VertexIndex"));
    }

    @Test
    void leavesShadersWithoutVertexIdUntouched() {
        String hlsl = """
            struct SPIRV_Cross_Input
            {
                float3 Position : POSITION;
            };

            SPIRV_Cross_Output main(SPIRV_Cross_Input stage_input)
            {
                float3 p = stage_input.Position;
                SPIRV_Cross_Output stage_output;
                return stage_output;
            }
            """;

        Dx11IntermediaryShaderModule.VertexIdRewrite rewrite =
            Dx11IntermediaryShaderModule.rewriteVertexIdOffset(hlsl);

        assertFalse(rewrite.usesVertexId());
        assertEquals(hlsl, rewrite.hlsl());
    }

    private static Dx11IntermediaryShaderModule.SpvVariable variable(
        String name, int locationCount) {
        return new Dx11IntermediaryShaderModule.SpvVariable(
            name, 0, 0, true, locationCount);
    }

    private static Dx11IntermediaryShaderModule.SpvVariable variable(
        String name, int locationOffset, int locationCount) {
        return new Dx11IntermediaryShaderModule.SpvVariable(
            name, locationOffset, 0, true, locationCount);
    }

    @Test
    void leavesFragmentsWithoutPackedInputsAlone() {
        String fragment = """
            struct SPIRV_Cross_Input
            {
                float4 gl_FragCoord : SV_Position;
            };
            """;

        assertEquals(fragment, Dx11IntermediaryShaderModule.mirrorVertexOutputs(
            VERTEX_OUTPUTS, fragment));
    }

    private static int countOccurrences(String text, String needle) {
        int count = 0;
        int index = 0;
        while ((index = text.indexOf(needle, index)) >= 0) {
            ++count;
            index += needle.length();
        }
        return count;
    }

    @Test
    void renamesReservedLocalNamesButNotInterfaceNames() {
        ByteBuffer spirv = ByteBuffer.allocateDirect(4 * 64).order(ByteOrder.LITTLE_ENDIAN);
        spirv.putInt(0x07230203);  // magic
        spirv.putInt(0x00010000);  // version
        spirv.putInt(0);           // generator
        spirv.putInt(20);          // bound
        spirv.putInt(0);           // schema

        opName(spirv, 1, "new");   // function
        opName(spirv, 2, "new");   // function parameter
        opName(spirv, 3, "new");   // local variable
        opName(spirv, 4, "new");   // stage input (must stay untouched)
        opName(spirv, 5, "new");   // struct type (renamed)
        opName(spirv, 6, "new");   // uniform block type (must stay untouched)
        opMemberName(spirv, 5, 0, "new");  // struct member (renamed)
        opMemberName(spirv, 6, 0, "new");  // block member (must stay untouched)

        instruction(spirv, 30, 2, 5);           // OpTypeStruct id 5
        instruction(spirv, 30, 2, 6);           // OpTypeStruct id 6
        instruction(spirv, 71, 3, 6, 2);        // OpDecorate id 6 Block
        instruction(spirv, 54, 5, 5, 1, 0, 0);  // OpFunction, result id 1
        instruction(spirv, 55, 3, 5, 2);        // OpFunctionParameter, id 2
        instruction(spirv, 59, 4, 5, 3, 7);     // OpVariable Function, id 3
        instruction(spirv, 59, 4, 5, 4, 1);     // OpVariable Input, id 4
        spirv.flip();

        Dx11IntermediaryShaderModule.sanitizeHlslReservedNames(spirv);

        assertEquals("ne0", nameOf(spirv, 1));
        assertEquals("ne1", nameOf(spirv, 2));
        assertEquals("ne2", nameOf(spirv, 3));
        assertEquals("new", nameOf(spirv, 4));
        assertEquals("ne3", nameOf(spirv, 5));
        assertEquals("new", nameOf(spirv, 6));
        assertEquals("ne4", memberNameOf(spirv, 5, 0));
        assertEquals("new", memberNameOf(spirv, 6, 0));
    }

    private static void opName(ByteBuffer spirv, int id, String name) {
        byte[] bytes = name.getBytes(java.nio.charset.StandardCharsets.UTF_8);
        instruction(spirv, 5, 3, id, 0);
        int base = spirv.position() - 4;
        for (int i = 0; i < bytes.length; ++i) {
            spirv.put(base + i, bytes[i]);
        }
    }

    private static void opMemberName(ByteBuffer spirv, int typeId, int member, String name) {
        byte[] bytes = name.getBytes(java.nio.charset.StandardCharsets.UTF_8);
        instruction(spirv, 6, 4, typeId, member, 0);
        int base = spirv.position() - 4;
        for (int i = 0; i < bytes.length; ++i) {
            spirv.put(base + i, bytes[i]);
        }
    }

    private static void instruction(ByteBuffer spirv, int opcode, int size, int... operands) {
        spirv.putInt((size << 16) | opcode);
        for (int operand : operands) {
            spirv.putInt(operand);
        }
    }

    private static String nameOf(ByteBuffer spirv, int id) {
        IntBuffer words = spirv.duplicate().order(spirv.order()).asIntBuffer();
        for (int index = 5; index < words.limit(); ) {
            int instruction = words.get(index);
            int size = instruction >>> 16;
            int opcode = instruction & 0xFFFF;
            if (opcode == 5 && words.get(index + 1) == id) {
                return Dx11IntermediaryShaderModule.readSpirvName(spirv, index, size);
            }
            index += size;
        }
        return null;
    }

    private static String memberNameOf(ByteBuffer spirv, int typeId, int member) {
        IntBuffer words = spirv.duplicate().order(spirv.order()).asIntBuffer();
        for (int index = 5; index < words.limit(); ) {
            int instruction = words.get(index);
            int size = instruction >>> 16;
            int opcode = instruction & 0xFFFF;
            if (opcode == 6 && words.get(index + 1) == typeId
                && words.get(index + 2) == member) {
                return Dx11IntermediaryShaderModule.readSpirvName(spirv, index, size, 3);
            }
            index += size;
        }
        return null;
    }
}
