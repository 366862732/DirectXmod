package com.xgdt.dx12.iris;

import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import com.xgdt.dx12.dx12.Dx12GpuBuffer;
import com.xgdt.dx12.dx12.Dx12GpuSampler;
import com.xgdt.dx12.dx12.Dx12GpuTextureView;
import java.nio.ByteBuffer;
import java.util.List;
import java.util.Map;
import net.irisshaders.iris.Iris;
import net.irisshaders.iris.backend.IrisImage;
import net.irisshaders.iris.gl.sampler.GlSampler;
import net.irisshaders.iris.gl.sampler.SamplerHolder;
import net.irisshaders.iris.pipeline.transform.ShaderResourceLayout;
import net.irisshaders.iris.samplers.ProgramSamplers;
import net.irisshaders.iris.uniforms.buffer.DrawUniforms;

/** Resolves Iris program resources into native descriptor binding arrays. */
final class Dx12IrisBindings {
    private Dx12IrisBindings() {
    }

    static final class Snapshot {
        final Dx12IrisShaderCompiler.Plan plan;
        final int[] types;
        final long[] buffers;
        final long[] offsets;
        final long[] lengths;
        final int[] texelFormats;
        final long[] views;
        final long[] samplers;
        final byte[] pushBase;
        final int pushSize;

        Snapshot(Dx12IrisShaderCompiler.Plan plan) {
            this.plan = plan;
            int n = plan.slots().size();
            this.types = new int[n];
            this.buffers = new long[n];
            this.offsets = new long[n];
            this.lengths = new long[n];
            this.texelFormats = new int[n];
            this.views = new long[n];
            this.samplers = new long[n];
            this.pushBase = new byte[128];
            this.pushSize = 0;
        }
    }

    static Snapshot snapshot(Dx12RenderBackend backend, Dx12IrisShaderCompiler.Plan plan,
        ProgramSamplers resources, DrawUniforms uniforms) {
        Snapshot s = new Snapshot(plan);
        List<Dx12IrisShaderCompiler.Slot> slots = plan.slots();
        Map<String, List<GpuBufferSlice>> packBuffers = null;
        int pushLen = 0;
        for (int i = 0; i < slots.size(); i++) {
            Dx12IrisShaderCompiler.Slot slot = slots.get(i);
            s.types[i] = slot.nativeType();
            switch (slot.kind()) {
                case PUSH_CONSTANTS -> {
                    ByteBuffer push = uniforms.pushConstants();
                    if (push != null) {
                        ByteBuffer dup = push.duplicate();
                        int len = Math.min(dup.remaining(), 128);
                        dup.get(s.pushBase, 0, len);
                        pushLen = len;
                    }
                    // type 0; buffer/offset/length filled at draw time
                    s.types[i] = 0;
                }
                case UNIFORM_BUFFER -> {
                    s.types[i] = 0;
                    if ("iris_FrameUniforms".equals(slot.name())) {
                        GpuBufferSlice slice = backend.frameUniformSlice();
                        if (slice == null || slice.length() == 0L) {
                            slice = backend.zeroUboSlice();
                        }
                        bindBuffer(s, i, slice);
                    } else if ("iris_Uniforms".equals(slot.name())) {
                        ByteBuffer data = uniforms.data();
                        GpuBufferSlice slice = backend.uploadUniform(data, 256);
                        bindBuffer(s, i, slice);
                    } else {
                        Map<String, List<GpuBufferSlice>> ubos = uniforms.uniformBuffers();
                        List<GpuBufferSlice> slices = ubos == null ? null : ubos.get(slot.name());
                        GpuBufferSlice slice = (slices != null && !slices.isEmpty())
                            ? slices.get(0) : backend.zeroUboSlice();
                        bindBuffer(s, i, slice);
                    }
                }
                case SAMPLER -> {
                    ProgramSamplers.SamplerBinding binding = resources.getSamplers().get(slot.name());
                    if (binding == null && resources.getSamplers().isEmpty()) {
                        // fallback scan for compatibility (names should match exactly)
                        binding = resources.getSamplers().get(slot.name());
                    }
                    if (binding == null) {
                        throw new IllegalStateException("Iris DX12: missing sampler binding '"
                            + slot.name() + "'");
                    }
                    if (slot.texelBuffer()) {
                        if (binding.texelBuffer() == null) {
                            throw new IllegalStateException("Iris DX12: missing texel buffer view '"
                                + slot.name() + "'");
                        }
                        long id = binding.texelBuffer().getAsLong();
                        Dx12RenderBackend.TexelSlice texel = backend.resolveTexel(id);
                        if (texel == null) {
                            throw new IllegalStateException(
                                "Iris DX12: unknown texel buffer view id " + id
                                    + " for '" + slot.name() + "'");
                        }
                        s.types[i] = 2;
                        bindBuffer(s, i, texel.slice());
                        s.texelFormats[i] = texel.format().ordinal();
                    } else {
                        if (binding.texture() == null) {
                            throw new IllegalStateException("Iris DX12: sampler '" + slot.name()
                                + "' has no texture binding");
                        }
                        SamplerHolder.TextureBinding.Resolved resolved =
                            binding.texture().resolve(binding.reference().type());
                        long viewHandle;
                        if (resolved.image() != null) {
                            IrisImage image = resolved.image();
                            viewHandle = image.getView();
                        } else {
                            GpuTextureView view = resolved.texture();
                            if (view == null) {
                                throw new IllegalStateException("Iris DX12: sampler '" + slot.name()
                                    + "' resolved to null view");
                            }
                            viewHandle = ((Dx12GpuTextureView) view).handle();
                        }
                        long samplerHandle;
                        if (resolved.nativeSampler() != null) {
                            if (!(resolved.nativeSampler() instanceof Dx12GpuSampler nativeSampler)) {
                                throw new IllegalStateException(
                                    "Iris DX12: unsupported native sampler type");
                            }
                            samplerHandle = nativeSampler.handle();
                        } else {
                            GlSampler.Description desc = resolved.sampler();
                            samplerHandle = backend.irisSampler(desc);
                        }
                        s.types[i] = 8;
                        s.views[i] = viewHandle;
                        s.samplers[i] = samplerHandle;
                    }
                }
                case IMAGE -> {
                    ProgramSamplers.ImageBinding image = resources.getImages().get(slot.name());
                    if (image == null) {
                        throw new IllegalStateException("Iris DX12: missing image binding '"
                            + slot.name() + "'");
                    }
                    long viewHandle;
                    if (image.renderTarget() != null) {
                        ProgramSamplers.RenderTargetImage rt = image.renderTarget().get();
                        GpuTextureView view = rt.target().getTextureView(rt.alt(), false);
                        viewHandle = ((Dx12GpuTextureView) view).handle();
                    } else if (image.image() != null) {
                        viewHandle = image.image().get().getView();
                    } else {
                        GpuTextureView view = image.texture().get();
                        if (view == null) {
                            throw new IllegalStateException("Iris DX12: image '" + slot.name()
                                + "' resolved to null view");
                        }
                        viewHandle = ((Dx12GpuTextureView) view).handle();
                    }
                    s.types[i] = 11;
                    s.views[i] = viewHandle;
                }
                case STORAGE_BUFFER -> {
                    if (packBuffers == null) {
                        packBuffers = resources.getPackSamplers()
                            .getBufferBindings(resources.getLayout());
                    }
                    List<GpuBufferSlice> slices = packBuffers.get(slot.name());
                    if (slices == null || slices.isEmpty()) {
                        throw new IllegalStateException("Iris DX12: missing storage buffer binding '"
                            + slot.name() + "'");
                    }
                    GpuBufferSlice slice = slices.get(0);
                    s.types[i] = slot.nativeType();
                    bindBuffer(s, i, slice);
                }
            }
        }
        // force final types for push slot (0) after switch; array index 0 is always push
        s.types[0] = 0;
        s.buffers[0] = 0;
        s.offsets[0] = 0;
        s.lengths[0] = 128;
        return s;
    }

    private static void bindBuffer(Snapshot s, int index, GpuBufferSlice slice) {
        GpuBuffer buffer = slice.buffer();
        if (!(buffer instanceof Dx12GpuBuffer dx12)) {
            throw new IllegalStateException("Iris DX12: non-DX12 buffer bound: "
                + buffer.getClass().getName());
        }
        s.buffers[index] = dx12.handle();
        s.offsets[index] = slice.offset();
        s.lengths[index] = slice.length();
    }

    /** Fill the b0 constant buffer with base push constants + optional overlay at offset 32. */
    static void preparePush(Dx12RenderBackend backend, Snapshot snapshot, byte[] overlay,
        int overlayLength) {
        byte[] combined = new byte[128];
        System.arraycopy(snapshot.pushBase, 0, combined, 0, 128);
        if (overlay != null && overlayLength > 0) {
            int len = Math.min(overlayLength, 96);
            System.arraycopy(overlay, 0, combined, 32, len);
        }
        GpuBufferSlice slice = backend.uploadUniformBytes(combined, 128);
        GpuBuffer buffer = slice.buffer();
        if (!(buffer instanceof Dx12GpuBuffer dx12)) {
            throw new IllegalStateException("Iris DX12: upload buffer is not DX12");
        }
        snapshot.buffers[0] = dx12.handle();
        snapshot.offsets[0] = slice.offset();
        snapshot.lengths[0] = 128;
        snapshot.types[0] = 0;
    }
}
