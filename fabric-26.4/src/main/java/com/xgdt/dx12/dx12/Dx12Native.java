package com.xgdt.dx12.dx12;

import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;

/**
 * JNI bridge for the dx12-mc C++ native library.
 *
 * The native symbols exported by dx12_mc.dll are named
 * {@code Java_com_dx12_dx12_Dx12Native_<method>}, so this class MUST be
 * {@code com.xgdt.dx12.dx12.Dx12Native} and method names MUST match exactly.
 *
 * The DLL is extracted from the mod JAR into {@code <user.dir>/dx12mod/}
 * so the launcher's working directory always holds a copy that matches the JAR.
 */
public final class Dx12Native {
    private static boolean loaded = false;

    /**
     * 高频诊断日志开关：设置环境变量 DX12_LOG_VERBOSE=1 开启，默认关闭。
     * 与 native 侧日志级别同款环境变量；Java 端每帧/每调用的诊断打印均以此门控，
     * 避免海量 System.err 同步 I/O 拖垮帧率（P29 帧数修复）。
     */
    public static final boolean LOG_VERBOSE = "1".equals(System.getenv("DX12_LOG_VERBOSE"));

    /**
     * 帧时间插桩开关（P3）：设置环境变量 DX12_PROF=1 开启，默认关闭。
     * 与 LOG_VERBOSE 分离——后者会附带大量诊断日志，会干扰计时。
     */
    public static final boolean PROF = LOG_VERBOSE || "1".equals(System.getenv("DX12_PROF"));

    static {
        loadNativeLibrary();
    }

    /** native 库是否加载成功（OpenGL 回退时为 false，调用 native 方法会抛 UnsatisfiedLinkError）。 */
    public static boolean isLoaded() {
        return loaded;
    }

    private static void loadNativeLibrary() {
        if (loaded) return;
        try {
            String libName = "dx12_mc.dll";
            Path dllDir = Path.of(System.getProperty("user.dir"), "dx12mod");
            Files.createDirectories(dllDir);
            Path dllPath = dllDir.resolve(libName);

            // DXC runtime DLLs sit next to dx12_mc.dll; extract them if bundled.
            extractResourceIfChanged("dxil.dll", dllDir.resolve("dxil.dll"));
            extractResourceIfChanged("dxcompiler.dll", dllDir.resolve("dxcompiler.dll"));
            // Keep NGX runtime versions matched to the SDK headers; the driver's
            // older nvngx_dlssg.dll rejects newer DLSS-G evaluation parameters.
            extractResourceIfChanged("nvngx_dlssg.dll", dllDir.resolve("nvngx_dlssg.dll"));
            extractResourceIfChanged("nvngx_dlss.dll", dllDir.resolve("nvngx_dlss.dll"));

            // 与 JAR 内资源做**内容比对**：只有本地文件与 JAR 内字节完全相同时才
            // 跳过提取，否则一律用 JAR 里的 DLL 覆盖本地。
            // 早期用「本地 mtime 更新 且 大小相同」判定，但 JAR 条目时间戳固定为
            // 1980 epoch、且不同内容的 DLL 可能大小恰好相同 —— 会导致新 DLL 被旧
            // 本地文件挡住（曾导致 native 改动一直不生效）。
            boolean useJarDll = true;
            if (Files.exists(dllPath)) {
                try (InputStream in = Dx12Native.class.getResourceAsStream("/" + libName)) {
                    if (in != null) {
                        byte[] jarBytes = in.readAllBytes();
                        byte[] localBytes = Files.readAllBytes(dllPath);
                        if (java.util.Arrays.equals(jarBytes, localBytes)) {
                            useJarDll = false;
                        }
                    }
                } catch (Exception ignored) {}
            }

            if (useJarDll) {
                try (InputStream in = Dx12Native.class.getResourceAsStream("/" + libName)) {
                    if (in != null) {
                        Files.copy(in, dllPath, StandardCopyOption.REPLACE_EXISTING);
                    } else {
                        System.err.println("[dx12] " + libName + " not found in JAR resources");
                        return;
                    }
                }
            }

            System.load(dllPath.toAbsolutePath().toString());
            loaded = true;
            System.out.println("[dx12] Native library loaded from: " + dllPath);
            System.out.println("[dx12] 高频调试日志"
                + (LOG_VERBOSE ? "已开启 (DX12_LOG_VERBOSE=1)" : "已关闭，如需开启请设置环境变量 DX12_LOG_VERBOSE=1"));
            System.out.println("[dx12] 诊断 GREEN 着色器注入已关闭，如需开启请设置环境变量 DX12_DIAG_GREEN=1");
            System.out.println("[dx12] 诊断 WHITE 着色器注入已关闭，如需开启请设置环境变量 DX12_DIAG_WHITE=1");
        } catch (Exception e) {
            System.err.println("[dx12] Failed to load native library: " + e.getMessage());
        }
    }

    private static void extractResourceIfChanged(String name, Path target) {
        try (InputStream in = Dx12Native.class.getResourceAsStream("/" + name)) {
            if (in == null) return;
            byte[] jarBytes = in.readAllBytes();
            if (Files.exists(target)) {
                try {
                    byte[] localBytes = Files.readAllBytes(target);
                    if (java.util.Arrays.equals(jarBytes, localBytes)) {
                        return;
                    }
                } catch (Exception ignored) {
                    // Fall through and overwrite.
                }
            }
            Files.write(target, jarBytes);
        } catch (Exception e) {
            System.err.println("[dx12] Failed to extract " + name + ": " + e.getMessage());
        }
    }

    /**
     * Probe D3D12 device creation + run the native resource self-test.
     *
     * @return adapter name + feature level + self-test result
     *         (e.g. "NVIDIA GeForce RTX 4090 (D3D_FEATURE_LEVEL 12_1); SELF-TEST OK (...)")
     */
    public static native String dx12CreateDevice();

    /**
     * Query DX12 Ultimate capabilities (feature level / DXR / mesh shader / VRS /
     * sampler feedback), e.g. "featureLevel=12_2;raytracing=1.1;device5=1;...".
     */
    public static native String dx12GetCapabilities();

    /**
     * Run the native DXR smoke test (single-triangle BLAS/TLAS, RTPSO,
     * DispatchRays 64x64, GPU readback). Returns a one-line result summary.
     */
    public static native String dx12RunDxrSmokeTest();

    // -----------------------------------------------------------------------
    // P68：世界几何光追（区块网格 → BLAS 缓存 + TLAS 重建 + DispatchRays）
    // -----------------------------------------------------------------------

    /**
     * 上传/更新一个区块 section 的网格几何到光追场景。
     *
     * @param key           section 唯一键（SectionPos.asLong()）
     * @param layer         ChunkSectionLayer.ordinal()（同一 section 各层是独立网格）
     * @param cx,cy,cz      section 原点（区块坐标，TLAS 实例平移 = 坐标 * 16）
     * @param vertexBuffer  CPU 侧 DirectByteBuffer（BLOCK 顶点，stride 40）
     * @param vertexStride  顶点步长（字节）
     * @param vertexCount   顶点数
     * @param indexBuffer   CPU 侧 DirectByteBuffer（R16/R32 索引）
     * @param indexCount    索引数
     * @param index32       索引是否为 4 字节
     */
    public static native boolean dx12RtUpdateSection(long key, int layer,
        int cx, int cy, int cz,
        ByteBuffer vertexBuffer, int vertexStride, int vertexCount,
        ByteBuffer indexBuffer, int indexCount, boolean index32);

    /** 移除一个 section（区块卸载/重建）。 */
    public static native boolean dx12RtRemoveSection(long key);

    /** 清空整个光追场景（换维度/退出世界）。 */
    public static native void dx12RtClearScene();

    /** 提交当前帧的 BLAS 分帧构建 + TLAS 重建（需在命令上下文录制期间调用）。 */
    public static native boolean dx12RtBuildScene(long ctx);

    /**
     * 录制一次 DispatchRays：以场景深度重建世界位置，输出可见性纹理。
     *
     * @param ctx           命令上下文句柄
     * @param depthView     深度纹理视图句柄（t0）
     * @param outTexture    输出纹理句柄（u0，需带 UAV 标志位）
     * @param uniformBuffer uniform 缓冲句柄（b0）
     * @param uniformOffset 本 pass 的 uniform 槽位字节偏移
     */
    public static native boolean dx12RtDispatch(long ctx, long depthView, long outTexture,
        long uniformBuffer, int uniformOffset, int width, int height);

    /** 返回 "sections=%d built=%d tris=%d tlas=%s" 统计串。 */
    public static native String dx12RtStats();

    /** Create a texture; returns a native handle (long = Dx12Object*). */
    public static native long dx12CreateTexture(int usage, int format, int width,
        int height, int depthOrLayers, int mipLevels);

    /** Create a buffer; returns a native handle (long = Dx12Object*). */
    public static native long dx12CreateBuffer(int usage, long size);

    /** Create a sampler; returns a native handle (long = Dx12Object*). */
    public static native long dx12CreateSampler(int addressU, int addressV, int minFilter,
        int magFilter, int maxAnisotropy, float maxLod);

    /** Create a texture view; returns a native handle (long = Dx12Object*). */
    public static native long dx12CreateTextureView(long textureHandle, int baseMipLevel, int mipLevels);

    /** Destroy a native resource created by one of the dx12Create* methods. */
    public static native void dx12DestroyResource(long handle);

    /**
     * Map a buffer region; returns a direct ByteBuffer over the mapped memory.
     * Must be paired with {@link #dx12UnmapBuffer}.
     */
    public static native ByteBuffer dx12MapBuffer(long bufferHandle, long offset, long length,
        boolean read, boolean write);

    /** Unmap a previously mapped buffer. */
    public static native void dx12UnmapBuffer(long bufferHandle);

    // -----------------------------------------------------------------------
    // P3: command layer
    // -----------------------------------------------------------------------

    /** Query the GPU timestamp frequency (ticks per second; 0 if unknown). */
    public static native long dx12GetTimestampFrequency();

    /** Create a command context (CommandContext*); returns the native handle. */
    public static native long dx12CreateCommandEncoder();

    /** Destroy a command context created by {@link #dx12CreateCommandEncoder}. */
    public static native void dx12DestroyCommandEncoder(long ctx);

    /** Begin recording on the current command list (resets its allocator). */
    public static native void dx12BeginCommandList(long ctx);

    /**
     * Begin recording with explicit GPU wait: blocks until the queue fence
     * reaches {@code waitForValue} before resetting the allocator.
     * Use this from the main thread when the async worker has already submitted
     * the previous frame (aligned with official Vulkan double-buffered submit).
     * Pass 0 to skip waiting (compatible with single-threaded / one-shot paths).
     */
    public static native void dx12BeginCommandListWithWait(long ctx, long waitForValue);

    /** Close the current command list. */
    public static native void dx12EndCommandList(long ctx);

    /**
     * Submit the recorded command list: ExecuteCommandLists + Signal(fence,
     * ++value). Non-blocking (GPU async); the fence value is recorded per-backbuffer
     * so acquireSurface can wait only when reusing a buffer still in use by GPU.
     * Returns the fence value of this submit.
     */
    public static native long dx12Submit(long ctx);

    /** Wait until the fence reaches {@code value}; returns true on completion. */
    public static native boolean dx12WaitForFence(long ctx, long value, long timeoutNs);

    /** Current fence value of the context (for createFence). */
    public static native long dx12GetFenceValue(long ctx);

    // -----------------------------------------------------------------------
    // P33 async：独立渲染线程（渲染工作从主线程剥离）
    // -----------------------------------------------------------------------

    /**
     * 启动独立渲染线程。workerCount 目前忽略（单线程渲染线程）。
     * 必须在 createCommandEncoder 之前调用。
     */
    public static native void dx12InitAsyncRenderer(int workerCount);

    /** 销毁独立渲染线程，释放所有事件句柄。 */
    public static native void dx12DestroyAsyncRenderer();

    /**
     * 非阻塞：请求渲染线程开始下一帧。
     * 返回 true = 成功排队（渲染线程会随后 acquireSurface + 等 GPU + 发 RECORDING_READY 信号）。
     * 返回 false = 上一帧尚未处理完（不应连续调用）。
     */
    public static native boolean dx12AsyncRenderBeginFrame(long ctx);

    /**
     * 非阻塞：查询渲染线程是否已到达 "recording ready" 阶段。
     * 返回 true 表示主线程可以立即开始 push 绘制命令。
     */
    public static native boolean dx12AsyncRenderIsRecordingReady(long ctx);

    /**
     * 阻塞：等待渲染线程到达 "recording ready" 阶段（或超时）。
     * 取代主线程的 sleep(1) 轮询——该轮询每帧引入 ~1ms 的调度器休眠开销，
     * 直接落在帧关键路径上。正常情况本等待为微秒级。
     */
    public static native boolean dx12AsyncRenderWaitRecordingReady(long ctx, long timeoutMs);

    /**
     * 阻塞：等到本帧提交完成（或超时）。
     * 渲染线程在 acquireSurface → 等 GPU → beginCommandList → 收到 COMMANDS_READY →
     * end + submit + present → 发 SUBMIT_DONE 信号后返回。
     */
    public static native boolean dx12AsyncRenderWaitComplete(long ctx, long timeoutMs);

    /**
     * 主线程通知渲染线程：所有命令已录制完毕（设置 gEvtCommandsReady 事件）。
     * 必须在 dx12AsyncRenderIsRecordingReady 返回 true 后调用。
     * @return true 表示成功发送信号，false 表示渲染线程尚未到达可接收状态。
     */
    public static native boolean dx12AsyncSendCommandsReady(long ctx);

    /** 主动清除 gAsyncRenderCtx（供 Java 侧 P41 超时降级时同步调用）。 */
    public static native void dx12ClearAsyncRenderCtx();

    // -----------------------------------------------------------------------
    // P33 async：并行 bundle 录制基础设施（worker pool + 分区描述符堆）
    //
    // 设计：主命令列表仍由现有渲染线程流水线录制（render pass 起止、clear、
    // copy、barrier、viewport/scissor 都在主列表上）；只有同一 pass + 同一 PSO
    // + 同一 scissor 下的密集 draw 段（如地形区块）才由 worker 并行录制成
    // D3D12 BUNDLE，再按原顺序在主列表上 ExecuteBundle 回放。
    //
    // 约束（D3D12 bundle 限制）：bundle 内禁止 Clear/Copy/ResourceBarrier/
    // OMSetRenderTargets/RSSetViewport/RSSetScissorRects/SetDescriptorHeaps，
    // 因此这些必须在主列表上提前完成（见 dx12AsyncPrepareCBVBuffers）。
    // -----------------------------------------------------------------------

    /** 当前帧的 drawHeap 段号（= fenceValue % 4），用于对齐 worker 描述符区域。 */
    public static native int dx12AsyncCurrentFrameSlot(long ctx);

    /** 当前帧的原始帧号（= ctx->fenceValue），用于 bundle allocator 的帧槽轮转。 */
    public static native long dx12AsyncCurrentFrameValue(long ctx);

    /**
     * 创建分区描述符分配器：把 drawHeap 按 (frameSlot, worker) 切成互不相交的
     * 区域，供 worker 并发写瞬时 CBV/SRV。同时把同步 ring 的可用容量收窄到
     * 每段起始的保留槽位数。失败返回 0。
     */
    public static native long dx12AsyncDescriptorCreate(int workerCount);

    /** 销毁分区描述符分配器，并恢复同步 ring 可用整段 drawHeap。 */
    public static native void dx12AsyncDescriptorDestroy(long alloc);

    /** (frameSlot, worker) 区域的绝对起始槽位；越界返回 -1。 */
    public static native int dx12AsyncDescriptorRegionBase(long alloc, int frameSlot, int worker);

    /** 在区域内原子分配 count 个连续槽位；区域耗尽返回 -1。 */
    public static native int dx12AsyncDescriptorAllocate(long alloc, int frameSlot, int worker, int count);

    /** 帧边界：清零该帧槽下所有 worker 的分配游标（须等该帧 GPU 工作完成）。 */
    public static native void dx12AsyncDescriptorResetFrame(long alloc, int frameSlot);

    /** 绝对槽位的 GPU 句柄（供 SetGraphicsRootDescriptorTable）。 */
    public static native long dx12AsyncDescriptorGpuHandle(long alloc, int slot);

    /** 把 buffer[offset, offset+size) 写为常量缓冲视图到 slot。 */
    public static native boolean dx12AsyncDescriptorWriteCBV(long alloc, int slot,
        long buffer, long offset, long size);

    /** 把已存在的纹理视图描述符复制到 slot。 */
    public static native boolean dx12AsyncDescriptorWriteSRV(long alloc, int slot, long view);

    /** 创建 bundle 录制器池（每 worker 一个 BUNDLE allocator + command list）。失败返回 0。 */
    public static native long dx12AsyncBundlePoolCreate(int workerCount);

    /** 销毁 bundle 录制器池。 */
    public static native void dx12AsyncBundlePoolDestroy(long pool);

    /**
     * 开始录制 worker 的 bundle。frameSlot 须为 fenceValue % 4；frameValue 为原始帧号，
     * 用于在同一帧内为每一批 drawMultipleIndexed 选一个独立的 allocator 槽位
     * （已 ExecuteBundle 的 bundle 在父列表执行完成前不能被 Reset）。同一帧内批次
     * 超出上限时返回 false，调用方退回串行录制。
     */
    public static native boolean dx12AsyncBundleBegin(long pool, int worker, int frameSlot, long frameValue);

    /** 结束录制，返回 bundle 命令列表句柄（失败返回 0）。 */
    public static native long dx12AsyncBundleEnd(long pool, int worker);

    /** 在 bundle 内绑定管线（含 root signature + primitive topology）。 */
    public static native boolean dx12AsyncBundleSetPipelineState(long pool, int worker,
        long pipeline, boolean hasDepth);

    /** 在 bundle 内绑定根描述符表 slot = gpuHandle。 */
    public static native boolean dx12AsyncBundleSetDescriptorTable(long pool, int worker,
        int slot, long gpuHandle);

    /** 在 bundle 内绑定顶点缓冲。 */
    public static native boolean dx12AsyncBundleSetVertexBuffer(long pool, int worker,
        int slot, long buffer, long offset, int stride);

    /** 在 bundle 内绑定索引缓冲（indexType：0=SHORT，1=INT）。 */
    public static native boolean dx12AsyncBundleSetIndexBuffer(long pool, int worker,
        long buffer, int indexType);

    /** 在 bundle 内录制 DrawIndexedInstanced。 */
    public static native boolean dx12AsyncBundleDrawIndexed(long pool, int worker,
        int indexCount, int instanceCount, int firstIndex, int baseVertex, int firstInstance);

    /** 在 bundle 内录制 DrawInstanced。 */
    public static native boolean dx12AsyncBundleDraw(long pool, int worker,
        int vertexCount, int instanceCount, int firstVertex, int firstInstance);

    /** 在 bundle 内录制 DrawIndexedIndirect（使用设备级 command signature）。 */
    public static native boolean dx12AsyncBundleDrawIndexedIndirect(long pool, int worker,
        long commands, long offset, int drawCount);

    /**
     * P57：把 worker 分区内每个 draw 的「写 bc 个描述符 → 取 GPU 句柄 → 根描述符表 →
     * 索引缓冲 → 顶点缓冲 → DrawIndexedInstanced(1)」合并为单次 JNI 调用。draw 索引
     * 以全局 {@code d = startDraw + i} 取数组（bBuf/bView 等按 {@code d*bc + j} 索引），
     * 描述符槽位为 {@code baseSlot + i*bc}。任何参数非法返回 false，调用方回退串行。
     */
    public static native boolean dx12AsyncBundleRecordPartition(
        long alloc, long pool, int worker,
        int baseSlot, int bc, int startDraw, int count,
        int[] bType,
        long[] bBuf, long[] bOff, long[] bLen, long[] bView,
        long[] idxBuf, int[] idxType, int[] idxCount, int[] firstIdx, int[] baseVert,
        int[] vbSlot, long[] vbBuf, long[] vbOff, int[] vbStride);

    /**
     * P59：当一批 draw 的绑定完全一致时，描述符块只写一份。描述符数组只读取前
     * {@code bc} 项（draw 0 的块），根描述符表也只设一次；随后对每个 draw 仅下发
     * 索引/顶点缓冲 + DrawIndexedInstanced(1)。相比 {@link #dx12AsyncBundleRecordPartition}
     * 每 draw 省掉 bc 次描述符写与一次根表写。
     */
    public static native boolean dx12AsyncBundleRecordPartitionShared(
        long alloc, long pool, int worker,
        int baseSlot, int bc, int startDraw, int count,
        int[] bType,
        long[] bBuf, long[] bOff, long[] bLen, long[] bView,
        long[] idxBuf, int[] idxType, int[] idxCount, int[] firstIdx, int[] baseVert,
        int[] vbSlot, long[] vbBuf, long[] vbOff, int[] vbStride);

    /** 在既有（主）命令列表上按顺序回放一个 bundle。 */
    public static native boolean dx12ExecuteBundle(long ctx, long bundle);

    /**
     * 在派发 bundle 之前，把这一批 draw 用到的 CBV 缓冲在主列表上过渡到
     * VERTEX_AND_CONSTANT_BUFFER（bundle 内禁止 ResourceBarrier）。
     * 顶点缓冲的目标状态与此相同，故一并传入本方法。
     */
    public static native boolean dx12AsyncPrepareCBVBuffers(long ctx, long[] buffers);

    /**
     * 在派发 bundle 之前，把这一批 draw 的索引缓冲在主列表上过渡到
     * INDEX_BUFFER（bundle 内禁止 ResourceBarrier）。
     */
    public static native boolean dx12AsyncPrepareIndexBuffers(long ctx, long[] buffers);

    /**
     * 在派发 bundle 之前，把这一批 draw 采样用到的纹理视图在主列表上过渡到
     * SHADER_RESOURCE（bundle 内禁止 ResourceBarrier）。
     */
    public static native boolean dx12AsyncPrepareTextureViews(long ctx, long[] views);

    /** 创建主命令列表执行器（自带 kFramesInFlight 组 allocator/list + fence）。失败返回 0。 */
    public static native long dx12AsyncExecutorCreate();

    /** 销毁主命令列表执行器。 */
    public static native void dx12AsyncExecutorDestroy(long exec);

    /** 非阻塞开始一帧；上一帧未完成时返回 false（调用方跳过本帧）。 */
    public static native boolean dx12AsyncExecutorTryBeginFrame(long exec);

    /** 聚合一个待回放的 bundle（保持加入顺序）。 */
    public static native boolean dx12AsyncExecutorAddBundle(long exec, long bundle);

    /** 在主列表上添加资源过渡（bundle 内禁止 barrier）。 */
    public static native boolean dx12AsyncExecutorAddTransition(long exec, long object,
        int stateBefore, int stateAfter);

    /** 关闭并提交本帧；返回本次提交的 fence 值（失败返回 0）。 */
    public static native long dx12AsyncExecutorEndFrame(long exec);

    /** 最近一次提交的 fence 值。 */
    public static native long dx12AsyncExecutorLastFenceValue(long exec);

    /** 是否有帧正在录制中。 */
    public static native boolean dx12AsyncExecutorIsFrameInProgress(long exec);

    /** 阻塞等待指定 fence 值达成（timeoutMs==0 表示无限等待）。 */
    public static native boolean dx12AsyncExecutorWaitFrame(long exec, long fenceValue, long timeoutMs);

    // -----------------------------------------------------------------------
    // P33 async：Fence 管理器（SetEventOnCompletion + 监控线程，非轮询）
    // -----------------------------------------------------------------------

    /** 创建 fence 管理器（内部 ID3D12Fence + 监控线程）。失败返回 0。 */
    public static native long dx12AsyncFenceCreate();

    /** 销毁 fence 管理器。 */
    public static native void dx12AsyncFenceDestroy(long mgr);

    /** queue->Signal(fence, value)。 */
    public static native boolean dx12AsyncFenceSignal(long mgr, long value);

    /** 阻塞等待 fence 达到 value（timeoutMs==0 表示无限等待）。 */
    public static native boolean dx12AsyncFenceWait(long mgr, long value, long timeoutMs);

    /** 非阻塞查询 fence 是否已达 value。 */
    public static native boolean dx12AsyncFenceIsComplete(long mgr, long value);

    /**
     * 登记完成回调：fence 达到 value 时在监控线程回调
     * {@link Dx12FenceCallback#onFenceComplete(long, boolean)}（timeoutMs==0 表示无超时）。
     * 回调在锁外调用，允许回调内再次注册/注销。
     */
    public static native boolean dx12AsyncFenceRegisterCallback(long mgr, long value,
        Dx12FenceCallback callback, long timeoutMs);


    /** 查询当前 command context 的命令列表是否处于打开录制状态。 */
    public static native boolean dx12IsListOpen(long ctx);

    /** Read the GPU timestamp now (blocking). */
    public static native long dx12GetTimestampNow(long ctx);

    /** Record a buffer->buffer copy (CopyBufferRegion) into the command list. */
    public static native void dx12CopyBuffer(long ctx, long src, long srcOffset,
        long dst, long dstOffset, long size);

    /**
     * Upload {@code width*height} tightly-packed texels from a staging buffer
     * into a texture sub-region (writeToTexture).
     */
    public static native void dx12WriteToTexture(long ctx, long stagingBuf,
        long stagingOffset, int width, int height, long dstTex, int mip, int layer,
        int dstX, int dstY);

    /** Copy a sub-region of a (possibly padded) source buffer into a texture. */
    public static native void dx12CopyBufferToTexture(long ctx, long srcBuf,
        long srcOffset, int srcWidth, int srcHeight, long dstTex, int mip, int layer,
        int dstX, int dstY, int w, int h);

    /** Copy a texture sub-region into a readback buffer (row pitch is 256-aligned). */
    public static native void dx12CopyTextureToBuffer(long ctx, long srcTex,
        int mip, int layer, int srcX, int srcY, int w, int h, long dstBuf,
        long dstOffset);

    /** Copy a texture sub-region into another texture. */
    public static native void dx12CopyTextureToTexture(long ctx, long srcTex,
        long dstTex, int mip, int layer, int srcX, int srcY, int dstX, int dstY,
        int w, int h);

    /** Record a full-texture color clear (RENDER_ATTACHMENT texture). */
    public static native void dx12ClearColorTexture(long ctx, long texture,
        float r, float g, float b, float a);

    /** Record a full-texture depth clear. */
    public static native void dx12ClearDepthTexture(long ctx, long texture, double depth);

    /**
     * Record a rectangular-region color clear (GuiItemAtlas 槽位 STALE 重绘前
     * 只清该槽位区域，原实现忽略 region 整图清空导致翻页后其它物品消失)。
     * 坐标 = 渲染目标像素空间（与 renderArea/scissor 同约定）。
     */
    public static native void dx12ClearColorTextureRegion(long ctx, long texture,
        float r, float g, float b, float a, int x, int y, int w, int h);

    /** Record a rectangular-region depth clear (坐标约定同上)。 */
    public static native void dx12ClearDepthTextureRegion(long ctx, long texture,
        double depth, int x, int y, int w, int h);

    /** Record a full-texture UAV clear to zero (storage 2D/3D texture). */
    public static native void dx12ClearUavTexture(long ctx, long texture);

    /**
     * Begin a render pass: create RTV/DSV descriptors, transition attachments,
     * OMSetRenderTargets, viewport/scissor, optional clears.
     *
     * @param colorTextures   color attachment textures (nulls are skipped)
     * @param colorMips       per-attachment RTV mip slice (TextureAtlas 图集上传对
     *                        mipViews[level] 逐级写 mip，必须绑定真实 mip)
     * @param colorClearFlags per-attachment 0=load / 1=clear
     * @param clearColors     r,g,b,a per attachment (length colorTextures.length * 4)
     * @param depthMip        depth attachment RTV/DSV mip slice (default 0)
     */
    public static native void dx12BeginRenderPass(long ctx, long[] colorTextures,
        int[] colorMips, byte[] colorClearFlags, float[] clearColors, long depthTexture,
        int depthMip, byte depthClearFlag, double depthClearValue, int x, int y, int w, int h);

    /** End the current render pass. */
    public static native void dx12EndRenderPass(long ctx);

    /** Create a timestamp query pool; returns the native handle. */
    public static native long dx12CreateQueryPool(int size);

    /** Destroy a query pool. */
    public static native void dx12DestroyQueryPool(long pool);

    /** Record EndQuery(TIMESTAMP) at {@code index} into the command list. */
    public static native void dx12WriteTimestamp(long ctx, long pool, int index);

    /** Blocking read of one timestamp value. */
    public static native long dx12ReadQueryValue(long pool, int index);

    /** Blocking read of {@code count} timestamps starting at {@code start}. */
    public static native void dx12ReadQueryValues(long pool, int start, int count, long[] out);

    // -----------------------------------------------------------------------
    // P4: graphics pipeline
    // -----------------------------------------------------------------------

    /**
     * Compile an HLSL pair (vs_5_1/ps_5_1) and create a Dx12Pipeline*
     * (root signature + PSOs) from a packed little-endian descriptor buffer.
     *
     * <p>Layout (little-endian):
     * <pre>
     * int vsLen; byte[vsLen]; int psLen; byte[psLen];
     * int colorCount;
     *   per color: int format; byte writeMask; byte blendEnabled;
     *              byte srcColor; byte dstColor; byte colorOp;
     *              byte srcAlpha; byte dstAlpha; byte alphaOp;
     *              (format = -1 => unused slot, DXGI_FORMAT_UNKNOWN)
     * byte hasDepth; if(hasDepth): int depthFormat; byte depthWrite; byte depthCompareOp;
     * int topology; byte cullEnabled; int polygonMode;
     * int inputElementCount;
     *   per element: int location; int binding; int format; int offset;
     *                int stride; int stepRate;
     * int entryCount;
     *   per entry: byte type (0=CBV, 1=SRV+static sampler, 2=SRV); byte register;
     * </pre>
     *
     * <p>枚举序数为官方 MC 枚举 ordinal：topology = {@code PrimitiveTopology.ordinal()}
     * （LINES=0, DEBUG_LINES=1, DEBUG_LINE_STRIP=2, POINTS=3, TRIANGLES=4,
     * TRIANGLE_STRIP=5, TRIANGLE_FAN=6, QUADS=7）；blend factor/op 与
     * depth compare op 均为 {@code BlendFactor}/{@code BlendOp}/{@code CompareOp}
     * 的 ordinal；polygonMode = {@code PolygonMode.ordinal()}（FILL=0, WIREFRAME=1）。
     * format = {@code GpuFormat.ordinal()}。
     *
     * @param desc direct ByteBuffer (LITTLE_ENDIAN), flipped before passing
     * @return native Dx12Pipeline* handle; 0 on failure (error logged natively)
     */
    public static native long dx12CreateGraphicsPipeline(ByteBuffer desc);

    /** Last error from dx12CreateGraphicsPipeline on the calling thread. */
    public static native String dx12GetLastGraphicsPipelineError();

    /** Destroy a pipeline created by {@link #dx12CreateGraphicsPipeline}. */
    public static native void dx12DestroyPipeline(long pipeline);

    // -----------------------------------------------------------------------
    // Iris/DX12 extensions
    // -----------------------------------------------------------------------

    /** Create a sampler with full filter/mip/comparison control (Iris sampler description). */
    public static native long dx12CreateSamplerEx(int addressMode, int minLinear,
        int magLinear, int mipLinear, int mipmapped, int comparison, float maxLod);

    /** Extended descriptor binding supporting dynamic samplers, raw SSBOs and storage images. */
    public static native boolean dx12PushDescriptorsEx(long ctx, int[] types,
        long[] buffers, long[] offsets, long[] lengths, int[] texelFormats,
        long[] views, long[] samplers);

    /** Dynamic viewport (top-left origin). */
    public static native void dx12SetViewport(long ctx, int x, int y, int width, int height);

    /** Generate a simple mip chain for a texture. */
    public static native void dx12GenerateMipmaps(long ctx, long texture, boolean linear);

    /** Create a generic compute pipeline from a packed descriptor (cs bytes + entries). */
    public static native long dx12CreateComputePipelineEx(ByteBuffer desc);

    /** Destroy a compute pipeline created by {@link #dx12CreateComputePipelineEx}. */
    public static native void dx12DestroyComputePipelineEx(long pipeline);

    /** Last error from dx12CreateComputePipelineEx on the calling thread. */
    public static native String dx12GetLastComputePipelineError();

    /**
     * Configure the native shader bytecode disk cache directory. An empty
     * string disables disk caching.
     */
    public static native void dx12SetShaderCacheDir(String directory);

    /** Native shader cache runtime statistics summary. */
    public static native String dx12GetShaderCacheStats();

    /** Dispatch a generic compute pipeline with extended bindings. */
    public static native boolean dx12IrisComputeDispatch(long ctx, long pipeline,
        int[] types, long[] buffers, long[] offsets, long[] lengths,
        int[] texelFormats, long[] views, long[] samplers,
        boolean indirect, long indirectBuffer, long indirectOffset,
        int groupX, int groupY, int groupZ);

    // -----------------------------------------------------------------------
    // P69: compute pipeline（GPU 侧几何生成）
    // -----------------------------------------------------------------------

    /**
     * 用 HLSL（入口 main，profile cs_5_1）创建 compute 管线。
     *
     * <p>根签名固定布局：{@code b0} = constCount 个 32bit 常量（constCount==0 时省略），
     * 随后一张描述符表 = {@code t0..t(srvCount-1)} 再 {@code u0..u(uavCount-1)}。
     *
     * @return native Dx12ComputePipeline* handle；0 表示失败（错误已打到 stderr）
     */
    public static native long dx12CreateComputePipeline(byte[] cs, int srvCount,
        int uavCount, int constCount);

    /** 销毁 compute 管线。 */
    public static native void dx12DestroyComputePipeline(long pipeline);

    /**
     * 录制一次 compute dispatch。
     *
     * <p>{@code srv} 与 {@code uav} 各四组数组按索引对齐（buffer handle / 元素偏移 / 元素个数 / 元素字节数），
     * 均为结构化缓冲视图。{@code srvViews} 与 {@code srvBuffers} 等长，非 0 项表示该
     * SRV 槽位改绑纹理视图（此时 buffer 数组对应项可以传 0）；不需要纹理 SRV 时传 null。
     * dispatch 结束后 native 会自动恢复图形描述符堆。
     *
     * @return null 表示成功，否则为错误描述
     */
    public static native String dx12DispatchCompute(long ctx, long pipeline,
        int[] constants, long[] srvBuffers, int[] srvOffsets, int[] srvCounts,
        int[] srvStrides, long[] srvViews, long[] uavBuffers, int[] uavOffsets,
        int[] uavCounts, int[] uavStrides, int groupX, int groupY, int groupZ);

    // -----------------------------------------------------------------------
    // P5: surface (DXGI swapchain)
    // -----------------------------------------------------------------------

    /**
     * Create a DXGI swapchain for the given native window handle (HWND).
     *
     * @param hwnd native HWND (e.g. from {@code GLFWNativeWin32.glfwGetWin32Window})
     * @return native Dx12Surface* handle; 0 on failure
     */
    public static native long dx12CreateSurface(long hwnd);

    /**
     * Present modes this implementation supports, as {@code GpuSurface.PresentMode}
     * ordinals (IMMEDIATE=0, MAILBOX=1, FIFO=2, FIFO_RELAXED=3). DXGI FLIP
     * supports {IMMEDIATE, FIFO, FIFO_RELAXED}.
     */
    public static native int[] dx12SurfacePresentModes();

    /**
     * ResizeBuffers to {@code width x height} with the given present mode.
     *
     * @return true on success
     */
    public static native boolean dx12ConfigureSurface(long surface, int width,
        int height, int presentMode);

    /** Acquire the next back buffer. @return true on success */
    public static native boolean dx12AcquireSurface(long surface);

    /**
     * Record a copy of {@code texture} into the current back buffer on the
     * given command context's open command list. Source and back buffer must
     * have compatible (same-family) formats.
     */
    public static native void dx12BlitSurface(long ctx, long surface, long texture);

    /**
     * 上采样参数推送（渲染缩放后的 blit 使用）。
     *
     * @param mode      0 = 双线性，1 = CAS 锐化
     * @param sharpness 0..1 锐化强度（仅 mode=1 生效）
     */
    public static native void dx12SetUpscaleParams(int mode, float sharpness);

    /**
     * 帧生成参数推送（自研帧间线性插值，非 NVIDIA DLSS-G）。
     *
     * @param mode   0 = 关闭，1 = 开启（每个真实帧后额外 present 插值帧）
     * @param weight 0..1 插值权重（越大越靠近当前真实帧）
     * @param frames 每个真实帧额外生成的帧数（1..5，即 2x..6x）
     */
    public static native void dx12SetFrameGenParams(int mode, float weight, int frames);

    /**
     * NGX（DLSS）配置推送。设备创建后调用一次；两个 ID 都为空时原生侧只记日志，
     * 不产生任何渲染副作用。
     *
     * @param appId       NVIDIA 分配的 Application ID（十进制字符串，可为空）
     * @param projectId   Project ID（无 App ID 时使用，可为空）
     * @param appDataPath NGX 日志/临时文件目录（空字符串 = 进程当前目录）
     */
    public static native void dx12SetNgxConfig(String appId, String projectId,
        String appDataPath);

    /** 返回一行 NGX 状态文案（供视频设置「图形增强」页显示）。 */
    public static native String dx12GetNgxStatus();

    /**
     * DLSS 超分 / 帧生成配置推送。返回 DLSS 超分是否可用。
     *
     * @param sr     是否启用 DLSS 超分
     * @param quality 0=DLAA, 1=Quality, 2=Balanced, 3=Performance,
     *                4=UltraPerformance, 5=Custom（使用 render_scale）
     * @param preset  0=Default, 10=J, 11=K, 12=L, 13=M
     * @param fg      是否启用 DLSS 帧生成
     * @param frames  每个真实帧额外生成的帧数（1..3）
     */
    public static native boolean dx12SetDlssConfig(boolean sr, int quality,
        int preset, boolean fg, int frames);

    /** 每帧开始：清空捕获状态并推进原生帧号。 */
    public static native void dx12DlssBeginFrame(boolean active,
        boolean notRenderingGameFrames);

    /** 自研帧生成是否只在真实游戏世界帧启用（菜单/加载/切维度时关闭）。 */
    public static native void dx12SetSoftwareFgActive(boolean active);

    /**
     * 世界渲染完成后捕获深度与相机矩阵，由原生 compute shader 生成运动矢量。
     *
     * @param ctx      当前命令上下文（sharedEncoder 的 nativeHandle）
     * @param surface  当前游戏 surface
     * @param depthTex 主渲染目标深度纹理（Dx12GpuTexture.handle()）
     * @param data     98 个 float 的捕获数据（布局见 ngx_dlss_render.h）
     * @return true 表示捕获成功
     */
    public static native boolean dx12DlssCaptureFrame(long ctx, long surface,
        long depthTex, float[] data);

    /** 场景切换 / 尺寸变化 / 配置变化：清空 DLSS 时间历史。 */
    public static native void dx12DlssReset();

    public static native boolean dx12DlssIsSrActive();

    public static native boolean dx12DlssIsFgActive();

    public static native boolean dx12DlssIsSrAvailable();

    public static native boolean dx12DlssIsFgAvailable();

    /**
     * XeSS 超分配置推送。返回 XeSS 是否可用（libxess.dll 存在且设备支持）。
     *
     * @param enabled 是否启用 XeSS 超分（与 DLSS 超分互斥）
     * @param quality 0=AA, 1=Quality, 2=Balanced, 3=Performance,
     *                4=UltraPerformance
     */
    public static native boolean dx12SetXessConfig(boolean enabled, int quality);

    public static native boolean dx12XessIsAvailable();

    /** XeSS context 是否已初始化完成（Java 侧据此决定是否施加 jitter）。 */
    public static native boolean dx12XessIsActive();

    /** 返回一行 XeSS 状态文案（供视频设置「图形增强」页显示）。 */
    public static native String dx12GetXessStatus();

    /** 等待异步渲染线程完成当前帧的提交与 Present（窗口 resize 前防止旧 swapchain 在飞）。 */
    public static native void dx12WaitForPendingPresents();

    /** Present the current back buffer (vsync follows the configured mode). */
    public static native void dx12PresentSurface(long surface);

    /**
     * 填充 {@code out[0] = 实际上屏总帧数}、{@code out[1] = 其中生成帧数}。
     * 供 F3 / Sodium 的帧率统计把帧生成插值帧计入。
     */
    public static native void dx12GetFrameGenStats(long[] out);

    /** 返回当前 acquire 的 back buffer 原始资源指针，用于 blit/readback（不依赖缓存）。 */
    public static native long dx12GetBackBufferHandle(long surface);

    /**
     * 返回当前 command context 渲染 pass 中第一个活跃颜色附件的纹理句柄。
     * 若在 pass 外或无颜色附件则返回 0。用于替代缓存的 lastColorTextureHandle。
     */
    public static native long dx12GetActiveColorTexture(long ctx);

    /** Whether the last present reported a suboptimal status. */
    public static native boolean dx12IsSurfaceSuboptimal(long surface);

    /** P6 诊断：读回当前 back buffer 3x3 采样像素，返回 int[36]（9像素×RGBA）。为 null 表示失败。 */
    public static native int[] dx12ReadbackSurfacePixels(long surface);

    /** P6 诊断：读回任意纹理 3x3 采样像素，返回 int[36]（9像素×RGBA）。为 null 表示失败。 */
    public static native int[] dx12ReadbackTexturePixels(long texHandle);

    /** P27 诊断：把指定纹理完整 dump 为 dx12_dump_<tag>.bmp（工作目录）+ 日志 ASCII 缩略图。 */
    public static native void dx12DumpTextureToFile(long texHandle, String tag);

    /** Destroy a surface created by {@link #dx12CreateSurface}. */
    public static native void dx12DestroySurface(long surface);

    /** P6 诊断：返回当前 active surface 的 native handle（用于 readback 游戏实际渲染画面）。 */
    public static native long dx12GetActiveSurfaceHandle();

    /** 枚举所有 D3D12 支持的适配器，返回 JSON 数组字符串。 */
    public static native String dx12EnumerateAdapters();

    /** 返回当前已创建设备的全局命令队列 COM 指针（long）。0 表示未初始化。 */
    public static native long dx12GetQueueHandle();

    /** 返回当前已创建设备的全局设备 COM 指针（long）。0 表示未初始化。 */
    public static native long dx12GetDeviceHandle();

    /** 创建一个隐藏的 Win32 窗口，返回 HWND（用于测试渲染循环）。0 表示失败。 */
    public static native long dx12CreateHiddenWindow(int width, int height);

    /** 销毁隐藏窗口。 */
    public static native void dx12DestroyHiddenWindow(long hwnd);

    // -----------------------------------------------------------------------
    // P6: render pass 内 draw 命令录制
    // -----------------------------------------------------------------------

    /**
     * Bind a graphics pipeline (PSO). {@code hasDepth} selects the with-depth
     * or without-depth PSO variant (mirror of the Vulkan withDepth/withoutDepth
     * pipeline pair).
     *
     * @return true on success
     */
    public static native boolean dx12SetPipeline(long ctx, long pipeline, boolean hasDepth);

    /** Set the scissor rect (x, y, width, height) on the open render pass. */
    public static native boolean dx12SetScissor(long ctx, int x, int y, int width, int height);

    /**
     * Bind a vertex buffer to {@code slot} (0..15). {@code stride} is the
     * per-vertex byte size from the pipeline's vertex format binding.
     */
    public static native boolean dx12SetVertexBuffer(long ctx, int slot, long buffer,
        long offset, int stride);

    /** Bind an index buffer; {@code indexType} 0=SHORT(R16_UINT), 1=INT(R32_UINT). */
    public static native boolean dx12SetIndexBuffer(long ctx, long buffer, int indexType);

    /**
     * Push the draw's descriptors into the transient per-frame heap and bind
     * root descriptor table 0 (mirror of the Vulkan push descriptors).
     * Parallel arrays, one entry per pipeline binding in declaration order:
     * types 0=CBV / 1=SRV(texture view) / 2=SRV(texel buffer); for CBV the
     * matching buffer/offset/length; for texel buffers buffer/texelFormat;
     * for texture views the Dx12GpuTextureView handle.
     *
     * @return true on success
     */
    public static native boolean dx12PushDescriptors(long ctx, int[] types,
        long[] buffers, long[] offsets, long[] lengths, int[] texelFormats, long[] views);

    /** DrawIndexedInstanced on the open render pass. */
    public static native boolean dx12DrawIndexed(long ctx, int indexCount,
        int instanceCount, int firstIndex, int baseVertex, int firstInstance);

    /** DrawInstanced on the open render pass. */
    public static native boolean dx12Draw(long ctx, int vertexCount, int instanceCount,
        int firstVertex, int firstInstance);

    /** ExecuteIndirect (DrawIndexedInstanced) with the given command buffer. */
    public static native boolean dx12DrawIndexedIndirect(long ctx, long commands,
        long offset, int drawCount);

    /**
     * ExecuteIndirect (DrawIndexedInstanced) where the number of commands is read from
     * {@code countBuffer} on the GPU. Used for GPU-side visibility culling: the compute
     * pass compacts visible draw args and increments the counter, so the CPU never has
     * to read the count back.
     */
    public static native boolean dx12DrawIndexedIndirectCount(long ctx, long commands,
        long offset, long countBuffer, long countOffset, int maxCommandCount);

    /** ExecuteIndirect (DrawInstanced) with the given command buffer. */
    public static native boolean dx12DrawIndirect(long ctx, long commands,
        long offset, int drawCount);

    private Dx12Native() {
    }
}
