package com.xgdt.dx12.iris;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import com.mojang.renderpearl.api.commands.RenderPass.RenderArea;
import com.mojang.renderpearl.api.commands.RenderPassDescriptor;
import com.mojang.renderpearl.api.textures.GpuTexture;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import com.mojang.renderpearl.backend.api.RenderPassBackend;
import com.xgdt.dx12.dx12.Dx12CommandEncoderBackend;
import com.xgdt.dx12.dx12.Dx12Device;
import com.xgdt.dx12.dx12.Dx12GpuBuffer;
import com.xgdt.dx12.dx12.Dx12GpuTexture;
import com.xgdt.dx12.dx12.Dx12Native;
import com.xgdt.dx12.dx12.Dx12RenderPassBackend;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import net.irisshaders.iris.Iris;
import net.irisshaders.iris.backend.ComputePipeline;
import net.irisshaders.iris.backend.GraphicsShader;
import net.irisshaders.iris.backend.IrisImage;
import net.irisshaders.iris.backend.PackResources;
import net.irisshaders.iris.backend.RenderBackend;
import net.irisshaders.iris.backend.WorldPassCommands;
import net.irisshaders.iris.gl.sampler.GlSampler;
import net.irisshaders.iris.gl.texture.TextureType;
import net.irisshaders.iris.pipeline.transform.PatchedShader;
import net.irisshaders.iris.samplers.PackSamplers;
import net.irisshaders.iris.samplers.ProgramSamplers;
import net.irisshaders.iris.uniforms.buffer.DrawUniforms;
import org.joml.Vector4f;

/**
 * DirectX 12 implementation of Iris's {@link RenderBackend}.
 *
 * Iris's GraphicsBackend is patched to report VULKAN so the patcher emits
 * Vulkan-layout GLSL (explicit bindings, push constants). This backend then
 * flattens those resources into D3D12 root signatures and reuses the mod's
 * GLSL -> SPIR-V -> HLSL -> DXBC compiler pipeline.
 */
public final class Dx12RenderBackend implements RenderBackend {
    record TexelSlice(GpuBufferSlice slice, GpuFormat format) {
    }

    private record SamplerKey(boolean linear, boolean linearMips, boolean mipmapped,
                              boolean comparison, boolean clamp) {
    }

    private final Dx12Device device;
    private final Dx12CommandEncoderBackend encoder;
    private final Dx12IrisShaderCompiler shaderCompiler;
    private final Map<SamplerKey, Long> samplerHandles = new HashMap<>();
    private final Set<Long> createdSamplers = new HashSet<>();
    private final Map<Long, TexelSlice> texelSlices = new ConcurrentHashMap<>();
    private final AtomicLong nextTexelId = new AtomicLong(1L);
    private volatile GpuBufferSlice frameUniformSlice;
    private Dx12GpuBuffer zeroUbo;
    private volatile boolean closed;

    public Dx12RenderBackend() {
        Dx12Device dev = Dx12Device.current();
        if (dev == null) {
            throw new IllegalStateException("Iris DX12 backend initialized before Dx12Device");
        }
        this.device = dev;
        this.encoder = dev.dx12Encoder();
        this.shaderCompiler = new Dx12IrisShaderCompiler();
        if (Iris.getIrisConfig() != null && Iris.getIrisConfig().areDebugOptionsEnabled()) {
            Iris.logger.info("Iris DX12 backend initialized (device={})", dev.getDeviceInfo().name());
        }
    }

    public Dx12Device device() {
        return this.device;
    }

    public Dx12CommandEncoderBackend encoder() {
        return this.encoder;
    }

    GpuBufferSlice frameUniformSlice() {
        return this.frameUniformSlice;
    }

    void setFrameUniformSlice(GpuBufferSlice slice) {
        this.frameUniformSlice = slice;
    }

    // -----------------------------------------------------------------------
    // Resources / utility
    // -----------------------------------------------------------------------

    long irisSampler(GlSampler.Description desc) {
        SamplerKey key = new SamplerKey(desc.linear(), desc.linearMips(), desc.mipmapped(),
            desc.hardwareShadow(), desc.clamp());
        Long existing = this.samplerHandles.get(key);
        if (existing != null) {
            return existing;
        }
        long handle = Dx12Native.dx12CreateSamplerEx(desc.clamp() ? 1 : 0,
            desc.linear() ? 1 : 0, desc.linear() ? 1 : 0, desc.linearMips() ? 1 : 0,
            desc.mipmapped() ? 1 : 0, desc.hardwareShadow() ? 1 : 0, 32.0f);
        if (handle == 0L) {
            throw new IllegalStateException("dx12CreateSamplerEx returned 0");
        }
        this.createdSamplers.add(handle);
        this.samplerHandles.put(key, handle);
        return handle;
    }

    GpuBufferSlice uploadUniform(ByteBuffer data, int minimumSize) {
        int len = data == null ? 0 : data.remaining();
        int size = Math.max(Math.max(minimumSize, len), 256);
        size = (size + 15) & ~15;
        try (GpuBufferSlice.MappedView view = this.encoder.dx12TransientMemory()
            .allocateGpuMapped(size, 256L, GpuBuffer.USAGE_UNIFORM, 256L, 16L)) {
            if (data != null && len > 0) {
                ByteBuffer dup = data.duplicate();
                if (dup.remaining() > size) {
                    dup.limit(dup.position() + size);
                }
                view.data().put(dup);
            }
            return view.slice();
        }
    }

    GpuBufferSlice uploadUniformBytes(byte[] bytes, int minimumSize) {
        return this.uploadUniform(ByteBuffer.wrap(bytes), minimumSize);
    }

    GpuBufferSlice zeroUboSlice() {
        Dx12GpuBuffer buffer = this.zeroUbo;
        if (buffer == null) {
            buffer = new Dx12GpuBuffer(GpuBuffer.USAGE_MAP_WRITE | GpuBuffer.USAGE_UNIFORM
                | GpuBuffer.USAGE_COPY_SRC, 16384L);
            try (GpuBufferSlice.MappedView view = buffer.map(0L, 16384L, false, true)) {
                ByteBuffer data = view.data();
                data.clear();
                for (int i = 0; i < 16384 / 8; i++) {
                    data.putLong(0L);
                }
            }
            this.zeroUbo = buffer;
        }
        return buffer.slice();
    }

    long registerTexelSlice(GpuBufferSlice slice, GpuFormat format) {
        long id = this.nextTexelId.getAndIncrement();
        this.texelSlices.put(id, new TexelSlice(slice, format));
        return id;
    }

    TexelSlice resolveTexel(long id) {
        return this.texelSlices.get(id);
    }

    void clearTexelSlices() {
        this.texelSlices.clear();
    }

    // -----------------------------------------------------------------------
    // RenderBackend implementation
    // -----------------------------------------------------------------------

    @Override
    public WorldPassCommands createRenderPass(RenderPassDescriptor descriptor) {
        Dx12WorldCommands commands = new Dx12WorldCommands(this, this.encoder, true);
        commands.beginDescriptor(descriptor);
        return commands;
    }

    @Override
    public WorldPassCommands adaptRenderPass(RenderPassBackend pass, RenderArea area) {
        Dx12WorldCommands commands = new Dx12WorldCommands(this, this.encoder, false);
        commands.setAdapterTarget(pass, area);
        return commands;
    }

    @Override
    public void generateMipmaps(GpuTexture texture, boolean linear) {
        if (!(texture instanceof Dx12GpuTexture dx12) || texture.getMipLevels() <= 1) {
            return;
        }
        this.encoder.dx12EnsureOpen();
        Dx12Native.dx12GenerateMipmaps(this.encoder.nativeHandle(), dx12.handle(), linear);
    }

    @Override
    public void generateDepthMips(GpuTexture texture) {
        if (!(texture instanceof Dx12GpuTexture dx12) || texture.getMipLevels() <= 1) {
            return;
        }
        this.encoder.dx12EnsureOpen();
        Dx12Native.dx12GenerateMipmaps(this.encoder.nativeHandle(), dx12.handle(), true);
    }

    @Override
    public void clearColors(List<GpuTextureView> textures, Vector4f color) {
        this.encoder.dx12EnsureOpen();
        for (GpuTextureView view : textures) {
            GpuTexture texture = view.texture();
            if (!(texture instanceof Dx12GpuTexture dx12) || texture.isClosed()) {
                continue;
            }
            Dx12Native.dx12ClearColorTexture(this.encoder.nativeHandle(), dx12.handle(),
                color.x, color.y, color.z, color.w);
        }
    }

    @Override
    public PackResources createPackResources(PackSamplers pack) {
        return new Dx12PackResources(this, pack);
    }

    @Override
    public GraphicsShader createGraphicsShader(String name, PatchedShader source,
        ProgramSamplers resources, DrawUniforms uniforms) {
        if (this.closed) {
            throw new IllegalStateException("Iris DX12 backend is closed");
        }
        Dx12IrisShaderCompiler.CompiledGraphics compiled;
        try {
            compiled = this.shaderCompiler.compileGraphics(name, source);
        } catch (Exception e) {
            throw new IllegalStateException("Iris DX12 shader compile failed: " + name, e);
        }
        if ("1".equals(System.getenv("DX12_LOG_IRIS"))) {
            System.err.println("[iris-dx12] createGraphicsShader '" + name + "' vs="
                + (compiled.vertexHlsl() == null ? 0 : compiled.vertexHlsl().length()) + " fs="
                + (compiled.fragmentHlsl() == null ? 0 : compiled.fragmentHlsl().length())
                + " slots=" + compiled.plan().slots().size());
        }
        return new Dx12GraphicsShader(this, name, source, resources, uniforms, compiled);
    }

    @Override
    public ComputePipeline createComputePipeline(String name, PatchedShader source,
        ProgramSamplers resources, DrawUniforms uniforms) {
        if (this.closed) {
            throw new IllegalStateException("Iris DX12 backend is closed");
        }
        Dx12IrisShaderCompiler.CompiledCompute compiled;
        try {
            compiled = this.shaderCompiler.compileCompute(name, source);
        } catch (Exception e) {
            throw new IllegalStateException("Iris DX12 compute shader compile failed: " + name, e);
        }
        if ("1".equals(System.getenv("DX12_LOG_IRIS"))) {
            System.err.println("[iris-dx12] createComputePipeline '" + name + "' local="
                + compiled.localX() + "x" + compiled.localY() + "x" + compiled.localZ()
                + " slots=" + compiled.plan().slots().size());
        }
        return new Dx12ComputePipeline(this, name, source, resources, uniforms, compiled);
    }

    @Override
    public IrisImage createImage(String name, TextureType type, GpuFormat format, int width,
        int height, int depth, boolean storage) {
        return new Dx12Image(this, name, type, format, width, height, depth, storage);
    }

    @Override
    public GpuBuffer createStorageBuffer(String name, long size, byte[] content) {
        if (size <= 0L) {
            throw new IllegalArgumentException("invalid storage buffer size: " + name);
        }
        int usage = GpuBuffer.USAGE_HINT_CLIENT_STORAGE | GpuBuffer.USAGE_COPY_DST
            | GpuBuffer.USAGE_COPY_SRC | 1024; // 1024 = native kBufferUsageUav
        Dx12GpuBuffer buffer = new Dx12GpuBuffer(usage, size);
        if (content != null && content.length > 0) {
            if (content.length > size) {
                buffer.close();
                throw new IllegalArgumentException("storage buffer content larger than size: " + name);
            }
            this.encoder.dx12EnsureOpen();
            this.encoder.writeToBuffer(buffer.slice(0L, content.length), ByteBuffer.wrap(content));
        }
        return buffer;
    }

    @Override
    public void retire(Runnable destructor) {
        try {
            RenderSystem.queueFencedTask(destructor);
        } catch (Throwable t) {
            try {
                destructor.run();
            } catch (Throwable ignored) {
            }
        }
    }

    @Override
    public void sync(long stage, long reads, long writes) {
        // D3D12 backend performs explicit resource state transitions natively.
    }

    @Override
    public void finishCompilation() {
        // Synchronous compilation: nothing to wait for.
    }

    @Override
    public void resetBindings() {
    }

    @Override
    public int getMipmapUsage(GpuFormat format) {
        return 0;
    }

    @Override
    public GpuFormat getRenderTargetFormat(GpuFormat format) {
        return Dx12Formats.renderTargetFormat(format);
    }

    @Override
    public void close() {
        if (this.closed) {
            return;
        }
        this.closed = true;
        this.shaderCompiler.close();
        for (long handle : this.createdSamplers) {
            Dx12Native.dx12DestroyResource(handle);
        }
        this.createdSamplers.clear();
        this.samplerHandles.clear();
        this.texelSlices.clear();
        Dx12GpuBuffer zero = this.zeroUbo;
        this.zeroUbo = null;
        if (zero != null) {
            zero.close();
        }
    }
}
