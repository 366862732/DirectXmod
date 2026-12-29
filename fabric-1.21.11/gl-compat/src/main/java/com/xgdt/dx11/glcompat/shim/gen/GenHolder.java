package com.xgdt.dx11.glcompat.shim.gen;

import java.lang.invoke.MethodHandles;

/**
 * Lookup holder for the generated fallback shim package. {@link
 * MethodHandles.Lookup#defineClass} requires a lookup in the target package,
 * so this small real class anchors {@code com.xgdt.dx11.glcompat.shim.gen}.
 */
public final class GenHolder {
    public static final MethodHandles.Lookup LOOKUP = MethodHandles.lookup();
}
