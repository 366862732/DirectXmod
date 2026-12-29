package com.xgdt.dx11.dx11;

import com.mojang.blaze3d.buffers.GpuBuffer;
import com.mojang.blaze3d.pipeline.CompiledRenderPipeline;
import com.mojang.blaze3d.pipeline.BlendFunction;
import com.mojang.blaze3d.pipeline.RenderPipeline;
import com.mojang.blaze3d.platform.DepthTestFunction;
import com.mojang.blaze3d.platform.DestFactor;
import com.mojang.blaze3d.platform.PolygonMode;
import com.mojang.blaze3d.platform.SourceFactor;
import com.mojang.blaze3d.shaders.ShaderSource;
import com.mojang.blaze3d.shaders.ShaderType;
import com.mojang.blaze3d.systems.CommandEncoder;
import com.mojang.blaze3d.systems.GpuDevice;
import com.mojang.blaze3d.textures.AddressMode;
import com.mojang.blaze3d.textures.FilterMode;
import com.mojang.blaze3d.textures.GpuSampler;
import com.mojang.blaze3d.textures.GpuTexture;
import com.mojang.blaze3d.textures.GpuTextureView;
import com.mojang.blaze3d.textures.TextureFormat;
import com.mojang.blaze3d.vertex.VertexFormat;
import com.mojang.blaze3d.vertex.VertexFormatElement;
import com.xgdt.dx11.config.Dx11Config;
import com.xgdt.dx11.terrain.CompactTerrainFormat;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.OptionalDouble;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;
import net.minecraft.client.renderer.ShaderDefines;
import net.minecraft.resources.Identifier;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * D3D11 {@link GpuDevice} for Minecraft 1.21.11.
 *
 * <p>All commands execute on the immediate context, so the command encoder is
 * effectively stateless.  Resources are tracked in a registry so a partial
 * shutdown still releases every native struct before the device itself is
 * destroyed.</p>
 */
final class Dx11Device implements GpuDevice {
    private static final Logger LOGGER = LoggerFactory.getLogger("gl4dx11");
    private static final Identifier TERRAIN_VERTEX_SHADER =
        Identifier.parse("minecraft:core/terrain");
    // Reused scratch for the per-frame glfwGetFramebufferSize call.  GLFW
    // writes the two outputs into the arrays it is handed, so width and height
    // must not share one array (that made both values the height and forced a
    // swapchain resize on every present).
    private static final int[] FRAMEBUFFER_WIDTH = new int[1];
    private static final int[] FRAMEBUFFER_HEIGHT = new int[1];
    // Resolved once: flipFrame used to run System.getProperty every frame.
    private static final String DEBUG_DUMP_DIR = resolveDebugDumpDir();
    /**
     * fxc optimization level used for stages that were retranslated from
     * compact SPIR-V or raw glslang SPIR-V.  O2 runs fxc's full scalar
     * optimizer while leaving control flow to fxc; level 1 skips most of that
     * optimizer and exists only as an A/B switch.  Loops in those
     * budget-demoted stages are pinned with {@code [loop]} before the first
     * compile attempt; ordinary stages rely on the failure-driven retry.
     * {@code DX11_FXC_LEVEL=1|2|3} overrides it for an A/B.
     */
    private static final int BOUNDED_FXC_LEVEL = resolveBoundedFxcLevel();

    private static int resolveBoundedFxcLevel() {
        String value = System.getenv("DX11_FXC_LEVEL");
        if (value != null) {
            try {
                int parsed = Integer.parseInt(value.trim());
                if (parsed >= 1 && parsed <= 3) {
                    return parsed;
                }
            } catch (NumberFormatException ignored) {
                // Fall through to the default.
            }
        }
        return 2;
    }

    /** Directory for the temporary first-frame BMP dumps, or null when disabled. */
    private static @Nullable String resolveDebugDumpDir() {
        String dir = System.getProperty("gl4dx11.debug.dumpDir");
        if (dir == null) {
            return null;
        }
        return dir.isEmpty() ? System.getProperty("user.dir") : dir;
    }

    private final long handle;
    private final boolean debugLogging = Dx11Config.debugLogging();
    private final String adapterName;
    private final String vendorName;
    private final String versionText;
    private final String rendererString;
    private final int maxTextureSize;
    private final Dx11ShaderCompiler shaderCompiler;
    /** Tier every stage starts at; {@code DX11_SHADER_OPT} pins it for A/B. */
    private final ShaderOptimization initialOptimization;
    private final Dx11CommandEncoder encoder;
    private final Set<Dx11Resource> resources =
        Collections.newSetFromMap(new IdentityHashMap<>());
    private final Map<Integer, Boolean> uavFormatSupport = new HashMap<>();
    private final Map<RenderPipeline, Dx11RenderPipeline> pipelineCache = new IdentityHashMap<>();
    /**
     * Lowest SPIR-V optimization tier that already fit the HLSL compile
     * budget for a shader stage.  A later pipeline variant that shares the
     * shader and defines starts directly at that tier instead of translating
     * and compiling the oversized performance module again.
     */
    private final Map<StageKey, ShaderOptimization> stageStartTiers = new HashMap<>();
    private final Map<ShaderKey, Dx11IntermediaryShaderModule> shaderCache = new HashMap<>();
    // Fullscreen compat programs are the shader-pack composite/final passes.
    // Their linked layout and HLSL interface explain a pass that samples the
    // wrong coordinate, so record each program once instead of once per
    // blend/depth variant.  The caps keep a large pack's log bounded.
    private static final int MAX_COMPAT_LOGGED_PROGRAMS = 64;
    private static final int MAX_COMPAT_DUMPED_PROGRAMS = 32;
    private final Set<Integer> compatLoggedPrograms = new HashSet<>();
    private final Set<Integer> compatDumpedPrograms = new HashSet<>();
    private @Nullable ShaderSource defaultShaderSource;
    private volatile boolean closed;
    private boolean vsync = true;
    private long frameCount;
    private long pipelineCompileCount;
    private long shaderCompileCount;

    private Dx11Device(long handle, String[] info, @Nullable ShaderSource defaultShaderSource) {
        this.handle = handle;
        this.adapterName = info[0];
        this.vendorName = info[1];
        this.versionText = info[2];
        this.maxTextureSize = Integer.parseInt(info[6]);
        this.rendererString = "D3D11 (" + shortFeatureLevel(this.versionText) + ") - " + this.adapterName;
        this.shaderCompiler = new Dx11ShaderCompiler();
        ShaderOptimization forced = ShaderOptimization.fromEnvironment();
        this.initialOptimization =
            forced == null ? ShaderOptimization.PERFORMANCE : forced;
        this.defaultShaderSource = defaultShaderSource;
        this.encoder = new Dx11CommandEncoder(this);
    }

    static Dx11Device create(long windowHandle, @Nullable ShaderSource shaderSource) {
        Dx11Config.applyFeatureLevelCap();
        Dx11Native.verifyAbi();
        long handle = Dx11Native.nativeCreateDevice(nativeWindowHandle(windowHandle));
        if (handle == 0L) {
            throw new IllegalStateException("nativeCreateDevice returned 0");
        }
        String[] info = Dx11Native.nativeGetDeviceInfo(handle);
        if (info == null || info.length < 7) {
            Dx11Native.nativeDestroyDevice(handle);
            throw new IllegalStateException("nativeGetDeviceInfo returned no data");
        }
        LOGGER.info(
            "[dx11] Created device: {} ({}, {}), max texture {}",
            info[0], info[1], info[2], info[6]);
        if (info.length > 7) {
            LOGGER.info("[dx11] Device state: {}", info[7]);
        }
        // WARP is always at least feature level 11_1, so the native shader
        // compiler prefers ps_5_0/vs_5_0 there.  Say which profile this
        // session will actually use, and which SPIR-V optimization tiers are
        // active, so a log alone identifies the codegen path under test.
        String forcedModel = System.getenv("DX11_SHADER_MODEL");
        boolean preferSm5 = !"4".equals(forcedModel)
            && (info[2].startsWith("D3D_FEATURE_LEVEL_11_")
                || info[2].startsWith("D3D_FEATURE_LEVEL_12_"));
        ShaderOptimization forcedOptimization = ShaderOptimization.fromEnvironment();
        LOGGER.info(
            "[dx11] Shader codegen: {} profiles (DX11_SHADER_MODEL={}), "
                + "SPIR-V optimization {} (DX11_HLSL_BUDGET={} chars performance, {} compact)",
            preferSm5 ? "SM5.0" : "SM4.x",
            forcedModel == null ? "auto" : forcedModel,
            forcedOptimization == null
                ? "auto performance->compact->none"
                : "forced " + forcedOptimization.label(),
            HlslCompileBudget.limit(),
            HlslCompileBudget.compactLimit());
        return new Dx11Device(handle, info, shaderSource);
    }

    /** Directory for the temporary first-frame BMP dumps, or null when disabled. */
    static @Nullable String debugDumpDir() {
        return DEBUG_DUMP_DIR;
    }

    /**
     * The renderer receives the GLFW window pointer, but DXGI needs the native
     * Win32 HWND.  They are not the same value on Windows.
     */
    private static long nativeWindowHandle(long windowHandle) {
        if (org.lwjgl.system.Platform.get() == org.lwjgl.system.Platform.WINDOWS) {
            return org.lwjgl.glfw.GLFWNativeWin32.glfwGetWin32Window(windowHandle);
        }
        return windowHandle;
    }

    private static String shortFeatureLevel(String level) {
        return level.startsWith("D3D_FEATURE_LEVEL_")
            ? "FL" + level.substring("D3D_FEATURE_LEVEL_".length())
            : level;
    }

    long nativeHandle() {
        return this.handle;
    }

    /** Shared GLSL-to-HLSL compiler; used by {@code GlCompatService} too. */
    Dx11ShaderCompiler shaderCompiler() {
        return this.shaderCompiler;
    }

    boolean isClosed() {
        return this.closed;
    }

    /**
     * D3D11 compute shaders require feature level 11.0. Feature level 10.x
     * hardware has no UAV or compute stage, so the GL layer must not advertise
     * {@code GL_ARB_compute_shader} there.
     */
    boolean supportsCompute() {
        return this.versionText.startsWith("D3D_FEATURE_LEVEL_11_")
            || this.versionText.startsWith("D3D_FEATURE_LEVEL_12_");
    }

    /** Whether the adapter can create a typed UAV for this native format. */
    boolean supportsUavFormat(int nativeFormatOrdinal) {
        if (!supportsCompute()) {
            return false;
        }
        return this.uavFormatSupport.computeIfAbsent(
            nativeFormatOrdinal,
            format -> Dx11Native.nativeSupportsUavFormat(this.handle, format));
    }

    void register(Dx11Resource resource) {
        if (this.closed) {
            resource.destroyNative();
            throw new IllegalStateException("Device is closed");
        }
        this.resources.add(resource);
    }

    void unregister(Dx11Resource resource) {
        this.resources.remove(resource);
    }

    void setVsync(boolean vsync) {
        this.vsync = vsync;
        if (!this.closed) {
            Dx11Native.nativeSetVsync(this.handle, vsync);
        }
    }

    boolean vsync() {
        return this.vsync;
    }

    /**
     * Presents the current back buffer.  The size comes from GLFW so this also
     * works on frames that did not call {@code presentTexture} (loading
     * screens).
     */
    void flipFrame(long windowHandle) {
        if (this.closed) {
            return;
        }
        // A close request means the window (and its swap chain) is on its way
        // out.  Presenting during that window is what turns a normal shutdown
        // into a watchdog timeout when the driver blocks in Present.
        if (org.lwjgl.glfw.GLFW.glfwWindowShouldClose(windowHandle)) {
            Dx11RenderPass.noteSharedContextChange();
            return;
        }
        // Clear first: GLFW leaves the outputs untouched on a bad window
        // handle, and a stale size would present with the previous swapchain.
        FRAMEBUFFER_WIDTH[0] = 0;
        FRAMEBUFFER_HEIGHT[0] = 0;
        org.lwjgl.glfw.GLFW.glfwGetFramebufferSize(
            windowHandle, FRAMEBUFFER_WIDTH, FRAMEBUFFER_HEIGHT);
        final int width = FRAMEBUFFER_WIDTH[0];
        final int height = FRAMEBUFFER_HEIGHT[0];
        final long frame = ++this.frameCount;
        if (this.debugLogging && (frame <= 5 || frame % 600 == 0)) {
            LOGGER.info("[dx11] flipFrame #{} size={}x{} vsync={}",
                frame, width, height, this.vsync);
        }
        String dumpDir = debugDumpDir();
        if (frame == 1 && dumpDir != null) {
            try {
                Dx11Native.nativeDumpBackBuffer(this.handle, dumpDir + "/dx11-backbuffer.bmp");
                LOGGER.info("[dx11] Dumped back buffer to {}/dx11-backbuffer.bmp", dumpDir);
            } catch (RuntimeException e) {
                LOGGER.warn("[dx11] Could not dump the back buffer", e);
            }
        }
        if (!Dx11Native.nativePresent(this.handle, width, height)) {
            LOGGER.warn("[dx11] Present failed");
        } else if (this.debugLogging && frame <= 5) {
            LOGGER.info("[dx11] flipFrame #{} presented ({})",
                frame, Dx11Native.nativeGetPresentInfo(this.handle));
        }
        // Present binds the swap-chain back buffer and unbinds SRVs that point
        // at it; a render pass kept open across frames must restore its own.
        Dx11RenderPass.noteSharedContextChange();
    }

    Dx11CommandEncoder encoder() {
        return this.encoder;
    }

    Dx11RenderPipeline getOrCompilePipeline(RenderPipeline pipeline) {
        Dx11RenderPipeline cached = this.pipelineCache.get(pipeline);
        if (cached != null) {
            return cached;
        }
        final long index = ++this.pipelineCompileCount;
        final long start = System.nanoTime();
        if (index <= 40) {
            LOGGER.info("[dx11] Compiling pipeline #{} {}", index, pipeline.getLocation());
        }
        Dx11RenderPipeline compiled = this.compilePipeline(pipeline);
        this.pipelineCache.put(pipeline, compiled);
        if (index <= 40) {
            LOGGER.info(
                "[dx11] Compiled pipeline #{} {} in {} ms (valid={})",
                index,
                pipeline.getLocation(),
                (System.nanoTime() - start) / 1_000_000L,
                compiled.isValid());
        }
        return compiled;
    }

    @Override
    public CommandEncoder createCommandEncoder() {
        return this.encoder;
    }

    @Override
    public GpuSampler createSampler(
        AddressMode addressModeU,
        AddressMode addressModeV,
        FilterMode minFilter,
        FilterMode magFilter,
        int maxAnisotropy,
        OptionalDouble maxLod) {
        return Dx11Sampler.allocate(
            this, addressModeU, addressModeV, minFilter, magFilter, maxAnisotropy, maxLod);
    }

    @Override
    public GpuTexture createTexture(
        @Nullable Supplier<String> label,
        int usage,
        TextureFormat format,
        int width,
        int height,
        int depthOrLayers,
        int mipLevels) {
        return new Dx11Texture(
            this, label == null ? null : label.get(), usage, format,
            width, height, depthOrLayers, mipLevels);
    }

    @Override
    public GpuTexture createTexture(
        @Nullable String label,
        int usage,
        TextureFormat format,
        int width,
        int height,
        int depthOrLayers,
        int mipLevels) {
        return new Dx11Texture(
            this, label, usage, format, width, height, depthOrLayers, mipLevels);
    }

    /**
     * Creates a texture with a native format that the vanilla
     * {@link TextureFormat} enum cannot name. {@code format} is only metadata
     * (for example RED8 for an R32F texture); the native path uses
     * {@code nativeFormatOrdinal} and {@code nativeBytesPerPixel}.
     */
    GpuTexture createTextureWithNativeFormat(
        @Nullable Supplier<String> label,
        int usage,
        TextureFormat format,
        int nativeFormatOrdinal,
        int nativeBytesPerPixel,
        int width,
        int height,
        int depthOrLayers,
        int mipLevels) {
        if (supportsUavFormat(nativeFormatOrdinal)) {
            usage |= Dx11Native.USAGE_STORAGE_IMAGE;
        }
        return new Dx11Texture(
            this, label == null ? null : label.get(), usage, format,
            nativeFormatOrdinal, nativeBytesPerPixel,
            width, height, depthOrLayers, mipLevels);
    }

    /**
     * Creates a real volume texture for a GL {@code sampler3D}. Depth is a
     * volume dimension, not a layer count: a 2D array cannot reproduce
     * trilinear filtering across Z.
     */
    GpuTexture createTexture3DWithNativeFormat(
        @Nullable Supplier<String> label,
        int usage,
        TextureFormat format,
        int nativeFormatOrdinal,
        int nativeBytesPerPixel,
        int width,
        int height,
        int depth,
        int mipLevels) {
        if (supportsUavFormat(nativeFormatOrdinal)) {
            usage |= Dx11Native.USAGE_STORAGE_IMAGE;
        }
        return new Dx11Texture(
            this, label == null ? null : label.get(), usage, format,
            nativeFormatOrdinal, nativeBytesPerPixel,
            width, height, depth, mipLevels, true);
    }

    @Override
    public GpuTextureView createTextureView(GpuTexture texture) {
        return new Dx11TextureView(
            this, (Dx11Texture) texture, 0, texture.getMipLevels());
    }

    @Override
    public GpuTextureView createTextureView(GpuTexture texture, int baseMipLevel, int mipLevels) {
        return new Dx11TextureView(
            this, (Dx11Texture) texture, baseMipLevel, mipLevels);
    }

    @Override
    public GpuBuffer createBuffer(
        @Nullable Supplier<String> label, int usage, long size) {
        String text = label == null ? null : label.get();
        return new Dx11Buffer(this, text, usage, size);
    }

    @Override
    public GpuBuffer createBuffer(
        @Nullable Supplier<String> label, int usage, ByteBuffer data) {
        String text = label == null ? null : label.get();
        return new Dx11Buffer(this, text, usage, data);
    }

    /**
     * Creates storage of {@code size} bytes and copies only the supplied
     * prefix. GL's {@code glBufferData(target, size, data)} allocates the full
     * declared store even when {@code data} is shorter; D3D11 resources must
     * have the same byte length or later writes and fetches run past the end.
     */
    public GpuBuffer createBuffer(
        @Nullable Supplier<String> label, int usage, long size,
        @Nullable ByteBuffer initial) {
        return new Dx11Buffer(
            this, label == null ? null : label.get(), usage, size, initial);
    }

    @Override
    public String getImplementationInformation() {
        return this.rendererString;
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
    public String getVendor() {
        return this.vendorName;
    }

    @Override
    public String getBackendName() {
        return "D3D11";
    }

    @Override
    public String getVersion() {
        return this.versionText;
    }

    @Override
    public String getRenderer() {
        return this.rendererString;
    }

    @Override
    public int getMaxTextureSize() {
        return this.maxTextureSize;
    }

    @Override
    public int getUniformOffsetAlignment() {
        // Matches DynamicUniformStorage's 256-byte slices.
        return 256;
    }

    @Override
    public CompiledRenderPipeline precompilePipeline(
        RenderPipeline pipeline, @Nullable ShaderSource shaderSource) {
        if (shaderSource != null) {
            this.defaultShaderSource = shaderSource;
        }
        return this.getOrCompilePipeline(pipeline);
    }

    @Override
    public void clearPipelineCache() {
        List<Dx11RenderPipeline> pipelines = new ArrayList<>(this.pipelineCache.values());
        this.pipelineCache.clear();
        for (Dx11RenderPipeline pipeline : pipelines) {
            pipeline.close();
        }
        for (Dx11IntermediaryShaderModule module : this.shaderCache.values()) {
            module.close();
        }
        this.shaderCache.clear();
        this.shaderCompiler.clearIntermediaryCache();
        this.stageStartTiers.clear();
        CompactTerrainFormat.resetShaderInputs();
        com.xgdt.dx11.terrain.TerrainPipelines.reset();
    }

    @Override
    public List<String> getEnabledExtensions() {
        return List.of("D3D11", "SM4.0");
    }

    @Override
    public int getMaxSupportedAnisotropy() {
        return 16;
    }

    @Override
    public void close() {
        if (this.closed) {
            return;
        }
        this.closed = true;
        List<Dx11Resource> snapshot = new ArrayList<>(this.resources);
        this.resources.clear();
        for (Dx11Resource resource : snapshot) {
            try {
                resource.destroyNative();
            } catch (Throwable t) {
                LOGGER.warn("[dx11] Failed to destroy resource", t);
            }
        }
        this.pipelineCache.clear();
        for (Dx11IntermediaryShaderModule module : this.shaderCache.values()) {
            module.close();
        }
        this.shaderCache.clear();
        this.stageStartTiers.clear();
        this.shaderCompiler.close();
        Dx11Native.nativeDestroyDevice(this.handle);
        LOGGER.info("[dx11] Device closed");
    }

    // -----------------------------------------------------------------------
    // Pipeline compilation
    // -----------------------------------------------------------------------
    private Dx11RenderPipeline compilePipeline(RenderPipeline pipeline) {
        try {
            ShaderSource source = this.defaultShaderSource;
            if (source == null) {
                throw new Dx11ShaderCompileException("No ShaderSource available");
            }
            String vertexSource = source.get(pipeline.getVertexShader(), ShaderType.VERTEX);
            String fragmentSource = source.get(pipeline.getFragmentShader(), ShaderType.FRAGMENT);
            if (vertexSource == null || fragmentSource == null) {
                throw new Dx11ShaderCompileException(
                    "Missing shader source for " + pipeline.getLocation());
            }
            ShaderDefines defines = pipeline.getShaderDefines();
            ShaderOptimization vertexStart = this.stageStartTier(
                pipeline.getVertexShader(), ShaderType.VERTEX, defines);
            ShaderOptimization fragmentStart = this.stageStartTier(
                pipeline.getFragmentShader(), ShaderType.FRAGMENT, defines);
            Dx11IntermediaryShaderModule vertex = this.getOrCompileShader(
                pipeline.getVertexShader(), ShaderType.VERTEX, defines, vertexSource,
                vertexStart);
            Dx11IntermediaryShaderModule fragment = this.getOrCompileShader(
                pipeline.getFragmentShader(), ShaderType.FRAGMENT, defines, fragmentSource,
                fragmentStart);
            Dx11CompiledShader compiled = this.shaderCompiler.compile(pipeline, vertex, fragment);
            ShaderOptimization vertexTier = vertex.appliedOptimization();
            ShaderOptimization fragmentTier = fragment.appliedOptimization();
            int initialVertexChars = compiled.vertexHlsl().length();
            int initialFragmentChars = compiled.fragmentHlsl().length();
            // The full performance pipeline inlines every function at the
            // entry point.  When that expands a stage past the size fxc can
            // optimize in bounded time, first retry just the offending stage
            // with the compact pipeline (every performance pass except
            // exhaustive inlining): it still optimizes the SPIR-V while
            // keeping the call structure SPIRV-Cross emits as bounded HLSL.
            // A stage that is still oversized drops to raw glslang output.
            boolean budgetDemoted = false;
            boolean modulesChanged = false;
            if (vertexTier == ShaderOptimization.PERFORMANCE
                && HlslCompileBudget.exceeds(compiled.vertexHlsl())) {
                vertex = this.getOrCompileShader(
                    pipeline.getVertexShader(), ShaderType.VERTEX, defines,
                    vertexSource, ShaderOptimization.COMPACT);
                vertexTier = vertex.appliedOptimization();
                budgetDemoted = true;
                modulesChanged = true;
            }
            if (fragmentTier == ShaderOptimization.PERFORMANCE
                && HlslCompileBudget.exceeds(compiled.fragmentHlsl())) {
                fragment = this.getOrCompileShader(
                    pipeline.getFragmentShader(), ShaderType.FRAGMENT, defines,
                    fragmentSource, ShaderOptimization.COMPACT);
                fragmentTier = fragment.appliedOptimization();
                budgetDemoted = true;
                modulesChanged = true;
            }
            if (modulesChanged) {
                compiled = this.shaderCompiler.compile(pipeline, vertex, fragment);
                modulesChanged = false;
            }
            boolean demoteVertex =
                vertexTier == ShaderOptimization.COMPACT
                    && HlslCompileBudget.exceedsCompact(compiled.vertexHlsl());
            boolean demoteFragment =
                fragmentTier == ShaderOptimization.COMPACT
                    && HlslCompileBudget.exceedsCompact(compiled.fragmentHlsl());
            if (demoteVertex) {
                vertex = this.getOrCompileShader(
                    pipeline.getVertexShader(), ShaderType.VERTEX, defines,
                    vertexSource, ShaderOptimization.NONE);
                vertexTier = vertex.appliedOptimization();
                budgetDemoted = true;
                modulesChanged = true;
            }
            if (demoteFragment) {
                fragment = this.getOrCompileShader(
                    pipeline.getFragmentShader(), ShaderType.FRAGMENT, defines,
                    fragmentSource, ShaderOptimization.NONE);
                fragmentTier = fragment.appliedOptimization();
                budgetDemoted = true;
                modulesChanged = true;
            }
            if (modulesChanged) {
                compiled = this.shaderCompiler.compile(pipeline, vertex, fragment);
            }
            // Remember a stage's lowered tier so the next pipeline variant
            // that shares this shader and define set skips the oversized
            // attempt and its second SPIR-V translation.
            if (vertexTier != this.initialOptimization) {
                this.stageStartTiers.put(
                    new StageKey(pipeline.getVertexShader(), ShaderType.VERTEX, defines),
                    vertexTier);
            }
            if (fragmentTier != this.initialOptimization) {
                this.stageStartTiers.put(
                    new StageKey(pipeline.getFragmentShader(), ShaderType.FRAGMENT, defines),
                    fragmentTier);
            }
            if (budgetDemoted) {
                LOGGER.info(
                    "[dx11] pipeline {} HLSL exceeded the compile budget "
                        + "(performance {} / compact {} chars); "
                        + "vs {} -> {} chars, ps {} -> {} chars; "
                        + "shader optimization vs={} ps={}",
                    pipeline.getLocation(),
                    HlslCompileBudget.limit(),
                    HlslCompileBudget.compactLimit(),
                    initialVertexChars,
                    compiled.vertexHlsl().length(),
                    initialFragmentChars,
                    compiled.fragmentHlsl().length(),
                    vertexTier.label(),
                    fragmentTier.label());
            }
            // Validate the final vertex interface: the fallback above may
            // have retranslated the stage, and the unoptimized module is the
            // one whose inputs the native pipeline will consume.
            Set<String> usedInputs = vertex.usedInputNames();
            if (pipeline.getVertexFormat() == CompactTerrainFormat.FORMAT) {
                // A shader pack that reads Normal or any other dropped input
                // cannot be drawn with 24-byte vertices, even if an earlier
                // variant looked compatible.
                if (!CompactTerrainFormat.acceptsShaderInputs(usedInputs)) {
                    LOGGER.info(
                        "[dx11-perf] Compact pipeline {} rejected; terrain shader reads {}",
                        pipeline.getLocation(),
                        usedInputs);
                    return Dx11RenderPipeline.invalid(this, pipeline);
                }
                CompactTerrainFormat.noteTerrainShaderInputs(usedInputs);
            } else if (pipeline.getVertexShader().equals(TERRAIN_VERTEX_SHADER)) {
                // Record the vanilla terrain interface so uploads can avoid
                // even trying compact mode for a known-incompatible pack.
                CompactTerrainFormat.noteTerrainShaderInputs(usedInputs);
            }
            this.maybeDumpCompatShaders(pipeline, vertexSource, fragmentSource, compiled);
            return this.createNativePipeline(pipeline, compiled, vertexTier, fragmentTier);
        } catch (Dx11ShaderCompileException | RuntimeException e) {
            LOGGER.error("[dx11] Couldn't compile pipeline {}", pipeline.getLocation(), e);
            return Dx11RenderPipeline.invalid(this, pipeline);
        }
    }

    /**
     * Whether this is one of the compatibility layer's fullscreen-quad
     * programs: the synthetic compat namespace, quad topology and exactly the
     * Position/UV0 pair every shader-pack composite and final pass declares.
     * Matching the layout instead of a program id keeps the diagnostic free of
     * pack-specific names.
     */
    private static boolean isCompatFullscreenPipeline(
        RenderPipeline pipeline, List<String> inputs) {
        Identifier location = pipeline.getLocation();
        if (!"gl4dx11-glcompat".equals(location.getNamespace())
            || !location.getPath().startsWith("pipelines/")) {
            return false;
        }
        if (pipeline.getVertexFormatMode() != VertexFormat.Mode.QUADS
            || inputs.size() != 2) {
            return false;
        }
        boolean position = false;
        boolean uv = false;
        for (String input : inputs) {
            position |= input.equals("Position") || input.endsWith("_Position");
            uv |= input.equals("UV0") || input.endsWith("_UV0");
        }
        return position && uv;
    }

    /**
     * A chunk-style compat pipeline carries a packed multi-attribute vertex
     * layout, so its translated HLSL is the only way to check position decode,
     * {@code mc_midTexCoord} normalization and the matrix uniforms the shader
     * actually received. Fullscreen passes are dumped separately.
     */
    private static boolean isCompatChunkPipeline(
        RenderPipeline pipeline, List<String> inputs) {
        Identifier location = pipeline.getLocation();
        if (!"gl4dx11-glcompat".equals(location.getNamespace())
            || !location.getPath().startsWith("pipelines/")) {
            return false;
        }
        if (pipeline.getVertexFormatMode() != VertexFormat.Mode.QUADS
            || inputs.size() < 5) {
            return false;
        }
        boolean position = false;
        boolean uv = false;
        boolean chunkData = false;
        for (String input : inputs) {
            position |= input.equals("a_Position") || input.equals("Position")
                || input.endsWith("_Position");
            uv |= input.equals("a_TexCoord") || input.equals("UV0")
                || input.endsWith("_UV0");
            chunkData |= input.contains("mc_Entity")
                || input.contains("mc_midTexCoord")
                || input.equals("a_Color");
        }
        return position && uv && chunkData;
    }

    /** The GL program id encoded in a synthetic {@code pipelines/<id>/<n>} path. */
    private static int compatProgramId(RenderPipeline pipeline) {
        String[] parts = pipeline.getLocation().getPath().split("/");
        if (parts.length < 3) {
            return -1;
        }
        try {
            return Integer.parseInt(parts[1]);
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    /**
     * Writes the transformed GLSL and generated HLSL for the first fullscreen
     * compat programs into the probe directory. The log records the linked
     * interface; these files show the exact code fxc received, which is the
     * only way to tell a translator problem from a runtime binding problem.
     */
    private void maybeDumpCompatShaders(
        RenderPipeline pipeline,
        String vertexSource,
        String fragmentSource,
        Dx11CompiledShader compiled) {
        if (!GlCompatService.probesEnabled()) {
            return;
        }
        boolean fullscreen =
            isCompatFullscreenPipeline(pipeline, compiled.vertexInputNames());
        boolean chunk =
            !fullscreen && isCompatChunkPipeline(pipeline, compiled.vertexInputNames());
        if (!fullscreen && !chunk) {
            return;
        }
        int program = compatProgramId(pipeline);
        Path root = GlCompatService.probeDirectory();
        if (program < 0 || root == null) {
            return;
        }
        synchronized (this.compatDumpedPrograms) {
            if (this.compatDumpedPrograms.size() >= MAX_COMPAT_DUMPED_PROGRAMS
                || !this.compatDumpedPrograms.add(program)) {
                return;
            }
        }
        Path directory = root.resolve(
            fullscreen ? "compat-pass-" + program : "compat-pass-" + program + "-terrain");
        try {
            Files.createDirectories(directory);
            Files.writeString(
                directory.resolve("pipeline.txt"),
                "location=" + pipeline.getLocation()
                    + "\nmode=" + pipeline.getVertexFormatMode()
                    + "\nstride=" + pipeline.getVertexFormat().getVertexSize()
                    + "\ninputs=" + compiled.vertexInputNames()
                    + "\n",
                StandardCharsets.UTF_8);
            Files.writeString(
                directory.resolve("vertex.glsl"), vertexSource, StandardCharsets.UTF_8);
            Files.writeString(
                directory.resolve("fragment.glsl"), fragmentSource, StandardCharsets.UTF_8);
            Files.writeString(
                directory.resolve("vertex.hlsl"), compiled.vertexHlsl(), StandardCharsets.UTF_8);
            Files.writeString(
                directory.resolve("fragment.hlsl"), compiled.fragmentHlsl(), StandardCharsets.UTF_8);
            LOGGER.info(
                "[dx11] Dumped compat pass sources for program #{} to {}", program, directory);
        } catch (IOException | RuntimeException e) {
            LOGGER.warn(
                "[dx11] Could not dump compat pass sources for program #{}", program, e);
        }
    }

    /**
     * Logs the linked input layout and the SPIRV-Cross interface blocks of one
     * fullscreen compat program. The struct declarations are what fxc actually
     * compiles: they show whether {@code texCoord} keeps its
     * {@code noperspective} qualifier and whether the vertex output and
     * fragment input agree on semantics.
     */
    private void maybeLogCompatPipeline(
        RenderPipeline pipeline,
        List<String> vertexInputs,
        String[] semantics,
        int[] semanticIndices,
        int[] formats,
        int[] offsets,
        int stride,
        String vertexHlsl,
        String fragmentHlsl) {
        boolean fullscreen = isCompatFullscreenPipeline(pipeline, vertexInputs);
        if (!fullscreen && !isCompatChunkPipeline(pipeline, vertexInputs)) {
            return;
        }
        int program = compatProgramId(pipeline);
        if (program < 0) {
            return;
        }
        synchronized (this.compatLoggedPrograms) {
            if (this.compatLoggedPrograms.size() >= MAX_COMPAT_LOGGED_PROGRAMS
                || !this.compatLoggedPrograms.add(program)) {
                return;
            }
        }
        StringBuilder text = new StringBuilder(256);
        text.append("compat pipeline program=#").append(program)
            .append(" location=").append(pipeline.getLocation())
            .append(" mode=").append(pipeline.getVertexFormatMode())
            .append(" stride=").append(stride)
            .append(" inputs=[");
        for (int i = 0; i < vertexInputs.size(); ++i) {
            if (i > 0) {
                text.append(' ');
            }
            text.append(vertexInputs.get(i)).append(':')
                .append(semantics[i]).append(semanticIndices[i])
                .append("/dxgi").append(formats[i]).append('@').append(offsets[i]);
        }
        text.append(']');
        LOGGER.info("[dx11] {}", text);
        logHlslStruct(program, "vertex", "SPIRV_Cross_Input", vertexHlsl);
        logHlslStruct(program, "vertex", "SPIRV_Cross_Output", vertexHlsl);
        logHlslStruct(program, "fragment", "SPIRV_Cross_Input", fragmentHlsl);
        logHlslStruct(program, "fragment", "SPIRV_Cross_Output", fragmentHlsl);
    }

    private static void logHlslStruct(
        int program, String stage, String name, String hlsl) {
        String block = extractStruct(hlsl, name);
        if (block == null) {
            LOGGER.info(
                "[dx11] compat pipeline program=#{} {} {}: <absent>", program, stage, name);
            return;
        }
        LOGGER.info(
            "[dx11] compat pipeline program=#{} {} {}:\n{}", program, stage, name, block);
    }

    private static @Nullable String extractStruct(String hlsl, String name) {
        int start = hlsl.indexOf("struct " + name);
        if (start < 0) {
            return null;
        }
        int open = hlsl.indexOf('{', start);
        if (open < 0) {
            return null;
        }
        int depth = 0;
        for (int i = open; i < hlsl.length(); ++i) {
            char c = hlsl.charAt(i);
            if (c == '{') {
                ++depth;
            } else if (c == '}' && --depth == 0) {
                return hlsl.substring(start, i + 1);
            }
        }
        return null;
    }

    private ShaderOptimization stageStartTier(
        Identifier id, ShaderType type, ShaderDefines defines) {
        ShaderOptimization remembered =
            this.stageStartTiers.get(new StageKey(id, type, defines));
        return remembered == null ? this.initialOptimization : remembered;
    }

    private Dx11IntermediaryShaderModule getOrCompileShader(
        Identifier id, ShaderType type, ShaderDefines defines, String source)
        throws Dx11ShaderCompileException {
        return this.getOrCompileShader(id, type, defines, source, this.initialOptimization);
    }

    /**
     * Compiles (or reuses) one stage at an explicit optimization level.  The
     * level is part of the cache key so a compact or unoptimized stage is
     * never handed to a pipeline that wants the performance form, and later
     * pipelines that share the shader do not pay for the retry again.
     */
    private Dx11IntermediaryShaderModule getOrCompileShader(
        Identifier id, ShaderType type, ShaderDefines defines, String source,
        ShaderOptimization optimization) throws Dx11ShaderCompileException {
        ShaderKey key = new ShaderKey(id, type, defines, optimization);
        Dx11IntermediaryShaderModule cached = this.shaderCache.get(key);
        if (cached != null) {
            return cached;
        }
        final long index = ++this.shaderCompileCount;
        final long start = System.nanoTime();
        if (index <= 80) {
            LOGGER.info("[dx11] Compiling {} shader #{} {}{}",
                type, index, id,
                optimization == ShaderOptimization.PERFORMANCE
                    ? "" : " (" + optimization.label() + ")");
        }
        Dx11IntermediaryShaderModule module = this.shaderCompiler.createIntermediary(
            id.toString(), source, type, defines, optimization);
        this.shaderCache.put(key, module);
        if (index <= 80) {
            LOGGER.info(
                "[dx11] Compiled {} shader #{} {} in {} ms",
                type,
                index,
                id,
                (System.nanoTime() - start) / 1_000_000L);
        }
        return module;
    }

    private Dx11RenderPipeline createNativePipeline(
        RenderPipeline pipeline, Dx11CompiledShader compiled,
        ShaderOptimization vertexTier, ShaderOptimization fragmentTier) {
        VertexFormat format = pipeline.getVertexFormat();
        List<String> vertexInputs = compiled.vertexInputNames();
        int elementCount = vertexInputs.size();
        String[] semantics = new String[elementCount];
        int[] semanticIndices = new int[elementCount];
        int[] formats = new int[elementCount];
        int[] offsets = new int[elementCount];
        int[] inputSlots = new int[elementCount];
        int[] inputSlotClasses = new int[elementCount];
        int[] inputStepRates = new int[elementCount];
        int vertexStride = format.getVertexSize();
        int[] slotStrides = new int[16];
        slotStrides[0] = format.getVertexSize();

        // Compat formats register the exact DXGI format and byte offset for
        // every attribute: a VertexFormatElement cannot express the GL
        // normalized/integer flag, and two attributes may share one element
        // shape while needing different native formats (for example a
        // normalized colour and an integer light/material both use ubyte4).
        GlCompatService.CompatVertexLayout compatLayout = GlCompatService.vertexLayout(pipeline);
        if (compatLayout != null) {
            Map<String, GlCompatService.CompatVertexInput> byName = new HashMap<>();
            for (GlCompatService.CompatVertexInput input : compatLayout.inputs()) {
                byName.put(input.name(), input);
            }
            for (int i = 0; i < elementCount; ++i) {
                String inputName = vertexInputs.get(i);
                GlCompatService.CompatVertexInput input = byName.get(inputName);
                if (input == null) {
                    throw new IllegalStateException(
                        "Shader input " + inputName + " has no compat layout entry in "
                            + pipeline.getLocation());
                }
                semantics[i] = i == 0 ? "POSITION" : "TEXCOORD";
                semanticIndices[i] = i == 0 ? 0 : i - 1;
                formats[i] = input.dxgiFormat();
                offsets[i] = input.offset();
                inputSlots[i] = Math.max(0, Math.min(15, input.inputSlot()));
                inputSlotClasses[i] = input.inputSlotClass() == 1 ? 1 : 0;
                inputStepRates[i] = Math.max(0, input.stepRate());
            }
            vertexStride = compatLayout.stride();
            for (int slot = 0; slot < 16; ++slot) {
                slotStrides[slot] = compatLayout.stride(slot);
            }
            if (slotStrides[0] == 0) {
                slotStrides[0] = vertexStride;
            }
        } else {
            List<VertexFormatElement> elements = format.getElements();
            List<String> elementNames = format.getElementAttributeNames();
            for (int i = 0; i < elementCount; ++i) {
                String inputName = vertexInputs.get(i);
                int elementIndex = elementNames.indexOf(inputName);
                if (elementIndex < 0) {
                    throw new IllegalStateException(
                        "Shader input " + inputName + " has no vertex format element in "
                            + pipeline.getLocation());
                }
                VertexFormatElement element = elements.get(elementIndex);
                semantics[i] = i == 0 ? "POSITION" : "TEXCOORD";
                semanticIndices[i] = i == 0 ? 0 : i - 1;
                formats[i] = dxgiFormat(element);
                offsets[i] = format.getOffset(element);
            }
        }

        boolean blend = pipeline.getBlendFunction().isPresent();
        int srcColor = 2;  // D3D11_BLEND_ONE
        int dstColor = 1;  // D3D11_BLEND_ZERO
        int srcAlpha = 2;
        int dstAlpha = 1;
        if (blend) {
            var blendFunction = pipeline.getBlendFunction().get();
            srcColor = blendFactor(blendFunction.sourceColor(), false);
            dstColor = blendFactor(blendFunction.destColor(), false);
            srcAlpha = blendFactor(blendFunction.sourceAlpha(), true);
            dstAlpha = blendFactor(blendFunction.destAlpha(), true);
        }

        boolean depthTest = pipeline.getDepthTestFunction() != DepthTestFunction.NO_DEPTH_TEST;
        int depthFunc = depthFunction(pipeline.getDepthTestFunction());
        Integer depthFuncOverride = GlCompatService.depthFuncOverride(pipeline);
        if (depthFuncOverride != null) {
            depthFunc = depthFuncOverride;
        }
        boolean cull = pipeline.isCull();
        int fillMode = pipeline.getPolygonMode() == PolygonMode.WIREFRAME ? 2 : 3;
        int colorWriteMask = (pipeline.isWriteColor() ? 7 : 0)
            | (pipeline.isWriteAlpha() ? 8 : 0);

        List<GlCompatService.CompatBlendTarget> blendTargets =
            GlCompatService.blendTargets(pipeline);
        int[] blendTargetData = null;
        if (blendTargets != null && !blendTargets.isEmpty()) {
            blendTargetData = new int[blendTargets.size() * 8];
            for (int i = 0; i < blendTargets.size(); ++i) {
                GlCompatService.CompatBlendTarget target = blendTargets.get(i);
                int base = i * 8;
                blendTargetData[base] = target.blend() ? 1 : 0;
                if (target.blend()) {
                    BlendFunction function = target.function();
                    blendTargetData[base + 1] = blendFactor(function.sourceColor(), false);
                    blendTargetData[base + 2] = blendFactor(function.destColor(), false);
                    blendTargetData[base + 3] = blendFactor(function.sourceAlpha(), true);
                    blendTargetData[base + 4] = blendFactor(function.destAlpha(), true);
                } else {
                    blendTargetData[base + 1] = 2;  // ONE
                    blendTargetData[base + 2] = 1;  // ZERO
                    blendTargetData[base + 3] = 2;
                    blendTargetData[base + 4] = 1;
                }
                blendTargetData[base + 5] = blendOperation(target.equationColor());
                blendTargetData[base + 6] = blendOperation(target.equationAlpha());
                blendTargetData[base + 7] = target.writeMask() & 0xF;
            }
        }

        // fxc aborts a shader when it cannot unroll a compile-time-sized loop
        // (shader packs contain 70..180 iteration ray marches, and one cloud
        // stage can contain several).  Retry the failing stage with [loop] on
        // every one of its loops, so ordinary pipelines keep fxc's unrolling.
        // A stage the compile budget demoted to compact or raw HLSL is pinned
        // up front: that path is already the known-large one, and letting it
        // fail after a full fxc run would pay the compile twice.
        String vertexHlsl = compiled.vertexHlsl();
        String fragmentHlsl = compiled.fragmentHlsl();
        // Each stage gets its own fxc level: a huge pixel shader must not
        // downgrade a small vertex shader that was never retranslated.
        int vertexFxcLevel = fxcLevel(vertexTier);
        int fragmentFxcLevel = fxcLevel(fragmentTier);
        this.maybeLogCompatPipeline(
            pipeline, vertexInputs, semantics, semanticIndices, formats, offsets,
            vertexStride, vertexHlsl, fragmentHlsl);
        boolean vertexDemoted = vertexTier != this.initialOptimization;
        boolean fragmentDemoted = fragmentTier != this.initialOptimization;
        if (vertexDemoted || fragmentDemoted) {
            String pinnedVertex = vertexDemoted
                ? HlslLoopControl.annotateAll(vertexHlsl) : vertexHlsl;
            String pinnedFragment = fragmentDemoted
                ? HlslLoopControl.annotateAll(fragmentHlsl) : fragmentHlsl;
            int pinnedLoops = HlslLoopControl.countLoops(pinnedVertex)
                - HlslLoopControl.countLoops(vertexHlsl)
                + HlslLoopControl.countLoops(pinnedFragment)
                - HlslLoopControl.countLoops(fragmentHlsl);
            if (pinnedLoops > 0) {
                LOGGER.info(
                    "[dx11] pre-annotated {} loop(s) with [loop] in budget-demoted {} of {}",
                    pinnedLoops,
                    vertexDemoted && fragmentDemoted
                        ? "vs and ps" : (vertexDemoted ? "vs" : "ps"),
                    pipeline.getLocation());
                vertexHlsl = pinnedVertex;
                fragmentHlsl = pinnedFragment;
            }
        }
        long nativePipeline = 0L;
        long nativeStart = System.nanoTime();
        for (int attempt = 0; ; ++attempt) {
            try {
                nativePipeline = Dx11Native.nativeCreatePipeline(
                    this.handle,
                    pipeline.getLocation().toString(),
                    vertexHlsl,
                    fragmentHlsl,
                    vertexStride,
                    topology(pipeline.getVertexFormatMode()),
                    semantics,
                    semanticIndices,
                    formats,
                    offsets,
                    inputSlots,
                    inputSlotClasses,
                    inputStepRates,
                    slotStrides,
                    compiled.uniformSizes(),
                    compiled.usesVertexId(),
                    blend,
                    srcColor,
                    dstColor,
                    srcAlpha,
                    dstAlpha,
                    blendTargetData,
                    depthTest,
                    pipeline.isWriteDepth(),
                    depthFunc,
                    cull,
                    fillMode,
                    Math.round(pipeline.getDepthBiasConstant()),
                    pipeline.getDepthBiasScaleFactor(),
                    colorWriteMask,
                    vertexFxcLevel,
                    fragmentFxcLevel);
                break;
            } catch (RuntimeException e) {
                HlslLoopControl.Rewrite rewrite =
                    HlslLoopControl.forFailure(e.getMessage(), vertexHlsl, fragmentHlsl);
                if (rewrite == null || attempt >= 5) {
                    throw e;
                }
                LOGGER.warn(
                    "[dx11] fxc could not unroll {} loop(s) in {}; retrying with [loop]",
                    rewrite.loopCount(),
                    pipeline.getLocation());
                vertexHlsl = rewrite.vertexHlsl();
                fragmentHlsl = rewrite.fragmentHlsl();
            }
        }
        long nativeMillis = (System.nanoTime() - nativeStart) / 1_000_000L;
        if (nativeMillis >= 1_000L) {
            // The interface dump above is the last line before the native
            // call, so without this a slow fxc run looks like a hang at that
            // dump.  Record what fxc was given and how long it took.
            LOGGER.info(
                "[dx11] pipeline {} native compile took {} ms "
                    + "(vs {} chars {}, ps {} chars {})",
                pipeline.getLocation(),
                nativeMillis,
                vertexHlsl.length(),
                stageCompileSummary(vertexTier, vertexFxcLevel),
                fragmentHlsl.length(),
                stageCompileSummary(fragmentTier, fragmentFxcLevel));
        }

        Map<String, Integer> uniformSlots = new HashMap<>();
        Map<String, Integer> textureSlots = new HashMap<>();
        Map<String, Integer> samplerSlots = new HashMap<>();
        Map<String, TextureFormat> texelFormats = new HashMap<>();
        Map<String, Integer> texelNativeFormats = new HashMap<>();
        Map<String, Integer> texelOverrides = GlCompatService.texelNativeFormats(pipeline);
        for (Dx11CompiledShader.Binding binding : compiled.bindings()) {
            switch (binding.type()) {
                case UNIFORM_BUFFER -> uniformSlots.put(binding.name(), binding.slot());
                case SAMPLED_IMAGE -> {
                    textureSlots.put(binding.name(), binding.slot());
                    if (binding.samplerSlot() != binding.slot()) {
                        samplerSlots.put(binding.name(), binding.samplerSlot());
                    }
                }
                case TEXEL_BUFFER -> {
                    textureSlots.put(binding.name(), binding.slot());
                    Integer nativeOverride = texelOverrides.get(binding.name());
                    if (binding.texelFormat() != null) {
                        texelFormats.put(binding.name(), binding.texelFormat());
                    }
                    if (nativeOverride != null) {
                        texelNativeFormats.put(binding.name(), nativeOverride);
                    } else if (binding.nativeTexelFormat() >= 0) {
                        texelNativeFormats.put(binding.name(), binding.nativeTexelFormat());
                    } else if (binding.texelFormat() != null) {
                        texelNativeFormats.put(binding.name(), binding.texelFormat().ordinal());
                    }
                }
            }
        }
        Dx11RenderPipeline result = new Dx11RenderPipeline(
            this, pipeline, nativePipeline, uniformSlots, textureSlots, samplerSlots,
            texelFormats, texelNativeFormats);
        this.register(result);
        return result;
    }

    private static int dxgiFormat(VertexFormatElement element) {
        // Values are DXGI_FORMAT enum constants.  The component type must match
        // the GLSL shader input: Color is normalized ubyte, Normal is signed
        // byte, UV1/UV2 are ivec2 (signed shorts) and so on.  Vanilla formats
        // use the historical mapping; compat formats register an explicit
        // layout with GlCompatService and never reach this path.
        Integer override = COMPAT_DXGI_OVERRIDES.get(element);
        if (override != null) {
            return override;
        }
        if (element == CompactTerrainFormat.packedUv0()) {
            return 35;  // DXGI_FORMAT_R16G16_UNORM: packed terrain UV0
        }
        boolean normalized = element.type() == VertexFormatElement.Type.UBYTE
            || element.type() == VertexFormatElement.Type.BYTE;
        boolean integer = switch (element.type()) {
            case USHORT, SHORT, UINT, INT -> true;
            case FLOAT, UBYTE, BYTE -> false;
        };
        return GlCompatService.compatDxgiFormat(
            element.type(), element.count(), normalized, integer);
    }

    /**
     * DXGI format overrides for vertex elements the compatibility layer feeds
     * with normalized data. {@code VertexFormatElement} carries no
     * normalized flag in 1.21.11, and the default mapping uses the integer
     * formats (SINT/UINT), which D3D11 rejects against float shader inputs.
     * The compat layer registers UNORM/SNORM formats for its normalized
     * elements here before compiling its pipelines.
     */
    public static void overrideDxgiFormat(VertexFormatElement element, int dxgiFormat) {
        COMPAT_DXGI_OVERRIDES.put(element, dxgiFormat);
    }

    private static final Map<VertexFormatElement, Integer> COMPAT_DXGI_OVERRIDES =
        new ConcurrentHashMap<>();

    private static int topology(VertexFormat.Mode mode) {
        return switch (mode) {
            case LINES, DEBUG_LINES -> 2;        // D3D11_PRIMITIVE_TOPOLOGY_LINELIST
            case DEBUG_LINE_STRIP -> 3;          // LINESTRIP
            case POINTS -> 1;                    // POINTLIST
            case TRIANGLES, QUADS -> 4;          // TRIANGLELIST
            case TRIANGLE_STRIP -> 5;            // TRIANGLESTRIP
            case TRIANGLE_FAN -> 6;              // TRIANGLEFAN (emulated natively)
        };
    }

    private static int depthFunction(DepthTestFunction function) {
        return switch (function) {
            case NO_DEPTH_TEST -> 8;             // ALWAYS
            case EQUAL_DEPTH_TEST -> 3;          // EQUAL
            case LEQUAL_DEPTH_TEST -> 4;         // LESS_EQUAL
            case LESS_DEPTH_TEST -> 2;           // LESS
            case GREATER_DEPTH_TEST -> 5;        // GREATER
        };
    }

    private static int blendOperation(int glEquation) {
        return switch (glEquation) {
            case 0x800A -> 2;  // D3D11_BLEND_OP_SUBTRACT
            case 0x800B -> 3;  // D3D11_BLEND_OP_REV_SUBTRACT
            case 0x8007 -> 4;  // D3D11_BLEND_OP_MIN
            case 0x8008 -> 5;  // D3D11_BLEND_OP_MAX
            default -> 1;      // D3D11_BLEND_OP_ADD
        };
    }

    private static int blendFactor(SourceFactor factor, boolean alpha) {
        return blendFactor(factor.name(), alpha);
    }

    private static int blendFactor(DestFactor factor, boolean alpha) {
        return blendFactor(factor.name(), alpha);
    }

    private static int blendFactor(String name, boolean alpha) {
        return switch (name) {
            case "ZERO" -> 1;
            case "ONE" -> 2;
            // D3D11 rejects *_COLOR factors for SrcBlendAlpha/DestBlendAlpha.
            // GL uses the factor's alpha component there, which is exactly
            // SRC_ALPHA / INV_SRC_ALPHA / DST_ALPHA / INV_DST_ALPHA.
            case "SRC_COLOR" -> alpha ? 5 : 3;
            case "ONE_MINUS_SRC_COLOR" -> alpha ? 6 : 4;
            case "SRC_ALPHA" -> 5;
            case "ONE_MINUS_SRC_ALPHA" -> 6;
            case "DST_ALPHA" -> 7;
            case "ONE_MINUS_DST_ALPHA" -> 8;
            case "DST_COLOR" -> alpha ? 7 : 9;
            case "ONE_MINUS_DST_COLOR" -> alpha ? 8 : 10;
            // SRC_ALPHA_SATURATE is also invalid for alpha; GL's alpha
            // component of that factor is 1.
            case "SRC_ALPHA_SATURATE" -> alpha ? 2 : 11;
            case "CONSTANT_COLOR", "CONSTANT_ALPHA" -> 14;           // BLEND_FACTOR
            case "ONE_MINUS_CONSTANT_COLOR", "ONE_MINUS_CONSTANT_ALPHA" -> 15;
            default -> 2;
        };
    }

    /**
     * fxc optimization level for a stage: the bounded level for compact or raw
     * SPIR-V stages, full O3 for the ordinary performance pipeline.
     */
    private static int fxcLevel(ShaderOptimization tier) {
        return tier == ShaderOptimization.PERFORMANCE ? 3 : BOUNDED_FXC_LEVEL;
    }

    private static String stageCompileSummary(ShaderOptimization tier, int level) {
        if (tier == ShaderOptimization.NONE) {
            return "(raw SPIR-V, fxc O" + level + ")";
        }
        return "(spirv " + tier.label() + ", fxc O" + level + ")";
    }

    private record ShaderKey(
        Identifier id, ShaderType type, ShaderDefines defines,
        ShaderOptimization optimization) {
    }

    private record StageKey(
        Identifier id, ShaderType type, ShaderDefines defines) {
    }
}
