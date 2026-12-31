package com.xgdt.dx11.dx11;

import com.mojang.blaze3d.textures.GpuSampler;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import org.jspecify.annotations.Nullable;

/**
 * Maps the synthetic OpenGL sampler names carried by engine samplers back to
 * the device objects.
 *
 * <p>Core samplers are {@link com.mojang.blaze3d.opengl.GlSampler} subclasses
 * so mods written against Mojang's OpenGL object model can read a numeric
 * sampler name and bind it with {@code glBindSampler}. Those names do not
 * exist in a real GL context; the optional {@code gl4dx11-glcompat} jar
 * resolves them through this registry and binds the owning engine sampler onto
 * D3D11. The registry lives in the core for the same reason
 * {@link GlTextureNames} does: the core owns sampler creation and the compat
 * jar is optional.</p>
 *
 * <p>Names start at {@code 0x50000000}, above both the compat layer's small
 * sequential sampler names and the synthetic texture range, so the namespaces
 * cannot collide. Registration is skipped unless the compat layer flipped
 * {@link #activate()} during {@code preLaunch}; without the compat jar this
 * class costs one atomic increment per sampler and no map traffic.</p>
 */
public final class GlSamplerNames {
    /** First synthetic sampler name; leaves 0x00000001..0x4FFFFFFF to glcompat. */
    public static final int FIRST_NAME = 0x50000000;

    private static final AtomicInteger NEXT = new AtomicInteger(FIRST_NAME);
    private static final Map<Integer, GpuSampler> BY_NAME = new ConcurrentHashMap<>();
    private static volatile boolean active;

    private GlSamplerNames() {
    }

    /**
     * Enables name registration. Called by the compatibility layer once its
     * backend probe succeeded, before any game class is transformed.
     */
    public static void activate() {
        active = true;
    }

    public static boolean isActive() {
        return active;
    }

    /** Reserves the next unique synthetic GL sampler name. */
    public static int allocate() {
        return NEXT.getAndIncrement();
    }

    /** Associates a name with its sampler; a no-op while inactive. */
    public static void register(int name, GpuSampler sampler) {
        if (active) {
            BY_NAME.put(name, sampler);
        }
    }

    /** Drops a name; safe while inactive. */
    public static void unregister(int name) {
        if (!BY_NAME.isEmpty()) {
            BY_NAME.remove(name);
        }
    }

    /** The live sampler behind a synthetic name, or null. */
    public static @Nullable GpuSampler get(int name) {
        return active ? BY_NAME.get(name) : null;
    }

    public static boolean contains(int name) {
        return active && BY_NAME.containsKey(name);
    }

    /** Number of registered names; exposed for diagnostics and tests. */
    public static int size() {
        return BY_NAME.size();
    }

    /** Test hook: disables registration and clears every name. */
    static void resetForTest() {
        active = false;
        BY_NAME.clear();
        NEXT.set(FIRST_NAME);
    }
}
