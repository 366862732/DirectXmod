package com.xgdt.dx11.dx11;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;

/**
 * Allocates an object without running its constructor.
 *
 * <p>Some Mojang GL classes perform real GL work in their constructors
 * ({@code GlSampler} creates a sampler object, {@code GlDevice} opens a
 * context). The D3D11 backend must expose those classes so OpenGL-era mods can
 * cast to them, but it has no GL context to run those constructors. The
 * wrappers therefore allocate the object constructor-free and initialize only
 * the state they override.</p>
 */
final class Dx11Allocator {
    private Dx11Allocator() {
    }

    static <T> T allocate(Class<T> type) {
        try {
            return allocateViaReflectionFactory(type);
        } catch (ReflectiveOperationException | RuntimeException first) {
            try {
                return allocateViaUnsafe(type);
            } catch (ReflectiveOperationException | RuntimeException second) {
                second.addSuppressed(first);
                throw new IllegalStateException(
                    "Could not allocate " + type.getName() + " without its GL constructor",
                    second);
            }
        }
    }

    @SuppressWarnings("unchecked")
    private static <T> T allocateViaReflectionFactory(Class<T> type)
        throws ReflectiveOperationException {
        Class<?> factoryClass = Class.forName("sun.reflect.ReflectionFactory");
        Object factory = factoryClass.getMethod("getReflectionFactory").invoke(null);
        Method forSerialization = factoryClass.getMethod(
            "newConstructorForSerialization", Class.class, Constructor.class);
        Constructor<?> constructor = (Constructor<?>) forSerialization.invoke(
            factory, type, Object.class.getDeclaredConstructor());
        constructor.setAccessible(true);
        return (T) constructor.newInstance();
    }

    @SuppressWarnings("unchecked")
    private static <T> T allocateViaUnsafe(Class<T> type) throws ReflectiveOperationException {
        Class<?> unsafeClass = Class.forName("sun.misc.Unsafe");
        Field field = unsafeClass.getDeclaredField("theUnsafe");
        field.setAccessible(true);
        Object unsafe = field.get(null);
        return (T) unsafeClass.getMethod("allocateInstance", Class.class).invoke(unsafe, type);
    }
}
