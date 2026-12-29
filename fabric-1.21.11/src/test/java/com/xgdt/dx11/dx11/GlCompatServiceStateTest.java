package com.xgdt.dx11.dx11;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import com.mojang.blaze3d.pipeline.RenderPipeline;
import com.mojang.blaze3d.platform.DepthTestFunction;
import com.mojang.blaze3d.vertex.VertexFormat;
import com.mojang.blaze3d.vertex.VertexFormatElement;
import java.util.List;
import java.util.Map;
import net.minecraft.resources.Identifier;
import org.junit.jupiter.api.Test;

/**
 * Per-pipeline GL state registered before precompile: texture swizzle plans
 * and exact depth comparison overrides must be readable by the shader compiler
 * and native pipeline creation.
 */
class GlCompatServiceStateTest {
    private static final int RED = 0x1903;
    private static final int GREEN = 0x1904;
    private static final int BLUE = 0x1905;
    private static final int ALPHA = 0x1906;
    private static final int ONE = 1;

    private static GlCompatService.GlProgramHandle handle(int id, List<String> samplers) {
        Identifier vertexId = Identifier.fromNamespaceAndPath(
            "gl4dx11-glcompat", "programs/" + id + "/vsh");
        Identifier fragmentId = Identifier.fromNamespaceAndPath(
            "gl4dx11-glcompat", "programs/" + id + "/fsh");
        return new GlCompatService.GlProgramHandle(
            id, vertexId, fragmentId,
            List.of("aPosition"), Map.of(), Map.of(), samplers,
            List.of(), List.of());
    }

    private static VertexFormat positionFormat() {
        return VertexFormat.builder()
            .add("aPosition", VertexFormatElement.POSITION)
            .build();
    }

    @Test
    void buildPipelineRegistersSwizzlesAndDepthOverrideBeforeCompile() {
        GlCompatService.GlProgramHandle program = handle(30, List.of("colortex0", "colortex1"));
        int[] intended = {BLUE, GREEN, RED, ONE};
        Map<String, int[]> swizzles = Map.of("colortex0", intended);
        int depthFunc = 8;  // D3D11_COMPARISON_ALWAYS (GL_ALWAYS keeps depth writes)

        RenderPipeline pipeline = GlCompatService.buildPipeline(
            program, positionFormat(),
            List.of(new GlCompatService.CompatVertexInput("aPosition", 6, 0)), 12,
            VertexFormat.Mode.TRIANGLES,
            DepthTestFunction.LEQUAL_DEPTH_TEST, true, null, null,
            false, true, true, false,
            0.0f, 0.0f, false,
            null, swizzles, depthFunc);

        Map<String, int[]> stored = GlCompatService.samplerSwizzles(pipeline);
        assertEquals(1, stored.size());
        assertEquals(BLUE, stored.get("colortex0")[0]);
        assertEquals(GREEN, stored.get("colortex0")[1]);
        assertEquals(RED, stored.get("colortex0")[2]);
        assertEquals(ONE, stored.get("colortex0")[3]);
        assertEquals(depthFunc, GlCompatService.depthFuncOverride(pipeline));

        // Registration copies the array so later GL state changes cannot
        // mutate the plan a compile already consumed.
        intended[0] = RED;
        assertEquals(BLUE, GlCompatService.samplerSwizzles(pipeline).get("colortex0")[0],
            "registration must clone the swizzle array");
    }

    @Test
    void pipelinesWithoutCompatibilityStateHaveNoPlanOrOverride() {
        GlCompatService.GlProgramHandle program = handle(31, List.of("texture"));
        RenderPipeline pipeline = GlCompatService.buildPipeline(
            program, positionFormat(),
            List.of(new GlCompatService.CompatVertexInput("aPosition", 6, 0)), 12,
            VertexFormat.Mode.TRIANGLES,
            DepthTestFunction.NO_DEPTH_TEST, false, null, null,
            false, true, true, false,
            0.0f, 0.0f, false, null);

        assertEquals(Map.of(), GlCompatService.samplerSwizzles(pipeline));
        assertNull(GlCompatService.depthFuncOverride(pipeline));
    }

    @Test
    void malformedSwizzleVectorsAreIgnoredWhenRegistering() {
        GlCompatService.GlProgramHandle program = handle(32, List.of("texture"));
        RenderPipeline pipeline = GlCompatService.buildPipeline(
            program, positionFormat(),
            List.of(new GlCompatService.CompatVertexInput("aPosition", 6, 0)), 12,
            VertexFormat.Mode.TRIANGLES,
            DepthTestFunction.NO_DEPTH_TEST, false, null, null,
            false, true, true, false,
            0.0f, 0.0f, false,
            null, Map.of("texture", new int[] {RED, GREEN}), 0);

        assertEquals(Map.of(), GlCompatService.samplerSwizzles(pipeline));
        assertNull(GlCompatService.depthFuncOverride(pipeline));
    }

    @Test
    void nativeStencilAbiIsVersionEleven() {
        assertEquals(11, Dx11Native.NATIVE_ABI_VERSION);
        assertEquals(23, Dx11Native.NATIVE_FORMAT_DEPTH24S8);
    }
}
