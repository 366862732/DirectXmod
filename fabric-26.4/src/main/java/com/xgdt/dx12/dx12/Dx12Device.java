package com.xgdt.dx12.dx12;

import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import com.mojang.renderpearl.api.pipeline.BlendFunction;
import com.mojang.renderpearl.api.pipeline.ColorTargetState;
import com.mojang.renderpearl.api.pipeline.CompiledRenderPipeline;
import com.mojang.renderpearl.api.pipeline.DepthStencilState;
import com.mojang.blaze3d.pipeline.RenderPipeline;
import com.mojang.renderpearl.api.pipeline.CompareOp;
import com.mojang.renderpearl.api.pipeline.SpvModule;
import com.mojang.blaze3d.pipeline.ShaderSource;
import com.mojang.renderpearl.backend.api.BackendRenderPipeline;
import com.mojang.renderpearl.api.pipeline.ShaderType;
import com.mojang.renderpearl.backend.api.CommandEncoderBackend;
import com.mojang.renderpearl.api.device.DeviceFeatures;
import com.mojang.renderpearl.api.device.DeviceInfo;
import com.mojang.renderpearl.api.device.DeviceLimits;
import com.mojang.renderpearl.api.device.DeviceType;
import com.mojang.renderpearl.backend.api.GpuDeviceBackend;
import com.mojang.renderpearl.api.commands.GpuQueryPool;
import com.mojang.renderpearl.backend.api.GpuSurfaceBackend;
import com.mojang.renderpearl.api.device.HintsAndWorkarounds;
import com.mojang.renderpearl.api.textures.AddressMode;
import com.mojang.renderpearl.api.textures.FilterMode;
import com.mojang.renderpearl.api.textures.GpuSampler;
import com.mojang.renderpearl.api.textures.GpuTexture;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import com.mojang.blaze3d.vertex.VertexFormat;
import com.mojang.blaze3d.vertex.VertexFormatElement;
import com.mojang.renderpearl.util.ShaderCompileException;
import com.xgdt.dx12.config.Dx12Config;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.OptionalDouble;
import java.util.Set;
import java.util.function.Supplier;
import net.fabricmc.api.EnvType;
import net.fabricmc.api.Environment;
import net.minecraft.client.renderer.ShaderDefines;
import net.minecraft.resources.Identifier;
import org.jspecify.annotations.Nullable;
import org.lwjgl.sdl.SDLProperties;
import org.lwjgl.sdl.SDLVideo;
import org.lwjgl.system.MemoryUtil;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * D3D12 implementation of the vanilla {@link GpuDeviceBackend} factory.
 *
 * P2 scope: every resource-creating method (texture / buffer / sampler /
 * texture view) creates real D3D12 resources through dx12_mc.dll. The render
 * pipeline methods (surface / command encoder / pipeline / query pool) are
 * stubbed and arrive in P3+.
 */
@Environment(EnvType.CLIENT)
public class Dx12Device implements GpuDeviceBackend {
    private static final Logger LOGGER = LoggerFactory.getLogger("gl4dx12");

    /** P15 诊断：标记 DX12 后端是否已成功初始化。 */
    private static volatile boolean initialized = false;
    public static boolean isInitialized() { return initialized; }

    /** P38 诊断：捕获 "Lightmap" 标签的 16×16 纹理（世界 + UI 光照贴图），供 submit() 后读回验证内容与朝向。 */
    private static volatile long debugLightmapHandle = 0L;
    public static long getDebugLightmapHandle() { return debugLightmapHandle; }

    /** P38 诊断：lightmap dump 帧计数器和状态。 */
    private static int dx12DebugLightmapTick = 0;
    private static int dx12DebugLightmapDumps = 0;
    private static final int MAX_LIGHTMAP_DUMPS = 5;
    private static final int LIGHTMAP_DUMP_INTERVAL = 120;

    /** P38 诊断：每帧 submit 后读回 lightmap 纹理并 dump 到文件。 */
    public static void dumpDebugLightmap() {
        long h = debugLightmapHandle;
        if (h == 0L) return;
        dx12DebugLightmapTick++;
        if (dx12DebugLightmapTick % LIGHTMAP_DUMP_INTERVAL == 0
            && dx12DebugLightmapDumps < MAX_LIGHTMAP_DUMPS) {
            dx12DebugLightmapDumps++;
            if (Dx12Native.LOG_VERBOSE) {
                System.err.println("[dx12-java] P38 dump lightmap at tick="
                    + dx12DebugLightmapTick + " handle=0x"
                    + Long.toHexString(h));
                System.err.flush();
            }
            Dx12Native.dx12DumpTextureToFile(h, "lightmap_tick" + dx12DebugLightmapTick);
        }
    }
    private final DeviceInfo deviceInfo;
    private long timestampCtx;
    private @Nullable Dx12GpuBuffer zeroUniformBuffer;

    // 官方 VulkanDevice 构造时创建一次共享 CommandEncoder，createCommandEncoder()
    // 每次返回同一实例（blit 与 submit 用同一 encoder，整帧命令一次提交）。
    // 之前每次 new 一个独立 CommandContext：绘制指令记在 A、帧末 submit 却提交
    // 新建的空 ctx B → GPU 每帧执行空命令列表 → backbuffer 呈现未初始化垃圾
    // （疯狂闪烁）。改为懒加载共享单例复现官方语义。
    private @Nullable Dx12CommandEncoderBackend sharedCommandEncoder;

    /**
     * 当前设备的共享编码器静态引用：供光影包渲染器等旁路录制方在
     * {@code RenderSystem.getDevice().createCommandEncoder()} 只暴露包装类时取到
     * 真正的 backend（原生 ctx 句柄）。
     */
    private static volatile @Nullable Dx12CommandEncoderBackend sharedEncoder;

    public static @Nullable Dx12CommandEncoderBackend sharedEncoder() {
        return sharedEncoder;
    }

    // P4: pipeline + shader caches（镜像官方 VulkanDevice）
    private final Map<RenderPipeline, Dx12CompiledRenderPipeline> pipelineCache = new IdentityHashMap<>();
    /**
     * P31：flipY 变体管线缓存（GUI 离屏 pass 专用，避免与主世界实体管线共享）。
     * 注意：键是值语义的 {@link FlipYKey}（每次调用都会新建实例），必须用 HashMap
     * 按 equals/hashCode 查找；若误用 IdentityHashMap 则按 `==` 比较，永远 miss
     * → flipY 管线每帧重编译（spvc + HLSL dump + D3DCompile），是低帧率主因。
     */
    private final Map<FlipYKey, Dx12CompiledRenderPipeline> pipelineCacheFlipY = new HashMap<>();
    /** 26.4 前端 PipelineCache 产出的 CreateInfo 管线 -> 该管线的 flipY 变体。 */
    private final Map<Dx12CompiledRenderPipeline, Dx12CompiledRenderPipeline> pipelineFlipYVariants =
        new IdentityHashMap<>();
    private final Map<ShaderCompilationKey, Dx12IntermediaryShaderModule> shaderCache = new HashMap<>();
    @Nullable
    private Dx12ShaderCompiler glslCompiler;
    /** 默认 ShaderSource（createDevice 传入的官方 shader 管理器）；precompile/getOrCompilePipeline 用。 */
    @Nullable
    private final ShaderSource defaultShaderSource;

    private static volatile @Nullable Dx12Device currentInstance;

    public static @Nullable Dx12Device current() {
        return currentInstance;
    }

    public Dx12Device(@Nullable ShaderSource defaultShaderSource) {
        currentInstance = this;
        this.defaultShaderSource = defaultShaderSource;
        Dx12Config cacheConfig = Dx12Config.getInstance();
        Dx12ShaderCache.configure(cacheConfig.isShaderCacheEnabled(),
            cacheConfig.getShaderCacheDir());
        String probe = Dx12Native.dx12CreateDevice();
        Dx12Native.dx12SetShaderCacheDir(Dx12ShaderCache.isEnabled()
            ? Dx12ShaderCache.directoryString() : "");
        LOGGER.info("[dx12] Shader cache java {}", Dx12ShaderCache.summary());
        LOGGER.info("[dx12] Shader cache native {}", Dx12Native.dx12GetShaderCacheStats());
        LOGGER.info("[dx12] Device probe + resource self-test: {}", probe);
        LOGGER.info("[dx12] Capabilities: {}", Dx12Native.dx12GetCapabilities());
        // P67：DXR 冒烟测试——验证 BLAS/TLAS/RTPSO/DispatchRays/readback 全链路。
        LOGGER.info("[dx12] {}", Dx12Native.dx12RunDxrSmokeTest());
        long frequency = Dx12Native.dx12GetTimestampFrequency();
        if (frequency == 0) {
            LOGGER.warn("[dx12] GetTimestampFrequency returned 0; timestampPeriod=1.0");
        }
        this.deviceInfo = buildDeviceInfo(parseAdapterName(probe), frequency);
        // P33：启动独立渲染线程（异步流水线：渲染线程负责 acquire/present/fence-wait，
        // 主线程负责命令录制）。在 createCommandEncoder 之前初始化，确保渲染线程已就绪。
        Dx12Native.dx12InitAsyncRenderer(1);
        // P33：初始化 CPU/GPU 并行录制上下文（分区描述符堆 + bundle 池 + worker 池）。
        // 失败会自动退回单线程录制，不影响功能。
        Dx12AsyncContext.init();
        initialized = true;
    }

    // -----------------------------------------------------------------------
    // P2: real D3D12 resources
    // -----------------------------------------------------------------------

    @Override
    public GpuSampler createSampler(AddressMode addressModeU, AddressMode addressModeV,
        FilterMode minFilter, FilterMode magFilter, int maxAnisotropy, OptionalDouble maxLod) {
        return new Dx12GpuSampler(addressModeU, addressModeV, minFilter, magFilter, maxAnisotropy, maxLod);
    }

    public GpuTexture createTexture(@Nullable Supplier<String> label, @GpuTexture.Usage int usage,
        GpuFormat format, int width, int height, int depthOrLayers, int mipLevels) {
        String name = label == null ? "" : label.get();
        return captureDebugLightmap(new Dx12GpuTexture(usage, name, format, width, height,
            depthOrLayers, mipLevels), name, width, height);
    }

    @Override
    public GpuTexture createTexture(@Nullable String label, @GpuTexture.Usage int usage,
        GpuFormat format, int width, int height, int depthOrLayers, int mipLevels) {
        String name = label == null ? "" : label;
        return captureDebugLightmap(new Dx12GpuTexture(usage, name, format, width, height,
            depthOrLayers, mipLevels), name, width, height);
    }

    /** P38 诊断：Lightmap 类创建的两张 16×16 光照纹理（世界 + UI）都打 "Lightmap" 标签；捕获第一张。 */
    private static GpuTexture captureDebugLightmap(Dx12GpuTexture tex, String name,
        int width, int height) {
        if (debugLightmapHandle == 0L && "Lightmap".equals(name)
            && width == 16 && height == 16) {
            debugLightmapHandle = tex.handle();
            if (Dx12Native.LOG_VERBOSE) {
                System.err.println("[dx12-java] P38 capture Lightmap texture handle=0x"
                    + Long.toHexString(debugLightmapHandle) + " usage=" + tex.usage());
                System.err.flush();
            }
        }
        return tex;
    }

    public GpuTextureView createTextureView(GpuTexture texture) {
        return this.createTextureView(texture, 0, texture.getMipLevels());
    }

    @Override
    public GpuTextureView createTextureView(GpuTexture texture, int baseMipLevel, int mipLevels) {
        return new Dx12GpuTextureView(texture, baseMipLevel, mipLevels);
    }

    @Override
    public GpuBuffer createBuffer(@Nullable Supplier<String> label, @GpuBuffer.Usage int usage, long size) {
        // D3D12 buffers cannot have zero size; Iris may request empty frame UBOs.
        return new Dx12GpuBuffer(usage, Math.max(16L, size));
    }

    /**
     * Shared 256-byte zero uniform buffer used as a safe fallback when a
     * pipeline expects a uniform buffer that a modded draw path did not bind
     * (e.g. Caxton's UnitRangeU under FancyMenu's custom GuiRenderer path).
     */
    public GpuBufferSlice zeroUniformSlice() {
        Dx12GpuBuffer buffer = this.zeroUniformBuffer;
        if (buffer == null || buffer.isClosed()) {
            buffer = new Dx12GpuBuffer(GpuBuffer.USAGE_MAP_WRITE | GpuBuffer.USAGE_UNIFORM
                | GpuBuffer.USAGE_COPY_SRC, 256L);
            try (GpuBufferSlice.MappedView view = buffer.map(0L, 256L, false, true)) {
                ByteBuffer data = view.data();
                data.clear();
                for (int i = 0; i < 256 / 8; i++) {
                    data.putLong(0L);
                }
            }
            this.zeroUniformBuffer = buffer;
        }
        return buffer.slice();
    }

    @Override
    public GpuBuffer createBuffer(@Nullable Supplier<String> label, @GpuBuffer.Usage int usage,
        ByteBuffer data) {
        // Mirror of the official VulkanDevice.createBuffer(data): allocate a buffer
        // with COPY_DST and upload the data through the command encoder.
        ByteBuffer source = data.duplicate();
        int length = source.remaining();
        GpuBuffer buffer = this.createBuffer(label, usage | GpuBuffer.USAGE_COPY_DST, length);
        if (length > 0) {
            // Upload through the shared encoder instead of a one-shot encoder:
            // submitting an extra command list while the async frame is still in
            // flight fails with "previous frame not complete".
            this.createCommandEncoder().writeToBuffer(buffer.slice(0L, length), source);
        }
        return buffer;
    }

    // -----------------------------------------------------------------------
    // P3+: stubbed until the render layer lands
    // -----------------------------------------------------------------------

    @Override
    public GpuSurfaceBackend createSurface(long windowHandle,
        java.util.function.BooleanSupplier isWindowVisible, boolean vsync) {
        int windowProperties = SDLVideo.SDL_GetWindowProperties(windowHandle);
        long hwnd = SDLProperties.SDL_GetPointerProperty(windowProperties,
            SDLVideo.SDL_PROP_WINDOW_WIN32_HWND_POINTER, 0L);
        if (hwnd == 0) {
            throw new IllegalStateException("SDL 窗口没有 Win32 HWND（window=" + windowHandle);
        }
        return new Dx12GpuSurface(hwnd);
    }

    @Override
    public CommandEncoderBackend createCommandEncoder() {
        // 共享单例：全帧 blit/绘制/submit 落同一 CommandContext（官方语义）。
        Dx12CommandEncoderBackend encoder = this.sharedCommandEncoder;
        if (encoder == null) {
            encoder = new Dx12CommandEncoderBackend(this);
            this.sharedCommandEncoder = encoder;
            sharedEncoder = encoder;
        }
        return encoder;
    }

    public Dx12CommandEncoderBackend dx12Encoder() {
        return (Dx12CommandEncoderBackend) this.createCommandEncoder();
    }

    /** P31：管线+flipY 的组合缓存键。 */
    private record FlipYKey(RenderPipeline pipeline, boolean flipY) {
        @Override public int hashCode() { return java.util.Objects.hash(pipeline, flipY); }
        @Override public boolean equals(Object o) {
            if (this == o) return true;
            if (!(o instanceof FlipYKey that)) return false;
            return pipeline == that.pipeline && flipY == that.flipY;
        }
    }

    public Dx12CompiledRenderPipeline getOrCompilePipeline(RenderPipeline pipeline, boolean flipY) {
        if (!flipY) {
            return this.pipelineCache.computeIfAbsent(pipeline,
                ignored -> this.compilePipeline(pipeline, this.defaultShaderSource, false));
        }
        return this.pipelineCacheFlipY.computeIfAbsent(new FlipYKey(pipeline, true),
            ignored -> this.compilePipeline(pipeline, this.defaultShaderSource, true));
    }

    /**
     * 26.4 正常渲染路径由前端 PipelineCache 调 {@link #compilePipeline(CompiledRenderPipeline.CreateInfo)}
     * 编译管线，不再经过 {@link #getOrCompilePipeline(RenderPipeline, boolean)}。
     * GUI 离屏物品图集/PIP pass 需要独立的 flipY 变体，这里以已编译管线为键
     * 用同一份 SpvModule 重新生成该变体（每帧缓存，不重复编译）。
     */
    /** Off-thread prewarm entry used by {@link Dx12PipelineWarmup}. */
    public void warmFlipYVariant(CompiledRenderPipeline base) {
        if (base instanceof Dx12CompiledRenderPipeline dx12 && dx12.isValid()
            && !dx12.flipYVariant) {
            getOrCompileFlipYVariant(dx12);
        }
    }

    public synchronized Dx12CompiledRenderPipeline getOrCompileFlipYVariant(Dx12CompiledRenderPipeline base) {
        if (base == null || !base.isValid() || base.flipYVariant) {
            return base;
        }
        Dx12CompiledRenderPipeline cached = this.pipelineFlipYVariants.get(base);
        if (cached != null) {
            return cached;
        }
        Dx12CompiledRenderPipeline variant;
        CompiledRenderPipeline.CreateInfo info = base.createInfo();
        if (info != null) {
            // 复用已解析的 SPIR-V 模块：SpvModule 背后的 ByteBuffer 在基管线编译后可能已被释放。
            variant = this.compileCreateInfoPipeline(info,
                base.vertexShaderModule(), base.fragmentShaderModule(), true);
        } else if (base.info() != null) {
            variant = this.compilePipeline(base.info(), this.defaultShaderSource, true);
        } else {
            variant = base;
        }
        variant.flipYVariant = true;
        this.pipelineFlipYVariants.put(base, variant);
        return variant;
    }

    public CompiledRenderPipeline precompilePipeline(RenderPipeline pipeline,
        @Nullable ShaderSource shaderSource) {
        ShaderSource source = shaderSource == null ? this.defaultShaderSource : shaderSource;
        return this.pipelineCache.computeIfAbsent(pipeline,
            ignored -> this.compilePipeline(pipeline, source, false));
    }

    public void clearPipelineCache() {
        this.pipelineCache.values().forEach(Dx12CompiledRenderPipeline::close);
        this.pipelineCache.clear();
        this.pipelineCacheFlipY.values().forEach(Dx12CompiledRenderPipeline::close);
        this.pipelineCacheFlipY.clear();
        this.pipelineFlipYVariants.values().forEach(Dx12CompiledRenderPipeline::close);
        this.pipelineFlipYVariants.clear();
        this.shaderCache.values().forEach(Dx12IntermediaryShaderModule::close);
        this.shaderCache.clear();
    }

    /**
     * 26.4 正常路径：原版 PipelineBuilder 已经把 GLSL 编成 SPIR-V，并给出最终的
     * vertex buffer / attrib / uniform 布局。这里把 SPIR-V 转成 HLSL 并创建 PSO。
     */
    @Override
    public BackendRenderPipeline.Pending compilePipeline(
        CompiledRenderPipeline.CreateInfo info) {
        // SPIR-V 的 ByteBuffer 归 PipelineBuilder 的 SpvModule 所有，finishCompile 可能
        // 晚于 SpvModule.close() 执行。必须在此时同步拷贝出 SPIR-V 字节。
        Dx12IntermediaryShaderModule vertex = Dx12IntermediaryShaderModule.INVALID;
        Dx12IntermediaryShaderModule fragment = Dx12IntermediaryShaderModule.INVALID;
        try {
            for (SpvModule module : info.shaders()) {
                if (module.type() == ShaderType.VERTEX) {
                    vertex = fromSpvModule(module);
                } else if (module.type() == ShaderType.FRAGMENT) {
                    fragment = fromSpvModule(module);
                }
            }
        } catch (ShaderCompileException e) {
            LOGGER.error("[dx12-java] {} COMPILE FAILED (spv): {}", info.name(), e.getMessage());
        }
        final Dx12IntermediaryShaderModule vertexShader = vertex;
        final Dx12IntermediaryShaderModule fragmentShader = fragment;
        final boolean flipY = isOffscreenScreenBlit(info.name());
        return () -> this.compileCreateInfoPipeline(info, vertexShader, fragmentShader, flipY);
    }

    private Dx12CompiledRenderPipeline compileCreateInfoPipeline(
        CompiledRenderPipeline.CreateInfo info,
        Dx12IntermediaryShaderModule vertexShader,
        Dx12IntermediaryShaderModule fragmentShader,
        boolean flipY) {
        try {
            if (vertexShader == Dx12IntermediaryShaderModule.INVALID
                || fragmentShader == Dx12IntermediaryShaderModule.INVALID) {
                LOGGER.error("[dx12-java] {} COMPILE FAILED: missing vertex/fragment SPIR-V", info.name());
                return new Dx12CompiledRenderPipeline(info, 0L, vertexShader, fragmentShader, "", "");
            }
            List<Dx12BindGroupEntry> entries = new ArrayList<>();
            List<CompiledRenderPipeline.CreateInfo.Uniform> uniforms =
                new ArrayList<>(info.uniforms());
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
            if (info.pushConstantsSize() > 0) {
                entries.add(new Dx12BindGroupEntry(Dx12BindGroupEntry.Type.UNIFORM_BUFFER,
                    Dx12CompiledRenderPipeline.PUSH_CONSTANT_BINDING, null));
            }
            // flipY：主路径仅天空/轮廓离屏 blit 需要；GUI 物品图集/PIP pass
            // 由 getOrCompileFlipYVariant 以 true 重新编译同一份 SPIR-V。
            Dx12CompiledShader compiled = this.getOrCreateCompiler()
                .compile(info, vertexShader, fragmentShader, entries, flipY);
            ByteBuffer desc = buildNativeDesc(compiled, info, entries, flipY);
            long handle = Dx12Native.dx12CreateGraphicsPipeline(desc);
            if (handle == 0) {
                String detail = Dx12Native.dx12GetLastGraphicsPipelineError();
                LOGGER.error("[dx12-java] {} COMPILE FAILED (native): dx12CreateGraphicsPipeline returned 0{}",
                    info.name(), detail == null || detail.isEmpty() ? "" : ": " + detail);
                return new Dx12CompiledRenderPipeline(info, 0L, vertexShader, fragmentShader, "", "");
            }
            if (Dx12Native.LOG_VERBOSE) {
                LOGGER.info("[dx12-java] {} COMPILE OK (handle={})", info.name(), handle);
            }
            return new Dx12CompiledRenderPipeline(info, handle, vertexShader, fragmentShader,
                compiled.vertexHlsl(), compiled.fragmentHlsl());
        } catch (ShaderCompileException e) {
            LOGGER.error("[dx12-java] {} COMPILE FAILED (compile): {}", info.name(), e.getMessage());
            return new Dx12CompiledRenderPipeline(info, 0L, vertexShader, fragmentShader, "", "");
        }
    }

    /**
     * 26.4 improvedFog 路径的 blit 管线：把离屏 D3D12 纹理（天空/发光轮廓）用
     * screentriangle + blit_screen 采样回主目标。离屏纹理在 D3D12 中是 top-down，
     * 而这类管线沿用 GL bottom-up 的 v 约定，需要在顶点阶段翻转 Y。
     */
    private static boolean isOffscreenScreenBlit(String pipelineName) {
        return "minecraft:pipeline/blit_sky".equals(pipelineName)
            || "minecraft:pipeline/entity_outline_blit".equals(pipelineName);
    }

    private static Dx12IntermediaryShaderModule fromSpvModule(SpvModule module)
        throws ShaderCompileException {
        // PipelineBuilder 会先调用 reflect()，spv() 的 position 可能已经被推进到末尾；
        // 这里显式 rewind 并重新拷贝，避免把空 buffer 交给 spvc。
        ByteBuffer spv = module.spv().duplicate();
        spv.rewind();
        ByteBuffer copy = MemoryUtil.memCalloc(spv.remaining());
        copy.put(spv);
        copy.flip();
        copy.order(java.nio.ByteOrder.LITTLE_ENDIAN);
        return Dx12IntermediaryShaderModule.createFromSpirv(module.name(), copy);
    }

    @Override
    public long getTimestampCalibrationOffset() {
        return 0L;
    }

    @Override
    public GpuQueryPool createTimestampQueryPool(int size) {
        return new Dx12GpuQueryPool(size);
    }

    public long getTimestampNow() {
        // The native call needs a command context; keep one lazily for timestamps.
        if (this.timestampCtx == 0) {
            this.timestampCtx = Dx12Native.dx12CreateCommandEncoder();
            if (this.timestampCtx == 0) {
                throw new IllegalStateException("dx12CreateCommandEncoder returned a null handle");
            }
        }
        return Dx12Native.dx12GetTimestampNow(this.timestampCtx);
    }

    @Override
    public List<String> getLastDebugMessages() {
        return List.of();
    }

    @Override
    public boolean isDebuggingEnabled() {
        return false;
    }

    @Override
    public DeviceInfo getDeviceInfo() {
        return this.deviceInfo;
    }

    @Override
    public void close() {
        // P12b 诊断：看门狗线程——若 close() 5 秒未完成，dump 全部线程栈到
        // %TEMP%\dx12-java.log（System.err 在 Worker shutdown 后不再写入
        // debug.log，卡死时只有独立文件能看到渲染线程卡在哪一行）。
        Thread watchdog = new Thread(() -> {
            try {
                Thread.sleep(5000);
            } catch (InterruptedException e) {
                return;
            }
            StringBuilder sb = new StringBuilder("[dx12-java] WATCHDOG: device.close() hung >5s\n");
            for (Map.Entry<Thread, StackTraceElement[]> en : Thread.getAllStackTraces().entrySet()) {
                Thread t = en.getKey();
                sb.append("Thread ").append(t.getName()).append(" [").append(t.getState()).append("]\n");
                for (StackTraceElement el : en.getValue()) {
                    sb.append("    at ").append(el).append('\n');
                }
            }
            appendJavaLog(sb.toString());
        }, "dx12-close-watchdog");
        watchdog.setDaemon(true);
        watchdog.start();

        appendJavaLog("device.close: begin");
        // 镜像官方 VulkanDevice.close()：先销毁共享 encoder 再清管线缓存。
        // 注意：encoder.close() 对共享 encoder 不调用 dx12DestroyCommandEncoder
        // （避免 CubeMap.render() 内部 close 时意外销毁 ctx），此处显式销毁。
        Dx12CommandEncoderBackend encoder = this.sharedCommandEncoder;
        if (encoder != null) {
            encoder.close();
            Dx12Native.dx12DestroyCommandEncoder(encoder.nativeHandle());
            this.sharedCommandEncoder = null;
            sharedEncoder = null;
        }
        appendJavaLog("device.close: after sharedEncoder.close");
        this.clearPipelineCache();
        appendJavaLog("device.close: after clearPipelineCache");
        Dx12GpuBuffer zeroUniform = this.zeroUniformBuffer;
        this.zeroUniformBuffer = null;
        if (zeroUniform != null) {
            zeroUniform.close();
        }
        Dx12ShaderCompiler compiler = this.glslCompiler;
        if (compiler != null) {
            compiler.close();
            this.glslCompiler = null;
        }
        // P33：先停 worker 池并销毁 bundle/描述符 native 资源，再销毁渲染线程。
        Dx12AsyncContext.shutdown();
        appendJavaLog("device.close: after asyncContext.shutdown");
        // P33：销毁独立渲染线程。
        Dx12Native.dx12DestroyAsyncRenderer();
        Dx12ShaderCache.logSummary("shutdown java");
        LOGGER.info("[dx12] Shader cache native shutdown {}", Dx12Native.dx12GetShaderCacheStats());
        appendJavaLog("device.close: done");
        watchdog.interrupt();
    }

    /** P12b：关闭流程日志双写（System.err -> debug.log + 文件 %TEMP%\dx12-java.log）。 */
    private static void appendJavaLog(String msg) {
        if (Dx12Native.LOG_VERBOSE) {
            System.err.println("[dx12-java] " + msg);
            System.err.flush();
        }
        try {
            String path = System.getProperty("java.io.tmpdir");
            if (path == null) path = ".";
            java.io.FileWriter fw = new java.io.FileWriter(path + "\\dx12-java.log", true);
            fw.write("[dx12-java] " + msg + "\n");
            fw.close();
        } catch (Exception ignored) {
        }
    }

    // -----------------------------------------------------------------------
    // P4: pipeline + shader compilation（镜像官方 VulkanDevice）
    // -----------------------------------------------------------------------

    /**
     * 编译一条管线：取顶点/片元 shader（缓存）-> GLSL 编译 -> HLSL -> 打包
     * desc -> 原生层 D3DCompile + root signature + 双 PSO。任何失败都返回
     * handle=0 的无效管线（isValid()==false），镜像官方 compilePipeline。
     *
     * @param flipY P31：true 时注入 shader Y-flip + 关闭背面剔除（GUI 离屏 pass 专用）。
     */
    private Dx12CompiledRenderPipeline compilePipeline(RenderPipeline pipeline,
        @Nullable ShaderSource shaderSource, boolean flipY) {
        String pipeName = pipeline.getLocation().toString();
        Identifier vertexId = pipeline.getShaders().get(ShaderType.VERTEX);
        Identifier fragmentId = pipeline.getShaders().get(ShaderType.FRAGMENT);
        if (vertexId == null || fragmentId == null) {
            LOGGER.error("[dx12-java] {} COMPILE FAILED: pipeline has no vertex/fragment shader", pipeName);
            return new Dx12CompiledRenderPipeline(pipeline, 0L,
                Dx12IntermediaryShaderModule.INVALID, Dx12IntermediaryShaderModule.INVALID, "", "");
        }
        Dx12IntermediaryShaderModule vertexShader = this.getOrCompileShader(
            vertexId, ShaderType.VERTEX, pipeline.getShaderDefines(), shaderSource);
        Dx12IntermediaryShaderModule fragmentShader = this.getOrCompileShader(
            fragmentId, ShaderType.FRAGMENT, pipeline.getShaderDefines(), shaderSource);
        if (vertexShader == Dx12IntermediaryShaderModule.INVALID) {
            LOGGER.error("[dx12-java] {} COMPILE FAILED (vertex): shader {} invalid",
                pipeName, vertexId);
            return new Dx12CompiledRenderPipeline(pipeline, 0L, vertexShader, fragmentShader, "", "");
        }
        if (fragmentShader == Dx12IntermediaryShaderModule.INVALID) {
            LOGGER.error("[dx12-java] {} COMPILE FAILED (fragment): shader {} invalid",
                pipeName, fragmentId);
            return new Dx12CompiledRenderPipeline(pipeline, 0L, vertexShader, fragmentShader, "", "");
        }
        try {
            Dx12CompiledShader compiled = this.getOrCreateCompiler()
                .compile(pipeline, vertexShader, fragmentShader, flipY);
            ByteBuffer desc = buildNativeDesc(compiled, pipeline, flipY);
            long handle = Dx12Native.dx12CreateGraphicsPipeline(desc);
            if (handle == 0) {
                String detail = Dx12Native.dx12GetLastGraphicsPipelineError();
                LOGGER.error("[dx12-java] {} COMPILE FAILED (native): dx12CreateGraphicsPipeline returned 0{}",
                    pipeName, detail == null || detail.isEmpty() ? "" : ": " + detail);
                return new Dx12CompiledRenderPipeline(pipeline, 0L, vertexShader, fragmentShader, "", "");
            }
            if (Dx12Native.LOG_VERBOSE) {
                LOGGER.info("[dx12-java] {} COMPILE OK (handle={})", pipeName, handle);
            }
            return new Dx12CompiledRenderPipeline(pipeline, handle,
                vertexShader, fragmentShader, compiled.vertexHlsl(), compiled.fragmentHlsl());
        } catch (ShaderCompileException e) {
            LOGGER.error("[dx12-java] {} COMPILE FAILED (compile): {}", pipeName, e.getMessage());
            return new Dx12CompiledRenderPipeline(pipeline, 0L, vertexShader, fragmentShader, "", "");
        }
    }

    private Dx12IntermediaryShaderModule getOrCompileShader(Identifier id, ShaderType type,
        ShaderDefines defines, @Nullable ShaderSource shaderSource) {
        ShaderCompilationKey key = new ShaderCompilationKey(id, type, defines);
        return this.shaderCache.computeIfAbsent(key, ignored -> this.compileShader(key, shaderSource));
    }

    private Dx12IntermediaryShaderModule compileShader(ShaderCompilationKey key,
        @Nullable ShaderSource shaderSource) {
        if (shaderSource == null) {
            LOGGER.error("Couldn't find source for {} shader ({})", key.type(), key.id());
            return Dx12IntermediaryShaderModule.INVALID;
        }
        String source = shaderSource.getShader(key.id(), key.type());
        if (source == null) {
            LOGGER.error("Couldn't find source for {} shader ({})", key.type(), key.id());
            return Dx12IntermediaryShaderModule.INVALID;
        }
        String sourceWithDefines = injectDefines(source, key.defines());
        try {
            return this.getOrCreateCompiler().createIntermediary(
                key.id().toDebugFileName(), sourceWithDefines, key.type());
        } catch (ShaderCompileException e) {
            LOGGER.error("Couldn't compile {} shader {}: {}", key.type(), key.id(), e.getMessage());
            return Dx12IntermediaryShaderModule.INVALID;
        }
    }

    private synchronized Dx12ShaderCompiler getOrCreateCompiler() {
        Dx12ShaderCompiler compiler = this.glslCompiler;
        if (compiler == null) {
            compiler = new Dx12ShaderCompiler();
            this.glslCompiler = compiler;
        }
        return compiler;
    }

    /**
     * 生成 D3D12 输入布局元素：仅包含顶点着色器实际声明的输入（与
     * {@link Dx12IntermediaryShaderModule#rebind} 的 attribLocation 分配
     * 完全一致），每元素 {location, binding, formatOrdinal, offset, stride, stepRate}。
     */
    private static List<int[]> buildVertexInputElements(RenderPipeline pipeline,
        List<String> vertexShaderInputs) {
        List<int[]> elements = new ArrayList<>();
        int attribLocation = 0;
        List<VertexFormat> bindings = pipeline.getVertexFormatBindings();
        if (bindings == null || bindings.isEmpty()) {
            LOGGER.warn("[dx12-java] {}: formatBindings={} inputs={}",
                pipeline.getLocation(), bindings == null ? "null" : bindings.size(), vertexShaderInputs);
            if (bindings != null) {
                for (int i = 0; i < bindings.size(); i++) {
                    VertexFormat fmt = bindings.get(i);
                    if (fmt == null) continue;
                    StringBuilder sb = new StringBuilder();
                    for (VertexFormatElement e : fmt.getElements()) {
                        if (sb.length() > 0) sb.append(',');
                        sb.append(e.name()).append('(').append(e.format()).append(')');
                    }
                    LOGGER.warn("[dx12-java]   slot[{}] stride={} elements=[{}]", i,
                        fmt.getVertexSize(), sb);
                }
            }
        }
        if (bindings == null) {
            return elements;
        }
        for (int i = 0; i < bindings.size(); i++) {
            VertexFormat format = bindings.get(i);
            if (format == null) continue;
            int stride = format.getVertexSize();
            int stepRate = format.getStepRate();
            for (VertexFormatElement element : format.getElements()) {
                if (!vertexShaderInputs.contains(element.name())) continue;
                int fmtOrd = element.format().ordinal();
                if (Dx12Native.LOG_VERBOSE) {
                    System.err.printf("[dx12-java] [DIAG] %s slot[%d] elem: name=%s format=%s ord=%d offset=%d stride=%d%n",
                        pipeline.getLocation(), i, element.name(), element.format(), fmtOrd, element.offset(), stride);
                }
                elements.add(new int[] {
                    attribLocation, i, fmtOrd,
                    element.offset(), stride, stepRate
                });
                attribLocation++;
            }
        }
        return elements;
    }

    /** 26.4 CreateInfo 路径：attribBindings 已经带 location / bufferSlot / format。 */
    private static List<int[]> buildVertexInputElements(CompiledRenderPipeline.CreateInfo info) {
        List<int[]> elements = new ArrayList<>();
        List<CompiledRenderPipeline.CreateInfo.AttribBinding> attribBindings =
            new ArrayList<>(info.attribBindings());
        attribBindings.sort(java.util.Comparator.comparingInt(
            CompiledRenderPipeline.CreateInfo.AttribBinding::location));
        for (CompiledRenderPipeline.CreateInfo.AttribBinding binding : attribBindings) {
            int stride = 0;
            int stepRate = 0;
            for (CompiledRenderPipeline.CreateInfo.VertexBuffer buffer : info.vertexBuffers()) {
                if (buffer.bufferSlot() == binding.bufferSlot()) {
                    stride = buffer.stride();
                    stepRate = buffer.stepRate();
                    break;
                }
            }
            elements.add(new int[] {
                binding.location(), binding.bufferSlot(), binding.format().ordinal(),
                binding.offset(), stride, stepRate
            });
        }
        return elements;
    }

    /** 从 RenderPassLayout 的 color attachment 取目标格式（26.4 的 ColorTargetState 已不带格式）。 */
    private static GpuFormat createInfoColorFormat(CompiledRenderPipeline.CreateInfo info, int index) {
        var subpass = info.subpass();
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
        return GpuFormat.RGBA8_UNORM;
    }

    private static ByteBuffer buildNativeDesc(Dx12CompiledShader compiled,
        RenderPipeline pipeline, boolean flipY) {
        return buildNativeDesc(compiled, pipeline.getLocation().toString(),
            pipeline.getColorTargetStates(), index -> GpuFormat.RGBA8_UNORM,
            pipeline.getDepthStencilState(), pipeline.isCull(), pipeline.getPrimitiveTopology(),
            pipeline.getPolygonMode(),
            buildVertexInputElements(pipeline, compiled.vertexShaderInputs()),
            compiled.entries(), flipY);
    }

    private static ByteBuffer buildNativeDesc(Dx12CompiledShader compiled,
        CompiledRenderPipeline.CreateInfo info, List<Dx12BindGroupEntry> entries, boolean flipY) {
        return buildNativeDesc(compiled, info.name(), info.colorTargetStates(),
            index -> createInfoColorFormat(info, index), info.depthStencilState(), info.cull(),
            info.primitiveTopology(), info.polygonMode(),
            buildVertexInputElements(info), entries, flipY);
    }

    /**
     * 打包原生层 {@code dx12CreateGraphicsPipeline} 的 desc（little-endian）。
     * 布局见 {@link Dx12Native#dx12CreateGraphicsPipeline} Javadoc。
     */
    private static ByteBuffer buildNativeDesc(Dx12CompiledShader compiled, String loc,
        List<ColorTargetState> colorTargets, java.util.function.IntFunction<GpuFormat> colorFormat,
        @Nullable DepthStencilState depthState, boolean pipelineCull,
        com.mojang.renderpearl.api.pipeline.PrimitiveTopology topology,
        com.mojang.renderpearl.api.pipeline.PolygonMode polygonMode,
        List<int[]> inputElements, List<Dx12BindGroupEntry> entries, boolean flipY) {
        byte[] vsBytes = compiled.vertexHlsl().getBytes(java.nio.charset.StandardCharsets.UTF_8);
        byte[] psBytes = compiled.fragmentHlsl().getBytes(java.nio.charset.StandardCharsets.UTF_8);
        int colorCount = colorTargets == null ? 0 : colorTargets.size();
        boolean hasDepth = depthState != null;
        List<String> semanticNames = compiled.semanticNames();
        // 补齐：semanticNames 数量可能少于 inputElements（如 gui 管线 HLSL 只有 1 个输入，
        // 但顶点格式有 2 个元素）。多余的元素自动生成 TEXCOORDn 语义。
        while (semanticNames.size() < inputElements.size()) {
            semanticNames.add("TEXCOORD" + semanticNames.size());
        }
        // P21 diagnóstico: validar que semanticNames e inputElements estão alinhados após BUG-01 fix.
        if (Dx12Native.LOG_VERBOSE) {
            System.err.println("[dx12-java] [DIAG] " + loc
                + " inputElems=" + inputElements.size()
                + " sems=" + java.util.Arrays.toString(semanticNames.toArray()));
        }

        // 计算 semantic names 总字节数
        int semanticCount = semanticNames.size();
        int semanticTotalBytes = 0;
        for (String sn : semanticNames) {
            semanticTotalBytes += sn.getBytes(java.nio.charset.StandardCharsets.UTF_8).length;
        }

        int size = 4 + vsBytes.length + 4 + psBytes.length;   // vsLen+vs + psLen+ps
        size += 4 + colorCount * 12;                          // colorCount + per color (int + 8 bytes)
        size += 1 + (hasDepth ? (4 + 2) : 0);                 // hasDepth + depth state
        size += 4 + 1 + 4;                                    // topology + cullEnabled + polygonMode
        size += 4 + inputElements.size() * (4 * 6);           // inputElementCount + per element
        size += 4 + semanticCount * 4 + semanticTotalBytes;   // semanticCount + per name (len+bytes)
        size += 4 + entries.size() * 2;                       // entryCount + per entry (type, register)

        ByteBuffer desc = ByteBuffer.allocateDirect(size).order(ByteOrder.LITTLE_ENDIAN);
        desc.putInt(vsBytes.length);
        desc.put(vsBytes);
        desc.putInt(psBytes.length);
        desc.put(psBytes);

        desc.putInt(colorCount);
        for (int i = 0; i < colorCount; i++) {
            writeColorTarget(desc, colorTargets.get(i), colorFormat.apply(i));
        }

        desc.put((byte) (hasDepth ? 1 : 0));
        if (hasDepth) {
            // P31：item_cutout 继承自 ITEM_SNIPPET 的 DepthStencilState.DEFAULT（depthTest=NEVER_PASS），
            // 在有深度缓冲的 GUI atlas pass（flipY=true）中使用时，depthFunc=NEVER 导致所有 fragment
            // 深度测试失败 → 物品全黑消失。覆盖为 GREATER_EQUAL。
            DepthStencilState dss = depthState;
            if (flipY && (loc.contains("/item_cutout") || loc.contains("/item_translucent"))
                    && dss.depthTest() == CompareOp.NEVER_PASS) {
                dss = new DepthStencilState(CompareOp.GREATER_THAN_OR_EQUAL, dss.writeDepth());
                if (Dx12Native.LOG_VERBOSE) {
                    System.err.println("[dx12-java] [P31] " + loc + " depthTest: NEVER_PASS->GREATER_EQUAL (flipY)");
                    System.err.flush();
                }
            }
            writeDepthState(desc, dss);
        }

        // P31/P31c：shader Y-flip 会反转三角形绕序（CCW→CW），若仍按 CullMode=BACK 剔除，所有三角形被判为背面。
        // flipY pass 内所有管线都注入了 Y 翻转（见 Dx12ShaderCompiler），因此必须统一关闭剔除；
        // 仅按管线名匹配会漏掉 entity_solid / entity_translucent / entity_cutout_dissolve 等，
        // 表现为玩家预览人物整体消失或内外翻转。
        boolean cull = pipelineCull;
        boolean needsCullDisable = loc.contains("animate_sprite") || flipY;
        if (needsCullDisable) {
            cull = false;
            if (Dx12Native.LOG_VERBOSE) {
                System.err.println("[dx12-java] [P31] cull=false for " + loc + " (flipY=" + flipY + ")");
                System.err.flush();
            }
        }
        desc.putInt(topology.ordinal());
        desc.put((byte) (cull ? 1 : 0));
        desc.putInt(polygonMode.ordinal());

        desc.putInt(inputElements.size());
        for (int[] element : inputElements) {
            desc.putInt(element[0]);  // location
            desc.putInt(element[1]);  // binding
            desc.putInt(element[2]);  // format ordinal
            desc.putInt(element[3]);  // offset
            desc.putInt(element[4]);  // stride
            desc.putInt(element[5]);  // stepRate
        }

        desc.putInt(semanticCount);
        for (String sn : semanticNames) {
            byte[] snBytes = sn.getBytes(java.nio.charset.StandardCharsets.UTF_8);
            desc.putInt(snBytes.length);
            desc.put(snBytes);
        }

        desc.putInt(entries.size());
        for (int i = 0; i < entries.size(); i++) {
            Dx12BindGroupEntry entry = entries.get(i);
            byte type;
            switch (entry.type()) {
                case UNIFORM_BUFFER: type = 0; break;   // CBV
                case SAMPLED_IMAGE:  type = 1; break;   // SRV + sampler
                case TEXEL_BUFFER:   type = 2; break;   // SRV (texel buffer)
                default:             type = 0; break;
            }
            desc.put(type);
            desc.put((byte) i);   // reg = 条目序号（与 HLSL shader register 一一对应）
        }
        desc.flip();
        return desc;
    }

    /**
     * 写入一个颜色目标（12 字节）。{@code null}（withUnusedColorTargetState）
     * 表示该槽位未使用：format=-1（DXGI_FORMAT_UNKNOWN）、无混合、无写入。
     * 布局：format(4) + writeMask(1) + blendEnabled(1) + blend[6]。
     */
    private static void writeColorTarget(ByteBuffer desc, @Nullable ColorTargetState state,
        GpuFormat format) {
        if (state == null) {
            desc.putInt(-1);
            desc.put((byte) 0);  // writeMask
            desc.put((byte) 0);  // blendEnabled
            desc.put((byte) 0);  // srcColor
            desc.put((byte) 0);  // dstColor
            desc.put((byte) 0);  // colorOp
            desc.put((byte) 0);  // srcAlpha
            desc.put((byte) 0);  // dstAlpha
            desc.put((byte) 0);  // alphaOp
            return;
        }
        desc.putInt(format.ordinal());
        desc.put((byte) (state.writeMask() & 0xF));
        desc.put((byte) (state.blendFunction().isPresent() ? 1 : 0));
        if (state.blendFunction().isPresent()) {
            BlendFunction blend = state.blendFunction().get();
            desc.put((byte) blend.color().sourceFactor().ordinal());
            desc.put((byte) blend.color().destFactor().ordinal());
            desc.put((byte) blend.color().op().ordinal());
            desc.put((byte) blend.alpha().sourceFactor().ordinal());
            desc.put((byte) blend.alpha().destFactor().ordinal());
            desc.put((byte) blend.alpha().op().ordinal());
        } else {
            desc.put((byte) 0);
            desc.put((byte) 0);
            desc.put((byte) 0);
            desc.put((byte) 0);
            desc.put((byte) 0);
            desc.put((byte) 0);
        }
    }

    /** 写入深度模板状态：depthFormat + depthWrite + depthCompareOp（深度格式固定 D32_FLOAT）。 */
    private static void writeDepthState(ByteBuffer desc, DepthStencilState state) {
        desc.putInt(GpuFormat.D32_FLOAT.ordinal());
        desc.put((byte) (state.writeDepth() ? 1 : 0));
        desc.put((byte) state.depthTest().ordinal());
    }

    /** 着色器编译缓存键：id + 阶段 + defines（镜像官方 VulkanDevice.ShaderCompilationKey）。 */
    private record ShaderCompilationKey(Identifier id, ShaderType type, ShaderDefines defines) {
        @Override
        public String toString() {
            String s = this.id + " (" + this.type + ")";
            return this.defines.isEmpty() ? s : s + " with " + this.defines;
        }
    }

    // -----------------------------------------------------------------------
    // Helpers
    // -----------------------------------------------------------------------

    private static String parseAdapterName(String probe) {
        if (probe == null || probe.isBlank()) {
            return "D3D12 adapter";
        }
        int sep = probe.indexOf(" (");
        return sep < 0 ? probe : probe.substring(0, sep);
    }

    private static DeviceInfo buildDeviceInfo(String adapterName, long timestampFrequency) {
        float timestampPeriod = timestampFrequency > 0 ? 1.0f / (float) timestampFrequency : 1.0f;
        return new DeviceInfo(
            adapterName,  // name
            "D3D12",      // vendorName
            "D3D12 driver",  // driverInfo
            true,         // isZZeroToOne: D3D12 NDC depth is 0..1
            "DX12",       // backendName
            timestampPeriod,
            new DeviceLimits(16, 256, 16384, Long.MAX_VALUE, 4096, 4096, 65536),
            new DeviceFeatures(true, true, true, false, true, true, true, true, true),
            Set.of(),
            new HintsAndWorkarounds(false, false, false, false),
            DeviceType.DISCRETE  // heuristic; refine via DXGI adapter info
        );
    }

    /** 26.4 删除了 GlslPreprocessor；用 ShaderDefines 自带的 #define 指令。 */
    private static String injectDefines(String source, ShaderDefines defines) {
        if (defines == null || defines.isEmpty()) {
            return source;
        }
        String directives = defines.asSourceDirectives();
        int versionEnd = source.indexOf('\n');
        if (source.startsWith("#version") && versionEnd > 0) {
            return source.substring(0, versionEnd + 1) + directives
                + source.substring(versionEnd + 1);
        }
        return directives + source;
    }
}
