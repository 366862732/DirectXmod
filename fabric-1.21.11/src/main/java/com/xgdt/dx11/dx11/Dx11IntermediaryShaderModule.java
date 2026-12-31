package com.xgdt.dx11.dx11;

import java.nio.ByteBuffer;
import java.nio.IntBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import net.fabricmc.api.EnvType;
import net.fabricmc.api.Environment;
import org.jspecify.annotations.Nullable;
import org.lwjgl.PointerBuffer;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.util.spvc.Spvc;
import org.lwjgl.util.spvc.SpvcHlslVertexAttributeRemap;
import org.lwjgl.util.spvc.SpvcReflectedResource;

/**
 * SPIR-V module plus the reflection data needed to bind it through D3D11.
 *
 * <p>This is a D3D11/SM4.0 counterpart of the 26.2 DX12 module. It only
 * reflects uniform buffers, sampled images (including texel buffers), stage
 * inputs and stage outputs; storage buffers do not exist in the 1.21.11
 * {@code GpuDevice} API.</p>
 */
@Environment(EnvType.CLIENT)
final class Dx11IntermediaryShaderModule implements AutoCloseable {
    record SpvBlockMember(
        String name, int offset, int size, int glType, int arraySize,
        int arrayStride, int matrixStride, boolean rowMajor) {
    }

    record SpvUniformBuffer(
        String name, int bindingOffset, String[] memberNames, int[] memberOffsets,
        int dataSize, List<SpvBlockMember> members) {
    }

    record SpvSampler(String name, int bindingOffset, int dimensions, int glType) {
    }

    record SpvStorageImage(String name, int bindingOffset, int glType) {
    }

    record SpvVariable(String name, int locationOffset, int id, boolean used, int locationCount) {
    }

    private final String name;
    private final @Nullable ByteBuffer spirv;
    private final List<SpvUniformBuffer> uniformBuffers;
    private final List<SpvSampler> samplers;
    private final List<SpvStorageImage> storageImages;
    private final List<SpvVariable> outputs;
    private final List<SpvVariable> inputs;
    private final ShaderOptimization appliedOptimization;
    private boolean closed;

    private Dx11IntermediaryShaderModule(
        String name,
        @Nullable ByteBuffer spirv,
        List<SpvUniformBuffer> uniformBuffers,
        List<SpvSampler> samplers,
        List<SpvStorageImage> storageImages,
        List<SpvVariable> outputs,
        List<SpvVariable> inputs,
        ShaderOptimization appliedOptimization
    ) {
        this.name = name;
        this.spirv = spirv;
        this.uniformBuffers = uniformBuffers;
        this.samplers = samplers;
        this.storageImages = storageImages;
        this.outputs = outputs;
        this.inputs = inputs;
        this.appliedOptimization = appliedOptimization;
    }

    String name() {
        return this.name;
    }

    /**
     * Optimization level of the SPIR-V this module was actually built from.
     * Differs from the requested level when the optimizer rejected a stage
     * and the compiler fell back to unoptimized glslang output.
     */
    ShaderOptimization appliedOptimization() {
        return this.appliedOptimization;
    }

    List<SpvVariable> inputs() {
        return this.inputs;
    }

    /** Names of stage inputs that the compiled shader actually reads. */
    Set<String> usedInputNames() {
        Set<String> names = new HashSet<>();
        for (SpvVariable input : this.inputs) {
            if (input.used()) {
                names.add(input.name());
            }
        }
        return names;
    }

    List<SpvVariable> outputs() {
        return this.outputs;
    }

    List<SpvUniformBuffer> uniformBuffers() {
        return this.uniformBuffers;
    }

    List<SpvSampler> samplers() {
        return this.samplers;
    }

    List<SpvStorageImage> storageImages() {
        return this.storageImages;
    }

    boolean hasUniformBuffer(String resourceName) {
        return this.getUniformBuffer(resourceName) != null;
    }

    boolean hasSampler(String resourceName) {
        return this.getSampler(resourceName) != null;
    }

    /**
     * Parses SPIR-V and reflects the resources used by the shader. Output
     * locations are compacted to 0..n-1 to match the linked GL program
     * behaviour, preserving the declared location order.  A fragment output's
     * location is its draw-buffer (render target) index, so assigning new
     * locations in reflection order would swap the targets of multi-output
     * passes.
     */
    static Dx11IntermediaryShaderModule createFromSpirv(
        String filename, ByteBuffer spirv, ShaderOptimization appliedOptimization)
        throws Dx11ShaderCompileException {
        List<SpvUniformBuffer> uniformBuffers = new ArrayList<>();
        List<SpvSampler> samplers = new ArrayList<>();
        List<SpvStorageImage> storageImages = new ArrayList<>();
        List<SpvVariable> outputs = new ArrayList<>();
        List<SpvVariable> inputs = new ArrayList<>();
        sanitizeHlslReservedNames(spirv);
        Set<Integer> usedIds = collectUsedIds(spirv);
        try (MemoryStack stack = MemoryStack.stackPush()) {
            PointerBuffer pointer = stack.callocPointer(1);
            IntBuffer intReturnBuffer = stack.callocInt(1);
            throwIfError(Spvc.spvc_context_create(pointer), "Couldn't create spvc context");
            long context = pointer.get(0);
            try {
                throwIfError(
                    Spvc.spvc_context_parse_spirv(
                        context, spirv.asIntBuffer(), (long) (spirv.remaining() / 4), pointer),
                    "Couldn't parse spirv");
                long ir = pointer.get(0);
                throwIfError(
                    Spvc.spvc_context_create_compiler(context, Spvc.SPVC_BACKEND_HLSL, ir, 1, pointer),
                    "Couldn't create compiler");
                long compiler = pointer.get(0);
                PointerBuffer activeSet = stack.callocPointer(1);
                throwIfError(
                    Spvc.spvc_compiler_get_active_interface_variables(compiler, activeSet),
                    "Couldn't get active interface variables");
                if (activeSet.get(0) != 0L) {
                    throwIfError(
                        Spvc.spvc_compiler_set_enabled_interface_variables(compiler, activeSet.get(0)),
                        "Couldn't set active interface variables");
                }
                throwIfError(
                    Spvc.spvc_compiler_create_shader_resources(compiler, pointer),
                    "Couldn't create resource list");
                long spvcResources = pointer.get(0);
                PointerBuffer countPointer = stack.callocPointer(1);

                // SPVC_RESOURCE_TYPE_UNIFORM_BUFFER = 1
                throwIfError(
                    Spvc.spvc_resources_get_resource_list_for_type(spvcResources, 1, pointer, countPointer),
                    "Couldn't list uniform buffers");
                long spvcList = pointer.get(0);
                int spvcCount = (int) countPointer.get(0);
                SpvcReflectedResource.Buffer resources = SpvcReflectedResource.create(spvcList, spvcCount);
                for (int i = 0; i < spvcCount; ++i) {
                    SpvcReflectedResource resource = resources.get(i);
                    int bindingOffset = getDecorationOffset(compiler, resource, 33, intReturnBuffer);
                    long blockType = Spvc.spvc_compiler_get_type_handle(
                        compiler, resource.base_type_id());
                    List<SpvBlockMember> members = new ArrayList<>();
                    collectBlockMembers(compiler, blockType, resource.base_type_id(), "", 0, members);
                    uniformBuffers.add(new SpvUniformBuffer(
                        resource.nameString(), bindingOffset,
                        blockMemberNames(compiler, resource), blockMemberOffsets(compiler, resource),
                        blockDataSize(compiler, blockType), List.copyOf(members)));
                }

                // SPVC_RESOURCE_TYPE_SAMPLED_IMAGE = 7
                throwIfError(
                    Spvc.spvc_resources_get_resource_list_for_type(spvcResources, 7, pointer, countPointer),
                    "Couldn't list sampled images");
                spvcList = pointer.get(0);
                spvcCount = (int) countPointer.get(0);
                resources = SpvcReflectedResource.create(spvcList, spvcCount);
                for (int i = 0; i < spvcCount; ++i) {
                    SpvcReflectedResource resource = resources.get(i);
                    // Declared-but-never-loaded samplers are still listed by
                    // reflection.  They consume neither a texture unit nor a
                    // D3D11 sampler register, and emitting them would make a
                    // program that only uses a subset of a shader pack's
                    // samplers look over the register limit.
                    if (!usedIds.contains(resource.id())) {
                        continue;
                    }
                    int bindingOffset = getDecorationOffset(compiler, resource, 33, intReturnBuffer);
                    long typeHandle = Spvc.spvc_compiler_get_type_handle(compiler, resource.type_id());
                    int dimension = Spvc.spvc_type_get_image_dimension(typeHandle);
                    samplers.add(new SpvSampler(resource.nameString(), bindingOffset,
                        dimension, samplerGlType(compiler, typeHandle, dimension)));
                }

                // SPVC_RESOURCE_TYPE_STORAGE_IMAGE = 6
                throwIfError(
                    Spvc.spvc_resources_get_resource_list_for_type(spvcResources, 6, pointer, countPointer),
                    "Couldn't list storage images");
                spvcList = pointer.get(0);
                spvcCount = (int) countPointer.get(0);
                resources = SpvcReflectedResource.create(spvcList, spvcCount);
                for (int i = 0; i < spvcCount; ++i) {
                    SpvcReflectedResource resource = resources.get(i);
                    if (!usedIds.contains(resource.id())) {
                        continue;
                    }
                    int bindingOffset = getDecorationOffset(compiler, resource, 33, intReturnBuffer);
                    long imageType = Spvc.spvc_compiler_get_type_handle(compiler, resource.type_id());
                    int imageDim = Spvc.spvc_type_get_image_dimension(imageType);
                    storageImages.add(new SpvStorageImage(
                        resource.nameString(), bindingOffset, imageGlType(imageDim)));
                }

                // SPVC_RESOURCE_TYPE_STAGE_OUTPUT = 4
                throwIfError(
                    Spvc.spvc_resources_get_resource_list_for_type(spvcResources, 4, pointer, countPointer),
                    "Couldn't list output variables");
                spvcList = pointer.get(0);
                spvcCount = (int) countPointer.get(0);
                resources = SpvcReflectedResource.create(spvcList, spvcCount);
                for (int i = 0; i < spvcCount; ++i) {
                    SpvcReflectedResource resource = resources.get(i);
                    int locationOffset = getDecorationOffset(compiler, resource, 30, intReturnBuffer);
                    long outputType = Spvc.spvc_compiler_get_type_handle(
                        compiler, resource.base_type_id());
                    outputs.add(new SpvVariable(
                        resource.nameString(), locationOffset, resource.id(),
                        usedIds.contains(resource.id()),
                        typeLocationCount(compiler, outputType)));
                }

                // SPVC_RESOURCE_TYPE_STAGE_INPUT = 3
                throwIfError(
                    Spvc.spvc_resources_get_resource_list_for_type(spvcResources, 3, pointer, countPointer),
                    "Couldn't list input variables");
                spvcList = pointer.get(0);
                spvcCount = (int) countPointer.get(0);
                resources = SpvcReflectedResource.create(spvcList, spvcCount);
                for (int i = 0; i < spvcCount; ++i) {
                    SpvcReflectedResource resource = resources.get(i);
                    int locationOffset = getDecorationOffset(compiler, resource, 30, intReturnBuffer);
                    long inputType = Spvc.spvc_compiler_get_type_handle(
                        compiler, resource.base_type_id());
                    inputs.add(new SpvVariable(
                        resource.nameString(), locationOffset, resource.id(),
                        usedIds.contains(resource.id()),
                        typeLocationCount(compiler, inputType)));
                }
            } finally {
                Spvc.spvc_context_destroy(context);
            }
        }

        IntBuffer spvAsIntBuffer = spirv.asIntBuffer();
        outputs = sortedOutputsByLocation(outputs, spvAsIntBuffer);
        int[] outputLocations = outputBaseLocations(outputs);
        for (int i = 0; i < outputs.size(); ++i) {
            spvAsIntBuffer.put(outputs.get(i).locationOffset(), outputLocations[i]);
        }
        return new Dx11IntermediaryShaderModule(
            filename, spirv, uniformBuffers, samplers, storageImages, outputs, inputs,
            appliedOptimization);
    }

    @Override
    public void close() {
        if (this.closed) {
            return;
        }
        this.closed = true;
        if (this.spirv != null) {
            MemoryUtil.memFree(this.spirv);
        }
    }

    /**
     * Assigns locations to the stage outputs and returns their names mapped to
     * the base location of each output.
     *
     * <p>An output can occupy more than one location: a matrix consumes one
     * location per HLSL column, an array one per element and a struct one per
     * member.  The HLSL compiler expands those types into consecutive
     * semantics, so every following output must start after the whole
     * footprint.  Giving each variable one location would make a matrix and
     * the output after it share a semantic, and D3DCompiler then rejects the
     * shader with {@code X4503: output TEXCOORDn used more than once}.</p>
     *
     * <p>The vertex stage owns this mapping.  The fragment stage is remapped
     * to the same base locations by name, so a fragment shader that reads a
     * non-prefix subset of the vertex outputs still matches the vertex
     * shader's output signature.</p>
     */
    Map<String, Integer> rebindOutputs() throws Dx11ShaderCompileException {
        if (this.spirv == null) {
            throw new IllegalStateException("Attempt to use invalid shader");
        }
        IntBuffer spvAsIntBuffer = this.spirv.asIntBuffer();
        List<SpvVariable> ordered = sortedOutputsByLocation(this.outputs, spvAsIntBuffer);
        int[] locations = outputBaseLocations(ordered);
        Map<String, Integer> names = new LinkedHashMap<>(ordered.size());
        for (int i = 0; i < ordered.size(); ++i) {
            SpvVariable output = ordered.get(i);
            spvAsIntBuffer.put(output.locationOffset(), locations[i]);
            names.put(output.name(), locations[i]);
        }
        return names;
    }

    /**
     * Orders stage outputs by their declared SPIR-V location.
     *
     * <p>SPIRV-Cross reports resources in an unspecified order, which is not
     * necessarily declaration or location order.  Location 0 must stay the
     * first render target and location 1 the second: a deferred pass may
     * write the lit scene to location 0 and clear a different target at
     * location 1, and swapping them leaves the scene color buffer black.
     * Compacting afterwards closes gaps while keeping this order.</p>
     */
    static List<SpvVariable> sortedOutputsByLocation(List<SpvVariable> outputs, IntBuffer spirv) {
        List<SpvVariable> ordered = new ArrayList<>(outputs);
        ordered.sort(Comparator.comparingInt(output -> spirv.get(output.locationOffset())));
        return ordered;
    }

    /** Base location of every stage output, in declared-location order. */
    static int[] outputBaseLocations(List<SpvVariable> outputs) {
        int[] locations = new int[outputs.size()];
        int next = 0;
        for (int i = 0; i < outputs.size(); ++i) {
            locations[i] = next;
            next += Math.max(1, outputs.get(i).locationCount());
        }
        return locations;
    }

    /**
     * Rewrites compact vertex-input locations and resource bindings.
     *
     * <p>Input locations are compacted to the order of the linked inputs
     * (location 0 is POSITION, location n is TEXCOORD(n-1)).  Uniform buffers
     * use the {@code b#} namespace and sampled images / texel buffers use the
     * {@code t#} namespace, exactly like the native render pass expects.</p>
     */
    List<String> rebind(
        List<String> inputVariables,
        List<Dx11CompiledShader.Binding> entries)
        throws Dx11ShaderCompileException {
        if (this.spirv == null) {
            throw new IllegalStateException("Attempt to use invalid shader");
        }
        IntBuffer spvAsIntBuffer = this.spirv.asIntBuffer();
        Set<String> remainingInputs = new HashSet<>();
        for (SpvVariable input : this.inputs) {
            if (input.used()) {
                remainingInputs.add(input.name());
            }
        }

        String previousName = null;
        int attribLocation = 0;
        List<String> linkedInputs = new ArrayList<>();
        for (int index = 0; index < inputVariables.size(); ++index) {
            String variableName = inputVariables.get(index);
            SpvVariable inputVariable = this.getInputVariable(variableName);
            if (inputVariable == null) {
                continue;
            }
            if (!variableName.equals(previousName)) {
                spvAsIntBuffer.put(inputVariable.locationOffset(), attribLocation);
                remainingInputs.remove(variableName);
                linkedInputs.add(variableName);
            }
            ++attribLocation;
            previousName = variableName;
        }
        return this.bindResources(spvAsIntBuffer, entries, remainingInputs, linkedInputs);
    }

    /**
     * Rewrites fragment-input locations to the vertex outputs' base locations
     * and resource bindings.
     *
     * <p>A used input takes the base location of the vertex output with the
     * same name.  Matrices, arrays and structs must keep the same starting
     * location in both stages because HLSL expansion consumes consecutive
     * semantics in the pixel shader too.</p>
     */
    List<String> rebindLinkedInputs(
        Map<String, Integer> vertexOutputLocations,
        List<Dx11CompiledShader.Binding> entries)
        throws Dx11ShaderCompileException {
        if (this.spirv == null) {
            throw new IllegalStateException("Attempt to use invalid shader");
        }
        IntBuffer spvAsIntBuffer = this.spirv.asIntBuffer();
        Set<String> remainingInputs = new HashSet<>();
        for (SpvVariable input : this.inputs) {
            if (input.used()) {
                remainingInputs.add(input.name());
            }
        }

        int nextLocation = 0;
        for (int location : vertexOutputLocations.values()) {
            nextLocation = Math.max(nextLocation, location + 1);
        }

        List<String> linkedInputs = new ArrayList<>();
        for (SpvVariable input : this.inputs) {
            if (!input.used()) {
                continue;
            }
            Integer location = vertexOutputLocations.get(input.name());
            if (location == null) {
                // Reported by bindResources below.
                continue;
            }
            spvAsIntBuffer.put(input.locationOffset(), location);
            remainingInputs.remove(input.name());
            linkedInputs.add(input.name());
            nextLocation = Math.max(
                nextLocation, location + Math.max(1, input.locationCount()));
        }

        // Unused fragment inputs are stripped from the HLSL afterwards. Move
        // them past every live input; an old shared location must not make the
        // stripper remove a used member with the same location.
        for (SpvVariable input : this.inputs) {
            if (!input.used()) {
                spvAsIntBuffer.put(input.locationOffset(), nextLocation);
                nextLocation += Math.max(1, input.locationCount());
            }
        }
        return this.bindResources(spvAsIntBuffer, entries, remainingInputs, linkedInputs);
    }

    private List<String> bindResources(
        IntBuffer spvAsIntBuffer,
        List<Dx11CompiledShader.Binding> entries,
        Set<String> remainingInputs,
        List<String> linkedInputs)
        throws Dx11ShaderCompileException {
        Set<String> remainingUniformBuffers = new HashSet<>();
        Set<String> remainingSamplers = new HashSet<>();
        Set<String> remainingStorageImages = new HashSet<>();
        for (SpvUniformBuffer buffer : this.uniformBuffers) {
            remainingUniformBuffers.add(buffer.name());
        }
        for (SpvSampler sampler : this.samplers) {
            remainingSamplers.add(sampler.name());
        }
        for (SpvStorageImage image : this.storageImages) {
            remainingStorageImages.add(image.name());
        }

        for (Dx11CompiledShader.Binding entry : entries) {
            switch (entry.type()) {
                case UNIFORM_BUFFER -> {
                    SpvUniformBuffer buffer = this.getUniformBuffer(entry.name());
                    if (buffer != null) {
                        spvAsIntBuffer.put(buffer.bindingOffset(), entry.slot());
                        remainingUniformBuffers.remove(entry.name());
                    }
                }
                case SAMPLED_IMAGE, TEXEL_BUFFER -> {
                    SpvSampler sampler = this.getSampler(entry.name());
                    if (sampler != null) {
                        spvAsIntBuffer.put(sampler.bindingOffset(), entry.slot());
                        remainingSamplers.remove(entry.name());
                    }
                }
                case STORAGE_IMAGE -> {
                    SpvStorageImage image = this.getStorageImage(entry.name());
                    if (image != null) {
                        spvAsIntBuffer.put(image.bindingOffset(), entry.slot());
                        remainingStorageImages.remove(entry.name());
                    }
                }
            }
        }

        // A resource that the pipeline did not declare cannot be bound by the
        // render pass. Report it as a compile error rather than reading zeroes
        // at runtime.
        if (!remainingInputs.isEmpty()) {
            throw new Dx11ShaderCompileException(
                this.name + " expects input variables which are not being provided: " + remainingInputs);
        }
        if (!remainingUniformBuffers.isEmpty()) {
            throw new Dx11ShaderCompileException(
                this.name + " expects uniform buffers which are not being provided: " + remainingUniformBuffers);
        }
        if (!remainingSamplers.isEmpty()) {
            throw new Dx11ShaderCompileException(
                this.name + " expects samplers which are not being provided: " + remainingSamplers);
        }
        if (!remainingStorageImages.isEmpty()) {
            throw new Dx11ShaderCompileException(
                this.name + " expects storage images which are not being provided: "
                    + remainingStorageImages);
        }
        return linkedInputs;
    }

    /** Rewritten vertex HLSL and whether the stage reads {@code SV_VertexID}. */
    record VertexIdRewrite(String hlsl, boolean usesVertexId) {
    }

    /**
     * Emulates OpenGL's {@code gl_VertexID} semantics on Direct3D 11.
     *
     * <p>{@code SV_VertexID} in D3D11 is the zero-based index or vertex
     * ordinal and excludes {@code BaseVertexLocation} and
     * {@code StartVertexLocation}, while GL's {@code gl_VertexID} includes
     * them. The native draw path stores the per-draw offset in the system
     * constant buffer at {@code b13}; this rewrite injects that buffer and
     * adds its value to every read of the vertex-ID stage input.</p>
     */
    static VertexIdRewrite rewriteVertexIdOffset(String hlsl) {
        int structStart = hlsl.indexOf("struct SPIRV_Cross_Input");
        if (structStart < 0) {
            return new VertexIdRewrite(hlsl, false);
        }
        int open = hlsl.indexOf('{', structStart);
        int close = open < 0 ? -1 : hlsl.indexOf("};", open);
        if (open < 0 || close < 0) {
            return new VertexIdRewrite(hlsl, false);
        }
        String structBody = hlsl.substring(open + 1, close);
        Matcher member = Pattern.compile(
            "(?m)^([ \\t]*)(?:nointerpolation[ \\t]+)?([A-Za-z_][A-Za-z0-9_]*)"
                + "[ \\t]+([A-Za-z_][A-Za-z0-9_]*)[ \\t]*:[ \\t]*SV_VertexID[ \\t]*;[ \\t]*$")
            .matcher(structBody);
        if (!member.find()) {
            return new VertexIdRewrite(hlsl, false);
        }
        String type = member.group(2);
        String name = member.group(3);
        String rawName = "_dx11VertexIdRaw";
        String rewrittenStruct = member.replaceFirst(Matcher.quoteReplacement(
            member.group(1) + type + " " + rawName + " : SV_VertexID;"));
        String result = hlsl.substring(0, open + 1)
            + rewrittenStruct
            + hlsl.substring(close);

        String expression;
        if ("uint".equals(type)) {
            expression = "(stage_input." + rawName + " + _dx11VertexIdOffset)";
        } else if ("int".equals(type)) {
            expression = "int(uint(stage_input." + rawName + ") + _dx11VertexIdOffset)";
        } else {
            expression = "((" + type + ")(uint(stage_input." + rawName
                + ") + _dx11VertexIdOffset))";
        }
        result = Pattern.compile("\\bstage_input\\." + Pattern.quote(name) + "\\b")
            .matcher(result)
            .replaceAll(Matcher.quoteReplacement(expression));

        String systemBuffer =
            "cbuffer Dx11SystemVertexOffset : register(b13)\n"
                + "{\n"
                + "    uint _dx11VertexIdOffset;\n"
                + "    uint3 _dx11VertexIdPad;\n"
                + "};\n\n";
        return new VertexIdRewrite(systemBuffer + result, true);
    }

    /**
     * Emits HLSL through SPIRV-Cross' HLSL backend using shader model 4.0.
     * SM4.0 is the common denominator of Direct3D 10.0 and 10.1 hardware.
     */
    String toHlsl(boolean isVertex) throws Dx11ShaderCompileException {
        return this.toHlsl(isVertex ? 0 : 1);
    }

    /**
     * Emits an SM5.0 compute shader. Compute only exists at feature level
     * 11.0, so the higher shader model is always available here.
     */
    String toComputeHlsl() throws Dx11ShaderCompileException {
        return this.toHlsl(2);
    }

    private String toHlsl(int mode) throws Dx11ShaderCompileException {
        final boolean isVertex = mode == 0;
        if (this.spirv == null) {
            throw new IllegalStateException("Attempt to use invalid shader");
        }
        try (MemoryStack stack = MemoryStack.stackPush()) {
            PointerBuffer pointer = stack.callocPointer(1);
            throwIfError(Spvc.spvc_context_create(pointer), "Couldn't create spvc context");
            long context = pointer.get(0);
            try {
                throwIfError(
                    Spvc.spvc_context_parse_spirv(
                        context, this.spirv.asIntBuffer(), (long) (this.spirv.remaining() / 4), pointer),
                    "Couldn't parse spirv");
                long ir = pointer.get(0);
                throwIfError(
                    Spvc.spvc_context_create_compiler(context, Spvc.SPVC_BACKEND_HLSL, ir, 1, pointer),
                    "Couldn't create HLSL compiler");
                long compiler = pointer.get(0);
                PointerBuffer activeSet = stack.callocPointer(1);
                throwIfError(
                    Spvc.spvc_compiler_get_active_interface_variables(compiler, activeSet),
                    "Couldn't get active interface variables");
                if (activeSet.get(0) != 0L) {
                    throwIfError(
                        Spvc.spvc_compiler_set_enabled_interface_variables(compiler, activeSet.get(0)),
                        "Couldn't set active interface variables");
                }
                throwIfError(
                    Spvc.spvc_compiler_create_compiler_options(compiler, pointer),
                    "Couldn't create compiler options");
                long options = pointer.get(0);
                throwIfError(
                    Spvc.spvc_compiler_options_set_uint(
                        options, Spvc.SPVC_COMPILER_OPTION_HLSL_SHADER_MODEL, mode == 2 ? 50 : 40),
                    "Couldn't set HLSL shader model");
                throwIfError(
                    Spvc.spvc_compiler_install_compiler_options(compiler, options),
                    "Couldn't install compiler options");

                if (isVertex && !this.inputs.isEmpty()) {
                    int prevLoc = -1;
                    for (SpvVariable input : this.inputs) {
                        int loc = this.spirv.asIntBuffer().get(input.locationOffset());
                        if (loc != prevLoc) {
                            String semantic = loc == 0 ? "POSITION" : ("TEXCOORD" + (loc - 1));
                            SpvcHlslVertexAttributeRemap remap = SpvcHlslVertexAttributeRemap.calloc(stack);
                            remap.location(loc);
                            remap.semantic(stack.UTF8(semantic));
                            throwIfError(
                                Spvc.spvc_compiler_hlsl_add_vertex_attribute_remap(compiler, remap, 1),
                                "Couldn't add vertex attribute remap");
                            prevLoc = loc;
                        }
                    }
                }

                int compileResult = Spvc.spvc_compiler_compile(compiler, pointer);
                if (compileResult != 0) {
                    String detail = Spvc.spvc_context_get_last_error_string(context);
                    throwIfError(
                        compileResult,
                        "Couldn't compile HLSL"
                            + (detail != null && !detail.isEmpty() ? ": " + detail : ""));
                }
                String hlsl = MemoryUtil.memUTF8(pointer.get(0));
                // SPIRV-Cross emits SM5.1-style `register(tN, spaceN)`
                // qualifiers for some inputs.  SM4.0 accepts only `register(tN)`.
                hlsl = hlsl.replaceAll(
                    "register\\(([abctsu]\\d+)\\s*,\\s*space\\d+\\)", "register($1)");
                if (mode == 1) {
                    hlsl = this.stripUnusedFragmentInputs(hlsl);
                }
                return hlsl;
            } finally {
                Spvc.spvc_context_destroy(context);
            }
        }
    }

    /**
     * Removes stage inputs that the fragment shader never reads from the
     * generated HLSL input struct and its {@code stage_input} assignments.
     *
     * <p>SPIRV-Cross' active-interface filter leaves unused stage inputs in
     * {@code SPIRV_Cross_Input}.  D3D11 rejects a pixel-shader input signature
     * that is not a subset of the vertex-shader output signature, so they must
     * be removed here.</p>
     */
    private String stripUnusedFragmentInputs(String hlsl) {
        Set<String> unusedNames = new HashSet<>();
        Set<Integer> unusedLocations = new HashSet<>();
        Set<Integer> usedLocations = new HashSet<>();
        IntBuffer spvAsIntBuffer = this.spirv == null ? null : this.spirv.asIntBuffer();
        for (SpvVariable input : this.inputs) {
            if (input.used()) {
                if (spvAsIntBuffer != null) {
                    usedLocations.add(spvAsIntBuffer.get(input.locationOffset()));
                }
            } else {
                unusedNames.add(input.name());
                if (spvAsIntBuffer != null) {
                    unusedLocations.add(spvAsIntBuffer.get(input.locationOffset()));
                }
            }
        }
        if (unusedNames.isEmpty()) {
            return hlsl;
        }
        return removeInputMembers(hlsl, unusedNames, unusedLocations, usedLocations, false);
    }

    /**
     * Removes vertex inputs that the pipeline's vertex format does not provide.
     *
     * <p>D3D11 validates the input layout against every element of the vertex
     * shader's input signature, even elements the shader never reads. A compact
     * terrain format drops the unused normal, so its generated HLSL must drop
     * the matching signature member or {@code CreateInputLayout} fails with
     * E_INVALIDARG.</p>
     */
    String stripUnprovidedVertexInputs(String hlsl, Collection<String> providedInputs) {
        if (this.spirv == null || this.inputs.isEmpty()) {
            return hlsl;
        }
        Set<String> removeNames = new HashSet<>();
        for (SpvVariable input : this.inputs) {
            if (!input.used() && !providedInputs.contains(input.name())) {
                removeNames.add(input.name());
            }
        }
        if (removeNames.isEmpty()) {
            return hlsl;
        }
        // Only user attributes are candidates.  System values (for example
        // SV_VertexID) never come from the vertex format and must stay in the
        // signature even when they are unused.
        return removeInputMembers(hlsl, removeNames, null, Set.of(), true);
    }

    /**
     * Makes the fragment input signature a prefix of the vertex output
     * signature.
     *
     * <p>Direct3D 11 links separately compiled stages through the packed
     * register locations in each bytecode signature, not by remapping
     * semantics.  The compiler packs user varyings into registers in
     * declaration order, so a pixel shader that consumes a suffix of the
     * vertex outputs (for example {@code TEXCOORD1..3} while the vertex shader
     * also emits {@code TEXCOORD0}) starts its first input in the register
     * component occupied by the missing output.  A {@code float2} then reads
     * {@code (TEXCOORD0.x, TEXCOORD1.x)} instead of {@code TEXCOORD1.xy}.</p>
     *
     * <p>Mirroring every vertex output that precedes the last fragment input
     * restores the shared packing.  Outputs the fragment does not read are
     * kept as signature members only; their components are never accessed.
     * {@code SV_} members are system values, are allocated separately from
     * the packed interface, and stay owned by each stage.</p>
     */
    static String mirrorVertexOutputs(String vertexHlsl, String fragmentHlsl) {
        int vertexStruct = vertexHlsl.indexOf("struct SPIRV_Cross_Output");
        int fragmentStruct = fragmentHlsl.indexOf("struct SPIRV_Cross_Input");
        if (vertexStruct < 0 || fragmentStruct < 0) {
            return fragmentHlsl;
        }
        int vertexOpen = vertexHlsl.indexOf('{', vertexStruct);
        int vertexClose = vertexOpen < 0 ? -1 : vertexHlsl.indexOf("};", vertexOpen);
        int fragmentOpen = fragmentHlsl.indexOf('{', fragmentStruct);
        int fragmentClose = fragmentOpen < 0 ? -1 : fragmentHlsl.indexOf("};", fragmentOpen);
        if (vertexOpen < 0 || vertexClose < 0 || fragmentOpen < 0 || fragmentClose < 0) {
            return fragmentHlsl;
        }

        List<String> vertexMembers = new ArrayList<>();
        List<String> vertexSemantics = new ArrayList<>();
        for (String line : vertexHlsl.substring(vertexOpen + 1, vertexClose).split("\n", -1)) {
            String semantic = structMemberSemantic(line);
            if (semantic == null || isSystemSemantic(semantic)) {
                continue;
            }
            vertexMembers.add(line);
            vertexSemantics.add(normalizeSemantic(semantic));
        }
        if (vertexMembers.isEmpty()) {
            return fragmentHlsl;
        }

        Map<String, String> fragmentMembers = new HashMap<>();
        List<String> fragmentSystem = new ArrayList<>();
        List<String> fragmentExtras = new ArrayList<>();
        for (String line : fragmentHlsl.substring(fragmentOpen + 1, fragmentClose).split("\n", -1)) {
            String semantic = structMemberSemantic(line);
            if (semantic == null) {
                continue;
            }
            if (isSystemSemantic(semantic)) {
                fragmentSystem.add(line);
            } else if (vertexSemantics.contains(normalizeSemantic(semantic))) {
                fragmentMembers.put(normalizeSemantic(semantic), line);
            } else {
                fragmentExtras.add(line);
            }
        }

        int lastInput = -1;
        for (int i = 0; i < vertexSemantics.size(); ++i) {
            if (fragmentMembers.containsKey(vertexSemantics.get(i))) {
                lastInput = i;
            }
        }
        if (lastInput < 0) {
            // The fragment reads no vertex output; there is no packed
            // interface to align.
            return fragmentHlsl;
        }

        List<String> mirrored = new ArrayList<>(
            lastInput + 1 + fragmentSystem.size() + fragmentExtras.size());
        for (int i = 0; i <= lastInput; ++i) {
            String existing = fragmentMembers.get(vertexSemantics.get(i));
            mirrored.add(existing != null ? existing : vertexMembers.get(i));
        }
        mirrored.addAll(fragmentSystem);
        mirrored.addAll(fragmentExtras);

        String body = "\n" + String.join("\n", mirrored) + "\n";
        return fragmentHlsl.substring(0, fragmentOpen + 1)
            + body
            + fragmentHlsl.substring(fragmentClose);
    }

    private static boolean isSystemSemantic(String semantic) {
        return semantic.length() >= 3
            && semantic.substring(0, 3).equalsIgnoreCase("SV_");
    }

    private static String normalizeSemantic(String semantic) {
        return semantic.toUpperCase(Locale.ROOT);
    }

    static String removeInputMembers(
        String hlsl,
        Set<String> removeNames,
        @Nullable Set<Integer> removeLocations,
        Set<Integer> keptLocations,
        boolean texcoordOnly) {
        String marker = "struct SPIRV_Cross_Input";
        int structStart = hlsl.indexOf(marker);
        if (structStart < 0) {
            return hlsl;
        }
        int open = hlsl.indexOf('{', structStart);
        int close = open < 0 ? -1 : hlsl.indexOf("};", open);
        if (open < 0 || close < 0) {
            return hlsl;
        }

        List<String> keptLines = new ArrayList<>();
        Set<String> removedMembers = new HashSet<>();
        for (String line : hlsl.substring(open + 1, close).split("\n", -1)) {
            String member = structMemberName(line);
            String semantic = structMemberSemantic(line);
            boolean remove = member != null && removeNames.contains(member);
            if (remove && texcoordOnly) {
                remove = semantic != null && semantic.startsWith("TEXCOORD");
            }
            if (!remove && removeLocations != null
                && semantic != null && semantic.startsWith("TEXCOORD")) {
                try {
                    int location = Integer.parseInt(semantic.substring("TEXCOORD".length()));
                    remove = removeLocations.contains(location)
                        && !keptLocations.contains(location);
                } catch (NumberFormatException ignored) {
                    // Not a numbered TEXCOORD semantic; leave the member alone.
                }
            }
            if (remove && member != null) {
                removedMembers.add(member);
            } else {
                keptLines.add(line);
            }
        }
        if (removedMembers.isEmpty()) {
            return hlsl;
        }

        String result;
        boolean allRemoved = keptLines.stream().allMatch(String::isBlank);
        if (allRemoved) {
            // No inputs left at all: drop the empty struct and the parameter.
            result = hlsl.substring(0, structStart) + hlsl.substring(close + 2);
            result = result.replace(
                "SPIRV_Cross_Output main(SPIRV_Cross_Input stage_input)",
                "SPIRV_Cross_Output main()");
        } else {
            result = hlsl.substring(0, open + 1)
                + String.join("\n", keptLines)
                + hlsl.substring(close);
        }
        for (String member : removedMembers) {
            result = result.replaceAll(
                "(?m)^[ \\t]*[^;=\\n]*=[ \\t]*stage_input\\."
                    + Pattern.quote(member) + "[ \\t]*;[ \\t]*\\n?",
                "");
        }
        return result;
    }

    private static @Nullable String structMemberName(String line) {
        String declaration = structMemberDeclaration(line);
        if (declaration == null) {
            return null;
        }
        int space = declaration.lastIndexOf(' ');
        if (space < 0) {
            return null;
        }
        String name = declaration.substring(space + 1).strip();
        int bracket = name.indexOf('[');
        if (bracket >= 0) {
            name = name.substring(0, bracket);
        }
        return name.isEmpty() ? null : name;
    }

    private static @Nullable String structMemberSemantic(String line) {
        int colon = line.indexOf(':');
        if (colon < 0) {
            return null;
        }
        String semantic = line.substring(colon + 1).strip();
        int semicolon = semantic.indexOf(';');
        if (semicolon >= 0) {
            semantic = semantic.substring(0, semicolon).strip();
        }
        return semantic.isEmpty() ? null : semantic;
    }

    private static @Nullable String structMemberDeclaration(String line) {
        int colon = line.indexOf(':');
        if (colon < 0) {
            return null;
        }
        String declaration = line.substring(0, colon).strip();
        return declaration.isEmpty() ? null : declaration;
    }

    Dx11IntermediaryShaderModule cloneForCompile() {
        if (this.spirv == null) {
            return this;
        }
        ByteBuffer duplicate = MemoryUtil.memCalloc(this.spirv.remaining());
        MemoryUtil.memCopy(this.spirv, duplicate);
        return new Dx11IntermediaryShaderModule(
            this.name, duplicate, this.uniformBuffers, this.samplers, this.storageImages,
            this.outputs, this.inputs, this.appliedOptimization);
    }

    private @Nullable SpvUniformBuffer getUniformBuffer(String resourceName) {
        for (SpvUniformBuffer buffer : this.uniformBuffers) {
            if (buffer.name().equals(resourceName)) {
                return buffer;
            }
        }
        return null;
    }

    private @Nullable SpvSampler getSampler(String resourceName) {
        for (SpvSampler sampler : this.samplers) {
            if (sampler.name().equals(resourceName)) {
                return sampler;
            }
        }
        return null;
    }

    private @Nullable SpvStorageImage getStorageImage(String resourceName) {
        for (SpvStorageImage image : this.storageImages) {
            if (image.name().equals(resourceName)) {
                return image;
            }
        }
        return null;
    }

    private @Nullable SpvVariable getInputVariable(String resourceName) {
        for (SpvVariable input : this.inputs) {
            if (input.name().equals(resourceName)) {
                return input;
            }
        }
        return null;
    }

    /**
     * Number of interface locations a reflected type occupies.
     *
     * <p>SPIR-V assigns one location per matrix column, per array element and
     * per struct member.  HLSL expands the same types into consecutive
     * semantics, so this footprint must be left free before the next variable
     * starts.  For a matrix the HLSL expansion follows
     * {@code float{columns}x{vecsize}}: the columns become rows and each of
     * the {@code vecsize} HLSL columns takes one semantic.  64-bit components
     * occupy two 32-bit locations.</p>
     */
    static int typeLocationCount(long compiler, long type) {
        int elements = 1;
        int dimensions = Spvc.spvc_type_get_num_array_dimensions(type);
        for (int i = 0; i < dimensions; ++i) {
            elements *= Math.max(1, Spvc.spvc_type_get_array_dimension(type, i));
        }

        int perElement;
        if (Spvc.spvc_type_get_basetype(type) == Spvc.SPVC_BASETYPE_STRUCT) {
            perElement = 0;
            int members = Spvc.spvc_type_get_num_member_types(type);
            for (int i = 0; i < members; ++i) {
                // The C API returns a type ID here, not a type handle.
                long memberType = Spvc.spvc_compiler_get_type_handle(
                    compiler, Spvc.spvc_type_get_member_type(type, i));
                perElement += typeLocationCount(compiler, memberType);
            }
            perElement = Math.max(1, perElement);
        } else {
            perElement = matrixLocationCount(
                Spvc.spvc_type_get_columns(type), Spvc.spvc_type_get_vector_size(type));
        }

        if (Spvc.spvc_type_get_bit_width(type) == 64) {
            perElement *= 2;
        }
        return elements * perElement;
    }

    /**
     * Interface locations taken by one (non-array) value. SPIRV-Cross emits a
     * matrix as {@code float{columns}x{vecsize}} (HLSL rows x columns) and fxc
     * assigns one semantic to every HLSL column. A {@code float2x3} therefore
     * consumes three locations, not two. Vectors and scalars have one column
     * and take a single semantic regardless of their component count.
     */
    static int matrixLocationCount(int columns, int vectorSize) {
        return columns > 1 ? Math.max(1, vectorSize) : 1;
    }

    private static int getDecorationOffset(
        long compiler, SpvcReflectedResource resource, int decoration, IntBuffer returnBuffer)
        throws Dx11ShaderCompileException {
        if (!Spvc.spvc_compiler_get_binary_offset_for_decoration(
            compiler, resource.id(), decoration, returnBuffer)) {
            throw new Dx11ShaderCompileException(
                "Couldn't find byte offset for decoration " + decoration + " of " + resource.nameString());
        }
        return returnBuffer.get(0);
    }

    /** Names of a uniform block's members, in declaration order. */
    private static String[] blockMemberNames(long compiler, SpvcReflectedResource resource) {
        long type = Spvc.spvc_compiler_get_type_handle(compiler, resource.base_type_id());
        int count = Spvc.spvc_type_get_num_member_types(type);
        String[] names = new String[count];
        for (int i = 0; i < count; ++i) {
            names[i] = Spvc.spvc_compiler_get_member_name(compiler, resource.base_type_id(), i);
        }
        return names;
    }

    /** std140 byte offsets of a uniform block's members, in declaration order. */
    private static int[] blockMemberOffsets(long compiler, SpvcReflectedResource resource) {
        long type = Spvc.spvc_compiler_get_type_handle(compiler, resource.base_type_id());
        int count = Spvc.spvc_type_get_num_member_types(type);
        int[] offsets = new int[count];
        try (MemoryStack stack = MemoryStack.stackPush()) {
            IntBuffer scratch = stack.callocInt(1);
            for (int i = 0; i < count; ++i) {
                // returns SPVC_SUCCESS (0) and writes the offset into scratch
                int result = Spvc.spvc_compiler_type_struct_member_offset(compiler, type, i, scratch);
                offsets[i] = result == 0 ? scratch.get(0) : -1;
            }
        }
        return offsets;
    }

    /** Declared byte size of a uniform block struct. */
    private static int blockDataSize(long compiler, long structType) {
        try (MemoryStack stack = MemoryStack.stackPush()) {
            PointerBuffer out = stack.callocPointer(1);
            int result = Spvc.spvc_compiler_get_declared_struct_size(compiler, structType, out);
            if (result != 0) {
                return 0;
            }
            long size = out.get(0);
            return size > Integer.MAX_VALUE ? Integer.MAX_VALUE : (int) size;
        }
    }

    private static int blockMemberSize(long compiler, long structType, int index) {
        try (MemoryStack stack = MemoryStack.stackPush()) {
            PointerBuffer out = stack.callocPointer(1);
            int result = Spvc.spvc_compiler_get_declared_struct_member_size(
                compiler, structType, index, out);
            if (result != 0) {
                return 0;
            }
            long size = out.get(0);
            return size > Integer.MAX_VALUE ? Integer.MAX_VALUE : (int) size;
        }
    }

    private static int blockMemberArrayStride(long compiler, long structType, int index) {
        try (MemoryStack stack = MemoryStack.stackPush()) {
            IntBuffer out = stack.callocInt(1);
            int result = Spvc.spvc_compiler_type_struct_member_array_stride(
                compiler, structType, index, out);
            return result == 0 ? out.get(0) : 0;
        }
    }

    private static int blockMemberMatrixStride(long compiler, long structType, int index) {
        try (MemoryStack stack = MemoryStack.stackPush()) {
            IntBuffer out = stack.callocInt(1);
            int result = Spvc.spvc_compiler_type_struct_member_matrix_stride(
                compiler, structType, index, out);
            return result == 0 ? out.get(0) : 0;
        }
    }

    private static void collectBlockMembers(
        long compiler, long structType, int structId, String prefix, int baseOffset,
        List<SpvBlockMember> out) {
        int count = Spvc.spvc_type_get_num_member_types(structType);
        for (int i = 0; i < count; ++i) {
            int memberOffset = baseOffset;
            try (MemoryStack stack = MemoryStack.stackPush()) {
                IntBuffer offset = stack.callocInt(1);
                if (Spvc.spvc_compiler_type_struct_member_offset(
                    compiler, structType, i, offset) == 0) {
                    memberOffset = baseOffset + offset.get(0);
                }
            }
            String name = Spvc.spvc_compiler_get_member_name(compiler, structId, i);
            int memberTypeId = Spvc.spvc_type_get_member_type(structType, i);
            long memberType = Spvc.spvc_compiler_get_type_handle(compiler, memberTypeId);
            int base = Spvc.spvc_type_get_basetype(memberType);
            int arrayDims = Spvc.spvc_type_get_num_array_dimensions(memberType);
            int arraySize = 1;
            for (int d = 0; d < arrayDims; ++d) {
                int dim = Spvc.spvc_type_get_array_dimension(memberType, d);
                if (dim > 0 && arraySize <= Integer.MAX_VALUE / dim) {
                    arraySize *= dim;
                }
            }
            if (base == Spvc.SPVC_BASETYPE_STRUCT) {
                String childPrefix = prefix + name + (arraySize > 1 ? "[0]." : ".");
                collectBlockMembers(
                    compiler, memberType, memberTypeId, childPrefix, memberOffset, out);
                continue;
            }
            if ((base == Spvc.SPVC_BASETYPE_SAMPLER || base == Spvc.SPVC_BASETYPE_SAMPLED_IMAGE
                || base == Spvc.SPVC_BASETYPE_IMAGE) && arrayDims > 0) {
                // Arrays of opaque types cannot live in std140 blocks, but
                // skip them safely if SPIRV-Cross ever reports one.
                continue;
            }
            int vectorSize = Spvc.spvc_type_get_vector_size(memberType);
            int columns = Spvc.spvc_type_get_columns(memberType);
            int glType = glTypeFor(spvcBase(base), vectorSize, columns);
            if (glType == 0) {
                continue;
            }
            int arrayStride = arrayDims > 0
                ? blockMemberArrayStride(compiler, structType, i) : 0;
            int matrixStride = columns > 1
                ? blockMemberMatrixStride(compiler, structType, i) : 0;
            boolean rowMajor = columns > 1
                && Spvc.spvc_compiler_get_member_decoration(compiler, structId, i, 4) != 0;
            String memberName = prefix + name + (arraySize > 1 ? "[0]" : "");
            out.add(new SpvBlockMember(
                memberName, memberOffset, blockMemberSize(compiler, structType, i),
                glType, arraySize, arrayStride, matrixStride, rowMajor));
        }
    }

    private static int spvcBase(int base) {
        return base;
    }

    private static int glTypeFor(int base, int vectorSize, int columns) {
        int vec = Math.max(1, Math.min(4, vectorSize));
        if (columns > 1) {
            return matrixGlType(base, columns, vec);
        }
        return switch (base) {
            case Spvc.SPVC_BASETYPE_BOOLEAN -> switch (vec) {
                case 1 -> 0x8B56;                              // GL_BOOL
                case 2 -> 0x8B57;                              // GL_BOOL_VEC2
                case 3 -> 0x8B58;                              // GL_BOOL_VEC3
                default -> 0x8B59;                             // GL_BOOL_VEC4
            };
            case Spvc.SPVC_BASETYPE_INT32 -> switch (vec) {
                case 1 -> 0x1404;                              // GL_INT
                case 2 -> 0x8B53;                              // GL_INT_VEC2
                case 3 -> 0x8B54;                              // GL_INT_VEC3
                default -> 0x8B55;                             // GL_INT_VEC4
            };
            case Spvc.SPVC_BASETYPE_UINT32 -> switch (vec) {
                case 1 -> 0x1405;                              // GL_UNSIGNED_INT
                case 2 -> 0x8DC6;                              // GL_UNSIGNED_INT_VEC2
                case 3 -> 0x8DC7;                              // GL_UNSIGNED_INT_VEC3
                default -> 0x8DC8;                             // GL_UNSIGNED_INT_VEC4
            };
            case Spvc.SPVC_BASETYPE_FP32 -> switch (vec) {
                case 1 -> 0x1406;                              // GL_FLOAT
                case 2 -> 0x8B50;                              // GL_FLOAT_VEC2
                case 3 -> 0x8B51;                              // GL_FLOAT_VEC3
                default -> 0x8B52;                             // GL_FLOAT_VEC4
            };
            case Spvc.SPVC_BASETYPE_FP64 -> switch (vec) {
                case 1 -> 0x140A;                              // GL_DOUBLE
                case 2 -> 0x8FFC;                              // GL_DOUBLE_VEC2
                case 3 -> 0x8FFD;                              // GL_DOUBLE_VEC3
                default -> 0x8FFE;                             // GL_DOUBLE_VEC4
            };
            case Spvc.SPVC_BASETYPE_FP16 -> switch (vec) {
                case 1 -> 0x140B;                              // GL_HALF_FLOAT
                case 2 -> 0x8D62;                              // GL_HALF_FLOAT? fallback
                case 3 -> 0x8D63;
                default -> 0x8D64;
            };
            default -> 0;
        };
    }

    private static int matrixGlType(int base, int columns, int rows) {
        boolean f64 = base == Spvc.SPVC_BASETYPE_FP64;
        if (columns == rows) {
            if (columns == 2) {
                return f64 ? 0x8F46 : 0x8B5A;                  // MAT2
            }
            if (columns == 3) {
                return f64 ? 0x8F47 : 0x8B5B;                  // MAT3
            }
            if (columns == 4) {
                return f64 ? 0x8F48 : 0x8B5C;                  // MAT4
            }
            return 0;
        }
        if (!f64) {
            if (columns == 2 && rows == 3) {
                return 0x8B65;                                 // GL_FLOAT_MAT2x3
            }
            if (columns == 2 && rows == 4) {
                return 0x8B66;
            }
            if (columns == 3 && rows == 2) {
                return 0x8B67;
            }
            if (columns == 3 && rows == 4) {
                return 0x8B68;
            }
            if (columns == 4 && rows == 2) {
                return 0x8B69;
            }
            if (columns == 4 && rows == 3) {
                return 0x8B6A;
            }
        } else {
            if (columns == 2 && rows == 3) {
                return 0x8F49;                                 // GL_DOUBLE_MAT2x3
            }
            if (columns == 2 && rows == 4) {
                return 0x8F4A;
            }
            if (columns == 3 && rows == 2) {
                return 0x8F4B;
            }
            if (columns == 3 && rows == 4) {
                return 0x8F4C;
            }
            if (columns == 4 && rows == 2) {
                return 0x8F4D;
            }
            if (columns == 4 && rows == 3) {
                return 0x8F4E;
            }
        }
        return 0;
    }

    /** Best-effort GL sampler enum from the reflected image type. */
    private static int samplerGlType(long compiler, long typeHandle, int dimension) {
        boolean depth = Spvc.spvc_type_get_image_is_depth(typeHandle);
        boolean arrayed = Spvc.spvc_type_get_image_arrayed(typeHandle);
        boolean multisampled = Spvc.spvc_type_get_image_multisampled(typeHandle);
        // Integer samplers have their own GL enum family; report it so mods
        // that inspect GL_ACTIVE_UNIFORM types see usamplerBuffer/isampler2D
        // instead of the floating-point sampler enum.
        int integerClass = depth ? 0 : integerSamplerClass(compiler, typeHandle);
        if (dimension == 5) {
            return switch (integerClass) {
                case 1 -> 0x8DD0;                              // GL_INT_SAMPLER_BUFFER
                case 2 -> 0x8DD8;                              // GL_UNSIGNED_INT_SAMPLER_BUFFER
                default -> 0x8DC2;                             // GL_SAMPLER_BUFFER
            };
        }
        if (dimension == 3) {
            if (arrayed) {
                if (depth) {
                    return 0x900D;                             // CUBE_MAP_ARRAY_SHADOW
                }
                return integerClass == 1 ? 0x900F
                    : integerClass == 2 ? 0x9010 : 0x900C;     // CUBE_MAP_ARRAY int/uint/float
            }
            if (depth) {
                return 0x8DC5;                                 // CUBE_SHADOW
            }
            return integerClass == 1 ? 0x8DCC
                : integerClass == 2 ? 0x8DD4 : 0x8B60;         // CUBE int/uint/float
        }
        if (dimension == 2) {
            if (integerClass == 1) {
                return 0x8DCB;                                 // 3D int
            }
            if (integerClass == 2) {
                return 0x8DD3;                                 // 3D uint
            }
            return 0x8B5F;                                     // GL_SAMPLER_3D
        }
        if (dimension == 0) {
            if (arrayed) {
                if (depth) {
                    return 0x8DC3;                             // 1D_ARRAY_SHADOW
                }
                return integerClass == 1 ? 0x8DCE
                    : integerClass == 2 ? 0x8DD6 : 0x8DC0;     // 1D_ARRAY int/uint/float
            }
            if (depth) {
                return 0x8B61;                                 // 1D_SHADOW
            }
            return integerClass == 1 ? 0x8DC9
                : integerClass == 2 ? 0x8DD1 : 0x8B5D;         // 1D int/uint/float
        }
        if (multisampled) {
            if (arrayed) {
                return integerClass == 1 ? 0x910D
                    : integerClass == 2 ? 0x910E : 0x910B;     // 2D_MULTISAMPLE_ARRAY
            }
            return integerClass == 1 ? 0x9109
                : integerClass == 2 ? 0x910A : 0x9108;         // 2D_MULTISAMPLE
        }
        if (arrayed) {
            if (depth) {
                return 0x8DC4;                                 // 2D_ARRAY_SHADOW
            }
            return integerClass == 1 ? 0x8DCF
                : integerClass == 2 ? 0x8DD7 : 0x8DC1;         // 2D_ARRAY int/uint/float
        }
        if (depth) {
            return 0x8B62;                                     // 2D_SHADOW
        }
        return integerClass == 1 ? 0x8DCA
            : integerClass == 2 ? 0x8DD2 : 0x8B5E;             // 2D int/uint/float
    }

    /** 0 for floating-point, 1 for signed integer, 2 for unsigned integer. */
    private static int integerSamplerClass(long compiler, long typeHandle) {
        int sampledTypeId = Spvc.spvc_type_get_image_sampled_type(typeHandle);
        if (compiler == 0 || sampledTypeId == 0) {
            return 0;
        }
        long sampledType = Spvc.spvc_compiler_get_type_handle(compiler, sampledTypeId);
        if (sampledType == 0) {
            return 0;
        }
        int baseType = Spvc.spvc_type_get_basetype(sampledType);
        if (baseType == Spvc.SPVC_BASETYPE_INT32) {
            return 1;
        }
        if (baseType == Spvc.SPVC_BASETYPE_UINT32) {
            return 2;
        }
        return 0;
    }

    private static int imageGlType(int dimension) {
        return switch (dimension) {
            case 0 -> 0x9053;                                  // GL_IMAGE_1D
            case 2 -> 0x9055;                                  // GL_IMAGE_3D
            case 3 -> 0x9056;                                  // GL_IMAGE_CUBE
            case 5 -> 0x9058;                                  // GL_IMAGE_BUFFER
            default -> 0x9050;                                 // GL_IMAGE_2D
        };
    }

    /**
     * HLSL keywords that are legal GLSL identifiers.  SPIRV-Cross copies
     * {@code OpName} strings into the generated HLSL, so a shader pack that
     * declares a local such as {@code bool new} produces code fxc rejects.
     * Renaming only function-local SPIR-V names keeps uniform blocks, stage
     * interfaces and reflected resource names untouched.
     */
    private static final Set<String> HLSL_RESERVED = Set.of(
        // HLSL language and state-object keywords
        "asm", "asm_fragment", "blendstate", "bool", "break", "Buffer",
        "ByteAddressBuffer", "case", "cbuffer", "centroid", "class",
        "column_major", "compile", "compile_fragment", "CompileShader", "const",
        "continue", "compute", "ConservativeRasterization",
        "ConsumeStructuredBuffer", "default", "DepthStencilState",
        "DepthStencilView", "discard", "do", "double", "DomainShader", "dword",
        "else", "export", "extern", "false", "float", "for", "fxgroup",
        "GeometryShader", "groupshared", "half", "HullShader", "if", "in",
        "inline", "inout", "InputPatch", "int", "interface", "line", "lineadj",
        "linear", "LineStream", "matrix", "min16float", "min10float",
        "min16int", "min12int", "min16uint", "namespace", "nointerpolation",
        "noperspective", "NULL", "out", "OutputPatch", "packoffset", "pass",
        "pixelfragment", "PixelShader", "point", "PointStream", "precise",
        "RasterizerState", "RenderTargetView", "return", "register",
        "row_major", "RWBuffer", "RWByteAddressBuffer", "RWStructuredBuffer",
        "RWTexture1D", "RWTexture1DArray", "RWTexture2D", "RWTexture2DArray",
        "RWTexture3D", "sample", "sampler", "SamplerState",
        "SamplerComparisonState", "shared", "short", "sizeof", "snorm",
        "stateblock", "stateblock_state", "static", "string", "struct",
        "switch", "StructuredBuffer", "tbuffer", "technique", "technique10",
        "technique11", "texture", "Texture1D", "Texture1DArray", "Texture2D",
        "Texture2DArray", "Texture2DMS", "Texture2DMSArray", "Texture3D",
        "TextureCube", "TextureCubeArray", "true", "typedef", "triangle",
        "triangleadj", "TriangleStream", "uint", "uniform", "unorm",
        "unsigned", "vector", "vertexfragment", "VertexShader", "void",
        "volatile", "while",
        // C++ keywords HLSL reserves as well
        "alignas", "alignof", "and", "and_eq", "auto", "bitand", "bitor",
        "catch", "char", "char16_t", "char32_t", "compl", "constexpr",
        "const_cast", "decltype", "delete", "dynamic_cast", "enum", "explicit",
        "friend", "goto", "long", "mutable", "new", "noexcept", "not",
        "not_eq", "nullptr", "operator", "or", "or_eq", "private", "protected",
        "public", "reinterpret_cast", "signed", "static_assert", "static_cast",
        "template", "this", "thread_local", "throw", "try", "typeid",
        "typename", "union", "using", "virtual", "wchar_t", "xor", "xor_eq");

    /**
     * Rewrites reserved {@code OpName} strings for functions, function
     * parameters, local variables and struct types in place.  The instruction
     * word count is unchanged, so every previously computed SPIR-V byte
     * offset remains valid.
     */
    static void sanitizeHlslReservedNames(ByteBuffer spirv) {
        IntBuffer words = spirv.duplicate().order(spirv.order()).asIntBuffer();
        int wordCount = words.limit();
        Set<Integer> renameTargets = new HashSet<>();
        Set<Integer> blockTypes = new HashSet<>();
        Set<String> existingNames = new HashSet<>();
        for (int index = 5; index < wordCount; ) {
            int instruction = words.get(index);
            int size = instruction >>> 16;
            int opcode = instruction & 0xFFFF;
            if (size <= 0 || index + size > wordCount) {
                break;
            }
            switch (opcode) {
                case 5 -> // OpName
                    existingNames.add(readSpirvName(spirv, index, size));
                case 30 -> // OpTypeStruct
                    renameTargets.add(words.get(index + 1));
                case 54, 55 -> // OpFunction, OpFunctionParameter
                    renameTargets.add(words.get(index + 2));
                case 59 -> { // OpVariable: only Function storage (7) is local
                    if (size >= 4 && words.get(index + 3) == 7) {
                        renameTargets.add(words.get(index + 2));
                    }
                }
                case 71 -> { // OpDecorate: Block (2) / BufferBlock (3)
                    if (size >= 3
                        && (words.get(index + 2) == 2 || words.get(index + 2) == 3)) {
                        blockTypes.add(words.get(index + 1));
                    }
                }
                default -> {
                }
            }
            index += size;
        }
        // A uniform block's type name is also the block name the GL side
        // queries (glGetUniformBlockIndex). Renaming it would compile but stop
        // uniform uploads, so leave block types alone.
        renameTargets.removeAll(blockTypes);
        for (int index = 5; index < wordCount; ) {
            int instruction = words.get(index);
            int size = instruction >>> 16;
            int opcode = instruction & 0xFFFF;
            if (size <= 0 || index + size > wordCount) {
                break;
            }
            if (opcode == 5 && renameTargets.contains(words.get(index + 1))) {
                sanitizeName(spirv, index, size, 2, existingNames);
            } else if (opcode == 6 && size >= 3 && !blockTypes.contains(words.get(index + 1))) {
                // Struct members become HLSL field names.  Block members are
                // left alone because GL queries them as "block.member".
                sanitizeName(spirv, index, size, 3, existingNames);
            }
            index += size;
        }
    }

    /**
     * Renames one reserved OpName/OpMemberName string if it is reserved.
     * {@code nameStart} is the word index of the string: 2 for OpName, 3 for
     * OpMemberName (which stores the type id and member index first).
     */
    private static void sanitizeName(
        ByteBuffer spirv, int instruction, int size, int nameStart,
        Set<String> existingNames) {
        String name = readSpirvName(spirv, instruction, size, nameStart);
        if (!HLSL_RESERVED.contains(name)) {
            return;
        }
        int maxBytes = (size - nameStart) * 4;
        String replacement = replacementName(name, maxBytes, existingNames);
        writeSpirvName(spirv, instruction, size, nameStart, replacement);
        existingNames.add(replacement);
    }

    static String readSpirvName(ByteBuffer spirv, int instruction, int size) {
        return readSpirvName(spirv, instruction, size, 2);
    }

    static String readSpirvName(ByteBuffer spirv, int instruction, int size, int nameStart) {
        int base = (instruction + nameStart) * 4;
        int maxBytes = (size - nameStart) * 4;
        int length = 0;
        while (length < maxBytes && spirv.get(base + length) != 0) {
            ++length;
        }
        byte[] bytes = new byte[length];
        for (int i = 0; i < length; ++i) {
            bytes[i] = spirv.get(base + i);
        }
        return new String(bytes, StandardCharsets.UTF_8);
    }

    private static void writeSpirvName(
        ByteBuffer spirv, int instruction, int size, int nameStart, String replacement) {
        int base = (instruction + nameStart) * 4;
        int maxBytes = (size - nameStart) * 4;
        byte[] bytes = replacement.getBytes(StandardCharsets.UTF_8);
        for (int i = 0; i < maxBytes; ++i) {
            spirv.put(base + i, i < bytes.length ? bytes[i] : (byte) 0);
        }
    }

    /**
     * Finds an unused name that fits in the original OpName's word.  Appending
     * an underscore is preferred; when the word is exactly full (for example
     * {@code new}) the tail is replaced with a base-36 counter instead.
     */
    private static String replacementName(
        String name, int maxBytes, Set<String> existingNames) {
        int maxLength = maxBytes - 1;
        String appended = name + "_";
        if (appended.length() <= maxLength && !existingNames.contains(appended)) {
            return appended;
        }
        for (int counter = 0; counter < 4096; ++counter) {
            String suffix = Integer.toString(counter, 36);
            if (suffix.length() > name.length()) {
                break;
            }
            String candidate = name.substring(0, name.length() - suffix.length()) + suffix;
            if (!existingNames.contains(candidate) && !HLSL_RESERVED.contains(candidate)) {
                return candidate;
            }
        }
        // Every HLSL keyword is at least two characters, so at least one
        // single-character mutation always exists for a name that fits.
        for (char suffix = 'a'; suffix <= 'z'; ++suffix) {
            String candidate = suffix + name.substring(1);
            if (!existingNames.contains(candidate) && !HLSL_RESERVED.contains(candidate)) {
                return candidate;
            }
        }
        throw new IllegalStateException("Could not rename reserved HLSL identifier " + name);
    }

    /**
     * Finds the result IDs that are actually referenced by the shader body.
     * Stage interface variables are pointers, so their reads appear as
     * {@code OpLoad}/{@code OpAccessChain} operands.  Decorations, names and
     * the entry-point interface list are not uses.
     */
    private static Set<Integer> collectUsedIds(ByteBuffer spirv) {
        // ByteBuffer.duplicate() resets the byte order to BIG_ENDIAN, so it
        // must be restored explicitly; SPIR-V words are little-endian.
        IntBuffer words = spirv.duplicate().order(spirv.order()).asIntBuffer();
        Set<Integer> used = new HashSet<>();
        int index = 5;  // SPIR-V header
        while (index < words.limit()) {
            int instruction = words.get(index);
            int size = instruction >>> 16;
            int opcode = instruction & 0xFFFF;
            if (size <= 0 || index + size > words.limit()) {
                break;
            }
            switch (opcode) {
                case 60, 61, 65, 68, 70, 83 -> // OpImageTexelPointer, OpLoad,
                    // OpAccessChain, OpArrayLength, OpInBoundsAccessChain,
                    // OpCopyObject: the pointer/base is operand 3.
                    used.add(words.get(index + 3));
                case 62, 63, 64 -> { // OpStore, OpCopyMemory, OpCopyMemorySized
                    used.add(words.get(index + 1));
                    used.add(words.get(index + 2));
                }
                case 57 -> { // OpFunctionCall: arguments start at operand 4
                    for (int i = 4; i < size; ++i) {
                        used.add(words.get(index + i));
                    }
                }
                case 245 -> { // OpPhi: (value, parent) pairs start at operand 3
                    for (int i = 3; i + 1 < size; i += 2) {
                        used.add(words.get(index + i));
                    }
                }
                default -> {
                }
            }
            index += size;
        }
        return used;
    }

    private static void throwIfError(int result, String message) throws Dx11ShaderCompileException {
        if (result != 0) {
            String errorName = switch (result) {
                case -1 -> "SPVC_ERROR_INVALID_SPIRV";
                case -2 -> "SPVC_ERROR_UNSUPPORTED_SPIRV";
                case -3 -> "SPVC_ERROR_OUT_OF_MEMORY";
                case -4 -> "SPVC_ERROR_INVALID_ARGUMENT";
                default -> Integer.toString(result);
            };
            throw new Dx11ShaderCompileException(message + " (" + errorName + ")");
        }
    }
}
