package com.xgdt.dx11.dx11;

import com.mojang.blaze3d.pipeline.BlendFunction;
import com.mojang.blaze3d.pipeline.RenderPipeline;
import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.blaze3d.platform.DepthTestFunction;
import com.mojang.blaze3d.platform.PolygonMode;
import com.mojang.blaze3d.shaders.ShaderSource;
import com.mojang.blaze3d.shaders.ShaderType;
import com.mojang.blaze3d.shaders.UniformType;
import com.mojang.blaze3d.buffers.GpuBuffer;
import com.mojang.blaze3d.opengl.GlRenderPass;
import com.mojang.blaze3d.opengl.GlRenderPipeline;
import com.mojang.blaze3d.systems.GpuDevice;
import com.mojang.blaze3d.systems.RenderPass;
import com.mojang.blaze3d.textures.AddressMode;
import com.mojang.blaze3d.textures.FilterMode;
import com.mojang.blaze3d.textures.GpuSampler;
import com.mojang.blaze3d.textures.GpuTexture;
import com.mojang.blaze3d.textures.GpuTextureView;
import com.mojang.blaze3d.textures.TextureFormat;
import com.mojang.blaze3d.vertex.VertexFormat;
import com.mojang.blaze3d.vertex.VertexFormatElement;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.OptionalDouble;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.client.renderer.ShaderDefines;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.Identifier;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.phys.Vec3;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Public service the optional GL compatibility jar uses to run OpenGL-style
 * programs through the D3D11 backend.
 *
 * <p>Mods written against raw OpenGL declare their uniforms outside blocks
 * (the classic {@code uniform vec4 uTint;} form). The Vulkan SPIR-V target the
 * D3D11 shader path compiles for rejects non-block uniforms, so this service
 * wraps every program's default uniforms into one explicit std140 block
 * ({@code GlCompatUniforms}) whose layout is identical in both stages, then
 * compiles the pair through the normal GLSL-to-HLSL pipeline. The handle
 * reports each member's exact byte offset (reflected from SPIR-V, not
 * recomputed), the sampler names, and the attribute declaration order, so the
 * caller can translate {@code glUniform*}/{@code glGetUniformLocation}/
 * {@code glVertexAttribPointer} traffic onto the vanilla
 * {@code RenderPass}/{@code RenderPipeline} API.</p>
 *
 * <p>Everything here is inert unless the D3D11 device is active; the vanilla
 * OpenGL path never calls into this class.</p>
 */
public final class GlCompatService {
    private static final Logger LOGGER = LoggerFactory.getLogger("gl4dx11");
    /** Uniform block every compat program's default uniforms are moved into. */
    public static final String UNIFORM_BLOCK = "GlCompatUniforms";
    /** Namespace for the synthetic shader ids the service registers. */
    private static final String SHADER_NAMESPACE = "gl4dx11-glcompat";

    /** True when the pipeline was built by the GL compatibility layer itself. */
    public static boolean isCompatPipeline(RenderPipeline pipeline) {
        return pipeline != null && SHADER_NAMESPACE.equals(pipeline.getLocation().getNamespace());
    }
    /**
     * Sampler registers one D3D11 shader stage exposes
     * ({@code D3D11_COMMONSHADER_SAMPLER_SLOT_COUNT}).
     */
    public static final int MAX_SAMPLER_SLOTS = 16;
    /**
     * Sampler plans already reported at INFO.  Shader compilation can run the
     * same groupSamplerSlots call on every pipeline rebuild, and a support log
     * does not need the identical summary hundreds of times.
     */
    private static final java.util.Set<String> LOGGED_SAMPLER_PLANS =
        ConcurrentHashMap.newKeySet();
    /**
     * GL texture units reported to mods.  D3D11 binds 128 SRVs per stage; the
     * limit is a GL-API convenience, not a storage limit.
     */
    public static final int MAX_TEXTURE_UNITS = 32;
    /**
     * Sampler register plan for pipelines whose GL program uses more active
     * samplers than D3D11 has registers.  The plan is keyed by sampler name and
     * computed from the sampler states the GL layer will bind, so samplers
     * sharing one state share one register.  Weak keys: the plan lives exactly
     * as long as the pipeline it describes.
     */
    private static final Map<RenderPipeline, Map<String, Integer>> SAMPLER_PLANS =
        java.util.Collections.synchronizedMap(new java.util.WeakHashMap<>());
    /**
     * GL texture swizzles per sampler name for one pipeline.  Swizzles are
     * applied by rewriting the compiled HLSL (D3D11 has no texture swizzle
     * state on samplers), so the plan is keyed by the pipeline it was compiled
     * for and read by the shader compiler before that pipeline is compiled.
     */
    private static final Map<RenderPipeline, Map<String, int[]>> SAMPLER_SWIZZLES =
        java.util.Collections.synchronizedMap(new java.util.WeakHashMap<>());
    /**
     * Exact D3D11 comparison function for pipelines whose GL depth function
     * has no matching vanilla {@code DepthTestFunction} (GL_ALWAYS with depth
     * writes, GL_NEVER, GL_GEQUAL, GL_NOTEQUAL).  Weak keys keep it tied to
     * the pipeline lifetime.
     */
    private static final Map<RenderPipeline, Integer> DEPTH_FUNC_OVERRIDES =
        java.util.Collections.synchronizedMap(new java.util.WeakHashMap<>());
    /**
     * Native storage ordinal per texel-buffer uniform name.  The vanilla
     * {@link TextureFormat} enum cannot name every GL texel-buffer format
     * (for example GL_RGBA8UI); the compatible native ordinal travels
     * alongside the pipeline and overrides the enum ordinal at compile time.
     */
    private static final Map<RenderPipeline, Map<String, Integer>> TEXEL_NATIVE_FORMATS =
        java.util.Collections.synchronizedMap(new java.util.WeakHashMap<>());

    /** Vertex attribute declarations: {@code [layout(...)] in type name;} / {@code attribute type name;}. */
    private static final Pattern ATTRIBUTE_DECL = Pattern.compile(
        "(?m)^\\s*(?:layout\\s*\\([^)]*\\)\\s*)?(?:in|attribute)\\s+"
            + "(?:highp\\s+|mediump\\s+|lowp\\s+)?(\\w+)\\s+(\\w+)\\s*;");
    /** Vertex attribute declarations carrying a layout qualifier and optional array suffix. */
    private static final Pattern ATTRIBUTE_LAYOUT_DECL = Pattern.compile(
        "(?m)^\\s*layout\\s*\\(([^)]*)\\)\\s*(?:in|attribute)\\s+"
            + "(?:(?:highp|mediump|lowp)\\s+)?(\\w+)\\s+(\\w+)\\s*"
            + "(?:\\[\\s*(\\d+)\\s*\\])?\\s*;");
    private static final Pattern LAYOUT_LOCATION = Pattern.compile("\\blocation\\s*=\\s*(\\d+)");
    /**
     * Explicit uniform blocks: {@code [layout(...)] uniform BlockName {};}.
     * These are left in the source untouched (their std140 layout is already
     * valid on the Vulkan target) but must be declared on the compat pipeline
     * and bound at draw time, exactly like a native GL program's blocks.
     */
    private static final Pattern UNIFORM_BLOCK_DECL = Pattern.compile(
        "(?m)^\\s*(?:layout\\s*\\([^)]*\\)\\s*)?uniform\\s+(\\w+)\\s*\\{");
    private static final Pattern VERSION_LINE = Pattern.compile("(?m)^\\s*#version[^\\n]*\\n");
    /**
     * True for uniforms that cannot live inside a uniform block: every
     * sampler type ({@code sampler2D} through {@code isamplerBuffer}), every
     * image type, and atomic counters.  Matching by prefix keeps uncommon
     * types out of the block too; GLSL rejects a block containing any of
     * them.  A shader pack may inject any sampler or image type, so an
     * explicit list that misses one kind breaks the whole pack.
     */
    private static boolean isOpaqueType(String type) {
        return type.equals("atomic_uint")
            || type.startsWith("sampler")
            || type.startsWith("isampler")
            || type.startsWith("usampler")
            || type.startsWith("image")
            || type.startsWith("iimage")
            || type.startsWith("uimage");
    }
    private static final Pattern IDENTIFIER = Pattern.compile("\\w+");

    /** Sequence for synthetic ids; each program gets a stable pair. */
    private static int nextProgramId;
    /** Synthetic shader id -> wrapped GLSL, consulted before the vanilla source. */
    private static final Map<String, String> compatSources = new ConcurrentHashMap<>();
    /** The delegating source handed to the device; rebuilt when sources change. */
    private static volatile @Nullable ShaderSource delegatingSource;

    private GlCompatService() {
    }

    /** True when the D3D11 device is live and compat programs can be built. */
    public static boolean isActive() {
        return Dx11State.isActive();
    }

    /** The active device, or null when the D3D11 backend is not running. */
    public static @Nullable GpuDevice device() {
        // The core device, not RenderSystem.getDevice(): once the optional
        // compatibility jar installs its GlDevice facade, the render system
        // accessor returns that facade. Internals that need the real D3D11
        // implementation (shader compiler, typed buffers) must not see the
        // wrapper.
        return Dx11State.activeDevice();
    }

    /**
     * Native device handle for the GL query emulation, or 0 when the D3D11
     * device is not running.  GL query objects are the one emulated resource
     * that has no vanilla {@code GpuDevice} counterpart, so the compatibility
     * layer reaches the backend through this accessor instead of exposing the
     * package-private device class.
     */
    public static long nativeDeviceHandle() {
        GpuDevice device = device();
        return device instanceof Dx11Device dx11 ? dx11.nativeHandle() : 0L;
    }

    /** The game's main render target for the current frame (GL framebuffer 0). */
    public static @Nullable GpuTextureView mainTarget() {
        return Dx11State.currentMainTarget();
    }

    /**
     * The depth attachment that belongs to {@link #mainTarget()}, or null when
     * framebuffer 0 is not the game's main target.
     *
     * <p>OpenGL's default framebuffer has both a color and a depth buffer, and
     * renderers rely on the depth test for hidden-surface removal.  The D3D11
     * present path only records the color view, so a GL draw would
     * previously create a color-only pass and silently run with depth testing
     * disabled. That turned every covered chunk fragment into shaded work and
     * could push a software adapter (WARP) past the ~2 second GPU watchdog,
     * removing the device. Pair the live main color view with the live main
     * depth view from {@link com.mojang.blaze3d.pipeline.RenderTarget}; a
     * post-processing output texture has no matching depth and stays
     * depth-less, exactly like the GL default framebuffer would.</p>
     */
    public static @Nullable GpuTextureView mainDepthView() {
        Minecraft minecraft = Minecraft.getInstance();
        if (minecraft == null) {
            return null;
        }
        RenderTarget target = minecraft.getMainRenderTarget();
        if (target == null) {
            return null;
        }
        GpuTextureView color = target.getColorTextureView();
        GpuTextureView depth = target.getDepthTextureView();
        GpuTextureView presented = Dx11State.currentMainTarget();
        if (color == null || color.isClosed() || depth == null || depth.isClosed()) {
            return null;
        }
        if (presented == null || presented.isClosed()
            || presented.texture() != color.texture()) {
            // Framebuffer 0 currently resolves to a different color image
            // (for example a post-processing output); its depth attachment is
            // unknown, so do not borrow the world depth buffer.
            return null;
        }
        if (color.getWidth(0) != depth.getWidth(0)
            || color.getHeight(0) != depth.getHeight(0)) {
            // The render target was resized between present and this draw.
            // Attachments must match, so fall back to a color-only pass for
            // this frame instead of failing render-pass creation.
            return null;
        }
        return depth;
    }

    /**
     * Creates GL buffer storage with an explicit declared size and an optional
     * shorter initial prefix.  GL's {@code glBufferData(target, size, data)}
     * always allocates {@code size} bytes; the D3D11 resource must have the
     * same length or later writes and fetches run past the end.
     */
    public static GpuBuffer createCompatBuffer(
        java.util.function.Supplier<String> label, int usage, long size,
        @Nullable ByteBuffer initial) {
        GpuDevice device = device();
        if (device instanceof Dx11Device dx11) {
            return dx11.createBuffer(label, usage, size, initial);
        }
        if (device == null) {
            throw new IllegalStateException("no active D3D11 device");
        }
        // A non-D3D11 device (unit tests): its API only accepts the initial view.
        return initial != null
            ? device.createBuffer(label, usage, initial)
            : device.createBuffer(label, usage, size);
    }

    /**
     * Creates a compat texture through the active D3D11 device. GL internal
     * formats such as {@code GL_R32F} have no vanilla {@link TextureFormat}
     * constant, so the real native ordinal and pixel size are passed
     * separately; {@code metadataFormat} is only what the engine-facing
     * {@code GpuTexture} reports.
     */
    public static GpuTexture createCompatTexture(
        GpuDevice device,
        java.util.function.Supplier<String> label,
        int usage,
        com.mojang.blaze3d.textures.TextureFormat metadataFormat,
        int nativeFormatOrdinal,
        int nativeBytesPerPixel,
        int width,
        int height,
        int depthOrLayers,
        int mipLevels) {
        if (device instanceof Dx11Device dx11) {
            return dx11.createTextureWithNativeFormat(
                label, usage, metadataFormat, nativeFormatOrdinal, nativeBytesPerPixel,
                width, height, depthOrLayers, mipLevels);
        }
        if (device == null) {
            throw new IllegalStateException("no active D3D11 device");
        }
        // A non-D3D11 device (unit tests) cannot express the native ordinal;
        // fall back to its metadata format.
        return device.createTexture(
            label, usage, metadataFormat, width, height, depthOrLayers, mipLevels);
    }

    /**
     * Creates a real volume texture for a GL {@code sampler3D}. Unlike
     * {@link #createCompatTexture}, {@code depth} is a volume dimension, so a
     * 2D array cannot substitute for it.
     */
    public static GpuTexture createCompatTexture3D(
        GpuDevice device,
        java.util.function.Supplier<String> label,
        int usage,
        com.mojang.blaze3d.textures.TextureFormat metadataFormat,
        int nativeFormatOrdinal,
        int nativeBytesPerPixel,
        int width,
        int height,
        int depth,
        int mipLevels) {
        if (device instanceof Dx11Device dx11) {
            return dx11.createTexture3DWithNativeFormat(
                label, usage, metadataFormat, nativeFormatOrdinal, nativeBytesPerPixel,
                width, height, depth, mipLevels);
        }
        if (device == null) {
            throw new IllegalStateException("no active D3D11 device");
        }
        return device.createTexture(
            label, usage, metadataFormat, width, height, depth, mipLevels);
    }

    /**
     * Regenerates the whole mip chain with the D3D11 box filter.
     *
     * <p>Returns false when the texture was not created with generate-mips
     * support (a format the hardware generator does not define, or a texture
     * the compat layer created before this path existed). The caller then uses
     * its own correct CPU fallback rather than silently keeping level 0 in
     * every level.</p>
     */
    public static boolean generateMips(GpuTexture texture) {
        if (!(texture instanceof Dx11Texture dx11) || dx11.isClosed()) {
            return false;
        }
        try {
            return Dx11Native.nativeGenerateMips(dx11.handle());
        } catch (RuntimeException e) {
            LOGGER.warn("[dx11] generateMips failed for {}", texture.getLabel(), e);
            return false;
        }
    }

    /** The main target's texture (for clears/copies), or null when absent. */
    public static @Nullable GpuTexture mainTargetTexture() {
        GpuTextureView view = Dx11State.currentMainTarget();
        return view == null ? null : view.texture();
    }

    /**
     * Uploads pixels with a caller-supplied source row stride.
     *
     * <p>The vanilla {@code CommandEncoder} upload overload derives the stride
     * from an RGBA/LUMINANCE component count. Compat textures may store 1, 2,
     * 4, 8 or 16 bytes per pixel, so the compat layer converts pixels itself
     * and must state the real stride. Returns false when the active device is
     * not the D3D11 backend.</p>
     */
    public static boolean writeToTextureStrided(
        GpuDevice device,
        GpuTexture texture,
        ByteBuffer pixels,
        int sourceRowStride,
        int mipLevel,
        int depthOrLayer,
        int x,
        int y,
        int width,
        int height) {
        if (!(device instanceof Dx11Device dx11)) {
            return false;
        }
        dx11.encoder().writeToTexture(
            texture, pixels, sourceRowStride, mipLevel, depthOrLayer, x, y, width, height);
        return true;
    }

    /**
     * Reads a tightly packed 2D region from one mip level and array layer /
     * volume slice into a buffer through native D3D11 staging. Returns false
     * when the active device is not the D3D11 backend (callers fall back to
     * the generic encoder path for layer 0).
     */
    public static boolean copyTextureToBuffer(
        GpuDevice device,
        GpuTexture texture,
        GpuBuffer buffer,
        int mipLevel,
        int layer,
        int x,
        int y,
        int width,
        int height) {
        if (!(device instanceof Dx11Device dx11)
            || !(texture instanceof Dx11Texture)
            || !(buffer instanceof Dx11Buffer)) {
            return false;
        }
        return dx11.encoder().copyTextureToBufferRegion(
            texture, buffer, 0L, mipLevel, layer, x, y, width, height);
    }

    /**
     * Uploads a box of a volume texture. The caller converted the pixels and
     * states both pitches; {@code pixels} must start at the first byte of the
     * box (the compat layer positions it).
     */
    public static boolean writeToTexture3DStrided(
        GpuDevice device,
        GpuTexture texture,
        ByteBuffer pixels,
        int sourceRowStride,
        int sourceDepthPitch,
        int mipLevel,
        int x,
        int y,
        int z,
        int width,
        int height,
        int depth) {
        if (!(device instanceof Dx11Device dx11)) {
            return false;
        }
        dx11.encoder().writeToTexture3D(
            texture, pixels, sourceRowStride, sourceDepthPitch, mipLevel,
            x, y, z, width, height, depth);
        return true;
    }

    /**
     * The depth texture belonging to the presented main target, or null when
     * framebuffer 0 resolves to a post-processing output that has no depth
     * attachment. Uses the same pairing rules as {@link #mainDepthView()} so a
     * clear and a draw never disagree about which depth buffer is bound.
     */
    public static @Nullable GpuTexture mainDepthTexture() {
        GpuTextureView depth = mainDepthView();
        return depth == null ? null : depth.texture();
    }

    /** Directory the compatibility layer writes bounded frame screenshots to. */
    private static volatile @Nullable Path probeDirectory;

    /**
     * Whether the compatibility layer's bounded rendering probes are enabled.
     * The probes read back full render targets, so they must stay opt-in.
     */
    private static volatile boolean probesEnabled;

    /** Sets the probe screenshot directory, or null to disable screenshots. */
    public static void setProbeDirectory(@Nullable Path directory) {
        probeDirectory = directory;
    }

    /** The probe screenshot directory, or null when screenshots are disabled. */
    public static @Nullable Path probeDirectory() {
        return probeDirectory;
    }

    /** Enables or disables the bounded rendering diagnostics. */
    public static void setProbesEnabled(boolean enabled) {
        probesEnabled = enabled;
    }

    /** Whether the bounded rendering diagnostics are enabled. */
    public static boolean probesEnabled() {
        return probesEnabled;
    }

    /**
     * Publishes changed spans of a native write mapping.  Offsets are
     * relative to the mapping start.  Returns true when bytes changed and the
     * buffer revision was bumped.
     */
    public static boolean flushMappedBuffer(GpuBuffer buffer, long offset, long size) {
        if (buffer instanceof Dx11Buffer dx11) {
            return dx11.flushMapped(offset, size);
        }
        return false;
    }

    /**
     * Maps a D3D11 buffer with an explicit-flush hint.  Returns null when the
     * buffer belongs to another backend so the caller can use its command
     * encoder as before.
     */
    public static GpuBuffer.@Nullable MappedView mapBuffer(
        GpuBuffer buffer, long offset, long size, boolean read, boolean write,
        boolean autoFlush) {
        if (buffer instanceof Dx11Buffer dx11) {
            return dx11.map(offset, size, read, write, autoFlush);
        }
        return null;
    }

    /**
     * Releases a mapped view without publishing its changes.  Non-D3D11 views
     * fall back to close().
     */
    public static void discardMappedView(GpuBuffer.MappedView view) {
        if (view instanceof Dx11MappedView mapped) {
            mapped.discard();
        } else if (view != null) {
            view.close();
        }
    }

    /**
     * Reads a bounded slice of a buffer for diagnostics.
     *
     * <p>Only the D3D11 backend can map a buffer; a buffer owned by another
     * device, an already-mapped buffer, or a failed readback returns
     * {@code null} instead of throwing. The result is a heap copy in
     * little-endian order, so it remains valid after the mapping is released
     * and decodes with {@link ByteBuffer#getFloat(int)} regardless of the
     * host byte order.</p>
     */
    public static @Nullable ByteBuffer readBufferBytes(GpuBuffer buffer, long offset, int size) {
        if (buffer == null || size <= 0 || offset < 0 || offset >= buffer.size()) {
            return null;
        }
        if (!(buffer instanceof Dx11Buffer dx11)) {
            return null;
        }
        int length = (int) Math.min((long) size, buffer.size() - offset);
        try (GpuBuffer.MappedView view = dx11.map(offset, length, true, false)) {
            ByteBuffer copy = ByteBuffer.allocate(length).order(ByteOrder.LITTLE_ENDIAN);
            copy.put(view.data().duplicate().order(ByteOrder.LITTLE_ENDIAN));
            copy.flip();
            return copy;
        } catch (RuntimeException e) {
            LOGGER.warn(
                "[glcompat] Could not read {} bytes at {} from a {} byte buffer: {}",
                length, offset, buffer.size(), e.getMessage());
            return null;
        }
    }

    /**
     * Summarises the client's world state at the moment a frame is presented.
     *
     * <p>A dark shader image has two very different causes: a broken gbuffer
     * or a camera that simply cannot see lit terrain (underground, inside a
     * solid block, at night, or with a tiny render distance). The renderer
     * cannot tell those apart from pixels alone, so each world-frame probe
     * records the camera, the block at the camera, the light levels and the
     * surface height. This is diagnostic only; it never changes rendering.
     *
     * @return a single log-safe line, or an {@code unavailable} line when no
     *         client world exists (for example in a unit test)
     */
    /**
     * Whether a client world and player are present. Diagnostics use this to
     * avoid spending readbacks on menu frames; it never changes rendering.
     */
    public static boolean isWorldLoaded() {
        try {
            Minecraft minecraft = Minecraft.getInstance();
            return minecraft != null && minecraft.level != null && minecraft.player != null;
        } catch (RuntimeException | LinkageError error) {
            return false;
        }
    }

    /**
     * Whether a GUI screen covers the frame. Probe screenshots taken with a
     * screen open show the menu (and its blurred backdrop), not the shader
     * pack's final image, so diagnostics skip them instead of recording
     * misleading evidence.
     */
    public static boolean isScreenOpen() {
        try {
            Minecraft minecraft = Minecraft.getInstance();
            return minecraft == null || minecraft.screen != null;
        } catch (RuntimeException | LinkageError error) {
            return true;
        }
    }

    public static String worldProbeSummary() {
        try {
            Minecraft minecraft = Minecraft.getInstance();
            if (minecraft == null) {
                return "world probe: unavailable (no client)";
            }
            ClientLevel level = minecraft.level;
            LocalPlayer player = minecraft.player;
            if (level == null || player == null) {
                return "world probe: unavailable (no level/player)";
            }
            Vec3 eye = player.getEyePosition();
            BlockPos pos = player.blockPosition();
            BlockPos eyePos = BlockPos.containing(eye);
            BlockState feetState = level.getBlockState(pos);
            BlockState eyeState = level.getBlockState(eyePos);
            boolean loaded = level.isLoaded(pos) && level.isLoaded(eyePos);
            String dimension = level.dimension().identifier().toString();
            String feetBlock = BuiltInRegistries.BLOCK.getKey(feetState.getBlock()).toString();
            String eyeBlock = BuiltInRegistries.BLOCK.getKey(eyeState.getBlock()).toString();
            int skyLight = loaded ? level.getBrightness(LightLayer.SKY, eyePos) : -1;
            int blockLight = loaded ? level.getBrightness(LightLayer.BLOCK, eyePos) : -1;
            boolean canSeeSky = loaded && level.canSeeSky(eyePos);
            int surfaceY = level.getHeight(Heightmap.Types.WORLD_SURFACE, eyePos.getX(), eyePos.getZ());
            long dayTime = Math.floorMod(level.getDayTime(), 24000L);
            int skyDarken = level.getSkyDarken();
            int renderDistance = minecraft.options.getEffectiveRenderDistance();
            boolean underwater = player.isUnderWater();
            boolean inLava = player.isInLava();
            boolean insideSolid = loaded
                && ((!feetState.isAir() && feetState.isSolidRender())
                    || (!eyeState.isAir() && eyeState.isSolidRender()));

            List<String> warnings = new ArrayList<>();
            if (!loaded) {
                warnings.add("chunk-not-loaded");
            }
            if (insideSolid) {
                warnings.add("camera-inside-solid-block");
            }
            if (loaded && eye.y < surfaceY) {
                warnings.add("camera-below-surface");
            }
            if (skyDarken >= 11) {
                warnings.add("night");
            }
            if (renderDistance < 8) {
                warnings.add("low-render-distance");
            }
            if (underwater) {
                warnings.add("underwater");
            }
            if (inLava) {
                warnings.add("in-lava");
            }

            StringBuilder text = new StringBuilder(256);
            text.append("world probe: dimension=").append(dimension)
                .append(" camera=")
                .append(String.format(Locale.ROOT, "%.2f,%.2f,%.2f", eye.x, eye.y, eye.z))
                .append(" feetBlock=").append(feetBlock)
                .append('@').append(pos.getX()).append(',').append(pos.getY())
                .append(',').append(pos.getZ())
                .append(" eyeBlock=").append(eyeBlock)
                .append('@').append(eyePos.getX()).append(',').append(eyePos.getY())
                .append(',').append(eyePos.getZ())
                .append(" loaded=").append(loaded)
                .append(" solid=").append(insideSolid)
                .append(" skyLight=").append(skyLight)
                .append(" blockLight=").append(blockLight)
                .append(" canSeeSky=").append(canSeeSky)
                .append(" surfaceY=").append(surfaceY)
                .append(" dayTime=").append(dayTime)
                .append(" skyDarken=").append(skyDarken)
                .append(" renderDistance=").append(renderDistance)
                .append(" underwater=").append(underwater)
                .append(" inLava=").append(inLava);
            if (!warnings.isEmpty()) {
                text.append(" warnings=").append(String.join(",", warnings));
            }
            return text.toString();
        } catch (Throwable error) {
            // The summary runs inside the present path; a diagnostic must never
            // take the game down when a mapping or client field is missing.
            return "world probe: unavailable (" + error.getClass().getSimpleName()
                + (error.getMessage() == null ? "" : ": " + error.getMessage()) + ")";
        }
    }

    /**
     * Wraps and validates one OpenGL-style program.
     *
     * @return the handle, or null when the D3D11 backend is not active
     * @throws GlCompatException when the GLSL cannot be parsed or compiled
     */
    public static synchronized @Nullable GlProgramHandle registerProgram(
        String vertexSource, String fragmentSource) {
        if (!Dx11State.isActive()) {
            return null;
        }
        GpuDevice device = device();
        if (!(device instanceof Dx11Device dx11Device)) {
            return null;
        }

        Wrapped vertex = wrapUniforms(vertexSource);
        Wrapped fragment = wrapUniforms(fragmentSource);
        // One program-wide layout: both stages declare the union of members so
        // the shared cbuffer sees identical offsets (validated experimentally:
        // glslang keeps unused members, SPIRV-Cross reports their std140
        // offsets). Shared uniforms are emitted once; duplicate block members
        // do not compile.
        String union = mergeUniformMembers(vertex, fragment);
        String vertexText = injectBlock(vertex.stripped, union);
        String fragmentText = injectBlock(fragment.stripped, union);

        List<String> attributes = parseAttributes(vertexSource);
        Map<String, Integer> attributeLayoutLocations =
            parseAttributeLayoutLocations(vertexSource);
        List<String> uniformBlocks = parseUniformBlocks(vertexSource, fragmentSource);
        int programId = ++nextProgramId;
        // Synthetic ids cross into Mojang's identifier API, which has no
        // notion of a caller-supplied namespace when a String overload is
        // used. Build real Identifiers once and keep them; the compiler and
        // source map still use their canonical string form.
        Identifier vertexId = syntheticId("programs/" + programId + "/vsh");
        Identifier fragmentId = syntheticId("programs/" + programId + "/fsh");
        compatSources.put(vertexId.toString(), vertexText);
        compatSources.put(fragmentId.toString(), fragmentText);

        Dx11ShaderCompiler compiler = dx11Device.shaderCompiler();
        try {
            Dx11IntermediaryShaderModule vertexModule = compiler.createIntermediary(
                vertexId.toString(), vertexText, ShaderType.VERTEX, ShaderDefines.EMPTY);
            Dx11IntermediaryShaderModule fragmentModule = compiler.createIntermediary(
                fragmentId.toString(), fragmentText, ShaderType.FRAGMENT, ShaderDefines.EMPTY);
            Map<String, Integer> vertexUniforms = uniformMap(vertexModule);
            Map<String, Integer> fragmentUniforms = uniformMap(fragmentModule);
            List<String> samplerNames = samplerNames(fragmentModule, vertexModule);
            List<String> bufferSamplerNames =
                bufferSamplerNames(fragmentModule, vertexModule);
            List<ActiveUniformInfo> activeUniforms = buildActiveUniforms(
                List.of(vertexModule, fragmentModule), samplerNames, List.of(), uniformBlocks);
            List<ActiveAttributeInfo> activeAttributes =
                buildActiveAttributes(vertexSource, attributes);
            List<UniformBlockInfo> blockInfos = buildUniformBlocks(
                uniformBlocks, vertexModule, fragmentModule);
            GlProgramHandle handle = new GlProgramHandle(
                programId, vertexId, fragmentId, attributes,
                vertexUniforms, fragmentUniforms,
                samplerNames, uniformBlocks,
                mergeUniformDefaults(vertex, fragment),
                activeUniforms, activeAttributes, blockInfos,
                bufferSamplerNames, attributeLayoutLocations);
            LOGGER.info(
                "[dx11-glcompat] program #{}: {} uniforms ({}+{} bytes), {} samplers, {} attributes, {} uniform blocks",
                programId,
                handle.uniformNames().size(),
                handle.uniformSizeVertex(),
                handle.uniformSizeFragment(),
                handle.samplerNames().size(),
                attributes.size(),
                handle.uniformBlockNames().size());
            if (!handle.uniformNames().isEmpty()) {
                java.util.List<String> members =
                    new java.util.ArrayList<>(handle.uniformNames());
                members.sort(java.util.Comparator.comparingInt(handle::uniformOffset));
                StringBuilder layout = new StringBuilder();
                for (String name : members) {
                    if (layout.length() > 0) {
                        layout.append(", ");
                    }
                    layout.append(name).append('@').append(handle.uniformOffset(name));
                }
                LOGGER.info(
                    "[dx11-glcompat] program #{} uniform block members: {}",
                    programId, layout);
            }
            return handle;
        } catch (Dx11ShaderCompileException e) {
            compatSources.remove(vertexId.toString());
            compatSources.remove(fragmentId.toString());
            throw new GlCompatException("Could not compile program #" + programId, e);
        }
    }

    /**
     * Reflected sampler names of a compiled engine pipeline, in the order the
     * engine shader compiler reported them. Texel-buffer uniforms are excluded
     * because they are bound through uniform slots rather than sampler slots.
     */
    public static List<String> reflectedSamplerNames(
        com.mojang.blaze3d.pipeline.CompiledRenderPipeline compiled) {
        if (!(compiled instanceof Dx11RenderPipeline pipeline) || !pipeline.isValid()) {
            return List.of();
        }
        List<String> names = new ArrayList<>();
        for (String name : pipeline.textureSlots().keySet()) {
            if (pipeline.texelFormat(name) == null) {
                names.add(name);
            }
        }
        return names;
    }

    /**
     * Builds a GL program handle for an engine-compiled pipeline. The handle
     * exposes the pipeline's reflected sampler names so raw GL calls such as
     * {@code glGetUniformLocation} and {@code glProgramUniform1i} can assign
     * sampler units per pipeline without affecting D3D11 uniform slots.
     */
    public static GlProgramHandle engineProgramHandle(
        int programId, String label, List<String> samplerNames) {
        return new GlProgramHandle(
            programId,
            syntheticId("engine-programs/" + programId + "/vsh"),
            syntheticId("engine-programs/" + programId + "/fsh"),
            List.of(), Map.of(), Map.of(), List.copyOf(samplerNames),
            List.of(), List.of(), List.of(), List.of(), List.of(), List.of(),
            Map.of());
    }

    /**
     * True when the active D3D11 device exposes compute. The GL layer uses
     * this to decide whether to advertise {@code GL_ARB_compute_shader}; a
     * feature level 10.x adapter stays at "no compute" rather than accepting a
     * shader that cannot be dispatched.
     */
    public static boolean supportsCompute() {
        return device() instanceof Dx11Device dx11 && dx11.supportsCompute();
    }

    /**
     * Links one GL compute shader through the same uniform-block wrapping the
     * graphics path uses, then compiles and creates the native CS pipeline.
     */
    public static synchronized @Nullable GlComputeHandle registerComputeProgram(
        String computeSource) {
        if (!Dx11State.isActive()) {
            return null;
        }
        GpuDevice device = device();
        if (!(device instanceof Dx11Device dx11)) {
            return null;
        }
        if (!dx11.supportsCompute()) {
            throw new GlCompatException(
                "compute shaders require Direct3D feature level 11.0", null);
        }

        Wrapped compute = wrapUniforms(computeSource);
        String text = injectBlock(compute.stripped, mergeUniformMembers(compute));
        int programId = ++nextProgramId;
        Identifier computeId = syntheticId("programs/" + programId + "/csh");
        Dx11ShaderCompiler compiler = dx11.shaderCompiler();
        try {
            Dx11IntermediaryShaderModule module = compiler.createComputeIntermediary(
                computeId.toString(), text, ShaderDefines.EMPTY);
            Map<String, Integer> uniforms = uniformMap(module);
            int uniformEnd = 0;
            for (Integer offset : uniforms.values()) {
                uniformEnd = Math.max(uniformEnd, offset);
            }
            int uniformSize = uniformEnd == 0 ? 0 : uniformEnd + 64;
            List<String> samplerNames = new ArrayList<>();
            for (Dx11IntermediaryShaderModule.SpvSampler sampler : module.samplers()) {
                samplerNames.add(sampler.name());
            }
            List<String> imageNames = new ArrayList<>();
            for (Dx11IntermediaryShaderModule.SpvStorageImage image : module.storageImages()) {
                imageNames.add(image.name());
            }
            if (module.uniformBuffers().size() > 1) {
                throw new GlCompatException(
                    "compute program #" + programId
                        + " declares more than one uniform block; only the synthetic "
                        + UNIFORM_BLOCK + " block is supported", null);
            }
            for (Dx11IntermediaryShaderModule.SpvUniformBuffer buffer : module.uniformBuffers()) {
                if (!UNIFORM_BLOCK.equals(buffer.name())) {
                    throw new GlCompatException(
                        "compute program #" + programId + " declares the explicit uniform block '"
                            + buffer.name() + "'; only the synthetic " + UNIFORM_BLOCK
                            + " block is supported", null);
                }
            }
            Dx11CompiledComputeShader compiled = compiler.compileCompute(module, uniformSize);
            Map<String, Integer> samplerSlots = new HashMap<>();
            Map<String, Integer> imageSlots = new HashMap<>();
            for (Dx11CompiledShader.Binding binding : compiled.bindings()) {
                if (binding.type() == Dx11CompiledShader.Type.SAMPLED_IMAGE) {
                    samplerSlots.put(binding.name(), binding.slot());
                } else if (binding.type() == Dx11CompiledShader.Type.STORAGE_IMAGE) {
                    imageSlots.put(binding.name(), binding.slot());
                }
            }
            long pipeline = Dx11Native.nativeCreateComputePipeline(
                dx11.nativeHandle(), computeId.toString(), compiled.hlsl(),
                compiled.uniformSizes());
            if (pipeline == 0L) {
                throw new GlCompatException(
                    "native compute pipeline creation failed for program #" + programId, null);
            }
            LOGGER.info(
                "[dx11-glcompat] compute program #{}: {} uniforms ({} bytes), {} samplers, "
                    + "{} storage images, workgroup {}x{}x{}",
                programId,
                uniforms.size(),
                uniformSize,
                samplerNames.size(),
                imageNames.size(),
                compiled.workGroupSize()[0],
                compiled.workGroupSize()[1],
                compiled.workGroupSize()[2]);
            List<ActiveUniformInfo> activeUniforms = buildActiveUniforms(
                List.of(module), samplerNames, imageNames, List.of());
            return new GlComputeHandle(
                programId, uniforms, mergeUniformDefaults(compute), uniformSize,
                samplerNames, imageNames, samplerSlots, imageSlots,
                compiled.workGroupSize(), pipeline, activeUniforms, List.of());
        } catch (Dx11ShaderCompileException e) {
            throw new GlCompatException("Could not compile compute program #" + programId, e);
        }
    }

    /**
     * Dispatches one compute program on the immediate context. Called by the
     * GL compatibility layer after it has resolved the program's samplers and
     * image units.
     */
    public static boolean dispatchCompute(
        GlComputeHandle handle,
        byte[] uniforms,
        int uniformLength,
        GpuTextureView[] views,
        int[] viewSlots,
        GpuSampler[] samplers,
        int[] samplerSlots,
        GpuTexture[] images,
        int[] imageSlots,
        int[] imageMips,
        int[] imageLayers,
        int groupsX,
        int groupsY,
        int groupsZ) {
        GpuDevice device = device();
        if (!(device instanceof Dx11Device dx11)) {
            return false;
        }
        long[] srvHandles = new long[views.length];
        for (int i = 0; i < views.length; ++i) {
            if (!(views[i] instanceof Dx11TextureView view)) {
                throw new GlCompatException(
                    "compute sampler " + viewSlots[i] + " is not a D3D11 view", null);
            }
            srvHandles[i] = view.handle();
        }
        long[] samplerHandles = new long[samplers.length];
        for (int i = 0; i < samplers.length; ++i) {
            if (!(samplers[i] instanceof Dx11Sampler sampler)) {
                throw new GlCompatException(
                    "compute sampler state " + samplerSlots[i] + " is not a D3D11 sampler", null);
            }
            samplerHandles[i] = sampler.handle();
        }
        long[] imageHandles = new long[images.length];
        for (int i = 0; i < images.length; ++i) {
            if (!(images[i] instanceof Dx11Texture texture)) {
                throw new GlCompatException(
                    "compute image " + imageSlots[i] + " is not a D3D11 texture", null);
            }
            if (texture.isClosed()) {
                return false;
            }
            imageHandles[i] = texture.handle();
        }
        return Dx11Native.nativeDispatchCompute(
            dx11.nativeHandle(), handle.nativePipeline(), uniforms, uniformLength,
            srvHandles, viewSlots, samplerHandles, samplerSlots,
            imageHandles, imageSlots, imageMips, imageLayers,
            groupsX, groupsY, groupsZ);
    }

    /**
     * Copies a texture into a cached snapshot and returns a view of the copy.
     * Used when the same texture is both sampled and written as a UAV in one
     * dispatch: D3D11 forbids binding one resource as SRV and UAV at once.
     */
    public static @Nullable GpuTextureView snapshotTexture(GpuTexture source) {
        if (!(source instanceof Dx11Texture texture)) {
            return null;
        }
        GpuDevice device = device();
        if (!(device instanceof Dx11Device dx11)) {
            return null;
        }
        if (texture.computeSnapshot == null || texture.computeSnapshot.isClosed()) {
            GpuTexture snapshot = dx11.createTextureWithNativeFormat(
                () -> "glcompat-compute-snapshot-" + source.getLabel(),
                GpuTexture.USAGE_TEXTURE_BINDING | GpuTexture.USAGE_COPY_DST,
                source.getFormat(),
                texture.nativeFormatOrdinal(),
                texture.nativeBytesPerPixel(),
                source.getWidth(0),
                source.getHeight(0),
                1,
                1);
            if (!(snapshot instanceof Dx11Texture dx11Snapshot)) {
                return null;
            }
            texture.computeSnapshot = dx11Snapshot;
        }
        int width = source.getWidth(0);
        int height = source.getHeight(0);
        if (!Dx11Native.nativeCopyTextureToTexture(
            texture.handle(), texture.computeSnapshot.handle(), 0, 0, 0, 0, 0, width, height)) {
            return null;
        }
        if (texture.computeSnapshotView == null || texture.computeSnapshotView.isClosed()) {
            texture.computeSnapshotView = dx11.createTextureView(texture.computeSnapshot);
        }
        return texture.computeSnapshotView;
    }

    /**
     * Copies a texture into a cached draw snapshot and returns a view of the
     * copy.  Used when the same texture is both sampled and bound as a render
     * target by one draw: D3D11 rejects a resource bound as RTV/DSV and SRV at
     * the same time, and GL feedback sampling is undefined.  The caller closes
     * the active pass before this copy and decides when the snapshot needs a
     * refresh; the copy always runs on the immediate context.
     */
    public static @Nullable GpuTextureView snapshotTextureForDraw(GpuTexture source) {
        if (!(source instanceof Dx11Texture texture) || texture.isClosed()) {
            return null;
        }
        GpuDevice device = device();
        if (!(device instanceof Dx11Device dx11)) {
            return null;
        }
        if (texture.is3D() || source.getDepthOrLayers() > 1) {
            return null;
        }
        int width = source.getWidth(0);
        int height = source.getHeight(0);
        if (width <= 0 || height <= 0) {
            return null;
        }
        Dx11Texture snapshot = texture.drawSnapshot;
        if (snapshot == null || snapshot.isClosed()
            || snapshot.getWidth(0) != width || snapshot.getHeight(0) != height
            || snapshot.nativeFormatOrdinal() != texture.nativeFormatOrdinal()) {
            if (snapshot != null && !snapshot.isClosed()) {
                snapshot.close();
            }
            // Depth copies keep the depth-stencil bind flag on both sides;
            // the D3D11 runtime treats depth-stencil resources as a separate
            // copy family from colour targets.
            int usage = GpuTexture.USAGE_TEXTURE_BINDING | GpuTexture.USAGE_COPY_DST;
            if (source.getFormat().hasDepthAspect()) {
                usage |= GpuTexture.USAGE_RENDER_ATTACHMENT;
            }
            GpuTexture created = dx11.createTextureWithNativeFormat(
                () -> "glcompat-draw-snapshot-" + source.getLabel(),
                usage,
                source.getFormat(),
                texture.nativeFormatOrdinal(),
                texture.nativeBytesPerPixel(),
                width,
                height,
                1,
                1);
            if (!(created instanceof Dx11Texture dx11Snapshot)) {
                return null;
            }
            texture.drawSnapshot = dx11Snapshot;
            if (texture.drawSnapshotView != null && !texture.drawSnapshotView.isClosed()) {
                texture.drawSnapshotView.close();
            }
            texture.drawSnapshotView = null;
            snapshot = dx11Snapshot;
        }
        if (!Dx11Native.nativeCopyTextureToTexture(
            texture.handle(), snapshot.handle(), 0, 0, 0, 0, 0, width, height)) {
            return null;
        }
        if (texture.drawSnapshotView == null || texture.drawSnapshotView.isClosed()) {
            texture.drawSnapshotView = dx11.createTextureView(snapshot);
        }
        return texture.drawSnapshotView;
    }

    /**
     * One native input-layout entry.
     *
     * @param integerToFloat the D3D11 format is UINT/SINT but the GL shader
     *                       input is a float.  D3D11 cannot convert raw
     *                       integers to float in the input assembler, so the
     *                       generated HLSL declares an integer member and
     *                       converts it in the shader body.
     */
    public record CompatVertexInput(
        String name, int dxgiFormat, int offset, boolean integerToFloat,
        int inputSlot, int inputSlotClass, int stepRate) {
        public CompatVertexInput(String name, int dxgiFormat, int offset, boolean integerToFloat) {
            this(name, dxgiFormat, offset, integerToFloat, 0, 0, 0);
        }
        public CompatVertexInput(String name, int dxgiFormat, int offset) {
            this(name, dxgiFormat, offset, false, 0, 0, 0);
        }
    }

    /**
     * Explicit native input layout for one compat vertex format/pipeline.
     * {@code slotStrides} gives the fetch stride of each of the 16 D3D11
     * input-assembler binding points; entries beyond the array default to
     * zero and slot 0 falls back to {@code stride}.
     */
    public record CompatVertexLayout(
        List<CompatVertexInput> inputs, int stride, int[] slotStrides) {
        public CompatVertexLayout {
            inputs = List.copyOf(inputs);
            slotStrides = slotStrides == null ? new int[0] : slotStrides.clone();
        }
        public CompatVertexLayout(List<CompatVertexInput> inputs, int stride) {
            this(inputs, stride, new int[] { stride });
        }
        public int[] slotStrides() {
            return this.slotStrides.clone();
        }
        public int stride(int slot) {
            if (slot >= 0 && slot < this.slotStrides.length) {
                return this.slotStrides[slot];
            }
            return slot == 0 ? this.stride : 0;
        }
    }

    private static final Map<VertexFormat, CompatVertexLayout> COMPAT_LAYOUTS =
        java.util.Collections.synchronizedMap(new java.util.WeakHashMap<>());
    private static final Map<RenderPipeline, CompatVertexLayout> PIPELINE_LAYOUTS =
        java.util.Collections.synchronizedMap(new java.util.WeakHashMap<>());

    /**
     * Per-render-target blend state for a compat pipeline. GL allows each draw
     * buffer to blend differently (ARB_draw_buffers_blend); D3D11 expresses the
     * same thing with {@code IndependentBlendEnable}. {@code function} is null
     * when blending is disabled for that target; {@code writeMask} uses the
     * D3D11/GL RGBA bit order.
     */
    public record CompatBlendTarget(
        boolean blend,
        @Nullable BlendFunction function,
        int equationColor,
        int equationAlpha,
        int writeMask) {
    }

    private static final Map<RenderPipeline, List<CompatBlendTarget>> COMPAT_BLENDS =
        java.util.Collections.synchronizedMap(new java.util.WeakHashMap<>());

    /**
     * Draws a render pass whose state is owned by raw GL code instead of by a
     * {@link RenderPipeline}.
     *
     * <p>A shader layer can replace a pass's pipeline with its own GLSL
     * program through a mixin-added custom-pass accessor; the program,
     * uniforms, samplers and framebuffer binding live entirely in GL state.
     * The
     * compatibility jar installs this hook so the D3D11 render pass can route
     * such a draw through the GL emulation instead of the placeholder
     * {@code core/screenquad} pipeline. The hook is absent when the optional
     * compatibility jar is not installed, in which case the pass keeps its
     * normal D3D11 pipeline.</p>
     */
    public interface CustomPassDrawer {
        /**
         * @param customPass   the opaque object the shader layer stored on the pass
         * @param pipeline     the pipeline metadata the caller selected
         * @param passColors   the color views the D3D11 pass was opened with
         * @param passDepth    the depth view the D3D11 pass was opened with
         * @param vertexBuffer the engine vertex buffer bound to the pass
         * @param indexBuffer  the engine index buffer, or null for a non-indexed draw
         * @param indexType    the index type, or null for a non-indexed draw
         * @param indexed      true for a draw-indexed command
         * @param first        first index/vertex, depending on {@code indexed}
         * @param count        index/vertex count
         * @param baseVertex   base vertex (indexed draws only)
         * @param instanceCount instance count, at least 1
         */
        void draw(
            Object customPass,
            RenderPipeline pipeline,
            GpuTextureView[] passColors,
            @Nullable GpuTextureView passDepth,
            GpuBuffer vertexBuffer,
            @Nullable GpuBuffer indexBuffer,
            VertexFormat.@Nullable IndexType indexType,
            boolean indexed,
            int first,
            int count,
            int baseVertex,
            int instanceCount);
    }

    private static volatile @Nullable CustomPassDrawer customPassDrawer;

    /**
     * Installs the compatibility-layer custom-pass drawer. Called once by the
     * GL emulation when its singleton initializes; null disables the hook.
     */
    public static void installCustomPassDrawer(@Nullable CustomPassDrawer drawer) {
        customPassDrawer = drawer;
    }

    /** The installed custom-pass drawer, or null when compatibility is absent. */
    public static @Nullable CustomPassDrawer customPassDrawer() {
        return customPassDrawer;
    }

    /**
     * Observes native render-pass creation so the GL compatibility layer can
     * mirror GL's implicit viewport reset.
     *
     * <p>Vanilla's {@code GlCommandEncoder.createRenderPass} sets the GL
     * viewport to the full target. The D3D11 encoder has no GL context to
     * update, so without this hook the emulated GL viewport would stay at a
     * shader pack's scaled composite size and influence later raw-GL draws.
     * The compatibility jar installs the listener; it is absent otherwise.</p>
     */
    public interface RenderPassListener {
        /** Called after a pass is opened over a target of this size. */
        void renderPassOpened(int width, int height);
    }

    private static volatile @Nullable RenderPassListener renderPassListener;

    /** Installs the compatibility-layer render-pass listener, or null to clear it. */
    public static void installRenderPassListener(@Nullable RenderPassListener listener) {
        renderPassListener = listener;
    }

    /** Notifies the listener of a newly opened native render pass. */
    public static void noteRenderPassOpened(int width, int height) {
        RenderPassListener listener = renderPassListener;
        if (listener != null) {
            listener.renderPassOpened(width, height);
        }
    }

    /**
     * Observes the texture the game presents, after every render pass has
     * closed. The compatibility layer uses this for bounded frame probes: it
     * is the only point where the final image is guaranteed to be readable
     * without a pass still holding the texture as a render target.
     */
    public interface PresentListener {
        /** Called just before the texture is presented. */
        void presented(GpuTextureView textureView, long present);
    }

    private static volatile @Nullable PresentListener presentListener;

    /** Installs the compatibility-layer present listener, or null to clear it. */
    public static void installPresentListener(@Nullable PresentListener listener) {
        presentListener = listener;
    }

    /** Notifies the listener of the texture about to be presented. */
    public static void notePresented(GpuTextureView textureView, long present) {
        PresentListener listener = presentListener;
        if (listener != null) {
            listener.presented(textureView, present);
        }
    }

    /**
     * Resolves a shader texture slot that the render pass itself never bound,
     * from GL state associated with the pipeline's GL program (sampler unit
     * assignment and texture/sampler bindings on that unit). Mods that own a
     * sampler through raw GL calls use this path when the engine pipeline
     * metadata does not declare it as a render-pass texture.
     */
    public interface EngineSamplerResolver {
        @Nullable EngineSamplerBinding resolve(RenderPipeline pipeline, String samplerName);
    }

    /** One resolved GL texture view and sampler pair. */
    public record EngineSamplerBinding(GpuTextureView view, GpuSampler sampler) {
    }

    private static volatile @Nullable EngineSamplerResolver engineSamplerResolver;

    /** Installs the compatibility-layer engine-sampler resolver, or null to clear it. */
    public static void installEngineSamplerResolver(@Nullable EngineSamplerResolver resolver) {
        engineSamplerResolver = resolver;
    }

    /** Resolves one unbound shader texture slot from the pipeline's GL program state. */
    public static @Nullable EngineSamplerBinding engineSamplerBinding(
        RenderPipeline pipeline, String samplerName) {
        EngineSamplerResolver resolver = engineSamplerResolver;
        return resolver == null ? null : resolver.resolve(pipeline, samplerName);
    }

    /**
     * Resolves the {@link GlRenderPipeline} wrapper (GL program plus sampler
     * metadata) for an engine pipeline. Installed by the compatibility layer;
     * absent when the layer is not on the classpath.
     */
    public interface EnginePipelineResolver {
        @Nullable GlRenderPipeline resolve(RenderPipeline pipeline);
    }

    private static volatile @Nullable EnginePipelineResolver enginePipelineResolver;

    /** Installs the compatibility-layer pipeline resolver, or null to clear it. */
    public static void installEnginePipelineResolver(@Nullable EnginePipelineResolver resolver) {
        enginePipelineResolver = resolver;
    }

    /** The engine pipeline's GL wrapper, or null when unavailable. */
    public static @Nullable GlRenderPipeline resolveEnginePipeline(RenderPipeline pipeline) {
        EnginePipelineResolver resolver = enginePipelineResolver;
        return resolver == null || pipeline == null ? null : resolver.resolve(pipeline);
    }

    /**
     * Runs one engine render-pass draw through the inherited GL encoder path so
     * mod mixins on {@code GlCommandEncoder}/{@code GlRenderPass} observe it.
     * Returns true when the chain consumed the draw.
     */
    public interface ChainDrawExecutor {
        boolean executeDraw(
            GlRenderPass pass,
            boolean indexed,
            int first,
            int count,
            int baseVertex,
            int instanceCount,
            VertexFormat.IndexType indexType);
    }

    private static volatile @Nullable ChainDrawExecutor chainDrawExecutor;

    /** Installs the compatibility-layer chain draw executor, or null to clear it. */
    public static void installChainDrawExecutor(@Nullable ChainDrawExecutor executor) {
        chainDrawExecutor = executor;
    }

    /** The installed chain draw executor, or null when compatibility is absent. */
    public static @Nullable ChainDrawExecutor chainDrawExecutor() {
        return chainDrawExecutor;
    }

    /**
     * Reports whether any loaded mod modified the GL encoder or render-pass
     * classes with mixins, which is the condition under which engine draws are
     * routed through the inherited chain.
     */
    public interface ChainModeQuery {
        boolean hooksPresent();
    }

    private static volatile @Nullable ChainModeQuery chainModeQuery;

    /** Installs the hook-detection query, or null to clear it. */
    public static void installChainModeQuery(@Nullable ChainModeQuery query) {
        chainModeQuery = query;
    }

    /** True when a mod mixin targets the GL encoder or render pass. */
    public static boolean chainDrawHooks() {
        ChainModeQuery query = chainModeQuery;
        return query != null && query.hooksPresent();
    }

    /**
     * Native draw destination for raw GL draws issued while a chain draw is
     * executing. The sink's render pass owns the pipeline, attachments,
     * uniforms and vertex/index buffers; the raw GL draw only supplies the
     * primitive counts and offsets.
     */
    public interface EngineDrawSink {
        boolean acceptsPipeline(RenderPipeline pipeline);

        void drawIndexed(
            int mode, int typeGL, int count, int firstIndex, int baseVertex, int instances);

        void drawArrays(int mode, int firstVertex, int vertexCount, int instances);

        /**
         * Issues a batch of indexed draws that share one pipeline and one set
         * of pass bindings. Commands are packed four ints each: firstIndex,
         * indexCount, baseVertex, instanceCount. The default forwards each
         * command to {@link #drawIndexed}; sinks with a native batch path
         * override it to apply bindings once for the whole batch.
         */
        default void drawIndexedBatch(
            int mode, int typeGL, int[] commands, int commandCount) {
            for (int i = 0; i < commandCount; ++i) {
                int at = i * 4;
                drawIndexed(
                    mode, typeGL, commands[at + 1], commands[at], commands[at + 2],
                    commands[at + 3]);
            }
        }

        /**
         * Issues a batch of non-indexed draws that share one pipeline and one
         * set of pass bindings. Commands are packed three ints each:
         * firstVertex, vertexCount, instanceCount.
         */
        default void drawArraysBatch(int mode, int[] commands, int commandCount) {
            for (int i = 0; i < commandCount; ++i) {
                int at = i * 3;
                drawArrays(mode, commands[at], commands[at + 1], commands[at + 2]);
            }
        }
    }

    private static volatile @Nullable EngineDrawSink engineDrawSink;

    /** The active engine draw sink, or null when no chain draw is running. */
    public static @Nullable EngineDrawSink engineDrawSink() {
        return engineDrawSink;
    }

    /** Pushes a sink for the duration of one chain draw and returns the previous one. */
    public static @Nullable EngineDrawSink pushEngineDrawSink(EngineDrawSink sink) {
        EngineDrawSink previous = engineDrawSink;
        engineDrawSink = sink;
        return previous;
    }

    /** Restores the previous engine draw sink. */
    public static void popEngineDrawSink(@Nullable EngineDrawSink previous) {
        engineDrawSink = previous;
    }

    /**
     * Allocates and registers a synthetic GL name for an engine-owned buffer,
     * so mods that cast a {@code GpuBuffer} to {@code GlBuffer} and pass its
     * handle to raw GL calls name the same buffer the compatibility layer
     * tracks. Implemented by the compatibility layer.
     */
    public interface EngineBufferBridge {
        int allocateBufferId(long size);

        boolean registerBuffer(int id, GpuBuffer buffer, long size);

        void unregisterBuffer(int id);
    }

    private static volatile @Nullable EngineBufferBridge engineBufferBridge;
    private static final java.util.concurrent.atomic.AtomicInteger FALLBACK_BUFFER_IDS =
        new java.util.concurrent.atomic.AtomicInteger(0x40000000);

    /** Installs the compatibility-layer engine buffer bridge, or null to clear it. */
    public static void installEngineBufferBridge(@Nullable EngineBufferBridge bridge) {
        engineBufferBridge = bridge;
    }

    /** Allocates a synthetic GL buffer name for an engine buffer. */
    public static int allocateEngineBufferId(long size) {
        EngineBufferBridge bridge = engineBufferBridge;
        if (bridge != null) {
            return bridge.allocateBufferId(size);
        }
        // No compatibility layer: the name is only used as an opaque pool key.
        return FALLBACK_BUFFER_IDS.getAndIncrement();
    }

    /** Publishes a constructed engine buffer under its synthetic GL name. */
    public static boolean registerEngineBuffer(int id, GpuBuffer buffer, long size) {
        EngineBufferBridge bridge = engineBufferBridge;
        return bridge != null && bridge.registerBuffer(id, buffer, size);
    }

    /** Drops the synthetic GL name of a closing engine buffer. */
    public static void unregisterEngineBuffer(int id) {
        EngineBufferBridge bridge = engineBufferBridge;
        if (bridge != null) {
            bridge.unregisterBuffer(id);
        }
    }

    /** The synthetic GL name of an engine-owned buffer, or 0 when it has none. */
    public static int engineBufferGlName(@Nullable GpuBuffer buffer) {
        return buffer instanceof Dx11Buffer dx11 ? dx11.glName() : 0;
    }

    /** Records the per-target blend state a compat pipeline was built with. */
    public static synchronized void registerBlendTargets(
        RenderPipeline pipeline, List<CompatBlendTarget> targets) {
        COMPAT_BLENDS.put(pipeline, List.copyOf(targets));
    }

    /** The registered per-target blend list, or null for vanilla pipelines. */
    public static synchronized @Nullable List<CompatBlendTarget> blendTargets(
        RenderPipeline pipeline) {
        return COMPAT_BLENDS.get(pipeline);
    }

    /**
     * Records the exact DXGI formats, byte offsets and stride for a compat
     * format. Called before the pipeline is precompiled, so the native input
     * layout never has to guess from {@link VertexFormatElement} alone.
     */
    public static synchronized void registerVertexLayout(
        VertexFormat format, List<CompatVertexInput> inputs, int stride) {
        registerVertexLayout(format, inputs, stride, new int[] { stride });
    }

    public static synchronized void registerVertexLayout(
        VertexFormat format, List<CompatVertexInput> inputs, int stride, int[] slotStrides) {
        // Copy the slot table: the GL draw path fills it from a reusable array,
        // while the registered layout is consulted later by native compilation.
        COMPAT_LAYOUTS.put(format, new CompatVertexLayout(
            inputs, stride, slotStrides == null ? new int[] { stride } : slotStrides.clone()));
    }

    public static synchronized void registerVertexLayout(
        RenderPipeline pipeline, List<CompatVertexInput> inputs, int stride,
        int[] slotStrides) {
        if (pipeline != null) {
            PIPELINE_LAYOUTS.put(
                pipeline, new CompatVertexLayout(
                    inputs, stride,
                    slotStrides == null ? new int[] { stride } : slotStrides.clone()));
        }
    }

    /** The registered format-level native layout, or null for vanilla formats. */
    public static synchronized @Nullable CompatVertexLayout vertexLayout(VertexFormat format) {
        return COMPAT_LAYOUTS.get(format);
    }

    /**
     * The native layout for one built pipeline; falls back to the format-level
     * registration so engines that only registered by {@link VertexFormat}
     * keep working.
     */
    public static synchronized @Nullable CompatVertexLayout vertexLayout(RenderPipeline pipeline) {
        CompatVertexLayout layout = PIPELINE_LAYOUTS.get(pipeline);
        if (layout != null) {
            return layout;
        }
        return pipeline == null ? null : COMPAT_LAYOUTS.get(pipeline.getVertexFormat());
    }

    /**
     * Maps one GL attribute pointer description to its DXGI input format.
     *
     * <p>{@code integer} selects UINT/SINT formats for
     * {@code glVertexAttribIPointer}; otherwise the attribute feeds a float
     * shader input and uses UNORM/SNORM/FLOAT.  A float pointer with
     * {@code normalized=false} carries the raw integer value (GL converts it
     * to float), which needs the same UINT/SINT format: D3D11's input
     * assembler cannot convert raw integers to float, so the generated HLSL
     * declares an integer member and converts it in the shader body (see
     * {@link CompatVertexInput#integerToFloat()}).  Counts without a matching
     * DXGI width (3 for 8/16-bit components) use the 4-component format and
     * read one padding component, which the shader ignores.</p>
     */
    public static int compatDxgiFormat(
        VertexFormatElement.Type type, int count, boolean normalized, boolean integer) {
        int components = Math.max(1, Math.min(4, count));
        // Raw (un-normalized) values are delivered as integers whatever the
        // shader-side type; only an explicitly normalized float pointer uses
        // the UNORM/SNORM conversion.
        boolean raw = integer || !normalized;
        return switch (type) {
            case FLOAT -> switch (components) {
                case 1 -> 41;   // DXGI_FORMAT_R32_FLOAT
                case 2 -> 16;   // DXGI_FORMAT_R32G32_FLOAT
                case 3 -> 6;    // DXGI_FORMAT_R32G32B32_FLOAT
                default -> 2;   // DXGI_FORMAT_R32G32B32A32_FLOAT
            };
            case UBYTE -> raw
                ? switch (components) {
                    case 1 -> 62;   // R8_UINT
                    case 2 -> 50;   // R8G8_UINT
                    default -> 30;  // R8G8B8A8_UINT
                }
                : switch (components) {
                    case 1 -> 61;   // R8_UNORM
                    case 2 -> 49;   // R8G8_UNORM
                    default -> 28;  // R8G8B8A8_UNORM
                };
            case BYTE -> raw
                ? switch (components) {
                    case 1 -> 64;   // R8_SINT
                    case 2 -> 52;   // R8G8_SINT
                    default -> 32;  // R8G8B8A8_SINT
                }
                : switch (components) {
                    case 1 -> 63;   // R8_SNORM
                    case 2 -> 51;   // R8G8_SNORM
                    default -> 31;  // R8G8B8A8_SNORM
                };
            case USHORT -> raw
                ? switch (components) {
                    case 1 -> 57;   // R16_UINT
                    case 2 -> 36;   // R16G16_UINT
                    default -> 12;  // R16G16B16A16_UINT
                }
                : switch (components) {
                    case 1 -> 56;   // R16_UNORM
                    case 2 -> 35;   // R16G16_UNORM
                    default -> 11;  // R16G16B16A16_UNORM
                };
            case SHORT -> raw
                ? switch (components) {
                    case 1 -> 59;   // R16_SINT
                    case 2 -> 38;   // R16G16_SINT
                    default -> 14;  // R16G16B16A16_SINT
                }
                : switch (components) {
                    case 1 -> 58;   // R16_SNORM
                    case 2 -> 37;   // R16G16_SNORM
                    default -> 13;  // R16G16B16A16_SNORM
                };
            case UINT -> switch (components) {
                case 1 -> 42;   // R32_UINT
                case 2 -> 17;   // R32G32_UINT
                case 3 -> 7;    // R32G32B32_UINT
                default -> 3;   // R32G32B32A32_UINT
            };
            case INT -> switch (components) {
                case 1 -> 43;   // R32_SINT
                case 2 -> 18;   // R32G32_SINT
                case 3 -> 8;    // R32G32B32_SINT
                default -> 4;   // R32G32B32A32_SINT
            };
        };
    }

    /**
     * Builds the {@link RenderPipeline} that draws the program with the given
     * vertex layout, primitive mode and fixed-function state. Callers cache
     * pipelines by their own state key; this only assembles and precompiles.
     */
    private static int nextPipelineLocation;

    /**
     * Builds an identifier in the compat namespace. Never hand a
     * {@code namespace:path} string to a Mojang String overload:
     * {@code RenderPipeline.Builder.withLocation(String)},
     * {@code withVertexShader(String)} and {@code withFragmentShader(String)}
     * all call {@code Identifier.withDefaultNamespace}, which treats the whole
     * argument as a path under {@code minecraft}. That produced
     * {@code minecraft:gl4dx11-glcompat:pipelines/...} and failed identifier
     * validation on the first raw-GL chunk draw.
     */
    private static Identifier syntheticId(String path) {
        return Identifier.fromNamespaceAndPath(SHADER_NAMESPACE, path);
    }

    /** Sampler register plan for a pipeline, or null when it uses direct slots. */
    /**
     * Returns the sampler register plan for {@code pipeline}, or an empty map
     * when the pipeline keeps the direct name -> slot mapping.  Vanilla
     * pipelines (and compat programs within the register limit) never have a
     * plan, so this must never return {@code null}: the shader compiler reads
     * it while precompiling those pipelines at startup.
     */
    static Map<String, Integer> samplerPlan(RenderPipeline pipeline) {
        Map<String, Integer> plan = SAMPLER_PLANS.get(pipeline);
        return plan == null ? Map.of() : plan;
    }

    static void registerSamplerPlan(
        RenderPipeline pipeline, @Nullable Map<String, Integer> samplerSlots) {
        if (samplerSlots == null || samplerSlots.isEmpty()) {
            return;
        }
        SAMPLER_PLANS.put(pipeline, Map.copyOf(samplerSlots));
    }

    /** Per-sampler texture swizzle plan for a pipeline; empty when identity. */
    public static Map<String, int[]> samplerSwizzles(RenderPipeline pipeline) {
        Map<String, int[]> plan = SAMPLER_SWIZZLES.get(pipeline);
        return plan == null ? Map.of() : plan;
    }

    static void registerSamplerSwizzles(
        RenderPipeline pipeline, @Nullable Map<String, int[]> swizzles) {
        if (swizzles == null || swizzles.isEmpty()) {
            return;
        }
        Map<String, int[]> copy = new HashMap<>();
        for (Map.Entry<String, int[]> entry : swizzles.entrySet()) {
            int[] value = entry.getValue();
            if (value == null || value.length != 4) {
                continue;
            }
            copy.put(entry.getKey(), value.clone());
        }
        if (!copy.isEmpty()) {
            SAMPLER_SWIZZLES.put(pipeline, java.util.Collections.unmodifiableMap(copy));
        }
    }

    /** Native texel-buffer format ordinals for a pipeline; empty when absent. */
    public static Map<String, Integer> texelNativeFormats(RenderPipeline pipeline) {
        Map<String, Integer> plan = TEXEL_NATIVE_FORMATS.get(pipeline);
        return plan == null ? Map.of() : plan;
    }

    static void registerTexelNativeFormats(
        RenderPipeline pipeline, @Nullable Map<String, Integer> formats) {
        if (formats == null || formats.isEmpty()) {
            return;
        }
        TEXEL_NATIVE_FORMATS.put(pipeline, Map.copyOf(formats));
    }

    /** Exact D3D11 depth comparison override for a pipeline, or null. */
    static @Nullable Integer depthFuncOverride(RenderPipeline pipeline) {
        return DEPTH_FUNC_OVERRIDES.get(pipeline);
    }

    static void registerDepthFuncOverride(RenderPipeline pipeline, int d3dFunc) {
        DEPTH_FUNC_OVERRIDES.put(pipeline, d3dFunc);
    }

    /**
     * Clears depth and/or stencil planes of a depth texture.  Used by the GL
     * compatibility layer for {@code glClear(GL_STENCIL_BUFFER_BIT)} and the
     * stencil clear-buffer calls; stencil is skipped natively for depth-only
     * formats.
     */
    public static boolean clearDepthStencilTexture(
        GpuTexture texture,
        boolean clearDepth,
        double depth,
        boolean clearStencil,
        int stencil) {
        if (!(texture instanceof Dx11Texture dx11) || dx11.isClosed()) {
            return false;
        }
        long deviceHandle = nativeDeviceHandle();
        if (deviceHandle == 0L) {
            return false;
        }
        Dx11RenderPass.noteSharedContextChange();
        return Dx11Native.nativeClearDepthStencilTexture(
            deviceHandle, dx11.handle(), clearDepth, depth, clearStencil, stencil);
    }

    /**
     * Creates a sampler that compares against a reference value
     * ({@code GL_TEXTURE_COMPARE_MODE = GL_COMPARE_REF_TO_TEXTURE}), as used
     * by shadow samplers. Returns null when the device is not the D3D11
     * device, so callers can fall back to an ordinary sampler.
     */
    public static @Nullable GpuSampler createComparisonSampler(
        GpuDevice device,
        AddressMode addressModeU,
        AddressMode addressModeV,
        FilterMode minFilter,
        FilterMode magFilter,
        int maxAnisotropy,
        OptionalDouble maxLod,
        int comparisonFunc
    ) {
        if (device instanceof Dx11Device dx11) {
            return Dx11Sampler.allocate(
                dx11,
                addressModeU,
                addressModeV,
                minFilter,
                magFilter,
                maxAnisotropy,
                maxLod,
                comparisonFunc);
        }
        return null;
    }

    /**
     * Creates a native sampler from the full GL sampler state translated by
     * the compatibility layer. Returns null when the device is not D3D11 so
     * callers can use the closest Minecraft sampler approximation.
     */
    public static @Nullable GpuSampler createCompatSampler(
        GpuDevice device,
        int addressU,
        int addressV,
        int addressW,
        int filter,
        int maxAnisotropy,
        float mipLodBias,
        float minLod,
        float maxLod,
        int comparisonFunc,
        float borderR,
        float borderG,
        float borderB,
        float borderA
    ) {
        if (device instanceof Dx11Device dx11) {
            return Dx11Sampler.allocateCompat(
                dx11,
                addressU,
                addressV,
                addressW,
                filter,
                maxAnisotropy,
                mipLodBias,
                minLod,
                maxLod,
                comparisonFunc,
                borderR,
                borderG,
                borderB,
                borderA);
        }
        return null;
    }

    /**
     * Complete sampler state signature for register sharing. Native samplers
     * expose their exact D3D11 description; foreign test/fallback samplers
     * keep the Minecraft-getter signature.
     */
    public static String samplerSignature(@Nullable GpuSampler sampler) {
        if (sampler == null) {
            return "none";
        }
        if (sampler instanceof Dx11Sampler dx11) {
            return dx11.detailedSignature();
        }
        return sampler.getAddressModeU().ordinal() + "/" + sampler.getAddressModeV().ordinal()
            + "/" + sampler.getMinFilter().ordinal() + "/" + sampler.getMagFilter().ordinal()
            + "/" + sampler.getMaxAnisotropy() + "/" + sampler.getMaxLod();
    }

    /**
     * Drops a named binding from a D3D11 render pass. Used when a GL sampler
     * loses its backing buffer texture so the previously set slice does not
     * remain visible to later draws.
     */
    public static void clearPassUniform(RenderPass pass, String name) {
        if (pass instanceof Dx11RenderPass dx11) {
            dx11.clearUniform(name);
        }
    }

    /** Propagates the GL constant blend colour to a D3D11 render pass. */
    public static void setPassBlendFactor(
        RenderPass pass, float r, float g, float b, float a) {
        if (pass instanceof Dx11RenderPass dx11) {
            dx11.setBlendFactor(r, g, b, a);
        }
    }

    /** Propagates GL_FRAMEBUFFER_SRGB to a D3D11 render pass. */
    public static void setPassSrgbWrite(RenderPass pass, boolean enabled) {
        if (pass instanceof Dx11RenderPass dx11) {
            dx11.setSrgbWrite(enabled);
        }
    }

    /**
     * GL-correct clear of one colour attachment view. Returns false when the
     * view is not backed by the D3D11 device, so the caller can use the
     * compatibility encoder's whole-texture fallback instead.
     */
    public static boolean clearColorViewEx(
        GpuTextureView view,
        float r, float g, float b, float a,
        boolean hasRect, int x, int y, int width, int height,
        int mask, boolean srgb) {
        if (!(view instanceof Dx11TextureView dx11) || dx11.isClosed()) {
            return false;
        }
        long deviceHandle = nativeDeviceHandle();
        if (deviceHandle == 0L) {
            return false;
        }
        Dx11RenderPass.noteSharedContextChange();
        return Dx11Native.nativeClearColorViewEx(
            deviceHandle, dx11.handle(), r, g, b, a,
            hasRect, x, y, width, height, mask, srgb);
    }

    /**
     * Replaces the storage of an engine-owned D3D11 texture so a GL
     * {@code glTexImage2D} redefinition (format or storage change) stays
     * visible through the existing engine texture and every view that was
     * created from it. Returns false when the texture is not a live D3D11
     * engine texture.
     */
    public static boolean redefineEngineTexture(
        GpuTexture texture,
        int nativeFormatOrdinal,
        int nativeBytesPerPixel,
        int width,
        int height,
        int mipLevels) {
        if (!(texture instanceof Dx11Texture dx11) || dx11.isClosed()) {
            return false;
        }
        Dx11RenderPass.noteSharedContextChange();
        dx11.redefineStorage(
            nativeFormatOrdinal, nativeBytesPerPixel, width, height, mipLevels);
        return true;
    }

    /**
     * GL-correct depth/stencil clear of one attachment view, honouring the GL
     * write masks and scissor rectangle.
     */
    public static boolean clearDepthStencilViewEx(
        GpuTextureView view,
        boolean clearDepth, float depth, boolean depthMask,
        boolean clearStencil, int stencil, int stencilWriteMask,
        boolean hasRect, int x, int y, int width, int height) {
        if (!(view instanceof Dx11TextureView dx11) || dx11.isClosed()) {
            return false;
        }
        long deviceHandle = nativeDeviceHandle();
        if (deviceHandle == 0L) {
            return false;
        }
        Dx11RenderPass.noteSharedContextChange();
        return Dx11Native.nativeClearDepthStencilViewEx(
            deviceHandle, dx11.handle(), clearDepth, depth, depthMask,
            clearStencil, stencil, stencilWriteMask,
            hasRect, x, y, width, height);
    }

    /**
     * Returns the native SRV description (format, view dimension, mip range,
     * underlying texture size and mip count) for a compat texture view. The
     * mip range decides which texel a sample reads and is not visible from the
     * GL-side view object.
     */
    public static @Nullable String describeTextureView(@Nullable GpuTextureView view) {
        if (view instanceof Dx11TextureView dx11) {
            return Dx11Native.nativeDescribeTextureView(dx11.handle());
        }
        return null;
    }

    /** Returns the native sampler description (filter, address, LOD range). */
    public static @Nullable String describeSampler(@Nullable GpuSampler sampler) {
        if (sampler instanceof Dx11Sampler dx11) {
            return Dx11Native.nativeDescribeSampler(dx11.handle());
        }
        return null;
    }

    /**
     * Assigns D3D11 sampler registers to the active samplers of one program.
     *
     * <p>D3D11 exposes 16 sampler registers.  A program that binds more than
     * that is still valid GL as long as its samplers use at most 16 distinct
     * states, so names whose state signature matches share a register.  The
     * signature is opaque here (the caller derives it from the actual bound
     * sampler objects); equal signatures are assumed to describe equal
     * sampler states.</p>
     *
     * @param names      active sampler names in binding order
     * @param signatures state signature per name, same order
     * @return name -> register, or null when the program fits without grouping
     */
    public static @Nullable Map<String, Integer> groupSamplerSlots(
        List<String> names, List<String> signatures) {
        if (names.size() <= MAX_SAMPLER_SLOTS) {
            return null;
        }
        Map<String, Integer> registerBySignature = new HashMap<>();
        Map<String, Integer> registers = new LinkedHashMap<>();
        int used = 0;
        int overflow = 0;
        for (int i = 0; i < names.size(); ++i) {
            String signature = i < signatures.size() ? signatures.get(i) : "";
            Integer register = registerBySignature.get(signature);
            if (register == null) {
                if (used < MAX_SAMPLER_SLOTS) {
                    register = used++;
                    registerBySignature.put(signature, register);
                } else {
                    // More than 16 distinct states cannot be expressed; keep
                    // the draw working by sharing the last register instead of
                    // failing shader compilation.
                    ++overflow;
                    register = 0;
                }
            }
            registers.put(names.get(i), register);
        }
        String plan = names.size() + ":" + used + ":" + overflow;
        if (LOGGED_SAMPLER_PLANS.size() < 32 && LOGGED_SAMPLER_PLANS.add(plan)) {
            LOGGER.info(
                "[glcompat] sampler registers: {} active samplers, {} distinct states, {} of {} "
                    + "D3D11 registers used{}",
                names.size(),
                used,
                used,
                MAX_SAMPLER_SLOTS,
                overflow > 0 ? " (" + overflow + " samplers share register 0)" : "");
        }
        return registers;
    }

    public static synchronized RenderPipeline buildPipeline(
        GlProgramHandle program,
        VertexFormat vertexFormat,
        List<CompatVertexInput> inputs,
        int stride,
        VertexFormat.Mode mode,
        DepthTestFunction depthTest,
        boolean depthWrite,
        @Nullable BlendFunction blend,
        boolean cull,
        boolean writeColor,
        boolean writeAlpha,
        boolean wireframe,
        float depthBiasFactor,
        float depthBiasUnits,
        boolean colorLogicOrReverse) {
        return buildPipeline(
            program, vertexFormat, inputs, stride, mode, depthTest, depthWrite, blend, null,
            cull, writeColor, writeAlpha, wireframe, depthBiasFactor, depthBiasUnits,
            colorLogicOrReverse, null);
    }

    public static synchronized RenderPipeline buildPipeline(
        GlProgramHandle program,
        VertexFormat vertexFormat,
        List<CompatVertexInput> inputs,
        int stride,
        VertexFormat.Mode mode,
        DepthTestFunction depthTest,
        boolean depthWrite,
        @Nullable BlendFunction blend,
        @Nullable List<CompatBlendTarget> blendTargets,
        boolean cull,
        boolean writeColor,
        boolean writeAlpha,
        boolean wireframe,
        float depthBiasFactor,
        float depthBiasUnits,
        boolean colorLogicOrReverse,
        @Nullable Map<String, Integer> samplerSlots) {
        return buildPipeline(
            program, vertexFormat, inputs, stride, mode, depthTest, depthWrite, blend,
            blendTargets, cull, writeColor, writeAlpha, wireframe, depthBiasFactor,
            depthBiasUnits, colorLogicOrReverse, samplerSlots, null, 0);
    }

    public static synchronized RenderPipeline buildPipeline(
        GlProgramHandle program,
        VertexFormat vertexFormat,
        List<CompatVertexInput> inputs,
        int stride,
        VertexFormat.Mode mode,
        DepthTestFunction depthTest,
        boolean depthWrite,
        @Nullable BlendFunction blend,
        @Nullable List<CompatBlendTarget> blendTargets,
        boolean cull,
        boolean writeColor,
        boolean writeAlpha,
        boolean wireframe,
        float depthBiasFactor,
        float depthBiasUnits,
        boolean colorLogicOrReverse,
        @Nullable Map<String, Integer> samplerSlots,
        @Nullable Map<String, int[]> samplerSwizzles,
        int depthFuncOverride) {
        return buildPipeline(
            program, vertexFormat, inputs, stride, mode, depthTest, depthWrite, blend,
            blendTargets, cull, writeColor, writeAlpha, wireframe, depthBiasFactor,
            depthBiasUnits, colorLogicOrReverse, samplerSlots, samplerSwizzles,
            depthFuncOverride, new int[] { stride });
    }

    public static synchronized RenderPipeline buildPipeline(
        GlProgramHandle program,
        VertexFormat vertexFormat,
        List<CompatVertexInput> inputs,
        int stride,
        VertexFormat.Mode mode,
        DepthTestFunction depthTest,
        boolean depthWrite,
        @Nullable BlendFunction blend,
        @Nullable List<CompatBlendTarget> blendTargets,
        boolean cull,
        boolean writeColor,
        boolean writeAlpha,
        boolean wireframe,
        float depthBiasFactor,
        float depthBiasUnits,
        boolean colorLogicOrReverse,
        @Nullable Map<String, Integer> samplerSlots,
        @Nullable Map<String, int[]> samplerSwizzles,
        int depthFuncOverride,
        int[] slotStrides) {
        return buildPipeline(
            program, vertexFormat, inputs, stride, mode, depthTest, depthWrite, blend,
            blendTargets, cull, writeColor, writeAlpha, wireframe, depthBiasFactor,
            depthBiasUnits, colorLogicOrReverse, samplerSlots, samplerSwizzles,
            depthFuncOverride, slotStrides, null, null);
    }

    public static synchronized RenderPipeline buildPipeline(
        GlProgramHandle program,
        VertexFormat vertexFormat,
        List<CompatVertexInput> inputs,
        int stride,
        VertexFormat.Mode mode,
        DepthTestFunction depthTest,
        boolean depthWrite,
        @Nullable BlendFunction blend,
        @Nullable List<CompatBlendTarget> blendTargets,
        boolean cull,
        boolean writeColor,
        boolean writeAlpha,
        boolean wireframe,
        float depthBiasFactor,
        float depthBiasUnits,
        boolean colorLogicOrReverse,
        @Nullable Map<String, Integer> samplerSlots,
        @Nullable Map<String, int[]> samplerSwizzles,
        int depthFuncOverride,
        int[] slotStrides,
        @Nullable Map<String, TextureFormat> texelBufferFormats,
        @Nullable Map<String, Integer> texelNativeFormats) {
        RenderPipeline.Builder pipeline = RenderPipeline.builder()
            .withLocation(syntheticId("pipelines/" + program.id() + "/" + (++nextPipelineLocation)))
            .withVertexShader(program.vertexId())
            .withFragmentShader(program.fragmentId())
            .withUniform(UNIFORM_BLOCK, UniformType.UNIFORM_BUFFER)
            .withVertexFormat(vertexFormat, mode)
            .withDepthTestFunction(depthTest)
            .withDepthWrite(depthWrite)
            .withCull(cull)
            .withColorWrite(writeColor, writeAlpha)
            .withPolygonMode(wireframe ? PolygonMode.WIREFRAME : PolygonMode.FILL);
        if (depthBiasFactor != 0.0f || depthBiasUnits != 0.0f) {
            pipeline.withDepthBias(depthBiasFactor, depthBiasUnits);
        }
        if (colorLogicOrReverse) {
            pipeline.withColorLogic(com.mojang.blaze3d.platform.LogicOp.OR_REVERSE);
        }
        // Explicit blocks keep their GL names; the native pipeline resolves
        // them by name from SPIR-V reflection, and draws bind the buffer the
        // mod attached with glBindBufferBase/glBindBufferRange.
        for (String block : program.uniformBlockNames()) {
            pipeline.withUniform(block, UniformType.UNIFORM_BUFFER);
        }
        if (blend == null && blendTargets != null) {
            // A single RenderPipeline blend function is still useful metadata
            // (and the legacy native path's fallback); pick the first target
            // that actually blends.
            for (CompatBlendTarget target : blendTargets) {
                if (target.blend()) {
                    blend = target.function();
                    break;
                }
            }
        }
        if (blend != null) {
            pipeline.withBlend(blend);
        } else {
            pipeline.withoutBlend();
        }
        for (String sampler : program.samplerNames()) {
            TextureFormat texelFormat =
                texelBufferFormats == null ? null : texelBufferFormats.get(sampler);
            if (texelFormat != null) {
                pipeline.withUniform(sampler, UniformType.TEXEL_BUFFER, texelFormat);
            } else {
                pipeline.withSampler(sampler);
            }
        }
        RenderPipeline built = pipeline.build();
        registerSamplerPlan(built, samplerSlots);
        registerSamplerSwizzles(built, samplerSwizzles);
        registerTexelNativeFormats(built, texelNativeFormats);
        if (depthFuncOverride != 0) {
            registerDepthFuncOverride(built, depthFuncOverride);
        }
        // The native pipeline asks for this layout while precompiling; it must
        // be registered before the first compile.  The pipeline-keyed entry is
        // authoritative because the same VertexFormat can be filled from
        // different VAO binding points/strides; the format entry remains the
        // fallback for callers that only have a format.
        registerVertexLayout(built, inputs, stride, slotStrides);
        registerVertexLayout(vertexFormat, inputs, stride, slotStrides);
        if (blendTargets != null) {
            registerBlendTargets(built, blendTargets);
        }
        // Make the compat source authoritative before the first compile so the
        // lazy path resolves the synthetic ids even without an explicit
        // precompile.
        GpuDevice device = device();
        if (device != null) {
            device.precompilePipeline(built, compatShaderSource());
        }
        return built;
    }

    /**
     * The {@link ShaderSource} the device resolves shaders through once compat
     * sources exist: synthetic compat ids resolve to the wrapped GLSL, all
     * other ids delegate to the vanilla source captured at device init.
     */
    public static ShaderSource compatShaderSource() {
        ShaderSource source = delegatingSource;
        if (source == null) {
            source = new DelegatingSource();
            delegatingSource = source;
        }
        return source;
    }

    /**
     * Registers a DXGI input-layout format for a vertex element the compat
     * layer feeds with normalized data (the default mapping only knows the
     * integer formats, which D3D11 rejects against float shader inputs).
     */
    public static void overrideVertexElementFormat(
        com.mojang.blaze3d.vertex.VertexFormatElement element, int dxgiFormat) {
        Dx11Device.overrideDxgiFormat(element, dxgiFormat);
    }

    /** Test hook: clears every registered program. */
    static synchronized void resetForTest() {
        compatSources.clear();
        PIPELINE_LAYOUTS.clear();
        delegatingSource = null;
        nextProgramId = 0;
        nextPipelineLocation = 0;
    }

    private static Map<String, Integer> uniformMap(Dx11IntermediaryShaderModule module) {
        for (Dx11IntermediaryShaderModule.SpvUniformBuffer buffer : module.uniformBuffers()) {
            if (UNIFORM_BLOCK.equals(buffer.name())) {
                Map<String, Integer> map = new LinkedHashMap<>();
                for (int i = 0; i < buffer.memberNames().length; ++i) {
                    map.put(buffer.memberNames()[i], buffer.memberOffsets()[i]);
                }
                return map;
            }
        }
        return Map.of();
    }

    /** Reflected SPIRV-Cross member descriptions for one block. */
    private static List<Dx11IntermediaryShaderModule.SpvBlockMember> blockMembers(
        Dx11IntermediaryShaderModule.SpvUniformBuffer buffer) {
        if (!buffer.members().isEmpty()) {
            return buffer.members();
        }
        List<Dx11IntermediaryShaderModule.SpvBlockMember> fallback = new ArrayList<>();
        int[] offsets = buffer.memberOffsets();
        String[] names = buffer.memberNames();
        for (int i = 0; i < names.length; ++i) {
            fallback.add(new Dx11IntermediaryShaderModule.SpvBlockMember(
                names[i], i < offsets.length ? offsets[i] : 0, 4, 0x1406, 1, 0, 0, false));
        }
        return fallback;
    }

    private static Dx11IntermediaryShaderModule.@Nullable SpvUniformBuffer findBlock(
        List<Dx11IntermediaryShaderModule> stages, String name) {
        for (Dx11IntermediaryShaderModule stage : stages) {
            for (Dx11IntermediaryShaderModule.SpvUniformBuffer buffer : stage.uniformBuffers()) {
                if (name.equals(buffer.name())) {
                    return buffer;
                }
            }
        }
        return null;
    }

    private static int samplerType(
        List<Dx11IntermediaryShaderModule> stages, String name) {
        for (Dx11IntermediaryShaderModule stage : stages) {
            for (Dx11IntermediaryShaderModule.SpvSampler sampler : stage.samplers()) {
                if (name.equals(sampler.name())) {
                    return sampler.glType();
                }
            }
        }
        return 0x8B5E;                                     // GL_SAMPLER_2D
    }

    private static int imageType(
        List<Dx11IntermediaryShaderModule> stages, String name) {
        for (Dx11IntermediaryShaderModule stage : stages) {
            for (Dx11IntermediaryShaderModule.SpvStorageImage image : stage.storageImages()) {
                if (name.equals(image.name())) {
                    return image.glType();
                }
            }
        }
        return 0x9050;                                     // GL_IMAGE_2D
    }

    /**
     * Builds the active uniform list in stable enumeration order: default
     * (synthetic block) members, explicit block members grouped by block,
     * samplers and storage images.
     */
    private static List<ActiveUniformInfo> buildActiveUniforms(
        List<Dx11IntermediaryShaderModule> stages,
        List<String> samplerNames,
        List<String> imageNames,
        List<String> blockNames) {
        List<ActiveUniformInfo> out = new ArrayList<>();
        LinkedHashMap<String, Dx11IntermediaryShaderModule.SpvBlockMember> defaults =
            new LinkedHashMap<>();
        for (Dx11IntermediaryShaderModule stage : stages) {
            for (Dx11IntermediaryShaderModule.SpvUniformBuffer buffer : stage.uniformBuffers()) {
                if (!UNIFORM_BLOCK.equals(buffer.name())) {
                    continue;
                }
                for (Dx11IntermediaryShaderModule.SpvBlockMember member : blockMembers(buffer)) {
                    defaults.putIfAbsent(member.name(), member);
                }
            }
        }
        for (Dx11IntermediaryShaderModule.SpvBlockMember member : defaults.values()) {
            int size = Math.max(1, member.arraySize());
            out.add(new ActiveUniformInfo(
                member.name(), member.glType(), size, -1, -1,
                size > 1 ? member.arrayStride() : 0,
                member.matrixStride(), member.rowMajor(), member.offset()));
        }
        for (int blockIndex = 0; blockIndex < blockNames.size(); ++blockIndex) {
            String blockName = blockNames.get(blockIndex);
            Dx11IntermediaryShaderModule.SpvUniformBuffer block = findBlock(stages, blockName);
            if (block == null) {
                continue;
            }
            for (Dx11IntermediaryShaderModule.SpvBlockMember member : blockMembers(block)) {
                int size = Math.max(1, member.arraySize());
                out.add(new ActiveUniformInfo(
                    blockName + "." + member.name(), member.glType(), size,
                    blockIndex, member.offset(), member.arrayStride(),
                    member.matrixStride(), member.rowMajor(), -1));
            }
        }
        for (int i = 0; i < samplerNames.size(); ++i) {
            String name = samplerNames.get(i);
            out.add(new ActiveUniformInfo(
                name, samplerType(stages, name), 1, -1, -1, 0, 0, false,
                1_000_000 + i));
        }
        for (int i = 0; i < imageNames.size(); ++i) {
            String name = imageNames.get(i);
            out.add(new ActiveUniformInfo(
                name, imageType(stages, name), 1, -1, -1, 0, 0, false,
                2_000_000 + i));
        }
        return List.copyOf(out);
    }

    private static List<UniformBlockInfo> buildUniformBlocks(
        List<String> blockNames,
        Dx11IntermediaryShaderModule vertex,
        Dx11IntermediaryShaderModule fragment) {
        List<UniformBlockInfo> out = new ArrayList<>();
        for (int i = 0; i < blockNames.size(); ++i) {
            String name = blockNames.get(i);
            int dataSize = 0;
            boolean inVertex = false;
            boolean inFragment = false;
            for (Dx11IntermediaryShaderModule.SpvUniformBuffer buffer : vertex.uniformBuffers()) {
                if (name.equals(buffer.name())) {
                    inVertex = true;
                    dataSize = Math.max(dataSize, buffer.dataSize());
                }
            }
            for (Dx11IntermediaryShaderModule.SpvUniformBuffer buffer : fragment.uniformBuffers()) {
                if (name.equals(buffer.name())) {
                    inFragment = true;
                    dataSize = Math.max(dataSize, buffer.dataSize());
                }
            }
            if (dataSize == 0 && (inVertex || inFragment)) {
                Dx11IntermediaryShaderModule.SpvUniformBuffer block = findBlock(
                    List.of(vertex, fragment), name);
                if (block != null) {
                    for (var member : blockMembers(block)) {
                        dataSize = Math.max(dataSize, member.offset() + Math.max(16, member.size()));
                    }
                }
            }
            out.add(new UniformBlockInfo(i, name, dataSize, inVertex, inFragment, false));
        }
        return List.copyOf(out);
    }

    private static final Pattern ATTRIBUTE_TYPED_DECL = Pattern.compile(
        "(?m)^\\s*(?:layout\\s*\\([^)]*\\)\\s*)?(?:in|attribute)\\s+"
            + "(?:(?:highp|mediump|lowp)\\s+)?(\\w+)\\s+(\\w+)\\s*"
            + "(?:\\[\\s*(\\d+)\\s*\\])?\\s*;");

    private static List<ActiveAttributeInfo> buildActiveAttributes(
        String vertexSource, List<String> attributes) {
        Map<String, ActiveAttributeInfo> found = new HashMap<>();
        Matcher matcher = ATTRIBUTE_TYPED_DECL.matcher(vertexSource);
        while (matcher.find()) {
            String glslType = matcher.group(1);
            String name = matcher.group(2);
            int size = 1;
            if (matcher.group(3) != null) {
                try {
                    size = Math.max(1, Integer.parseInt(matcher.group(3)));
                } catch (NumberFormatException ignored) {
                    size = 1;
                }
            }
            found.putIfAbsent(name, new ActiveAttributeInfo(
                name, glslTypeToGl(glslType), size));
        }
        List<ActiveAttributeInfo> out = new ArrayList<>();
        for (String name : attributes) {
            ActiveAttributeInfo info = found.get(name);
            out.add(info != null ? info : new ActiveAttributeInfo(name, 0x1406, 1));
        }
        return List.copyOf(out);
    }

    private static int glslTypeToGl(String type) {
        return switch (type) {
            case "float" -> 0x1406;
            case "vec2" -> 0x8B50;
            case "vec3" -> 0x8B51;
            case "vec4" -> 0x8B52;
            case "int" -> 0x1404;
            case "ivec2" -> 0x8B53;
            case "ivec3" -> 0x8B54;
            case "ivec4" -> 0x8B55;
            case "uint" -> 0x1405;
            case "uvec2" -> 0x8DC6;
            case "uvec3" -> 0x8DC7;
            case "uvec4" -> 0x8DC8;
            case "double" -> 0x140A;
            case "dvec2" -> 0x8FFC;
            case "dvec3" -> 0x8FFD;
            case "dvec4" -> 0x8FFE;
            case "bool" -> 0x8B56;
            case "bvec2" -> 0x8B57;
            case "bvec3" -> 0x8B58;
            case "bvec4" -> 0x8B59;
            case "mat2" -> 0x8B5A;
            case "mat3" -> 0x8B5B;
            case "mat4" -> 0x8B5C;
            case "mat2x3" -> 0x8B65;
            case "mat2x4" -> 0x8B66;
            case "mat3x2" -> 0x8B67;
            case "mat3x4" -> 0x8B68;
            case "mat4x2" -> 0x8B69;
            case "mat4x3" -> 0x8B6A;
            case "dmat2" -> 0x8F46;
            case "dmat3" -> 0x8F47;
            case "dmat4" -> 0x8F48;
            case "dmat2x3" -> 0x8F49;
            case "dmat2x4" -> 0x8F4A;
            case "dmat3x2" -> 0x8F4B;
            case "dmat3x4" -> 0x8F4C;
            case "dmat4x2" -> 0x8F4D;
            case "dmat4x3" -> 0x8F4E;
            default -> 0x1406;
        };
    }

    private static List<String> samplerNames(
        Dx11IntermediaryShaderModule fragment, Dx11IntermediaryShaderModule vertex) {
        List<String> names = new ArrayList<>();
        for (Dx11IntermediaryShaderModule.SpvSampler sampler : fragment.samplers()) {
            if (!names.contains(sampler.name())) {
                names.add(sampler.name());
            }
        }
        for (Dx11IntermediaryShaderModule.SpvSampler sampler : vertex.samplers()) {
            if (!names.contains(sampler.name())) {
                names.add(sampler.name());
            }
        }
        return names;
    }

    /** Buffer textures (SpvDimBuffer samplers) in the same declaration order. */
    private static List<String> bufferSamplerNames(
        Dx11IntermediaryShaderModule fragment, Dx11IntermediaryShaderModule vertex) {
        List<String> names = new ArrayList<>();
        for (Dx11IntermediaryShaderModule.SpvSampler sampler : fragment.samplers()) {
            if (sampler.dimensions() == 5 && !names.contains(sampler.name())) {
                names.add(sampler.name());
            }
        }
        for (Dx11IntermediaryShaderModule.SpvSampler sampler : vertex.samplers()) {
            if (sampler.dimensions() == 5 && !names.contains(sampler.name())) {
                names.add(sampler.name());
            }
        }
        return names;
    }

    /**
     * A literal default uniform initializer. GLSL allows
     * {@code uniform float exposure = 1.0;}; the initializer is illegal inside
     * a block, so it is removed from the member declaration and applied to
     * the generated block buffer instead. Without this the shader would start
     * at zero instead of the value the author declared.
     */
    record UniformDefault(String name, byte[] bytes) {
        UniformDefault {
            bytes = bytes.clone();
        }

        @Override
        public byte[] bytes() {
            return this.bytes.clone();
        }
    }

    record Wrapped(String stripped, List<String> members, List<UniformDefault> defaults) {
        Wrapped {
            members = List.copyOf(members);
            defaults = List.copyOf(defaults);
        }
    }

    /** One parsed default-uniform statement before it is moved into the block. */
    private record ParsedUniform(List<String> members, List<UniformDefault> defaults) {
    }

    /** Splits a block-member declaration into type and name. */
    private static final Pattern MEMBER_DECL = Pattern.compile("^(\\w+)\\s+(\\w+)");

    /**
     * Merges the default-uniform members of both stages into one program-wide
     * block list. A uniform declared by both stages (common in shader packs
     * that merge stages into one program) must appear once: GLSL rejects duplicate member
     * names inside a block. The first declaration wins, matching GL's
     * program-wide uniform identity.
     */
    static String mergeUniformMembers(Wrapped... stages) {
        Map<String, String> byName = new java.util.LinkedHashMap<>();
        for (Wrapped stage : stages) {
            for (String member : stage.members) {
                Matcher matcher = MEMBER_DECL.matcher(member);
                String name = matcher.find() ? matcher.group(2) : member;
                byName.putIfAbsent(name, member);
            }
        }
        return String.join("\n", byName.values());
    }

    /**
     * Merges the literal initializers of both stages by uniform name.
     *
     * <p>The program-wide block has one member per name, so an initializer
     * declared by both stages must also be applied once. The first declaration
     * wins, matching {@link #mergeUniformMembers(Wrapped...)}.</p>
     */
    static List<UniformDefault> mergeUniformDefaults(Wrapped... stages) {
        Map<String, UniformDefault> byName = new java.util.LinkedHashMap<>();
        for (Wrapped stage : stages) {
            for (UniformDefault value : stage.defaults) {
                byName.putIfAbsent(value.name(), value);
            }
        }
        return List.copyOf(byName.values());
    }

    /**
     * Strips default uniform declarations and returns them as block members.
     * Opaque samplers and existing blocks stay in place; the caller injects
     * one std140 block with the program-wide member list.
     *
     * <p>This is a token scanner rather than a regex because real packs write
     * declarations a regex cannot safely own: initializers
     * ({@code uniform bool heavyFog = false;}, illegal inside a block),
     * precision qualifiers ({@code uniform highp float x;}) and several
     * declarators per statement ({@code uniform vec3 a, b[2];}). A scanner
     * also skips comments, so a commented-out {@code uniform} is never moved
     * into the block.</p>
     */
    static Wrapped wrapUniforms(String source) {
        List<String> members = new ArrayList<>();
        List<UniformDefault> defaults = new ArrayList<>();
        StringBuilder stripped = new StringBuilder(source.length());
        int copied = 0;
        int index = 0;
        int length = source.length();
        while (index < length) {
            int commentEnd = skipComment(source, index);
            if (commentEnd != index) {
                index = commentEnd;
                continue;
            }
            char c = source.charAt(index);
            if (!isIdentifierStart(c)) {
                ++index;
                continue;
            }
            int wordStart = index;
            int wordEnd = identifierEnd(source, wordStart);
            if (wordEnd < 0 || wordEnd - wordStart != "uniform".length()
                || !source.regionMatches(wordStart, "uniform", 0, "uniform".length())
                || !atStatementBoundary(source, wordStart)) {
                index = wordEnd < 0 ? wordStart + 1 : wordEnd;
                continue;
            }
            int firstToken = skipTrivia(source, wordEnd);
            int firstEnd = identifierEnd(source, firstToken);
            if (firstEnd < 0) {
                index = wordEnd;
                continue;
            }
            int afterFirstName = skipTrivia(source, firstEnd);
            if (afterFirstName < length && source.charAt(afterFirstName) == '{') {
                // An explicit uniform block: leave its layout and members
                // exactly as written.
                int end = declarationEnd(source, firstEnd);
                index = end < 0 ? wordEnd : end + 1;
                continue;
            }
            int end = declarationEnd(source, wordEnd);
            if (end < 0) {
                index = wordEnd;
                continue;
            }
            ParsedUniform parsed = parseDefaultUniform(source.substring(wordEnd, end));
            if (parsed == null) {
                // Keep anything the scanner does not fully understand; a
                // compile error with the original declaration is easier to
                // diagnose than silently corrupted source.
                index = end + 1;
                continue;
            }
            stripped.append(source, copied, wordStart);
            copied = end + 1;
            members.addAll(parsed.members());
            defaults.addAll(parsed.defaults());
            index = copied;
        }
        stripped.append(source, copied, length);
        return new Wrapped(stripped.toString(), members, defaults);
    }

    /** True when {@code index} starts a statement, not a macro body or expression. */
    private static boolean atStatementBoundary(String source, int index) {
        int p = index - 1;
        while (p >= 0 && (source.charAt(p) == ' ' || source.charAt(p) == '\t')) {
            --p;
        }
        if (p < 0) {
            return true;
        }
        char previous = source.charAt(p);
        return previous == '\n' || previous == '\r' || previous == ';' || previous == '}';
    }

    /**
     * Parses the text between {@code uniform} and its semicolon. Returns null
     * for declarations the scanner does not understand (the caller then keeps
     * the original statement).
     */
    private static @Nullable ParsedUniform parseDefaultUniform(String declaration) {
        String text = stripComments(declaration).trim();
        if (text.isEmpty()) {
            return null;
        }
        int typeStart = 0;
        int typeEnd = identifierEnd(text, typeStart);
        if (typeEnd < 0) {
            return null;
        }
        String type = text.substring(typeStart, typeEnd);
        if (type.equals("highp") || type.equals("mediump") || type.equals("lowp")) {
            typeStart = skipTrivia(text, typeEnd);
            typeEnd = identifierEnd(text, typeStart);
            if (typeEnd < 0) {
                return null;
            }
            type = text.substring(typeStart, typeEnd);
        }
        if (isOpaqueType(type)) {
            return null;
        }
        List<String> declarators = splitTopLevel(text.substring(typeEnd));
        if (declarators.isEmpty()) {
            return null;
        }
        List<String> members = new ArrayList<>();
        List<UniformDefault> defaults = new ArrayList<>();
        for (String part : declarators) {
            String declarator = part.trim();
            int nameEnd = identifierEnd(declarator, 0);
            if (nameEnd < 0) {
                return null;
            }
            String name = declarator.substring(0, nameEnd);
            int p = skipSpaces(declarator, nameEnd);
            String array = "";
            if (p < declarator.length() && declarator.charAt(p) == '[') {
                int close = matchingBracket(declarator, p);
                if (close < 0) {
                    return null;
                }
                array = declarator.substring(p, close + 1);
                p = skipSpaces(declarator, close + 1);
            }
            String initializer = null;
            if (p < declarator.length()) {
                if (declarator.charAt(p) != '=') {
                    return null;
                }
                initializer = declarator.substring(p + 1).trim();
                if (initializer.isEmpty()) {
                    return null;
                }
            }
            members.add(type + " " + name + array + ";");
            byte[] bytes = literalBytes(type, initializer);
            if (bytes != null) {
                defaults.add(new UniformDefault(name, bytes));
            }
        }
        return new ParsedUniform(members, defaults);
    }

    /** Splits a declarator list on top-level commas, ignoring nested constructs. */
    private static List<String> splitTopLevel(String text) {
        List<String> parts = new ArrayList<>();
        int start = 0;
        int parens = 0;
        int brackets = 0;
        int braces = 0;
        for (int i = 0; i < text.length(); ++i) {
            char c = text.charAt(i);
            switch (c) {
                case '(' -> ++parens;
                case ')' -> parens = Math.max(0, parens - 1);
                case '[' -> ++brackets;
                case ']' -> brackets = Math.max(0, brackets - 1);
                case '{' -> ++braces;
                case '}' -> braces = Math.max(0, braces - 1);
                case ',' -> {
                    if (parens == 0 && brackets == 0 && braces == 0) {
                        parts.add(text.substring(start, i));
                        start = i + 1;
                    }
                }
                default -> {
                }
            }
        }
        if (text.substring(start).trim().isEmpty() && !parts.isEmpty()) {
            return List.of();
        }
        parts.add(text.substring(start));
        return parts;
    }

    /** Index of the semicolon ending a declaration, or -1 when unbalanced. */
    private static int declarationEnd(String source, int from) {
        int parens = 0;
        int brackets = 0;
        int braces = 0;
        int index = from;
        while (index < source.length()) {
            int commentEnd = skipComment(source, index);
            if (commentEnd != index) {
                index = commentEnd;
                continue;
            }
            char c = source.charAt(index);
            switch (c) {
                case '(' -> ++parens;
                case ')' -> parens = Math.max(0, parens - 1);
                case '[' -> ++brackets;
                case ']' -> brackets = Math.max(0, brackets - 1);
                case '{' -> ++braces;
                case '}' -> braces = Math.max(0, braces - 1);
                case ';' -> {
                    if (parens == 0 && brackets == 0 && braces == 0) {
                        return index;
                    }
                }
                default -> {
                }
            }
            ++index;
        }
        return -1;
    }

    private static int matchingBracket(String text, int open) {
        int depth = 0;
        for (int i = open; i < text.length(); ++i) {
            char c = text.charAt(i);
            if (c == '[') {
                ++depth;
            } else if (c == ']') {
                --depth;
                if (depth == 0) {
                    return i;
                }
            }
        }
        return -1;
    }

    /** Skips a comment at {@code index}; returns {@code index} when none starts there. */
    private static int skipComment(String source, int index) {
        if (index + 1 >= source.length() || source.charAt(index) != '/') {
            return index;
        }
        char next = source.charAt(index + 1);
        if (next == '/') {
            int end = source.indexOf('\n', index + 2);
            return end < 0 ? source.length() : end;
        }
        if (next == '*') {
            int end = source.indexOf("*/", index + 2);
            return end < 0 ? source.length() : end + 2;
        }
        return index;
    }

    private static int skipTrivia(String source, int index) {
        int length = source.length();
        while (index < length) {
            char c = source.charAt(index);
            if (Character.isWhitespace(c)) {
                ++index;
                continue;
            }
            int commentEnd = skipComment(source, index);
            if (commentEnd != index) {
                index = commentEnd;
                continue;
            }
            break;
        }
        return index;
    }

    private static int skipSpaces(String text, int index) {
        while (index < text.length() && Character.isWhitespace(text.charAt(index))) {
            ++index;
        }
        return index;
    }

    private static int identifierEnd(String text, int index) {
        if (index < 0 || index >= text.length() || !isIdentifierStart(text.charAt(index))) {
            return -1;
        }
        int end = index + 1;
        while (end < text.length() && isIdentifierPart(text.charAt(end))) {
            ++end;
        }
        return end;
    }

    private static boolean isIdentifierStart(char c) {
        return (c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z') || c == '_';
    }

    private static boolean isIdentifierPart(char c) {
        return isIdentifierStart(c) || (c >= '0' && c <= '9');
    }

    private static String stripComments(String text) {
        StringBuilder out = new StringBuilder(text.length());
        int index = 0;
        while (index < text.length()) {
            int commentEnd = skipComment(text, index);
            if (commentEnd != index) {
                out.append(' ');
                index = commentEnd;
                continue;
            }
            out.append(text.charAt(index));
            ++index;
        }
        return out.toString();
    }

    /**
     * Little-endian bytes for a simple literal initializer, or null when the
     * expression is not a scalar literal (constructors, constant expressions
     * and arrays keep the block's zero value until the application sets them).
     */
    private static @Nullable byte[] literalBytes(String type, @Nullable String expression) {
        if (expression == null) {
            return null;
        }
        String value = expression.trim();
        switch (type) {
            case "bool" -> {
                if (value.equals("true")) {
                    return intBytes(1);
                }
                if (value.equals("false")) {
                    return intBytes(0);
                }
            }
            case "int", "uint" -> {
                if (type.equals("uint")
                    && (value.endsWith("u") || value.endsWith("U"))) {
                    value = value.substring(0, value.length() - 1);
                }
                try {
                    return intBytes((int) Long.decode(value).longValue());
                } catch (NumberFormatException ignored) {
                    return null;
                }
            }
            case "float" -> {
                if (value.endsWith("f") || value.endsWith("F")) {
                    value = value.substring(0, value.length() - 1);
                }
                try {
                    return intBytes(Float.floatToRawIntBits(Float.parseFloat(value)));
                } catch (NumberFormatException ignored) {
                    return null;
                }
            }
            case "double" -> {
                try {
                    return longBytes(Double.doubleToRawLongBits(Double.parseDouble(value)));
                } catch (NumberFormatException ignored) {
                    return null;
                }
            }
            default -> {
            }
        }
        return null;
    }

    private static byte[] intBytes(int value) {
        return new byte[] {
            (byte) value, (byte) (value >>> 8), (byte) (value >>> 16), (byte) (value >>> 24)};
    }

    private static byte[] longBytes(long value) {
        byte[] bytes = new byte[8];
        for (int i = 0; i < bytes.length; ++i) {
            bytes[i] = (byte) (value >>> (8 * i));
        }
        return bytes;
    }

    /**
     * Inserts the std140 block after the {@code #version} line, and after any
     * top-level struct definition a member needs. GLSL resolves a type at the
     * point of use, so a block containing {@code MyStruct value;} before
     * {@code struct MyStruct { ... };} would not compile.
     */
    static String injectBlock(String stripped, String members) {
        if (members.isBlank()) {
            return stripped;
        }
        String block = "layout(std140) uniform " + UNIFORM_BLOCK + " {\n" + members + "\n};\n";
        int insertAt = 0;
        Matcher version = VERSION_LINE.matcher(stripped);
        if (version.find()) {
            insertAt = version.end();
        }
        for (String member : members.split("\\R")) {
            Matcher declaration = MEMBER_DECL.matcher(member.trim());
            if (!declaration.find()) {
                continue;
            }
            int structEnd = structDeclarationEnd(stripped, declaration.group(1));
            if (structEnd > insertAt) {
                insertAt = structEnd;
            }
        }
        return stripped.substring(0, insertAt) + block + stripped.substring(insertAt);
    }

    /**
     * End offset of a top-level {@code struct Type { ... };} declaration, or
     * -1. Only depth-zero matches count: local structs inside a function must
     * never move the injected interface block into a function body.
     */
    private static int structDeclarationEnd(String source, String type) {
        int depth = 0;
        int index = 0;
        boolean lineStart = true;
        while (index < source.length()) {
            int commentEnd = skipComment(source, index);
            if (commentEnd != index) {
                index = commentEnd;
                continue;
            }
            char c = source.charAt(index);
            if (c == '\n') {
                lineStart = true;
                ++index;
                continue;
            }
            if (lineStart && Character.isWhitespace(c)) {
                ++index;
                continue;
            }
            if (lineStart && c == '#') {
                int newline = source.indexOf('\n', index);
                index = newline < 0 ? source.length() : newline + 1;
                continue;
            }
            lineStart = false;
            if (c == '{') {
                ++depth;
                ++index;
                continue;
            }
            if (c == '}') {
                depth = Math.max(0, depth - 1);
                ++index;
                continue;
            }
            if (depth == 0 && isIdentifierStart(c)) {
                int wordEnd = identifierEnd(source, index);
                if (wordEnd > index
                    && source.regionMatches(index, "struct", 0, "struct".length())
                    && wordEnd - index == "struct".length()) {
                    int nameStart = skipTrivia(source, wordEnd);
                    int nameEnd = identifierEnd(source, nameStart);
                    if (nameEnd > nameStart
                        && source.substring(nameStart, nameEnd).equals(type)) {
                        int brace = skipTrivia(source, nameEnd);
                        if (brace < source.length() && source.charAt(brace) == '{') {
                            int end = declarationEnd(source, brace);
                            if (end >= 0) {
                                return end + 1;
                            }
                        }
                    }
                }
                index = Math.max(wordEnd, index + 1);
                continue;
            }
            ++index;
        }
        return -1;
    }

    /** Attribute names in declaration order (defines the GL attrib indices). */
    static List<String> parseAttributes(String vertexSource) {
        List<String> names = new ArrayList<>();
        Matcher matcher = ATTRIBUTE_DECL.matcher(vertexSource);
        while (matcher.find()) {
            String name = matcher.group(2);
            if (!names.contains(name)) {
                names.add(name);
            }
        }
        return names;
    }

    /**
     * Explicit {@code layout(location = N)} vertex attribute locations in
     * declaration order. GL treats these as authoritative over the sequential
     * declaration-order default and over {@code glBindAttribLocation}.
     */
    static Map<String, Integer> parseAttributeLayoutLocations(String vertexSource) {
        Map<String, Integer> locations = new LinkedHashMap<>();
        Matcher matcher = ATTRIBUTE_LAYOUT_DECL.matcher(vertexSource);
        while (matcher.find()) {
            Matcher location = LAYOUT_LOCATION.matcher(matcher.group(1));
            if (!location.find()) {
                continue;
            }
            try {
                locations.putIfAbsent(matcher.group(3), Integer.parseInt(location.group(1)));
            } catch (NumberFormatException ignored) {
                // A malformed location qualifier falls back to default assignment.
            }
        }
        return locations;
    }

    /**
     * Explicit uniform-block names in declaration order. Both stages are
     * scanned because a block may be used by either one; the first
     * declaration order is kept, matching how GL assigns block indices.
     */
    static List<String> parseUniformBlocks(String... sources) {
        List<String> names = new ArrayList<>();
        for (String source : sources) {
            if (source == null) {
                continue;
            }
            Matcher matcher = UNIFORM_BLOCK_DECL.matcher(source);
            while (matcher.find()) {
                String name = matcher.group(1);
                if (!UNIFORM_BLOCK.equals(name) && !names.contains(name)) {
                    names.add(name);
                }
            }
        }
        return names;
    }

    private static final class DelegatingSource implements ShaderSource {
        @Override
        public @Nullable String get(Identifier id, ShaderType type) {
            String source = compatSources.get(id.toString());
            if (source != null) {
                return source;
            }
            ShaderSource vanilla = Dx11State.vanillaShaderSource();
            return vanilla == null ? null : vanilla.get(id, type);
        }
    }

    /**
     * One active uniform as reported by {@code glGetActiveUniform} and
     * {@code glGetActiveUniformsiv}. Synthetic default uniforms carry
     * {@code blockIndex == -1} with the byte offset in the emulated uniform
     * block as their GL location; explicit block members carry the block index
     * and their std140 offset.
     */
    public record ActiveUniformInfo(
        String name,
        int type,
        int size,
        int blockIndex,
        int offset,
        int arrayStride,
        int matrixStride,
        boolean rowMajor,
        int location) {
    }

    /** One active vertex attribute. The location is resolved at link time. */
    public record ActiveAttributeInfo(String name, int type, int size) {
    }

    /** One active named uniform block. */
    public record UniformBlockInfo(
        int index,
        String name,
        int dataSize,
        boolean vertexReferenced,
        boolean fragmentReferenced,
        boolean computeReferenced) {
    }

    /**
     * A compiled OpenGL-style program. Uniform offsets are exact std140 bytes
     * reflected from the compiled SPIR-V; per-stage sizes differ, and the
     * caller uploads one buffer covering the union.
     */
    public static final class GlProgramHandle {
        private final Identifier vertexId;
        private final Identifier fragmentId;
        private final List<String> attributes;
        private final Map<String, Integer> vertexUniforms;
        private final Map<String, Integer> fragmentUniforms;
        private final List<String> samplerNames;
        private final List<String> bufferSamplerNames;
        private final List<String> uniformBlockNames;
        /** Block byte offset -> literal initial value, from the GLSL source. */
        private final Map<Integer, byte[]> uniformDefaults;
        private final List<ActiveUniformInfo> activeUniforms;
        private final List<ActiveAttributeInfo> activeAttributes;
        private final List<UniformBlockInfo> uniformBlocks;
        /** Explicit layout(location = N) attribute locations declared in the vertex shader. */
        private final Map<String, Integer> attributeLayoutLocations;
        private final int id;

        GlProgramHandle(
            int id,
            Identifier vertexId,
            Identifier fragmentId,
            List<String> attributes,
            Map<String, Integer> vertexUniforms,
            Map<String, Integer> fragmentUniforms,
            List<String> samplerNames,
            List<String> uniformBlockNames,
            List<UniformDefault> defaults) {
            this(id, vertexId, fragmentId, attributes, vertexUniforms, fragmentUniforms,
                samplerNames, uniformBlockNames, defaults, List.of(), List.of(), List.of(),
                List.of());
        }

        GlProgramHandle(
            int id,
            Identifier vertexId,
            Identifier fragmentId,
            List<String> attributes,
            Map<String, Integer> vertexUniforms,
            Map<String, Integer> fragmentUniforms,
            List<String> samplerNames,
            List<String> uniformBlockNames,
            List<UniformDefault> defaults,
            List<ActiveUniformInfo> activeUniforms,
            List<ActiveAttributeInfo> activeAttributes,
            List<UniformBlockInfo> uniformBlocks) {
            this(id, vertexId, fragmentId, attributes, vertexUniforms, fragmentUniforms,
                samplerNames, uniformBlockNames, defaults, activeUniforms, activeAttributes,
                uniformBlocks, List.of());
        }

        GlProgramHandle(
            int id,
            Identifier vertexId,
            Identifier fragmentId,
            List<String> attributes,
            Map<String, Integer> vertexUniforms,
            Map<String, Integer> fragmentUniforms,
            List<String> samplerNames,
            List<String> uniformBlockNames,
            List<UniformDefault> defaults,
            List<ActiveUniformInfo> activeUniforms,
            List<ActiveAttributeInfo> activeAttributes,
            List<UniformBlockInfo> uniformBlocks,
            List<String> bufferSamplerNames) {
            this(id, vertexId, fragmentId, attributes, vertexUniforms, fragmentUniforms,
                samplerNames, uniformBlockNames, defaults, activeUniforms, activeAttributes,
                uniformBlocks, bufferSamplerNames, Map.of());
        }

        GlProgramHandle(
            int id,
            Identifier vertexId,
            Identifier fragmentId,
            List<String> attributes,
            Map<String, Integer> vertexUniforms,
            Map<String, Integer> fragmentUniforms,
            List<String> samplerNames,
            List<String> uniformBlockNames,
            List<UniformDefault> defaults,
            List<ActiveUniformInfo> activeUniforms,
            List<ActiveAttributeInfo> activeAttributes,
            List<UniformBlockInfo> uniformBlocks,
            List<String> bufferSamplerNames,
            Map<String, Integer> attributeLayoutLocations) {
            this.id = id;
            this.vertexId = vertexId;
            this.fragmentId = fragmentId;
            this.attributes = List.copyOf(attributes);
            this.vertexUniforms = java.util.Collections.unmodifiableMap(
                new LinkedHashMap<>(vertexUniforms));
            this.fragmentUniforms = java.util.Collections.unmodifiableMap(
                new LinkedHashMap<>(fragmentUniforms));
            this.samplerNames = List.copyOf(samplerNames);
            this.bufferSamplerNames = List.copyOf(bufferSamplerNames);
            this.uniformBlockNames = List.copyOf(uniformBlockNames);
            this.activeUniforms = List.copyOf(activeUniforms);
            this.activeAttributes = List.copyOf(activeAttributes);
            this.uniformBlocks = List.copyOf(uniformBlocks);
            this.attributeLayoutLocations = java.util.Collections.unmodifiableMap(
                new LinkedHashMap<>(attributeLayoutLocations));
            Map<Integer, byte[]> resolved = new HashMap<>();
            for (UniformDefault value : defaults) {
                Integer offset = this.vertexUniforms.get(value.name());
                if (offset == null) {
                    offset = this.fragmentUniforms.get(value.name());
                }
                if (offset != null) {
                    resolved.put(offset, value.bytes());
                }
            }
            this.uniformDefaults = Map.copyOf(resolved);
        }

        public Identifier vertexId() {
            return this.vertexId;
        }

        public Identifier fragmentId() {
            return this.fragmentId;
        }

        /** Attribute names in declaration order; the index is the GL location. */
        public List<String> attributes() {
            return this.attributes;
        }

        /** Explicit layout(location = N) attribute locations from the vertex shader. */
        public Map<String, Integer> attributeLayoutLocations() {
            return this.attributeLayoutLocations;
        }

        /** Every uniform name across both stages. */
        public List<String> uniformNames() {
            List<String> names = new ArrayList<>(this.vertexUniforms.keySet());
            for (String name : this.fragmentUniforms.keySet()) {
                if (!names.contains(name)) {
                    names.add(name);
                }
            }
            return names;
        }

        /**
         * Byte offset of the uniform in the {@link #UNIFORM_BLOCK} cbuffer, or
         * -1 when neither stage declares it. Both stages share the program-wide
         * layout, so the offset is stage-independent.
         */
        public int uniformOffset(String name) {
            Integer vertexOffset = this.vertexUniforms.get(name);
            if (vertexOffset != null) {
                return vertexOffset;
            }
            Integer fragmentOffset = this.fragmentUniforms.get(name);
            return fragmentOffset == null ? -1 : fragmentOffset;
        }

        /**
         * Literal initial values from the GLSL declarations, keyed by their
         * resolved byte offset in the {@link #UNIFORM_BLOCK} cbuffer. The
         * compat layer seeds its uniform shadow with these once at link time;
         * a later {@code glUniform*} overwrites them exactly like GL.
         */
        public Map<Integer, byte[]> uniformDefaults() {
            return this.uniformDefaults;
        }

        /** Uniform block bytes the vertex stage reads. */
        public int uniformSizeVertex() {
            return this.stageSize(this.vertexUniforms);
        }

        /** Uniform block bytes the fragment stage reads. */
        public int uniformSizeFragment() {
            return this.stageSize(this.fragmentUniforms);
        }

        private static int stageSize(Map<String, Integer> offsets) {
            int end = 0;
            for (Integer offset : offsets.values()) {
                end = Math.max(end, offset);
            }
            // The reported size is the highest member offset; add a generous
            // tail (a mat4) so late float members never truncate.
            return end == 0 ? 0 : end + 64;
        }

        /** Sampler (combined image) names in declaration order. */
        public List<String> samplerNames() {
            return this.samplerNames;
        }

        /** Buffer-texture sampler names (SpvDimBuffer) in declaration order. */
        public List<String> bufferSamplerNames() {
            return this.bufferSamplerNames;
        }

        /** True when the sampler reads a GL buffer texture rather than an image. */
        public boolean isBufferSampler(String name) {
            return this.bufferSamplerNames.contains(name);
        }

        /** Explicit uniform-block names in declaration order. */
        public List<String> uniformBlockNames() {
            return this.uniformBlockNames;
        }

        /** Reflected active uniform metadata in stable enumeration order. */
        public List<ActiveUniformInfo> activeUniforms() {
            return this.activeUniforms;
        }

        /** Active vertex attributes with reflected GLSL types. */
        public List<ActiveAttributeInfo> activeAttributes() {
            return this.activeAttributes;
        }

        /** Active named uniform blocks with reflected std140 sizes. */
        public List<UniformBlockInfo> uniformBlocks() {
            return this.uniformBlocks;
        }

        /** Stable numeric id used for synthetic pipeline locations. */
        public int id() {
            return this.id;
        }
    }

    /**
     * A linked GL compute program. It owns the SM5.0 native pipeline and the
     * reflected sampler/storage-image slots.
     */
    public static final class GlComputeHandle implements AutoCloseable {
        private final int id;
        private final Map<String, Integer> uniforms;
        private final Map<Integer, byte[]> uniformDefaults;
        private final int uniformSize;
        private final List<String> samplerNames;
        private final List<String> imageNames;
        private final Map<String, Integer> samplerSlots;
        private final Map<String, Integer> imageSlots;
        private final int[] workGroupSize;
        private final long pipeline;
        private final List<ActiveUniformInfo> activeUniforms;
        private final List<UniformBlockInfo> uniformBlocks;
        private boolean closed;

        GlComputeHandle(
            int id,
            Map<String, Integer> uniforms,
            List<UniformDefault> defaults,
            int uniformSize,
            List<String> samplerNames,
            List<String> imageNames,
            Map<String, Integer> samplerSlots,
            Map<String, Integer> imageSlots,
            int[] workGroupSize,
            long pipeline) {
            this(id, uniforms, defaults, uniformSize, samplerNames, imageNames,
                samplerSlots, imageSlots, workGroupSize, pipeline, List.of(), List.of());
        }

        GlComputeHandle(
            int id,
            Map<String, Integer> uniforms,
            List<UniformDefault> defaults,
            int uniformSize,
            List<String> samplerNames,
            List<String> imageNames,
            Map<String, Integer> samplerSlots,
            Map<String, Integer> imageSlots,
            int[] workGroupSize,
            long pipeline,
            List<ActiveUniformInfo> activeUniforms,
            List<UniformBlockInfo> uniformBlocks) {
            this.id = id;
            this.uniforms = java.util.Collections.unmodifiableMap(new LinkedHashMap<>(uniforms));
            this.uniformSize = uniformSize;
            this.samplerNames = List.copyOf(samplerNames);
            this.imageNames = List.copyOf(imageNames);
            this.samplerSlots = Map.copyOf(samplerSlots);
            this.imageSlots = Map.copyOf(imageSlots);
            this.workGroupSize = workGroupSize.clone();
            this.pipeline = pipeline;
            this.activeUniforms = List.copyOf(activeUniforms);
            this.uniformBlocks = List.copyOf(uniformBlocks);
            Map<Integer, byte[]> resolved = new HashMap<>();
            for (UniformDefault value : defaults) {
                Integer offset = this.uniforms.get(value.name());
                if (offset != null) {
                    resolved.put(offset, value.bytes());
                }
            }
            this.uniformDefaults = Map.copyOf(resolved);
        }

        public int id() {
            return this.id;
        }

        public List<String> uniformNames() {
            return List.copyOf(this.uniforms.keySet());
        }

        public List<ActiveUniformInfo> activeUniforms() {
            return this.activeUniforms;
        }

        public List<UniformBlockInfo> uniformBlocks() {
            return this.uniformBlocks;
        }

        public int uniformOffset(String name) {
            Integer offset = this.uniforms.get(name);
            return offset == null ? -1 : offset;
        }

        public int uniformSize() {
            return this.uniformSize;
        }

        public Map<Integer, byte[]> uniformDefaults() {
            return this.uniformDefaults;
        }

        public List<String> samplerNames() {
            return this.samplerNames;
        }

        public List<String> imageNames() {
            return this.imageNames;
        }

        /** UAV register for one storage image, or -1 when not active. */
        public int imageSlot(String name) {
            Integer slot = this.imageSlots.get(name);
            return slot == null ? -1 : slot;
        }

        public int samplerSlot(String name) {
            Integer slot = this.samplerSlots.get(name);
            return slot == null ? -1 : slot;
        }

        /** {@code local_size_x/y/z}, as declared by the GLSL shader. */
        public int[] workGroupSize() {
            return this.workGroupSize.clone();
        }

        public int[] broadcastsWorkGroupSize() {
            return this.workGroupSize;
        }

        long nativePipeline() {
            return this.pipeline;
        }

        @Override
        public void close() {
            if (!this.closed) {
                this.closed = true;
                Dx11Native.nativeDestroyComputePipeline(this.pipeline);
            }
        }
    }

    /** Wrapped-program compilation failure. */
    public static final class GlCompatException extends RuntimeException {
        GlCompatException(String message, Throwable cause) {
            super(message, cause);
        }
    }
}