package com.xgdt.dx11.glcompat.backend;

import org.jspecify.annotations.Nullable;

/**
 * GL vertex array state: per-attribute format descriptions, vertex buffer
 * binding points (ARB_vertex_attrib_binding) and the element-array binding.
 * Attribute index equals the GL location, which the compatibility layer
 * defines as the shader's attribute declaration order.
 *
 * <p>Classic {@code glVertexAttribPointer(index, ...)} is expressed as a
 * format on attribute {@code index}, binding that attribute to binding point
 * {@code index}, and binding the currently bound {@code GL_ARRAY_BUFFER} at
 * that point with the pointer as binding offset.  ARB_vertex_attrib_binding
 * callers can instead bind one buffer at one point and point any number of
 * attributes at it with per-attribute relative offsets.  The effective byte
 * offset of an attribute is {@code bindingOffset[binding] + offset[index]}
 * and the fetch stride/divisor are the binding point's.</p>
 */
public final class CompatVertexArray {
    public static final int MAX_ATTRIBS = 16;
    public static final int MAX_BINDING_POINTS = 16;

    public final int id;

    /** One row per attribute index. */
    public final boolean[] enabled = new boolean[MAX_ATTRIBS];
    public final int[] glType = new int[MAX_ATTRIBS];
    public final int[] count = new int[MAX_ATTRIBS];
    public final boolean[] normalized = new boolean[MAX_ATTRIBS];
    /** {@code true} when the pointer was set with {@code glVertexAttribIPointer}. */
    public final boolean[] intType = new boolean[MAX_ATTRIBS];
    /** Legacy mirror of the binding stride, kept for diagnostics/tests. */
    public final int[] stride = new int[MAX_ATTRIBS];
    /** Relative byte offset of the attribute inside its binding point. */
    public final long[] offset = new long[MAX_ATTRIBS];
    /** Binding point index feeding each attribute. */
    public final int[] attribBinding = new int[MAX_ATTRIBS];

    /** One row per vertex buffer binding point. */
    public final @Nullable Integer[] bindingBuffer = new Integer[MAX_BINDING_POINTS];
    public final long[] bindingOffset = new long[MAX_BINDING_POINTS];
    public final int[] bindingStride = new int[MAX_BINDING_POINTS];
    public final int[] bindingDivisor = new int[MAX_BINDING_POINTS];

    public @Nullable Integer elementBuffer;

    public CompatVertexArray(int id) {
        this.id = id;
        for (int i = 0; i < MAX_ATTRIBS; ++i) {
            this.attribBinding[i] = i;
        }
    }
}
