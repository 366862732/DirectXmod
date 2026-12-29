package com.xgdt.dx11.dx11;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import net.minecraft.client.renderer.ShaderDefines;
import org.junit.jupiter.api.Test;

/**
 * A compute shader must survive the same GLSL -> SPIR-V -> HLSL path as the
 * graphics stages, with storage images reflected into UAV registers and the
 * local work-group size available for {@code glGetProgramiv}.
 */
class Dx11ComputeShaderTest {
    private static final String COMPUTE_SOURCE = """
        #version 430
        layout(local_size_x = 8, local_size_y = 4, local_size_z = 1) in;
        layout(rgba16f) writeonly uniform image2D colorimg;

        uniform sampler2D sourceTex;
        uniform int worldTime;

        void main() {
            ivec2 uv = ivec2(gl_GlobalInvocationID.xy);
            vec3 value = texelFetch(sourceTex, uv, 0).rgb;
            imageStore(colorimg, uv, vec4(value * float(worldTime), 1.0));
        }
        """;

    /**
     * A 256-thread reduction group with a {@code shared vec3[256][9]},
     * barriers, a sampled color texture and an {@code rgba16f} image store.
     * SPIRV-Cross must emit groupshared storage, a group barrier and typed
     * UAV writes for this shape.
     */
    private static final String REDUCTION_SOURCE = """
        #version 430
        layout(local_size_x = 256) in;
        layout(rgba16f) writeonly uniform image2D colorimg4;
        uniform sampler2D colortex4;
        uniform float sunAngle;
        uniform int frameCounter;

        shared vec3 shared_memory[256][9];

        struct sh3 { vec3 f1[3]; vec3 f2[3]; vec3 f3[3]; };

        mat3 sh_coeff_order_2(vec3 d) {
            float x = d.x, y = d.y, z = d.z;
            return mat3(
                0.2857, 0.5 * y, 0.25 * (3.0 * z * z - 1.0),
                0.2857, 0.5 * z, 0.25 * 6.0 * x * z,
                0.2857, 0.5 * x, 0.25 * 6.0 * y * z);
        }

        vec2 project_sky(vec3 d) {
            return d.xy / max(d.z, 0.001) * 0.5 + 0.5;
        }

        vec3 sh_eval(sh3 s, vec3 d) {
            return s.f1[0] * d.x + s.f2[1] * d.y + s.f3[2] * d.z;
        }

        void main() {
            const uint sample_count = 256u;
            uint i = uint(gl_LocalInvocationID.x);
            vec3 direction = normalize(vec3(float(i) * 0.01, 1.0, float(i) * 0.02));
            vec3 radiance = texture(colortex4, project_sky(direction)).rgb;
            mat3 coeff = sh_coeff_order_2(direction);

            for (uint band = 0u; band < 9u; ++band) {
                shared_memory[i][band]
                    = radiance * coeff[band / 3u][band % 3u]
                    * (6.2831853 / float(sample_count));
            }

            barrier();

            #define REDUCE(STRIDE) \\
                if (i < (STRIDE)) { \\
                    for (uint band = 0u; band < 9u; ++band) { \\
                        shared_memory[i][band] += shared_memory[i + (STRIDE)][band]; \\
                    } \\
                } \\
                barrier();
            REDUCE(128u)
            REDUCE(64u)
            REDUCE(32u)
            REDUCE(16u)
            REDUCE(8u)
            REDUCE(4u)
            REDUCE(2u)
            REDUCE(1u)
            #undef REDUCE

            if (i == 0u) {
                for (uint band = 0u; band < 9u; ++band) {
                    vec3 sh_coeff = shared_memory[0][band];
                    imageStore(colorimg4, ivec2(191, 2 + band), vec4(sh_coeff, 0.0));
                }
                sh3 sh;
                for (uint band = 0u; band < 3u; ++band) {
                    sh.f1[band] = shared_memory[0][band];
                    sh.f2[band] = shared_memory[0][band + 3u];
                    sh.f3[band] = shared_memory[0][band + 6u];
                }
                imageStore(colorimg4, ivec2(191, 11), vec4(sh_eval(sh, vec3(0.0, 1.0, 0.0)), 0.0));
            }
        }
        """;

    private static String wrap(String source) {
        GlCompatService.Wrapped wrapped = GlCompatService.wrapUniforms(source);
        return GlCompatService.injectBlock(
            wrapped.stripped(), GlCompatService.mergeUniformMembers(wrapped));
    }

    @Test
    void storageImageAndWorkGroupSizeAreReflected() throws Exception {
        try (Dx11ShaderCompiler compiler = new Dx11ShaderCompiler()) {
            Dx11IntermediaryShaderModule module = compiler.createComputeIntermediary(
                "test/compute.csh", wrap(COMPUTE_SOURCE), ShaderDefines.EMPTY);
            try {
                assertEquals(1, module.storageImages().size());
                assertEquals("colorimg", module.storageImages().get(0).name());
                assertEquals(1, module.samplers().size());
                assertEquals("sourceTex", module.samplers().get(0).name());

                Dx11CompiledComputeShader compiled = compiler.compileCompute(module, 16);
                assertArrayEquals(new int[] {8, 4, 1}, compiled.workGroupSize());

                List<Dx11CompiledShader.Binding> bindings = compiled.bindings();
                assertTrue(bindings.stream().anyMatch(binding ->
                    binding.type() == Dx11CompiledShader.Type.STORAGE_IMAGE
                        && binding.name().equals("colorimg")
                        && binding.slot() == 0), bindings.toString());
                assertTrue(bindings.stream().anyMatch(binding ->
                    binding.type() == Dx11CompiledShader.Type.SAMPLED_IMAGE
                        && binding.name().equals("sourceTex")), bindings.toString());
                assertTrue(bindings.stream().anyMatch(binding ->
                    binding.type() == Dx11CompiledShader.Type.UNIFORM_BUFFER),
                    bindings.toString());

                String hlsl = compiled.hlsl();
                assertTrue(hlsl.contains("[numthreads(8, 4, 1)]"), hlsl);
                assertTrue(hlsl.contains("RWTexture2D<float4> colorimg : register(u0);"), hlsl);
                assertTrue(hlsl.contains("Texture2D<float4> sourceTex : register(t0);"), hlsl);
                assertTrue(hlsl.contains("register(s0)"), hlsl);
            } finally {
                module.close();
            }
        }
    }

    /**
     * A pass samples {@code colortex4} while writing the same texture through
     * an image. The two resources must stay separate in HLSL.
     */
    @Test
    void sampledImageAndStorageImageStayInSeparateRegisterSpaces() throws Exception {
        try (Dx11ShaderCompiler compiler = new Dx11ShaderCompiler()) {
            Dx11IntermediaryShaderModule module = compiler.createComputeIntermediary(
                "test/alias.csh", wrap(COMPUTE_SOURCE), ShaderDefines.EMPTY);
            try {
                Dx11CompiledComputeShader compiled = compiler.compileCompute(module, 16);
                int sampled = -1;
                int storage = -1;
                for (Dx11CompiledShader.Binding binding : compiled.bindings()) {
                    if (binding.type() == Dx11CompiledShader.Type.SAMPLED_IMAGE) {
                        sampled = binding.slot();
                    } else if (binding.type() == Dx11CompiledShader.Type.STORAGE_IMAGE) {
                        storage = binding.slot();
                    }
                }
                assertEquals(0, sampled);
                assertEquals(0, storage, "t# and u# are independent register spaces");
            } finally {
                module.close();
            }
        }
    }

    /**
     * The full reduction shape must convert without unsupported operations;
     * D3D11's 32 KB groupshared limit covers the 256x9 float3 array
     * (27,648 bytes).
     */
    @Test
    void multiStageReductionConverts() throws Exception {
        try (Dx11ShaderCompiler compiler = new Dx11ShaderCompiler()) {
            Dx11IntermediaryShaderModule module = compiler.createComputeIntermediary(
                "test/reduction.csh", wrap(REDUCTION_SOURCE), ShaderDefines.EMPTY);
            try {
                Dx11CompiledComputeShader compiled = compiler.compileCompute(module, 256);
                assertArrayEquals(new int[] {256, 1, 1}, compiled.workGroupSize());
                String hlsl = compiled.hlsl();
                assertTrue(hlsl.contains("[numthreads(256, 1, 1)]"), hlsl);
                assertTrue(hlsl.contains("RWTexture2D<float4> colorimg4 : register(u0);"), hlsl);
                assertTrue(hlsl.contains("Texture2D<float4> colortex4 : register(t0);"), hlsl);
                assertTrue(hlsl.contains("groupshared float3"), hlsl);
                assertTrue(hlsl.contains("GroupMemoryBarrierWithGroupSync"), hlsl);
                java.nio.file.Files.writeString(
                    java.nio.file.Path.of("build", "reduction.hlsl"), hlsl);
            } finally {
                module.close();
            }
        }
    }
}
