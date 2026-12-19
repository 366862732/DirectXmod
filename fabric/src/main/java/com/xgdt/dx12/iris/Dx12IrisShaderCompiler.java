package com.xgdt.dx12.iris;

import com.mojang.renderpearl.util.ShaderCompileException;
import java.nio.ByteBuffer;
import java.nio.IntBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import net.irisshaders.iris.pipeline.transform.PatchShaderType;
import net.irisshaders.iris.pipeline.transform.PatchedShader;
import net.irisshaders.iris.pipeline.transform.ShaderResourceLayout;
import org.lwjgl.PointerBuffer;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.util.shaderc.Shaderc;
import org.lwjgl.util.spvc.Spvc;
import org.lwjgl.util.spvc.SpvcHlslVertexAttributeRemap;
import org.lwjgl.util.spvc.SpvcReflectedResource;

/**
 * Translates Iris-patched Vulkan-layout GLSL into HLSL SM5.1 with a flat
 * D3D12-friendly register layout matching {@link com.xgdt.dx12.dx12.Dx12BindGroupEntry}
 * / native pipeline descriptors:
 *
 * <ul>
 *   <li>b0: iris_Draw push constants (copied into a constant buffer per draw)</li>
 *   <li>b1..: uniform buffers (iris_Uniforms, iris_FrameUniforms, vanilla UBOs)</li>
 *   <li>t0..: sampled textures; matching dynamic sampler registers s0..</li>
 *   <li>tN..: texel buffers / readonly ByteAddressBuffer SSRVs</li>
 *   <li>u0..: storage images / writable ByteAddressBuffer SSBOs</li>
 * </ul>
 */
final class Dx12IrisShaderCompiler implements AutoCloseable {
    enum SlotKind {
        PUSH_CONSTANTS,
        UNIFORM_BUFFER,
        SAMPLER,
        IMAGE,
        STORAGE_BUFFER
    }

    /**
     * One descriptor slot in native binding order. {@code nativeType} matches
     * the byte value consumed by the native pipeline descriptor.
     */
    record Slot(SlotKind kind, String name, String type, int reg, int nativeType,
                boolean texelBuffer, boolean writes) {
    }

    record Plan(List<Slot> slots, Map<String, Slot> byName, int srvCount, int uavCount) {
        Slot slot(String name) {
            return byName.get(name);
        }
    }

    record CompiledGraphics(String vertexHlsl, String fragmentHlsl, Plan plan) {
    }

    record CompiledCompute(String computeHlsl, Plan plan, int localX, int localY, int localZ) {
    }

    private record ResourceRef(int type, String name, int id, int bindingOffset,
                               int locationOffset, int location) {
    }

    private final long shaderCompiler;
    private final long shaderOptions;
    private static final int SPVC_RESOURCE_UNIFORM_BUFFER = 1;
    private static final int SPVC_RESOURCE_STORAGE_BUFFER = 2;
    private static final int SPVC_RESOURCE_STAGE_INPUT = 3;
    private static final int SPVC_RESOURCE_STAGE_OUTPUT = 4;
    private static final int SPVC_RESOURCE_STORAGE_IMAGE = 6;
    private static final int SPVC_RESOURCE_SAMPLED_IMAGE = 7;
    private static final int SPVC_RESOURCE_PUSH_CONSTANT = 9;

    Dx12IrisShaderCompiler() {
        this.shaderCompiler = Shaderc.shaderc_compiler_initialize();
        this.shaderOptions = Shaderc.shaderc_compile_options_initialize();
        Shaderc.shaderc_compile_options_set_target_env(this.shaderOptions, 0, 0x402000);
        Shaderc.shaderc_compile_options_set_auto_map_locations(this.shaderOptions, true);
        Shaderc.shaderc_compile_options_set_optimization_level(this.shaderOptions, 0);
    }

    // -----------------------------------------------------------------------
    // Plans
    // -----------------------------------------------------------------------

    static Plan buildPlan(PatchedShader patched) {
        ShaderResourceLayout layout = patched.layout();
        int texCount = 0;
        for (ShaderResourceLayout.Descriptor d : layout.descriptors()) {
            if (d.kind() == ShaderResourceLayout.Kind.SAMPLER && !d.type().endsWith("BUFFER")) {
                texCount++;
            }
        }
        int texIdx = 0;
        int srvIdx = texCount;
        int uavIdx = 0;
        int cbvIdx = 1; // b0 reserved for iris_Draw
        List<Slot> slots = new ArrayList<>();
        Map<String, Slot> byName = new LinkedHashMap<>();
        Slot push = new Slot(SlotKind.PUSH_CONSTANTS, "iris_Draw", "push", 0, 0, false, true);
        slots.add(push);
        for (ShaderResourceLayout.Descriptor d : layout.descriptors()) {
            if (d.count() > 1) {
                throw new UnsupportedOperationException(
                    "Iris DX12 backend: descriptor arrays are not yet supported: " + d.name()
                        + " (" + d.kind() + " x" + d.count() + ")");
            }
            Slot slot;
            switch (d.kind()) {
                case UNIFORM_BUFFER -> slot = new Slot(SlotKind.UNIFORM_BUFFER, d.name(),
                    d.type(), cbvIdx++, 0, false, true);
                case SAMPLER -> {
                    if (d.type().endsWith("BUFFER")) {
                        slot = new Slot(SlotKind.SAMPLER, d.name(), d.type(), srvIdx++, 2,
                            true, false);
                    } else {
                        slot = new Slot(SlotKind.SAMPLER, d.name(), d.type(), texIdx++, 8,
                            false, false);
                    }
                }
                case IMAGE -> slot = new Slot(SlotKind.IMAGE, d.name(), d.type(), uavIdx++,
                    11, false, true);
                case STORAGE_BUFFER -> {
                    if (d.access().writes()) {
                        slot = new Slot(SlotKind.STORAGE_BUFFER, d.name(), d.type(),
                            uavIdx++, 9, false, true);
                    } else {
                        slot = new Slot(SlotKind.STORAGE_BUFFER, d.name(), d.type(),
                            srvIdx++, 10, false, false);
                    }
                }
                default -> throw new IllegalArgumentException("unsupported descriptor kind " + d.kind());
            }
            slots.add(slot);
            byName.put(d.name(), slot);
        }
        return new Plan(List.copyOf(slots), Map.copyOf(byName), texCount + (srvIdx - texCount),
            uavIdx);
    }

    // -----------------------------------------------------------------------
    // Compilation
    // -----------------------------------------------------------------------

    CompiledGraphics compileGraphics(String name, PatchedShader patched) throws ShaderCompileException {
        Plan plan = buildPlan(patched);
        Map<PatchShaderType, String> sources = patched.sources();
        String vsSource = sources.get(PatchShaderType.VERTEX);
        String fsSource = sources.get(PatchShaderType.FRAGMENT);
        if (vsSource == null) {
            throw new ShaderCompileException("Iris shader " + name + " has no vertex stage");
        }
        String vs = compileStage(name, "vertex", vsSource, Shaderc.shaderc_vertex_shader,
            plan, true);
        boolean mainTarget = isMainTargetProgram(name);
        if (!mainTarget) {
            // Shader packs are authored against OpenGL's bottom-left framebuffer
            // convention. Render every shader-pack pass into D3D12 render targets
            // bottom-up (memory row 0 = GL bottom) by negating clip-space Y. That
            // keeps gl_FragCoord, gl_Position, projection matrices, texelFetch and
            // texture sampling consistent with OpenGL/Iris without per-shader
            // coordinate fixes. Only the final pass writes upright to Minecraft's
            // main target and is left unflipped.
            vs = flipClipSpaceY(vs);
        }
        String fs;
        if (fsSource != null) {
            fs = compileStage(name, "fragment", fsSource, Shaderc.shaderc_fragment_shader,
                plan, false);
        } else {
            fs = "float4 main() : SV_Target0 { return float4(0.0, 0.0, 0.0, 1.0); }\n";
        }
        if (mainTarget) {
            fs = rewriteMainTargetFragCoordY(fs);
        }
        return new CompiledGraphics(vs, fs, plan);
    }

    CompiledCompute compileCompute(String name, PatchedShader patched) throws ShaderCompileException {
        Plan plan = buildPlan(patched);
        String source = patched.sources().get(PatchShaderType.COMPUTE);
        if (source == null) {
            throw new ShaderCompileException("Iris compute shader " + name + " has no compute stage");
        }
        int[] local = new int[] { 1, 1, 1 };
        String hlsl = compileStage(name, "compute", source, Shaderc.shaderc_compute_shader,
            plan, false, local);
        return new CompiledCompute(hlsl, plan, local[0], local[1], local[2]);
    }

    private String compileStage(String name, String stageLabel, String source, int shaderKind,
                                Plan plan, boolean vertex) throws ShaderCompileException {
        return compileStage(name, stageLabel, source, shaderKind, plan, vertex, null);
    }

    private String compileStage(String name, String stageLabel, String source, int shaderKind,
                                Plan plan, boolean vertex, int[] localSizeOut)
        throws ShaderCompileException {
        source = rewriteIntegerSamplerReads(source);
        ByteBuffer spirv = compileSpirv(name + "_" + stageLabel, source, shaderKind);
        try {
            if (vertex) {
                unpackVaryingLocations(spirv, true);
            } else if ("fragment".equals(stageLabel)) {
                unpackVaryingLocations(spirv, false);
            }
            if (localSizeOut != null) {
                parseLocalSize(spirv, localSizeOut);
            }
            IntBuffer words = spirv.asIntBuffer();
            List<ResourceRef> resources = reflectResources(spirv);
            for (ResourceRef ref : resources) {
                switch (ref.type()) {
                    case SPVC_RESOURCE_UNIFORM_BUFFER -> {
                        Slot slot = plan.slot(ref.name());
                        if (slot == null || slot.kind() != SlotKind.UNIFORM_BUFFER) {
                            throw new ShaderCompileException("Iris shader " + name
                                + " stage " + stageLabel + ": unknown uniform buffer '"
                                + ref.name() + "'");
                        }
                        words.put(ref.bindingOffset(), slot.reg());
                    }
                    case SPVC_RESOURCE_SAMPLED_IMAGE -> {
                        Slot slot = plan.slot(ref.name());
                        if (slot == null || slot.kind() != SlotKind.SAMPLER) {
                            throw new ShaderCompileException("Iris shader " + name
                                + " stage " + stageLabel + ": unknown sampler '"
                                + ref.name() + "'");
                        }
                        words.put(ref.bindingOffset(), slot.reg());
                    }
                    case SPVC_RESOURCE_STORAGE_IMAGE -> {
                        Slot slot = plan.slot(ref.name());
                        if (slot == null || slot.kind() != SlotKind.IMAGE) {
                            throw new ShaderCompileException("Iris shader " + name
                                + " stage " + stageLabel + ": unknown image '"
                                + ref.name() + "'");
                        }
                        words.put(ref.bindingOffset(), slot.reg());
                    }
                    case SPVC_RESOURCE_STORAGE_BUFFER -> {
                        Slot slot = plan.slot(ref.name());
                        if (slot == null || slot.kind() != SlotKind.STORAGE_BUFFER) {
                            throw new ShaderCompileException("Iris shader " + name
                                + " stage " + stageLabel + ": unknown storage buffer '"
                                + ref.name() + "'");
                        }
                        words.put(ref.bindingOffset(), slot.reg());
                    }
                    default -> {
                        // push constants / stage IO have no binding remap
                    }
                }
            }
            String hlsl = generateHlsl(spirv, name, stageLabel, vertex, resources);
            if (System.getenv("DX12_DUMP_IRIS_HLSL") != null) {
                try {
                    Path dir = Path.of(System.getProperty("user.dir"), "logs", "iris-hlsl");
                    Files.createDirectories(dir);
                    Files.writeString(dir.resolve(name + "_" + stageLabel + ".hlsl"), hlsl);
                } catch (Exception ignored) {
                    // Debug-only dump; never fail shader compilation because of it.
                }
            }
            return hlsl;
        } finally {
            MemoryUtil.memFree(spirv);
        }
    }

    /**
     * Iris' Vulkan layout packs several varyings into one location using the
     * Component decoration (e.g. two vec2 values at location 1, components 0
     * and 2). HLSL semantics are per-register and cannot express component
     * packing, so SPIRV-Cross emits duplicate semantics. Give every varying a
     * unique location, consistently across stages by sorted variable name, and
     * nop out Component decorations before generating HLSL.
     */
    private static void unpackVaryingLocations(ByteBuffer spirv, boolean vertexOutputs) {
        IntBuffer w = spirv.asIntBuffer();
        int limit = w.limit();
        int targetStorage = vertexOutputs ? 3 : 1; // SPIR-V Output=3, Input=1
        Map<Integer, String> names = new HashMap<>();
        Map<Integer, Integer> storage = new HashMap<>();
        Map<Integer, Integer> variableType = new HashMap<>();
        Map<Integer, List<Integer>> locationLiterals = new HashMap<>();
        Map<Integer, List<Integer>> componentInstructions = new HashMap<>();
        Set<Integer> builtins = new HashSet<>();
        Map<Integer, Integer> pointerPointee = new HashMap<>();
        Map<Integer, Integer> matrixColumns = new HashMap<>();
        Map<Integer, Integer> matrixColumnType = new HashMap<>();
        Map<Integer, int[]> arrayInfo = new HashMap<>(); // [elemType, lengthId]
        Map<Integer, int[]> structMembers = new HashMap<>();
        Map<Integer, Integer> constants = new HashMap<>();
        int i = 5;
        while (i + 1 < limit) {
            int head = w.get(i);
            int count = head >>> 16;
            int op = head & 0xFFFF;
            if (count <= 0 || i + count > limit) {
                break;
            }
            if (op == 5 && count >= 3) { // OpName
                names.put(w.get(i + 1), decodeSpirvString(w, i + 2, i + count));
            } else if (op == 59 && count >= 4) { // OpVariable
                storage.put(w.get(i + 2), w.get(i + 3));
                variableType.put(w.get(i + 2), w.get(i + 1));
            } else if (op == 71 && count >= 4) { // OpDecorate
                int id = w.get(i + 1);
                int decoration = w.get(i + 2);
                if (decoration == 30) { // Location
                    locationLiterals.computeIfAbsent(id, k -> new ArrayList<>()).add(i + 3);
                } else if (decoration == 31) { // Component
                    componentInstructions.computeIfAbsent(id, k -> new ArrayList<>()).add(i);
                } else if (decoration == 11) { // BuiltIn
                    builtins.add(id);
                }
            } else if (op == 32 && count >= 4) { // OpTypePointer
                pointerPointee.put(w.get(i + 1), w.get(i + 3));
            } else if (op == 24 && count >= 4) { // OpTypeMatrix
                matrixColumnType.put(w.get(i + 1), w.get(i + 2));
                matrixColumns.put(w.get(i + 1), w.get(i + 3));
            } else if (op == 28 && count >= 4) { // OpTypeArray
                arrayInfo.put(w.get(i + 1), new int[] { w.get(i + 2), w.get(i + 3) });
            } else if (op == 30 && count >= 2) { // OpTypeStruct
                int[] members = new int[count - 2];
                for (int k = 0; k < members.length; k++) {
                    members[k] = w.get(i + 2 + k);
                }
                structMembers.put(w.get(i + 1), members);
            } else if (op == 43 && count >= 4) { // OpConstant
                constants.put(w.get(i + 2), w.get(i + 3));
            }
            i += count;
        }
        List<Integer> ids = new ArrayList<>();
        for (int id : locationLiterals.keySet()) {
            if (builtins.contains(id)) {
                continue;
            }
            Integer sc = storage.get(id);
            if (sc != null && sc == targetStorage) {
                ids.add(id);
            }
        }
        if (ids.isEmpty()) {
            return;
        }
        Map<Integer, Integer> spanCache = new HashMap<>();
        Map<Integer, Integer> locSpan = new HashMap<>();
        for (int id : ids) {
            Integer typeId = variableType.get(id);
            locSpan.put(id, typeId == null ? 1
                : locationSpan(typeId, pointerPointee, matrixColumns, matrixColumnType,
                    arrayInfo, structMembers, constants, spanCache));
        }
        ids.sort((a, b) -> {
            int cmp = names.getOrDefault(a, "").compareTo(names.getOrDefault(b, ""));
            return cmp != 0 ? cmp : Integer.compare(a, b);
        });
        // Matrices (and arrays/structs) consume multiple consecutive locations;
        // give each variable a disjoint slot range so SPIRV-Cross cannot emit
        // duplicate TEXCOORD semantics.
        int slot = 0;
        for (int id : ids) {
            int span = Math.max(1, locSpan.getOrDefault(id, 1));
            for (int offset : locationLiterals.get(id)) {
                w.put(offset, slot);
            }
            List<Integer> components = componentInstructions.get(id);
            if (components != null) {
                for (int headIndex : components) {
                    int count = w.get(headIndex) >>> 16;
                    for (int k = 0; k < count; k++) {
                        w.put(headIndex + k, 0x00010000); // OpNop
                    }
                }
            }
            slot += span;
        }
    }

    private static int locationSpan(int typeId, Map<Integer, Integer> pointerPointee,
        Map<Integer, Integer> matrixColumns, Map<Integer, Integer> matrixColumnType,
        Map<Integer, int[]> arrayInfo, Map<Integer, int[]> structMembers,
        Map<Integer, Integer> constants, Map<Integer, Integer> cache) {
        Integer cached = cache.get(typeId);
        if (cached != null) {
            return cached;
        }
        int span = 1;
        Integer pointee = pointerPointee.get(typeId);
        Integer cols = matrixColumns.get(typeId);
        int[] array = arrayInfo.get(typeId);
        int[] members = structMembers.get(typeId);
        if (pointee != null) {
            span = locationSpan(pointee, pointerPointee, matrixColumns, matrixColumnType,
                arrayInfo, structMembers, constants, cache);
        } else if (cols != null) {
            int colSpan = locationSpan(matrixColumnType.get(typeId), pointerPointee,
                matrixColumns, matrixColumnType, arrayInfo, structMembers, constants, cache);
            span = Math.max(1, cols) * Math.max(1, colSpan);
        } else if (array != null) {
            int length = Math.max(1, constants.getOrDefault(array[1], 1));
            int elemSpan = locationSpan(array[0], pointerPointee, matrixColumns,
                matrixColumnType, arrayInfo, structMembers, constants, cache);
            span = length * Math.max(1, elemSpan);
        } else if (members != null) {
            int total = 0;
            for (int member : members) {
                total += Math.max(1, locationSpan(member, pointerPointee, matrixColumns,
                    matrixColumnType, arrayInfo, structMembers, constants, cache));
            }
            span = Math.max(1, total);
        }
        cache.put(typeId, span);
        return span;
    }

    private static String decodeSpirvString(IntBuffer words, int start, int end) {
        StringBuilder sb = new StringBuilder();
        outer:
        for (int i = start; i < end; i++) {
            int word = words.get(i);
            for (int b = 0; b < 4; b++) {
                int c = (word >>> (b * 8)) & 0xFF;
                if (c == 0) {
                    break outer;
                }
                sb.append((char) c);
            }
        }
        return sb.toString();
    }

    private ByteBuffer compileSpirv(String filename, String source, int shaderKind)
        throws ShaderCompileException {
        ByteBuffer sourceBuffer = MemoryUtil.memUTF8(source, false);
        ByteBuffer filenameBuffer = MemoryUtil.memUTF8(filename);
        ByteBuffer entryBuffer = MemoryUtil.memUTF8("main");
        long result = Shaderc.shaderc_compile_into_spv(this.shaderCompiler, sourceBuffer,
            shaderKind, filenameBuffer, entryBuffer, this.shaderOptions);
        try {
            int status = Shaderc.shaderc_result_get_compilation_status(result);
            if (status != 0) {
                throw new ShaderCompileException("Iris GLSL compile failed for " + filename
                    + ": " + Shaderc.shaderc_result_get_error_message(result));
            }
            ByteBuffer spirv = Shaderc.shaderc_result_get_bytes(result);
            ByteBuffer copy = MemoryUtil.memCalloc(spirv.remaining());
            MemoryUtil.memCopy(spirv, copy);
            return copy;
        } finally {
            Shaderc.shaderc_result_release(result);
            MemoryUtil.memFree(entryBuffer);
            MemoryUtil.memFree(filenameBuffer);
            MemoryUtil.memFree(sourceBuffer);
        }
    }

    private static void checkSpvc(int result, String message) throws ShaderCompileException {
        if (result != 0) {
            String name = switch (result) {
                case -1 -> "SPVC_ERROR_INVALID_SPIRV";
                case -2 -> "SPVC_ERROR_UNSUPPORTED_SPIRV";
                case -3 -> "SPVC_ERROR_OUT_OF_MEMORY";
                case -4 -> "SPVC_ERROR_INVALID_ARGUMENT";
                default -> Integer.toString(result);
            };
            throw new ShaderCompileException(message + " (" + name + ")");
        }
    }

    private static void parseLocalSize(ByteBuffer spirv, int[] out) {
        IntBuffer w = spirv.asIntBuffer();
        int limit = w.limit();
        int i = 5;
        while (i < limit) {
            int word = w.get(i);
            int count = word >>> 16;
            int op = word & 0xFFFF;
            if (count <= 0) break;
            if (op == 16 && i + 5 < limit && w.get(i + 2) == 17) { // OpExecutionMode LocalSize
                out[0] = w.get(i + 3);
                out[1] = w.get(i + 4);
                out[2] = w.get(i + 5);
                return;
            }
            i += count;
        }
    }

    private static List<ResourceRef> reflectResources(ByteBuffer spirv)
        throws ShaderCompileException {
        List<ResourceRef> out = new ArrayList<>();
        try (MemoryStack stack = MemoryStack.stackPush()) {
            PointerBuffer ptr = stack.callocPointer(1);
            IntBuffer intBuf = stack.callocInt(1);
            checkSpvc(Spvc.spvc_context_create(ptr), "Iris spvc_context_create failed");
            long context = ptr.get(0);
            try {
                checkSpvc(Spvc.spvc_context_parse_spirv(context, spirv.asIntBuffer(),
                    spirv.remaining() / 4, ptr), "Iris spvc parse failed");
                long ir = ptr.get(0);
                checkSpvc(Spvc.spvc_context_create_compiler(context, 0, ir, 1, ptr),
                    "Iris spvc create_compiler failed");
                long compiler = ptr.get(0);
                checkSpvc(Spvc.spvc_compiler_create_shader_resources(compiler, ptr),
                    "Iris spvc create_shader_resources failed");
                long resList = ptr.get(0);
                for (int type : new int[] { SPVC_RESOURCE_UNIFORM_BUFFER,
                        SPVC_RESOURCE_STORAGE_BUFFER, SPVC_RESOURCE_STORAGE_IMAGE,
                        SPVC_RESOURCE_SAMPLED_IMAGE, SPVC_RESOURCE_STAGE_INPUT }) {
                    PointerBuffer countPtr = stack.callocPointer(1);
                    checkSpvc(Spvc.spvc_resources_get_resource_list_for_type(resList, type,
                        ptr, countPtr), "Iris spvc resource list failed for type " + type);
                    long list = ptr.get(0);
                    int count = (int) countPtr.get(0);
                    if (count <= 0) continue;
                    SpvcReflectedResource.Buffer resources =
                        SpvcReflectedResource.create(list, count);
                    for (int i = 0; i < count; i++) {
                        SpvcReflectedResource r = resources.get(i);
                        String rname = r.nameString();
                        int id = r.id();
                        int bindingOffset = -1;
                        if (type != SPVC_RESOURCE_STAGE_INPUT) {
                            if (!Spvc.spvc_compiler_get_binary_offset_for_decoration(compiler,
                                    id, 33, intBuf)) {
                                throw new ShaderCompileException(
                                    "Iris shader resource without binding decoration: " + rname);
                            }
                            bindingOffset = intBuf.get(0);
                        }
                        int locationOffset = -1;
                        int location = 0;
                        if (type == SPVC_RESOURCE_STAGE_INPUT) {
                            if (Spvc.spvc_compiler_get_binary_offset_for_decoration(compiler,
                                    id, 30, intBuf)) {
                                locationOffset = intBuf.get(0);
                                location = spirv.asIntBuffer().get(locationOffset);
                            }
                        }
                        out.add(new ResourceRef(type, rname, id, bindingOffset,
                            locationOffset, location));
                    }
                }
            } finally {
                Spvc.spvc_context_destroy(context);
            }
        }
        return out;
    }

    private String generateHlsl(ByteBuffer spirv, String name, String stageLabel,
                                boolean vertex, List<ResourceRef> resources)
        throws ShaderCompileException {
        try (MemoryStack stack = MemoryStack.stackPush()) {
            PointerBuffer ptr = stack.callocPointer(1);
            checkSpvc(Spvc.spvc_context_create(ptr), "Iris spvc_context_create failed");
            long context = ptr.get(0);
            try {
                checkSpvc(Spvc.spvc_context_parse_spirv(context, spirv.asIntBuffer(),
                    spirv.remaining() / 4, ptr), "Iris spvc parse failed");
                long ir = ptr.get(0);
                checkSpvc(Spvc.spvc_context_create_compiler(context, Spvc.SPVC_BACKEND_HLSL,
                    ir, 1, ptr), "Iris spvc create HLSL compiler failed");
                long compiler = ptr.get(0);
                checkSpvc(Spvc.spvc_compiler_create_compiler_options(compiler, ptr),
                    "Iris spvc options failed");
                long options = ptr.get(0);
                checkSpvc(Spvc.spvc_compiler_options_set_uint(options,
                    Spvc.SPVC_COMPILER_OPTION_HLSL_SHADER_MODEL, 51),
                    "Iris spvc set shader model failed");
                checkSpvc(Spvc.spvc_compiler_options_set_uint(options,
                    Spvc.SPVC_COMPILER_OPTION_HLSL_POINT_SIZE_COMPAT, 1),
                    "Iris spvc point size compat failed");
                checkSpvc(Spvc.spvc_compiler_options_set_uint(options,
                    Spvc.SPVC_COMPILER_OPTION_HLSL_POINT_COORD_COMPAT, 1),
                    "Iris spvc point coord compat failed");
                checkSpvc(Spvc.spvc_compiler_install_compiler_options(compiler, options),
                    "Iris spvc install options failed");
                if (vertex) {
                    Set<Integer> locations = new HashSet<>();
                    for (ResourceRef ref : resources) {
                        if (ref.type() == SPVC_RESOURCE_STAGE_INPUT) {
                            locations.add(ref.location());
                        }
                    }
                    for (int loc : locations) {
                        String semantic = loc == 0 ? "POSITION" : ("TEXCOORD" + (loc - 1));
                        SpvcHlslVertexAttributeRemap remap =
                            SpvcHlslVertexAttributeRemap.calloc(stack);
                        remap.location(loc);
                        remap.semantic(stack.UTF8(semantic));
                        checkSpvc(Spvc.spvc_compiler_hlsl_add_vertex_attribute_remap(
                            compiler, remap, 1), "Iris spvc vertex remap failed");
                    }
                }
                int result = Spvc.spvc_compiler_compile(compiler, ptr);
                if (result != 0) {
                    String detail = Spvc.spvc_context_get_last_error_string(context);
                    checkSpvc(result, "Iris HLSL compile failed for " + name + "/" + stageLabel
                        + (detail != null && !detail.isEmpty() ? ": " + detail : ""));
                }
                String hlsl = MemoryUtil.memUTF8(ptr.get(0));
                return postProcessHlsl(hlsl);
            } finally {
                Spvc.spvc_context_destroy(context);
            }
        }
    }

    private static final Set<String> INTEGER_SAMPLE_FUNCTIONS = Set.of(
        "texture", "textureLod", "textureGrad", "textureOffset", "textureLodOffset",
        "texture2D", "texture2DLod", "texture2DOffset", "texture2DLodOffset",
        "textureGather", "textureGatherOffset");

    private static boolean isIntegerSampleCall(String name) {
        return INTEGER_SAMPLE_FUNCTIONS.contains(name);
    }

    /**
     * FXC's HLSL SM5.0/5.1 has no Sample/SampleLevel on integer textures
     * (Texture2D&lt;uint&gt;), which SPIRV-Cross rejects unless SM6.7 is used.
     * Shader packs commonly declare integer render targets as usampler2D and
     * read them with point-sampled textureLod/textureGather. Rewrite those
     * reads to texelFetch/Load before compiling to SPIR-V.
     */
    private static String rewriteIntegerSamplerReads(String source) {
        if (source == null || (!source.contains("usampler2D") && !source.contains("isampler2D"))) {
            return source;
        }
        Map<String, Boolean> samplers = new LinkedHashMap<>();
        Matcher decl = Pattern.compile("\\b(usampler2D|isampler2D)\\s+([A-Za-z_]\\w*)")
            .matcher(source);
        while (decl.find()) {
            samplers.put(decl.group(2), "isampler2D".equals(decl.group(1)));
        }
        if (samplers.isEmpty()) {
            return source;
        }
        return rewriteIntegerSamplerReads(source, samplers);
    }

    private static String rewriteIntegerSamplerReads(String src, Map<String, Boolean> samplers) {
        StringBuilder out = new StringBuilder(src.length() + 32);
        int n = src.length();
        int i = 0;
        while (i < n) {
            char c = src.charAt(i);
            if (c == '/' && i + 1 < n && src.charAt(i + 1) == '/') {
                int end = src.indexOf('\n', i + 2);
                if (end < 0) {
                    end = n;
                }
                out.append(src, i, end);
                i = end;
                continue;
            }
            if (c == '/' && i + 1 < n && src.charAt(i + 1) == '*') {
                int end = src.indexOf("*/", i + 2);
                end = end < 0 ? n : end + 2;
                out.append(src, i, end);
                i = end;
                continue;
            }
            if (Character.isJavaIdentifierStart(c)) {
                int start = i++;
                while (i < n && Character.isJavaIdentifierPart(src.charAt(i))) {
                    i++;
                }
                String ident = src.substring(start, i);
                int p = i;
                while (p < n && Character.isWhitespace(src.charAt(p))) {
                    p++;
                }
                if (p < n && src.charAt(p) == '(' && isIntegerSampleCall(ident)) {
                    int close = findMatchingParen(src, p);
                    if (close > p) {
                        List<String> args = splitTopLevelArgs(src.substring(p + 1, close));
                        if (!args.isEmpty()) {
                            String target = args.get(0).trim();
                            Boolean signed = samplers.get(target);
                            if (signed != null) {
                                String replacement = integerSampleReplacement(ident, target,
                                    signed, args, samplers);
                                if (replacement != null) {
                                    out.append(replacement);
                                    i = close + 1;
                                    continue;
                                }
                            }
                        }
                    }
                }
                out.append(ident);
                continue;
            }
            out.append(c);
            i++;
        }
        return out.toString();
    }

    private static String integerSampleReplacement(String fn, String sampler, boolean signed,
        List<String> args, Map<String, Boolean> samplers) {
        if (args.size() < 2) {
            return null;
        }
        String uv = rewriteIntegerSamplerReads(args.get(1).trim(), samplers);
        String resultType = signed ? "ivec4" : "uvec4";
        if ("textureGather".equals(fn) || "textureGatherOffset".equals(fn)) {
            String comp = args.size() > 2
                ? rewriteIntegerSamplerReads(args.get(2).trim(), samplers) : "0";
            if ("textureGatherOffset".equals(fn)) {
                if (args.size() < 3) {
                    return null;
                }
                comp = args.size() > 3
                    ? rewriteIntegerSamplerReads(args.get(3).trim(), samplers) : "0";
            }
            String offset = "ivec2(0)";
            if ("textureGatherOffset".equals(fn)) {
                offset = "ivec2(" + rewriteIntegerSamplerReads(args.get(2).trim(), samplers) + ")";
            }
            String base = "ivec2(floor((" + uv + ") * vec2(textureSize(" + sampler
                + ", 0)) - 0.5)) + " + offset;
            String suffix = componentAccess(comp);
            return resultType + "("
                + "texelFetch(" + sampler + ", " + base + " + ivec2(0, 1), 0)" + suffix + ", "
                + "texelFetch(" + sampler + ", " + base + " + ivec2(1, 1), 0)" + suffix + ", "
                + "texelFetch(" + sampler + ", " + base + " + ivec2(1, 0), 0)" + suffix + ", "
                + "texelFetch(" + sampler + ", " + base + " + ivec2(0, 0), 0)" + suffix + ")";
        }
        String lod = "0";
        if (("textureLod".equals(fn) || "texture2DLod".equals(fn)) && args.size() > 2) {
            lod = "int(" + rewriteIntegerSamplerReads(args.get(2).trim(), samplers) + ")";
        } else if (("textureLodOffset".equals(fn) || "texture2DLodOffset".equals(fn))
            && args.size() > 2) {
            lod = "int(" + rewriteIntegerSamplerReads(args.get(2).trim(), samplers) + ")";
        }
        String offset = "ivec2(0)";
        if ("textureOffset".equals(fn) || "texture2DOffset".equals(fn)) {
            if (args.size() < 3) {
                return null;
            }
            offset = "ivec2(" + rewriteIntegerSamplerReads(args.get(2).trim(), samplers) + ")";
        } else if ("textureLodOffset".equals(fn) || "texture2DLodOffset".equals(fn)) {
            if (args.size() < 4) {
                return null;
            }
            offset = "ivec2(" + rewriteIntegerSamplerReads(args.get(3).trim(), samplers) + ")";
        }
        return "texelFetch(" + sampler + ", ivec2(floor((" + uv + ") * vec2(textureSize("
            + sampler + ", 0)))) + " + offset + ", " + lod + ")";
    }

    private static String componentAccess(String comp) {
        return switch (comp.trim()) {
            case "0" -> ".x";
            case "1" -> ".y";
            case "2" -> ".z";
            case "3" -> ".w";
            default -> "[int(" + comp + ")]";
        };
    }

    private static int findMatchingParen(String src, int open) {
        int depth = 0;
        int n = src.length();
        for (int i = open; i < n; i++) {
            char c = src.charAt(i);
            if (c == '/' && i + 1 < n && src.charAt(i + 1) == '/') {
                int end = src.indexOf('\n', i + 2);
                i = end < 0 ? n : end;
                continue;
            }
            if (c == '/' && i + 1 < n && src.charAt(i + 1) == '*') {
                int end = src.indexOf("*/", i + 2);
                i = end < 0 ? n : end + 1;
                continue;
            }
            if (c == '(') {
                depth++;
            } else if (c == ')') {
                depth--;
                if (depth == 0) {
                    return i;
                }
            }
        }
        return -1;
    }

    private static List<String> splitTopLevelArgs(String inner) {
        List<String> args = new ArrayList<>();
        int depth = 0;
        int start = 0;
        for (int i = 0; i < inner.length(); i++) {
            char c = inner.charAt(i);
            if (c == '(' || c == '[' || c == '{') {
                depth++;
            } else if (c == ')' || c == ']' || c == '}') {
                depth--;
            } else if (c == ',' && depth == 0) {
                args.add(inner.substring(start, i));
                start = i + 1;
            }
        }
        String last = inner.substring(start);
        if (!last.trim().isEmpty() || !args.isEmpty()) {
            args.add(last);
        }
        return args;
    }

    /**
     * Programs that render directly into Minecraft's window/main render target.
     * All other shader-pack programs render into Iris render targets and use
     * the bottom-up OpenGL emulation; the final pass writes upright (top-down)
     * to the main target.
     */
    static boolean isMainTargetProgram(String name) {
        if (name == null) {
            return false;
        }
        String lower = name.toLowerCase(java.util.Locale.ROOT);
        return lower.equals("final") || lower.equals("final_copy");
    }

    /**
     * Negate clip-space Y on the vertex output so rasterization produces an
     * OpenGL-style bottom-up render target (memory row 0 = bottom of the
     * image), matching the coordinate conventions assumed by shader packs.
     */
    private static String flipClipSpaceY(String hlsl) {
        String needle = "stage_output.gl_Position = gl_Position;";
        if (hlsl.contains(needle)) {
            return hlsl.replace(needle,
                "stage_output.gl_Position = float4(gl_Position.x, -gl_Position.y, gl_Position.z, gl_Position.w);");
        }
        java.util.regex.Matcher m = java.util.regex.Pattern
            .compile("(?m)^(\\s*)(\\w+)\\.gl_Position\\s*=\\s*gl_Position;")
            .matcher(hlsl);
        StringBuffer sb = new StringBuffer();
        while (m.find()) {
            String repl = m.group(1) + m.group(2)
                + ".gl_Position = float4(gl_Position.x, -gl_Position.y, gl_Position.z, gl_Position.w);";
            m.appendReplacement(sb, java.util.regex.Matcher.quoteReplacement(repl));
        }
        m.appendTail(sb);
        String out = sb.toString();
        if (!out.equals(hlsl)) {
            return out;
        }
        return hlsl.replace("return stage_output;",
            "gl_Position.y = -gl_Position.y;\n    return stage_output;");
    }

    /**
     * The final pass writes to Minecraft's top-down main target without the
     * bottom-up flip. Its fragment shader still expects OpenGL's bottom-left
     * gl_FragCoord, so convert the D3D top-left Y once after SV_Position is
     * loaded.
     */
    private static String rewriteMainTargetFragCoordY(String hlsl) {
        if (hlsl == null || !hlsl.contains("gl_FragCoord")) {
            return hlsl;
        }
        String load = "gl_FragCoord = stage_input.gl_FragCoord;";
        String flipped = load + "\n    gl_FragCoord.y = iris_frameData_viewHeight - gl_FragCoord.y;";
        if (hlsl.contains(load)) {
            return hlsl.replace(load, flipped);
        }
        java.util.regex.Matcher m = java.util.regex.Pattern
            .compile("(?m)^(\\s*)(\\w+\\.)?gl_FragCoord\\s*=\\s*stage_input\\.gl_FragCoord;")
            .matcher(hlsl);
        StringBuffer sb = new StringBuffer();
        while (m.find()) {
            String repl = m.group(0)
                + "\n    gl_FragCoord.y = iris_frameData_viewHeight - gl_FragCoord.y;";
            m.appendReplacement(sb, java.util.regex.Matcher.quoteReplacement(repl));
        }
        m.appendTail(sb);
        return sb.toString();
    }

    private static final Pattern SPACE_PATTERN = Pattern.compile(",\\s*space\\d+");
    private static final Pattern LOOP_PATTERN =
        Pattern.compile("(?m)^(\\s*)(for\\s*\\(|while\\s*\\()");

    private static String postProcessHlsl(String hlsl) {
        String out = SPACE_PATTERN.matcher(hlsl).replaceAll("");
        out = out.replace("cbuffer iris_Draw\r\n",
            "cbuffer iris_Draw : register(b0)\r\n");
        out = out.replace("cbuffer iris_Draw\n",
            "cbuffer iris_Draw : register(b0)\n");
        // FXC otherwise tries to fully unroll complex shader-pack loops (e.g.
        // volumetric cloud marching) and fails with X3511. Keep them as loops.
        out = LOOP_PATTERN.matcher(out).replaceAll("$1[loop]\n$1$2");
        return out;
    }

    @Override
    public void close() {
        Shaderc.shaderc_compile_options_release(this.shaderOptions);
        Shaderc.shaderc_compiler_release(this.shaderCompiler);
    }
}
