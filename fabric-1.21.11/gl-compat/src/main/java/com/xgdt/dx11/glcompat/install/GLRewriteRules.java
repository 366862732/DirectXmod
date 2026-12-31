package com.xgdt.dx11.glcompat.install;

import com.xgdt.dx11.glcompat.GlCompatLog;
import java.util.Set;

/**
 * Decides which classes get the OpenGL call-site rewrite.
 *
 * <p>Everything loaded through Knot is rewritten except the classes that must
 * never be touched: this layer's own code (its shims call real LWJGL as a
 * fallback and must not recurse), Sponge Mixin, ASM, Fabric Loader internals,
 * MixinExtras, and LWJGL itself. Vanilla Minecraft and Fabric API classes are
 * included too: on the D3D11 path their GL code is dead, while mods often
 * inject GL calls into vanilla classes through mixins, and those calls have to
 * be caught.</p>
 */
public final class GLRewriteRules {
    /** Package prefixes that are never rewritten. */
    private static final Set<String> EXCLUDED_PREFIXES = Set.of(
        "com.xgdt.dx11.",
        // The device/framebuffer facades live in Mojang's package but are this
        // layer's own code; rewriting their device accessor call would recurse.
        "com.mojang.blaze3d.opengl.GlCompat",
        "org.spongepowered.",
        "org.objectweb.asm.",
        // Only loader internals must stay untouched; Fabric API rendering
        // classes are mod code and need the same GL rewrite as any other mod.
        "net.fabricmc.loader.",
        "com.llamalad7.",
        "org.lwjgl.",
        "java.",
        "javax.");

    /** Rewrites attempted and failed per class, for the failure log. */
    private static final Set<String> failedClasses =
        java.util.Collections.newSetFromMap(new java.util.concurrent.ConcurrentHashMap<>());

    private GLRewriteRules() {
    }

    public static boolean shouldRewrite(String internalName) {
        String name = internalName.replace('/', '.');
        for (String prefix : EXCLUDED_PREFIXES) {
            if (name.startsWith(prefix)) {
                return false;
            }
        }
        return true;
    }

    public static void noteRewriteFailure(String name, Throwable t) {
        if (failedClasses.add(name) && failedClasses.size() <= 32) {
            GlCompatLog.warnOnce(
                "rewrite:" + name,
                "could not rewrite GL calls in {}; mod GL calls there stay unfiltered ({})",
                name,
                t.toString());
        }
    }
}
