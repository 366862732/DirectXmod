package com.xgdt.dx12.dx12;

import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.pipeline.BindGroupLayout;
import com.mojang.renderpearl.api.pipeline.CompiledRenderPipeline;
import com.mojang.renderpearl.api.pipeline.UniformType;
import com.mojang.renderpearl.backend.api.BackendRenderPipeline;
import com.mojang.blaze3d.pipeline.RenderPipeline;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import net.fabricmc.api.EnvType;
import net.fabricmc.api.Environment;
import org.jspecify.annotations.Nullable;

/**
 * DX12 编译后的渲染管线：持有一条管线对应的原生 {@code Dx12Pipeline*}（已含
 * D3DCompile 字节码 + root signature + PSO）。
 *
 * <p>26.4 起原版先由 {@code PipelineBuilder} 把 GLSL 编成 SPIR-V，再调用
 * {@link com.mojang.renderpearl.api.device.GpuDevice#compilePipeline} 交给后端；
 * 因此本类同时支持两种来源：
 * <ul>
 *   <li>{@link CompiledRenderPipeline.CreateInfo}（正常游戏路径）；</li>
 *   <li>旧的 {@link RenderPipeline} + {@link com.mojang.blaze3d.pipeline.ShaderSource}
 *       路径（仅 DX12 后端自检使用）。</li>
 * </ul>
 */
@Environment(EnvType.CLIENT)
public final class Dx12CompiledRenderPipeline
    implements CompiledRenderPipeline, BackendRenderPipeline, AutoCloseable {
    /** Synthetic UBO binding used to carry SPIR-V push constants into HLSL. */
    public static final String PUSH_CONSTANT_BINDING = "__gl4dx12_push_constants";
    private final @Nullable RenderPipeline info;
    private final CompiledRenderPipeline.@Nullable CreateInfo createInfo;
    private final String name;
    private final long handle;                 // native Dx12Pipeline*
    private final Dx12IntermediaryShaderModule vertexShader;  // 用于 buildBindings() 推导
    private final Dx12IntermediaryShaderModule fragmentShader; // 用于 buildBindings() 推导
    private final String vertexHlsl;
    private final String fragmentHlsl;
    /** P59：bindings 在管线生命周期内恒定，缓存以避免每帧重复构建（含 stream/集合分配）。 */
    private volatile @Nullable List<Dx12BindGroupEntry> cachedBindings;
    private volatile boolean closed;
    /** 由 Dx12Device 标记：该管线是 GUI 离屏 pass 的 flipY 变体。 */
    boolean flipYVariant = false;

    /** 旧路径：由 DX12 后端自己完成 GLSL -> SPIR-V -> HLSL 编译（自检用）。 */
    public Dx12CompiledRenderPipeline(RenderPipeline info, long handle,
        Dx12IntermediaryShaderModule vertexShader,
        Dx12IntermediaryShaderModule fragmentShader,
        String vertexHlsl, String fragmentHlsl) {
        this.info = info;
        this.createInfo = null;
        this.name = info.getLocation().toString();
        this.handle = handle;
        this.vertexShader = vertexShader;
        this.fragmentShader = fragmentShader;
        this.vertexHlsl = vertexHlsl;
        this.fragmentHlsl = fragmentHlsl;
    }

    /** 26.4 正常路径：SPIR-V 已由原版前端编译好，这里只负责后端 PSO。 */
    public Dx12CompiledRenderPipeline(CompiledRenderPipeline.CreateInfo createInfo, long handle,
        Dx12IntermediaryShaderModule vertexShader,
        Dx12IntermediaryShaderModule fragmentShader,
        String vertexHlsl, String fragmentHlsl) {
        this.info = null;
        this.createInfo = createInfo;
        this.name = createInfo.name();
        this.handle = handle;
        this.vertexShader = vertexShader;
        this.fragmentShader = fragmentShader;
        this.vertexHlsl = vertexHlsl;
        this.fragmentHlsl = fragmentHlsl;
    }

    public @Nullable RenderPipeline info() {
        return this.info;
    }

    public CompiledRenderPipeline.@Nullable CreateInfo createInfo() {
        return this.createInfo;
    }

    /** 已解析的 SPIR-V 模块，供 flipY 变体复用（SpvModule 字节此时可能已失效）。 */
    Dx12IntermediaryShaderModule vertexShaderModule() {
        return this.vertexShader;
    }

    Dx12IntermediaryShaderModule fragmentShaderModule() {
        return this.fragmentShader;
    }

    /** 管线 location / name（日志、诊断用，永远非空）。 */
    public String name() {
        return this.name;
    }

    public long handle() {
        return this.handle;
    }

    public boolean hasDepth() {
        return this.info != null
            ? this.info.getDepthStencilState() != null
            : this.createInfo != null && this.createInfo.depthStencilState() != null;
    }

    /** 管线是否声明了深度附件（不是 pass 是否有深度附件）。 */
    public int vertexStride(int slot) {
        if (this.info != null) {
            List<com.mojang.blaze3d.vertex.VertexFormat> bindings = this.info.getVertexFormatBindings();
            if (slot >= 0 && slot < bindings.size() && bindings.get(slot) != null) {
                return bindings.get(slot).getVertexSize();
            }
            return 0;
        }
        if (this.createInfo != null) {
            for (CompiledRenderPipeline.CreateInfo.VertexBuffer buffer : this.createInfo.vertexBuffers()) {
                if (buffer.bufferSlot() == slot) {
                    return buffer.stride();
                }
            }
        }
        return 0;
    }

    /**
     * 26.4 的颜色目标格式在 RenderPassLayout 上，不在 ColorTargetState 里。
     * 旧自检路径没有 layout，按主窗口/图集最常用的 RGBA8 处理。
     */
    public GpuFormat colorFormat(int index) {
        if (this.createInfo != null) {
            var subpass = this.createInfo.subpass();
            if (subpass != null) {
                var formats = subpass.renderPassLayout().attachmentFormats();
                var colors = subpass.colorAttachments();
                if (index >= 0 && index < colors.size()) {
                    int attachment = colors.getByte(index);
                    if (attachment >= 0 && attachment < formats.size()) {
                        return formats.get(attachment);
                    }
                }
            }
        }
        return GpuFormat.RGBA8_UNORM;
    }

    public List<com.mojang.renderpearl.api.pipeline.ColorTargetState> colorTargetStates() {
        if (this.info != null) {
            return this.info.getColorTargetStates();
        }
        return this.createInfo != null ? this.createInfo.colorTargetStates() : List.of();
    }

    /**
     * 从管线声明的绑定推导条目列表，逻辑镜像
     * {@link Dx12ShaderCompiler#addToBindGroup}。
     */
    public List<Dx12BindGroupEntry> buildBindings() {
        List<Dx12BindGroupEntry> cached = this.cachedBindings;
        if (cached != null) {
            return cached;
        }
        List<Dx12BindGroupEntry> entries;
        if (this.createInfo != null) {
            entries = buildBindingsFromCreateInfo(this.createInfo);
        } else {
            entries = buildBindingsFromRenderPipeline(this.info, this.vertexShader, this.fragmentShader);
        }
        List<Dx12BindGroupEntry> result = List.copyOf(entries);
        this.cachedBindings = result;
        return result;
    }

    /** 新路径：CreateInfo uniforms 已经是最终 binding 顺序。 */
    private static List<Dx12BindGroupEntry> buildBindingsFromCreateInfo(
        CompiledRenderPipeline.CreateInfo createInfo) {
        List<Dx12BindGroupEntry> entries = new ArrayList<>();
        List<CompiledRenderPipeline.CreateInfo.Uniform> uniforms =
            new ArrayList<>(createInfo.uniforms());
        uniforms.sort(java.util.Comparator.comparingInt(
            CompiledRenderPipeline.CreateInfo.Uniform::binding));
        for (CompiledRenderPipeline.CreateInfo.Uniform uniform : uniforms) {
            Dx12BindGroupEntry.Type type = switch (uniform.type()) {
                case UNIFORM_BUFFER -> Dx12BindGroupEntry.Type.UNIFORM_BUFFER;
                case TEXEL_BUFFER -> Dx12BindGroupEntry.Type.TEXEL_BUFFER;
                default -> Dx12BindGroupEntry.Type.SAMPLED_IMAGE;
            };
            entries.add(new Dx12BindGroupEntry(type, uniform.name(),
                type == Dx12BindGroupEntry.Type.TEXEL_BUFFER ? uniform.gpuFormat() : null));
        }
        if (createInfo.pushConstantsSize() > 0) {
            entries.add(new Dx12BindGroupEntry(Dx12BindGroupEntry.Type.UNIFORM_BUFFER,
                PUSH_CONSTANT_BINDING, null));
        }
        return entries;
    }

    /** 旧自检路径：从 RenderPipeline 的 BindGroupLayout + shader modules 推导。 */
    private static List<Dx12BindGroupEntry> buildBindingsFromRenderPipeline(
        @Nullable RenderPipeline info, Dx12IntermediaryShaderModule vertexShader,
        Dx12IntermediaryShaderModule fragmentShader) {
        if (info == null) {
            return List.of();
        }
        List<BindGroupLayout.UniformDescription> allUniforms =
            BindGroupLayout.flattenUniforms(info.getBindGroupLayouts());
        Set<String> allNames = new HashSet<>();
        allUniforms.forEach(u -> allNames.add(u.name()));

        List<Dx12BindGroupEntry> entries = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (Dx12IntermediaryShaderModule shader : List.of(vertexShader, fragmentShader)) {
            for (Dx12IntermediaryShaderModule.SpvUniformBuffer buf : shader.uniformBuffers()) {
                String name = buf.name();
                if (!allNames.contains(name) || !seen.add(name)) continue;
                entries.add(new Dx12BindGroupEntry(Dx12BindGroupEntry.Type.UNIFORM_BUFFER, name, null));
            }
            for (Dx12IntermediaryShaderModule.SpvSampler sampler : shader.samplers()) {
                String name = sampler.name();
                if (!allNames.contains(name) || !seen.add(name)) continue;
                BindGroupLayout.UniformDescription desc = allUniforms.stream()
                    .filter(d -> d.name().equals(name)).findFirst().orElse(null);
                if (desc != null && desc.type() == UniformType.TEXEL_BUFFER) {
                    entries.add(new Dx12BindGroupEntry(Dx12BindGroupEntry.Type.TEXEL_BUFFER, name,
                        desc.gpuFormat()));
                } else {
                    entries.add(new Dx12BindGroupEntry(Dx12BindGroupEntry.Type.SAMPLED_IMAGE, name, null));
                }
            }
        }
        if (info.pushConstantSize() > 0) {
            entries.add(new Dx12BindGroupEntry(Dx12BindGroupEntry.Type.UNIFORM_BUFFER,
                PUSH_CONSTANT_BINDING, null));
        }
        return entries;
    }

    /** 前端 setUniform(int, ...) 传的是 uniform 的 binding 编号，不是列表下标。 */
    public @Nullable String uniformName(int binding) {
        if (this.createInfo != null) {
            for (CompiledRenderPipeline.CreateInfo.Uniform uniform : this.createInfo.uniforms()) {
                if (uniform.binding() == binding) {
                    return uniform.name();
                }
            }
            return null;
        }
        List<Dx12BindGroupEntry> bindings = this.buildBindings();
        return binding >= 0 && binding < bindings.size() ? bindings.get(binding).name() : null;
    }

    public boolean isValid() {
        return this.handle != 0;
    }

    @Override
    public boolean isClosed() {
        return this.closed;
    }

    @Override
    public void close() {
        if (this.closed) {
            return;
        }
        this.closed = true;
        if (this.handle != 0) {
            Dx12Native.dx12DestroyPipeline(this.handle);
        }
    }
}
