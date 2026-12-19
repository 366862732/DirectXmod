package com.xgdt.dx12.iris;

import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import it.unimi.dsi.fastutil.ints.Int2IntMap;
import it.unimi.dsi.fastutil.ints.Int2IntMaps;
import java.util.Map;
import net.irisshaders.iris.pipeline.transform.ShaderResourceLayout;
import net.irisshaders.iris.samplers.PackSamplers;
import net.irisshaders.iris.samplers.ProgramSamplers;
import net.irisshaders.iris.samplers.SamplerBindingPlan;
import net.irisshaders.iris.vulkan.VulkanPackResources;

/**
 * Subclass of {@link VulkanPackResources} used purely to satisfy Iris's
 * TransformPatcher cast. The sampler-heap lowering of the Vulkan backend is
 * intentionally skipped (assign returns null), so all resources stay as plain
 * layout(set,binding) descriptors that the DX12 shader compiler flattens.
 */
public final class Dx12PackResources extends VulkanPackResources {
    private final Dx12RenderBackend backend;
    private final PackSamplers pack;

    Dx12PackResources(Dx12RenderBackend backend, PackSamplers pack) {
        super(pack);
        this.backend = backend;
        this.pack = pack;
    }

    @Override
    public void beginFrame(GpuBufferSlice frameUniforms) {
        this.backend.setFrameUniformSlice(frameUniforms);
    }

    @Override
    public void register(ProgramSamplers resources) {
        // No persistent sampler heap for DX12.
    }

    @Override
    public SamplerBindingPlan assign(ProgramSamplers resources) {
        return null;
    }

    @Override
    public Int2IntMap assignStorageBuffers(ProgramSamplers resources) {
        return Int2IntMaps.EMPTY_MAP;
    }

    @Override
    public Map<String, Integer> assignStorageImages(ProgramSamplers resources) {
        return Map.of();
    }

    @Override
    public void close() {
        // Resources are owned by the render target / storage holder lifecycle.
        this.backend.clearTexelSlices();
    }
}
