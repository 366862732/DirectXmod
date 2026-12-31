package com.xgdt.dx11.dx11;

import com.xgdt.dx11.BuildInfo;

import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.HexFormat;

/**
 * JNI bridge for {@code dx11_mc.dll}.
 *
 * <p>The DLL is intentionally separate from the existing {@code dx12_mc.dll}:
 * the D3D12 DLL imports {@code d3d12.dll} and therefore cannot be loaded on a
 * DirectX 10.1-only machine. This library imports only {@code d3d11.dll} and
 * {@code dxgi.dll}; {@code d3dcompiler_47.dll} is loaded dynamically at
 * runtime so a missing compiler DLL produces a clean probe error instead of a
 * DLL load failure.</p>
 *
 * <p>The DLL is extracted into {@code <gameDir>/dx11mod/}, matching the
 * D3D12 module's {@code dx12mod/} layout, so users can find and replace it.
 * If that directory is not writable, or the file is locked by another running
 * instance, a content-addressed copy under {@code %TEMP%/gl4dx11/} is used
 * instead.</p>
 *
 * <p>For development, {@code -Dgl4dx11.nativePath=C:\path\to\dx11_mc.dll}
 * bypasses JAR extraction and loads the given DLL directly.</p>
 */
public final class Dx11Native {
    /** Optional absolute path to a locally built dx11_mc.dll (development). */
    public static final String NATIVE_PATH_PROPERTY = "gl4dx11.nativePath";

    private static boolean loaded;
    private static String loadedFrom = "<not loaded>";
    private static String loadedBuildId = "<unknown>";

    static {
        loadNativeLibrary();
    }

    private Dx11Native() {
    }

    public static boolean isLoaded() {
        return loaded;
    }

    private static void loadNativeLibrary() {
        String override = System.getProperty(NATIVE_PATH_PROPERTY, "").trim();
        if (!override.isEmpty()) {
            Path overridePath = Path.of(override).toAbsolutePath();
            if (Files.isRegularFile(overridePath)) {
                try {
                    System.load(overridePath.toString());
                    loaded = true;
                    loadedFrom = overridePath.toString();
                    loadedBuildId = queryBuildId();
                    System.out.println(
                        "[dx11] Native library loaded from override: "
                            + overridePath + " (" + describeFile(overridePath)
                            + ", build=" + loadedBuildId + ")");
                    return;
                } catch (Throwable t) {
                    System.err.println("[dx11] Failed to load override " + overridePath + ": " + t);
                }
            } else {
                System.err.println("[dx11] Native override is not a file: " + overridePath);
            }
        }

        try {
            String libName = "dx11_mc.dll";

            try (InputStream in = Dx11Native.class.getResourceAsStream("/" + libName)) {
                if (in == null) {
                    System.err.println("[dx11] " + libName + " not found in JAR resources");
                    return;
                }
                Path dllPath = extractLibrary(in.readAllBytes(), libName);
                System.load(dllPath.toAbsolutePath().toString());
                loaded = true;
                loadedFrom = dllPath.toAbsolutePath().toString();
                loadedBuildId = queryBuildId();
                System.out.println(
                    "[dx11] Native library loaded from: "
                        + dllPath + " (" + describeFile(dllPath)
                        + ", build=" + loadedBuildId + ")");
            }
        } catch (Throwable t) {
            System.err.println("[dx11] Failed to load native library: " + t);
        }
    }

    /**
     * Writes the DLL next to the game, matching the D3D12 module's
     * {@code dx12mod/} layout. Falls back to a content-addressed temp copy if
     * the instance directory is not writable or the file is locked by another
     * running instance.
     *
     * <p>{@code -Dgl4dx11.nativeDir=<dir>} redirects the extraction; the test
     * tasks use it so a build never overwrites a developer's local DLL.</p>
     */
    private static Path extractLibrary(byte[] jarBytes, String libName) throws IOException {
        String overrideDir = System.getProperty("gl4dx11.nativeDir", "").trim();
        Path instanceDir = overrideDir.isEmpty()
            ? Path.of(System.getProperty("user.dir"), "dx11mod")
            : Path.of(overrideDir);
        try {
            return writeLibrary(instanceDir, jarBytes, libName);
        } catch (IOException e) {
            System.err.println(
                "[dx11] Could not write to " + instanceDir + " (" + e
                    + "); falling back to the temp directory.");
        }

        Path tempDir = Path.of(
            System.getProperty("java.io.tmpdir"), "gl4dx11", sha256Hex(jarBytes));
        return writeLibrary(tempDir, jarBytes, libName);
    }

    private static Path writeLibrary(Path dir, byte[] jarBytes, String libName) throws IOException {
        Files.createDirectories(dir);
        Path dllPath = dir.resolve(libName);

        boolean upToDate = false;
        if (Files.isRegularFile(dllPath)) {
            try {
                upToDate = Arrays.equals(jarBytes, Files.readAllBytes(dllPath));
            } catch (IOException ignored) {
                // Unreadable file: rewrite it below.
            }
        }
        if (!upToDate) {
            String previous = "";
            if (Files.isRegularFile(dllPath)) {
                try {
                    byte[] old = Files.readAllBytes(dllPath);
                    previous = "replacing " + old.length + " bytes (sha256 "
                        + sha256Hex(old).substring(0, 16) + "...), ";
                } catch (IOException ignored) {
                    previous = "replacing an unreadable file, ";
                }
            }
            // Write to a temporary file first so another process never sees a
            // partially written DLL at the shared path.
            Path temp = Files.createTempFile(dir, libName, ".tmp");
            try {
                Files.write(temp, jarBytes);
                try {
                    Files.move(
                        temp,
                        dllPath,
                        StandardCopyOption.REPLACE_EXISTING,
                        StandardCopyOption.ATOMIC_MOVE);
                } catch (AtomicMoveNotSupportedException e) {
                    Files.move(temp, dllPath, StandardCopyOption.REPLACE_EXISTING);
                }
            } finally {
                Files.deleteIfExists(temp);
            }
            System.out.println(
                "[dx11] Installed native library " + dllPath + " (" + previous
                    + jarBytes.length + " bytes, sha256 " + sha256Hex(jarBytes) + ")");
        }
        return dllPath;
    }

    /**
     * Reads the build id compiled into the loaded DLL.  Older DLLs do not
     * export the symbol; reporting that here keeps the load log useful while
     * {@link #verifyAbi()} turns it into an actionable startup error.
     */
    private static String queryBuildId() {
        try {
            String id = nativeBuildId();
            return id == null || id.isBlank() ? "<empty>" : id;
        } catch (Throwable t) {
            return "<missing nativeBuildId>";
        }
    }

    /** Size and modification time make a stale locally built DLL obvious. */
    private static String describeFile(Path path) {
        try {
            return Files.size(path) + " bytes, modified "
                + Files.getLastModifiedTime(path);
        } catch (IOException e) {
            return "metadata unavailable: " + e;
        }
    }

    private static String sha256Hex(byte[] bytes) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest(bytes));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is not available", e);
        }
    }

    /**
     * Creates a temporary D3D11 device, queries the adapter, and compiles
     * trivial SM4.0/SM4.1 shaders. No window is required.
     *
     * @return a string beginning with {@code OK} on success, otherwise
     *         {@code ERROR: ...}
     */
    public static native String dx11Probe();

    /**
     * Clamps the feature levels requested by both the probe and the persistent
     * device. Must be called before the first device is created. Passing a level
     * that the adapter does not support makes device creation fail instead of
     * selecting a lower level, which is what the FL10.x validation path wants.
     */
    public static native void nativeSetMaxFeatureLevel(int major, int minor);

    // -----------------------------------------------------------------------
    // Device / swapchain
    // -----------------------------------------------------------------------
    public static native long nativeCreateDevice(long hwnd);

    public static native void nativeDestroyDevice(long device);

    /** Returns {adapter, vendor, version, featureLevel, vendorId, deviceId, maxTextureSize}. */
    public static native String[] nativeGetDeviceInfo(long device);

    public static native boolean nativePresent(long device, int width, int height);

    public static native boolean nativeBlitToBackBuffer(long device, long texture);

    public static native String nativeGetPresentInfo(long device);

    public static native boolean nativeDumpTexture(long device, long texture, String path);

    public static native boolean nativeDumpBackBuffer(long device, String path);

    public static native void nativeSetVsync(long device, boolean vsync);

    /** Pushes combined GL stencil test state (D3D11 enum ordinals) to the device. */
    public static native void nativeSetStencilState(
        long device, boolean enabled, int func, int ref, int readMask, int writeMask,
        int fail, int zfail, int pass);

    // -----------------------------------------------------------------------
    // Textures
    // -----------------------------------------------------------------------
    public static native long nativeCreateTexture(
        long device, int usage, int format, int width, int height, int depthOrLayers, int mipLevels);

    /** Creates a real {@code ID3D11Texture3D}, not a 2D array. */
    public static native long nativeCreateTexture3D(
        long device, int usage, int format, int width, int height, int depth, int mipLevels);

    public static native long nativeCreateTextureView(long device, long texture, int baseMip, int mipLevels);

    /**
     * Replaces a live 2D texture's storage in place and rebuilds its texture
     * and view handles under the same native pointers, so open render passes
     * keep valid attachments.
     */
    public static native void nativeRedefineTexture(
        long texture, int format, int width, int height, int mipLevels);

    public static native void nativeDestroyTexture(long texture);

    public static native void nativeDestroyTextureView(long view);

    public static native String nativeDescribeTextureView(long view);

    public static native boolean nativeWriteToTexture(
        long texture, int mip, int layer, int x, int y, int width, int height, long address, int rowStride);

    public static native boolean nativeWriteToTexture3D(
        long texture, int mip, int x, int y, int z, int width, int height, int depth,
        long address, int rowStride, int depthPitch);

    /** Generates the full mip chain with the D3D11 hardware box filter. */
    public static native boolean nativeGenerateMips(long texture);

    public static native boolean nativeCopyTextureToBuffer(
        long texture, long buffer, long bufferOffset, int mip, int layer,
        int x, int y, int width, int height);

    public static native boolean nativeCopyTextureToTexture(
        long source, long destination, int mip, int srcX, int srcY, int dstX, int dstY, int width, int height);

    public static native boolean nativeClearColorTexture(long device, long texture, int argb);

    public static native boolean nativeClearDepthTexture(long device, long texture, double depth);

    /** Clears depth and/or stencil planes of a D24S8/combined depth-stencil texture. */
    public static native boolean nativeClearDepthStencilTexture(
        long device, long texture, boolean clearDepth, double depth, boolean clearStencil, int stencil);

    public static native boolean nativeClearColorAndDepthTexture(
        long device, long color, int argb, long depth, double depthValue);

    /** Clears attachment views directly; does not bind render targets or change context state. */
    public static native boolean nativeClearRenderPassViews(
        long device, long colorView, boolean clearColor, int clearColorValue,
        long depthView, boolean clearDepth, double clearDepthValue);

    public static native boolean nativeClearColorAndDepthTextureRegion(
        long device, long color, int argb, long depth, double depthValue,
        int x, int y, int width, int height);

    /**
     * GL-correct colour clear of one attachment view. The colour is passed as
     * floats so float/half-float targets keep full precision, {@code mask} is
     * a D3D11 colour-write bitmask, and {@code rect} is an optional GL
     * bottom-left rectangle (x, y, width, height).
     */
    public static native boolean nativeClearColorViewEx(
        long device, long view, float r, float g, float b, float a,
        boolean hasRect, int x, int y, int width, int height, int mask, boolean srgb);

    /**
     * GL-correct depth/stencil clear of one attachment view. Depth and stencil
     * writes honour the GL write masks; a masked or scissored clear falls back
     * to a fullscreen draw with SV_Depth and a REPLACE stencil op.
     */
    public static native boolean nativeClearDepthStencilViewEx(
        long device, long view, boolean clearDepth, float depth, boolean depthMask,
        boolean clearStencil, int stencil, int stencilWriteMask,
        boolean hasRect, int x, int y, int width, int height);

    // -----------------------------------------------------------------------
    // Buffers
    // -----------------------------------------------------------------------
    /**
     * Backend-only usage hint: keep a CPU copy of the buffer without claiming
     * a D3D11 binding class.
     *
     * <p>D3D11 constant buffers use an exclusive bind flag that cannot be
     * combined with vertex/index buffers, while a GL buffer object can be
     * bound to any target over its lifetime. The native uniform path reads
     * this CPU copy and copies it into the pipeline's own dynamic constant
     * buffer, so mixed-use storage only needs the shadow.</p>
     */
    public static final int USAGE_CPU_SHADOW = 1 << 9;
    /**
     * Native-only texture usage bit: request {@code D3D11_BIND_UNORDERED_ACCESS}
     * so the texture can be bound as a storage image. The compat layer sets it
     * only when the adapter reports a typed-UAV-capable format.
     */
    public static final int USAGE_STORAGE_IMAGE = 1 << 5;

    /** Bumped whenever the JNI surface changes incompatibly. */
    public static final int NATIVE_ABI_VERSION = 11;

    /** Native format ordinal of D3D11 D24_UNORM_S8_UINT (engine DEPTH32 targets). */
    public static final int NATIVE_FORMAT_DEPTH24S8 = 23;
    /** Native format ordinal of typeless R8G8B8A8 with sRGB views (GL sRGB). */
    public static final int NATIVE_FORMAT_SRGB8 = 24;

    public static native int nativeAbiVersion();

    /** Build id compiled into the DLL; compared with {@link BuildInfo#NATIVE_ID}. */
    public static native String nativeBuildId();

    /**
     * Runs the compact SPIRV-Tools optimization pipeline (all performance
     * passes except exhaustive entry-point inlining) on a SPIR-V module.
     *
     * @param spirv non-empty direct byte buffer, position 0, word aligned;
     *              the buffer is not modified
     * @return the optimized SPIR-V bytes in a new Java array
     * @throws IllegalStateException when SPIRV-Tools rejects the module
     */
    public static native byte[] nativeOptimizeSpirvCompact(ByteBuffer spirv);

    /**
     * Verifies that the loaded DLL speaks the ABI this jar expects and was
     * built from the same revision. An old DLL does not export
     * {@link #nativeAbiVersion()} or {@link #nativeBuildId()}; the raw
     * {@link UnsatisfiedLinkError} is converted into an actionable message.
     */
    public static void verifyAbi() {
        if (!loaded) {
            throw new IllegalStateException("dx11_mc.dll is not loaded");
        }
        try {
            int abi = nativeAbiVersion();
            if (abi != NATIVE_ABI_VERSION) {
                throw new IllegalStateException(
                    "dx11_mc.dll ABI " + abi + " does not match expected "
                        + NATIVE_ABI_VERSION + " (loaded from " + loadedFrom
                        + "); install the dx11_mc.dll from this build");
            }
        } catch (UnsatisfiedLinkError e) {
            throw new IllegalStateException(
                "dx11_mc.dll is out of date (missing nativeAbiVersion; loaded from "
                    + loadedFrom + "); install the dx11_mc.dll from this build", e);
        }
        String actual;
        try {
            actual = nativeBuildId();
        } catch (UnsatisfiedLinkError e) {
            throw new IllegalStateException(
                "dx11_mc.dll is out of date (missing nativeBuildId; loaded from "
                    + loadedFrom + "); install the dx11_mc.dll from build "
                    + BuildInfo.NATIVE_ID, e);
        }
        if (!BuildInfo.NATIVE_ID.equals(actual)) {
            throw new IllegalStateException(
                "dx11_mc.dll build \"" + actual + "\" does not match this jar's build \""
                    + BuildInfo.NATIVE_ID + "\" (loaded from " + loadedFrom
                    + "). The jar's bundled DLL was not installed, or an older copy was "
                    + "restored; delete dx11mod/dx11_mc.dll and restart so the jar installs "
                    + "its bundled DLL");
        }
    }

    public static native long nativeCreateBuffer(
        long device, int usage, int size, long initialAddress, int initialSize);

    public static native void nativeDestroyBuffer(long buffer);

    public static native boolean nativeWriteToBuffer(long buffer, long offset, long address, long size);

    public static native ByteBuffer nativeMapBuffer(
        long buffer, long offset, long size, boolean read, boolean write,
        boolean autoFlush);

    public static native boolean nativeUnmapBuffer(long buffer);

    /** Releases an open write mapping without publishing its changed spans. */
    public static native void nativeDiscardMappedBuffer(long buffer);

    /**
     * Publishes the changed spans inside a relative slice of the active
     * write mapping.  Offsets are relative to the mapping start, exactly like
     * glFlushMappedBufferRange.  Returns true when any bytes changed and were
     * uploaded (the revision bump callers need to invalidate cached bindings).
     */
    public static native boolean nativeFlushMappedBuffer(long buffer, long offset, long size);

    public static native boolean nativeCopyBufferToBuffer(
        long source, long sourceOffset, long destination, long destinationOffset, long size);

    // -----------------------------------------------------------------------
    // Samplers
    // -----------------------------------------------------------------------
    /**
     * Creates a native sampler from D3D11-ready values: per-axis address modes
     * ({@code D3D11_TEXTURE_ADDRESS_*}), the base {@code D3D11_FILTER} value
     * plus the comparison bit, anisotropy, LOD bias, LOD clamps, GL comparison
     * function (0x0200..0x0207, or 0 for a normal sampler) and border colour.
     */
    public static native long nativeCreateSampler(
        long device, int addressU, int addressV, int addressW,
        int filter, int maxAnisotropy, float mipLodBias, float minLod, float maxLod,
        int comparisonFunc, float borderR, float borderG, float borderB, float borderA);

    public static native void nativeDestroySampler(long sampler);

    public static native String nativeDescribeSampler(long sampler);

    // -----------------------------------------------------------------------
    // Pipelines
    // -----------------------------------------------------------------------
    public static native long nativeCreatePipeline(
        long device, String name, String vertexHlsl, String fragmentHlsl,
        int stride, int topology, String[] inputSemantics, int[] inputSemanticIndices,
        int[] inputFormats, int[] inputOffsets,
        int[] inputSlots, int[] inputSlotClasses, int[] inputStepRates,
        int[] slotStrides, int[] uniformSizes, boolean usesVertexId,
        boolean blend, int srcColor, int dstColor, int srcAlpha, int dstAlpha,
        int[] blendTargets,
        boolean depthTest, boolean depthWrite, int depthFunc, boolean cull,
        int fillMode, int depthBias, float slopeScaledDepthBias, int colorWriteMask,
        int vertexOptimization, int fragmentOptimization);

    public static native void nativeDestroyPipeline(long pipeline);

    // -----------------------------------------------------------------------
    // Compute (feature level 11.0+)
    // -----------------------------------------------------------------------
    public static native boolean nativeSupportsCompute(long device);

    public static native boolean nativeSupportsUavFormat(long device, int formatOrdinal);

    public static native long nativeCreateComputePipeline(
        long device, String name, String hlsl, int[] uniformSizes);

    public static native void nativeDestroyComputePipeline(long pipeline);

    /**
     * Uploads the program's uniform bytes and dispatches one compute pass.
     * SRV/sampler/UAV slots are supplied by the GL layer; arrays shorter than
     * their slot arrays are rejected. Returns false when the native call
     * failed (the Java side raises a GL error and logs once).
     */
    public static native boolean nativeDispatchCompute(
        long device,
        long pipeline,
        byte[] uniformData,
        int uniformLength,
        long[] srvViews,
        int[] srvSlots,
        long[] samplers,
        int[] samplerSlots,
        long[] uavTextures,
        int[] uavSlots,
        int[] uavMips,
        int[] uavLayers,
        int groupsX,
        int groupsY,
        int groupsZ);

    // -----------------------------------------------------------------------
    // Render passes
    // -----------------------------------------------------------------------
    public static native long nativeCreateRenderPass(
        long device, long colorView, long depthView, boolean clearColor,
        int clearColorValue, boolean clearDepth, double clearDepthValue,
        String label);

    /**
     * Opens a pass with up to eight color views; a zero handle is a hole in the
     * render-target array. Used by the optional GL compatibility layer for
     * {@code glDrawBuffers} framebuffers.
     */
    public static native long nativeCreateRenderPassMulti(
        long device, long[] colorViews, long depthView, String label);

    public static native void nativeDestroyRenderPass(long pass);

    public static native void nativePassSetPipeline(long pass, long pipeline);

    public static native void nativePassSetUniform(long pass, int slot, long buffer, long offset, long size);

    public static native void nativePassSetTexelBuffer(
        long pass, int slot, long buffer, long offset, long length, int format);

    public static native void nativePassUnbindSrv(long pass, int srvSlot);

    public static native void nativePassBindTexture(
        long pass, int srvSlot, int samplerSlot, long view, long sampler);

    public static native void nativePassSetVertexBuffer(long pass, int slot, long buffer);

    public static native void nativePassSetIndexBuffer(long pass, long buffer, boolean index32);

    /** Updates the GL constant blend colour used by CONSTANT_* blend factors. */
    public static native void nativePassSetBlendFactor(
        long pass, float r, float g, float b, float a);

    /**
     * Selects the sRGB render-target views of every sRGB-capable attachment
     * (GL_FRAMEBUFFER_SRGB) or switches back to the linear views.
     */
    public static native void nativePassSetSrgbWrite(long pass, boolean srgb);

    public static native void nativePassSetScissor(
        long pass, boolean enabled, int x, int y, int width, int height);

    /**
     * Sets the pass viewport in D3D11 top-left coordinates. The GL
     * compatibility layer converts GL's bottom-left rectangle before calling.
     */
    public static native void nativePassSetViewport(
        long pass, int x, int y, int width, int height);

    public static native void nativePassDrawIndexed(
        long pass, int firstIndex, int indexCount, int baseVertex, int instanceCount);

    public static native void nativePassDraw(long pass, int firstVertex, int vertexCount, int instanceCount);

    /**
     * Issues a batch of indexed draws under one pass preparation.
     * {@code commands} packs four ints per draw: firstIndex, indexCount,
     * baseVertex, instanceCount.
     */
    public static native void nativePassDrawIndexedBatch(
        long pass, int[] commands, int commandCount);

    /**
     * Issues a batch of non-indexed draws under one pass preparation.
     * {@code commands} packs three ints per draw: firstVertex, vertexCount,
     * instanceCount.
     */
    public static native void nativePassDrawBatch(
        long pass, int[] commands, int commandCount);

    // -----------------------------------------------------------------------
    // Fences / queries
    // -----------------------------------------------------------------------
    public static native long nativeCreateFence(long device);

    public static native boolean nativeFenceCompleted(long fence);

    public static native boolean nativeFenceAwait(long fence, long timeoutNanos);

    public static native void nativeDestroyFence(long fence);

    public static native long nativeCreateTimerQuery(long device);

    // -----------------------------------------------------------------------
    // GL occlusion queries (GL_SAMPLES_PASSED / GL_ANY_SAMPLES_PASSED)
    // -----------------------------------------------------------------------
    public static native long nativeCreateOcclusionQuery(long device, boolean predicate);

    public static native void nativeOcclusionQueryBegin(long query);

    public static native void nativeOcclusionQueryEnd(long query);

    /**
     * Returns the sample count, or -1 while the result is not ready.  With
     * {@code wait} the call blocks until the GPU has finished the query,
     * matching GL_QUERY_RESULT; without it, GL_QUERY_RESULT_AVAILABLE polls.
     */
    public static native long nativeOcclusionQueryResult(long query, boolean wait);

    public static native void nativeTimerQueryEnd(long query);

    /** Returns elapsed nanoseconds, or {@link Long#MIN_VALUE} while the result is not ready. */
    public static native long nativeQueryGetValue(long query);

    /** Non-blocking poll; returns {@link Long#MIN_VALUE} while the result is not ready. */
    public static native long nativeQueryGetValueAsync(long query);

    public static native void nativeDestroyQuery(long query);
}
