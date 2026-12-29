package com.mojang.blaze3d.opengl;

import com.mojang.blaze3d.buffers.GpuBuffer;
import com.mojang.blaze3d.pipeline.CompiledRenderPipeline;
import com.mojang.blaze3d.pipeline.RenderPipeline;
import com.mojang.blaze3d.shaders.ShaderSource;
import com.mojang.blaze3d.systems.CommandEncoder;
import com.mojang.blaze3d.systems.GpuDevice;
import com.mojang.blaze3d.textures.AddressMode;
import com.mojang.blaze3d.textures.FilterMode;
import com.mojang.blaze3d.textures.GpuSampler;
import com.mojang.blaze3d.textures.GpuTexture;
import com.mojang.blaze3d.textures.GpuTextureView;
import com.mojang.blaze3d.textures.TextureFormat;
import com.xgdt.dx11.dx11.GlCompatService;
import com.xgdt.dx11.glcompat.GlCompatLog;
import com.xgdt.dx11.glcompat.backend.CompatDevices;
import com.xgdt.dx11.glcompat.backend.GlEmulation;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.OptionalDouble;
import java.util.function.Supplier;
import org.jspecify.annotations.Nullable;

/**
 * A {@link GlDevice} view over the active D3D11 device.
 *
 * <p>OpenGL-era mods routinely cast {@code RenderSystem.getDevice()} to
 * {@code GlDevice} and call GL-only entry points ({@code directStateAccess()},
 * {@code getEnabledExtensions()}). The D3D11 device is not a {@code GlDevice},
 * which made those casts fail before any rendering started. This subclass
 * satisfies the cast and delegates every GPU operation to the real device;
 * the GL-only entry points return compatibility
 * implementations (compat framebuffers, no-op debug labels/VAO binding).</p>
 *
 * <p>{@link GlDevice}'s constructor creates a real GL context, so instances are
 * allocated without running it (serialization-style constructor, with
 * {@code Unsafe} as fallback). None of the inherited field-backed methods are
 * used: every public entry point is overridden.</p>
 */
public final class GlCompatDevice extends GlDevice {
    /**
     * Non-null placeholder program for {@link GlRenderPipeline#program()}.
     *
     * <p>D3D11 pipelines are compiled by the real device and have no GL
     * program object. Mods that inspect a compiled GL pipeline still expect a
     * non-null {@code GlProgram}; program id 0 is the GL "no program"
     * sentinel, so raw GL calls made with it degrade to safe no-ops through
     * the shims. A dedicated instance (rather than
     * {@link GlProgram#INVALID_PROGRAM}) keeps {@code isValid()} true.</p>
     */
    private static final GlProgram COMPAT_PIPELINE_PROGRAM = createCompatPipelineProgram();
    /**
     * GL program wrappers for engine pipelines, keyed by pipeline identity.
     * Each wrapper carries a synthetic GL program id whose sampler names and
     * sampler-unit assignments are tracked by the GL emulation, so raw GL
     * calls on {@code precompilePipeline(...).program()} address the same
     * shader the engine compiled.
     */
    private static final Map<RenderPipeline, GlRenderPipeline> ENGINE_PROGRAMS =
        new IdentityHashMap<>();
    /**
     * Vanilla creates one encoder per device and reuses it; mods rely on that
     * identity (a mixin accessor that stores state on the encoder, for
     * example). Cache the view for the same reason.
     */
    private static volatile @Nullable GlCompatCommandEncoder encoder;
    private static volatile @Nullable CommandEncoder encoderDelegate;
    private static volatile @Nullable GlCompatDevice instance;

    private static GlProgram createCompatPipelineProgram() {
        return createPipelineProgram(0, "dx11-compat-pipeline");
    }

    private static GlProgram createPipelineProgram(int programId, String label) {
        try {
            Constructor<GlProgram> constructor =
                GlProgram.class.getDeclaredConstructor(int.class, String.class);
            constructor.setAccessible(true);
            return constructor.newInstance(programId, label);
        } catch (ReflectiveOperationException | RuntimeException e) {
            return GlProgram.INVALID_PROGRAM;
        }
    }

    private GlCompatDevice() {
        // Never invoked. Required so the class compiles as a GlDevice subclass;
        // instances come from allocate(), which skips constructors entirely.
        super(0L, 0, false, null, false);
        throw new AssertionError("GlCompatDevice is allocated without a constructor");
    }

    /** Creates the singleton facade without initializing any GL state. */
    public static GlCompatDevice allocate() {
        try {
            GlCompatDevice created = allocateViaReflectionFactory();
            instance = created;
            return created;
        } catch (ReflectiveOperationException | RuntimeException first) {
            try {
                GlCompatDevice created = allocateViaUnsafe();
                instance = created;
                return created;
            } catch (ReflectiveOperationException | RuntimeException second) {
                second.addSuppressed(first);
                throw new IllegalStateException(
                    "Could not allocate the GlDevice compatibility facade", second);
            }
        }
    }

    private static GlCompatDevice allocateViaReflectionFactory() throws ReflectiveOperationException {
        Class<?> factoryClass = Class.forName("sun.reflect.ReflectionFactory");
        Object factory = factoryClass.getMethod("getReflectionFactory").invoke(null);
        Method forSerialization = factoryClass.getMethod(
            "newConstructorForSerialization", Class.class, Constructor.class);
        Constructor<?> constructor = (Constructor<?>) forSerialization.invoke(
            factory, GlCompatDevice.class, Object.class.getDeclaredConstructor());
        constructor.setAccessible(true);
        return (GlCompatDevice) constructor.newInstance();
    }

    private static GlCompatDevice allocateViaUnsafe() throws ReflectiveOperationException {
        Class<?> unsafeClass = Class.forName("sun.misc.Unsafe");
        Field field = unsafeClass.getDeclaredField("theUnsafe");
        field.setAccessible(true);
        Object unsafe = field.get(null);
        return (GlCompatDevice) unsafeClass
            .getMethod("allocateInstance", Class.class)
            .invoke(unsafe, GlCompatDevice.class);
    }

    private static GpuDevice delegate() {
        GpuDevice device = CompatDevices.delegate();
        if (device == null) {
            throw new IllegalStateException("GPU device not initialized");
        }
        return device;
    }

    @Override
    public GlDebugLabel debugLabels() {
        return GlCompatDebugLabel.INSTANCE;
    }

    @Override
    public CommandEncoder createCommandEncoder() {
        CommandEncoder real = delegate().createCommandEncoder();
        GlCompatCommandEncoder current = encoder;
        if (current != null && encoderDelegate == real) {
            return current;
        }
        synchronized (GlCompatDevice.class) {
            if (encoder == null || encoderDelegate != real) {
                encoder = new GlCompatCommandEncoder(this, real);
                encoderDelegate = real;
            }
            return encoder;
        }
    }

    @Override
    public int getMaxSupportedAnisotropy() {
        GpuDevice real = CompatDevices.delegate();
        return real == null ? 16 : Math.max(1, real.getMaxSupportedAnisotropy());
    }

    @Override
    public GpuSampler createSampler(
        AddressMode addressModeU,
        AddressMode addressModeV,
        FilterMode minFilter,
        FilterMode magFilter,
        int maxAnisotropy,
        OptionalDouble maxLod) {
        return delegate().createSampler(
            addressModeU, addressModeV, minFilter, magFilter, maxAnisotropy, maxLod);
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
        return delegate().createTexture(label, usage, format, width, height, depthOrLayers, mipLevels);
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
        return delegate().createTexture(label, usage, format, width, height, depthOrLayers, mipLevels);
    }

    @Override
    public GpuTextureView createTextureView(GpuTexture texture) {
        return delegate().createTextureView(texture);
    }

    @Override
    public GpuTextureView createTextureView(GpuTexture texture, int baseMipLevel, int mipLevels) {
        return delegate().createTextureView(texture, baseMipLevel, mipLevels);
    }

    @Override
    public GpuBuffer createBuffer(
        @Nullable Supplier<String> label, int usage, long size) {
        return delegate().createBuffer(label, usage, size);
    }

    @Override
    public GpuBuffer createBuffer(
        @Nullable Supplier<String> label, int usage, java.nio.ByteBuffer data) {
        return delegate().createBuffer(label, usage, data);
    }

    @Override
    public String getImplementationInformation() {
        return delegate().getImplementationInformation();
    }

    @Override
    public List<String> getLastDebugMessages() {
        return delegate().getLastDebugMessages();
    }

    @Override
    public boolean isDebuggingEnabled() {
        return delegate().isDebuggingEnabled();
    }

    @Override
    public String getRenderer() {
        return delegate().getRenderer();
    }

    @Override
    public String getVendor() {
        return delegate().getVendor();
    }

    @Override
    public String getBackendName() {
        return delegate().getBackendName();
    }

    @Override
    public String getVersion() {
        return delegate().getVersion();
    }

    @Override
    public int getMaxTextureSize() {
        return delegate().getMaxTextureSize();
    }

    @Override
    public int getUniformOffsetAlignment() {
        return delegate().getUniformOffsetAlignment();
    }

    @Override
    public void clearPipelineCache() {
        delegate().clearPipelineCache();
        synchronized (ENGINE_PROGRAMS) {
            ENGINE_PROGRAMS.clear();
        }
        GlEmulation.get().clearEnginePipelinePrograms();
    }

    @Override
    public List<String> getEnabledExtensions() {
        // A D3D11 device has no GL extension string set. Returning an empty
        // list makes feature checks fall back to the baseline path instead of
        // enabling extensions that have no implementation here.
        return List.of();
    }

    /** The cached compatibility encoder view, or null before the facade creates it. */
    public static @Nullable GlCompatCommandEncoder commandEncoder() {
        return encoder;
    }

    @Override
    public GlRenderPipeline precompilePipeline(
        RenderPipeline pipeline, @Nullable ShaderSource shaderSource) {
        return enginePipeline(pipeline, shaderSource);
    }

    @Override
    protected GlRenderPipeline getOrCompilePipeline(RenderPipeline pipeline) {
        return enginePipeline(pipeline, null);
    }

    /** Resolves the GL wrapper for an engine pipeline, creating it on first use. */
    public static @Nullable GlRenderPipeline resolveEnginePipeline(RenderPipeline pipeline) {
        return pipeline == null ? null : enginePipeline(pipeline, null);
    }

    /**
     * Returns the stable GL wrapper (program plus sampler metadata) for an
     * engine pipeline, compiling through the real device once.
     */
    private static GlRenderPipeline enginePipeline(
        RenderPipeline pipeline, @Nullable ShaderSource shaderSource) {
        synchronized (ENGINE_PROGRAMS) {
            GlRenderPipeline existing = ENGINE_PROGRAMS.get(pipeline);
            if (existing != null) {
                return existing;
            }
        }
        // Compile on the real device first; the returned object satisfies
        // GlDevice's covariant signature. Each engine pipeline gets a stable
        // synthetic GL program id so raw GL sampler-uniform state can be
        // addressed through the program handle this returns.
        CompiledRenderPipeline compiled = delegate().precompilePipeline(pipeline, shaderSource);
        synchronized (ENGINE_PROGRAMS) {
            GlRenderPipeline existing = ENGINE_PROGRAMS.get(pipeline);
            if (existing != null) {
                return existing;
            }
            try {
                List<String> samplers = GlCompatService.reflectedSamplerNames(compiled);
                int programId = GlEmulation.get().registerEnginePipelineProgram(
                    pipeline, pipeline.getLocation().toString(), samplers);
                GlProgram program = createPipelineProgram(
                    programId, pipeline.getLocation().toString());
                GlRenderPipeline wrapped = new GlRenderPipeline(pipeline, program);
                ENGINE_PROGRAMS.put(pipeline, wrapped);
                return wrapped;
            } catch (RuntimeException e) {
                GlCompatLog.warnOnce(
                    "enginepipelinewrap",
                    "engine pipeline {} could not register its GL program wrapper ({}); "
                        + "raw GL sampler state for it is unavailable",
                    pipeline.getLocation(), e.toString());
                return new GlRenderPipeline(pipeline, COMPAT_PIPELINE_PROGRAM);
            }
        }
    }

    @Override
    public void close() {
        // Minecraft may close the render-system device after the core's
        // Dx11State has already released it (or during shutdown), so a facade
        // with no live delegate must be a no-op rather than an ISE.
        GpuDevice real = CompatDevices.delegate();
        if (real != null) {
            real.close();
        }
    }

    @Override
    public DirectStateAccess directStateAccess() {
        return GlCompatDirectStateAccess.INSTANCE;
    }

    @Override
    public VertexArrayCache vertexArrayCache() {
        return GlCompatVertexArrayCache.INSTANCE;
    }

    @Override
    public BufferStorage getBufferStorage() {
        return GlCompatBufferStorage.INSTANCE;
    }
}
