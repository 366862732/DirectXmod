package com.xgdt.dx11.glcompat.install;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

import java.io.InputStream;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.ClassNode;
import org.spongepowered.asm.mixin.MixinEnvironment;
import org.spongepowered.asm.mixin.transformer.IMixinTransformer;
import org.spongepowered.asm.mixin.transformer.ext.IExtensionRegistry;

/**
 * Reproduces the launch crash from the field: {@code GlCompatTransformer} ran
 * {@link GLRewriteRules#shouldRewrite} (line 35) on every class Knot defines,
 * which forced a load of {@code GLRewriteRules} itself through the transforming
 * loader. The hook then ran again on that very load and re-referenced the
 * class still being defined. The self-recursion surfaced as a ~90-deep
 * "Mixin transformation of GLRewriteRules failed" chain and killed an
 * optional mod's preLaunch.
 *
 * <p>The loader below mirrors the Knot topology: every class it defines is run
 * through the hook first, including the hook's own package. The transformer
 * has to keep its self-exclusion as pure string logic, evaluated before any
 * reference into {@code com.xgdt.dx11.*} that could trigger a class load
 * mid-transform.</p>
 */
class TransformerReentrancyTest {
    /** A class name that passes shouldRewrite (outside every exclusion). */
    private static final String FAKE_CLASS = "example.gl.FakeGLUser";
    private static final String HOOK_CLASS = "com.xgdt.dx11.glcompat.install.GlCompatTransformer";
    private static final String CHILD_PREFIX = "com.xgdt.dx11.glcompat.";
    private static final String FAKE_PREFIX = "example.gl.";

    @Test
    void hookDoesNotReenterOnItsOwnClasses() throws Exception {
        NoopMixinTransformer noop = new NoopMixinTransformer();
        TransformingLoader loader = new TransformingLoader(noop);

        // Load the hook itself through the transforming loader so its symbolic
        // reference to GLRewriteRules resolves through the same loader that
        // runs the hook on every definition, as Knot does.
        Class<?> hookClass = loader.loadClass(HOOK_CLASS);
        IMixinTransformer hook = (IMixinTransformer) hookClass
            .getConstructor(IMixinTransformer.class, ClassLoader.class)
            .newInstance(noop, loader);
        loader.setHook(hook);

        // The crash path: a non-excluded class forces the rule table to load
        // in the middle of its own transformation.
        Class<?> fake = loader.loadClass(FAKE_CLASS);
        assertNotNull(fake);

        Class<?> rules = loader.loadClass("com.xgdt.dx11.glcompat.install.GLRewriteRules");
        boolean verdict = (boolean) rules
            .getMethod("shouldRewrite", String.class)
            .invoke(null, FAKE_CLASS);
        assertEquals(true, verdict, "fake class must still be a rewrite target");
    }

    /** Loader that runs the hook on every class it defines, like Knot. */
    static final class TransformingLoader extends ClassLoader {
        private IMixinTransformer hook;

        TransformingLoader(IMixinTransformer hook) {
            super(TransformingLoader.class.getClassLoader());
            this.hook = hook;
        }

        void setHook(IMixinTransformer hook) {
            this.hook = hook;
        }

        @Override
        protected synchronized Class<?> loadClass(String name, boolean resolve)
                throws ClassNotFoundException {
            if (name.startsWith(CHILD_PREFIX) || name.startsWith(FAKE_PREFIX)) {
                Class<?> loaded = findLoadedClass(name);
                if (loaded == null) {
                    loaded = findClass(name);
                }
                if (resolve) {
                    resolveClass(loaded);
                }
                return loaded;
            }
            return super.loadClass(name, resolve);
        }

        @Override
        protected Class<?> findClass(String name) throws ClassNotFoundException {
            byte[] original = classBytes(name);
            byte[] transformed = this.hook.transformClassBytes(name, name, original);
            byte[] bytes = transformed != null ? transformed : original;
            return defineClass(name, bytes, 0, bytes.length);
        }

        private byte[] classBytes(String name) throws ClassNotFoundException {
            if (name.equals(FAKE_CLASS)) {
                return fakeClassBytes();
            }
            try (InputStream in = getParent().getResourceAsStream(name.replace('.', '/') + ".class")) {
                if (in == null) {
                    throw new ClassNotFoundException(name);
                }
                return in.readAllBytes();
            } catch (java.io.IOException e) {
                throw new ClassNotFoundException(name, e);
            }
        }

        /** Minimal valid class, no GL references; the rewrite must no-op it. */
        private static byte[] fakeClassBytes() {
            ClassWriter writer = new ClassWriter(0);
            writer.visit(Opcodes.V1_8, Opcodes.ACC_PUBLIC, "example/gl/FakeGLUser",
                null, "java/lang/Object", null);
            writer.visitEnd();
            return writer.toByteArray();
        }
    }

    /** Stand-in for the real Mixin pipeline: passes bytes through untouched. */
    static final class NoopMixinTransformer implements IMixinTransformer {
        @Override
        public byte[] transformClassBytes(String name, String transformedName, byte[] basicClass) {
            return basicClass;
        }

        @Override
        public void audit(MixinEnvironment environment) {
        }

        @Override
        public List<String> reload(String mixinClass, ClassNode classNode) {
            return List.of();
        }

        @Override
        public boolean computeFramesForClass(MixinEnvironment environment, String name, ClassNode classNode) {
            return false;
        }

        @Override
        public byte[] transformClass(MixinEnvironment environment, String name, byte[] classBytes) {
            return classBytes;
        }

        @Override
        public boolean transformClass(MixinEnvironment environment, String name, ClassNode classNode) {
            return false;
        }

        @Override
        public boolean couldTransformClass(MixinEnvironment environment, String name) {
            return false;
        }

        @Override
        public byte[] generateClass(MixinEnvironment environment, String name) {
            return null;
        }

        @Override
        public boolean generateClass(MixinEnvironment environment, String name, ClassNode classNode) {
            return false;
        }

        @Override
        public IExtensionRegistry getExtensions() {
            return null;
        }
    }
}
