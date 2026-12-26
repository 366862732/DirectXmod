package com.xgdt.dx12.dx12;

import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import com.mojang.renderpearl.api.textures.GpuTexture;
import java.lang.reflect.Method;
import java.util.Collections;
import java.util.Map;
import java.util.WeakHashMap;
import net.minecraft.client.Minecraft;
import org.jspecify.annotations.Nullable;

/**
 * Optional Caxton integration.
 *
 * <p>Caxton injects its {@code UnitRangeU} uniform from a mixin into vanilla
 * {@code GuiRenderer.executeDraw}. Mods such as FancyMenu replace that draw path
 * with their own copy of the method, so the injection never runs and the
 * uniform is left unset. Resolve Caxton's page buffer here from the bound
 * {@code Sampler0} texture so the backend can still supply the expected value.
 * All Caxton types are accessed reflectively because Caxton is an optional mod.
 */
final class Dx12CaxtonCompat {
    private static final Map<GpuTexture, GpuBufferSlice> CAPTION_CACHE =
        Collections.synchronizedMap(new WeakHashMap<>());
    private static volatile boolean unavailable;

    private Dx12CaxtonCompat() {
    }

    static @Nullable GpuBufferSlice unitRangeFor(@Nullable GpuTexture texture) {
        if (texture == null || unavailable) {
            return null;
        }
        GpuBufferSlice cached = CAPTION_CACHE.get(texture);
        if (cached != null && !cached.buffer().isClosed()) {
            return cached;
        }
        try {
            Minecraft minecraft = Minecraft.getInstance();
            if (minecraft == null || minecraft.font == null) {
                return null;
            }
            Class<?> rendererHolder = Class.forName("xyz.flirora.caxton.render.HasCaxtonTextRenderer");
            if (!rendererHolder.isInstance(minecraft.font)) {
                unavailable = true;
                return null;
            }
            Object renderer = rendererHolder.getMethod("getCaxtonTextRenderer").invoke(minecraft.font);
            if (renderer == null) {
                return null;
            }
            Object cache = findMethod(renderer.getClass(), "getCache").invoke(renderer);
            if (cache == null) {
                return null;
            }
            Object atlas = findMethod(cache.getClass(), "getAtlas").invoke(cache);
            if (atlas == null) {
                return null;
            }
            Method pageByTexture = findMethod(atlas.getClass(), "getPageByGpuTexture", GpuTexture.class);
            Object page = pageByTexture.invoke(atlas, texture);
            if (page == null) {
                return null;
            }
            Object buffer = findMethod(page.getClass(), "getUnitRangeBuffer").invoke(page);
            if (buffer instanceof GpuBuffer gpuBuffer && !gpuBuffer.isClosed()) {
                GpuBufferSlice slice = gpuBuffer.slice();
                CAPTION_CACHE.put(texture, slice);
                return slice;
            }
        } catch (ClassNotFoundException e) {
            unavailable = true;
        } catch (Throwable ignored) {
            // Caxton is optional: fall back to a zero/default uniform.
        }
        return null;
    }

    private static Method findMethod(Class<?> type, String name, Class<?>... params)
        throws NoSuchMethodException {
        try {
            return type.getMethod(name, params);
        } catch (NoSuchMethodException e) {
            // Mixin-generated subclasses can hide public interface methods; walk up.
            for (Class<?> c = type.getSuperclass(); c != null; c = c.getSuperclass()) {
                try {
                    return c.getMethod(name, params);
                } catch (NoSuchMethodException ignored) {
                }
            }
            for (Class<?> itf : type.getInterfaces()) {
                try {
                    return itf.getMethod(name, params);
                } catch (NoSuchMethodException ignored) {
                }
            }
            throw e;
        }
    }
}
