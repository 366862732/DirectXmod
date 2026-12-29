package com.xgdt.dx11.dx11;

import com.mojang.blaze3d.pipeline.RenderPipeline;
import com.mojang.blaze3d.preprocessor.GlslPreprocessor;
import com.mojang.blaze3d.shaders.ShaderType;
import com.mojang.blaze3d.textures.TextureFormat;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import net.fabricmc.api.EnvType;
import net.fabricmc.api.Environment;
import net.minecraft.client.renderer.ShaderDefines;
import org.jspecify.annotations.Nullable;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.util.shaderc.Shaderc;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * GLSL -> SPIR-V (shaderc) -> HLSL SM4.0 (SPIRV-Cross) for the D3D11 backend.
 *
 * <p>SM4.0 is the common denominator of Direct3D 10.0/10.1 hardware.  The
 * generated HLSL is compiled by {@code D3DCompile} in {@code dx11_mc.dll}.
 * Unlike the D3D12 backend, uniform buffers use the {@code b#} register space
 * and textures use {@code t#}; both are assigned independently.</p>
 */
@Environment(EnvType.CLIENT)
final class Dx11ShaderCompiler implements AutoCloseable {
    private static final Logger LOGGER = LoggerFactory.getLogger("gl4dx11");
    // DXGI input formats carrying signed integers.  An un-normalized signed
    // GL attribute is delivered raw and converted to float in the generated
    // HLSL, so both the member declaration and the cast must use the signed
    // type.
    private static final Set<Integer> SIGNED_INPUT_FORMATS =
        Set.of(4, 8, 14, 18, 32, 38, 43, 52, 59, 64);
    private static final Pattern INTEGER_INPUT_MEMBER = Pattern.compile(
        "(?m)^([ \\t]*)float(2|3|4)?([ \\t]+)(\\w+)"
            + "([ \\t]*:[ \\t]*(?:TEXCOORD\\d+|POSITION\\d*)[ \\t]*;)");
    private static final Pattern GL_POSITION_ASSIGNMENT =
        Pattern.compile("(?m)^[ \\t]*gl_Position\\s*=\\s*[^;\\n]+;");
    // SPIRV-Cross copies the local gl_Position into the stage output once, at
    // the end of main(). Transforming there keeps gl_Position in GL clip space
    // for any shader that reads it after assigning it (for example
    // rendertype_end_portal.vsh derives screen-space texture coordinates from
    // it). The line anchor skips the final copy.
    private static final Pattern STAGE_OUTPUT_POSITION =
        Pattern.compile("(?m)^([ \\t]*)stage_output\\.gl_Position\\s*=\\s*gl_Position\\s*;");
    private static final Pattern POINT_SIZE_ASSIGNMENT =
        Pattern.compile("\\bgl_PointSize\\s*=\\s*[^;\\n]*;");
    // glslang reserves the bare word `sampler` (it is a keyword in newer GLSL
    // dialects), but vanilla terrain.fsh uses it as a parameter name.  Rename
    // standalone occurrences only; `sampler2D` etc. are left untouched.
    private static final Pattern STANDALONE_SAMPLER =
        Pattern.compile("\\bsampler\\b");
    // GLSL 4.5 / ARB_derivative_control adds Fine/Coarse derivative variants.
    // The shaderc front end advertises the extension but does not resolve the
    // suffixed names for core profiles, and SM4.0 HLSL has no coarse/fine
    // distinction anyway.  Normalize them to the base derivatives.
    private static final Pattern DERIVATIVE_CONTROL =
        Pattern.compile("\\b(dFdx|dFdy|fwidth)(?:Fine|Coarse)\\b");
    // SPIRV-Cross emits `Buffer<int4> CloudFaces` for isamplerBuffer.  D3D11
    // feature level 10.x has no typed buffers, so it is replaced by a fixed
    // 8192-wide R8G8B8A8_SINT texture (see passSetTexelBuffer).
    private static final Pattern TYPED_BUFFER_DECL =
        Pattern.compile("\\bBuffer<\\s*(int4|uint4|int|uint|float4|float)\\s*>\\s+(\\w+)");
    private static final Pattern TYPED_BUFFER_LOAD =
        Pattern.compile("\\b(\\w+)\\s*\\.\\s*Load\\s*\\(");
    private static final int TEXEL_BUFFER_WIDTH = 8192;
    // Native texel-buffer formats understood by passSetTexelBuffer.  A
    // TEXEL_BUFFER pipeline declaration only carries a TextureFormat
    // placeholder; the shader's Buffer<T> element type decides the texel
    // width that .Load actually reads.
    private static final int TEXEL_NATIVE_R32F = 4;
    private static final int TEXEL_NATIVE_RGBA32F = 11;
    private static final int TEXEL_NATIVE_RGBA32UI = 26;
    private static final int TEXEL_NATIVE_R32UI = 28;
    private static final int TEXEL_NATIVE_RGBA32I = 29;
    private static final int TEXEL_NATIVE_RG32I = 30;
    private static final int TEXEL_NATIVE_R32I = 31;
    // SPIRV-Cross emits one `SamplerState ... : register(sN)` per combined
    // image sampler, with the same N as the texture (and
    // `SamplerComparisonState` for shadow samplers).  When more than
    // D3D11_COMMONSHADER_SAMPLER_SLOT_COUNT (16) samplers are active, several
    // sampler states share a register and the declarations are rewritten and
    // merged here.  fxc rejects two declarations on one register with X4500,
    // even when their state is identical.
    private static final Pattern SAMPLER_STATE_REGISTER = Pattern.compile(
        "(\\b(Sampler(?:Comparison)?State)\\s+(\\w+)\\s*:\\s*register\\(\\s*s)(\\d+)"
            + "(\\s*(?:,\\s*space\\d+)?\\s*\\))");

    /**
     * Native step used by {@link ShaderOptimization#COMPACT}: runs the
     * SPIRV-Tools pipeline without exhaustive entry-point inlining.  Injected
     * so tests can exercise tier selection without loading dx11_mc.dll.
     */
    @FunctionalInterface
    interface SpirvCompactOptimizer {
        byte[] optimize(ByteBuffer spirv) throws Dx11ShaderCompileException;
    }

    // Highest D3D11 constant-buffer register is b13; the backend reserves it
    // for the per-draw vertex-ID offset when the vertex stage reads
    // gl_VertexID, leaving b0..b12 for pipeline uniform buffers.
    static final int VERTEX_ID_SLOT = 13;

    /** Key for the source-text cache below. */
    private record IntermediaryKey(int shaderType, ShaderOptimization optimization, String source) {
    }

    private final long shaderCompiler;
    private final Map<ShaderOptimization, Long> shaderOptions = new LinkedHashMap<>();
    private final SpirvCompactOptimizer compactOptimizer;
    private static final AtomicBoolean WARNED_OPTIMIZER_FALLBACK = new AtomicBoolean();
    private final ShaderDefines globalDefines;
    /**
     * Reflected modules keyed by their preprocessed source.  The engine caches
     * modules per shader Identifier, so a mod that relinks a GL program or
     * builds a fresh Identifier for unchanged source was parsed and optimized
     * again every time.  Modules only become invalid when closed, and callers
     * never close modules obtained from here.
     */
    private final Map<IntermediaryKey, Dx11IntermediaryShaderModule> intermediaryCache =
        new LinkedHashMap<>();

    Dx11ShaderCompiler() {
        this(Dx11ShaderCompiler::optimizeCompactNative);
    }

    Dx11ShaderCompiler(SpirvCompactOptimizer compactOptimizer) {
        if (compactOptimizer == null) {
            throw new IllegalArgumentException("compactOptimizer");
        }
        this.compactOptimizer = compactOptimizer;
        this.shaderCompiler = Shaderc.shaderc_compiler_initialize();
        if (this.shaderCompiler == 0L) {
            throw new IllegalStateException("Could not initialize shaderc");
        }
        for (ShaderOptimization level : ShaderOptimization.values()) {
            long options = Shaderc.shaderc_compile_options_initialize();
            if (options == 0L) {
                throw new IllegalStateException("Could not initialize shaderc");
            }
            configureOptions(options, level.shadercLevel());
            this.shaderOptions.put(level, options);
        }
        this.globalDefines = ShaderDefines.builder()
            .define("gl_VertexID", "gl_VertexIndex")
            .define("gl_InstanceID", "gl_InstanceIndex")
            .build();
    }

    private static byte[] optimizeCompactNative(ByteBuffer spirv)
        throws Dx11ShaderCompileException {
        if (!Dx11Native.isLoaded()) {
            throw new Dx11ShaderCompileException("dx11_mc.dll is not loaded");
        }
        return Dx11Native.nativeOptimizeSpirvCompact(spirv);
    }

    /**
     * SPIRV-Tools' performance pipeline is the modern successor to the old
     * standalone GLSL optimizers: it runs after glslang has parsed the full
     * modern GLSL dialect, and every pass is semantics-preserving.  The second
     * option set is the fallback for the rare shader the optimizer itself
     * rejects; it keeps the same front-end and only disables optimization.
     */
    private static void configureOptions(long options, int optimizationLevel) {
        Shaderc.shaderc_compile_options_set_target_env(options, 0, 0x402000);  // Vulkan 1.2
        Shaderc.shaderc_compile_options_set_auto_bind_uniforms(options, true);
        Shaderc.shaderc_compile_options_set_auto_map_locations(options, true);
        // Reflection and the generated HLSL use the GLSL names (uniform
        // blocks, samplers, storage images).  Shaderc only carries those
        // OpName decorations into the optimized module when debug info is
        // requested, so name-based binding depends on this flag.
        Shaderc.shaderc_compile_options_set_generate_debug_info(options);
        Shaderc.shaderc_compile_options_set_optimization_level(options, optimizationLevel);
    }

    /**
     * Compiles one shader stage and reflects its resources.
     *
     * @param defines the pipeline's defines (already merged with the global
     *                {@code gl_VertexID}/{@code gl_InstanceID} mapping)
     */
    Dx11IntermediaryShaderModule createIntermediary(
        String filename, String source, ShaderType type, ShaderDefines defines)
        throws Dx11ShaderCompileException {
        return this.createIntermediary(filename, source, type, defines,
            ShaderOptimization.PERFORMANCE);
    }

    /**
     * Compiles one shader stage with an explicit SPIR-V optimization policy.
     *
     * <p>Every level keeps the same glslang front end and the same debug info,
     * so reflection and the generated names are unchanged; only the
     * optimization passes differ.  A stage the optimizer rejects is retried
     * without optimization, so one unmodelled pass cannot take down a
     * pipeline; the returned module records the optimization actually
     * applied.</p>
     */
    Dx11IntermediaryShaderModule createIntermediary(
        String filename, String source, ShaderType type, ShaderDefines defines,
        ShaderOptimization optimization) throws Dx11ShaderCompileException {
        int shaderType = type == ShaderType.FRAGMENT ? 1 : 0;  // SHADERC_FRAGMENT_SHADER=1
        return this.createIntermediary(filename, source, defines, shaderType, optimization);
    }

    /**
     * Compiles a GL compute shader. glslang uses its own shader kind for
     * compute ({@code SHADERC_COMPUTE_SHADER = 2}); Minecraft's
     * {@link ShaderType} only names the two graphics stages.
     */
    Dx11IntermediaryShaderModule createComputeIntermediary(
        String filename, String source, ShaderDefines defines)
        throws Dx11ShaderCompileException {
        return this.createIntermediary(filename, source, defines, 2,
            ShaderOptimization.PERFORMANCE);
    }

    private Dx11IntermediaryShaderModule createIntermediary(
        String filename, String source, ShaderDefines defines, int shaderType,
        ShaderOptimization optimization) throws Dx11ShaderCompileException {
        source = GlslPreprocessor.injectDefines(source, this.globalDefines.withOverrides(defines));
        // D3D11 SM4.0 has no point size; GLSL 330 requires the assignment for
        // point sprites, but SPIRV-Cross cannot represent it in SM4.0.
        source = POINT_SIZE_ASSIGNMENT.matcher(source).replaceAll("");
        // glslang treats the bare identifier `sampler` as a reserved keyword.
        source = STANDALONE_SAMPLER.matcher(source).replaceAll("gl4dx_sampler");
        source = DERIVATIVE_CONTROL.matcher(source).replaceAll("$1");
        IntermediaryKey key = new IntermediaryKey(shaderType, optimization, source);
        Dx11IntermediaryShaderModule cached = this.intermediaryCache.get(key);
        if (cached != null) {
            return cached;
        }
        ByteBuffer sourceBuffer = MemoryUtil.memUTF8(source, false);
        ByteBuffer filenameBuffer = MemoryUtil.memUTF8(filename);
        ByteBuffer entrypointBuffer = MemoryUtil.memUTF8("main");
        Dx11IntermediaryShaderModule module;
        try {
            if (optimization == ShaderOptimization.NONE) {
                ByteBuffer spirv = compileSpirv(
                    filename, sourceBuffer, filenameBuffer, entrypointBuffer,
                    shaderType, this.shaderOptions.get(ShaderOptimization.NONE));
                module = Dx11IntermediaryShaderModule.createFromSpirv(
                    filename, spirv, ShaderOptimization.NONE);
            } else if (optimization == ShaderOptimization.COMPACT) {
                module = this.createCompact(
                    filename, sourceBuffer, filenameBuffer, entrypointBuffer, shaderType);
            } else {
                try {
                    ByteBuffer spirv = compileSpirv(
                        filename, sourceBuffer, filenameBuffer, entrypointBuffer,
                        shaderType, this.shaderOptions.get(optimization));
                    module = Dx11IntermediaryShaderModule.createFromSpirv(
                        filename, spirv, optimization);
                } catch (Dx11ShaderCompileException optimizedFailure) {
                    // The optimization pipelines are semantics-preserving, but a
                    // shader can still trip a SPIRV-Tools pass it does not model.
                    // Fall back to the same front-end with optimization disabled
                    // so one rejected shader cannot take down the whole pipeline.
                    // A shader that is invalid in both modes was never an
                    // optimizer failure; report the unoptimized error instead.
                    ByteBuffer fallback;
                    try {
                        fallback = compileSpirv(
                            filename, sourceBuffer, filenameBuffer, entrypointBuffer,
                            shaderType, this.shaderOptions.get(ShaderOptimization.NONE));
                    } catch (Dx11ShaderCompileException fallbackFailure) {
                        fallbackFailure.addSuppressed(optimizedFailure);
                        throw fallbackFailure;
                    }
                    warnOptimizerFallback(filename, optimizedFailure);
                    module = Dx11IntermediaryShaderModule.createFromSpirv(
                        filename, fallback, ShaderOptimization.NONE);
                }
            }
        } finally {
            MemoryUtil.memFree(entrypointBuffer);
            MemoryUtil.memFree(filenameBuffer);
            MemoryUtil.memFree(sourceBuffer);
        }
        this.intermediaryCache.put(key, module);
        return module;
    }

    /**
     * Compiles raw glslang SPIR-V and optimizes it with the compact native
     * pipeline.  When the optimizer rejects the module, the raw module is
     * returned and marked {@link ShaderOptimization#NONE} so downstream code
     * applies the raw-stage compile policy and logs the real tier.
     */
    private Dx11IntermediaryShaderModule createCompact(
        String filename,
        ByteBuffer sourceBuffer,
        ByteBuffer filenameBuffer,
        ByteBuffer entrypointBuffer,
        int shaderType) throws Dx11ShaderCompileException {
        ByteBuffer raw = compileSpirv(
            filename, sourceBuffer, filenameBuffer, entrypointBuffer,
            shaderType, this.shaderOptions.get(ShaderOptimization.NONE));
        ByteBuffer optimizedBuffer = null;
        try {
            byte[] optimized = this.compactOptimizer.optimize(raw.slice());
            if (optimized == null || optimized.length == 0 || (optimized.length & 3) != 0) {
                throw new Dx11ShaderCompileException(
                    "compact optimizer returned invalid SPIR-V for " + filename);
            }
            optimizedBuffer = MemoryUtil.memCalloc(optimized.length);
            MemoryUtil.memByteBuffer(
                MemoryUtil.memAddress(optimizedBuffer), optimized.length).put(optimized);
            Dx11IntermediaryShaderModule module =
                Dx11IntermediaryShaderModule.createFromSpirv(
                    filename, optimizedBuffer, ShaderOptimization.COMPACT);
            optimizedBuffer = null;  // owned by the module
            MemoryUtil.memFree(raw);
            return module;
        } catch (Dx11ShaderCompileException | RuntimeException compactFailure) {
            if (optimizedBuffer != null) {
                MemoryUtil.memFree(optimizedBuffer);
            }
            try {
                Dx11IntermediaryShaderModule module =
                    Dx11IntermediaryShaderModule.createFromSpirv(
                        filename, raw, ShaderOptimization.NONE);
                raw = null;  // owned by the module
                warnOptimizerFallback(filename, compactFailure);
                return module;
            } catch (Dx11ShaderCompileException | RuntimeException fallbackFailure) {
                fallbackFailure.addSuppressed(compactFailure);
                throw fallbackFailure;
            } finally {
                if (raw != null) {
                    MemoryUtil.memFree(raw);
                }
            }
        }
    }

    private static void warnOptimizerFallback(String filename, Throwable failure) {
        if (WARNED_OPTIMIZER_FALLBACK.compareAndSet(false, true)) {
            LOGGER.warn(
                "SPIR-V optimizer rejected {}; retrying without optimization "
                    + "(this warning is logged once)",
                filename, failure);
        }
    }

    /**
     * Runs glslang plus the selected optimization pipeline and returns a
     * heap-allocated copy of the SPIR-V.  The caller owns the copy.
     */
    private ByteBuffer compileSpirv(
        String filename,
        ByteBuffer sourceBuffer,
        ByteBuffer filenameBuffer,
        ByteBuffer entrypointBuffer,
        int shaderType,
        long options) throws Dx11ShaderCompileException {
        long result = Shaderc.shaderc_compile_into_spv(
            this.shaderCompiler, sourceBuffer, shaderType, filenameBuffer,
            entrypointBuffer, options);
        if (result == 0L) {
            // shaderc returns null when it cannot even start a compilation
            // (for example when the compiler or options are invalid).  Every
            // result accessor would dereference that null pointer, so fail
            // here instead of crashing the JVM.
            throw new Dx11ShaderCompileException(
                "shaderc could not compile " + filename + " (no compilation result)");
        }
        try {
            int status = Shaderc.shaderc_result_get_compilation_status(result);
            if (status != 0) {
                throw new Dx11ShaderCompileException(
                    "Couldn't parse GLSL (" + filename + "): "
                        + Shaderc.shaderc_result_get_error_message(result));
            }
            ByteBuffer spirv = Shaderc.shaderc_result_get_bytes(result);
            if (spirv == null || spirv.remaining() == 0) {
                throw new Dx11ShaderCompileException(
                    "shaderc returned no SPIR-V for " + filename);
            }
            ByteBuffer copy = MemoryUtil.memCalloc(spirv.remaining());
            MemoryUtil.memCopy(spirv, copy);
            return copy;
        } finally {
            Shaderc.shaderc_result_release(result);
        }
    }

    /**
     * Collects the bindings of both stages, rewrites SPIR-V locations/bindings
     * and emits HLSL for each stage.
     */
    Dx11CompiledShader compile(
        RenderPipeline pipeline,
        Dx11IntermediaryShaderModule vertex,
        Dx11IntermediaryShaderModule fragment)
        throws Dx11ShaderCompileException {
        // Programs with more active samplers than D3D11 has sampler registers
        // supply a name -> register plan computed from the sampler states the
        // GL layer will bind.  Samplers that share one state share a register.
        Map<String, Integer> samplerSlots = GlCompatService.samplerPlan(pipeline);
        List<Dx11CompiledShader.Binding> bindings = new ArrayList<>();
        addToBindGroup(bindings, vertex, pipeline, samplerSlots);
        addToBindGroup(bindings, fragment, pipeline, samplerSlots);

        List<String> vertexInputNames =
            new ArrayList<>(pipeline.getVertexFormat().getElementAttributeNames());

        Dx11IntermediaryShaderModule vertexWork = vertex.cloneForCompile();
        Dx11IntermediaryShaderModule fragmentWork = fragment.cloneForCompile();
        List<String> linkedInputs;
        String vertexHlsl;
        String fragmentHlsl;
        try {
            Map<String, Integer> vertexOutputLocations = vertexWork.rebindOutputs();
            linkedInputs = vertexWork.rebind(vertexInputNames, bindings);
            fragmentWork.rebindLinkedInputs(vertexOutputLocations, bindings);

            vertexHlsl = vertexWork.toHlsl(true);
            // The compact format drops the unused normal, but SPIRV-Cross
            // keeps every declared input in the HLSL signature.  Drop members
            // the format cannot supply so CreateInputLayout accepts the
            // pipeline.
            vertexHlsl = vertexWork.stripUnprovidedVertexInputs(vertexHlsl, vertexInputNames);
            Map<String, Integer> integerInputs = new LinkedHashMap<>();
            GlCompatService.CompatVertexLayout compatLayout =
                GlCompatService.vertexLayout(pipeline);
            if (compatLayout != null) {
                for (GlCompatService.CompatVertexInput input : compatLayout.inputs()) {
                    if (input.integerToFloat()) {
                        integerInputs.put(input.name(), input.dxgiFormat());
                    }
                }
            }
            vertexHlsl = rewriteIntegerVertexInputs(vertexHlsl, integerInputs);
            fragmentHlsl = fragmentWork.toHlsl(false);
        } finally {
            // cloneForCompile() allocates a private SPIR-V copy; release it
            // after the HLSL has been emitted so repeated shader reloads do
            // not leak native memory.
            if (vertexWork != vertex) {
                vertexWork.close();
            }
            if (fragmentWork != fragment) {
                fragmentWork.close();
            }
        }
        // D3D11 links stages through the packed register locations in the
        // compiled signatures.  A fragment shader that reads a suffix of the
        // vertex outputs must declare the preceding outputs too, or the
        // compiler packs its first input into the wrong register components.
        fragmentHlsl = Dx11IntermediaryShaderModule.mirrorVertexOutputs(
            vertexHlsl, fragmentHlsl);
        vertexHlsl = injectVertexTransform(vertexHlsl);
        Dx11IntermediaryShaderModule.VertexIdRewrite vertexIdRewrite =
            Dx11IntermediaryShaderModule.rewriteVertexIdOffset(vertexHlsl);
        vertexHlsl = vertexIdRewrite.hlsl();
        // The pipeline's TextureFormat for a TEXEL_BUFFER can be a placeholder
        // (vanilla only defines RED8I for UTB samplers). The real texel width
        // is what SPIRV-Cross emitted from the shader's OpImageRead result
        // type, so capture it before rewriteTypedBuffers replaces the
        // Buffer<T> declarations.
        Map<String, String> typedBuffers = new LinkedHashMap<>();
        typedBuffers.putAll(typedBufferElements(vertexHlsl));
        typedBuffers.putAll(typedBufferElements(fragmentHlsl));
        for (int i = 0; i < bindings.size(); ++i) {
            Dx11CompiledShader.Binding binding = bindings.get(i);
            if (binding.type() != Dx11CompiledShader.Type.TEXEL_BUFFER) {
                continue;
            }
            int nativeFormat = nativeTexelFormatForElement(typedBuffers.get(binding.name()));
            if (nativeFormat >= 0) {
                bindings.set(i, binding.withNativeTexelFormat(nativeFormat));
            }
        }
        vertexHlsl = rewriteTypedBuffers(vertexHlsl);
        fragmentHlsl = rewriteTypedBuffers(fragmentHlsl);
        vertexHlsl = rewriteSamplerRegisters(vertexHlsl, bindings);
        fragmentHlsl = rewriteSamplerRegisters(fragmentHlsl, bindings);
        Map<String, int[]> swizzles = GlCompatService.samplerSwizzles(pipeline);
        vertexHlsl = rewriteTextureSwizzles(vertexHlsl, swizzles);
        fragmentHlsl = rewriteTextureSwizzles(fragmentHlsl, swizzles);

        List<String> semanticNames = new ArrayList<>();
        for (int i = 0; i < linkedInputs.size(); ++i) {
            semanticNames.add(i == 0 ? "POSITION" : ("TEXCOORD" + (i - 1)));
        }

        int uniformSlotCount = 0;
        for (Dx11CompiledShader.Binding binding : bindings) {
            if (binding.type() == Dx11CompiledShader.Type.UNIFORM_BUFFER) {
                uniformSlotCount = Math.max(uniformSlotCount, binding.slot() + 1);
            }
        }
        if (vertexIdRewrite.usesVertexId() && uniformSlotCount > VERTEX_ID_SLOT) {
            throw new Dx11ShaderCompileException(
                pipeline.getLocation() + " uses " + uniformSlotCount
                    + " uniform buffers; the vertex-ID offset system buffer reserves b"
                    + VERTEX_ID_SLOT);
        }
        // The native layer grows a slot on demand; a modest initial size avoids
        // repeated re-creation for the common small UBOs.
        int[] uniformSizes = new int[uniformSlotCount];
        for (int i = 0; i < uniformSizes.length; ++i) {
            uniformSizes[i] = 1024;
        }

        return new Dx11CompiledShader(
            vertexHlsl, fragmentHlsl, bindings, linkedInputs, semanticNames, uniformSizes,
            vertexIdRewrite.usesVertexId());
    }

    /**
     * Collects the resources of a standalone compute program and emits SM5.0
     * HLSL. Samplers use the {@code t#}/{@code s#} register spaces exactly like
     * a pixel shader; storage images use {@code u#}.
     */
    Dx11CompiledComputeShader compileCompute(
        Dx11IntermediaryShaderModule compute, int uniformSize)
        throws Dx11ShaderCompileException {
        List<Dx11CompiledShader.Binding> bindings = new ArrayList<>();
        int uniformSlot = 0;
        for (Dx11IntermediaryShaderModule.SpvUniformBuffer buffer : compute.uniformBuffers()) {
            bindings.add(new Dx11CompiledShader.Binding(
                Dx11CompiledShader.Type.UNIFORM_BUFFER, buffer.name(), uniformSlot, uniformSlot, null));
            ++uniformSlot;
        }
        int samplerSlot = 0;
        for (Dx11IntermediaryShaderModule.SpvSampler sampler : compute.samplers()) {
            bindings.add(new Dx11CompiledShader.Binding(
                Dx11CompiledShader.Type.SAMPLED_IMAGE, sampler.name(), samplerSlot, samplerSlot, null));
            ++samplerSlot;
        }
        int imageSlot = 0;
        for (Dx11IntermediaryShaderModule.SpvStorageImage image : compute.storageImages()) {
            bindings.add(new Dx11CompiledShader.Binding(
                Dx11CompiledShader.Type.STORAGE_IMAGE, image.name(), imageSlot, imageSlot, null));
            ++imageSlot;
        }
        if (imageSlot > 8) {
            throw new Dx11ShaderCompileException(
                compute.name() + " uses " + imageSlot
                    + " storage images; D3D11 exposes 8 UAV registers");
        }
        Dx11IntermediaryShaderModule work = compute.cloneForCompile();
        String hlsl;
        int[] workGroupSize;
        try {
            work.rebind(List.of(), bindings);
            hlsl = work.toComputeHlsl();
            workGroupSize = parseWorkGroupSize(hlsl, compute.name());
        } finally {
            if (work != compute) {
                work.close();
            }
        }
        int size = Math.max(16, (uniformSize + 15) & ~15);
        int[] uniformSizes = new int[Math.max(1, uniformSlot)];
        java.util.Arrays.fill(uniformSizes, size);
        return new Dx11CompiledComputeShader(hlsl, bindings, uniformSizes, workGroupSize);
    }

    private static final Pattern NUMTHREADS = Pattern.compile(
        "\\[\\s*numthreads\\s*\\(\\s*(\\d+)\\s*,\\s*(\\d+)\\s*,\\s*(\\d+)\\s*\\)\\s*\\]");

    private static int[] parseWorkGroupSize(String hlsl, String name)
        throws Dx11ShaderCompileException {
        Matcher matcher = NUMTHREADS.matcher(hlsl);
        if (!matcher.find()) {
            throw new Dx11ShaderCompileException(
                name + " did not produce a [numthreads] declaration");
        }
        return new int[] {
            Integer.parseInt(matcher.group(1)),
            Integer.parseInt(matcher.group(2)),
            Integer.parseInt(matcher.group(3))
        };
    }

    /** Releases the modules held by the source cache. */
    void clearIntermediaryCache() {
        for (Dx11IntermediaryShaderModule module : this.intermediaryCache.values()) {
            module.close();
        }
        this.intermediaryCache.clear();
    }

    @Override
    public void close() {
        this.clearIntermediaryCache();
        for (long options : this.shaderOptions.values()) {
            Shaderc.shaderc_compile_options_release(options);
        }
        this.shaderOptions.clear();
        Shaderc.shaderc_compiler_release(this.shaderCompiler);
    }

    private static void addToBindGroup(
        List<Dx11CompiledShader.Binding> entries,
        Dx11IntermediaryShaderModule shader,
        RenderPipeline pipeline,
        Map<String, Integer> samplerSlots)
        throws Dx11ShaderCompileException {
        for (Dx11IntermediaryShaderModule.SpvUniformBuffer buffer : shader.uniformBuffers()) {
            String name = buffer.name();
            if (findBinding(entries, name) != null) {
                continue;
            }
            int slot = nextSlot(entries, Dx11CompiledShader.Type.UNIFORM_BUFFER);
            entries.add(new Dx11CompiledShader.Binding(
                Dx11CompiledShader.Type.UNIFORM_BUFFER, name, slot, slot, null));
        }

        for (Dx11IntermediaryShaderModule.SpvSampler sampler : shader.samplers()) {
            String name = sampler.name();
            if (findBinding(entries, name) != null) {
                continue;
            }
            RenderPipeline.UniformDescription description = findUniform(pipeline, name);
            if (description != null && description.type() == com.mojang.blaze3d.shaders.UniformType.TEXEL_BUFFER) {
                if (sampler.dimensions() != 5) {  // SpvDimBuffer
                    throw new Dx11ShaderCompileException(
                        "UTB (" + name + ") must have type of SpvDimBuffer in " + pipeline.getLocation());
                }
                TextureFormat format = description.textureFormat();
                if (format == null) {
                    throw new Dx11ShaderCompileException(
                        "UTB (" + name + ") has no texture format in " + pipeline.getLocation());
                }
                int slot = nextSlot(entries, Dx11CompiledShader.Type.TEXEL_BUFFER);
                entries.add(new Dx11CompiledShader.Binding(
                    Dx11CompiledShader.Type.TEXEL_BUFFER, name, slot, slot, format));
            } else {
                if (sampler.dimensions() != 1 && sampler.dimensions() != 2
                    && sampler.dimensions() != 3) {
                    throw new Dx11ShaderCompileException(
                        "Sampled texture (" + name + ") must have type of SpvDim2D, "
                            + "SpvDim3D or SpvDimCube in " + pipeline.getLocation());
                }
                int slot = nextSlot(entries, Dx11CompiledShader.Type.SAMPLED_IMAGE);
                // A null plan also means the direct 1:1 mapping; the getter
                // returns an empty map, but stay safe if a caller passes null.
                Integer samplerSlot = samplerSlots == null ? null : samplerSlots.get(name);
                entries.add(new Dx11CompiledShader.Binding(
                    Dx11CompiledShader.Type.SAMPLED_IMAGE, name, slot,
                    samplerSlot == null ? slot : samplerSlot, null));
            }
        }
    }

    private static RenderPipeline.@Nullable UniformDescription findUniform(
        RenderPipeline pipeline, String name) {
        for (RenderPipeline.UniformDescription description : pipeline.getUniforms()) {
            if (description.name().equals(name)) {
                return description;
            }
        }
        return null;
    }

    private static Dx11CompiledShader.@Nullable Binding findBinding(
        List<Dx11CompiledShader.Binding> entries, String name) {
        for (Dx11CompiledShader.Binding entry : entries) {
            if (entry.name().equals(name)) {
                return entry;
            }
        }
        return null;
    }

    private static int nextSlot(
        List<Dx11CompiledShader.Binding> entries, Dx11CompiledShader.Type type) {
        boolean uniform = type == Dx11CompiledShader.Type.UNIFORM_BUFFER;
        int next = 0;
        for (Dx11CompiledShader.Binding entry : entries) {
            boolean entryUniform = entry.type() == Dx11CompiledShader.Type.UNIFORM_BUFFER;
            if (entryUniform == uniform) {
                next = Math.max(next, entry.slot() + 1);
            }
        }
        return next;
    }

    /**
     * Delivers un-normalized integer vertex data without normalization.
     *
     * <p>GL converts {@code glVertexAttribPointer} values to float even when
     * {@code normalized} is false; D3D11's input assembler cannot, so the
     * layout uses the raw UINT/SINT format and this rewrite changes the
     * matching {@code SPIRV_Cross_Input} member from {@code floatN} to
     * {@code uintN}/{@code intN}.  Every read of
     * {@code stage_input.<name>} is then wrapped in a float cast, preserving
     * the shader's original float interface.  Integer shader inputs
     * ({@code glVertexAttribIPointer}) are not in the map and keep their
     * native integer type.</p>
     */
    static String rewriteIntegerVertexInputs(
        String hlsl, Map<String, Integer> integerFormats) {
        if (integerFormats.isEmpty()) {
            return hlsl;
        }
        Matcher members = INTEGER_INPUT_MEMBER.matcher(hlsl);
        StringBuilder rewritten = new StringBuilder(hlsl.length() + 128);
        Map<String, String> floatTypes = new LinkedHashMap<>();
        int last = 0;
        while (members.find()) {
            String name = members.group(4);
            Integer format = integerFormats.get(name);
            if (format == null) {
                continue;  // preserved by the span copy below
            }
            String components = members.group(2) == null ? "" : members.group(2);
            String floatType = "float" + components;
            floatTypes.put(name, floatType);
            rewritten.append(hlsl, last, members.start());
            rewritten.append(members.group(1))
                .append(SIGNED_INPUT_FORMATS.contains(format) ? "int" : "uint")
                .append(components)
                .append(members.group(3))
                .append(name)
                .append(members.group(5));
            last = members.end();
        }
        if (floatTypes.isEmpty()) {
            return hlsl;
        }
        rewritten.append(hlsl.substring(last));
        String result = rewritten.toString();
        for (Map.Entry<String, String> entry : floatTypes.entrySet()) {
            String name = entry.getKey();
            result = Pattern.compile("\\bstage_input\\." + Pattern.quote(name) + "\\b")
                .matcher(result)
                .replaceAll(Matcher.quoteReplacement(
                    "((" + entry.getValue() + ")stage_input." + name + ")"));
        }
        return result;
    }

    /**
     * Injects the GL -> D3D clip-space conversion at the point where the local
     * {@code gl_Position} is copied to the stage output.
     *
     * <p>The Y flip makes render-target memory match GL's bottom-up layout.
     * The Z transform maps GL's {@code -w..w} clip range to D3D's {@code 0..w}
     * range.  Doing this at the final copy keeps {@code gl_Position} in GL clip
     * space while the shader body runs, so shaders such as
     * {@code rendertype_end_portal.vsh} that derive screen-space coordinates
     * from it still see the original value.</p>
     *
     * <p>If SPIRV-Cross did not emit the final copy (possible for unusual or
     * modded shaders), fall back to transforming every real
     * {@code gl_Position = ...;} assignment.</p>
     */
    static String injectVertexTransform(String hlsl) {
        Matcher output = STAGE_OUTPUT_POSITION.matcher(hlsl);
        StringBuilder builder = new StringBuilder();
        int last = 0;
        boolean found = false;
        while (output.find()) {
            String indent = output.group(1);
            builder.append(hlsl, last, output.start());
            appendClipSpaceTransform(builder, indent);
            builder.append(hlsl, output.start(), output.end());
            last = output.end();
            found = true;
        }
        if (found) {
            builder.append(hlsl.substring(last));
            return builder.toString();
        }

        Matcher matcher = GL_POSITION_ASSIGNMENT.matcher(hlsl);
        last = 0;
        while (matcher.find()) {
            String statement = matcher.group();
            String indent = statement.substring(
                0, statement.length() - statement.stripLeading().length());
            builder.append(hlsl, last, matcher.end());
            builder.append('\n');
            appendClipSpaceTransform(builder, indent);
            last = matcher.end();
        }
        if (last == 0) {
            return hlsl;
        }
        builder.append(hlsl.substring(last));
        return builder.toString();
    }

    private static void appendClipSpaceTransform(StringBuilder builder, String indent) {
        builder.append(indent).append("gl_Position.y = -gl_Position.y;\n")
            .append(indent)
            .append("gl_Position.z = (gl_Position.z + gl_Position.w) * 0.5;\n");
    }

    /**
     * Maps every {@code Buffer<T> name} declaration SPIRV-Cross emitted to its
     * element type.  Read before {@link #rewriteTypedBuffers} rewrites the
     * declaration into the emulated texture form.
     */
    private static Map<String, String> typedBufferElements(String hlsl) {
        Map<String, String> elements = new LinkedHashMap<>();
        Matcher matcher = TYPED_BUFFER_DECL.matcher(hlsl);
        while (matcher.find()) {
            elements.put(matcher.group(2), matcher.group(1));
        }
        return elements;
    }

    /** Native texel-buffer format ordinal for a Buffer<T> element, or -1. */
    private static int nativeTexelFormatForElement(@Nullable String element) {
        if (element == null) {
            return -1;
        }
        return switch (element) {
            case "uint4" -> TEXEL_NATIVE_RGBA32UI;
            case "int4" -> TEXEL_NATIVE_RGBA32I;
            case "float4" -> TEXEL_NATIVE_RGBA32F;
            case "uint" -> TEXEL_NATIVE_R32UI;
            case "int" -> TEXEL_NATIVE_R32I;
            case "float" -> TEXEL_NATIVE_R32F;
            default -> -1;
        };
    }

    /**
     * Replaces SM5 typed-buffer declarations/loads with the emulated
     * {@code Texture2D<int4>} / {@code Texture2D<float4>} layout.
     */
    static String rewriteTypedBuffers(String hlsl) {
        Matcher declarations = TYPED_BUFFER_DECL.matcher(hlsl);
        Map<String, String> elementTypes = new LinkedHashMap<>();
        StringBuilder declared = new StringBuilder();
        int last = 0;
        while (declarations.find()) {
            String element = declarations.group(1);
            String name = declarations.group(2);
            String replacement;
            if (element.endsWith("4")) {
                replacement = "Texture2D<" + element + "> " + name;
            } else {
                replacement = "Texture2D<" + element + "4> " + name;
            }
            declared.append(hlsl, last, declarations.start()).append(replacement);
            last = declarations.end();
            elementTypes.put(name, element);
        }
        if (last == 0) {
            return hlsl;
        }
        declared.append(hlsl.substring(last));
        String rewritten = declared.toString();

        for (Map.Entry<String, String> entry : elementTypes.entrySet()) {
            String name = entry.getKey();
            Pattern load = Pattern.compile("\\b" + Pattern.quote(name) + "\\s*\\.\\s*Load\\s*\\(");
            Matcher matcher = load.matcher(rewritten);
            StringBuilder builder = new StringBuilder();
            int cursor = 0;
            while (matcher.find()) {
                int open = rewritten.indexOf('(', matcher.start());
                int close = findMatchingParen(rewritten, open);
                if (close < 0) {
                    break;
                }
                String indexExpression = rewritten.substring(open + 1, close);
                String wrapped = name + ".Load(int3((" + indexExpression + ") & "
                    + (TEXEL_BUFFER_WIDTH - 1) + ", (" + indexExpression + ") >> 13, 0))";
                builder.append(rewritten, cursor, matcher.start()).append(wrapped);
                cursor = close + 1;
                matcher.region(cursor, rewritten.length());
            }
            if (cursor != 0) {
                builder.append(rewritten.substring(cursor));
                rewritten = builder.toString();
            }
        }
        return rewritten;
    }

    /**
     * Points each combined sampler's {@code SamplerState} declaration at the
     * register it shares with every other sampler of the same state.  The
     * texture keeps its own {@code t#} register, so SRV slots stay 1:1 with the
     * pipeline's texture bindings while sampler slots stay within the 16
     * registers D3D11 exposes.
     *
     * <p>Several declarations can be rewritten onto one register.  D3D11
     * allows only one sampler object per register, and fxc rejects overlapping
     * declarations with {@code X4500}, so all declarations sharing a register
     * and sampler type are merged into the first one and the removed names are
     * redirected to it.  The sampler plan already gives equal state signatures
     * equal registers, which makes the merged declarations interchangeable.
     * Comparison and regular samplers are never merged; their plan signatures
     * keep them on different registers.</p>
     */
    static String rewriteSamplerRegisters(
        String hlsl, List<Dx11CompiledShader.Binding> bindings) {
        Map<Integer, Integer> registerMap = new LinkedHashMap<>();
        for (Dx11CompiledShader.Binding binding : bindings) {
            if (binding.type() == Dx11CompiledShader.Type.SAMPLED_IMAGE
                && binding.samplerSlot() != binding.slot()) {
                registerMap.put(binding.slot(), binding.samplerSlot());
            }
        }
        if (registerMap.isEmpty()) {
            return hlsl;
        }
        Map<String, String> canonicalNames = new LinkedHashMap<>();
        Map<String, String> renames = new LinkedHashMap<>();
        Matcher matcher = SAMPLER_STATE_REGISTER.matcher(hlsl);
        StringBuilder merged = new StringBuilder(hlsl.length());
        int last = 0;
        while (matcher.find()) {
            String samplerType = matcher.group(2);
            String name = matcher.group(3);
            int source = Integer.parseInt(matcher.group(4));
            int target = registerMap.getOrDefault(source, source);
            String key = samplerType + '\u0000' + target;
            String canonical = canonicalNames.putIfAbsent(key, name);
            merged.append(hlsl, last, matcher.start());
            if (canonical == null) {
                merged.append(matcher.group(1)).append(target).append(matcher.group(5));
            } else {
                renames.put(name, canonical);
            }
            last = matcher.end();
        }
        if (last == 0) {
            return hlsl;
        }
        merged.append(hlsl.substring(last));
        String rewritten = merged.toString();
        for (Map.Entry<String, String> rename : renames.entrySet()) {
            if (rename.getKey().equals(rename.getValue())) {
                continue;
            }
            rewritten = rewritten.replaceAll(
                "\\b" + Pattern.quote(rename.getKey()) + "\\b",
                Matcher.quoteReplacement(rename.getValue()));
        }
        return rewritten;
    }

    private static final Pattern SWIZZLE_TEXTURE_RESOURCE = Pattern.compile(
        "\\bTexture\\w*\\s*<\\s*([A-Za-z0-9_]+)\\s*>\\s*(\\w+)\\b");
    private static final Set<String> SWIZZLE_TEXTURE_TYPES =
        Set.of("float4", "int4", "uint4");
    private static final Set<String> SWIZZLE_SAMPLE_METHODS = Set.of(
        "Sample", "SampleLevel", "SampleGrad", "SampleBias", "Load");
    private static final Set<String> SWIZZLE_WARNED =
        java.util.concurrent.ConcurrentHashMap.newKeySet();

    private static void warnSwizzleOnce(String key, String message, Object... args) {
        if (SWIZZLE_WARNED.size() < 64 && SWIZZLE_WARNED.add(key)) {
            LOGGER.warn(message, args);
        }
    }

    /**
     * Replaces comments and string literals with spaces while preserving
     * every character index.  Resource declarations and method calls inside
     * strings (debug names, embedded HLSL snippets) must never be rewritten.
     */
    private static String maskHlslComments(String text) {
        StringBuilder out = new StringBuilder(text.length());
        int i = 0;
        int n = text.length();
        while (i < n) {
            char c = text.charAt(i);
            if (c == '/' && i + 1 < n && text.charAt(i + 1) == '/') {
                while (i < n && text.charAt(i) != '\n') {
                    out.append(' ');
                    ++i;
                }
            } else if (c == '/' && i + 1 < n && text.charAt(i + 1) == '*') {
                out.append(' ').append(' ');
                i += 2;
                while (i < n) {
                    if (text.charAt(i) == '*' && i + 1 < n && text.charAt(i + 1) == '/') {
                        out.append(' ').append(' ');
                        i += 2;
                        break;
                    }
                    char d = text.charAt(i);
                    out.append(d == '\n' ? '\n' : ' ');
                    ++i;
                }
            } else if (c == '"') {
                out.append(' ');
                ++i;
                while (i < n) {
                    char d = text.charAt(i);
                    if (d == '\\' && i + 1 < n) {
                        out.append(' ').append(' ');
                        i += 2;
                        continue;
                    }
                    if (d == '"') {
                        out.append(' ');
                        ++i;
                        break;
                    }
                    out.append(d == '\n' ? '\n' : ' ');
                    ++i;
                }
            } else {
                out.append(c);
                ++i;
            }
        }
        return out.toString();
    }

    private static int findMatchingParenSkippingComments(String text, int open) {
        int depth = 0;
        int i = open;
        int n = text.length();
        while (i < n) {
            char c = text.charAt(i);
            if (c == '/' && i + 1 < n && text.charAt(i + 1) == '/') {
                i += 2;
                while (i < n && text.charAt(i) != '\n') {
                    ++i;
                }
                continue;
            }
            if (c == '/' && i + 1 < n && text.charAt(i + 1) == '*') {
                i += 2;
                while (i + 1 < n
                    && !(text.charAt(i) == '*' && text.charAt(i + 1) == '/')) {
                    ++i;
                }
                i = Math.min(n, i + 2);
                continue;
            }
            if (c == '"') {
                ++i;
                while (i < n) {
                    if (text.charAt(i) == '\\') {
                        i += 2;
                        continue;
                    }
                    if (text.charAt(i) == '"') {
                        ++i;
                        break;
                    }
                    ++i;
                }
                continue;
            }
            if (c == '(') {
                ++depth;
            } else if (c == ')') {
                --depth;
                if (depth == 0) {
                    return i;
                }
            }
            ++i;
        }
        return -1;
    }

    private static @Nullable String swizzleCode(int value) {
        return switch (value) {
            case 0 -> "0";
            case 1 -> "1";
            case 0x1903 -> "r";
            case 0x1904 -> "g";
            case 0x1905 -> "b";
            case 0x1906 -> "a";
            default -> null;
        };
    }

    private static @Nullable String swizzleExpression(String type, int value) {
        return switch (value) {
            case 0x1903 -> "v.x";
            case 0x1904 -> "v.y";
            case 0x1905 -> "v.z";
            case 0x1906 -> "v.w";
            case 0 -> type.equals("int4") ? "0" : type.equals("uint4") ? "0u" : "0.0";
            case 1 -> type.equals("int4") ? "1" : type.equals("uint4") ? "1u" : "1.0";
            default -> null;
        };
    }

    /**
     * Applies GL texture swizzles by wrapping sampled texture reads in HLSL.
     *
     * <p>D3D11 samplers have no swizzle state, so each non-identity swizzle is
     * emitted as a small component-rearranging helper applied to the result of
     * every color-returning texture method ({@code Sample*}, {@code Load},
     * {@code Gather*}).  Comparison calls ({@code SampleCmp*}/{@code GatherCmp*})
     * are left untouched and warned about once, and any call that cannot be
     * balanced is left untouched so a malformed shader is never emitted.</p>
     */
    static String rewriteTextureSwizzles(String hlsl, Map<String, int[]> swizzles) {
        if (hlsl == null || swizzles == null || swizzles.isEmpty()) {
            return hlsl;
        }
        String masked = maskHlslComments(hlsl);
        Map<String, String> textureTypes = new LinkedHashMap<>();
        Matcher resources = SWIZZLE_TEXTURE_RESOURCE.matcher(masked);
        while (resources.find()) {
            textureTypes.put(resources.group(2), resources.group(1));
        }

        Map<String, String> wrapperTypes = new LinkedHashMap<>();
        Map<String, String> wrapperBodies = new LinkedHashMap<>();
        java.util.Set<String> usedWrappers = new java.util.LinkedHashSet<>();
        Map<Integer, List<String>> insertions = new java.util.TreeMap<>();
        Map<Integer, String> replacements = new java.util.TreeMap<>();
        Map<Integer, Integer> replacementEnds = new java.util.TreeMap<>();

        for (Map.Entry<String, int[]> entry : swizzles.entrySet()) {
            String textureName = entry.getKey();
            int[] swizzle = entry.getValue();
            if (swizzle == null || swizzle.length != 4) {
                continue;
            }
            boolean identity = swizzle[0] == 0x1903 && swizzle[1] == 0x1904
                && swizzle[2] == 0x1905 && swizzle[3] == 0x1906;
            if (identity) {
                continue;
            }
            String type = textureTypes.get(textureName);
            if (type == null) {
                continue;  // sampler is not used by this shader stage
            }
            if (!SWIZZLE_TEXTURE_TYPES.contains(type)) {
                warnSwizzleOnce(
                    "type:" + textureName + ":" + type,
                    "[dx11] texture swizzle on {} with unsupported HLSL type {} skipped",
                    textureName, type);
                continue;
            }
            String[] codes = new String[4];
            String[] expressions = new String[4];
            boolean valid = true;
            for (int i = 0; i < 4; ++i) {
                codes[i] = swizzleCode(swizzle[i]);
                expressions[i] = swizzleExpression(type, swizzle[i]);
                if (codes[i] == null || expressions[i] == null) {
                    valid = false;
                    break;
                }
            }
            if (!valid) {
                warnSwizzleOnce(
                    "comp:" + textureName,
                    "[dx11] texture swizzle on {} has an unsupported component; skipped",
                    textureName);
                continue;
            }
            String typeCode = type.equals("float4") ? "f" : type.equals("int4") ? "i" : "u";
            String wrapperName = "_glswz_" + typeCode + "_" + codes[0] + codes[1]
                + codes[2] + codes[3];
            if (!wrapperTypes.containsKey(wrapperName)) {
                wrapperTypes.put(wrapperName, type);
                wrapperBodies.put(
                    wrapperName,
                    type + " " + wrapperName + "(" + type + " v) { return " + type
                        + "(" + expressions[0] + ", " + expressions[1] + ", "
                        + expressions[2] + ", " + expressions[3] + "); }");
            }

            Pattern callPattern = Pattern.compile(
                "\\b" + Pattern.quote(textureName) + "\\s*\\.\\s*([A-Za-z_]\\w*)\\s*\\(");
            Matcher calls = callPattern.matcher(masked);
            boolean used = false;
            while (calls.find()) {
                String method = calls.group(1);
                if (method.equals("GetDimensions")) {
                    continue;  // size query has no swizzled result
                }
                boolean gather = method.equals("Gather") || method.equals("GatherRed")
                    || method.equals("GatherGreen") || method.equals("GatherBlue")
                    || method.equals("GatherAlpha");
                if (method.startsWith("GatherCmp")) {
                    // General GatherCmp channel selection follows the same
                    // pre-gather swizzle semantics, but the shadow comparison
                    // path differs across drivers and is not rewritten yet.
                    warnSwizzleOnce(
                        "gathercmp:" + textureName,
                        "[dx11] texture swizzle on {} is not applied to comparison gather call {}",
                        textureName, method);
                    continue;
                }
                if (method.startsWith("SampleCmp")) {
                    // For shadow comparison the swizzle applies after the
                    // scalar comparison result (c,c,c,1).  Selecting R/G/B
                    // therefore leaves the result unchanged; ZERO/ONE/ALPHA
                    // yield a constant scalar.
                    int selected = swizzle[0];
                    if (selected == 0x1903 || selected == 0x1904 || selected == 0x1905) {
                        continue;
                    }
                    int open = masked.indexOf('(', calls.start());
                    int close = open < 0
                        ? -1
                        : findMatchingParenSkippingComments(hlsl, open);
                    if (close < 0) {
                        warnSwizzleOnce(
                            "balance:" + textureName,
                            "[dx11] texture swizzle could not balance call to {}; left unchanged",
                            textureName);
                        continue;
                    }
                    if (selected == 0 || selected == 1 || selected == 0x1906) {
                        replacements.put(calls.start(), selected == 0 ? "0.0" : "1.0");
                        replacementEnds.put(calls.start(), close + 1);
                    } else {
                        warnSwizzleOnce(
                            "cmp:" + textureName,
                            "[dx11] texture swizzle on {} is not supported for comparison call {}",
                            textureName, method);
                    }
                    continue;
                }
                if (gather) {
                    // GL selects the swizzled output channel before gathering
                    // the four neighbour texels.  HLSL's GatherRed/Green/
                    // Blue/Alpha selects that source channel, so remap the
                    // method instead of permuting the four neighbour results.
                    int channel = method.equals("GatherGreen") ? 1
                        : method.equals("GatherBlue") ? 2
                        : method.equals("GatherAlpha") ? 3 : 0;
                    int source = swizzle[channel];
                    int open = masked.indexOf('(', calls.start());
                    int close = open < 0
                        ? -1
                        : findMatchingParenSkippingComments(hlsl, open);
                    if (close < 0) {
                        warnSwizzleOnce(
                            "balance:" + textureName,
                            "[dx11] texture swizzle could not balance call to {}; left unchanged",
                            textureName);
                        continue;
                    }
                    if (source == 0 || source == 1) {
                        String literal = switch (type) {
                            case "int4" -> source == 0 ? "int4(0, 0, 0, 0)" : "int4(1, 1, 1, 1)";
                            case "uint4" -> source == 0 ? "uint4(0u, 0u, 0u, 0u)" : "uint4(1u, 1u, 1u, 1u)";
                            default -> source == 0
                                ? "float4(0.0, 0.0, 0.0, 0.0)"
                                : "float4(1.0, 1.0, 1.0, 1.0)";
                        };
                        replacements.put(calls.start(), literal);
                        replacementEnds.put(calls.start(), close + 1);
                    } else {
                        String targetMethod = switch (source) {
                            case 0x1903 -> "GatherRed";
                            case 0x1904 -> "GatherGreen";
                            case 0x1905 -> "GatherBlue";
                            case 0x1906 -> "GatherAlpha";
                            default -> null;
                        };
                        if (targetMethod == null) {
                            warnSwizzleOnce(
                                "comp:" + textureName,
                                "[dx11] texture swizzle on {} has an unsupported component; skipped",
                                textureName);
                        } else if (!targetMethod.equals(method)) {
                            replacements.put(calls.start(1), targetMethod);
                            replacementEnds.put(calls.start(1), calls.end(1));
                        }
                    }
                    continue;
                }
                if (!SWIZZLE_SAMPLE_METHODS.contains(method)) {
                    warnSwizzleOnce(
                        "method:" + method,
                        "[dx11] texture swizzle leaves unsupported texture method {} unchanged",
                        method);
                    continue;
                }
                int open = masked.indexOf('(', calls.start());
                if (open < 0) {
                    warnSwizzleOnce(
                        "open:" + textureName,
                        "[dx11] texture swizzle could not locate call to {}; left unchanged",
                        textureName);
                    continue;
                }
                int close = findMatchingParenSkippingComments(hlsl, open);
                if (close < 0) {
                    warnSwizzleOnce(
                        "balance:" + textureName,
                        "[dx11] texture swizzle could not balance call to {}; left unchanged",
                        textureName);
                    continue;
                }
                int start = calls.start();
                insertions.computeIfAbsent(start, ignored -> new ArrayList<>())
                    .add(wrapperName + "(");
                insertions.computeIfAbsent(close + 1, ignored -> new ArrayList<>())
                    .add(")");
                used = true;
            }
            if (used) {
                usedWrappers.add(wrapperName);
            }
        }
        if (insertions.isEmpty() && replacements.isEmpty()) {
            return hlsl;
        }
        StringBuilder wrapped = new StringBuilder(hlsl.length() + 64);
        int cursor = 0;
        while (cursor <= hlsl.length()) {
            if (cursor < hlsl.length() && replacements.containsKey(cursor)) {
                wrapped.append(replacements.get(cursor));
                cursor = replacementEnds.get(cursor);
                continue;
            }
            List<String> events = insertions.get(cursor);
            if (events != null) {
                for (String event : events) {
                    wrapped.append(event);
                }
            }
            if (cursor < hlsl.length()) {
                wrapped.append(hlsl.charAt(cursor));
            }
            ++cursor;
        }
        StringBuilder prototypes = new StringBuilder();
        StringBuilder definitions = new StringBuilder();
        for (String wrapperName : usedWrappers) {
            String type = wrapperTypes.get(wrapperName);
            prototypes.append(type).append(' ').append(wrapperName)
                .append('(').append(type).append(" v);\n");
            definitions.append('\n').append(wrapperBodies.get(wrapperName));
        }
        return prototypes.append(wrapped).append(definitions).toString();
    }

    private static int findMatchingParen(String text, int open) {
        int depth = 0;
        for (int i = open; i < text.length(); ++i) {
            char c = text.charAt(i);
            if (c == '(') {
                ++depth;
            } else if (c == ')') {
                --depth;
                if (depth == 0) {
                    return i;
                }
            }
        }
        return -1;
    }
}
