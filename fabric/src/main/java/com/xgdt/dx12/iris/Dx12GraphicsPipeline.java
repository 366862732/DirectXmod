package com.xgdt.dx12.iris;

import com.xgdt.dx12.dx12.Dx12GpuBuffer;
import com.xgdt.dx12.dx12.Dx12Native;
import net.irisshaders.iris.backend.FramebufferDescription;
import net.irisshaders.iris.backend.GraphicsPipeline;

/** DX12-backed Iris GraphicsPipeline (native PSO handle + framebuffer description). */
final class Dx12GraphicsPipeline implements GraphicsPipeline {
    private final Dx12GraphicsShader shader;
    private final String name;
    private final long handle;
    private final FramebufferDescription framebuffer;
    private final boolean hasDepth;
    private final long zeroBufferHandle;
    private final int zeroSlot;
    private boolean closed;

    Dx12GraphicsPipeline(Dx12GraphicsShader shader, long handle,
        FramebufferDescription framebuffer, boolean hasDepth, Dx12GpuBuffer zeroBuffer,
        int zeroSlot) {
        this.shader = shader;
        this.name = shader.name();
        this.handle = handle;
        this.framebuffer = framebuffer;
        this.hasDepth = hasDepth;
        this.zeroBufferHandle = zeroBuffer == null ? 0L : zeroBuffer.handle();
        this.zeroSlot = zeroSlot;
    }

    Dx12GraphicsShader shader() {
        return this.shader;
    }

    String name() {
        return this.name;
    }

    long handle() {
        return this.handle;
    }

    boolean isValid() {
        return this.handle != 0L && !this.closed;
    }

    boolean hasDepth() {
        return this.hasDepth;
    }

    long zeroBufferHandle() {
        return this.zeroBufferHandle;
    }

    int zeroSlot() {
        return this.zeroSlot;
    }

    @Override
    public FramebufferDescription framebuffer() {
        return this.framebuffer;
    }

    @Override
    public void close() {
        if (this.closed) {
            return;
        }
        this.closed = true;
        if (this.handle != 0L) {
            Dx12Native.dx12DestroyPipeline(this.handle);
        }
    }
}
