package com.xgdt.dx12.dx12;

import com.mojang.renderpearl.api.pipeline.BindGroupLayout;
import com.mojang.renderpearl.api.pipeline.CompiledRenderPipeline;
import com.mojang.renderpearl.api.pipeline.UniformType;
import com.mojang.blaze3d.pipeline.RenderPipeline;
import com.mojang.renderpearl.api.pipeline.ShaderType;
import com.mojang.blaze3d.vertex.VertexFormat;
import com.mojang.blaze3d.vertex.VertexFormatElement;
import com.mojang.renderpearl.util.ShaderCompileException;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import net.fabricmc.api.EnvType;
import net.fabricmc.api.Environment;
import net.minecraft.client.renderer.ShaderDefines;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.util.shaderc.Shaderc;

/**
 * DX12 着色器编译器：GLSL -> SPIR-V（shaderc）-> 反射 + rebind（spvc）->
 * HLSL SM5.1（spvc）。镜像官方 {@code com.mojang.blaze3d.vulkan.glsl.GlslCompiler}，
 * 仅把最后的 "创建 Vulkan shader module" 换成 "输出 HLSL 字符串"（DXBC 编译在
 * 原生层 D3DCompile 完成）。
 */
@Environment(EnvType.CLIENT)
public class Dx12ShaderCompiler implements AutoCloseable {
    // P20 诊断：所有 pipeline 强制输出纯绿色，区分"管线问题"vs"数据问题"。
    // 默认关闭（DX12_DIAG_GREEN=1 开启），避免正常游戏时闪绿屏。
    private static final boolean DIAG_GREEN = "1".equals(System.getenv("DX12_DIAG_GREEN"));
    // 诊断白色输出：验证管线通路（尤其 mojang_logo 管线）。
    // DX12_DIAG_WHITE=1 强制 fragment shader 输出纯白色，屏幕变白=管线通，仍红=纹理/上传问题。
    private static final boolean DIAG_WHITE = "1".equals(System.getenv("DX12_DIAG_WHITE"));
    // 诊断恒定中灰输出：只替换含 "terrain" 的管线 fragment 输出为恒定灰度。
    // 若截图中地形像素≈该灰度 → present/后期链路线性正确，变暗来自光照采样
    // （UV2/lightmap 乘积）；若显著低于该灰度 → 主世界 RT→屏幕链路系统性压暗。
    // 触发方式（任一）：
    //   1) 环境变量 DX12_DIAG_GRAY=0.5（0.0-1.0）；
    //   2) 在游戏运行目录（instance 根目录）创建空文件 dx12_diag_gray.flag（固定 0.5）。
    private static final String GRAY_FLAG_NAME = "dx12_diag_gray.flag";
    private static final float DIAG_GRAY;
    private static final String DIAG_GRAY_SRC;
    static {
        float f = -1.0f;
        String src = null;
        String env = System.getenv("DX12_DIAG_GRAY");
        if (env != null) {
            try {
                float v = Float.parseFloat(env.trim());
                if (v >= 0.0f && v <= 1.0f) { f = v; src = "env"; }
            } catch (NumberFormatException ignored) { }
        }
        if (f < 0.0f && new java.io.File(GRAY_FLAG_NAME).exists()) { f = 0.5f; src = "file"; }
        DIAG_GRAY = f;
        DIAG_GRAY_SRC = src;
    }

    // 光照贴图"全白"探针：把 Lightmap 更新 pass（pipeline/lightmap，每帧用 core/lightmap
    // 片段把光照状态画进 16×16 Lightmap 纹理）的 fragment 输出强制为常量白 → Lightmap
    // 内容整张变白 → 地形/方块采样的光照项恒等于 1.0，同时保留真实方块纹理与顶点色。
    // 若画面明显变亮 → 变暗来自光照乘积（lightmap 采样值 × UV2）；若仍偏暗 → 问题在
    // 更早链路（纹理/基色/上传）。触发方式（任一）：
    //   1) 环境变量 DX12_DIAG_WHITE_LIGHT=1；
    //   2) 在游戏运行目录（instance 根目录）创建空文件 dx12_diag_whitelight.flag。
    private static final String WHITE_LIGHT_FLAG_NAME = "dx12_diag_whitelight.flag";
    private static final boolean DIAG_WHITE_LIGHT;
    private static final String DIAG_WHITE_LIGHT_SRC;
    static {
        boolean on = false;
        String src = null;
        if ("1".equals(System.getenv("DX12_DIAG_WHITE_LIGHT"))) { on = true; src = "env"; }
        if (!on && new java.io.File(WHITE_LIGHT_FLAG_NAME).exists()) { on = true; src = "file"; }
        DIAG_WHITE_LIGHT = on;
        DIAG_WHITE_LIGHT_SRC = src;
    }

    // 诊断 dump：把 terrain 管线最终 HLSL（含 UV2 光照采样表达式）写到游戏运行目录，
    // 便于定位"光照乘积变暗"是 UV2 换算错还是采样坐标错。触发：运行目录存在
    // 空文件 dx12_diag_dumpshader.flag。每个管线只 dump 一次，文件名 = 管线末段 + _frag/_vert.hlsl。
    private static final String DUMP_SHADER_FLAG_NAME = "dx12_diag_dumpshader.flag";
    private static final boolean DIAG_DUMP_SHADER = new java.io.File(DUMP_SHADER_FLAG_NAME).exists();
    private static final java.util.Set<String> gDumpedTerrainShaders = new java.util.HashSet<>();

    // UV2 可视化探针：把 terrain 顶点着色器里的
    //   vertexColor = Color * sample_lightmap(Sampler2, ..., UV2)
    // 替换为直接输出 UV2 数值（除以 240 归一化）→ 画面亮度直接反映 UV2 真实取值：
    // 太阳直射面接近亮橙(≈1.0) 说明 UV2 确为 0..240；若整体发黑/很暗，说明 UV2
    // 数据范围或解码不对（如实际是 0..15 的光照级而非 ×16）。触发：运行目录存在
    // 空文件 dx12_diag_uv2viz.flag。
    private static final String UV2_VIZ_FLAG_NAME = "dx12_diag_uv2viz.flag";
    private static final boolean DIAG_UV2_VIZ = new java.io.File(UV2_VIZ_FLAG_NAME).exists();

    // Lightmap 可视化探针：terrain 顶点着色器不乘以顶点色，而是把 sample_lightmap(...)
    // 对 Sampler2 的"原始采样结果"直接当作 vertexColor 输出 → 画面颜色 = terrain 在
    // draw 时真正读到的光贴图纹素值。判读：向阳顶面若亮（接近白/暖）说明内容与绑定都
    // 正常，变暗在更下游；若大片暗 → 地形实际采样到的 16×16 内容本身是暗的/绑定错了。
    // 触发：运行目录存在空文件 dx12_diag_lightmapviz.flag。
    private static final String LIGHTMAP_VIZ_FLAG_NAME = "dx12_diag_lightmapviz.flag";
    private static final boolean DIAG_LIGHTMAP_VIZ = new java.io.File(LIGHTMAP_VIZ_FLAG_NAME).exists();

    // P38 诊断：submit()（共享 encoder = 每帧）后读回 16×16 lightmap，验证内容与朝向。
    // （常量已移至 Dx12Device，此处保留仅供日志参考）
    private static final int MAX_LIGHTMAP_DUMPS = 5;
    private static final int LIGHTMAP_DUMP_INTERVAL = 120;

    private final long shaderCompiler;
    private final long shaderOptions;
    private final ShaderDefines globalDefines;

    public Dx12ShaderCompiler() {
        this.shaderCompiler = Shaderc.shaderc_compiler_initialize();
        this.shaderOptions = Shaderc.shaderc_compile_options_initialize();
        Shaderc.shaderc_compile_options_set_target_env(this.shaderOptions, 0, 0x402000);  // Vulkan 1.2
        Shaderc.shaderc_compile_options_set_auto_bind_uniforms(this.shaderOptions, true);
        Shaderc.shaderc_compile_options_set_auto_map_locations(this.shaderOptions, true);
        Shaderc.shaderc_compile_options_set_generate_debug_info(this.shaderOptions);
        Shaderc.shaderc_compile_options_set_optimization_level(this.shaderOptions, 0);
        this.globalDefines = ShaderDefines.builder()
            .define("gl_VertexID", "gl_VertexIndex")
            .define("gl_InstanceID", "gl_InstanceIndex")
            .build();
    }

    /**
     * GLSL -> SPIR-V（shaderc），并立即用 spvc 反射出绑定信息。
     * 对应官方 {@code GlslCompiler.createIntermediary}。
     */
    public Dx12IntermediaryShaderModule createIntermediary(String filename, String source, ShaderType type)
        throws ShaderCompileException {
        source = injectDefines(source, this.globalDefines.asSourceDirectives());
        int shaderType = type == ShaderType.FRAGMENT ? 1 : 0;  // SHADERC_FRAGMENT_SHADER=1, VERTEX=0
        ByteBuffer sourceBuffer = MemoryUtil.memUTF8(source, false);
        ByteBuffer filenameBuffer = MemoryUtil.memUTF8(filename);
        ByteBuffer entrypointBuffer = MemoryUtil.memUTF8("main");
        long result = Shaderc.shaderc_compile_into_spv(this.shaderCompiler, sourceBuffer,
            shaderType, filenameBuffer, entrypointBuffer, this.shaderOptions);
        try {
            int status = Shaderc.shaderc_result_get_compilation_status(result);
            if (status != 0) {
                throw new ShaderCompileException(
                    "Couldn't parse GLSL: " + Shaderc.shaderc_result_get_error_message(result));
            }
            ByteBuffer spirv = Shaderc.shaderc_result_get_bytes(result);
            ByteBuffer copy = MemoryUtil.memCalloc(spirv.remaining());
            MemoryUtil.memCopy(spirv, copy);
            return Dx12IntermediaryShaderModule.createFromSpirv(filename, copy);
        } finally {
            Shaderc.shaderc_result_release(result);
            MemoryUtil.memFree(entrypointBuffer);
            MemoryUtil.memFree(filenameBuffer);
            MemoryUtil.memFree(sourceBuffer);
        }
    }

    /**
     * 组装一条管线的着色器：收集绑定（addToBindGroup）-> rebind（重写
     * SPIR-V binding/location）-> 输出 HLSL。
     * 对应官方 {@code GlslCompiler.compile}。
     */
    public Dx12CompiledShader compile(RenderPipeline pipeline,
        Dx12IntermediaryShaderModule vertex, Dx12IntermediaryShaderModule fragment,
        boolean flipY)
        throws ShaderCompileException {
        List<Dx12BindGroupEntry> entries = new ArrayList<>();
        addToBindGroup(entries, vertex, pipeline);
        addToBindGroup(entries, fragment, pipeline);
        if (pipeline.pushConstantSize() > 0) {
            entries.add(new Dx12BindGroupEntry(Dx12BindGroupEntry.Type.UNIFORM_BUFFER,
                Dx12CompiledRenderPipeline.PUSH_CONSTANT_BINDING, null));
        }

        List<String> vertexInputNames = new ArrayList<>();
        for (VertexFormat vertexFormat : pipeline.getVertexFormatBindings()) {
            if (vertexFormat == null) continue;
            for (VertexFormatElement attribute : vertexFormat.getElements()) {
                vertexInputNames.add(attribute.name());
            }
        }
        return compileModules(pipeline.getLocation().toString(), vertex, fragment,
            vertexInputNames, entries, flipY);
    }

    /**
     * 26.4 正常路径：SPIR-V 已由原版前端编译，CreateInfo 里已经是最终 binding 顺序，
     * 这里只做 rebind + HLSL 交叉编译。
     */
    public Dx12CompiledShader compile(CompiledRenderPipeline.CreateInfo createInfo,
        Dx12IntermediaryShaderModule vertex, Dx12IntermediaryShaderModule fragment,
        List<Dx12BindGroupEntry> entries, boolean flipY) throws ShaderCompileException {
        List<String> vertexInputNames = new ArrayList<>();
        List<CompiledRenderPipeline.CreateInfo.AttribBinding> attribBindings =
            new ArrayList<>(createInfo.attribBindings());
        attribBindings.sort(java.util.Comparator.comparingInt(
            CompiledRenderPipeline.CreateInfo.AttribBinding::location));
        for (CompiledRenderPipeline.CreateInfo.AttribBinding binding : attribBindings) {
            String name = vertex.inputNameAtLocation(binding.location());
            if (name != null) {
                vertexInputNames.add(name);
            }
        }
        if (vertexInputNames.isEmpty()) {
            for (Dx12IntermediaryShaderModule.SpvVariable variable : vertex.inputs()) {
                vertexInputNames.add(variable.name());
            }
        }
        return compileModules(createInfo.name(), vertex, fragment, vertexInputNames, entries, flipY);
    }

    private Dx12CompiledShader compileModules(String pipelineLocation,
        Dx12IntermediaryShaderModule vertex, Dx12IntermediaryShaderModule fragment,
        List<String> vertexInputNames, List<Dx12BindGroupEntry> entries, boolean flipY)
        throws ShaderCompileException {
        final List<String> semanticNames = new ArrayList<>();
        for (int i = 0; i < vertex.inputs().size(); ++i) {
            semanticNames.add(i == 0 ? "POSITION" : ("TEXCOORD" + (i - 1)));
        }
        // Disk cache key covers every input that can change the emitted HLSL:
        // pre-rebind SPIR-V, binding layout, pipeline name, flipY and diagnostics.
        Dx12ShaderCache.KeyBuilder kb = Dx12ShaderCache.key("vanilla-hlsl")
            .add(pipelineLocation)
            .addBoolean(flipY)
            .addByteBuffer(vertex.spirvBytes())
            .addByteBuffer(fragment.spirvBytes())
            .addInt(vertexInputNames.size());
        for (String name : vertexInputNames) kb.add(name);
        kb.addInt(entries.size());
        for (Dx12BindGroupEntry entry : entries) {
            kb.addInt(entry.type().ordinal());
            kb.add(entry.name());
            kb.add(entry.texelBufferFormat() == null ? null : entry.texelBufferFormat().name());
        }
        kb.addBoolean(DIAG_GREEN)
            .addBoolean(DIAG_WHITE)
            .addBoolean(DIAG_GRAY >= 0.0f)
            .addInt(Float.floatToRawIntBits(DIAG_GRAY))
            .add(DIAG_GRAY_SRC)
            .addBoolean(DIAG_WHITE_LIGHT)
            .addBoolean(DIAG_UV2_VIZ)
            .addBoolean(DIAG_LIGHTMAP_VIZ)
            .addBoolean(DIAG_DUMP_SHADER);
        String cacheKey = kb.build();
        if (DIAG_DUMP_SHADER) {
            // Dump mode has a one-time file side effect; keep it on the compile path.
            return compileModulesUncached(pipelineLocation, vertex, fragment,
                vertexInputNames, entries, flipY);
        }
        try {
            return Dx12ShaderCache.getOrCompute(cacheKey, new Dx12ShaderCache.Codec<>() {
                @Override
                public byte[] encode(Dx12CompiledShader value) throws Exception {
                    return Dx12ShaderCache.encodeStrings(value.vertexHlsl(), value.fragmentHlsl());
                }

                @Override
                public Dx12CompiledShader decode(byte[] payload) throws Exception {
                    String[] values = Dx12ShaderCache.decodeStrings(payload, 2);
                    return new Dx12CompiledShader(values[0], values[1], entries,
                        vertexInputNames, semanticNames);
                }

                @Override
                public Dx12CompiledShader compute() throws Exception {
                    return compileModulesUncached(pipelineLocation, vertex, fragment,
                        vertexInputNames, entries, flipY);
                }
            });
        } catch (ShaderCompileException e) {
            throw e;
        } catch (Exception e) {
            throw new ShaderCompileException("shader cache/compile failed: " + e);
        }
    }

    private Dx12CompiledShader compileModulesUncached(String pipelineLocation,
        Dx12IntermediaryShaderModule vertex, Dx12IntermediaryShaderModule fragment,
        List<String> vertexInputNames, List<Dx12BindGroupEntry> entries, boolean flipY)
        throws ShaderCompileException {
        List<String> vertexOutputNames = new ArrayList<>();
        for (Dx12IntermediaryShaderModule.SpvVariable variable : vertex.outputs()) {
            vertexOutputNames.add(variable.name());
        }
        // 克隆 SPIR-V 工作副本：原始缓存模块不可变，避免多次 rebind() 互相污染。
        Dx12IntermediaryShaderModule vertexWork = vertex.cloneForCompile();
        Dx12IntermediaryShaderModule fragmentWork = fragment.cloneForCompile();
        vertexWork.rebind(vertexInputNames, entries);
        fragmentWork.rebind(vertexOutputNames, entries, true);

        String vertexHlsl = vertexWork.toHlsl(true);
        String fragmentHlsl = fragmentWork.toHlsl(false);
        int pushConstantRegister = -1;
        if (!entries.isEmpty()) {
            Dx12BindGroupEntry last = entries.get(entries.size() - 1);
            if (last.type() == Dx12BindGroupEntry.Type.UNIFORM_BUFFER
                && Dx12CompiledRenderPipeline.PUSH_CONSTANT_BINDING.equals(last.name())) {
                pushConstantRegister = entries.size() - 1;
            }
        }
        if (pushConstantRegister >= 0) {
            vertexHlsl = assignPushConstantRegister(vertexHlsl, pushConstantRegister);
            fragmentHlsl = assignPushConstantRegister(fragmentHlsl, pushConstantRegister);
        }
        // P31/P31c：在 GUI 离屏 pass（flipY=true，仅 GuiItemAtlas / PictureInPicture 离屏图集）
        // 中，对该 pass 内**所有**管线注入 gl_Position.y 翻转，抵消这些 pass 的 invertY=true
        // 正交投影在 D3D12（NDC Y 向上）下多出的一次 Y 镜像。
        // P31c 之前只按名称匹配 entity_cutout / item_cutout / item_translucent，遗漏了：
        //  - PIP 玩家预览实际使用 entity_solid / entity_translucent（人物上下颠倒）；
        //  - 物品图集里旗帜/床/箱子/告示牌等方块实体物品走 entity_* 系列管线，未翻转后
        //    被画到垂直镜像的槽位，blit 按原槽位 UV 采样 → 这些物品图标整片缺失。
        // 由于 flipY 是「目标纹理 + 该 pass 的投影」属性，与该 pass 用哪条管线无关，
        // 直接对整个 pass 生效最稳妥。
        // scissor 由 Dx12RenderPassBackend 原样直通，无需再翻转。
        // 注意：这些管线在 flipY=false 时保持原始着色器，主世界 3D 渲染方向不受影响。
        //
        // Fix ATLAS-BAKE-VFLIP（图集烘制 Y 镜像）：ANIMATE_SPRITE_BLIT /
        // ANIMATE_SPRITE_INTERPOLATE 仅在 TextureAtlas.uploadInitialContents /
        // SpriteContents.drawToAtlas 使用，即把每个 sprite 的 scratch 贴图经
        // ortho2D(0, W, 0, H) 渲染进 TextureAtlas 的 mipViews（usage=15，**无深度附件**）。
        // 根因与 lightmap / P31 相同：GL/Vulkan 下 ortho2D 的 y=0 落在纹理 v=0，而 D3D12
        // 相反（v=0 在顶部）→ 整张图集内容整体 Y 镜像。此后所有按 sprite UV 采样图集的
        // GUI 图标/按钮/血条、方块与物品纹理都会"串图 / 错位 / 缺失"。
        // 该 pass 无深度附件，被 P31 的 flipY 判定（usage==13 且带深度）排除，故对这两个
        // 仅用于图集烘制的管线**无条件**注入 gl_Position.y 翻转。
        boolean isAtlasBake = pipelineLocation.contains("animate_sprite");
        // DH 3.5.0 Blaze3D 2D 全屏后处理管线（ssao/fog/taa/apply/copy/fade/composite 等）：
        // 顶点着色器只有单个 vec2 vPosition，并由 gl_Position=vPosition 与
        // texCoord=vPosition*0.5+0.5 采样 RenderPearl 纹理；GL 风格的 V 轴（v=0 在下）
        // 在 D3D12（v=0 在上）下会导致整幅画面上下翻转。翻转这些全屏 quad 的
        // gl_Position.y，使输出目标恢复 D3D12 正向布局，后续同链路 pass 与最终合成
        // 均保持一致。地形/通用对象等 3D 管线使用投影矩阵（或 gl_VertexIndex），
        // 不属于单个 vPosition 输入，保持原始，不注入翻转。
        boolean isDhBlazeFullscreen = pipelineLocation.startsWith("distanthorizons:")
            && vertexInputNames.size() == 1
            && "vPosition".equals(vertexInputNames.get(0));
        boolean needsYFlip = isAtlasBake || flipY || isDhBlazeFullscreen;
        // P28 诊断：打印 pipelineLocation + flipY + needsYFlip，便于追踪注入路径（P29：仅 verbose 输出）
        if (Dx12Native.LOG_VERBOSE) {
            System.err.println("[dx12-java] [P28] " + pipelineLocation + " flipY=" + flipY + " needsYFlip=" + needsYFlip);
            System.err.flush();
        }
        if (needsYFlip) {
            String before = vertexHlsl;
            vertexHlsl = injectVertexYFlip(vertexHlsl);
            if (Dx12Native.LOG_VERBOSE) {
                if (!before.equals(vertexHlsl)) {
                    System.err.println("[dx12-java] [P28] inject Y-flip into " + pipelineLocation + " vertex HLSL");
                } else {
                    System.err.println("[dx12-java] [P28] WARN: no gl_Position assignment found in " + pipelineLocation
                        + " vertex HLSL, Y-flip NOT injected");
                }
                System.err.flush();
            }
        }
        if (DIAG_GREEN || DIAG_WHITE) {
            // P6 诊断：强制输出纯绿/纯白，区分"管线问题"vs"数据问题"
            // 屏幕变绿/白 => 管线通路正常，问题在纹理数据；仍红 => 管线根本问题。
            String loc = pipelineLocation;
            if (Dx12Native.LOG_VERBOSE) {
                System.err.println("[dx12-java] [DIAG] " + loc
                    + " frag before= " + fragmentHlsl.length() + " bytes");
            }
            int oldLen = fragmentHlsl.length();
            fragmentHlsl = DIAG_GREEN
                ? stripFragMainAndReplace(fragmentHlsl)
                : stripFragMainAndWhite(fragmentHlsl);
            if (Dx12Native.LOG_VERBOSE) {
                System.err.println("[dx12-java] [DIAG] " + loc
                    + " frag after= " + fragmentHlsl.length() + " bytes"
                    + " changed=" + (fragmentHlsl.length() != oldLen));
                String head = fragmentHlsl.length() > 120
                    ? fragmentHlsl.substring(0, 120) + "..."
                    : fragmentHlsl;
                System.err.println("[dx12-java] [DIAG] " + loc + " frag head=" + head);
                System.err.println("[dx12-java] [DIAG] " + loc
                    + " frag forced " + (DIAG_GREEN ? "GREEN" : "WHITE") + " (all pipelines)");
            }
        }
        // 中灰诊断：只覆盖地形管线（solid/cutout/translucent_terrain），保留 GUI/天空
        // 不受影响，便于同帧对比。用于区分"光照乘积变暗"vs"主世界合成/呈现链压暗"。
        if (DIAG_GRAY >= 0.0f && pipelineLocation.contains("terrain")) {
            fragmentHlsl = stripFragMainAndGray(fragmentHlsl, DIAG_GRAY);
            if (Dx12Native.LOG_VERBOSE) {
                System.err.println("[dx12-java] [DIAG] " + pipelineLocation
                    + " frag forced gray=" + DIAG_GRAY + " (terrain only, via " + DIAG_GRAY_SRC + ")");
            }
        }
        // Fix LIGHTMAP-VFLIP（正式修复，替代已确认的 lmflip 探针）：16×16 readback 证明
        // 光贴图内容亮暗渐变正确，但 sky=15 亮行写在与 terrain 采样端相反的一侧，导致白天
        // 方块采样到暗行（lightmapviz 实测 ≈26-46、whitelight 探针可恢复明亮、uv2viz 证明
        // UV2 无误）。根因同 P28/P31：GL bottom-up 约定在 D3D12 无自动翻转，而本 pass 无
        // 深度附件被 P31 的 flipY 判定（usage=13 且带深度）排除。修复：在 lightmap 更新 pass
        // 的 frag_main 入口把 texCoord.y 镜像（sky 轴整体反转），与 terrain 采样方位对齐；
        // 探针实测白天地形恢复明亮。用 !flipY 排除潜在 P31 变体的重复注入。
        if (pipelineLocation.contains("lightmap") && !flipY) {
            String needle = "void frag_main()\n{";
            String repl = needle + "\n    texCoord.y = 1.0f - texCoord.y;";
            if (fragmentHlsl.contains(needle)) {
                fragmentHlsl = fragmentHlsl.replace(needle, repl);
                if (Dx12Native.LOG_VERBOSE) {
                    System.err.println("[dx12-java] [FIX] " + pipelineLocation
                        + " lightmap frag texCoord.y mirrored (LIGHTMAP-VFLIP)");
                }
            } else if (Dx12Native.LOG_VERBOSE) {
                System.err.println("[dx12-java] [FIX] WARN: frag_main needle not found for "
                    + pipelineLocation);
            }
            if (Dx12Native.LOG_VERBOSE) System.err.flush();
        }
        // 白光照探针：只把 Lightmap 更新 pass 的输出白化（fragment=1.0），使 terrain 随后
        // 采样到的光照项恒为 1.0；地形管线本身不注入，保留真实纹理与基色做对比。
        // 注意顺序：先查 gray/white/green 全覆盖诊断未开启（否则冲突），此处只处理含
        // "lightmap" 的管线（pipeline/lightmap），不影响 GUI/天空。
        if (DIAG_WHITE_LIGHT && pipelineLocation.contains("lightmap")) {
            fragmentHlsl = stripFragMainAndWhite(fragmentHlsl);
            if (Dx12Native.LOG_VERBOSE) {
                System.err.println("[dx12-java] [DIAG] " + pipelineLocation
                    + " frag forced WHITE on lightmap pass (light=1.0 probe, via "
                    + DIAG_WHITE_LIGHT_SRC + ")");
                System.err.flush();
            }
        }
        // UV2 可视化探针：把 terrain VS 里的"光照乘积"一行替换为直接发射 UV2 自身数值
        //   vertexColor = float4(UV2/240, 1, 0)
        // 使画面颜色直接反映顶点里真实的光照坐标范围：白天直射面（sky≈15→240）应接近
        // 亮橙红（r≈1）；若整片地形仍然发黑/偏暗 => UV2 数值范围不对（例如实际是 0..15
        // 的光照级而非 ×16 的 0..240），或 R16G16_SINT 输入布局/顶点数据解码错位。
        // fragment 仍按 tex*vertexColor 输出，不改变采样通路。触发：运行目录存在空文件
        // dx12_diag_uv2viz.flag。
        if (DIAG_UV2_VIZ && pipelineLocation.contains("terrain")) {
            String uv2Needle = "vertexColor = Color * sample_lightmap(Sampler2, _Sampler2_sampler, param_2);";
            String uv2Repl = "vertexColor = float4((float2(UV2) / 240.0f), 1.0f, 0.0f);";
            if (vertexHlsl.contains(uv2Needle)) {
                vertexHlsl = vertexHlsl.replace(uv2Needle, uv2Repl);
                if (Dx12Native.LOG_VERBOSE) {
                    System.err.println("[dx12-java] [DIAG] " + pipelineLocation
                        + " UV2-viz injected (vertexColor=UV2/240) via " + UV2_VIZ_FLAG_NAME);
                }
            } else if (Dx12Native.LOG_VERBOSE) {
                System.err.println("[dx12-java] [DIAG] WARN: UV2-viz needle not found in "
                    + pipelineLocation + " vertex HLSL");
            }
            if (Dx12Native.LOG_VERBOSE) System.err.flush();
        }
        // Lightmap 可视化探针：直接输出 terrain 对 Sampler2 的原始采样值，用于确认
        // 地形 draw 时真正读到的那张 16×16 光贴图内容是否正常（uv2viz 已证明 UV2 正确）。
        if (DIAG_LIGHTMAP_VIZ && pipelineLocation.contains("terrain")) {
            String lmNeedle = "vertexColor = Color * sample_lightmap(Sampler2, _Sampler2_sampler, param_2);";
            String lmRepl = "vertexColor = float4(sample_lightmap(Sampler2, _Sampler2_sampler, param_2).rgb, 1.0f);";
            if (vertexHlsl.contains(lmNeedle)) {
                vertexHlsl = vertexHlsl.replace(lmNeedle, lmRepl);
                if (Dx12Native.LOG_VERBOSE) {
                    System.err.println("[dx12-java] [DIAG] " + pipelineLocation
                        + " lightmap-viz injected (vertexColor=sample_lightmap) via " + LIGHTMAP_VIZ_FLAG_NAME);
                }
            } else if (Dx12Native.LOG_VERBOSE) {
                System.err.println("[dx12-java] [DIAG] WARN: lightmap-viz needle not found in "
                    + pipelineLocation + " vertex HLSL");
            }
            if (Dx12Native.LOG_VERBOSE) System.err.flush();
        }
        // 诊断 dump：把 terrain + lightmap 管线最终 HLSL 落盘（每管线一次）。terrain 用于查
        // UV2/光照采样换算；lightmap 用于查 LightmapInfo UBO 的 cbuffer 布局/寄存器是否与
        // CPU Std140 写入一致（怀疑 update pass 用错 uniform 写入了暗值）。
        if (DIAG_DUMP_SHADER && (pipelineLocation.contains("terrain") || pipelineLocation.contains("lightmap"))) {
            String tag = pipelineLocation.substring(pipelineLocation.lastIndexOf('/') + 1);
            if (gDumpedTerrainShaders.add(tag)) {
                try {
                    java.nio.file.Files.writeString(java.nio.file.Path.of(tag + "_frag.hlsl"), fragmentHlsl);
                    java.nio.file.Files.writeString(java.nio.file.Path.of(tag + "_vert.hlsl"), vertexHlsl);
                    if (Dx12Native.LOG_VERBOSE) {
                        System.err.println("[dx12-java] [DIAG] dumped HLSL for " + pipelineLocation);
                    }
                } catch (java.io.IOException e) {
                    if (Dx12Native.LOG_VERBOSE) {
                        System.err.println("[dx12-java] [DIAG] dump failed for " + pipelineLocation + ": " + e);
                    }
                }
            }
        }
        // Fix S2：语义名称由 toHlsl() 通过 spvc_compiler_hlsl_add_vertex_attribute_remap 注入，
        // 基准 é vertex.inputs() (SPIR-V unique inputs após rebind), não vertexInputNames (formato).
        // BUG-01 fix: usar vertex.inputs().size() garante alinhamento com spvc remap count.
        List<String> semanticNames = new ArrayList<>();
        for (int i = 0; i < vertex.inputs().size(); ++i) {
            semanticNames.add(i == 0 ? "POSITION" : ("TEXCOORD" + (i - 1)));
        }
        return new Dx12CompiledShader(vertexHlsl, fragmentHlsl, entries, vertexInputNames, semanticNames);
    }

    private static final java.util.regex.Pattern AUTO_CBUFFER_PATTERN = java.util.regex.Pattern
        .compile("(?m)^(cbuffer\\s+[A-Za-z_][A-Za-z0-9_]*)(\\s*\\r?\\n?\\s*)\\{");

    /**
     * SPIRV-Cross emits push constant blocks as auto-numbered cbuffers without
     * a register. Bind them to the synthetic push-constant CBV slot so D3DCompile
     * and the root signature agree on the register.
     */
    private static String assignPushConstantRegister(String hlsl, int register) {
        java.util.regex.Matcher m = AUTO_CBUFFER_PATTERN.matcher(hlsl);
        StringBuffer sb = new StringBuffer();
        while (m.find()) {
            String replacement = m.group(1) + " : register(b" + register + ", space0)"
                + m.group(2) + "{";
            m.appendReplacement(sb, java.util.regex.Matcher.quoteReplacement(replacement));
        }
        m.appendTail(sb);
        return sb.toString();
    }

    /** 26.4 删除了 GlslPreprocessor，这里把 #define 指令插到 #version 之后。 */
    private static String injectDefines(String source, String directives) {
        if (directives == null || directives.isEmpty()) {
            return source;
        }
        int versionEnd = source.indexOf('\n');
        if (source.startsWith("#version") && versionEnd > 0) {
            return source.substring(0, versionEnd + 1) + directives
                + source.substring(versionEnd + 1);
        }
        return directives + source;
    }

    @Override
    public void close() {
        Shaderc.shaderc_compile_options_release(this.shaderOptions);
        Shaderc.shaderc_compiler_release(this.shaderCompiler);
    }

    /**
     * P28：在 spvc 生成的顶点 HLSL 中，于每个 {@code gl_Position = ...;} 赋值后插入
     * {@code gl_Position.y = -gl_Position.y;}，把 GL bottom-up NDC 修正为 D3D12
     * top-down NDC（图集 blit 专用；ortho 下 w=1，clip 空间直接翻转 Y 即正确）。
     */
    private static String injectVertexYFlip(String hlsl) {
        java.util.regex.Matcher m = java.util.regex.Pattern
            .compile("(?m)^([ \\t]*gl_Position\\s*=\\s*[^;]+;)$")
            .matcher(hlsl);
        StringBuilder sb = new StringBuilder();
        int last = 0;
        int count = 0;
        while (m.find()) {
            String stmt = m.group(1);
            String indent = stmt.substring(0, stmt.length() - stmt.stripLeading().length());
            sb.append(hlsl, last, m.start());
            sb.append(stmt).append('\n').append(indent).append("gl_Position.y = -gl_Position.y;");
            last = m.end();
            count++;
        }
        if (count == 0) {
            return hlsl;
        }
        sb.append(hlsl.substring(last));
        return sb.toString();
    }

    /** 镜像官方 addToBindGroup：按 shader 声明的 UBO/sampler 顺序收集绑定。 */
    private static void addToBindGroup(List<Dx12BindGroupEntry> entries,
        Dx12IntermediaryShaderModule shader, RenderPipeline pipeline) throws ShaderCompileException {
        Optional<BindGroupLayout.UniformDescription> uniformDescription;
        for (Dx12IntermediaryShaderModule.SpvUniformBuffer buffer : shader.uniformBuffers()) {
            String name = buffer.name();
            uniformDescription = BindGroupLayout.flattenUniforms(pipeline.getBindGroupLayouts()).stream()
                .filter(d -> d.name().equals(name)).findFirst();
            if (uniformDescription.isEmpty()) {
                System.err.printf("[dx12-java] addToBindGroup: uniform '%s' not found in %s%n",
                    name, pipeline.getLocation());
                throw new ShaderCompileException("Unable to find shader defined uniform (" + name + ")");
            }
            if (!entries.stream().noneMatch(e -> e.type() == Dx12BindGroupEntry.Type.UNIFORM_BUFFER
                && e.name().equals(name))) continue;
            entries.add(new Dx12BindGroupEntry(Dx12BindGroupEntry.Type.UNIFORM_BUFFER, name, null));
        }
        for (Dx12IntermediaryShaderModule.SpvSampler sampler : shader.samplers()) {
            String name = sampler.name();
            uniformDescription = BindGroupLayout.flattenUniforms(pipeline.getBindGroupLayouts()).stream()
                .filter(d -> d.name().equals(name)).findFirst();
            UniformType uniformType = uniformDescription.map(BindGroupLayout.UniformDescription::type)
                .orElse(null);
            if (uniformType == UniformType.TEXEL_BUFFER) {
                if (sampler.dimensions() != 5) {
                    System.err.printf("[dx12-java] addToBindGroup: UTB '%s' in %s has dim %d (expected 5)%n",
                        name, pipeline.getLocation(), sampler.dimensions());
                    throw new ShaderCompileException("UTB (" + name + ") must have type of SpvDimBuffer");
                }
                if (!entries.stream().noneMatch(e -> e.type() == Dx12BindGroupEntry.Type.TEXEL_BUFFER
                    && e.name().equals(name))) continue;
                entries.add(new Dx12BindGroupEntry(Dx12BindGroupEntry.Type.TEXEL_BUFFER, name,
                    uniformDescription.get().gpuFormat()));
                continue;
            }
            if (uniformType != UniformType.COMBINED_IMAGE_SAMPLER
                && uniformType != UniformType.INPUT_ATTACHMENT) {
                System.err.printf("[dx12-java] addToBindGroup: sampler '%s' not found in %s%n",
                    name, pipeline.getLocation());
                throw new ShaderCompileException("Unable to find shader defined uniform (" + name + ")");
            }
            if (sampler.dimensions() != 1 && sampler.dimensions() != 3) {
                System.err.printf("[dx12-java] addToBindGroup: sampled texture '%s' in %s has dim %d (expected 1 or 3)%n",
                    name, pipeline.getLocation(), sampler.dimensions());
                throw new ShaderCompileException(
                    "Sampled texture (" + name + ") must have type of SpvDim2D or SpvDimCube");
            }
            if (!entries.stream().noneMatch(e -> e.type() == Dx12BindGroupEntry.Type.SAMPLED_IMAGE
                && e.name().equals(name))) continue;
            entries.add(new Dx12BindGroupEntry(Dx12BindGroupEntry.Type.SAMPLED_IMAGE, name, null));
        }
    }

    /** 精确匹配含嵌套花括号（for/条件块等）的 frag_main 函数体并替换为纯绿色输出 */
    private static String stripFragMainAndReplace(String hlsl) {
        String[] lines = hlsl.split("\n", -1);
        StringBuilder sb = new StringBuilder();
        int i = 0;
        while (i < lines.length) {
            String trimmed = lines[i].trim();
            // 匹配 "void frag_main()" 这一行（可能有空白字符），spvc 输出的 { 可能在下一行
            if (trimmed.matches("void\\s+frag_main\\(\\).*")) {
                // 从当前行开始统计括号
                int braceCount = 0;
                for (char c : lines[i].toCharArray()) {
                    if (c == '{') braceCount++;
                    else if (c == '}') braceCount--;
                }
                // 如果当前行没有开括号，继续读下一行直到找到 {
                while (braceCount <= 0 && i + 1 < lines.length) {
                    i++;
                    for (char c : lines[i].toCharArray()) {
                        if (c == '{') braceCount++;
                        else if (c == '}') braceCount--;
                    }
                }
                sb.append("void frag_main() { fragColor = float4(0.0, 1.0, 0.0, 1.0); }\n");
                i++;
                // 继续读行直到平衡所有括号
                while (i < lines.length && braceCount > 0) {
                    for (char c : lines[i].toCharArray()) {
                        if (c == '{') braceCount++;
                        else if (c == '}') braceCount--;
                    }
                    i++;
                }
                continue;
            }
            sb.append(lines[i]).append('\n');
            i++;
        }
        return sb.toString();
    }

    /** 同 stripFragMainAndReplace，但输出纯白色（用于诊断 mojang_logo 管线）。 */
    private static String stripFragMainAndWhite(String hlsl) {
        return stripFragMainWithColor(hlsl, "1.0, 1.0, 1.0, 1.0");
    }

    /** 同 stripFragMainAndWhite，但输出恒定灰度（用于诊断主世界合成/呈现链路是否压暗中灰）。 */
    private static String stripFragMainAndGray(String hlsl, float gray) {
        String c = String.format(java.util.Locale.ROOT, "%.4f", gray);
        return stripFragMainWithColor(hlsl, c + ", " + c + ", " + c + ", 1.0");
    }
    /** 通用：把 spvc 生成的 frag_main 函数体替换为输出指定颜色常量。 */
    private static String stripFragMainWithColor(String hlsl, String colorExpr) {
        String[] lines = hlsl.split("\n", -1);
        StringBuilder sb = new StringBuilder();
        int i = 0;
        while (i < lines.length) {
            String trimmed = lines[i].trim();
            if (trimmed.matches("void\\s+frag_main\\(\\).*")) {
                int braceCount = 0;
                for (char c : lines[i].toCharArray()) {
                    if (c == '{') braceCount++;
                    else if (c == '}') braceCount--;
                }
                while (braceCount <= 0 && i + 1 < lines.length) {
                    i++;
                    for (char c : lines[i].toCharArray()) {
                        if (c == '{') braceCount++;
                        else if (c == '}') braceCount--;
                    }
                }
                sb.append("void frag_main() { fragColor = float4(").append(colorExpr).append("); }\n");
                i++;
                while (i < lines.length && braceCount > 0) {
                    for (char c : lines[i].toCharArray()) {
                        if (c == '{') braceCount++;
                        else if (c == '}') braceCount--;
                    }
                    i++;
                }
                continue;
            }
            sb.append(lines[i]).append('\n');
            i++;
        }
        return sb.toString();
    }
}
