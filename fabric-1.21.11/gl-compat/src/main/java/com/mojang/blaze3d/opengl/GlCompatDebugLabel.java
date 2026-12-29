package com.mojang.blaze3d.opengl;

import java.util.function.Supplier;

/**
 * No-op debug labels for the D3D11-backed {@link GlCompatDevice}. GL debug
 * labelling has no device-side equivalent in the compatibility layer; the
 * object exists so mods calling {@code GlDevice.debugLabels()} never NPE.
 */
public final class GlCompatDebugLabel extends GlDebugLabel {
    public static final GlCompatDebugLabel INSTANCE = new GlCompatDebugLabel();

    private GlCompatDebugLabel() {
    }

    @Override
    public void applyLabel(GlBuffer buffer) {
    }

    @Override
    public void applyLabel(GlTexture texture) {
    }

    @Override
    public void applyLabel(GlShaderModule shader) {
    }

    @Override
    public void applyLabel(GlProgram program) {
    }

    @Override
    public void applyLabel(VertexArrayCache.VertexArray vertexArray) {
    }

    @Override
    public void pushDebugGroup(Supplier<String> name) {
    }

    @Override
    public void popDebugGroup() {
    }

    @Override
    public boolean exists() {
        return false;
    }
}
