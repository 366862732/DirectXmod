package com.mojang.blaze3d.opengl;

import com.xgdt.dx11.glcompat.backend.GlEmulation;
import java.nio.ByteBuffer;

/**
 * {@link DirectStateAccess} implementation over the D3D11 compatibility
 * state.
 *
 * <p>Engine code reaches this through
 * {@code ((GlDevice) RenderSystem.getDevice()).directStateAccess()}. The only
 * operations the engine performs on that object are framebuffer creation and
 * attachment ({@code GlTexture.getFbo}); those map onto the compatibility
 * framebuffer registry so a later
 * {@code GlStateManager._glBindFramebuffer} and draw target the right D3D11
 * textures. Buffer operations belong to the GL buffer-object path, which the
 * D3D11 device never uses.</p>
 *
 * <p>Every override is {@code public} on purpose. {@link DirectStateAccess}'s
 * methods are package-private, which only works while the compat class and the
 * superclass share a package. Under Fabric's runtime mappings the Minecraft
 * superclass becomes {@code net.minecraft.class_10874} while this class stays
 * in {@code com.mojang.blaze3d.opengl}; a package-private method cannot be
 * overridden across packages, so the JVM would report
 * {@code AbstractMethodError}. The module's access widener widens the
 * superclass methods to public, and these public overrides then implement the
 * abstract contract for every caller. This is a general runtime contract fix,
 * not a workaround for one mod.</p>
 */
public final class GlCompatDirectStateAccess extends DirectStateAccess {
    public static final GlCompatDirectStateAccess INSTANCE = new GlCompatDirectStateAccess();

    private GlCompatDirectStateAccess() {
    }

    @Override
    public int createFrameBufferObject() {
        return GlEmulation.get().genFramebuffer();
    }

    @Override
    public void bindFrameBufferTextures(
        int framebuffer, int colorTexture, int depthTexture, int colorLevel, int depthLevel) {
        GlEmulation.get().bindFramebufferTextures(
            framebuffer, colorTexture, depthTexture, colorLevel, depthLevel);
    }

    @Override
    public void blitFrameBuffers(
        int srcFramebuffer,
        int dstFramebuffer,
        int srcX0,
        int srcY0,
        int srcX1,
        int srcY1,
        int dstX0,
        int dstY0,
        int dstX1,
        int dstY1,
        int mask,
        int filter) {
        GlEmulation.get().blitFramebufferBetween(
            srcFramebuffer,
            dstFramebuffer,
            srcX0,
            srcY0,
            srcX1,
            srcY1,
            dstX0,
            dstY0,
            dstX1,
            dstY1,
            mask);
    }

    @Override
    public int createBuffer() {
        return 0;
    }

    @Override
    public void bufferData(int buffer, long offset, int size) {
    }

    @Override
    public void bufferData(int buffer, ByteBuffer data, int usage) {
    }

    @Override
    public void bufferSubData(int buffer, long offset, ByteBuffer data, int usage) {
    }

    @Override
    public void bufferStorage(int buffer, long size, int flags) {
    }

    @Override
    public void bufferStorage(int buffer, ByteBuffer data, int flags) {
    }

    @Override
    public ByteBuffer mapBufferRange(int buffer, long offset, long length, int access, int flags) {
        return null;
    }

    @Override
    public void unmapBuffer(int buffer, int flags) {
    }

    @Override
    public void flushMappedBufferRange(int buffer, long offset, long length, int flags) {
    }

    @Override
    public void copyBufferSubData(
        int readBuffer, int writeBuffer, long readOffset, long writeOffset, long size) {
    }
}
