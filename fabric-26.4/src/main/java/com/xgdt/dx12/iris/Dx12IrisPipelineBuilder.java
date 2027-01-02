package com.xgdt.dx12.iris;

import com.mojang.blaze3d.pipeline.RenderPipeline;
import com.mojang.blaze3d.vertex.VertexFormat;
import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.pipeline.DepthStencilState;
import com.xgdt.dx12.dx12.Dx12Native;
import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import net.irisshaders.iris.backend.FramebufferDescription;
import net.irisshaders.iris.backend.PipelineState;
import net.irisshaders.iris.gl.blending.BlendMode;
import net.irisshaders.iris.pipeline.transform.WorldShaderTransformer;

/** Builds native graphics/compute pipeline descriptors for Iris shaders. */
final class Dx12IrisPipelineBuilder {
    private Dx12IrisPipelineBuilder() {
    }

    static long createGraphics(String name, PipelineState state, BitSet written,
        Dx12IrisShaderCompiler.Plan plan, String vertexHlsl, String geometryHlsl,
        String fragmentHlsl) {
        byte[] vs = vertexHlsl.getBytes(StandardCharsets.UTF_8);
        byte[] fs = fragmentHlsl.getBytes(StandardCharsets.UTF_8);
        FramebufferDescription fb = state.framebuffer();
        int colorCount = fb.colorAttachmentCount();
        GpuFormat[] colorFormats = fb.colorFormats();
        List<BlendMode> blends = state.blendModes();
        DepthStencilState depth = state.depthState();

        List<PipelineState.Attribute> attrs = new ArrayList<>(state.vertexAttributes());
        attrs.sort(Comparator.comparingInt(PipelineState.Attribute::location));

        // Per-slot vertex strides (explicit override section for native).
        Map<Integer, Integer> strides = new LinkedHashMap<>();
        List<VertexFormat> vertexFormats = state.vertexFormats();
        if (state.vanillaPipeline() != null) {
            for (int i = 0; i < vertexFormats.size(); i++) {
                VertexFormat vf = vertexFormats.get(i);
                strides.put(i, vf == null ? 0 : vf.getVertexSize());
            }
            if (state.zeroVertexBuffer() != null) {
                int fallback = WorldShaderTransformer.fallbackVertexBinding(vertexFormats);
                strides.put(fallback, 0);
            }
        } else if (!attrs.isEmpty()) {
            strides.put(0, Math.max(0, state.vertexStride()));
        }

        W w = new W();
        w.i32(vs.length);
        w.bytes(vs);
        w.i32(fs.length);
        w.bytes(fs);

        w.i32(colorCount);
        for (int i = 0; i < colorCount; i++) {
            GpuFormat fmt = colorFormats[i];
            fmt = fmt == null ? GpuFormat.RGBA8_UNORM : Dx12Formats.renderTargetFormat(fmt);
            boolean isWritten = written == null || written.get(i);
            int writeMask = PipelineState.colorMask(state.vanillaPipeline(), isWritten);
            BlendMode blend = (writeMask != 0 && !Dx12Formats.isInteger(fmt) && blends != null
                && i < blends.size()) ? blends.get(i) : null;
            w.i32(fmt.ordinal());
            w.u8(writeMask & 0xF);
            w.u8(blend != null ? 1 : 0);
            if (blend != null) {
                w.u8(Dx12Formats.glBlendToMcOrdinal(blend.srcRgb()));
                w.u8(Dx12Formats.glBlendToMcOrdinal(blend.dstRgb()));
                w.u8(0); // ADD
                w.u8(Dx12Formats.glBlendToMcOrdinal(blend.srcAlpha()));
                w.u8(Dx12Formats.glBlendToMcOrdinal(blend.dstAlpha()));
                w.u8(0); // ADD
            } else {
                w.u8(0);
                w.u8(0);
                w.u8(0);
                w.u8(0);
                w.u8(0);
                w.u8(0);
            }
        }

        boolean hasDepth = depth != null;
        w.u8(hasDepth ? 1 : 0);
        if (hasDepth) {
            GpuFormat dfmt = state.depthFormat() != null ? state.depthFormat()
                : GpuFormat.D32_FLOAT;
            w.i32(dfmt.ordinal());
            w.u8(depth.writeDepth() ? 1 : 0);
            w.u8(depth.depthTest().ordinal());
        }

        RenderPipeline vanilla = state.vanillaPipeline();
        int topology = vanilla != null ? vanilla.getPrimitiveTopology().ordinal() : 4; // TRIANGLES
        boolean cull = PipelineState.cull(vanilla, state.shadowPass());
        boolean flipWinding = !Dx12IrisShaderCompiler.isMainTargetProgram(name);
        int polygon = vanilla != null ? vanilla.getPolygonMode().ordinal() : 0;
        w.i32(topology);
        // bit 0 = cull, bit 1 = flipped clip-space Y (reverse front face winding)
        w.u8((cull ? 1 : 0) | (flipWinding ? 2 : 0));
        w.i32(polygon);

        w.i32(attrs.size());
        List<String> semantics = new ArrayList<>(attrs.size());
        for (PipelineState.Attribute attr : attrs) {
            int binding = attr.binding();
            int stride = 0;
            int stepRate = 0;
            if (vanilla != null) {
                if (binding >= 0 && binding < vertexFormats.size()) {
                    VertexFormat vf = vertexFormats.get(binding);
                    if (vf != null) {
                        stride = vf.getVertexSize();
                        stepRate = vf.getStepRate();
                    }
                }
            } else {
                stride = Math.max(0, state.vertexStride());
            }
            int loc = attr.location();
            String semantic = loc == 0 ? "POSITION" : ("TEXCOORD" + (loc - 1));
            semantics.add(semantic);
            w.i32(loc);
            w.i32(binding);
            w.i32(attr.format().ordinal());
            w.i32(attr.offset());
            w.i32(stride);
            w.i32(stepRate);
        }

        w.i32(semantics.size());
        for (String semantic : semantics) {
            byte[] bytes = semantic.getBytes(StandardCharsets.UTF_8);
            w.i32(bytes.length);
            w.bytes(bytes);
        }

        List<Dx12IrisShaderCompiler.Slot> slots = plan.slots();
        w.i32(slots.size());
        for (Dx12IrisShaderCompiler.Slot slot : slots) {
            w.u8(slot.nativeType() & 0xFF);
            w.u8(slot.reg() & 0xFF);
        }

        // Optional Iris extension block.
        w.i32(0x49524958); // magic
        w.f32(depth != null ? depth.depthBiasConstant() : 0.0f);
        w.f32(depth != null ? depth.depthBiasScaleFactor() : 0.0f);
        w.i32(strides.size());
        for (Map.Entry<Integer, Integer> e : strides.entrySet()) {
            w.i32(e.getKey());
            w.i32(e.getValue());
        }
        // Iris extension flags: bit 0 = Iris HLSL (DXC SM6.0 path).
        w.i32(1);
        byte[] gs = geometryHlsl == null ? new byte[0]
            : geometryHlsl.getBytes(StandardCharsets.UTF_8);
        w.i32(gs.length);
        w.bytes(gs);

        long handle = Dx12Native.dx12CreateGraphicsPipeline(w.direct());
        if (handle == 0L) {
            String detail = Dx12Native.dx12GetLastGraphicsPipelineError();
            throw new IllegalStateException("dx12CreateGraphicsPipeline failed for Iris shader "
                + name + (detail != null && !detail.isEmpty() ? ": " + detail : ""));
        }
        return handle;
    }

    static long createCompute(String name, Dx12IrisShaderCompiler.Plan plan, String csHlsl) {
        byte[] cs = csHlsl.getBytes(StandardCharsets.UTF_8);
        W w = new W();
        w.i32(cs.length);
        w.bytes(cs);
        List<Dx12IrisShaderCompiler.Slot> slots = plan.slots();
        w.i32(slots.size());
        for (Dx12IrisShaderCompiler.Slot slot : slots) {
            w.u8(slot.nativeType() & 0xFF);
            w.u8(slot.reg() & 0xFF);
        }
        long handle = Dx12Native.dx12CreateComputePipelineEx(w.direct());
        if (handle == 0L) {
            String detail = Dx12Native.dx12GetLastComputePipelineError();
            throw new IllegalStateException("dx12CreateComputePipelineEx failed for Iris shader "
                + name + (detail != null && !detail.isEmpty() ? ": " + detail : ""));
        }
        return handle;
    }

    private static final class W {
        private final ByteArrayOutputStream out = new ByteArrayOutputStream(256);

        void u8(int v) {
            out.write(v & 0xFF);
        }

        void i32(int v) {
            out.write(v & 0xFF);
            out.write((v >>> 8) & 0xFF);
            out.write((v >>> 16) & 0xFF);
            out.write((v >>> 24) & 0xFF);
        }

        void f32(float v) {
            i32(Float.floatToRawIntBits(v));
        }

        void bytes(byte[] b) {
            out.write(b, 0, b.length);
        }

        ByteBuffer direct() {
            byte[] b = out.toByteArray();
            ByteBuffer buf = ByteBuffer.allocateDirect(b.length).order(ByteOrder.LITTLE_ENDIAN);
            buf.put(b);
            buf.flip();
            return buf;
        }
    }
}
