package com.xgdt.dx11.glcompat.backend;

import com.mojang.blaze3d.textures.GpuSampler;
import com.mojang.blaze3d.textures.GpuTexture;
import com.mojang.blaze3d.textures.GpuTextureView;
import com.mojang.blaze3d.textures.TextureFormat;
import com.mojang.blaze3d.systems.GpuDevice;
import java.util.HashMap;
import java.util.Map;
import org.jspecify.annotations.Nullable;

/**
 * A GL texture name backed by a D3D11 texture. The {@link GpuTexture} is only
 * created by {@code glTexImage2D}-family calls (GL semantics: a texture name
 * exists before that and is incomplete), parameters are tracked in GL terms
 * and translated into a cached {@link GpuSampler}.
 *
 * <p>{@link #engineOwned} marks an alias for a texture the engine created (a
 * {@code RenderTarget} attachment, for example). The alias carries the
 * engine's synthetic GL name but never owns or closes the device object; the
 * engine destroys it.</p>
 */
public final class CompatTexture {
    public final int id;
    /** Device texture; null until the first upload defines the layout. */
    public @Nullable GpuTexture texture;
    public @Nullable GpuTextureView view;
    public TextureFormat format = TextureFormat.RGBA8;
    /** GL internal format the texture was defined with, 0 when unknown. */
    public int glInternalFormat;
    /** Native format ordinal; -1 means "use {@link #format}'s ordinal". */
    public int nativeFormat = -1;
    /** Bytes per pixel in the native texture (R32F is 4, RED8 is 1). */
    public int deviceBytesPerPixel = 4;
    public int width;
    public int height;
    /** Volume depth for a {@code GL_TEXTURE_3D} texture; 1 otherwise. */
    public int depth = 1;
    public int mipLevels = 1;
    /**
     * Highest mip level actually defined by {@code glTexImage*} /
     * {@code glTexSubImage*} / {@code glGenerateMipmap}, or -1 before any
     * level exists.  GL only lets a mipmap filter select levels that were
     * defined; sampling a level that was merely allocated (D3D11 allocates
     * the whole chain) reads uninitialised memory and shimmers.
     */
    public int highestDefinedLevel = -1;
    public boolean defined;
    public boolean cube;
    /** True when {@code glTexImage3D} defined volume storage. */
    public boolean is3D;
    /** True when storage was defined through a 1D texture target. */
    public boolean is1D;
    /**
     * Normalized GL texture target that defined this texture's storage
     * (GL_TEXTURE_2D, GL_TEXTURE_2D_ARRAY, GL_TEXTURE_3D, ...), or 0 for an
     * engine alias whose target is inferred from the flags below.
     */
    public int textureTarget;
    /**
     * Requested sample count.  The compatibility layer allocates single-sample
     * D3D11 storage; queries report the honest one-sample capability.
     */
    public int requestedSamples = 1;
    /** True when {@link #texture} is owned by the engine, not by this alias. */
    public boolean engineOwned;
    /** True when storage was allocated through glTexStorage / glNamedBufferStorage. */
    public boolean immutable;
    /**
     * Texture views share their root's device texture.  A root keeps its
     * storage alive while any view is still alive (even if the root GL name
     * was deleted); a view never closes the root storage.
     */
    public @Nullable CompatTexture viewRoot;
    /** First mip level of this view inside the root's chain. */
    public int viewBaseMip;
    /** Views attached to this root texture. */
    public final java.util.List<CompatTexture> views = new java.util.ArrayList<>();
    /** True when the GL name was deleted but views still own the storage. */
    public boolean retired;
    /**
     * GL buffer name attached through glTexBuffer / glTexBufferRange, or 0
     * when this is an ordinary image texture.  Buffer textures have no
     * GpuTexture of their own; draws bind the attached view on the buffer.
     */
    public int bufferId;
    /** Offset inside the attached buffer store, in bytes. */
    public long bufferOffset;
    /** Attached buffer range in bytes. */
    public long bufferSize;

    // glTexParameteri state (GL defaults)
    public int minFilter = 0x2702;  // GL_NEAREST_MIPMAP_LINEAR
    public int magFilter = 0x2600;  // GL_NEAREST
    public int wrapS = 0x2901;      // GL_REPEAT
    public int wrapT = 0x2901;
    public int wrapR = 0x2901;      // GL_TEXTURE_WRAP_R (3D textures)
    /**
     * GL_TEXTURE_BASE_LEVEL / GL_TEXTURE_MAX_LEVEL.  GL's initial MAX_LEVEL
     * is 1000, not the last allocated level; the effective value is clamped
     * to the chain this texture actually has.
     */
    public int baseLevel;           // GL_TEXTURE_BASE_LEVEL
    public int maxLevel = 1000;     // GL_TEXTURE_MAX_LEVEL
    /** GL_TEXTURE_MIN_LOD / GL_TEXTURE_MAX_LOD / GL_TEXTURE_LOD_BIAS. */
    public float minLod = -1000.0f;
    public float maxLod = 1000.0f;
    public float lodBias;
    public float maxAnisotropy = 1.0f;
    /** GL_TEXTURE_BORDER_COLOR; GL's initial border color is transparent black. */
    public final float[] borderColor = {0.0f, 0.0f, 0.0f, 0.0f};
    /** GL_TEXTURE_COMPARE_MODE; GL_COMPARE_REF_TO_TEXTURE for shadow lookups. */
    public int compareMode = 0;      // GL_NONE
    public int compareFunc = GlEmulation.GL_LEQUAL;
    /**
     * GL_TEXTURE_SWIZZLE_R/G/B/A.  D3D11 has no swizzle state; the shader
     * compiler applies these components to the sampled result in HLSL.
     */
    public int swizzleR = 0x1903;    // GL_RED
    public int swizzleG = 0x1904;    // GL_GREEN
    public int swizzleB = 0x1905;    // GL_BLUE
    public int swizzleA = 0x1906;    // GL_ALPHA

    private @Nullable GpuSampler sampler;
    /** GpuSampler exposes no isClosed(); track it ourselves. */
    private boolean samplerClosed;
    private @Nullable SamplerKey samplerKey;

    /** Immutable copy of every parameter the native sampler snapshots. */
    private record SamplerKey(
        int minFilter, int magFilter, int wrapS, int wrapT, int wrapR,
        int compareMode, int compareFunc, float minLod, float maxLod,
        float lodBias, int maxAnisotropy,
        float borderR, float borderG, float borderB, float borderA) {
    }
    /** One view per mip level; render-pass targets are cached for stability. */
    private final Map<Integer, GpuTextureView> levelViews = new HashMap<>();
    /**
     * Sampling views restricted to [BASE_LEVEL, MAX_LEVEL].  Keyed by the
     * (base, level count) pair because more than one LOD range may be alive
     * when a texture is sampled through several views.
     */
    private final Map<Long, GpuTextureView> samplingViews = new HashMap<>();

    public CompatTexture(int id) {
        this.id = id;
    }

    /** Wraps an engine texture (see {@link #engineOwned}). */
    public static CompatTexture forEngine(int id, GpuTexture texture) {
        CompatTexture alias = new CompatTexture(id);
        alias.texture = texture;
        alias.format = texture.getFormat();
        alias.nativeFormat = GLFormatMap.nativeFormatOrdinal(texture);
        alias.glInternalFormat = GLFormatMap.glInternalFormat(alias.nativeFormat);
        alias.deviceBytesPerPixel = GLFormatMap.deviceBytesPerPixel(texture);
        alias.width = texture.getWidth(0);
        alias.height = texture.getHeight(0);
        alias.mipLevels = texture.getMipLevels();
        alias.highestDefinedLevel = Math.max(0, alias.mipLevels - 1);
        alias.defined = true;
        alias.engineOwned = true;
        return alias;
    }

    /** Records that {@code level} has storage/contents defined (see highestDefinedLevel). */
    public void markLevelDefined(int level) {
        if (level < 0 || level >= this.mipLevels) {
            return;
        }
        if (level > this.highestDefinedLevel) {
            this.highestDefinedLevel = level;
        }
    }

    public boolean hasColor() {
        GpuTexture storage = gpuTexture();
        return storage != null && !storage.isClosed() && this.format.hasColorAspect();
    }

    public boolean hasDepth() {
        GpuTexture storage = gpuTexture();
        return storage != null && !storage.isClosed() && this.format.hasDepthAspect();
    }

    /** True when the native storage carries a stencil plane (D24S8). */
    public boolean hasStencil() {
        int nativeFormat = this.nativeFormat >= 0
            ? this.nativeFormat
            : this.format.ordinal();
        return nativeFormat == GLFormatMap.NATIVE_DEPTH24S8
            || this.glInternalFormat == GLFormatMap.GL_DEPTH24_STENCIL8;
    }

    /** A copy of the four swizzle components. */
    public int[] swizzle() {
        return new int[] {this.swizzleR, this.swizzleG, this.swizzleB, this.swizzleA};
    }

    /** True for the GL default RED, GREEN, BLUE, ALPHA swizzle. */
    public static boolean isIdentitySwizzle(int[] s) {
        return s != null && s.length == 4
            && s[0] == 0x1903 && s[1] == 0x1904
            && s[2] == 0x1905 && s[3] == 0x1906;
    }

    public @Nullable GpuTextureView fullView(GpuDevice device) {
        GpuTexture storage = gpuTexture();
        if (storage == null || storage.isClosed()) {
            return null;
        }
        if (this.view != null && !this.view.isClosed()) {
            return this.view;
        }
        if (this.isView()) {
            int levels = Math.max(1, Math.min(this.mipLevels, storage.getMipLevels() - this.viewBaseMip));
            this.view = this.viewBaseMip == 0 && levels >= storage.getMipLevels()
                ? device.createTextureView(storage)
                : device.createTextureView(storage, this.viewBaseMip, levels);
        } else {
            this.view = device.createTextureView(storage);
        }
        return this.view;
    }

    /**
     * A view of one mip level. Views are cached because a framebuffer draw
     * asks for the same level every time; recreating one per draw would leak
     * native views and rebuild render passes every frame.
     */
    public @Nullable GpuTextureView levelView(GpuDevice device, int level) {
        GpuTexture storage = gpuTexture();
        if (storage == null || storage.isClosed()) {
            return null;
        }
        GpuTextureView cached = this.levelViews.get(level);
        if (cached != null && !cached.isClosed()) {
            return cached;
        }
        int storageLevel = this.viewBaseMip + level;
        if (storageLevel < 0 || storageLevel >= storage.getMipLevels()) {
            return null;
        }
        GpuTextureView created = device.createTextureView(storage, storageLevel, 1);
        this.levelViews.put(level, created);
        return created;
    }

    /**
     * The highest mip level a GL sampler may select: MAX_LEVEL clamped to the
     * levels this texture actually has.  GL's default MAX_LEVEL is 1000.
     */
    public int effectiveMaxLevel() {
        int allocated = this.mipLevels;
        if (this.isView()) {
            // The view's chain is rooted at viewBaseMip in the root storage.
            if (this.viewRoot != null && this.viewRoot.texture != null
                && !this.viewRoot.texture.isClosed()) {
                allocated = Math.min(
                    allocated,
                    Math.max(0, this.viewRoot.texture.getMipLevels() - this.viewBaseMip));
            }
            int rootDefined = this.viewRoot == null ? -1 : this.viewRoot.highestDefinedLevel;
            if (rootDefined >= 0) {
                int relative = rootDefined - this.viewBaseMip;
                allocated = Math.min(allocated, Math.max(0, relative + 1));
            } else {
                allocated = Math.min(allocated, 1);
            }
        } else {
            if (this.texture != null && !this.texture.isClosed()) {
                // An engine alias can carry a different chain length than the
                // tracked GL value; never ask for a level the resource lacks.
                allocated = Math.min(allocated, this.texture.getMipLevels());
            }
            if (this.highestDefinedLevel >= 0) {
                allocated = Math.min(allocated, this.highestDefinedLevel + 1);
            } else {
                // No level has been defined yet: only level 0 can be addressed.
                allocated = Math.min(allocated, 1);
            }
        }
        int lastLevel = Math.max(0, allocated - 1);
        return Math.min(Math.max(0, this.maxLevel), lastLevel);
    }

    /** BASE_LEVEL clamped into the range selected by {@link #effectiveMaxLevel()}. */
    public int effectiveBaseLevel() {
        return Math.min(Math.max(0, this.baseLevel), effectiveMaxLevel());
    }

    /** Number of mip levels in the sampling view rooted at BASE_LEVEL. */
    public int samplingLevelCount() {
        return effectiveMaxLevel() - effectiveBaseLevel() + 1;
    }

    /**
     * The sampler's maximum LOD, expressed relative to the sampling view.
     *
     * <p>GL only uses the mip chain when the minification filter is one of the
     * four mipmap filters; {@code GL_NEAREST}/{@code GL_LINEAR} always sample
     * level 0.  D3D11 has no separate mipmap-capable filter flag, so the
     * equivalent is {@code MaxLOD = 0}.  Without this, a texture whose level 0
     * was uploaded but whose chain was never generated would be sampled from
     * uninitialised mips, which produces visible shimmer in custom
     * textures.</p>
     */
    public float samplerMaxLod() {
        if (!isMipmapFilter(this.minFilter)) {
            return 0.0f;
        }
        float cap = effectiveMaxLevel() - effectiveBaseLevel();
        // GL LOD clamps are relative to BASE_LEVEL, exactly like the SRV's
        // LOD origin once the sampling view starts at BASE_LEVEL.
        float requested = this.maxLod;
        if (Float.isNaN(requested)) {
            requested = cap;
        }
        return Math.max(0.0f, Math.min(requested, cap));
    }

    /** GL mipmap minification filters are 0x2700..0x2703. */
    public static boolean isMipmapFilter(int filter) {
        return filter >= 0x2700 && filter <= 0x2703;
    }

    /**
     * The sampler's minimum LOD, expressed relative to the sampling view and
     * clamped into the selectable range (same coordinate space as
     * {@link #samplerMaxLod()}).
     */
    public float samplerMinLod() {
        if (!isMipmapFilter(this.minFilter)) {
            return 0.0f;
        }
        float requested = this.minLod;
        if (Float.isNaN(requested)) {
            requested = 0.0f;
        }
        return Math.max(0.0f, Math.min(requested, samplerMaxLod()));
    }

    /**
     * A sampling view restricted to {@code [BASE_LEVEL, MAX_LEVEL]}.  D3D11
     * LODs are relative to the SRV's most detailed mip, so shifting the view
     * to BASE_LEVEL is what makes GL's relative LOD range correct.  This view
     * is for sampling only; attachments keep using absolute
     * {@link #levelView(GpuDevice, int)} views.
     */
    public @Nullable GpuTextureView samplingView(GpuDevice device) {
        GpuTexture storage = gpuTexture();
        if (storage == null || storage.isClosed()) {
            return null;
        }
        int base = this.viewBaseMip + effectiveBaseLevel();
        int levels = samplingLevelCount();
        if (base == 0 && levels >= storage.getMipLevels()) {
            return fullView(device);
        }
        long key = ((long) base << 32) | (levels & 0xffffffffL);
        GpuTextureView cached = this.samplingViews.get(key);
        if (cached != null && !cached.isClosed()) {
            return cached;
        }
        GpuTextureView created = device.createTextureView(storage, base, levels);
        this.samplingViews.put(key, created);
        return created;
    }

    /**
     * A sampler matching the tracked parameters. Cached on the parameter key
     * so repeated draws do not recreate the driver object.
     */
    public @Nullable GpuSampler sampler(GpuDevice device) {
        int anisotropy = Math.max(1, Math.round(this.maxAnisotropy));
        SamplerKey key = new SamplerKey(
            this.minFilter, this.magFilter, this.wrapS, this.wrapT, this.wrapR,
            this.compareMode, this.compareFunc, samplerMinLod(), samplerMaxLod(),
            this.lodBias, anisotropy,
            this.borderColor[0], this.borderColor[1],
            this.borderColor[2], this.borderColor[3]);
        if (this.sampler == null || this.samplerClosed || !key.equals(this.samplerKey)) {
            if (this.sampler != null && !this.samplerClosed) {
                this.sampler.close();
            }
            boolean compare = this.compareMode == GlEmulation.GL_COMPARE_REF_TO_TEXTURE;
            GpuSampler created = com.xgdt.dx11.dx11.GlCompatService.createCompatSampler(
                device,
                GLSamplerMap.addressMode(this.wrapS),
                GLSamplerMap.addressMode(this.wrapT),
                GLSamplerMap.addressMode(this.wrapR),
                GLSamplerMap.filter(this.minFilter, this.magFilter, this.maxAnisotropy),
                anisotropy,
                this.lodBias,
                samplerMinLod(),
                samplerMaxLod(),
                compare ? this.compareFunc : 0,
                this.borderColor[0],
                this.borderColor[1],
                this.borderColor[2],
                this.borderColor[3]);
            if (created == null) {
                // Non-D3D device (tests/fallback): the Minecraft sampler API
                // cannot express mirror/border wraps, per-axis states or the
                // border color, so keep the closest legacy approximation.
                created = device.createSampler(
                    GLSamplerMap.fallbackAddressMode(this.wrapS),
                    GLSamplerMap.fallbackAddressMode(this.wrapT),
                    isLinear(this.minFilter)
                        ? com.mojang.blaze3d.textures.FilterMode.LINEAR
                        : com.mojang.blaze3d.textures.FilterMode.NEAREST,
                    isLinear(this.magFilter)
                        ? com.mojang.blaze3d.textures.FilterMode.LINEAR
                        : com.mojang.blaze3d.textures.FilterMode.NEAREST,
                    anisotropy,
                    java.util.OptionalDouble.of(samplerMaxLod()));
            }
            this.sampler = created;
            this.samplerClosed = false;
            this.samplerKey = key;
        }
        return this.sampler;
    }

    private static boolean isLinear(int filter) {
        // GL_LINEAR (0x2601) and the GL_LINEAR_*_MIPMAP_* family (0x2701, 0x2703)
        return filter == 0x2601 || filter == 0x2701 || filter == 0x2703;
    }

    /** True when this texture was created as a shared-storage texture view. */
    public boolean isView() {
        return this.viewRoot != null;
    }

    /** The device texture holding this texture's pixels (root storage for views). */
    public @Nullable GpuTexture gpuTexture() {
        return this.viewRoot != null ? this.viewRoot.texture : this.texture;
    }

    /** Refreshes every attached view after the root storage was (re)allocated. */
    public void refreshViews() {
        if (this.views.isEmpty()) {
            return;
        }
        for (CompatTexture view : new java.util.ArrayList<>(this.views)) {
            view.closeViews();
            view.texture = this.texture;
            view.defined = this.texture != null && this.defined;
            view.format = this.format;
            view.glInternalFormat = this.glInternalFormat;
            view.nativeFormat = this.nativeFormat;
            view.deviceBytesPerPixel = this.deviceBytesPerPixel;
            view.width = this.width;
            view.height = this.height;
            view.depth = this.depth;
            view.mipLevels = Math.max(1, this.mipLevels - view.viewBaseMip);
            view.cube = this.cube;
            view.is3D = this.is3D;
            view.is1D = this.is1D;
            view.requestedSamples = this.requestedSamples;
            view.immutable = this.immutable;
            view.highestDefinedLevel = this.highestDefinedLevel >= 0
                ? Math.max(-1, this.highestDefinedLevel - view.viewBaseMip) : -1;
            if (this.viewRoot != null) {
                // A view of a view flattens through this root too.
                view.viewRoot = this.viewRoot;
            }
        }
    }

    /** Records a view that shares this texture's storage. */
    public void attachView(CompatTexture view) {
        if (!this.views.contains(view)) {
            this.views.add(view);
        }
    }

    /** Drops a view reference; releases retired storage when the last view goes. */
    public void detachView(CompatTexture view) {
        this.views.remove(view);
        if (this.retired && this.views.isEmpty()) {
            this.retired = false;
            this.releaseNow();
        }
    }

    /** Closes cached sampler-resource views without touching root storage. */
    private void closeViews() {
        if (this.view != null && !this.view.isClosed()) {
            this.view.close();
        }
        this.view = null;
        for (GpuTextureView levelView : this.levelViews.values()) {
            if (levelView != null && !levelView.isClosed()) {
                levelView.close();
            }
        }
        this.levelViews.clear();
        for (GpuTextureView samplingView : this.samplingViews.values()) {
            if (samplingView != null && !samplingView.isClosed()) {
                samplingView.close();
            }
        }
        this.samplingViews.clear();
    }

    /**
     * Drops the old device objects before a {@code glTexImage2D} redefinition.
     * Engine-owned textures keep their device object: a mod may re-upload the
     * contents of an engine texture, but it cannot resize/destroy it.
     */
    public void resetDeviceObjects() {
        closeViews();
        if (this.viewRoot != null) {
            // Redefining a view name turns it into ordinary storage.
            CompatTexture root = this.viewRoot;
            this.viewRoot = null;
            root.detachView(this);
            this.texture = null;
            this.defined = false;
            this.highestDefinedLevel = -1;
            return;
        }
        for (CompatTexture view : new java.util.ArrayList<>(this.views)) {
            view.closeViews();
            view.texture = null;
            view.defined = false;
        }
        if (!this.engineOwned && this.texture != null && !this.texture.isClosed()) {
            this.texture.close();
        }
        if (!this.engineOwned) {
            this.texture = null;
            this.defined = false;
            this.highestDefinedLevel = -1;
        }
    }

    /**
     * Releases every object this alias owns; engine textures are untouched.
     * A root with live views is retired instead so the shared storage stays
     * valid until the last view is released.
     */
    public void release() {
        if (this.viewRoot != null) {
            CompatTexture root = this.viewRoot;
            this.viewRoot = null;
            closeViews();
            if (this.sampler != null && !this.samplerClosed) {
                this.sampler.close();
                this.sampler = null;
                this.samplerClosed = true;
            }
            this.texture = null;
            root.detachView(this);
            return;
        }
        if (!this.engineOwned && !this.views.isEmpty()) {
            this.retired = true;
            closeViews();
            return;
        }
        releaseNow();
    }

    /** Closes the owned device objects (and any views attached to a deleted root). */
    private void releaseNow() {
        closeViews();
        if (!this.engineOwned) {
            if (this.texture != null && !this.texture.isClosed()) {
                this.texture.close();
            }
            this.texture = null;
        }
        if (this.sampler != null && !this.samplerClosed) {
            this.sampler.close();
            this.sampler = null;
            this.samplerClosed = true;
        }
        for (CompatTexture view : new java.util.ArrayList<>(this.views)) {
            view.viewRoot = null;
            view.releaseNow();
        }
        this.views.clear();
    }
}
