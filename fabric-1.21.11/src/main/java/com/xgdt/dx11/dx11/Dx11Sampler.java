package com.xgdt.dx11.dx11;

import com.mojang.blaze3d.opengl.GlSampler;
import com.mojang.blaze3d.textures.AddressMode;
import com.mojang.blaze3d.textures.FilterMode;
import java.util.OptionalDouble;

/**
 * {@link GlSampler} backed by a native {@code ID3D11SamplerState}.
 *
 * <p>Extends {@link GlSampler} for the same reason {@link Dx11Texture} extends
 * {@code GlTexture}: OpenGL-era mods cast the sampler objects they get from
 * {@code RenderSystem.getSamplerCache()} to Mojang's concrete GL sampler class
 * and read its numeric GL name, for example while binding a chunk shader's
 * texture samplers. The engine sampler has to satisfy that cast as well as
 * carry the native D3D11 sampler.</p>
 *
 * <p>{@link GlSampler}'s constructor creates a real GL sampler object, which
 * cannot run on the context-less D3D11 path. Instances are allocated without
 * running it (see {@link Dx11Allocator}); every {@link GlSampler} entry point
 * is overridden so the inherited fields are never read. The synthetic GL name
 * is registered in {@link GlSamplerNames}, and the optional GL compatibility
 * layer resolves it back to this sampler when a mod calls
 * {@code glBindSampler}.</p>
 */
final class Dx11Sampler extends GlSampler implements Dx11Resource {
    private Dx11Device device;
    private AddressMode addressModeU;
    private AddressMode addressModeV;
    private FilterMode minFilter;
    private FilterMode magFilter;
    private int maxAnisotropy;
    private OptionalDouble maxLod;
    // Native D3D11 sampler state. Engine samplers expose only the Minecraft
    // subset through getters; the compatibility layer can specify every field.
    private int nativeAddressU;
    private int nativeAddressV;
    private int nativeAddressW;
    private int nativeFilter;
    private float mipLodBias;
    private float minLod;
    private float maxLodValue;
    private int comparisonFunc;
    private float borderR;
    private float borderG;
    private float borderB;
    private float borderA;
    private int name;
    private long handle;
    private boolean closed;

    private Dx11Sampler() {
        // Never invoked. Required so the class compiles as a GlSampler
        // subclass; instances come from allocate(), which skips constructors
        // entirely so GlSampler's GL sampler-object allocation never runs.
        super(
            AddressMode.REPEAT,
            AddressMode.REPEAT,
            FilterMode.NEAREST,
            FilterMode.NEAREST,
            1,
            OptionalDouble.empty());
        throw new AssertionError("Dx11Sampler is allocated without a constructor");
    }

    static Dx11Sampler allocate(
        Dx11Device device,
        AddressMode addressModeU,
        AddressMode addressModeV,
        FilterMode minFilter,
        FilterMode magFilter,
        int maxAnisotropy,
        OptionalDouble maxLod
    ) {
        return allocate(
            device,
            addressModeU,
            addressModeV,
            minFilter,
            magFilter,
            maxAnisotropy,
            maxLod,
            0);
    }

    /**
     * @param comparisonFunc GL comparison function for a comparison
     *     (shadow) sampler, or 0 for a normal sampler.
     */
    static Dx11Sampler allocate(
        Dx11Device device,
        AddressMode addressModeU,
        AddressMode addressModeV,
        FilterMode minFilter,
        FilterMode magFilter,
        int maxAnisotropy,
        OptionalDouble maxLod,
        int comparisonFunc
    ) {
        Dx11Sampler sampler = Dx11Allocator.allocate(Dx11Sampler.class);
        sampler.name = GlSamplerNames.allocate();
        try {
            sampler.init(
                device,
                addressModeU,
                addressModeV,
                minFilter,
                magFilter,
                maxAnisotropy,
                maxLod,
                comparisonFunc);
        } catch (RuntimeException | Error e) {
            GlSamplerNames.unregister(sampler.name);
            throw e;
        }
        GlSamplerNames.register(sampler.name, sampler);
        return sampler;
    }

    /**
     * Creates a compatibility-layer sampler with explicit D3D11-ready values
     * (the GL layer maps GL enums through {@code GLSamplerMap}).
     */
    static Dx11Sampler allocateCompat(
        Dx11Device device,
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
        Dx11Sampler sampler = Dx11Allocator.allocate(Dx11Sampler.class);
        sampler.name = GlSamplerNames.allocate();
        try {
            sampler.initRaw(
                device,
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
        } catch (RuntimeException | Error e) {
            GlSamplerNames.unregister(sampler.name);
            throw e;
        }
        GlSamplerNames.register(sampler.name, sampler);
        return sampler;
    }

    private void init(
        Dx11Device device,
        AddressMode addressModeU,
        AddressMode addressModeV,
        FilterMode minFilter,
        FilterMode magFilter,
        int maxAnisotropy,
        OptionalDouble maxLod,
        int comparisonFunc
    ) {
        this.addressModeU = addressModeU;
        this.addressModeV = addressModeV;
        this.minFilter = minFilter;
        this.magFilter = magFilter;
        this.maxAnisotropy = Math.max(1, maxAnisotropy);
        this.maxLod = maxLod;
        // Engine GlSampler always uses a linear mip filter.
        int filter = 0x01;
        if (minFilter == FilterMode.LINEAR) {
            filter |= 0x10;
        }
        if (magFilter == FilterMode.LINEAR) {
            filter |= 0x04;
        }
        if (this.maxAnisotropy > 1) {
            filter = 0x55;
        }
        initRaw(
            device,
            addressModeU == AddressMode.REPEAT ? 1 : 3,
            addressModeV == AddressMode.REPEAT ? 1 : 3,
            addressModeV == AddressMode.REPEAT ? 1 : 3,
            filter,
            this.maxAnisotropy,
            0.0f,
            0.0f,
            maxLod.isPresent() ? (float) maxLod.getAsDouble() : Float.MAX_VALUE,
            comparisonFunc,
            0.0f,
            0.0f,
            0.0f,
            0.0f);
    }

    private void initRaw(
        Dx11Device device,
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
        this.device = device;
        this.nativeAddressU = addressU;
        this.nativeAddressV = addressV;
        this.nativeAddressW = addressW;
        this.nativeFilter = filter;
        this.maxAnisotropy = Math.max(1, maxAnisotropy);
        this.mipLodBias = mipLodBias;
        this.minLod = minLod;
        this.maxLodValue = maxLod;
        this.comparisonFunc = comparisonFunc;
        this.borderR = borderR;
        this.borderG = borderG;
        this.borderB = borderB;
        this.borderA = borderA;
        this.handle = Dx11Native.nativeCreateSampler(
            device.nativeHandle(),
            addressU,
            addressV,
            addressW,
            filter,
            this.maxAnisotropy,
            mipLodBias,
            minLod,
            maxLod,
            comparisonFunc,
            borderR,
            borderG,
            borderB,
            borderA);
        device.register(this);
    }

    /**
     * State signature used to decide whether two samplers can share a D3D11
     * register. Covers every field that affects sampling.
     */
    String detailedSignature() {
        return "d3d[addr" + this.nativeAddressU + '/' + this.nativeAddressV + '/'
            + this.nativeAddressW + " filter0x" + Integer.toHexString(this.nativeFilter)
            + " aniso" + this.maxAnisotropy
            + " bias" + this.mipLodBias
            + " lod" + this.minLod + ".." + this.maxLodValue
            + " cmp" + this.comparisonFunc
            + " border" + this.borderR + ',' + this.borderG + ','
            + this.borderB + ',' + this.borderA + ']';
    }

    long handle() {
        return this.handle;
    }

    /** The synthetic GL name resolved by the compatibility layer. */
    @Override
    public int getId() {
        return this.name;
    }

    @Override
    public boolean isClosed() {
        return this.closed;
    }

    @Override
    public AddressMode getAddressModeU() {
        return this.addressModeU;
    }

    @Override
    public AddressMode getAddressModeV() {
        return this.addressModeV;
    }

    @Override
    public FilterMode getMinFilter() {
        return this.minFilter;
    }

    @Override
    public FilterMode getMagFilter() {
        return this.magFilter;
    }

    @Override
    public int getMaxAnisotropy() {
        return this.maxAnisotropy;
    }

    @Override
    public OptionalDouble getMaxLod() {
        return this.maxLod;
    }

    @Override
    public void close() {
        if (!this.closed) {
            this.closed = true;
            GlSamplerNames.unregister(this.name);
            this.device.unregister(this);
            Dx11Native.nativeDestroySampler(this.handle);
        }
    }

    @Override
    public long nativeHandle() {
        return this.handle;
    }

    @Override
    public void destroyNative() {
        close();
    }
}
