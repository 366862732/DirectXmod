package com.xgdt.dx11.dx11;

import com.mojang.blaze3d.textures.GpuTexture;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import org.jspecify.annotations.Nullable;

/**
 * Maps the synthetic OpenGL texture names carried by engine textures back to
 * the device objects.
 *
 * <p>Core textures are {@code GlTexture} subclasses so mods written against
 * Mojang's OpenGL object model can read a numeric texture name from them.
 * Those names do not exist in a real GL
 * context; the optional {@code gl4dx11-glcompat} jar resolves them through
 * this registry and translates the resulting binds/attachments/FBO use onto
 * D3D11. The registry lives in the core (not the compat jar) because the core
 * owns texture creation and the compat jar is optional.</p>
 *
 * <p>Names start at {@code 0x40000000}, far above the small sequential names
 * the compat layer generates for mod-created GL textures, so the two ranges
 * can never collide. Registration is skipped unless the compat layer flipped
 * {@link #activate()} during {@code preLaunch}; without the compat jar this
 * class costs one atomic increment per texture and no map traffic.</p>
 */
public final class GlTextureNames {
    /** First synthetic name; leaves 0x00000001..0x3FFFFFFF to glcompat. */
    public static final int FIRST_NAME = 0x40000000;

    private static final AtomicInteger NEXT = new AtomicInteger(FIRST_NAME);
    private static final Map<Integer, GpuTexture> BY_NAME = new ConcurrentHashMap<>();
    private static volatile boolean active;

    private GlTextureNames() {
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

    /** Reserves the next unique synthetic GL name. */
    public static int allocate() {
        return NEXT.getAndIncrement();
    }

    /** Associates a name with its texture; a no-op while inactive. */
    public static void register(int name, GpuTexture texture) {
        if (active) {
            BY_NAME.put(name, texture);
        }
    }

    /** Drops a name; safe while inactive. */
    public static void unregister(int name) {
        if (!BY_NAME.isEmpty()) {
            BY_NAME.remove(name);
        }
    }

    /** The live texture behind a synthetic name, or null. */
    public static @Nullable GpuTexture get(int name) {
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
