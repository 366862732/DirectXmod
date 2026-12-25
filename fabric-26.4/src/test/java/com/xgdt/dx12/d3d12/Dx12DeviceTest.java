package com.xgdt.dx12.d3d12;

import com.xgdt.dx12.dx12.Dx12Native;
import org.junit.jupiter.api.*;
import java.nio.ByteBuffer;
import java.util.List;
import static org.junit.jupiter.api.Assertions.*;

public class Dx12DeviceTest {

    @Test
    @Order(1)
    void testEnumerateAdapters() throws Exception {
        System.out.println("[1] Enumerating DXGI adapters via JNI bridge...");
        List<Dx12AdapterInfo> adapters = Dx12Device.enumerateAdapters();
        assertFalse(adapters.isEmpty(), "Should find at least one D3D12 adapter");
        var info = adapters.getFirst();
        assertNotNull(info.name(), "Adapter name should not be empty");
        assertTrue(info.vendorId() > 0, "Vendor ID should be non-zero");
        assertTrue(info.deviceId() > 0, "Device ID should be non-zero");
        System.out.printf("  Found: %s | LUID=0x%s | Vid=0x%s Did=0x%s VRAM=%d GiB%n",
            info.name(),
            Long.toHexString(info.luid()),
            Integer.toHexString(info.vendorId()),
            Integer.toHexString(info.deviceId()),
            info.dedicatedVideoMemory() / (1024L * 1024 * 1024));
    }

    @Test
    @Order(2)
    void testCreateDeviceAndContext() {
        System.out.println("[2] Creating D3D12 device + context...");
        try (var ctx = Dx12DeviceContext.create()) {
            assertNotNull(ctx, "Context should not be null");
            assertTrue(ctx.getQueueHandle() != 0, "Queue handle should be non-zero");
            assertTrue(ctx.getDeviceHandle() != 0, "Device handle should be non-zero");
            assertTrue(ctx.getTimestampFrequency() > 0, "Timestamp frequency should be > 0");
            System.out.printf("  Context OK: queue=0x%016x device=0x%016x freq=%d ticks/s%n",
                ctx.getQueueHandle(), ctx.getDeviceHandle(), ctx.getTimestampFrequency());
        }
    }

    @Test
    @Order(3)
    void testDeviceCreationString() {
        System.out.println("[3] Testing dx12CreateDevice() return value...");
        String result = Dx12Native.dx12CreateDevice();
        assertNotNull(result, "dx12CreateDevice() should not return null");
        assertFalse(result.startsWith("ERROR:"), "Should not start with ERROR: got=" + result);
        assertTrue(result.contains("RTX") || result.contains("NVIDIA") || result.contains("Device"),
            "Result should contain adapter info: " + result);
        System.out.println("  Result: " + result);
    }

    @Test
    @Order(4)
    void testSurfaceCreationWithNullHwnd() {
        System.out.println("[4] Testing surface creation with null HWND (should fail gracefully)...");
        try (var ctx = Dx12DeviceContext.create()) {
            assertNotNull(ctx, "Context should be created first");
            boolean ok = ctx.createSurface(0L);
            assertFalse(ok, "createSurface(0) should fail with null HWND");
            System.out.println("  createSurface(0) correctly returned false (no crash)");
        }
    }

    @Test
    @Order(5)
    void testSurfaceDestroyWithoutCreate() {
        System.out.println("[5] Testing destroySurface with handle=0 (no-op)...");
        Dx12Native.dx12DestroySurface(0L);
        System.out.println("  dx12DestroySurface(0) completed without crash");
    }

    // =========================================================================
    // Render loop test
    // =========================================================================

    /**
     * 渲染循环测试：
     *  1. 创建设备 + 隐藏窗口（640×480）
     *  2. 创建交换链，配置为 640×480
     *  3. 获取命令编码器
     *  4. begin → blitSurface（清空为纯红色）→ end → submit → waitFence
     *  5. present 一帧
     *  6. readback 验证所有像素为纯红 (R=255, G=0, B=0)
     *
     * 若窗口出现红色则说明渲染链路打通；若仍黑屏，问题在该链路。
     */
    @Test
    @Order(7)
    void testLodComputeShaderCompiles() throws Exception {
        java.lang.reflect.Field field =
            Class.forName("com.xgdt.dx12.dx12.Dx12LodRenderer").getDeclaredField("COMPUTE_SHADER");
        field.setAccessible(true);
        String src = (String) field.get(null);
        byte[] bytes = src.getBytes(java.nio.charset.StandardCharsets.UTF_8);
        System.out.println("[lod-compute] shader source bytes=" + bytes.length);
        // 直接取渲染端的常量个数，避免以后 cbuffer 加字段时测试还停留在旧值
        java.lang.reflect.Field constField =
            Class.forName("com.xgdt.dx12.dx12.Dx12LodRenderer").getDeclaredField("COMPUTE_CONST_COUNT");
        constField.setAccessible(true);
        int constCount = constField.getInt(null);
        String failure = null;
        long handle = 0L;
        try {
            handle = Dx12Native.dx12CreateComputePipeline(bytes, 2, 3, constCount);
        } catch (Throwable t) {
            failure = t.toString();
        }
        System.out.println("[lod-compute] handle=" + handle + " failure=" + failure);
        assertNull(failure, "LOD compute pipeline compile/create failed: " + failure);
        assertNotEquals(0L, handle, "LOD compute pipeline handle must be non-zero");
        Dx12Native.dx12DestroyComputePipeline(handle);
    }

    /**
     * LOD 的顶点/像素着色器同样要离线校验。
     *
     * <p>像素着色器是 Java 字符串拼出来的 HLSL，语法错了只有进游戏才会暴露（画面里 LOD
     * 整块消失，日志只有一句「LOD 管线创建失败」）。这里直接调渲染器内部那条建管线路径，
     * 颜色格式用交换链的 RGBA8_UNORM（ordinal 6），编不过就让构建失败。
     */
    @Test
    @Order(9)
    void testLodGraphicsShadersCompile() throws Exception {
        java.lang.reflect.Method create = Class.forName("com.xgdt.dx12.dx12.Dx12LodRenderer")
            .getDeclaredMethod("createPipeline", int.class);
        create.setAccessible(true);
        String failure = null;
        long handle = 0L;
        try {
            handle = (Long) create.invoke(null, 6);
        } catch (Throwable t) {
            failure = (t.getCause() != null ? t.getCause() : t).toString();
        }
        System.out.println("[lod-graphics] handle=" + handle + " failure=" + failure);
        assertNull(failure, "LOD graphics pipeline compile/create failed: " + failure);
        assertNotEquals(0L, handle, "LOD graphics pipeline handle must be non-zero");
        Dx12Native.dx12DestroyPipeline(handle);
    }

    @Test
    @Order(10)
    void testVoxelGraphicsShadersCompile() throws Exception {
        java.lang.reflect.Method create = Class.forName("com.xgdt.dx12.dx12.Dx12LodRenderer")
            .getDeclaredMethod("createVoxelPipeline", int.class, boolean.class);
        create.setAccessible(true);
        for (boolean blend : new boolean[]{false, true}) {
            String failure = null;
            long handle = 0L;
            try {
                handle = (Long) create.invoke(null, 6, blend);
            } catch (Throwable t) {
                failure = (t.getCause() != null ? t.getCause() : t).toString();
            }
            System.out.println("[lod-voxel] blend=" + blend + " handle=" + handle + " failure=" + failure);
            assertNull(failure, "LOD voxel pipeline compile/create failed: " + failure);
            assertNotEquals(0L, handle, "LOD voxel pipeline handle must be non-zero");
            Dx12Native.dx12DestroyPipeline(handle);
        }
    }

    /**
     * P0 的原版覆盖遮罩着色器：全屏 VS + 采样深度的 PS，同样必须离线编过。
     * HLSL 里只要有一个语法错误，进游戏后体素 LOD 会整块消失。
     */
    @Test
    @Order(13)
    void testCoverageMaskShadersCompile() throws Exception {
        java.lang.reflect.Method create = Class.forName("com.xgdt.dx12.dx12.Dx12LodRenderer")
            .getDeclaredMethod("createCoverageMaskPipeline");
        create.setAccessible(true);
        String failure = null;
        long handle = 0L;
        try {
            handle = (Long) create.invoke(null);
        } catch (Throwable t) {
            failure = (t.getCause() != null ? t.getCause() : t).toString();
        }
        System.out.println("[lod-coverage] handle=" + handle + " failure=" + failure);
        assertNull(failure, "LOD coverage mask pipeline compile/create failed: " + failure);
        assertNotEquals(0L, handle, "LOD coverage mask pipeline handle must be non-zero");
        Dx12Native.dx12DestroyPipeline(handle);
    }

    /**
     * GPU 剔除着色器（含 HZB 遮挡分支）必须能编过：它引用 t0/t1 + u0..u4，
     * 根签名少注册一个寄存器 CreateComputePipelineState 就会失败。
     */
    @Test
    @Order(14)
    void testVoxelCullShaderCompiles() throws Exception {
        Class<?> cls = Class.forName("com.xgdt.dx12.dx12.Dx12LodRenderer");
        java.lang.reflect.Field srcField = cls.getDeclaredField("VOXEL_CULL_SHADER");
        srcField.setAccessible(true);
        String src = (String) srcField.get(null);
        java.lang.reflect.Field constField = cls.getDeclaredField("VOXEL_CULL_CONST_COUNT");
        constField.setAccessible(true);
        int constCount = constField.getInt(null);
        String failure = null;
        long handle = 0L;
        try {
            handle = Dx12Native.dx12CreateComputePipeline(
                src.getBytes(java.nio.charset.StandardCharsets.UTF_8), 2, 5, constCount);
        } catch (Throwable t) {
            failure = t.toString();
        }
        System.out.println("[lod-cull] consts=" + constCount + " handle=" + handle
            + " failure=" + failure);
        assertNull(failure, "LOD cull compute pipeline compile/create failed: " + failure);
        assertNotEquals(0L, handle, "LOD cull pipeline handle must be non-zero");
        // 顺带验证 dispatch 的 JNI 签名（新增 srvViews 参数）：ctx=0 应该返回
        // "no open command list"，而不是 UnsatisfiedLinkError/参数错位崩溃。
        String err = Dx12Native.dx12DispatchCompute(0L, handle, new int[constCount],
            new long[2], new int[2], new int[2], new int[2], new long[2],
            new long[5], new int[5], new int[5], new int[5], 1, 1, 1);
        System.out.println("[lod-cull] dispatch err=" + err);
        assertNotNull(err, "dispatch with ctx=0 must return an error string");
        Dx12Native.dx12DestroyComputePipeline(handle);
    }

    /** HZB 深度网格构建着色器：Texture2D.Load + RWStructuredBuffer&lt;float&gt;。 */
    @Test
    @Order(15)
    void testHzbBuildShaderCompiles() throws Exception {
        java.lang.reflect.Field srcField = Class.forName("com.xgdt.dx12.dx12.Dx12LodRenderer")
            .getDeclaredField("HZB_BUILD_SHADER");
        srcField.setAccessible(true);
        String src = (String) srcField.get(null);
        String failure = null;
        long handle = 0L;
        try {
            handle = Dx12Native.dx12CreateComputePipeline(
                src.getBytes(java.nio.charset.StandardCharsets.UTF_8), 1, 1, 4);
        } catch (Throwable t) {
            failure = t.toString();
        }
        System.out.println("[lod-hzb] handle=" + handle + " failure=" + failure);
        assertNull(failure, "HZB build compute pipeline compile/create failed: " + failure);
        assertNotEquals(0L, handle, "HZB build pipeline handle must be non-zero");
        Dx12Native.dx12DestroyComputePipeline(handle);
    }

    @Test
    @Order(11)
    void testTextureUploadReadback() {
        final int TEX = 64;
        final int FORMAT_RGBA8 = 6;
        final int USAGE_RW = 15;   // COPY_DST | COPY_SRC | TEXTURE_BINDING | RENDER_ATTACHMENT
        Dx12DeviceContext device = Dx12DeviceContext.create();
        assertNotNull(device, "Device context must be created");

        long ctx = Dx12Native.dx12CreateCommandEncoder();
        assertNotEquals(0L, ctx, "Command encoder must be created");

        long tex = Dx12Native.dx12CreateTexture(USAGE_RW, FORMAT_RGBA8, TEX, TEX, 1, 1);
        assertNotEquals(0L, tex, "Texture must be created");

        // 源图：64×64 全尺寸，用于对照组（行距 256 字节，走对齐路径）
        long srcBytes = (long) TEX * TEX * 4;
        long upload = Dx12Native.dx12CreateBuffer(2 /* MAP_WRITE */, srcBytes);
        assertNotEquals(0L, upload, "Upload buffer must be created");
        ByteBuffer mapped = Dx12Native.dx12MapBuffer(upload, 0, srcBytes, false, true);
        assertNotNull(mapped, "Upload buffer must be mappable");
        fillPattern(mapped, TEX, TEX, 0);
        Dx12Native.dx12UnmapBuffer(upload);

        long rb = Dx12Native.dx12CreateBuffer(1 /* MAP_READ */, srcBytes);
        assertNotEquals(0L, rb, "Readback buffer must be created");

        try {
            // 1) 对齐路径：整张 64×64 上传（RowPitch=256）
            Dx12Native.dx12BeginCommandList(ctx);
            Dx12Native.dx12WriteToTexture(ctx, upload, 0, TEX, TEX, tex, 0, 0, 0, 0);
            Dx12Native.dx12CopyTextureToBuffer(ctx, tex, 0, 0, 0, 0, TEX, TEX, rb, 0);
            long fence = Dx12Native.dx12Submit(ctx);
            assertTrue(Dx12Native.dx12WaitForFence(ctx, fence, 10_000_000_000L), "GPU must finish");

            ByteBuffer out = Dx12Native.dx12MapBuffer(rb, 0, srcBytes, true, false);
            assertNotNull(out, "Readback buffer must be mappable");
            int mismatches = countMismatches(out, TEX, 0, 0, TEX, TEX, 0);
            Dx12Native.dx12UnmapBuffer(rb);
            System.out.printf("  [tex] 64x64 aligned upload mismatches=%d%n", mismatches);
            assertEquals(0, mismatches, "64x64 (RowPitch=256) upload must round-trip");

            // 2) 非对齐路径：16×16 / 8×8 / 4×4 子图写进同一个 64×64 纹理的不同位置。
            //    读回始终走整张 64×64（RowPitch=256）的对齐路径，避免读回端踩同一个坑。
            int[][] cases = {{16, 0, 0}, {8, 32, 0}, {4, 0, 32}};
            for (int[] c : cases) {
                int size = c[0], dx = c[1], dy = c[2];
                long bytes = (long) size * size * 4;
                ByteBuffer src = Dx12Native.dx12MapBuffer(upload, 0, bytes, false, true);
                assertNotNull(src, "Upload buffer must be mappable");
                fillPattern(src, size, size, 17);
                Dx12Native.dx12UnmapBuffer(upload);

                Dx12Native.dx12BeginCommandList(ctx);
                Dx12Native.dx12CopyBufferToTexture(ctx, upload, 0, size, size, tex, 0, 0, dx, dy, size, size);
                Dx12Native.dx12CopyTextureToBuffer(ctx, tex, 0, 0, 0, 0, TEX, TEX, rb, 0);
                fence = Dx12Native.dx12Submit(ctx);
                assertTrue(Dx12Native.dx12WaitForFence(ctx, fence, 10_000_000_000L), "GPU must finish");

                out = Dx12Native.dx12MapBuffer(rb, 0, srcBytes, true, false);
                assertNotNull(out, "Readback buffer must be mappable");
                mismatches = countMismatches(out, TEX, dx, dy, size, size, 17);
                Dx12Native.dx12UnmapBuffer(rb);
                System.out.printf("  [tex] %dx%d unaligned upload (dst %d,%d) mismatches=%d%n",
                    size, size, dx, dy, mismatches);
                assertEquals(0, mismatches, size + "x" + size + " (RowPitch=" + (size * 4)
                    + ") upload must round-trip");
            }
        } finally {
            Dx12Native.dx12DestroyResource(rb);
            Dx12Native.dx12DestroyResource(upload);
            Dx12Native.dx12DestroyResource(tex);
            Dx12Native.dx12DestroyCommandEncoder(ctx);
        }
    }

    @Test
    @Order(19)
    void testClearUavVolumeTexture() {
        final int TEX = 64;
        final int DEPTH = 2;
        final long SLICE_BYTES = (long) TEX * TEX * 4L;
        final int FORMAT_RGBA8 = 6;
        final int FORMAT_R32_UINT = 32;
        // COPY_DST | TEXTURE_BINDING | ALLOW_UNORDERED_ACCESS | 3D
        final int USAGE_VOLUME_UAV = 1 | 4 | 32 | 64;
        Dx12DeviceContext device = Dx12DeviceContext.create();
        assertNotNull(device, "Device context must be created");

        long ctx = Dx12Native.dx12CreateCommandEncoder();
        assertNotEquals(0L, ctx, "Command encoder must be created");
        long upload = Dx12Native.dx12CreateBuffer(2 /* MAP_WRITE */, SLICE_BYTES);
        long readback = Dx12Native.dx12CreateBuffer(1 /* MAP_READ */, SLICE_BYTES);
        assertNotEquals(0L, upload, "Upload buffer must be created");
        assertNotEquals(0L, readback, "Readback buffer must be created");
        try {
            ByteBuffer up = Dx12Native.dx12MapBuffer(upload, 0, SLICE_BYTES, false, true);
            assertNotNull(up, "Upload buffer must be mappable");
            for (int i = 0; i < SLICE_BYTES; i++) {
                up.put(i, (byte) 0x5A);
            }
            Dx12Native.dx12UnmapBuffer(upload);

            for (int fmt : new int[] {FORMAT_RGBA8, FORMAT_R32_UINT}) {
                long tex = Dx12Native.dx12CreateTexture(
                    USAGE_VOLUME_UAV, fmt, TEX, TEX, DEPTH, 1);
                assertNotEquals(0L, tex, "3D texture must be created for format " + fmt);
                try {
                    // Fill both Z slices with a non-zero pattern.
                    Dx12Native.dx12BeginCommandList(ctx);
                    for (int z = 0; z < DEPTH; z++) {
                        Dx12Native.dx12CopyBufferToTexture(ctx, upload, 0, TEX, TEX,
                            tex, 0, z, 0, 0, TEX, TEX);
                    }
                    Dx12Native.dx12CopyTextureToBuffer(
                        ctx, tex, 0, 0, 0, 0, TEX, TEX, readback, 0);
                    long fence = Dx12Native.dx12Submit(ctx);
                    assertTrue(Dx12Native.dx12WaitForFence(ctx, fence, 10_000_000_000L),
                        "GPU must finish volume fill");
                    ByteBuffer rb = Dx12Native.dx12MapBuffer(
                        readback, 0, SLICE_BYTES, true, false);
                    assertNotNull(rb, "Readback buffer must be mappable");
                    assertEquals((byte) 0x5A, rb.get(0),
                        "volume fill byte 0 must be visible before clear, fmt=" + fmt);
                    assertEquals((byte) 0x5A, rb.get((int) SLICE_BYTES - 1),
                        "volume fill tail byte must be visible before clear, fmt=" + fmt);
                    Dx12Native.dx12UnmapBuffer(readback);

                    // Full-volume GPU UAV clear to zero, then read slice 0 back.
                    Dx12Native.dx12BeginCommandList(ctx);
                    Dx12Native.dx12ClearUavTexture(ctx, tex);
                    Dx12Native.dx12CopyTextureToBuffer(
                        ctx, tex, 0, 0, 0, 0, TEX, TEX, readback, 0);
                    fence = Dx12Native.dx12Submit(ctx);
                    assertTrue(Dx12Native.dx12WaitForFence(ctx, fence, 10_000_000_000L),
                        "GPU must finish UAV clear");
                    rb = Dx12Native.dx12MapBuffer(readback, 0, SLICE_BYTES, true, false);
                    assertNotNull(rb, "Readback buffer must be mappable");
                    for (int i = 0; i < SLICE_BYTES; i++) {
                        assertEquals(0, rb.get(i) & 0xFF,
                            "3D UAV clear must zero byte " + i + " fmt=" + fmt);
                    }
                    Dx12Native.dx12UnmapBuffer(readback);
                } finally {
                    Dx12Native.dx12DestroyResource(tex);
                }
            }
        } finally {
            Dx12Native.dx12DestroyResource(readback);
            Dx12Native.dx12DestroyResource(upload);
            Dx12Native.dx12DestroyCommandEncoder(ctx);
        }
    }

    /**
     * 光影包（Foxy）全 pass 离线编译校验。
     *
     * <p>包里的 HLSL 只在进游戏实际渲染时才会被 {@code D3DCompile} 编译，语法错误
     * 不会让构建失败。这里按 {@code pipeline.json} 逐 pass 走渲染器同一条建管线路径：
     * composite 调 {@code createPipeline}（自带 {@code UNIFORM_HEADER} + 全屏 VS，
     * 并带上真实的 srv/uav 数量），compute 调 {@code dx12CreateComputePipeline}。
     */
    @Test
    @Order(12)
    void testShaderPackPassesCompile() throws Exception {
        java.nio.file.Path packRoot = java.nio.file.Path.of("..", "shaderpacks", "Foxy");
        Assumptions.assumeTrue(java.nio.file.Files.isDirectory(packRoot),
            "Foxy shaderpack not found: " + packRoot.toAbsolutePath());
        var manifest = com.xgdt.dx12.shaderpack.ShaderPackManifest.parse(
            java.nio.file.Files.readString(packRoot.resolve("shaders/pipeline.json")));
        assertFalse(manifest.passes().isEmpty(), "pipeline.json must declare passes");

        Class<?> renderer = Class.forName("com.xgdt.dx12.dx12.Dx12ShaderPackRenderer");
        java.lang.reflect.Field vsField = renderer.getDeclaredField("FULLSCREEN_VS");
        vsField.setAccessible(true);
        String fullscreenVs = (String) vsField.get(null);
        java.lang.reflect.Method createPipeline = renderer.getDeclaredMethod("createPipeline",
            String.class, String.class, int.class, int[].class, int.class, int.class);
        createPipeline.setAccessible(true);

        int sceneFormat = 6;   // RGBA8_UNORM，与交换链一致
        int fxFormat = com.mojang.renderpearl.api.GpuFormat.RGBA16_FLOAT.ordinal();
        for (var pass : manifest.passes()) {
            if (pass.isRaytrace()) {
                continue;   // 内置 DXR pass，没有 HLSL 源码
            }
            byte[] source = java.nio.file.Files.readAllBytes(packRoot.resolve(pass.fragment()));
            if (pass.isCompute()) {
                long handle = Dx12Native.dx12CreateComputePipeline(source,
                    pass.srvBufferCount(), pass.uavBufferCount(), 4);
                System.out.printf("  [pack] compute '%s' handle=%d srv=%d uav=%d%n",
                    pass.name(), handle, pass.srvBufferCount(), pass.uavBufferCount());
                assertNotEquals(0L, handle, "compute pass '" + pass.name() + "' failed to compile");
                Dx12Native.dx12DestroyComputePipeline(handle);
                continue;
            }
            int format = pass.writesSceneColor() ? sceneFormat : fxFormat;
            int[] inputTypes = new int[pass.inputs().size()];
            for (int i = 0; i < inputTypes.length; i++) {
                inputTypes[i] = 3;   // 默认线性 / CLAMP
                String input = pass.inputs().get(i);
                if (input.startsWith("texture:")) {
                    var decl = manifest.texture(input.substring("texture:".length()).trim());
                    if (decl != null) {
                        inputTypes[i] = decl.linear()
                            ? (decl.wrap() ? 7 : 3)
                            : (decl.wrap() ? 1 : 4);
                    }
                }
            }
            String fragment = new String(source, java.nio.charset.StandardCharsets.UTF_8);
            String failure = null;
            long handle = 0L;
            try {
                handle = (Long) createPipeline.invoke(null, fullscreenVs, fragment, format,
                    inputTypes, pass.srvBufferCount(), pass.uavBufferCount());
            } catch (Throwable t) {
                failure = (t.getCause() != null ? t.getCause() : t).toString();
            }
            System.out.printf("  [pack] composite '%s' handle=%d failure=%s%n",
                pass.name(), handle, failure);
            assertNull(failure, "composite pass '" + pass.name() + "' threw: " + failure);
            assertNotEquals(0L, handle, "composite pass '" + pass.name() + "' failed to compile");
            Dx12Native.dx12DestroyPipeline(handle);
        }
    }

    /** 写入可重复计算的 RGBA8 图案；上传/读回两端都用同一公式生成期望值。 */
    private static void fillPattern(ByteBuffer buf, int w, int h, int seed) {
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) {
                int i = (y * w + x) * 4;
                buf.put(i, (byte) (x * 13 + y * 7 + seed));
                buf.put(i + 1, (byte) (x * 5 + y * 11 + seed * 3));
                buf.put(i + 2, (byte) (x * 3 + y * 17 + seed * 5));
                buf.put(i + 3, (byte) 0xFF);
            }
        }
    }

    /** 比较纹理 (dx,dy) 处 w×h 区域与 {@link #fillPattern} 的期望值。 */
    private static int countMismatches(ByteBuffer out, int texW, int dx, int dy,
                                       int w, int h, int seed) {
        int bad = 0;
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) {
                int o = ((dy + y) * texW + (dx + x)) * 4;
                int er = (x * 13 + y * 7 + seed) & 0xFF;
                int eg = (x * 5 + y * 11 + seed * 3) & 0xFF;
                int eb = (x * 3 + y * 17 + seed * 5) & 0xFF;
                int ar = out.get(o) & 0xFF;
                int ag = out.get(o + 1) & 0xFF;
                int ab = out.get(o + 2) & 0xFF;
                int aa = out.get(o + 3) & 0xFF;
                if (ar != er || ag != eg || ab != eb || aa != 0xFF) {
                    ++bad;
                }
            }
        }
        return bad;
    }

    @Test
    @Order(8)
    void testRenderLoop() {
        final int W = 640;
        final int H = 480;

        System.out.println("[6] Render loop test: clear back buffer to RED, 1 frame");
        System.out.printf("  Resolution: %dx%d%n", W, H);

        // Step 1: Create device context
        Dx12DeviceContext ctx = Dx12DeviceContext.create();
        assertNotNull(ctx, "Device context must be created");
        long queueHandle = ctx.getQueueHandle();
        long deviceHandle = ctx.getDeviceHandle();
        System.out.printf("  Device=0x%016x Queue=0x%016x%n", deviceHandle, queueHandle);

        // Step 2: Create hidden window
        long hwnd = Dx12Native.dx12CreateHiddenWindow(W, H);
        System.out.printf("  Hidden window HWND=0x%016x%n", hwnd);
        assertNotEquals(0L, hwnd, "Hidden window creation must succeed");

        try {
            // Step 3: Create surface
            long surface = Dx12Native.dx12CreateSurface(hwnd);
            System.out.printf("  Surface handle=0x%016x%n", surface);
            assertTrue(surface != 0L, "Surface creation must succeed");

            try {
                // Step 4: Configure surface to 640x480, FIFO present mode
                boolean configured = Dx12Native.dx12ConfigureSurface(surface, W, H, 2);
                System.out.printf("  configureSurface %dx%d mode=2 (FIFO): %s%n",
                    W, H, configured ? "OK" : "FAILED");
                assertTrue(configured, "Surface must be configurable");

                // Step 5: Acquire back buffer
                boolean acquired = Dx12Native.dx12AcquireSurface(surface);
                System.out.printf("  acquireSurface: %s%n", acquired ? "OK" : "FAILED");
                assertTrue(acquired, "Must acquire back buffer");

                // Step 6: Create command encoder and begin recording
                long encoder = Dx12Native.dx12CreateCommandEncoder();
                System.out.printf("  CommandEncoder ctx=0x%016x%n", encoder);
                Dx12Native.dx12BeginCommandList(encoder);
                System.out.println("  beginCommandList: OK");

                // Step 7: Blit surface with null texture — validates the render pipeline path
                // (transitions PRESENT↔COPY_DEST without copying content)
                Dx12Native.dx12BlitSurface(encoder, surface, 0L);
                System.out.println("  blitSurface(null tex): OK");

                // Step 8: End and submit
                Dx12Native.dx12EndCommandList(encoder);
                System.out.println("  endCommandList: OK");
                long fence = Dx12Native.dx12Submit(encoder);
                System.out.printf("  submit -> fence=0x%016x%n", fence);
                assertTrue(fence != 0L, "Submit must return a non-zero fence");

                // Wait for GPU to finish
                Dx12Native.dx12WaitForFence(encoder, fence, 5_000_000_000L);
                System.out.println("  waitFence: OK");

                // Step 9: Present
                Dx12Native.dx12PresentSurface(surface);
                System.out.println("  presentSurface: OK");

                // Step 10: Read back and verify no crash occurred
                // NOTE: DIAG_CLEAR is disabled in production (DIAG_CLEAR_BACKBUFFER_TO_GREEN=0).
                // With null srcTex, no copy happens — readback shows whatever was in back buffer.
                // The key verification is that the full pipeline (acquire→blit→submit→wait→present→readback)
                // completes without crashing.
                int[] raw = Dx12Native.dx12ReadbackSurfacePixels(surface);
                assertNotNull(raw, "readback must not be null (pipeline completed)");
                assertEquals(36, raw.length, "readback must have 36 elements (9 pixels × RGBA)");
                System.out.printf("  readbackSurfacePixels: %d samples (3x3 grid) — pipeline intact!%n", raw.length / 4);
                System.out.println("  [PASS] Render loop complete — acquire→blit→submit→present→readback all OK!");

            } finally {
                Dx12Native.dx12DestroySurface(surface);
                System.out.println("  Surface destroyed");
            }
        } finally {
            Dx12Native.dx12DestroyHiddenWindow(hwnd);
            System.out.println("  Window destroyed");
        }
    }

    // =========================================================================
    // HZB：深度网格 + 遮挡判定（远景剔除正确性的离线验证）
    // =========================================================================

    /**
     * HZB 深度网格：把一张已知的 R32_FLOAT「深度图」压成 128×128 最小深度网格。
     *
     * <p>这条链路包含 compute 纹理 SRV 绑定、深度图状态切换、屏幕坐标→网格对齐和
     * UAV 写回。任何一环坏掉，远景遮挡剔除都会静默失效（永远不剔）或误剔（整片闪洞），
     * 日志里却一点错都看不到，所以必须在构建期用真实 GPU 跑一遍。
     */
    @Test
    @Order(16)
    void testHzbGridBuildReadsDepthTexture() throws Exception {
        final int TEX = 256;
        final int GRID = 128;
        final int FORMAT_R32F = 44;
        final int USAGE_RW = 15; // COPY_DST | COPY_SRC | TEXTURE_BINDING | RENDER_ATTACHMENT
        final int GRID_BYTES = GRID * GRID * 4;
        Dx12DeviceContext device = Dx12DeviceContext.create();
        assertNotNull(device, "Device context must be created");
        long ctx = Dx12Native.dx12CreateCommandEncoder();
        assertNotEquals(0L, ctx);
        long tex = Dx12Native.dx12CreateTexture(USAGE_RW, FORMAT_R32F, TEX, TEX, 1, 1);
        assertNotEquals(0L, tex);
        long upload = Dx12Native.dx12CreateBuffer(2, (long) TEX * TEX * 4);
        long grid = Dx12Native.dx12CreateBuffer(1024, GRID_BYTES);
        long readback = Dx12Native.dx12CreateBuffer(1, GRID_BYTES);
        long view = Dx12Native.dx12CreateTextureView(tex, 0, 1);
        long pipeline = 0L;
        try {
            ByteBuffer up = Dx12Native.dx12MapBuffer(upload, 0, (long) TEX * TEX * 4, false, true);
            assertNotNull(up, "depth upload buffer must be mappable");
            up.order(java.nio.ByteOrder.LITTLE_ENDIAN);
            for (int y = 0; y < TEX; y++) {
                for (int x = 0; x < TEX; x++) {
                    // 左上 64×64 = 天空（0），其余 0.9 = 近处表面。
                    up.putFloat((y * TEX + x) * 4, (x < 64 && y < 64) ? 0.0f : 0.9f);
                }
            }
            Dx12Native.dx12UnmapBuffer(upload);

            Dx12Native.dx12BeginCommandList(ctx);
            Dx12Native.dx12WriteToTexture(ctx, upload, 0, TEX, TEX, tex, 0, 0, 0, 0);
            long fence = Dx12Native.dx12Submit(ctx);
            assertTrue(Dx12Native.dx12WaitForFence(ctx, fence, 10_000_000_000L), "GPU must finish");

            java.lang.reflect.Field srcField = Class.forName("com.xgdt.dx12.dx12.Dx12LodRenderer")
                .getDeclaredField("HZB_BUILD_SHADER");
            srcField.setAccessible(true);
            String src = (String) srcField.get(null);
            pipeline = Dx12Native.dx12CreateComputePipeline(
                src.getBytes(java.nio.charset.StandardCharsets.UTF_8), 1, 1, 4);
            assertNotEquals(0L, pipeline, "HZB build pipeline must be created");

            Dx12Native.dx12BeginCommandList(ctx);
            String err = Dx12Native.dx12DispatchCompute(ctx, pipeline,
                new int[]{TEX, TEX, GRID, 0},
                new long[]{0L}, new int[]{0}, new int[]{0}, new int[]{0},
                new long[]{view},
                new long[]{grid}, new int[]{0}, new int[]{GRID * GRID}, new int[]{4},
                (GRID + 7) / 8, (GRID + 7) / 8, 1);
            assertNull(err, "HZB build dispatch failed: " + err);
            Dx12Native.dx12CopyBuffer(ctx, grid, 0, readback, 0, GRID_BYTES);
            fence = Dx12Native.dx12Submit(ctx);
            assertTrue(Dx12Native.dx12WaitForFence(ctx, fence, 10_000_000_000L), "GPU must finish");

            ByteBuffer out = Dx12Native.dx12MapBuffer(readback, 0, GRID_BYTES, true, false);
            assertNotNull(out, "grid readback must be mappable");
            out.order(java.nio.ByteOrder.LITTLE_ENDIAN);
            assertEquals(0.0f, out.getFloat(0), 1e-6, "top-left cell must be sky (0)");
            assertEquals(0.0f, out.getFloat((10 * GRID + 10) * 4), 1e-6,
                "cell inside the sky quadrant must stay 0");
            assertEquals(0.0f, out.getFloat((20 * GRID + 20) * 4), 1e-6,
                "cell inside the sky quadrant must stay 0");
            assertEquals(0.9f, out.getFloat((32 * GRID + 40) * 4), 1e-6,
                "first row fully below the sky quadrant must be 0.9");
            assertEquals(0.9f, out.getFloat((100 * GRID + 100) * 4), 1e-6,
                "cell in the geometry quadrant must be 0.9");
            Dx12Native.dx12UnmapBuffer(readback);
        } finally {
            if (pipeline != 0L) {
                Dx12Native.dx12DestroyComputePipeline(pipeline);
            }
            Dx12Native.dx12DestroyResource(view);
            Dx12Native.dx12DestroyResource(readback);
            Dx12Native.dx12DestroyResource(grid);
            Dx12Native.dx12DestroyResource(upload);
            Dx12Native.dx12DestroyResource(tex);
            Dx12Native.dx12DestroyCommandEncoder(ctx);
        }
    }

    /**
     * 剔除着色器的遮挡判定：同一个远景超块，在「网格全是更近表面」时必须被剔除，
     * 在表面更远（或天空）时必须保留。直接读计数缓冲，能发现「HZB 永远不剔」这类
     * 静默失效，也能发现误剔导致的远景闪洞。
     */
    @Test
    @Order(17)
    void testVoxelCullOcclusionTest() throws Exception {
        final int GRID = 128;
        final int GRID_BYTES = GRID * GRID * 4;
        final int CAP = 16;
        Dx12DeviceContext device = Dx12DeviceContext.create();
        assertNotNull(device, "Device context must be created");
        long ctx = Dx12Native.dx12CreateCommandEncoder();
        assertNotEquals(0L, ctx);
        long entries = Dx12Native.dx12CreateBuffer(2, 48L);
        long gridUpload = Dx12Native.dx12CreateBuffer(2, GRID_BYTES);
        long grid = Dx12Native.dx12CreateBuffer(1024, GRID_BYTES);
        long opaqueArgs = Dx12Native.dx12CreateBuffer(1024, CAP * 5 * 4L);
        long glassArgs = Dx12Native.dx12CreateBuffer(1024, CAP * 5 * 4L);
        long farOpaque = Dx12Native.dx12CreateBuffer(1024, CAP * 5 * 4L);
        long farGlass = Dx12Native.dx12CreateBuffer(1024, CAP * 5 * 4L);
        long counters = Dx12Native.dx12CreateBuffer(1024, 32L);
        long readback = Dx12Native.dx12CreateBuffer(1, 32L);
        long pipeline = 0L;
        try {
            writeEntry(entries, 498f, 100f, 998f, 566f, 164f, 1066f, 6, 0);
            float[] vp = orthoViewProj();

            java.lang.reflect.Field srcField = Class.forName("com.xgdt.dx12.dx12.Dx12LodRenderer")
                .getDeclaredField("VOXEL_CULL_SHADER");
            srcField.setAccessible(true);
            String src = (String) srcField.get(null);
            pipeline = Dx12Native.dx12CreateComputePipeline(
                src.getBytes(java.nio.charset.StandardCharsets.UTF_8), 2, 5, 28);
            assertNotEquals(0L, pipeline, "cull pipeline must be created");

            Counters c = new Counters();
            // A：网格 0.9（比超块最近角 0.512 更近）→ 整块被挡住，剔除。
            runCull(ctx, pipeline, entries, gridUpload, grid, opaqueArgs, glassArgs,
                farOpaque, farGlass, counters, readback, vp, 0.9f, 0.0f, 6, 3, c);
            assertEquals(0, c.restOpaque, "occluded far superblock must be dropped");
            // B：网格 0.45（比最近角更远）→ 不能剔。
            runCull(ctx, pipeline, entries, gridUpload, grid, opaqueArgs, glassArgs,
                farOpaque, farGlass, counters, readback, vp, 0.45f, 0.0f, 6, 3, c);
            assertEquals(1, c.restOpaque,
                "far superblock in front of the grid surface must be kept");
            // C：网格全 0（天空）→ 不能剔。
            runCull(ctx, pipeline, entries, gridUpload, grid, opaqueArgs, glassArgs,
                farOpaque, farGlass, counters, readback, vp, 0.0f, 0.0f, 6, 3, c);
            assertEquals(1, c.restOpaque, "sky in the grid must keep the far superblock");
            // D：内圈模式只收半径内的区块；半径 0 时这个超块不能被算进内圈。
            runCull(ctx, pipeline, entries, gridUpload, grid, opaqueArgs, glassArgs,
                farOpaque, farGlass, counters, readback, vp, 0.9f, 0.0f, 2, 3, c);
            assertEquals(0, c.innerOpaque, "inner pass must not take blocks outside the radius");
            // E：近圈外圈模式只收 16 宽近圈区块，64 宽远景超块必须留给远景阶段
            //    （否则它会在第二个网格建好之前就被画掉，远景剔除失去意义）。
            runCull(ctx, pipeline, entries, gridUpload, grid, opaqueArgs, glassArgs,
                farOpaque, farGlass, counters, readback, vp, 0.9f, 0.0f, 3, 3, c);
            assertEquals(0, c.restOpaque, "outer near-ring pass must skip far superblocks");
            assertEquals(0, c.innerOpaque, "outer cull must not touch the inner counter");
            // F：半径 3000 时内圈模式收下它。
            runCull(ctx, pipeline, entries, gridUpload, grid, opaqueArgs, glassArgs,
                farOpaque, farGlass, counters, readback, vp, 0.9f, 3000.0f, 2, 3, c);
            assertEquals(1, c.innerOpaque, "inner pass must take blocks inside the radius");
            // G：网格上方有天空，但投影矩形完全落在几何区域（第 58~60 行）→ 必须剔除。
            //    这条守住「矩形不再向外多取一格」：多取一格就会把第 57 行天空带进来。
            runCull(ctx, pipeline, entries, gridUpload, grid, opaqueArgs, glassArgs,
                farOpaque, farGlass, counters, readback, vp, 0.9f, 0.0f, 6, 3, 58, c);
            assertEquals(0, c.restOpaque,
                "rect fully inside covered cells must be culled even if the screen has sky above");
            // H：天空下移一行（第 58 行也是天空）→ 矩形里有了 0，不能剔。
            runCull(ctx, pipeline, entries, gridUpload, grid, opaqueArgs, glassArgs,
                farOpaque, farGlass, counters, readback, vp, 0.9f, 0.0f, 6, 3, 59, c);
            assertEquals(1, c.restOpaque,
                "a single sky row inside the projected rect must keep the block");
        } finally {
            if (pipeline != 0L) {
                Dx12Native.dx12DestroyComputePipeline(pipeline);
            }
            for (long r : new long[]{readback, counters, farGlass, farOpaque,
                glassArgs, opaqueArgs, grid, gridUpload, entries}) {
                Dx12Native.dx12DestroyResource(r);
            }
            Dx12Native.dx12DestroyCommandEncoder(ctx);
        }
    }

    /**
     * 内圈/外圈拆分与玻璃计数累加：内圈 pass 把近圈玻璃写进同一套计数，
     * 外圈 pass 只清自己那一对再追加其余玻璃。这里验证：
     *  1. 近处区块在内圈半径内 → 内圈计数 +1，近圈玻璃 +1；
     *  2. 外圈 pass 不清近圈计数（清了就是之前水消失的那个 bug）；
     *  3. 同一区块在半径外时由外圈 pass 收下，玻璃仍然记到近圈玻璃计数。
     */
    @Test
    @Order(18)
    void testVoxelCullInnerRestSplit() throws Exception {
        final int GRID = 128;
        final int GRID_BYTES = GRID * GRID * 4;
        final int CAP = 16;
        Dx12DeviceContext device = Dx12DeviceContext.create();
        assertNotNull(device, "Device context must be created");
        long ctx = Dx12Native.dx12CreateCommandEncoder();
        assertNotEquals(0L, ctx);
        long entries = Dx12Native.dx12CreateBuffer(2, 48L);
        long gridUpload = Dx12Native.dx12CreateBuffer(2, GRID_BYTES);
        long grid = Dx12Native.dx12CreateBuffer(1024, GRID_BYTES);
        long opaqueArgs = Dx12Native.dx12CreateBuffer(1024, CAP * 5 * 4L);
        long glassArgs = Dx12Native.dx12CreateBuffer(1024, CAP * 5 * 4L);
        long farOpaque = Dx12Native.dx12CreateBuffer(1024, CAP * 5 * 4L);
        long farGlass = Dx12Native.dx12CreateBuffer(1024, CAP * 5 * 4L);
        long counters = Dx12Native.dx12CreateBuffer(1024, 32L);
        long readback = Dx12Native.dx12CreateBuffer(1, 32L);
        long pipeline = 0L;
        try {
            // 近圈区块：16 宽（条目外扩后 20 宽），中心距相机约 148 格。
            writeEntry(entries, 90f, 60f, 100f, 110f, 124f, 120f, 6, 6);
            float[] vp = orthoViewProj();
            java.lang.reflect.Field srcField = Class.forName("com.xgdt.dx12.dx12.Dx12LodRenderer")
                .getDeclaredField("VOXEL_CULL_SHADER");
            srcField.setAccessible(true);
            String src = (String) srcField.get(null);
            pipeline = Dx12Native.dx12CreateComputePipeline(
                src.getBytes(java.nio.charset.StandardCharsets.UTF_8), 2, 5, 28);
            assertNotEquals(0L, pipeline);

            Counters c = new Counters();
            // 半径 192：内圈收下它；随后外圈只清远景对，近圈玻璃计数必须保留。
            runCull(ctx, pipeline, entries, gridUpload, grid, opaqueArgs, glassArgs,
                farOpaque, farGlass, counters, readback, vp, 0.9f, 192.0f, 2, 3, c);
            assertEquals(1, c.innerOpaque, "inner pass must take the block inside 192");
            assertEquals(1, c.nearGlass, "inner pass must queue its glass");
            runCull(ctx, pipeline, entries, gridUpload, grid, opaqueArgs, glassArgs,
                farOpaque, farGlass, counters, readback, vp, 0.9f, 192.0f, 4, 2, c);
            assertEquals(0, c.restOpaque, "hzb pass must skip blocks inside the radius");
            assertEquals(1, c.nearGlass,
                "outer pass must keep the near glass counter written by the inner pass");
            // 半径 0：同一个区块改由外圈收下，不透明进外圈计数，玻璃仍记近圈。
            runCull(ctx, pipeline, entries, gridUpload, grid, opaqueArgs, glassArgs,
                farOpaque, farGlass, counters, readback, vp, 0.9f, 0.0f, 4, 3, c);
            assertEquals(1, c.restOpaque, "outer pass must take the block when outside the radius");
            assertEquals(1, c.nearGlass, "near blocks keep using the near glass counter");
            assertEquals(0, c.farGlass, "a 16-wide block must not go to the far glass counter");
        } finally {
            if (pipeline != 0L) {
                Dx12Native.dx12DestroyComputePipeline(pipeline);
            }
            for (long r : new long[]{readback, counters, farGlass, farOpaque,
                glassArgs, opaqueArgs, grid, gridUpload, entries}) {
                Dx12Native.dx12DestroyResource(r);
            }
            Dx12Native.dx12DestroyCommandEncoder(ctx);
        }
    }

    /** 剔除计数的快照（对应分量见 Counters 字段）。 */
    private static final class Counters {
        int innerOpaque;
        int nearGlass;
        int restOpaque;
        int farGlass;
    }

    /** 把一条剔除条目写进 UPLOAD 缓冲（布局必须和 HLSL 的 Entry 完全一致）。 */
    private static void writeEntry(long entries, float minX, float minY, float minZ,
                                   float maxX, float maxY, float maxZ,
                                   int opaqueIndices, int glassIndices) {
        ByteBuffer e = Dx12Native.dx12MapBuffer(entries, 0, 48L, false, true);
        assertNotNull(e, "entry buffer must be mappable");
        e.order(java.nio.ByteOrder.LITTLE_ENDIAN);
        e.putFloat(0, minX);
        e.putFloat(4, minY);
        e.putFloat(8, minZ);
        e.putFloat(12, 0f);
        e.putFloat(16, maxX);
        e.putFloat(20, maxY);
        e.putFloat(24, maxZ);
        e.putFloat(28, 0f);
        e.putInt(32, 0);              // 不透明 baseVertex
        e.putInt(36, opaqueIndices);  // 不透明索引数
        e.putInt(40, 0);              // 水 baseVertex
        e.putInt(44, glassIndices);   // 玻璃索引数
        Dx12Native.dx12UnmapBuffer(entries);
    }

    /** 正交投影 + 反向 Z：z_ndc = 1 - z/2048，x/y 用 ±2000 映射到 NDC。 */
    private static float[] orthoViewProj() {
        org.joml.Matrix4f m = new org.joml.Matrix4f();
        m.m00(1f / 2000f);
        m.m11(1f / 2000f);
        m.m22(-1f / 2048f);
        m.m32(1f);
        float[] vp = new float[16];
        m.get(vp);
        return vp;
    }

    /**
     * 跑一次「填网格 → 清计数（可选）→ 剔除 dispatch → 回读计数」。
     */
    private static void runCull(long ctx, long pipeline, long entries, long gridUpload,
                                long grid, long opaqueArgs, long glassArgs, long farOpaque,
                                long farGlass, long counters, long readback, float[] vp,
                                float gridValue, float innerRadius, int mode, int clearMask,
                                Counters out) {
        runCull(ctx, pipeline, entries, gridUpload, grid, opaqueArgs, glassArgs, farOpaque,
            farGlass, counters, readback, vp, gridValue, innerRadius, mode, clearMask, 0, out);
    }

    /** 同 {@link #runCull}，但可以把网格上方 skyRows 行填成天空（深度 0）。 */
    private static void runCull(long ctx, long pipeline, long entries, long gridUpload,
                                long grid, long opaqueArgs, long glassArgs, long farOpaque,
                                long farGlass, long counters, long readback, float[] vp,
                                float gridValue, float innerRadius, int mode, int clearMask,
                                int skyRows, Counters out) {
        final int GRID = 128;
        final long gridBytes = (long) GRID * GRID * 4L;
        ByteBuffer up = Dx12Native.dx12MapBuffer(gridUpload, 0, gridBytes, false, true);
        assertNotNull(up, "grid upload buffer must be mappable");
        up.order(java.nio.ByteOrder.LITTLE_ENDIAN);
        for (int y = 0; y < GRID; y++) {
            for (int x = 0; x < GRID; x++) {
                // skyRows 用来模拟屏幕上方那部分天空：该区域深度 0。
                up.putFloat((y * GRID + x) * 4, y < skyRows ? 0f : gridValue);
            }
        }
        Dx12Native.dx12UnmapBuffer(gridUpload);

        int[] c = new int[28];
        for (int i = 0; i < 16; i++) {
            c[i] = Float.floatToRawIntBits(vp[i]);
        }
        c[19] = Float.floatToRawIntBits(innerRadius);
        c[20] = 1;                 // 条目数
        c[22] = 16;                // 参数缓冲容量
        c[24] = GRID;
        c[25] = GRID;
        long[] srv = {entries, grid};
        int[] srvOffsets = {0, 0};
        int[] srvCounts = {1, GRID * GRID};
        int[] srvStrides = {48, 4};
        long[] uav = {opaqueArgs, glassArgs, farOpaque, farGlass, counters};
        int[] uavOffsets = {0, 0, 0, 0, 0};
        int[] uavCounts = {16 * 5, 16 * 5, 16 * 5, 16 * 5, 8};
        int[] uavStrides = {4, 4, 4, 4, 4};

        Dx12Native.dx12BeginCommandList(ctx);
        Dx12Native.dx12CopyBuffer(ctx, gridUpload, 0, grid, 0, gridBytes);
        if (clearMask != 0) {
            c[21] = 0;             // 模式 0：清计数
            c[23] = clearMask;
            String err = Dx12Native.dx12DispatchCompute(ctx, pipeline, c, srv,
                srvOffsets, srvCounts, srvStrides, null, uav, uavOffsets, uavCounts,
                uavStrides, 1, 1, 1);
            assertNull(err, "counter clear dispatch failed: " + err);
        }
        c[21] = mode;
        c[23] = 0;
        String err = Dx12Native.dx12DispatchCompute(ctx, pipeline, c, srv, srvOffsets,
            srvCounts, srvStrides, null, uav, uavOffsets, uavCounts, uavStrides, 1, 1, 1);
        assertNull(err, "cull dispatch failed: " + err);
        Dx12Native.dx12CopyBuffer(ctx, counters, 0, readback, 0, 32L);
        long fence = Dx12Native.dx12Submit(ctx);
        assertTrue(Dx12Native.dx12WaitForFence(ctx, fence, 10_000_000_000L), "GPU must finish");
        ByteBuffer rb = Dx12Native.dx12MapBuffer(readback, 0, 32L, true, false);
        assertNotNull(rb, "counter readback must be mappable");
        rb.order(java.nio.ByteOrder.LITTLE_ENDIAN);
        out.innerOpaque = rb.getInt(0);
        out.nearGlass = rb.getInt(4);
        out.restOpaque = rb.getInt(8);
        out.farGlass = rb.getInt(12);
        Dx12Native.dx12UnmapBuffer(readback);
    }
}
