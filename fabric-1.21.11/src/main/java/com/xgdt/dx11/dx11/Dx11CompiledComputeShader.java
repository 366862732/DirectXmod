package com.xgdt.dx11.dx11;

import java.util.List;
import net.fabricmc.api.EnvType;
import net.fabricmc.api.Environment;

/**
 * The result of translating one GL compute program to D3D11 HLSL.
 *
 * @param hlsl          SM5.0 compute shader source
 * @param bindings      active resources in {@code b#} / {@code t#} / {@code u#} order
 * @param uniformSizes  constant-buffer size per slot
 * @param workGroupSize the {@code local_size_x/y/z} values reflected from
 *                      the shader's {@code [numthreads]} declaration
 */
@Environment(EnvType.CLIENT)
record Dx11CompiledComputeShader(
    String hlsl,
    List<Dx11CompiledShader.Binding> bindings,
    int[] uniformSizes,
    int[] workGroupSize) {
}
