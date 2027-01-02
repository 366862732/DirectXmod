package com.xgdt.dx12.iris;

import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import com.mojang.renderpearl.api.commands.GpuQueryPool;
import com.mojang.renderpearl.api.commands.RenderPass.RenderArea;
import com.mojang.renderpearl.api.commands.RenderPassDescriptor;
import com.mojang.renderpearl.api.pipeline.IndexType;
import com.mojang.renderpearl.api.textures.GpuTexture;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import com.mojang.renderpearl.backend.api.BackendRenderPipeline;
import com.mojang.renderpearl.backend.api.RenderPassBackend;
import com.xgdt.dx12.dx12.Dx12CommandEncoderBackend;
import com.xgdt.dx12.dx12.Dx12GpuBuffer;
import com.xgdt.dx12.dx12.Dx12GpuQueryPool;
import com.xgdt.dx12.dx12.Dx12GpuTexture;
import com.xgdt.dx12.dx12.Dx12GpuTextureView;
import com.xgdt.dx12.dx12.Dx12Native;
import com.xgdt.dx12.dx12.Dx12RenderPassBackend;
import java.nio.ByteBuffer;
import java.nio.IntBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import net.irisshaders.iris.backend.GraphicsPipeline;
import net.irisshaders.iris.backend.IrisRenderPass;
import net.irisshaders.iris.backend.WorldPassCommands;
import org.lwjgl.PointerBuffer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * DX12 implementation of both renderpearl's RenderPassBackend and Iris's
 * WorldPassCommands/IrisRenderPass. Native draw calls go directly to the
 * shared command context; render-pass boundaries are tracked by the native
 * layer (dx12BeginRenderPass/dx12EndRenderPass).
 */
public final class Dx12WorldCommands implements WorldPassCommands {
    private static final Logger LOGGER = LoggerFactory.getLogger("gl4dx12/iris");
    private static final boolean DEBUG_IRIS = "1".equals(System.getenv("DX12_LOG_IRIS"));
    private static final Map<String, AtomicInteger> PASS_LOGGED = new ConcurrentHashMap<>();
    private static final Map<String, AtomicInteger> BIND_LOGGED = new ConcurrentHashMap<>();
    private static final Map<String, AtomicInteger> DRAW_LOGGED = new ConcurrentHashMap<>();
    private static final Map<String, long[]> LAST_PASS_HANDLES = new ConcurrentHashMap<>();
    private static final AtomicInteger DEBUG_DUMPS = new AtomicInteger();

    private static void logLimited(Map<String, AtomicInteger> map, String key, String message) {
        AtomicInteger count = map.computeIfAbsent(key, k -> new AtomicInteger());
        int n = count.incrementAndGet();
        if (n <= 3) {
            System.err.println("[iris-dx12] " + message);
        }
    }

    private static final int USAGE_VERTEX = 0x20;
    private static final int USAGE_INDEX = 0x40;

    private final Dx12RenderBackend backend;
    private final Dx12CommandEncoderBackend encoder;
    private final long ctx;
    private final boolean owned;
    private boolean ended;
    private boolean closed;
    private boolean skipDraw;

    private RenderArea area;
    private int outputWidth = 1;
    private int outputHeight = 1;
    private boolean hasDepth;

    private final GpuBufferSlice[] vertexBuffers = new GpuBufferSlice[16];
    private GpuBuffer indexBuffer;
    private IndexType indexType = IndexType.INT;

    private Dx12GraphicsPipeline currentPipeline;
    private Dx12IrisBindings.Snapshot bound;
    private final byte[] pushOverlay = new byte[96];
    private int pushOverlayLength;
    private int debugGroups;

    public Dx12WorldCommands(Dx12RenderBackend backend, Dx12CommandEncoderBackend encoder,
        boolean owned) {
        this.backend = backend;
        this.encoder = encoder;
        this.ctx = encoder.nativeHandle();
        this.owned = owned;
        this.ended = !owned ? false : true; // owned passes become active in beginNative
    }

    // -----------------------------------------------------------------------
    // Render pass lifecycle / attachments
    // -----------------------------------------------------------------------

    void beginDescriptor(RenderPassDescriptor descriptor) {
        List<GpuTextureView> colors = new ArrayList<>();
        GpuTextureView depth = null;
        byte[] clearFlags = new byte[descriptor.attachments().size()];
        float[] clearColors = new float[descriptor.attachments().size() * 4];
        int colorCount = 0;
        byte depthClearFlag = 0;
        double depthClearValue = 0.0;
        for (RenderPassDescriptor.Attachment attachment : descriptor.attachments()) {
            if (attachment == null || attachment.textureView() == null) {
                continue;
            }
            GpuTextureView view = attachment.textureView();
            if (view.texture().getFormat().hasDepthAspect()) {
                if (depth == null) {
                    depth = view;
                    if (attachment.clearValue() != null) {
                        depthClearFlag = 1;
                        depthClearValue = attachment.clearValue().depth();
                    }
                }
            } else {
                // keep attachment slot ordering for colors
                int idx = colors.size();
                colors.add(view);
                if (attachment.clearValue() != null) {
                    clearFlags[idx] = 1;
                    var c = attachment.clearValue().color();
                    clearColors[idx * 4] = c.x();
                    clearColors[idx * 4 + 1] = c.y();
                    clearColors[idx * 4 + 2] = c.z();
                    clearColors[idx * 4 + 3] = c.w();
                }
                colorCount++;
            }
        }
        if (clearFlags.length != colorCount) {
            clearFlags = java.util.Arrays.copyOf(clearFlags, colorCount);
            clearColors = java.util.Arrays.copyOf(clearColors, colorCount * 4);
        }
        RenderArea requested = descriptor.renderArea();
        RenderArea a = requested != null ? requested : deriveArea(colors, depth);
        if (DEBUG_IRIS) {
            String label = null;
            try {
                label = descriptor.label() == null ? null : descriptor.label().get();
            } catch (Throwable ignored) {
            }
            StringBuilder sb = new StringBuilder();
            sb.append("pass '").append(label).append("' colors=").append(colors.size());
            for (GpuTextureView v : colors) {
                long h = (v != null && v.texture() instanceof Dx12GpuTexture t) ? t.handle() : 0L;
                sb.append('[').append(v == null ? "null"
                    : v.texture().getFormat() + "@" + v.getWidth(0) + "x" + v.getHeight(0)
                        + "#" + Long.toHexString(h))
                    .append(clearFlags[colors.indexOf(v)] != 0 ? "*" : "").append(']');
            }
            sb.append(" depth=").append(depth == null ? "no"
                : depth.texture().getFormat() + "@" + depth.getWidth(0) + "x" + depth.getHeight(0)
                    + (depthClearFlag != 0 ? "*" : ""));
            sb.append(" area=").append(a.x()).append(',').append(a.y()).append(' ')
                .append(a.width()).append('x').append(a.height());
            logLimited(PASS_LOGGED, String.valueOf(label), sb.toString());
            long[] handles = new long[colors.size()];
            for (int i = 0; i < colors.size(); i++) {
                GpuTextureView v = colors.get(i);
                handles[i] = (v != null && v.texture() instanceof Dx12GpuTexture t) ? t.handle() : 0L;
            }
            if ("Sky".equals(String.valueOf(label)) && DEBUG_DUMPS.incrementAndGet() == 4) {
                readDebugTarget("composite4_7", LAST_PASS_HANDLES.get("composite4"), 1);
                readDebugTarget("composite11_7", LAST_PASS_HANDLES.get("composite11"), 0);
                readDebugTarget("composite12_7", LAST_PASS_HANDLES.get("composite12"), 0);
                readDebugTarget("final_out", LAST_PASS_HANDLES.get("final"), 0);
                long[] skyPrev = LAST_PASS_HANDLES.get("Sky");
                if (skyPrev != null) {
                    readDebugTarget("sky0", skyPrev, 0);
                    readDebugTarget("sky1", skyPrev, 1);
                    readDebugTarget("sky2", skyPrev, 2);
                    readDebugTarget("sky3", skyPrev, 3);
                    readDebugTarget("sky4", skyPrev, 4);
                    readDebugTarget("sky5", skyPrev, 5);
                    readDebugTarget("sky6", skyPrev, 6);
                    readDebugTarget("sky7", skyPrev, 7);
                }
            }
            LAST_PASS_HANDLES.put(String.valueOf(label), handles);
        }
        beginNative(colors, depth, a, clearFlags, clearColors, depthClearFlag, depthClearValue);
    }

    private static RenderArea deriveArea(List<GpuTextureView> colors, GpuTextureView depth) {
        GpuTextureView v = !colors.isEmpty() ? colors.get(0) : depth;
        if (v == null) {
            return new RenderArea(0, 0, 1, 1);
        }
        return new RenderArea(0, 0, v.getWidth(0), v.getHeight(0));
    }

    private static void readDebugTarget(String tag, long[] handles, int index) {
        if (handles == null || index >= handles.length || handles[index] == 0L) {
            System.err.println("[iris-dx12] read " + tag + ": no handle");
            return;
        }
        int[] px = Dx12Native.dx12ReadbackTexturePixels(handles[index]);
        String summary = "null";
        if (px != null && px.length >= 36) {
            int c = (1 * 3 + 1) * 4;
            summary = "center=(" + px[c] + "," + px[c + 1] + "," + px[c + 2] + ","
                + px[c + 3] + ") tl=(" + px[0] + "," + px[1] + "," + px[2] + ") br=("
                + px[32] + "," + px[33] + "," + px[34] + ")";
        }
        System.err.println("[iris-dx12] read " + tag + " handle=0x"
            + Long.toHexString(handles[index]) + " " + summary);
    }

    private void beginNative(List<GpuTextureView> colors, GpuTextureView depth, RenderArea a,
        byte[] clearFlags, float[] clearColors, byte depthClearFlag, double depthClearValue) {
        this.encoder.dx12EnsureOpen();
        int n = colors.size();
        long[] colorTextures = new long[n];
        int[] colorMips = new int[n];
        for (int i = 0; i < n; i++) {
            GpuTextureView view = colors.get(i);
            if (view == null) {
                continue;
            }
            colorTextures[i] = ((Dx12GpuTexture) view.texture()).handle();
            colorMips[i] = view instanceof Dx12GpuTextureView dx ? dx.baseMip() : 0;
        }
        long depthTexture = 0L;
        int depthMip = 0;
        if (depth != null) {
            depthTexture = ((Dx12GpuTexture) depth.texture()).handle();
            depthMip = depth instanceof Dx12GpuTextureView dx ? dx.baseMip() : 0;
        }
        int x = a.x();
        int y = a.y();
        int w = Math.max(1, a.width());
        int h = Math.max(1, a.height());
        Dx12Native.dx12BeginRenderPass(this.ctx, colorTextures, colorMips, clearFlags,
            clearColors, depthTexture, depthMip, depthClearFlag, depthClearValue, x, y, w, h);
        this.area = new RenderArea(x, y, w, h);
        this.outputWidth = w;
        this.outputHeight = h;
        this.hasDepth = depth != null;
        this.ended = false;
    }

    void setAdapterTarget(RenderPassBackend pass, RenderArea a) {
        if (pass instanceof Dx12RenderPassBackend nativePass) {
            this.hasDepth = nativePass.hasDepth();
            this.outputWidth = Math.max(1, nativePass.outputWidth());
            this.outputHeight = Math.max(1, nativePass.outputHeight());
        } else if (a != null) {
            this.outputWidth = Math.max(1, a.width());
            this.outputHeight = Math.max(1, a.height());
        }
        this.area = a != null ? a : new RenderArea(0, 0, this.outputWidth, this.outputHeight);
    }

    @Override
    public void setAttachments(List<GpuTextureView> colors, GpuTextureView depth, RenderArea area) {
        if (!this.owned) {
            return;
        }
        if (!this.ended) {
            Dx12Native.dx12EndRenderPass(this.ctx);
        }
        RenderArea a = area != null ? area : deriveArea(colors, depth);
        beginNative(colors, depth, a, new byte[colors.size()], new float[colors.size() * 4],
            (byte) 0, 0.0);
    }

    @Override
    public void end() {
        if (!this.owned || this.ended) {
            return;
        }
        this.ended = true;
        Dx12Native.dx12EndRenderPass(this.ctx);
        this.backend.clearTexelSlices();
        this.currentPipeline = null;
        this.bound = null;
        this.skipDraw = true;
    }

    @Override
    public long getTexelBufferView(GpuBufferSlice slice, GpuFormat format) {
        return this.backend.registerTexelSlice(slice, format);
    }

    @Override
    public void close() {
        if (this.closed) {
            return;
        }
        this.closed = true;
        this.end();
    }

    @Override
    public void nextSubpass() {
    }

    // -----------------------------------------------------------------------
    // Pipeline / descriptors
    // -----------------------------------------------------------------------

    @Override
    public void bindPipeline(GraphicsPipeline pipeline) {
        this.pushOverlayLength = 0;
        if (!(pipeline instanceof Dx12GraphicsPipeline p)) {
            LOGGER.error("Iris DX12: unsupported GraphicsPipeline {}",
                pipeline == null ? "null" : pipeline.getClass().getName());
            this.currentPipeline = null;
            this.bound = null;
            this.skipDraw = true;
            return;
        }
        this.currentPipeline = p;
        if (DEBUG_IRIS) {
            logLimited(BIND_LOGGED, p.name(), "bind '" + p.name() + "' valid=" + p.isValid()
                + " pending=" + p.isPending() + " zero=" + p.isResolvedZero()
                + " closed=" + p.isClosedForDebug());
        }
        if (!p.isValid()) {
            this.bound = null;
            this.skipDraw = true;
            return;
        }
        try {
            this.bound = p.shader().snapshot(p);
            this.skipDraw = false;
        } catch (Throwable t) {
            LOGGER.error("Iris DX12: failed to bind pipeline {}", p.name(), t);
            this.bound = null;
            this.skipDraw = true;
        }
    }

    @Override
    public void setPipeline(BackendRenderPipeline pipeline) {
        // WorldRenderPass intercepts setPipeline and calls ExtendedShader.apply,
        // which invokes bindPipeline above.
    }

    @Override
    public void setUniform(int index, Object value) {
        // Uniform values are resolved from Iris DrawUniforms/ProgramSamplers
        // during bindPipeline; FrontendRenderPass.setUniform feeds WorldRenderPass.
    }

    @Override
    public void pushConstants(ByteBuffer data) {
        if (data == null) {
            return;
        }
        ByteBuffer dup = data.duplicate();
        int len = Math.min(dup.remaining(), this.pushOverlay.length);
        if (len > 0) {
            dup.get(this.pushOverlay, 0, len);
        }
        this.pushOverlayLength = len;
    }

    @Override
    public void setViewport(int x, int y, int width, int height) {
        Dx12Native.dx12SetViewport(this.ctx, x, y, Math.max(1, width), Math.max(1, height));
    }

    @Override
    public void enableScissor(int x, int y, int width, int height) {
        // Iris targets are stored OpenGL bottom-up (row 0 = bottom), so GL
        // scissor coordinates map directly onto the D3D scissor rectangle.
        if (!Dx12Native.dx12SetScissor(this.ctx, x, y, width, height)) {
            LOGGER.error("Iris DX12: dx12SetScissor failed ({}, {}, {}, {})", x, y,
                width, height);
        }
    }

    @Override
    public void disableScissor() {
        RenderArea a = this.area;
        if (a != null) {
            enableScissor(a.x(), a.y(), a.width(), a.height());
        } else {
            enableScissor(0, 0, this.outputWidth, this.outputHeight);
        }
    }

    @Override
    public void setVertexBuffer(int slot, GpuBufferSlice vertexBuffer) {
        if (slot < 0 || slot >= this.vertexBuffers.length) {
            return;
        }
        this.vertexBuffers[slot] = vertexBuffer;
    }

    @Override
    public void setIndexBuffer(GpuBuffer buffer, IndexType type) {
        this.indexBuffer = buffer;
        this.indexType = type;
    }

    @Override
    public void pushDebugGroup(Supplier<String> label) {
        this.debugGroups++;
    }

    @Override
    public void popDebugGroup() {
        if (this.debugGroups > 0) {
            this.debugGroups--;
        }
    }

    @Override
    public void writeTimestamp(GpuQueryPool pool, int index) {
        Dx12Native.dx12WriteTimestamp(this.ctx, ((Dx12GpuQueryPool) pool).nativeHandle(), index);
    }

    private boolean prepareDraw() {
        if (this.skipDraw || this.bound == null || this.currentPipeline == null) {
            return false;
        }
        this.encoder.dx12EnsureOpen();
        Dx12GraphicsPipeline p = this.currentPipeline;
        boolean useDepth = this.hasDepth && p.hasDepth();
        if (!Dx12Native.dx12SetPipeline(this.ctx, p.handle(), useDepth)) {
            LOGGER.error("Iris DX12: dx12SetPipeline failed for {}", p.name());
            return false;
        }
        Dx12IrisBindings.preparePush(this.backend, this.bound,
            this.pushOverlayLength > 0 ? this.pushOverlay : null, this.pushOverlayLength);
        if (!Dx12Native.dx12PushDescriptorsEx(this.ctx, this.bound.types,
            this.bound.buffers, this.bound.offsets, this.bound.lengths,
            this.bound.texelFormats, this.bound.views, this.bound.samplers)) {
            LOGGER.error("Iris DX12: dx12PushDescriptorsEx failed for {}", p.name());
            return false;
        }
        for (int slot = 0; slot < this.vertexBuffers.length; slot++) {
            GpuBufferSlice slice = this.vertexBuffers[slot];
            if (slice == null || slice.buffer() == null || slice.buffer().isClosed()) {
                continue;
            }
            Dx12GpuBuffer buffer = (Dx12GpuBuffer) slice.buffer();
            if (!Dx12Native.dx12SetVertexBuffer(this.ctx, slot, buffer.handle(), slice.offset(),
                0)) {
                LOGGER.error("Iris DX12: dx12SetVertexBuffer failed slot={} pipeline={}", slot,
                    p.name());
                return false;
            }
        }
        if (p.zeroBufferHandle() != 0L) {
            if (!Dx12Native.dx12SetVertexBuffer(this.ctx, p.zeroSlot(), p.zeroBufferHandle(), 0L,
                0)) {
                LOGGER.error("Iris DX12: dx12SetVertexBuffer failed for zero buffer slot={}",
                    p.zeroSlot());
                return false;
            }
        }
        if (this.indexBuffer != null && !this.indexBuffer.isClosed()) {
            Dx12GpuBuffer ib = (Dx12GpuBuffer) this.indexBuffer;
            if (!Dx12Native.dx12SetIndexBuffer(this.ctx, ib.handle(),
                this.indexType == IndexType.INT ? 1 : 0)) {
                LOGGER.error("Iris DX12: dx12SetIndexBuffer failed pipeline={}", p.name());
                return false;
            }
        }
        return true;
    }

    // -----------------------------------------------------------------------
    // Draw commands
    // -----------------------------------------------------------------------

    @Override
    public void draw(int count, int instances, int first, int firstInstance) {
        boolean ready = prepareDraw();
        if (DEBUG_IRIS) {
            String n = this.currentPipeline == null ? "?" : this.currentPipeline.name();
            logLimited(DRAW_LOGGED, n + "/draw", "draw '" + n + "' count=" + count
                + " ready=" + ready + " skip=" + this.skipDraw + " bound=" + (this.bound != null));
        }
        if (!ready) {
            return;
        }
        if (!Dx12Native.dx12Draw(this.ctx, count, instances, first, firstInstance)) {
            LOGGER.error("Iris DX12: dx12Draw failed");
        }
    }

    @Override
    public void drawIndexed(int count, int instances, int first, int offset,
        int firstInstance) {
        boolean ready = prepareDraw();
        if (DEBUG_IRIS) {
            String n = this.currentPipeline == null ? "?" : this.currentPipeline.name();
            logLimited(DRAW_LOGGED, n + "/drawIndexed", "drawIndexed '" + n + "' count="
                + count + " ready=" + ready + " skip=" + this.skipDraw
                + " bound=" + (this.bound != null));
        }
        if (!ready) {
            return;
        }
        if (!Dx12Native.dx12DrawIndexed(this.ctx, count, instances, first, offset,
            firstInstance)) {
            LOGGER.error("Iris DX12: dx12DrawIndexed failed");
        }
    }

    @Override
    public void drawIndirect(GpuBufferSlice commands, int count) {
        if (!prepareDraw()) {
            return;
        }
        Dx12GpuBuffer buf = (Dx12GpuBuffer) commands.buffer();
        if (!Dx12Native.dx12DrawIndirect(this.ctx, buf.handle(), commands.offset(), count)) {
            LOGGER.error("Iris DX12: dx12DrawIndirect failed");
        }
    }

    @Override
    public void drawIndexedIndirect(GpuBufferSlice commands, int count) {
        if (!prepareDraw()) {
            return;
        }
        Dx12GpuBuffer buf = (Dx12GpuBuffer) commands.buffer();
        if (!Dx12Native.dx12DrawIndexedIndirect(this.ctx, buf.handle(), commands.offset(),
            count)) {
            LOGGER.error("Iris DX12: dx12DrawIndexedIndirect failed");
        }
    }

    @Override
    public void multiDraw(IntBuffer drawParameters, int instanceCount, int firstInstance,
        int drawCount) {
        if (!prepareDraw()) {
            return;
        }
        int base = drawParameters.position();
        for (int i = 0; i < drawCount; i++) {
            int firstVertex = drawParameters.get(base + i * 2);
            int vertexCount = drawParameters.get(base + i * 2 + 1);
            if (!Dx12Native.dx12Draw(this.ctx, vertexCount, instanceCount, firstVertex,
                firstInstance)) {
                LOGGER.error("Iris DX12: dx12Draw (multi) failed");
                return;
            }
        }
    }

    @Override
    public void multiDraw(IntBuffer firstVertices, IntBuffer vertexCounts, int drawCount) {
        if (!prepareDraw()) {
            return;
        }
        int baseF = firstVertices.position();
        int baseC = vertexCounts.position();
        for (int i = 0; i < drawCount; i++) {
            if (!Dx12Native.dx12Draw(this.ctx, vertexCounts.get(baseC + i), 1,
                firstVertices.get(baseF + i), 0)) {
                LOGGER.error("Iris DX12: dx12Draw (multi separate) failed");
                return;
            }
        }
    }

    @Override
    public void multiDrawIndexed(IntBuffer drawParameters, int instanceCount,
        int firstInstance, int drawCount) {
        if (!prepareDraw()) {
            return;
        }
        int base = drawParameters.position();
        for (int i = 0; i < drawCount; i++) {
            int firstIndex = drawParameters.get(base + i * 3);
            int indexCount = drawParameters.get(base + i * 3 + 1);
            int baseVertex = drawParameters.get(base + i * 3 + 2);
            if (!Dx12Native.dx12DrawIndexed(this.ctx, indexCount, instanceCount, firstIndex,
                baseVertex, firstInstance)) {
                LOGGER.error("Iris DX12: dx12DrawIndexed (multi) failed");
                return;
            }
        }
    }

    @Override
    public void multiDrawIndexed(PointerBuffer firstIndexOffsets, IntBuffer indexCounts,
        IntBuffer vertexOffsets, int drawCount) {
        if (!prepareDraw()) {
            return;
        }
        int baseOff = firstIndexOffsets.position();
        int baseCnt = indexCounts.position();
        int baseV = vertexOffsets == null ? 0 : vertexOffsets.position();
        int indexSize = this.indexType == IndexType.INT ? 4 : 2;
        for (int i = 0; i < drawCount; i++) {
            int count = indexCounts.get(baseCnt + i);
            int first = (int) (firstIndexOffsets.get(baseOff + i) / indexSize);
            int baseVertex = vertexOffsets == null ? 0 : vertexOffsets.get(baseV + i);
            if (!Dx12Native.dx12DrawIndexed(this.ctx, count, 1, first, baseVertex, 0)) {
                LOGGER.error("Iris DX12: dx12DrawIndexed (multi separate) failed");
                return;
            }
        }
    }
}
