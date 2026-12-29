package com.xgdt.dx11.dx11;

import com.mojang.blaze3d.pipeline.CompiledRenderPipeline;
import com.mojang.blaze3d.pipeline.RenderPipeline;
import com.mojang.blaze3d.textures.TextureFormat;
import java.util.Map;
import org.jspecify.annotations.Nullable;

/** A pipeline whose HLSL has been translated and compiled to D3D11 bytecode. */
final class Dx11RenderPipeline implements CompiledRenderPipeline, Dx11Resource {
    private final Dx11Device device;
    private final RenderPipeline info;
    private final long handle;
    private final Map<String, Integer> uniformSlots;
    private final Map<String, Integer> textureSlots;
    private final Map<String, Integer> samplerSlots;
    private final Map<String, TextureFormat> texelFormats;
    private final Map<String, Integer> texelNativeFormats;
    private boolean closed;
    /** Set once the one-time binding-resolution dump has run. */
    private boolean bindingDiagnosticsLogged;

    Dx11RenderPipeline(
        Dx11Device device,
        RenderPipeline info,
        long handle,
        Map<String, Integer> uniformSlots,
        Map<String, Integer> textureSlots,
        Map<String, Integer> samplerSlots,
        Map<String, TextureFormat> texelFormats,
        Map<String, Integer> texelNativeFormats
    ) {
        this.device = device;
        this.info = info;
        this.handle = handle;
        this.uniformSlots = uniformSlots;
        this.textureSlots = textureSlots;
        this.samplerSlots = samplerSlots;
        this.texelFormats = texelFormats;
        this.texelNativeFormats = texelNativeFormats;
    }

    RenderPipeline info() {
        return this.info;
    }

    static Dx11RenderPipeline invalid(Dx11Device device, RenderPipeline info) {
        return new Dx11RenderPipeline(
            device, info, 0L, Map.of(), Map.of(), Map.of(), Map.of(), Map.of());
    }

    long handle() {
        return this.handle;
    }

    @Nullable Integer uniformSlot(String name) {
        return this.uniformSlots.get(name);
    }

    Map<String, Integer> uniformSlots() {
        return this.uniformSlots;
    }

    @Nullable Integer textureSlot(String name) {
        return this.textureSlots.get(name);
    }

    Map<String, Integer> textureSlots() {
        return this.textureSlots;
    }

    /** D3D11 sampler register for a sampler name, or null to use the SRV slot. */
    @Nullable Integer samplerSlot(String name) {
        return this.samplerSlots.get(name);
    }

    Map<String, Integer> samplerSlots() {
        return this.samplerSlots;
    }

    @Nullable TextureFormat texelFormat(String name) {
        return this.texelFormats.get(name);
    }

    /** Native storage ordinal for a texel buffer binding, or null to use the enum ordinal. */
    @Nullable Integer texelNativeFormat(String name) {
        return this.texelNativeFormats.get(name);
    }

    /**
     * Returns true exactly once per pipeline.  The binding-resolution dump is
     * diagnostic only; checking it through a mutable field keeps the per-draw
     * path free of string formatting, hashing and map insertion.
     */
    boolean markBindingDiagnosticsLogged() {
        if (this.bindingDiagnosticsLogged) {
            return false;
        }
        this.bindingDiagnosticsLogged = true;
        return true;
    }

    @Override
    public boolean isValid() {
        return this.handle != 0L && !this.closed;
    }

    public void close() {
        if (!this.closed) {
            this.closed = true;
            this.device.unregister(this);
            if (this.handle != 0L) {
                Dx11Native.nativeDestroyPipeline(this.handle);
            }
        }
    }

    @Override
    public long nativeHandle() {
        return this.handle;
    }

    @Override
    public void destroyNative() {
        close();
    }
}
