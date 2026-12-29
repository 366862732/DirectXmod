package com.xgdt.dx11.glcompat.backend;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;

import com.mojang.blaze3d.opengl.GlCompatDevice;
import com.mojang.blaze3d.opengl.GlDevice;
import com.mojang.blaze3d.systems.GpuDevice;
import com.xgdt.dx11.dx11.Dx11State;
import java.lang.reflect.Proxy;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

/**
 * Device accessor substitution: outside the D3D11 backend the real device must
 * come back untouched, so the vanilla GL path stays byte-for-byte equivalent.
 */
class CompatDevicesTest {
    @AfterEach
    void tearDown() {
        CompatDevices.resetForTest();
    }

    @Test
    void inactiveBackendKeepsTheRealDevice() {
        Assumptions.assumeFalse(Dx11State.isActive(), "a D3D11 device is running in this JVM");

        GpuDevice real = stubDevice();

        assertSame(real, CompatDevices.facadeFor(real));
        assertFalse(real instanceof com.mojang.blaze3d.opengl.GlDevice);
    }

    @Test
    void alreadyInstalledFacadeIsNeverWrappedAgain() {
        GlCompatDevice facade = GlCompatDevice.allocate();

        // The initRenderer path stores the facade in RenderSystem.DEVICE before
        // mod hooks run; wrapping it again would make every delegation call
        // recurse into itself.
        assertSame(facade, CompatDevices.facadeFor(facade));
    }

    @Test
    void facadeFactoryEntryPointReturnsNullWhileTheBackendIsInactive() {
        Assumptions.assumeFalse(Dx11State.isActive(), "a D3D11 device is running in this JVM");

        assertNull(CompatDevices.glFacadeFor(stubDevice()));
    }

    private static GpuDevice stubDevice() {
        return (GpuDevice) Proxy.newProxyInstance(
            CompatDevicesTest.class.getClassLoader(),
            new Class<?>[]{GpuDevice.class},
            (proxy, method, args) -> {
                throw new UnsupportedOperationException(method.getName());
            });
    }
}
