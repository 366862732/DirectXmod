package com.xgdt.dx11.glcompat;

/** Build identity reported at startup. */
public final class GlCompatBuild {
    /** Bump together with the staged artifact set. */
    public static final String ID = "glcompat-r61-2026-12-21";
    /**
     * Capability summary recorded next to {@link #ID} in the startup log.
     * Keep this high-level; implementation details belong in code comments.
     */
    public static final String FEATURES =
        "opengl-45-shims,dsa,renderbuffer-framebuffer,texture-views,"
            + "indirect-draw,vertex-arrays,debug-output,program-reflection,"
            + "buffer-storage,buffer-mapping,glstatemanager-cache-coherence,"
            + "dsa-texture-unit-bind";

    private GlCompatBuild() {
    }
}
