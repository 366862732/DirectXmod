package com.xgdt.dx11.glcompat.install;

import java.util.List;
import org.jspecify.annotations.Nullable;
import org.objectweb.asm.tree.ClassNode;
import org.spongepowered.asm.mixin.MixinEnvironment;
import org.spongepowered.asm.mixin.transformer.IMixinTransformer;
import org.spongepowered.asm.mixin.transformer.ext.IExtensionRegistry;

/**
 * Delegating {@link IMixinTransformer} that rewrites OpenGL call sites after
 * real mixins apply.
 *
 * <p>Only {@link #transformClassBytes(String, String, byte[])} adds work (that
 * is the single entry Fabric Loader's Knot calls). The rewrite runs after
 * delegation so GL calls injected by other mods' mixins are caught too, and it
 * bails to the untransformed bytes whenever anything looks wrong: a broken
 * rewrite must degrade to today's behaviour (crash at the GL call), never to a
 * new failure mode.</p>
 */
public final class GlCompatTransformer implements IMixinTransformer {
    /** Set once a mod mixin modifies the GL encoder or render-pass classes. */
    private static volatile boolean chainDrawHooks;

    private final IMixinTransformer delegate;
    private final ClassLoader knot;

    public GlCompatTransformer(IMixinTransformer delegate, ClassLoader knot) {
        this.delegate = delegate;
        this.knot = knot;
    }

    /** True when a mod mixin modified the GL encoder or render-pass classes. */
    public static boolean chainHooks() {
        return chainDrawHooks;
    }

    private static boolean isChainHookTarget(@Nullable String name) {
        if (name == null) {
            return false;
        }
        String normalized = name.replace('/', '.');
        return normalized.equals("com.mojang.blaze3d.opengl.GlCommandEncoder")
            || normalized.equals("com.mojang.blaze3d.opengl.GlRenderPass")
            || normalized.equals("net.minecraft.class_10860")
            || normalized.equals("net.minecraft.class_10866");
    }

    @Override
    public byte[] transformClassBytes(String name, String transformedName, byte[] basicClass) {
        byte[] transformed = this.delegate.transformClassBytes(name, transformedName, basicClass);
        if (transformed == null) {
            return null;
        }
        // Compare pre-rewrite bytes: our own GL call rewrite runs below and
        // must not be mistaken for a mod mixin touching the draw chain.
        if (basicClass != null
            && (isChainHookTarget(name) || isChainHookTarget(transformedName))
            && !java.util.Arrays.equals(transformed, basicClass)) {
            chainDrawHooks = true;
        }
        // Self-exclusion as pure string logic, BEFORE any reference into this
        // package: GLRewriteRules also excludes our own classes, but reading
        // that exclusion requires loading GLRewriteRules first. Doing that
        // from inside transformClassBytes re-enters this method while Knot is
        // still defining that very class, which raises a ClassCircularityError
        // that Knot reports as a deep "Mixin transformation of GLRewriteRules failed"
        // chain and that can kill an optional mod's preLaunch hook.
        if (name == null
            || name.startsWith("com.xgdt.dx11.")
            || name.startsWith("com/xgdt/dx11.")
            || name.startsWith("com.mojang.blaze3d.opengl.GlCompat")
            || name.startsWith("com/mojang/blaze3d/opengl/GlCompat")) {
            return transformed;
        }
        try {
            if (GLCoreRewriter.isGlCoreClass(name)) {
                return GLCoreRewriter.patch(transformed);
            }
            if (GLRewriteRules.shouldRewrite(name)) {
                return GLCallRewriter.rewrite(name, transformed);
            }
        } catch (Throwable t) {
            try {
                GLRewriteRules.noteRewriteFailure(name, t);
            } catch (Throwable ignored) {
                // the rule table itself is unavailable; a missing rewrite
                // means the mod's GL call fails at runtime, never a launch
                // failure
            }
        }
        return transformed;
    }

    @Override
    public void audit(MixinEnvironment environment) {
        this.delegate.audit(environment);
    }

    @Override
    public List<String> reload(String mixinClass, ClassNode classNode) {
        return this.delegate.reload(mixinClass, classNode);
    }

    @Override
    public boolean computeFramesForClass(MixinEnvironment environment, String name, ClassNode classNode) {
        return this.delegate.computeFramesForClass(environment, name, classNode);
    }

    @Override
    public byte[] transformClass(MixinEnvironment environment, String name, byte[] classBytes) {
        return this.delegate.transformClass(environment, name, classBytes);
    }

    @Override
    public boolean transformClass(MixinEnvironment environment, String name, ClassNode classNode) {
        return this.delegate.transformClass(environment, name, classNode);
    }

    @Override
    public boolean couldTransformClass(MixinEnvironment environment, String name) {
        return this.delegate.couldTransformClass(environment, name);
    }

    @Override
    public byte[] generateClass(MixinEnvironment environment, String name) {
        return this.delegate.generateClass(environment, name);
    }

    @Override
    public boolean generateClass(MixinEnvironment environment, String name, ClassNode classNode) {
        return this.delegate.generateClass(environment, name, classNode);
    }

    @Override
    public IExtensionRegistry getExtensions() {
        return this.delegate.getExtensions();
    }
}
