package com.xgdt.dx11.dx11;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

/**
 * Regression coverage for a shader-pack-shaped source: a prefixed struct type,
 * matrices, integer uniforms, samplers and an explicit std140 block all in one
 * translation unit.  The source is a trimmed, self-contained deferred stage
 * rather than a file from a test machine.
 */
class WrapUniformsPrefixedShapeTest {
    private static final String DEFERRED = """
        #version 330 core
        struct iris_FogParameters {
            vec4 color;
            float density;
            float start;
            float end;
        };
        uniform iris_FogParameters iris_Fog;
        uniform mat4 gbufferProjection;
        uniform mat4 gbufferProjectionInverse;
        uniform vec3 cameraPosition;
        uniform vec3 previousCameraPosition;
        uniform ivec2 eyeBrightness;
        uniform float frameTimeCounter;
        uniform bool isEyeInWater;
        uniform float nightVision;
        uniform sampler2D colortex0;
        uniform sampler2DShadow shadowtex0;
        uniform sampler2D noisetex;
        layout(std140) uniform ChunkData {
            ivec4 u_chunkFades[64];
        };
        out vec2 texcoord;
        void main() {
            vec4 clip = gbufferProjection * vec4(cameraPosition, 1.0);
            gl_Position = clip;
            texcoord = vec2(float(isEyeInWater) + frameTimeCounter);
        }
        """;

    @Test
    void prefixedStructSourceMovesOnlyDefaultUniforms() {
        GlCompatService.Wrapped wrapped = GlCompatService.wrapUniforms(DEFERRED);

        assertTrue(wrapped.members().contains("iris_FogParameters iris_Fog;"),
            "a struct-typed uniform becomes a block member");
        assertTrue(wrapped.members().contains("mat4 gbufferProjection;"));
        assertTrue(wrapped.members().contains("ivec2 eyeBrightness;"));
        assertTrue(wrapped.members().contains("bool isEyeInWater;"));
        assertTrue(wrapped.members().contains("vec3 cameraPosition;"));

        assertFalse(wrapped.stripped().contains("uniform mat4 gbufferProjection;"),
            "default uniforms leave the global scope");
        assertTrue(wrapped.stripped().contains("uniform sampler2D colortex0;"),
            "samplers keep their GL declarations");
        assertTrue(wrapped.stripped().contains("uniform sampler2DShadow shadowtex0;"));
        assertTrue(wrapped.stripped().contains("layout(std140) uniform ChunkData"),
            "an explicit block is left exactly as written");
        assertTrue(wrapped.stripped().contains("ivec4 u_chunkFades[64];"));
    }

    @Test
    void prefixedStructSourceInjectsBlockAfterTheStructItUses() {
        GlCompatService.Wrapped wrapped = GlCompatService.wrapUniforms(DEFERRED);
        String injected = GlCompatService.injectBlock(
            wrapped.stripped(), GlCompatService.mergeUniformMembers(wrapped, wrapped));

        int structStart = injected.indexOf("struct iris_FogParameters");
        int structEnd = injected.indexOf("};", structStart) + 2;
        int blockStart = injected.indexOf("layout(std140) uniform GlCompatUniforms");
        assertTrue(structStart >= 0 && blockStart >= 0, "both declarations are present");
        assertTrue(blockStart >= structEnd,
            "a block member of struct type requires the struct to be declared first");
        assertTrue(injected.indexOf("mat4 gbufferProjection;") > blockStart,
            "members are inside the injected block");
        assertEquals(1, countOccurrences(injected, "uniform GlCompatUniforms"),
            "the block is injected exactly once");
    }

    private static int countOccurrences(String text, String needle) {
        int count = 0;
        for (int i = text.indexOf(needle); i >= 0; i = text.indexOf(needle, i + 1)) {
            ++count;
        }
        return count;
    }
}
