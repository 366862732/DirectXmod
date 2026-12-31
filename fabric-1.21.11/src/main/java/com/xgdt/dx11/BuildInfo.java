package com.xgdt.dx11;

/** Build identity logged at startup so a support log proves which jar ran. */
public final class BuildInfo {
    /** Bump together with the staged artifact set. */
    public static final String ID = "1.21.11-r61-2026-12-21";

    /**
     * Must equal {@code DX11_NATIVE_BUILD_ID} in
     * {@code native-1.21.11/src/dx11_build.h}.  The two halves are compared when
     * the device is created, so a jar can no longer run an older native DLL
     * that happens to keep the same JNI ABI.
     */
    public static final String NATIVE_ID = ID;

    private BuildInfo() {
    }
}
