package com.mojang.blaze3d.opengl;

import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import com.mojang.blaze3d.buffers.GpuBuffer;
import com.mojang.blaze3d.buffers.GpuBufferSlice;
import com.mojang.blaze3d.buffers.GpuFence;
import com.mojang.blaze3d.platform.NativeImage;
import com.mojang.blaze3d.systems.CommandEncoder;
import com.mojang.blaze3d.systems.GpuQuery;
import com.mojang.blaze3d.systems.RenderPass;
import com.mojang.blaze3d.textures.GpuTexture;
import com.mojang.blaze3d.textures.GpuTextureView;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.Proxy;
import java.nio.ByteBuffer;
import java.util.HashSet;
import java.util.OptionalDouble;
import java.util.OptionalInt;
import java.util.Set;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;
import org.objectweb.asm.Type;

/**
 * The device must hand out a real {@link GlCommandEncoder} object, not only a
 * {@link CommandEncoder}.
 *
 * <p>Mods mix into {@link GlCommandEncoder} and cast the device's encoder to
 * their mixin-added interface (for example a {@code GlCommandEncoderAccessor}).
 * A plain D3D11 encoder fails that cast. Extending
 * {@link GlCommandEncoder} makes every such mixin contract apply to the compat
 * object, while these tests pin the second half of the rule: all real GPU work
 * must still reach the D3D11 encoder rather than the inherited GL bodies.</p>
 */
class GlCompatCommandEncoderTest {
    @Test
    void isAGlCommandEncoderSoEncoderMixinsApply() {
        GlCompatDevice device = GlCompatDevice.allocate();
        CommandEncoder delegate = recordingEncoder(new HashSet<>());

        GlCompatCommandEncoder encoder = new GlCompatCommandEncoder(device, delegate);

        assertInstanceOf(GlCommandEncoder.class, encoder);
        assertSame(delegate, encoder.delegate());
    }

    @Test
    void everyCommandEncoderOperationDelegatesToD3d11() throws Exception {
        GlCompatDevice device = GlCompatDevice.allocate();
        Set<String> calls = new HashSet<>();
        CommandEncoder delegate = recordingEncoder(calls);
        GlCompatCommandEncoder encoder = new GlCompatCommandEncoder(device, delegate);

        for (Method contract : CommandEncoder.class.getMethods()) {
            if (Modifier.isStatic(contract.getModifiers())) {
                continue;
            }
            contract.invoke(encoder, argumentsFor(contract));
            assertTrue(calls.contains(key(contract)),
                contract.getName() + Type.getMethodDescriptor(contract)
                    + " must delegate to the D3D11 encoder; the inherited "
                    + "GlCommandEncoder body would touch a GL context");
        }
    }

    @Test
    void everyCommandEncoderMethodIsOverriddenLocally() {
        for (Method contract : CommandEncoder.class.getMethods()) {
            if (Modifier.isStatic(contract.getModifiers())) {
                continue;
            }
            try {
                GlCompatCommandEncoder.class.getDeclaredMethod(
                    contract.getName(), contract.getParameterTypes());
            } catch (NoSuchMethodException missing) {
                fail(contract.getName() + Type.getMethodDescriptor(contract)
                    + " must be overridden in the compat encoder; the inherited "
                    + "GlCommandEncoder body would touch a GL context");
            }
        }
    }

    private static CommandEncoder recordingEncoder(Set<String> calls) {
        return (CommandEncoder) Proxy.newProxyInstance(
            GlCompatCommandEncoderTest.class.getClassLoader(),
            new Class<?>[]{CommandEncoder.class},
            (proxy, method, args) -> {
                if (method.getDeclaringClass() == Object.class) {
                    return switch (method.getName()) {
                        case "toString" -> "recording encoder";
                        case "hashCode" -> System.identityHashCode(proxy);
                        case "equals" -> proxy == args[0];
                        default -> null;
                    };
                }
                calls.add(key(method));
                return defaultValue(method.getReturnType());
            });
    }

    private static String key(Method method) {
        return method.getName() + Type.getMethodDescriptor(method);
    }

    private static Object[] argumentsFor(Method method) {
        Class<?>[] types = method.getParameterTypes();
        Object[] arguments = new Object[types.length];
        for (int i = 0; i < types.length; i++) {
            arguments[i] = defaultValue(types[i]);
        }
        return arguments;
    }

    private static Object defaultValue(Class<?> type) {
        if (!type.isPrimitive()) {
            if (type == Supplier.class) {
                return (Supplier<String>) () -> "compat encoder test";
            }
            if (type == OptionalInt.class) {
                return OptionalInt.empty();
            }
            if (type == OptionalDouble.class) {
                return OptionalDouble.empty();
            }
            if (type == ByteBuffer.class) {
                return ByteBuffer.allocate(0);
            }
            if (type == GpuBuffer.class
                || type == GpuBufferSlice.class
                || type == GpuFence.class
                || type == GpuQuery.class
                || type == RenderPass.class
                || type == GpuTexture.class
                || type == GpuTextureView.class
                || type == NativeImage.class
                || type == Runnable.class) {
                return null;
            }
            return null;
        }
        if (type == boolean.class) {
            return false;
        }
        if (type == long.class) {
            return 0L;
        }
        if (type == float.class) {
            return 0.0F;
        }
        if (type == double.class) {
            return 0.0D;
        }
        return 0;
    }
}
