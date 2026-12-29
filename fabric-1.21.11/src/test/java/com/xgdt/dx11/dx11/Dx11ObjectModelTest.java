package com.xgdt.dx11.dx11;

import static org.junit.jupiter.api.Assertions.assertTrue;

import com.mojang.blaze3d.opengl.GlSampler;
import com.mojang.blaze3d.opengl.GlTexture;
import com.mojang.blaze3d.opengl.GlTextureView;
import org.junit.jupiter.api.Test;

/**
 * OpenGL-era mods cast Mojang's render objects to the GL classes, not only
 * call raw LWJGL. The D3D11 object model must satisfy those casts for every
 * texture, texture view and sampler the backend creates, otherwise a mod
 * crashes the frame with a {@link ClassCastException}, for example when it
 * reads a render target's texture view or a chunk shader's sampler.
 */
class Dx11ObjectModelTest {
    @Test
    void engineTextureAndViewAreGlObjects() throws ClassNotFoundException {
        ClassLoader loader = Dx11ObjectModelTest.class.getClassLoader();

        Class<?> texture = Class.forName("com.xgdt.dx11.dx11.Dx11Texture", false, loader);
        Class<?> view = Class.forName("com.xgdt.dx11.dx11.Dx11TextureView", false, loader);

        assertTrue(GlTexture.class.isAssignableFrom(texture),
            "engine textures must satisfy (GlTexture) casts");
        assertTrue(GlTextureView.class.isAssignableFrom(view),
            "engine texture views must satisfy (GlTextureView) casts");
    }

    @Test
    void engineSamplersAreGlSamplers() throws ClassNotFoundException {
        ClassLoader loader = Dx11ObjectModelTest.class.getClassLoader();
        Class<?> sampler = Class.forName("com.xgdt.dx11.dx11.Dx11Sampler", false, loader);

        assertTrue(GlSampler.class.isAssignableFrom(sampler),
            "engine samplers must satisfy (GlSampler) casts");
        // The synthetic name must be readable through the exact method the
        // OpenGL-era mods call after the cast.
        assertTrue(hasMethod(sampler, "getId"));
    }

    private static boolean hasMethod(Class<?> type, String name) {
        for (java.lang.reflect.Method method : type.getMethods()) {
            if (method.getName().equals(name) && method.getParameterCount() == 0) {
                return true;
            }
        }
        return false;
    }
}
