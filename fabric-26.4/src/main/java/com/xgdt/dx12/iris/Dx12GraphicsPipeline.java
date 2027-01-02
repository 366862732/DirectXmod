package com.xgdt.dx12.iris;

import com.xgdt.dx12.dx12.Dx12GpuBuffer;
import com.xgdt.dx12.dx12.Dx12Native;
import java.util.concurrent.CompletableFuture;
import net.irisshaders.iris.backend.FramebufferDescription;
import net.irisshaders.iris.backend.GraphicsPipeline;

/** DX12-backed Iris GraphicsPipeline (native PSO handle + framebuffer description). */
final class Dx12GraphicsPipeline implements GraphicsPipeline {
    private final Dx12GraphicsShader shader;
    private final String name;
    private final CompletableFuture<Long> pendingHandle;
    private final FramebufferDescription framebuffer;
    private final boolean hasDepth;
    private final long zeroBufferHandle;
    private final int zeroSlot;
    private long handle;
    private boolean resolved;
    private boolean closed;

    Dx12GraphicsPipeline(Dx12GraphicsShader shader, CompletableFuture<Long> pendingHandle,
        FramebufferDescription framebuffer, boolean hasDepth, Dx12GpuBuffer zeroBuffer,
        int zeroSlot) {
        this.shader = shader;
        this.name = shader.name();
        this.pendingHandle = pendingHandle;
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

    private long resolveIfDone() {
        if (!this.resolved && this.pendingHandle.isDone()) {
            this.resolved = true;
            try {
                Long h = this.pendingHandle.join();
                this.handle = h == null ? 0L : h;
            } catch (Throwable t) {
                this.handle = 0L;
            }
        }
        return this.handle;
    }

    long handle() {
        return this.resolveIfDone();
    }

    boolean isValid() {
        return !this.closed && this.resolveIfDone() != 0L;
    }

    boolean isPending() {
        return !this.pendingHandle.isDone();
    }

    boolean isResolvedZero() {
        return this.pendingHandle.isDone() && this.resolveIfDone() == 0L;
    }

    boolean isClosedForDebug() {
        return this.closed;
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
        if (!this.pendingHandle.isDone()) {
            if (this.pendingHandle.cancel(false)) {
                // The compiler task observes the cancelled future and destroys
                // any PSO handle it still produces.
                return;
            }
        }
        long h = this.resolveIfDone();
        if (h != 0L) {
            Dx12Native.dx12DestroyPipeline(h);
        }
    }
}
