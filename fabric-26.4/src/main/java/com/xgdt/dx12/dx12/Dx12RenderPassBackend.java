package com.xgdt.dx12.dx12;

import com.mojang.renderpearl.api.pipeline.IndexType;
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import com.mojang.blaze3d.pipeline.RenderPipeline;
import com.mojang.renderpearl.api.commands.GpuQueryPool;
import com.mojang.renderpearl.api.commands.RenderPass;
import com.mojang.renderpearl.api.commands.RenderPass.RenderArea;
import com.mojang.renderpearl.backend.api.BackendRenderPipeline;
import com.mojang.renderpearl.backend.api.RenderPassBackend;
import com.mojang.renderpearl.frontend.FrontendRenderPipeline;
import com.mojang.renderpearl.api.textures.GpuSampler;
import com.mojang.renderpearl.api.textures.GpuTexture;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import java.nio.IntBuffer;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BiConsumer;
import java.util.function.Supplier;
import net.fabricmc.api.EnvType;
import net.fabricmc.api.Environment;
import org.jspecify.annotations.Nullable;
import org.lwjgl.PointerBuffer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * D3D12 render pass backend（P6 draw 全链路）。
 *
 * 镜像官方 {@code VulkanRenderPass}：uniform/texture 暂存在本类 map 中，draw
 * 前按需 push 到原生瞬时描述符堆（{@link #pushDescriptors()}）；setPipeline
 * 绑定 withDepth/withoutDepth PSO；顶点/索引缓冲与 draw 命令直接下发 native。
 */
@Environment(EnvType.CLIENT)
public class Dx12RenderPassBackend implements RenderPassBackend {
    private static final Logger LOGGER = LoggerFactory.getLogger("gl4dx12");

    private static final int USAGE_VERTEX = 0x20;
    private static final int USAGE_INDEX = 0x40;
    private static final int USAGE_UNIFORM = 0x80;
    private static final int USAGE_UNIFORM_TEXEL_BUFFER = 0x100;

    /** DEBUG: true 时强制所有 pass 使用 withoutDepth PSO（禁用深度测试/写入），用于排查黑屏是否由深度问题导致。 */
    private static final boolean DEBUG_DISABLE_DEPTH_TEST = false;

    private final @Nullable Dx12Device device;
    private final long ctx;
    private final @Nullable RenderArea renderArea;
    private final int outputWidth;
    private final int outputHeight;
    private final boolean hasDepth;
    /** P27：本 pass 的 color[0] 纹理 native handle（用于图集合成后 dump 验证）。 */
    private final long colorTargetHandle;
    /** P31：是否使用 shader Y-flip 变体管线（GUI 离屏 pass，由 CommandEncoder 根据 texture usage 判断）。 */
    private final boolean flipY;
    private int pushedDebugGroups = 0;

    private @Nullable Dx12CompiledRenderPipeline pipeline;
    /**
     * 延迟解析 stride 的顶点缓冲槽位。
     *
     * <p>RenderPearl 的 {@code RenderPass.setVertexBuffer} 允许在 {@code setPipeline}
     * 之前调用（Vulkan 后端直接 {@code vkCmdBindVertexBuffers}，顶点步长在绘制时由
     * 管线决定；Distant Horizons 的 Blaze3D 渲染器正是先 setVertexBuffer 再
     * setPipeline）。D3D12 的 {@code IASetVertexBuffers} 必须在绑定时提供 stride，
     * 因此这里缓存已绑定的顶点缓冲，等管线确定后再下发 native。
     */
    private final GpuBufferSlice[] vertexBuffers = new GpuBufferSlice[16];
    private boolean anyDescriptorDirty = false;
    private IndexType indexType = IndexType.INT;
    private @Nullable GpuBufferSlice pushConstantSlice;
    private final Map<String, GpuBufferSlice> uniforms = new HashMap<>();
    private final Map<String, TextureViewAndSampler> textures = new HashMap<>();
    private static final Set<String> warnedFallbackUniforms = ConcurrentHashMap.newKeySet();
    /** P22：帧计数，用于每帧打印一次 DynamicTransforms offset 诊断（确认 ring buffer rotate 生效）。 */
    private int frameCount = 0;

    private record TextureViewAndSampler(Dx12GpuTextureView view,
        @Nullable Dx12GpuSampler sampler) {
    }

    public Dx12RenderPassBackend(@Nullable Dx12Device device, long ctx,
        @Nullable RenderArea renderArea, int outputWidth, int outputHeight,
        boolean hasDepth, long colorTargetHandle, boolean flipY) {
        this.device = device;
        this.ctx = ctx;
        this.renderArea = renderArea;
        this.outputWidth = outputWidth;
        this.outputHeight = outputHeight;
        this.hasDepth = hasDepth;
        this.colorTargetHandle = colorTargetHandle;
        this.flipY = flipY;
    }

    /** P27：当前管线的 location 字符串（如 minecraft:pipeline/animate_sprite_blit）。 */
    @Nullable
    public String pipelineLocation() {
        Dx12CompiledRenderPipeline p = this.pipeline;
        return p == null ? null : p.name();
    }

    /** P27：本 pass 的 color[0] 纹理 native handle。 */
    public long colorTargetHandle() {
        return this.colorTargetHandle;
    }

    public boolean hasDepth() {
        return this.hasDepth;
    }

    /** P27：本 pass 的渲染输出尺寸（用于 dump tag 区分不同图集）。 */
    public int outputWidth() {
        return this.outputWidth;
    }

    public int outputHeight() {
        return this.outputHeight;
    }

    /** P27：本 pass 的 renderArea 目标区域（图集 blit 时为 sprite 在图集中的位置）。 */
    public int areaX() {
        return this.renderArea != null ? this.renderArea.x() : 0;
    }

    public int areaY() {
        return this.renderArea != null ? this.renderArea.y() : 0;
    }

    public int areaWidth() {
        return this.renderArea != null ? this.renderArea.width() : this.outputWidth;
    }

    public int areaHeight() {
        return this.renderArea != null ? this.renderArea.height() : this.outputHeight;
    }

    @Override
    public void nextSubpass() {
        // DX12 后端目前每条管线只使用 subpass 0；layout 的子 pass 由前端保证一致。
    }

    @Override
    public void pushConstants(java.nio.ByteBuffer data) {
        if (data == null || data.remaining() <= 0) {
            return;
        }
        int len = data.remaining();
        int size = Math.max(256, (len + 15) & ~15);
        byte[] bytes = new byte[len];
        data.duplicate().get(bytes);
        Dx12Device dev = this.device != null ? this.device : Dx12Device.current();
        if (dev == null) {
            return;
        }
        Dx12CommandEncoderBackend encoder = dev.dx12Encoder();
        encoder.dx12EnsureOpen();
        try (GpuBufferSlice.MappedView view = encoder.dx12TransientMemory()
            .allocateGpuMapped(size, 256L, GpuBuffer.USAGE_UNIFORM, 256L, 16L)) {
            view.data().put(bytes);
            this.pushConstantSlice = view.slice();
        }
        this.anyDescriptorDirty = true;
    }

    @Override
    public void setViewport(int x, int y, int width, int height) {
        // D3D12 的 viewport 在全屏 pass 内固定为输出区域，当前不需要逐 draw 变更。
    }

    @Override
    public void pushDebugGroup(Supplier<String> label) {
        this.pushedDebugGroups++;
    }

    @Override
    public void popDebugGroup() {
        this.pushedDebugGroups--;
    }

    @Override
    public void writeTimestamp(GpuQueryPool pool, int index) {
        Dx12Native.dx12WriteTimestamp(this.ctx,
            ((Dx12GpuQueryPool) pool).nativeHandle(), index);
    }

    // -----------------------------------------------------------------------
    // Pipeline + descriptors
    // -----------------------------------------------------------------------

    @Override
    public void setPipeline(BackendRenderPipeline pipeline) {
        if (!(pipeline instanceof Dx12CompiledRenderPipeline compiled) || !compiled.isValid()) {
            throw new IllegalStateException(
                "Pipeline " + (pipeline == null ? "null" : pipeline.getClass().getName())
                    + " is not a valid D3D12 pipeline");
        }
        // GUI 离屏物品图集/PIP pass：前端传入的是通用管线，需改用 flipY 变体
        // （顶点 shader 注入 Y 翻转，并修正 item_cutout 深度测试/剔除）。
        if (this.flipY) {
            Dx12Device dev = this.device != null ? this.device : Dx12Device.current();
            if (dev != null) {
                compiled = dev.getOrCompileFlipYVariant(compiled);
            }
        }
        this.pipeline = compiled;
        this.anyDescriptorDirty = true;
        // P22：desc.hasDepth 来自渲染 pass（是否有 depth attachment），但 PSO 变体选择
        // 应基于管线本身是否有 DepthStencilState。GUI 管线没有 depthStencilState，
        // 即使 pass 有 depth attachment 也不该启用深度测试（否则 withDepth PSO 的
        // GREATER_EQUAL 测试会丢弃所有 fragment → 黑屏）。
        boolean pipelineHasDepth = compiled.hasDepth();
        boolean useDepth = this.hasDepth && pipelineHasDepth;
        boolean ok = Dx12Native.dx12SetPipeline(this.ctx, compiled.handle(), useDepth);
        // P29：诊断打印仅在 DX12_LOG_VERBOSE=1 时输出，避免每帧同步 I/O。
        if (Dx12Native.LOG_VERBOSE) {
            System.err.println("[dx12-java] setPipeline: " + compiled.name()
                    + " pso=" + Long.toHexString(compiled.handle())
                    + " passHasDepth=" + this.hasDepth + " pipelineHasDepth=" + pipelineHasDepth
                    + " useDepth=" + useDepth + " ok=" + ok);
        }
        if (!ok) {
            throw new IllegalStateException("dx12SetPipeline failed for " + compiled.name());
        }
        // setPipeline 之前绑定的顶点缓冲现在才能按本管线的顶点格式解析 stride。
        for (int slot = 0; slot < this.vertexBuffers.length; slot++) {
            GpuBufferSlice vb = this.vertexBuffers[slot];
            if (vb != null) {
                applyVertexBuffer(slot, vb, compiled);
            }
        }
    }

    public void bindTexture(String name, @Nullable GpuTextureView textureView,
        @Nullable GpuSampler sampler) {
        if (textureView == null) {
            this.textures.remove(name);
            return;
        }
        this.textures.put(name, new TextureViewAndSampler(
            (Dx12GpuTextureView) textureView,
            sampler == null ? null : (Dx12GpuSampler) sampler));
        this.anyDescriptorDirty = true;
    }

    /** 26.4 前端按 uniform 索引下发绑定。 */
    @Override
    public void setUniform(int index, Object value) {
        Dx12CompiledRenderPipeline p = this.pipeline;
        String name = p == null ? null : p.uniformName(index);
        if (name == null) {
            throw new IllegalStateException("setUniform(" + index + ") before setPipeline");
        }
        if (value instanceof GpuBufferSlice slice) {
            this.setUniform(name, slice);
        } else if (value instanceof GpuBuffer buffer) {
            this.setUniform(name, buffer.slice());
        } else if (value instanceof com.mojang.renderpearl.util.TextureViewAndSampler texture) {
            this.bindTexture(name, texture.view(), texture.sampler());
        } else if (value instanceof GpuTextureView view) {
            this.bindTexture(name, view, null);
        } else {
            throw new IllegalArgumentException("Unsupported uniform value: "
                + (value == null ? "null" : value.getClass().getName()));
        }
    }

    public void setUniform(String name, GpuBuffer value) {
        this.uniforms.put(name, value.slice());
        this.anyDescriptorDirty = true;
    }

    public void setUniform(String name, GpuBufferSlice value) {
        // P22 诊断：检查 uniform 数据是否含 NaN/Inf（投影矩阵等异常值会污染着色器）。
        // P29：每帧多次 GPU buffer map + 扫描开销大，仅在 DX12_LOG_VERBOSE=1 时执行。
        if (Dx12Native.LOG_VERBOSE && value != null && value.length() >= 4) {
            try (GpuBufferSlice.MappedView mv = value.buffer().map(value.offset(),
                    Math.min(value.length(), 64L), true, false)) {
                java.nio.FloatBuffer fb = mv.data().order(java.nio.ByteOrder.LITTLE_ENDIAN).asFloatBuffer();
                int limit = (int) Math.min(fb.remaining(), 16);
                for (int i = 0; i < limit; i++) {
                    if (fb.hasRemaining()) {
                        float fv = fb.get();
                        if (Float.isNaN(fv) || Float.isInfinite(fv)) {
                            long bufId = (value.buffer() instanceof Dx12GpuBuffer b)
                                ? b.handle() : 0L;
                            System.err.printf(
                                "[dx12-java] NaN uniform '%s' buf=%x idx=%d val=%s%n",
                                name, bufId, i,
                                Float.isNaN(fv) ? "NaN" : "Inf");
                            System.err.flush();
                        }
                    }
                }
            } catch (Exception e) {
                // map 失败（如 READONLY buffer）时忽略
            }
        }
        this.uniforms.put(name, value);
        this.anyDescriptorDirty = true;
    }

    /** 镜像官方 pushDescriptors：把当前 uniform/texture 写入原生瞬时描述符堆并绑定 root table。 */
    private void pushDescriptors() {
        if (!this.anyDescriptorDirty) {
            return;
        }
        this.anyDescriptorDirty = false;
        // P22：每进入一次 pushDescriptors 视为一帧的新绘制批次
        this.frameCount++;
        Dx12CompiledRenderPipeline pipeline = this.pipeline;
        if (pipeline == null || !pipeline.isValid()) {
            LOGGER.warn("pushDescriptors: SKIP (pipeline null or invalid)");
            return;
        }
        List<Dx12BindGroupEntry> bindings = pipeline.buildBindings();
        int count = bindings.size();
        if (count == 0) {
            LOGGER.warn("pushDescriptors: SKIP (0 bindings)");
            return;
        }
        // P16 诊断：首帧打印 binding 名称列表（P29：仅 verbose 模式输出）
        if (Dx12Native.LOG_VERBOSE && System.err instanceof java.io.PrintStream) {
            StringBuilder sb = new StringBuilder("[dx12-java] pushDesc pipeline=")
                .append(pipeline.name()).append(" count=").append(count);
            for (int i = 0; i < count && i < 8; i++) {
                sb.append(" [").append(i).append("=").append(bindings.get(i).type())
                    .append(":").append(bindings.get(i).name()).append("]");
            }
            System.err.println(sb);
            System.err.flush();
        }
        int[] types = new int[count];
        long[] buffers = new long[count];
        long[] offsets = new long[count];
        long[] lengths = new long[count];
        int[] texelFormats = new int[count];
        long[] views = new long[count];
        for (int i = 0; i < count; i++) {
            Dx12BindGroupEntry entry = bindings.get(i);
            switch (entry.type()) {
                case UNIFORM_BUFFER -> {
                    GpuBufferSlice value;
                    if (Dx12CompiledRenderPipeline.PUSH_CONSTANT_BINDING.equals(entry.name())) {
                        value = this.pushConstantSlice;
                        if (value == null) {
                            Dx12Device dev = this.device != null ? this.device : Dx12Device.current();
                            Dx12CommandEncoderBackend enc = dev.dx12Encoder();
                            enc.dx12EnsureOpen();
                            try (GpuBufferSlice.MappedView view = enc.dx12TransientMemory()
                                .allocateGpuMapped(256, 256L, GpuBuffer.USAGE_UNIFORM, 256L, 16L)) {
                                view.data().put(new byte[256]);
                                value = view.slice();
                            }
                            this.pushConstantSlice = value;
                        }
                    } else {
                        value = uniformOrDefault(entry.name());
                    }
                    GpuBuffer buffer = value.buffer();
                    types[i] = 0;
                    buffers[i] = ((Dx12GpuBuffer) buffer).handle();
                    offsets[i] = value.offset();
                    lengths[i] = Math.max(256L, value.length());
                    // P20：诊断 binding 的 buffer 句柄、offset 和长度（P29：仅 verbose）
                    // P22：打印 DynamicTransforms 的 offset，验证 ring buffer rotate 是否生效
                    if (Dx12Native.LOG_VERBOSE && System.err instanceof java.io.PrintStream) {
                        System.err.printf("[dx12-java] pushDesc binding[%d]: name=%s type=UNIFORM buf=%x off=%d len=%d heapType=?%n",
                            i, entry.name(), buffers[i], (int)offsets[i], (int)lengths[i]);
                        if ("DynamicTransforms".equals(entry.name())) {
                            System.err.printf("[dx12-java] pushDesc DynamicTransforms: frame=%d off=%d buf=%x%n",
                                frameCount, (int)offsets[i], buffers[i]);
                        }
                        System.err.flush();
                    }
                }
                case SAMPLED_IMAGE -> {
                    TextureViewAndSampler texture = this.textures.get(entry.name());
                    if (texture == null) {
                        throw new IllegalStateException("Texture '" + entry.name() + "' was not bound before draw");
                    }
                    if (texture.view().isClosed()) {
                        throw new IllegalStateException("Texture '" + entry.name() + "' is closed");
                    }
                    types[i] = 1;
                    views[i] = texture.view().handle();
                    // P22：打印 Sampler0 view handle，验证纹理视图是否正常传递（P29：仅 verbose）
                    if (Dx12Native.LOG_VERBOSE && "Sampler0".equals(entry.name())
                        && System.err instanceof java.io.PrintStream) {
                        GpuTexture tex = texture.view().texture();
                        System.err.printf("[dx12-java] pushDesc Sampler0: frame=%d view=%x closed=%b fmt=%s w=%d h=%d%n",
                            frameCount, views[i], texture.view().isClosed(),
                            tex.getFormat(), tex.getWidth(0), tex.getHeight(0));
                        System.err.flush();
                    }
                }
                case TEXEL_BUFFER -> {
                    GpuBufferSlice value = requireUniform(entry.name());
                    GpuBuffer buffer = value.buffer();
                    types[i] = 2;
                    buffers[i] = ((Dx12GpuBuffer) buffer).handle();
                    offsets[i] = value.offset();
                    lengths[i] = value.length();
                    texelFormats[i] = entry.texelBufferFormat().ordinal();
                }
            }
        }
        if (!Dx12Native.dx12PushDescriptors(this.ctx, types, buffers, offsets, lengths, texelFormats, views)) {
            throw new IllegalStateException("dx12PushDescriptors failed");
        }
    }

    private GpuBufferSlice requireUniform(String name) {
        GpuBufferSlice value = this.uniforms.get(name);
        if (value == null) {
            throw new IllegalStateException("Uniform '" + name + "' was not set before draw");
        }
        GpuBuffer buffer = value.buffer();
        if (buffer.isClosed()) {
            throw new IllegalStateException("Uniform '" + name + "' buffer is closed");
        }
        return value;
    }

    /**
     * Uniform buffers with a compatibility fallback.
     *
     * <p>Caxton supplies its {@code UnitRangeU} uniform from a mixin injected
     * into vanilla {@code GuiRenderer.executeDraw}. FancyMenu replaces that
     * draw path with its own copy, bypassing the injection. Resolve Caxton's
     * real page buffer from the bound {@code Sampler0} texture when possible;
     * otherwise bind a zero UBO instead of crashing the render frame.
     */
    private GpuBufferSlice uniformOrDefault(String name) {
        GpuBufferSlice value = this.uniforms.get(name);
        if (value != null) {
            if (value.buffer().isClosed()) {
                throw new IllegalStateException("Uniform '" + name + "' buffer is closed");
            }
            return value;
        }
        if ("UnitRangeU".equals(name)) {
            TextureViewAndSampler sampler0 = this.textures.get("Sampler0");
            if (sampler0 != null && !sampler0.view().isClosed()) {
                GpuBufferSlice caxton = Dx12CaxtonCompat.unitRangeFor(sampler0.view().texture());
                if (caxton != null && !caxton.buffer().isClosed()) {
                    return caxton;
                }
            }
        }
        if (warnedFallbackUniforms.add(name)) {
            LOGGER.warn("DX12: uniform '{}' was not set before draw; binding zero fallback",
                name);
        }
        Dx12Device dev = this.device != null ? this.device : Dx12Device.current();
        if (dev == null) {
            throw new IllegalStateException("Uniform '" + name + "' was not set before draw");
        }
        return dev.zeroUniformSlice();
    }

    // -----------------------------------------------------------------------
    // Scissor
    // -----------------------------------------------------------------------

    @Override
    public void enableScissor(int x, int y, int width, int height) {
        // RenderPass.enableScissor 沿用经典 OpenGL 约定：原点在左下角、Y 轴向上。
        // 调用方（GuiRenderer / GuiItemAtlas / RenderType 的 scissorState）传入的 y 已按
        // 该约定做过「GUI 自顶向下 → 自底向上」转换（如 window.height - bottom）。
        //
        // 而 D3D12 的 RSSetScissorRects 使用左上角原点、Y 轴向下，两者恰好互为垂直镜像，
        // 故此处必须再翻转一次（outputHeight - y - height）才能落到 D3D12 坐标系。
        // 若原样直通，裁剪区会沿屏幕中线镜像：列表项被上移裁剪（选中框缺上边框、首行文字
        // 被切），表现为「标签整体上移」。
        //
        // P31b：离屏图集 pass（flipY=true）例外——该 pass 的顶点已在 shader 里做过
        // gl_Position.y 取反，内容本身就被绘制到「垂直镜像」的位置，因此 scissor 必须
        // 与原样 GL 坐标保持一致，不能再翻转一次。GuiItemAtlas 的逐槽位 scissor 就是
        // 这种情况：若此处再翻转，16×16 的槽位裁剪区会与镜像后的绘制内容错开
        // （实测物品图集整张为空 → 创造模式物品栏所有格子无图标）。
        // 同理，GuiItemAtlas 的槽位 clear 区域在 native 侧也是原样直通，与此一致。
        int scissorY = this.flipY ? y : this.outputHeight - y - height;
        if (!Dx12Native.dx12SetScissor(this.ctx, x, scissorY, width, height)) {
            LOGGER.error("dx12SetScissor failed ({} {} {} {})", x, scissorY, width, height);
        }
    }

    @Override
    public void disableScissor() {
        RenderArea area = this.renderArea;
        if (area != null) {
            this.enableScissor(area.x(), area.y(), area.width(), area.height());
        } else {
            this.enableScissor(0, 0, this.outputWidth, this.outputHeight);
        }
    }

    // -----------------------------------------------------------------------
    // Vertex / index buffers + draws
    // -----------------------------------------------------------------------

    @Override
    public void setVertexBuffer(int slot, @Nullable GpuBufferSlice vertexBuffer) {
        if (vertexBuffer == null) {
            return;  // 与 Vulkan 语义一致：null 绑定不操作
        }
        GpuBuffer buffer = vertexBuffer.buffer();
        if (buffer.isClosed()) {
            throw new IllegalStateException("Vertex buffer at slot " + slot + " has been closed!");
        }
        if ((buffer.usage() & USAGE_VERTEX) == 0) {
            throw new IllegalStateException("Vertex buffer at slot " + slot + " doesn't have GpuBuffer.USAGE_VERTEX flag!");
        }
        if (slot < 0 || slot >= this.vertexBuffers.length) {
            throw new IllegalArgumentException("Vertex buffer slot out of range: " + slot);
        }
        this.vertexBuffers[slot] = vertexBuffer;
        Dx12CompiledRenderPipeline pipeline = this.pipeline;
        if (pipeline != null) {
            applyVertexBuffer(slot, vertexBuffer, pipeline);
        }
    }

    /**
     * 把缓存的顶点缓冲按管线步长下发给 D3D12。
     *
     * <p>管线未在对应槽位声明顶点格式时（例如只靠 {@code SV_VertexID} 的全屏
     * blit 管线），绑定顶点缓冲在 Vulkan/OpenGL 下是合法的空操作，D3D12 则
     * 无需（也无法）为它提供 stride，直接跳过即可。
     */
    private void applyVertexBuffer(int slot, GpuBufferSlice vertexBuffer,
        Dx12CompiledRenderPipeline pipeline) {
        GpuBuffer buffer = vertexBuffer.buffer();
        if (buffer.isClosed()) {
            throw new IllegalStateException("Vertex buffer at slot " + slot + " has been closed!");
        }
        int stride = pipeline.vertexStride(slot);
        if (stride == 0) {
            return;
        }
        // P22 诊断：记录顶点缓冲大小，用于排查 SizeInBytes 不足问题（P29：仅 verbose）
        if (Dx12Native.LOG_VERBOSE) {
            long bufSize = buffer.size();
            long vbOffset = vertexBuffer.offset();
            long vbRemaining = bufSize - vbOffset;
            System.err.printf("[dx12-java] setVB slot=%d stride=%d bufSize=%d offset=%d remaining=%d pipeline=%s%n",
                slot, stride, (int)bufSize, (int)vbOffset, (int)vbRemaining,
                pipeline.name());
            System.err.flush();
        }
        if (!Dx12Native.dx12SetVertexBuffer(this.ctx, slot,
            ((Dx12GpuBuffer) buffer).handle(), vertexBuffer.offset(), stride)) {
            throw new IllegalStateException("dx12SetVertexBuffer failed");
        }
    }

    @Override
    public void setIndexBuffer(GpuBuffer indexBuffer, IndexType indexType) {
        if (indexBuffer.isClosed()) {
            throw new IllegalStateException("Index buffer has been closed!");
        }
        if ((indexBuffer.usage() & USAGE_INDEX) == 0) {
            throw new IllegalStateException("Index buffer doesn't have GpuBuffer.USAGE_INDEX flag!");
        }
        this.indexType = indexType;
        if (!Dx12Native.dx12SetIndexBuffer(this.ctx, ((Dx12GpuBuffer) indexBuffer).handle(),
            indexType == IndexType.INT ? 1 : 0)) {
            throw new IllegalStateException("dx12SetIndexBuffer failed");
        }
    }

    // ---- P3 插桩：绘制热路径的调用次数与主线程墙钟耗时（DX12_PROF=1 时由
    // Dx12CommandEncoderBackend 每 300 帧汇总打印并清零）。用于判断帧时间到底
    // 花在「mod 的绘制/提交路径」还是「MC 自身逻辑」上。
    public static long gProfMultiBatches = 0;      // drawMultipleIndexed 批次数
    public static long gProfMultiDraws = 0;        // 批次内 draw 总数
    public static long gProfMultiPathNs = 0;       // 批量入口主线程墙钟耗时
    public static long gProfDrawIndexedCalls = 0;  // drawIndexed 调用次数
    public static long gProfDrawIndexedNs = 0;     // drawIndexed（pushDescriptors + JNI）耗时
    // P3b：把并行批量路径拆成四段，定位主线程串行开销（8 worker 相对 4 worker 无收益，
    // 说明瓶颈在主线程串行段而非 worker 并行度）。
    public static long gProfBuildNs = 0;      // materialize + 逐 draw 参数/描述符取值
    public static long gProfPrepareNs = 0;    // dx12AsyncPrepare{CBV,Index,Texture} 三连 JNI
    public static long gProfWorkersNs = 0;    // dispatch 8 worker + CountDownLatch.await
    public static long gProfExecuteNs = 0;    // ExecuteBundle 回放
    public static long gProfFallbacks = 0;    // 并行录制失败回退串行次数
    // P62 诊断：统计区块批量内各 draw 是否共享顶点/索引缓冲。若共享，则可用
    // ExecuteIndirect（单次 indirect 覆盖整批，配合统一 VB/IB 绑定）替代逐 draw
    // 录制，直接消掉 workers（bundle 内 1086 次 DrawIndexed）那 0.24ms。
    public static long gProfSharedBatchDraws = 0; // 参与统计的 draw 总数
    public static long gProfSameVbBuf = 0;        // vbBuf[d]==vbBuf[0] 的 draw 数
    public static long gProfSameVbOff = 0;        // 且 vbOff[d]==vbOff[0]
    public static long gProfSameIbBuf = 0;        // idxBuf[d]==idxBuf[0]
    public static long gProfSameIdxType = 0;      // 且 idxType 一致
    public static long gProfBatches = 0;          // 走批量路径的批次数
    public static long gProfSharedDescBatches = 0; // 其中 blockUniform=true（P59 共享描述符）
    public static long gProfSingleBundles = 0;    // 其中单分区内联录制数
    public static long gProfSlotsTotal = 0;       // 累计描述符槽位需求
    // P62b：逐 binding 变异性 —— 决定描述符写入能否从 n*bc 降到 n*变动数。
    public static long gProfBcTotal = 0;          // Σ bc
    public static long gProfCbvVary = 0;          // 逐 draw 变化的 CBV 数
    public static long gProfCbvSame = 0;          // 逐 draw 不变的 CBV 数
    public static long gProfSrvVary = 0;          // 逐 draw 变化的 SRV 数
    public static long gProfSrvSame = 0;          // 逐 draw 不变的 SRV 数
    public static long gProfVbSlotSame = 0;       // vbSlot 全批一致的 draw 数
    // B（拆根签名）：SRV 汇入单个 descriptor table 后整段只写一份，要求整批 SRV
    // 绑定完全一致；不一致的批回退串行。此计数器统计回退批次数。
    public static long gProfSrvVaryFallbacks = 0;

    @Override
    public void drawIndexed(int indexCount, int instanceCount, int firstIndex,
        int vertexOffset, int firstInstance) {
        final long profT0 = Dx12Native.PROF ? System.nanoTime() : 0L;
        // P17 诊断：记录每次 drawIndexed 调用（P29：仅 verbose）
        if (Dx12Native.LOG_VERBOSE && System.err instanceof java.io.PrintStream) {
            // 尝试获取当前绑定的顶点缓冲信息
            int neededVerts = indexCount; // 最坏情况：每个 index 引用一个独立顶点
            System.err.println("[dx12-java] drawIndexed pipeline=" + pipeline.name()
                + " count=" + indexCount + " inst=" + instanceCount
                + " first=" + firstIndex + " base=" + vertexOffset
                + " neededVerts~=" + neededVerts
                + (indexCount == 0 ? " [ZERO-COUNT!]" : ""));
            System.err.flush();
        }
        this.pushDescriptors();
        if (!Dx12Native.dx12DrawIndexed(this.ctx, indexCount, instanceCount,
            firstIndex, vertexOffset, firstInstance)) {
            throw new IllegalStateException("dx12DrawIndexed failed");
        }
        if (profT0 != 0L) {
            gProfDrawIndexedCalls++;
            gProfDrawIndexedNs += System.nanoTime() - profT0;
        }
    }

    @Override
    public void multiDrawIndexed(IntBuffer drawParameters, int instanceCount,
        int firstInstance, int drawCount) {
        for (int i = 0; i < drawCount; i++) {
            int firstIndex = drawParameters.get();
            int indexCount = drawParameters.get();
            int baseVertex = drawParameters.get();
            this.drawIndexed(indexCount, instanceCount, firstIndex, baseVertex, firstInstance);
        }
    }

    @Override
    public void multiDrawIndexed(PointerBuffer firstIndexOffsets, IntBuffer indexCounts,
        IntBuffer vertexOffsets, int drawCount) {
        int baseOff = firstIndexOffsets.position();
        int baseCnt = indexCounts.position();
        int baseV = vertexOffsets.position();
        int indexSize = this.indexType == IndexType.INT ? 4 : 2;
        for (int i = 0; i < drawCount; i++) {
            int indexCount = indexCounts.get(baseCnt + i);
            int firstIndex = (int) (firstIndexOffsets.get(baseOff + i) / indexSize);
            int vertexOffset = vertexOffsets.get(baseV + i);
            this.drawIndexed(indexCount, 1, firstIndex, vertexOffset, 0);
        }
    }

    @Override
    public void drawIndexedIndirect(GpuBufferSlice commands, int drawCount) {
        this.pushDescriptors();
        if (!Dx12Native.dx12DrawIndexedIndirect(this.ctx,
            ((Dx12GpuBuffer) commands.buffer()).handle(), commands.offset(), drawCount)) {
            throw new IllegalStateException("dx12DrawIndexedIndirect failed");
        }
    }

    @Override
    public void draw(int vertexCount, int instanceCount, int firstVertex, int firstInstance) {
        // P22 诊断：记录非索引 draw（DrawInstanced 路径，P29：仅 verbose）
        if (Dx12Native.LOG_VERBOSE && System.err instanceof java.io.PrintStream) {
            System.err.println("[dx12-java] draw (non-indexed) pipeline=" + pipeline.name()
                + " vertCount=" + vertexCount + " inst=" + instanceCount
                + " first=" + firstVertex);
            System.err.flush();
        }
        this.pushDescriptors();
        if (!Dx12Native.dx12Draw(this.ctx, vertexCount, instanceCount, firstVertex, firstInstance)) {
            throw new IllegalStateException("dx12Draw failed");
        }
    }

    @Override
    public void multiDraw(IntBuffer drawParameters, int instanceCount, int firstInstance,
        int drawCount) {
        for (int i = 0; i < drawCount; i++) {
            int firstVertex = drawParameters.get();
            int vertexCount = drawParameters.get();
            this.draw(vertexCount, instanceCount, firstVertex, firstInstance);
        }
    }

    @Override
    public void multiDraw(IntBuffer firstVertices, IntBuffer vertexCounts, int drawCount) {
        for (int i = 0; i < drawCount; i++) {
            int firstVertex = firstVertices.get();
            int vertexCount = vertexCounts.get();
            this.draw(vertexCount, 1, firstVertex, 0);
        }
    }

    @Override
    public void drawIndirect(GpuBufferSlice commands, int drawCount) {
        this.pushDescriptors();
        if (!Dx12Native.dx12DrawIndirect(this.ctx,
            ((Dx12GpuBuffer) commands.buffer()).handle(), commands.offset(), drawCount)) {
            throw new IllegalStateException("dx12DrawIndirect failed");
        }
    }
}
