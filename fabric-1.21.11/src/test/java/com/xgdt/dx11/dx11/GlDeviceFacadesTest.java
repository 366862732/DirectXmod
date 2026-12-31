package com.xgdt.dx11.dx11;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.mojang.blaze3d.opengl.GlDevice;
import com.mojang.blaze3d.systems.GpuDevice;
import java.lang.reflect.Proxy;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * The optional compatibility jar owns the {@code GlDevice} facade. The core
 * must only substitute it when that factory is registered; without it the
 * mixin keeps the self-contained D3D11 initialization path.
 */
class GlDeviceFacadesTest {
    @AfterEach
    void tearDown() {
        GlDeviceFacades.resetForTest();
    }

    @Test
    void withoutAFactoryTheVanillaConstructionPathStays() {
        GpuDevice real = stubDevice();

        assertFalse(GlDeviceFacades.isRegistered());
        assertNull(GlDeviceFacades.create(real));
    }

    @Test
    void registeredFactoryReceivesTheLiveDeviceAndCachesTheFacade() {
        GpuDevice real = stubDevice();
        AtomicReference<GpuDevice> seen = new AtomicReference<>();
        GlDevice facade = Dx11Allocator.allocate(GlDevice.class);

        GlDeviceFacades.register(device -> {
            seen.set(device);
            return facade;
        });

        assertTrue(GlDeviceFacades.isRegistered());
        assertSame(facade, GlDeviceFacades.create(real));
        assertSame(real, seen.get());
        // initRenderer asks twice (once in HEAD, once at the NEW redirect);
        // both must receive the same object so DEVICE and mod-visible casts
        // agree.
        assertSame(facade, GlDeviceFacades.create(real));
    }

    @Test
    void failingFactoryLetsTheCallerFallBackInsteadOfThrowing() {
        GlDeviceFacades.register(device -> {
            throw new IllegalStateException("no facade");
        });

        assertNull(GlDeviceFacades.create(stubDevice()));
    }

    @Test
    void firstRegistrationWins() {
        GlDevice first = Dx11Allocator.allocate(GlDevice.class);
        GlDevice second = Dx11Allocator.allocate(GlDevice.class);

        GlDeviceFacades.register(device -> first);
        GlDeviceFacades.register(device -> second);

        assertSame(first, GlDeviceFacades.create(stubDevice()));
    }

    private static GpuDevice stubDevice() {
        return (GpuDevice) Proxy.newProxyInstance(
            GlDeviceFacadesTest.class.getClassLoader(),
            new Class<?>[]{GpuDevice.class},
            (proxy, method, args) -> {
                throw new UnsupportedOperationException(method.getName());
            });
    }
}
