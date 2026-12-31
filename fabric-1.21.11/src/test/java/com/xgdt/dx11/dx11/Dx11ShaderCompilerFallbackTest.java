package com.xgdt.dx11.dx11;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.mojang.blaze3d.shaders.ShaderType;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import net.minecraft.client.renderer.ShaderDefines;
import org.junit.jupiter.api.Test;

/**
 * The compact tier must run the native SPIRV-Tools optimizer on the raw
 * glslang module while keeping name-based reflection, bindings and generated
 * HLSL intact.  The optimizer is injected here because the JNI library only
 * exists on Windows; the default constructor calls dx11_mc.dll directly.
 */
class Dx11ShaderCompilerFallbackTest {
    private static final String SOURCE = """
        #version 450
        layout(location = 0) out vec4 fragColor;

        uniform sampler2D sourceTex;
        uniform float strength;

        float expand(float p, float seed) {
            p = p * 1.01 + seed * 0.25;
            p = sin(p) * 0.5 + cos(seed + p) * 0.5;
            p = p * p - seed * 0.125 + 0.75;
            p = fract(p * 3.0 + seed);
            p = p * 0.5 + seed * 0.125;
            return p;
        }

        void main() {
            vec2 uv = vec2(0.5, 0.5);
            float sum = texture(sourceTex, uv).r;
            for (int i = 0; i < 8; i++) {
                sum += expand(uv.x, 0.1);
                sum += expand(uv.y, 0.2);
                sum += expand(sum, 0.3);
                sum += expand(uv.x + uv.y, 0.4);
            }
            fragColor = vec4(sum * strength, uv.y, 0.0, 1.0);
        }
        """;

    private static Dx11IntermediaryShaderModule compile(
        Dx11ShaderCompiler compiler, ShaderOptimization optimization) throws Exception {
        GlCompatService.Wrapped wrapped = GlCompatService.wrapUniforms(SOURCE);
        String text = GlCompatService.injectBlock(
            wrapped.stripped(), GlCompatService.mergeUniformMembers(wrapped));
        return compiler.createIntermediary(
            "test/fallback.fsh", text, ShaderType.FRAGMENT, ShaderDefines.EMPTY,
            optimization);
    }

    private static int littleEndianInt(byte[] data, int offset) {
        return (data[offset] & 0xFF)
            | ((data[offset + 1] & 0xFF) << 8)
            | ((data[offset + 2] & 0xFF) << 16)
            | ((data[offset + 3] & 0xFF) << 24);
    }

    @Test
    void fallbackKeepsReflectionNamesAndProducesValidHlsl() throws Exception {
        try (Dx11ShaderCompiler compiler = new Dx11ShaderCompiler()) {
            Dx11IntermediaryShaderModule optimized =
                compile(compiler, ShaderOptimization.PERFORMANCE);
            Dx11IntermediaryShaderModule raw =
                compile(compiler, ShaderOptimization.NONE);

            for (Dx11IntermediaryShaderModule module : List.of(optimized, raw)) {
                assertTrue(module.hasSampler("sourceTex"));
                assertTrue(module.hasUniformBuffer("GlCompatUniforms"));
            }

            String optimizedHlsl = optimized.toHlsl(false);
            String rawHlsl = raw.toHlsl(false);
            assertTrue(rawHlsl.contains("expand"), rawHlsl);
            assertTrue(rawHlsl.contains("sourceTex"), rawHlsl);
            assertTrue(rawHlsl.contains("strength"), rawHlsl);
            assertTrue(rawHlsl.contains("SV_Target0"), rawHlsl);
            assertEquals(ShaderOptimization.PERFORMANCE, optimized.appliedOptimization());
            assertEquals(ShaderOptimization.NONE, raw.appliedOptimization());
            // Both forms are compiled from the same front end; only the
            // SPIRV-Tools passes differ.
            assertFalse(rawHlsl.equals(optimizedHlsl));
        }
    }

    @Test
    void compactTierRunsTheNativeOptimizerAndKeepsReflection() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        AtomicReference<byte[]> seen = new AtomicReference<>();
        Dx11ShaderCompiler.SpirvCompactOptimizer identity = spirv -> {
            calls.incrementAndGet();
            byte[] raw = new byte[spirv.remaining()];
            spirv.slice().get(raw);
            seen.set(raw);
            return raw;
        };
        try (Dx11ShaderCompiler compiler = new Dx11ShaderCompiler(identity)) {
            Dx11IntermediaryShaderModule compact =
                compile(compiler, ShaderOptimization.COMPACT);

            assertEquals(1, calls.get());
            byte[] rawSpirv = seen.get();
            assertNotNull(rawSpirv);
            assertTrue(rawSpirv.length > 20 && rawSpirv.length % 4 == 0,
                "optimizer must receive a word-aligned SPIR-V module");
            assertEquals(0x07230203, littleEndianInt(rawSpirv, 0),
                "optimizer input must be a SPIR-V module with the standard magic");
            assertEquals(ShaderOptimization.COMPACT, compact.appliedOptimization());
            assertTrue(compact.hasSampler("sourceTex"));
            assertTrue(compact.hasUniformBuffer("GlCompatUniforms"));
            String hlsl = compact.toHlsl(false);
            assertTrue(hlsl.contains("expand"), hlsl);
            assertTrue(hlsl.contains("sourceTex"), hlsl);
            assertTrue(hlsl.contains("strength"), hlsl);
            assertTrue(hlsl.contains("SV_Target0"), hlsl);
        }
    }

    @Test
    void compactTierFallsBackToRawWhenOptimizerRejectsTheStage() throws Exception {
        String rawHlsl;
        try (Dx11ShaderCompiler compiler = new Dx11ShaderCompiler()) {
            rawHlsl = compile(compiler, ShaderOptimization.NONE).toHlsl(false);
        }
        Dx11ShaderCompiler.SpirvCompactOptimizer failing = spirv -> {
            throw new Dx11ShaderCompileException("synthetic optimizer failure");
        };
        try (Dx11ShaderCompiler compiler = new Dx11ShaderCompiler(failing)) {
            Dx11IntermediaryShaderModule fallback =
                compile(compiler, ShaderOptimization.COMPACT);

            assertEquals(ShaderOptimization.NONE, fallback.appliedOptimization());
            assertTrue(fallback.hasSampler("sourceTex"));
            assertTrue(fallback.hasUniformBuffer("GlCompatUniforms"));
            assertEquals(rawHlsl, fallback.toHlsl(false));
        }
    }

    @Test
    void compactTierRejectsInvalidOptimizerOutput() throws Exception {
        String rawHlsl;
        try (Dx11ShaderCompiler compiler = new Dx11ShaderCompiler()) {
            rawHlsl = compile(compiler, ShaderOptimization.NONE).toHlsl(false);
        }
        Dx11ShaderCompiler.SpirvCompactOptimizer misaligned = spirv -> new byte[3];
        try (Dx11ShaderCompiler compiler = new Dx11ShaderCompiler(misaligned)) {
            Dx11IntermediaryShaderModule fallback =
                compile(compiler, ShaderOptimization.COMPACT);

            assertEquals(ShaderOptimization.NONE, fallback.appliedOptimization());
            assertEquals(rawHlsl, fallback.toHlsl(false));
        }
    }

    @Test
    void rawHlslRetriesThroughFailureDrivenLoopControl() throws Exception {
        try (Dx11ShaderCompiler compiler = new Dx11ShaderCompiler()) {
            Dx11IntermediaryShaderModule raw =
                compile(compiler, ShaderOptimization.NONE);
            String hlsl = raw.toHlsl(false);

            String[] lines = hlsl.split("\n", -1);
            int loopLine = -1;
            for (int i = 0; i < lines.length; ++i) {
                if (lines[i].contains("for (") && lines[i].contains("i < 8")) {
                    loopLine = i + 1;
                    break;
                }
            }
            assertTrue(loopLine > 0, hlsl);

            String message = "C:\\\\game\\\\pipelines\\\\89\\\\1.ps(" + loopLine
                + ",5-45): error X3511: unable to unroll loop";
            HlslLoopControl.Rewrite rewrite =
                HlslLoopControl.forFailure(message, "", hlsl);

            assertNotNull(rewrite);
            assertEquals("", rewrite.vertexHlsl());
            assertEquals(1, rewrite.loopCount());
            assertTrue(
                rewrite.fragmentHlsl().contains("[loop] for (int i = 0; i < 8"),
                rewrite.fragmentHlsl());
        }
    }
}
