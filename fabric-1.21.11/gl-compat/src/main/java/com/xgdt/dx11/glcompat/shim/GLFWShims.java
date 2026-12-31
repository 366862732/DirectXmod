package com.xgdt.dx11.glcompat.shim;

/**
 * GLFW shims for the three calls a context-less game must survive: mods
 * making secondary GL windows or swapping buffers would otherwise throw
 * GLFWExceptions on a GLFW_NO_API window. Everything else passes through to
 * real GLFW untouched.
 */
public final class GLFWShims {
    private GLFWShims() {
    }

    /** True when this GLFW method is intercepted. */
    public static boolean handles(String name, String desc) {
        return switch (name) {
            case "glfwSwapBuffers", "glfwMakeContextCurrent" -> true;
            default -> false;
        };
    }

    /** No-op: there is no GL context to swap; the D3D swapchain presents. */
    public static void glfwSwapBuffers(long window) {
    }

    /** No-op success: the emulation is always "current" on every thread. */
    public static void glfwMakeContextCurrent(long window) {
    }
}
