package com.xgdt.dx11;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.AnnotationNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.MethodNode;

/**
 * Guards against Mixin runtime traps that only show up on a real client.
 *
 * <p>Fabric Loader 0.19.x bundles MixinExtras 0.5.4.  Its
 * {@code FactoryRedirectWrapperMixinTransformer} reads the {@code at} member of
 * every {@code @Redirect} as a single {@code AnnotationNode}, but Mixin stores
 * it as a one-element list, so any mixin that uses {@code @Redirect} throws a
 * {@code ClassCastException} while the target class is transformed.  The
 * crash happens at class load time, not at startup, so it is invisible to the
 * unit tests unless we check for it here.</p>
 *
 * <p>Two mods redirecting the same constant with {@code @ModifyConstant} are
 * resolved by Mixin's mixin priority and config order: the injector applied
 * last is skipped with a warning, and the skipped injector still runs its
 * callback-count check.  With the default {@code require = 1} that throws
 * {@code InjectionError} and aborts startup (ImmediatelyFast's font-atlas
 * mixin hit exactly this against {@link com.xgdt.dx11.mixin.immediate.FontTextureMixin}).
 * Any remaining constant modifier must therefore opt out of the require check,
 * and its mixin must state its priority explicitly so the winner is not left
 * to config load order.</p>
 */
class MixinCompatibilityTest {
    private static final String REDIRECT_DESCRIPTOR =
        "Lorg/spongepowered/asm/mixin/injection/Redirect;";
    private static final String INJECT_DESCRIPTOR =
        "Lorg/spongepowered/asm/mixin/injection/Inject;";
    private static final String MODIFY_CONSTANT_DESCRIPTOR =
        "Lorg/spongepowered/asm/mixin/injection/ModifyConstant;";
    private static final String MIXIN_DESCRIPTOR =
        "Lorg/spongepowered/asm/mixin/Mixin;";

    @Test
    void perfMixinsDoNotUseRedirect() throws IOException, URISyntaxException {
        Path mixinDirectory = mixinClassDirectory();
        List<String> offenders = new ArrayList<>();
        try (Stream<Path> files = Files.walk(mixinDirectory)) {
            for (Path file : files.filter(path -> path.toString().endsWith(".class")).toList()) {
                String constantPool =
                    new String(Files.readAllBytes(file), StandardCharsets.ISO_8859_1);
                if (constantPool.contains(REDIRECT_DESCRIPTOR)) {
                    offenders.add(mixinDirectory.relativize(file).toString());
                }
            }
        }

        assertEquals(
            List.of(),
            offenders,
            "MixinExtras 0.5.4 (bundled with Fabric Loader 0.19.x) throws ClassCastException "
                + "while scanning any @Redirect; use @WrapOperation instead. Offending classes: "
                + offenders);
    }

    @Test
    void modifyConstantMixinsDeclarePriorityAndAllowConflicts()
        throws IOException, URISyntaxException {
        Path mixinDirectory = mixinClassDirectory();
        List<String> offenders = new ArrayList<>();
        try (Stream<Path> files = Files.walk(mixinDirectory)) {
            for (Path file : files.filter(path -> path.toString().endsWith(".class")).toList()) {
                byte[] bytes = Files.readAllBytes(file);
                ClassNode node = new ClassNode();
                new ClassReader(bytes).accept(
                    node, ClassReader.SKIP_CODE | ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
                AnnotationNode mixin = annotation(node.visibleAnnotations, MIXIN_DESCRIPTOR);
                Object priority = mixin == null ? null : annotationValue(mixin, "priority");
                for (MethodNode method : node.methods) {
                    AnnotationNode modify =
                        annotation(method.visibleAnnotations, MODIFY_CONSTANT_DESCRIPTOR);
                    if (modify == null) {
                        continue;
                    }
                    if (priority == null || ((Integer) priority) == 1000) {
                        offenders.add(
                            mixinDirectory.relativize(file) + "#" + method.name
                                + " needs an explicit non-1000 @Mixin priority");
                    }
                    Object require = annotationValue(modify, "require");
                    if (!(require instanceof Integer value) || value != 0) {
                        offenders.add(
                            mixinDirectory.relativize(file) + "#" + method.name
                                + " needs require = 0 so a conflict skip does not fail");
                    }
                }
            }
        }

        assertEquals(
            List.of(),
            offenders,
            "A @ModifyConstant handler can be skipped when another mod redirects the same "
                + "constant. Declare the mixin priority and set require = 0, or inject around "
                + "the call instead of the constant. Offenders: " + offenders);
    }

    @Test
    void fontTextureMixinDoesNotCompeteWithImmediatelyFast() throws IOException, URISyntaxException {
        Path mixinFile = mixinClassDirectory().resolve("immediate/FontTextureMixin.class");
        assertTrue(Files.isRegularFile(mixinFile), "FontTextureMixin output missing: " + mixinFile);
        String constantPool = new String(Files.readAllBytes(mixinFile), StandardCharsets.ISO_8859_1);
        assertTrue(
            !constantPool.contains(MODIFY_CONSTANT_DESCRIPTOR),
            "ImmediatelyFast redirects FontTexture's 256 constants with @ModifyConstant; keep "
                + "FontTextureMixin on ModifyArgs/invocation injection so both mods coexist");
    }

    @Test
    void fontTextureAddInjectionUsesReturnableCallback()
        throws IOException, URISyntaxException {
        Path mixinFile = mixinClassDirectory().resolve("immediate/FontTextureMixin.class");
        byte[] bytes = Files.readAllBytes(mixinFile);
        ClassNode node = new ClassNode();
        new ClassReader(bytes).accept(
            node, ClassReader.SKIP_CODE | ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
        MethodNode remember = node.methods.stream()
            .filter(method -> "dx11$rememberBitmap".equals(method.name))
            .findFirst()
            .orElseThrow(() -> new AssertionError("dx11$rememberBitmap handler missing"));
        assertTrue(
            annotation(remember.visibleAnnotations, INJECT_DESCRIPTOR) != null,
            "dx11$rememberBitmap must keep its @Inject annotation");
        Type[] arguments = Type.getArgumentTypes(remember.desc);
        assertEquals(
            "Lorg/spongepowered/asm/mixin/injection/callback/CallbackInfoReturnable;",
            arguments[arguments.length - 1].getDescriptor(),
            "FontTexture.add returns BakedSheetGlyph; its @Inject handler needs "
                + "CallbackInfoReturnable or Mixin aborts class transformation");
    }

    private static AnnotationNode annotation(List<AnnotationNode> annotations, String descriptor) {
        if (annotations == null) {
            return null;
        }
        for (AnnotationNode annotation : annotations) {
            if (descriptor.equals(annotation.desc)) {
                return annotation;
            }
        }
        return null;
    }

    private static Object annotationValue(AnnotationNode annotation, String name) {
        if (annotation.values == null) {
            return null;
        }
        for (int i = 0; i + 1 < annotation.values.size(); i += 2) {
            if (name.equals(annotation.values.get(i))) {
                return annotation.values.get(i + 1);
            }
        }
        return null;
    }

    private static Path mixinClassDirectory() throws URISyntaxException {
        Path testClasses = Path.of(
            MixinCompatibilityTest.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        Path mainClasses = testClasses.getParent().resolve("main");
        Path mixinClasses = mainClasses.resolve("com/xgdt/dx11/mixin");
        assertTrue(Files.isDirectory(mixinClasses), "mixin output missing: " + mixinClasses);
        return mixinClasses;
    }
}
