// Persistent D3D11 device, swapchain, resources and render-pass state for the
// additive Minecraft 1.21.11 backend.
//
// The Java side owns the Minecraft-facing objects (Dx11Device / Dx11Texture /
// ...).  Native handles are opaque pointers to the structs below.  All methods
// are called on the render thread; the D3D11 immediate context is used, so a
// command takes effect as soon as the call returns.
#pragma once

#include "dx11_common.h"

#include <chrono>
#include <cstdint>
#include <deque>
#include <string>
#include <unordered_map>
#include <vector>

namespace dx11mc {

// D3D11 has no triangle-fan topology.  The Java layer passes this sentinel
// (the old OpenGL mode ordinal) and the draw path expands the fan into a
// temporary triangle-list index buffer.
constexpr D3D11_PRIMITIVE_TOPOLOGY kTopologyTriangleFan =
    static_cast<D3D11_PRIMITIVE_TOPOLOGY>(6);

struct Device;
struct Texture;
struct TextureView;
struct Buffer;
struct Sampler;
struct Pipeline;
struct RenderPass;
struct Fence;
struct Query;
struct ComputePipeline;

// ---------------------------------------------------------------------------
// Pipeline creation description (already translated by the Java layer).
// ---------------------------------------------------------------------------
struct InputElement {
    std::string semantic;
    UINT semanticIndex = 0;
    DXGI_FORMAT format = DXGI_FORMAT_UNKNOWN;
    UINT offset = 0;
    UINT inputSlot = 0;
    D3D11_INPUT_CLASSIFICATION slotClass = D3D11_INPUT_PER_VERTEX_DATA;
    UINT stepRate = 0;
};

struct PipelineDesc {
    std::string name;
    std::string vertexHlsl;
    std::string fragmentHlsl;
    std::vector<InputElement> inputs;
    UINT stride = 0;
    // Per-slot vertex-buffer strides (up to 16 binding points).  When empty,
    // the single stride above is used for slot 0 and all other slots default
    // to zero.
    std::vector<UINT> slotStrides;
    D3D11_PRIMITIVE_TOPOLOGY topology = D3D11_PRIMITIVE_TOPOLOGY_TRIANGLELIST;

    bool blend = false;
    D3D11_BLEND srcColor = D3D11_BLEND_ONE;
    D3D11_BLEND dstColor = D3D11_BLEND_ZERO;
    D3D11_BLEND srcAlpha = D3D11_BLEND_ONE;
    D3D11_BLEND dstAlpha = D3D11_BLEND_ZERO;

    // Optional per-render-target blend state (up to 8 entries). When present,
    // CreateBlendState uses IndependentBlendEnable and these entries replace
    // the single-target fields above. GL's per-draw-buffer blending maps onto
    // exactly this D3D11 feature.
    struct BlendTargetDesc {
        bool blend = false;
        D3D11_BLEND srcColor = D3D11_BLEND_ONE;
        D3D11_BLEND dstColor = D3D11_BLEND_ZERO;
        D3D11_BLEND srcAlpha = D3D11_BLEND_ONE;
        D3D11_BLEND dstAlpha = D3D11_BLEND_ZERO;
        D3D11_BLEND_OP opColor = D3D11_BLEND_OP_ADD;
        D3D11_BLEND_OP opAlpha = D3D11_BLEND_OP_ADD;
        UINT writeMask = D3D11_COLOR_WRITE_ENABLE_ALL;
    };
    std::vector<BlendTargetDesc> blendTargets;

    bool depthTest = true;
    bool depthWrite = true;
    D3D11_COMPARISON_FUNC depthFunc = D3D11_COMPARISON_LESS_EQUAL;

    bool cull = true;
    D3D11_FILL_MODE fillMode = D3D11_FILL_SOLID;
    INT depthBias = 0;
    FLOAT slopeScaledDepthBias = 0.0f;
    UINT colorWriteMask = D3D11_COLOR_WRITE_ENABLE_ALL;

    // True when the vertex shader reads gl_VertexID.  D3D11's SV_VertexID
    // excludes BaseVertexLocation/StartVertexLocation, so the Java side
    // rewrites the value to add a per-draw offset supplied at b13.
    bool usesVertexId = false;

    // Sizes (in bytes) of the uniform-buffer slots (b0..bN-1) declared by the
    // pipeline.  Feature level 10.x has no *SetConstantBuffers1, so each slot
    // gets its own DYNAMIC constant buffer that is refilled from the source
    // buffer's CPU shadow on every setUniform.
    std::vector<UINT> uniformBufferSizes;
};

// ---------------------------------------------------------------------------
// Resources.
// ---------------------------------------------------------------------------
// Lazily created typed UAV for one (mip, layer) pair.  A layer of -1 means
// the whole 2D array; single-layer textures always use -1.
struct TextureUav {
    UINT mip = 0;
    int layer = -1;
    ComPtr<ID3D11UnorderedAccessView> uav;
};

struct Texture {
    Device* device = nullptr;
    // Exactly one of these is populated.  `texture` is a 2D texture
    // (optionally an array/cube); `texture3D` is a real volume texture.
    // Volume textures cannot be represented by the array workaround: GLSL
    // sampler3D performs trilinear filtering across depth, which a 2D array
    // sampling path cannot express.
    ComPtr<ID3D11Texture2D> texture;
    ComPtr<ID3D11Texture3D> texture3D;
    ComPtr<ID3D11ShaderResourceView> srv;
    ComPtr<ID3D11RenderTargetView> rtv;
    // Linear companion of an sRGB render target.  The typeless resource backs
    // both views; GL_FRAMEBUFFER_SRGB selects which one a draw or clear uses.
    ComPtr<ID3D11RenderTargetView> rtvSrgb;
    ComPtr<ID3D11DepthStencilView> dsv;
    // Per-mip/layer UAVs, created lazily for storage-image bindings. FL11.0 only.
    std::vector<TextureUav> uavs;
    // Staging texture pool used for partial writeToTexture calls.  A single
    // staging texture serializes every Map(WRITE) behind the immediately
    // preceding copy that still reads it; rotating through a small ring lets
    // the CPU queue several sub-rect copies before a slot is reused.  Small
    // tiles (the atlas/common case) get a deeper ring because each slot is
    // tiny, while large rects use a short ring sized to avoid excessive
    // memory.  Each slot is grown only to the largest sub-rect it has seen.
    struct UploadStagingSlot {
        ComPtr<ID3D11Texture2D> texture;
        UINT width = 0;
        UINT height = 0;
        DXGI_FORMAT format = DXGI_FORMAT_UNKNOWN;
    };
    static constexpr UINT kSmallUploadStagingSlots = 64;
    static constexpr UINT kLargeUploadStagingSlots = 8;
    static constexpr UINT kSmallUploadStagingMaxBytes = 64u * 1024u;
    UploadStagingSlot smallUploadStaging[kSmallUploadStagingSlots];
    UploadStagingSlot largeUploadStaging[kLargeUploadStagingSlots];
    UINT smallUploadStagingNext = 0;
    UINT largeUploadStagingNext = 0;
    DXGI_FORMAT resourceFormat = DXGI_FORMAT_UNKNOWN;
    DXGI_FORMAT srvFormat = DXGI_FORMAT_UNKNOWN;
    DXGI_FORMAT dsvFormat = DXGI_FORMAT_UNKNOWN;
    // Concrete format for staging/readback/copy operations.  Typeless
    // resources cannot be used by a staging texture, so this carries the
    // matching typed view format instead.
    DXGI_FORMAT copyFormat = DXGI_FORMAT_UNKNOWN;
    UINT width = 0;
    UINT height = 0;
    UINT depthOrLayers = 1;
    UINT mipLevels = 1;
    UINT bytesPerPixel = 4;
    int usage = 0;
    bool depth = false;
    // R8G8B8A8 typeless storage with an sRGB shader-resource view.
    bool srgb = false;
    bool cube = false;
    // Created with D3D11_RESOURCE_MISC_GENERATE_MIPS: native GenerateMips
    // can regenerate the full chain without a CPU readback.
    bool generateMips = false;
    bool is3D = false;
    bool closed = false;

    ID3D11Resource* resource() const {
        return this->is3D
            ? static_cast<ID3D11Resource*>(this->texture3D.Get())
            : static_cast<ID3D11Resource*>(this->texture.Get());
    }
};

struct TextureView {
    // The owning device is cached here because a view may outlive its texture:
    // Vanilla's RenderTarget closes the color/depth texture before the
    // corresponding view.  Dereferencing view->texture at that point would
    // read freed memory, so every cleanup path must use this pointer instead.
    Device* device = nullptr;
    Texture* texture = nullptr;
    ComPtr<ID3D11ShaderResourceView> srv;
    // Per-view attachment views.  A view into a mip level must render to that
    // mip (TextureAtlas animates sprites through mip views).  An sRGB texture
    // gets both the linear and the sRGB render-target view for this mip.
    ComPtr<ID3D11RenderTargetView> rtv;
    ComPtr<ID3D11RenderTargetView> rtvSrgb;
    ComPtr<ID3D11DepthStencilView> dsv;
    UINT baseMip = 0;
    UINT mipLevels = 1;
    bool closed = false;
};

struct Buffer {
    Device* device = nullptr;
    ComPtr<ID3D11Buffer> buffer;
    UINT size = 0;          // logical size in bytes
    UINT capacity = 0;      // D3D11 buffer size (rounded up)
    int usage = 0;
    bool hasShadow = false;
    std::vector<uint8_t> shadow;
    uint64_t version = 1;

    // Dirty byte range [dirtyStart, dirtyEnd) accumulated since the last GPU
    // push of the shadow.  dirtyStart == kNoDirty means everything written has
    // already reached the GPU (or nothing was written yet).  Shadowed DEFAULT
    // buffers keep writes here and push only this range on the next bind or
    // draw that consumes the device resource.
    static constexpr UINT kNoDirty = 0xFFFFFFFFu;
    UINT dirtyStart = kNoDirty;
    UINT dirtyEnd = 0;

    // End of the byte range written by writeToBuffer() since the last
    // "orphan epoch" started.  A write at offset 0 or below this watermark
    // restarts the epoch (allocator reset / ring wrap) and is allowed to
    // rename the backing storage (Map WRITE_DISCARD) instead of appending.
    UINT writeEnd = 0;

    // End of the byte range [0, validEnd) whose contents the caller may still
    // read.  It starts at the initial-data length (or zero) and grows with
    // every write, map and copy.  A front write that covers this range can
    // discard the backing without preserving anything; a shorter one must
    // preserve the tail (Map WRITE).  This keeps GL's glBufferSubData
    // contract for every buffer, not just the streaming ones.
    UINT validEnd = 0;

    // Front-written streaming geometry (the engine's immediate vertex/index
    // buffers) is promoted from DEFAULT to DYNAMIC on its first partial write
    // at offset 0.  D3D11 then accepts the bytes through Map, so a per-upload
    // staging copy and CopySubresourceRegion disappear from the hot path.
    bool streamPromoted = false;

    // True only for a resource actually created with D3D11_USAGE_DYNAMIC.
    // Normal buffers are DEFAULT even when the GL usage allows mapping: the
    // CPU mirror is mapped and changed spans are uploaded lazily from it when
    // a draw or GPU copy consumes the device resource.
    // A DYNAMIC resource would need Map(WRITE_DISCARD), which renames the
    // backing while in-flight draws still read it; WARP serializes that and
    // the render thread stalls for the whole GPU queue.
    bool dynamicStorage = false;

    // Reusable scratch for whole-buffer pushes; grows to capacity once.
    std::vector<uint8_t> uploadScratch;

    // Map state.  A D3D11 map covers the whole buffer; Java sees a slice.
    bool mapped = false;
    bool mappedWrite = false;
    // True when consumer paths may publish pending writes implicitly.  GL
    // mappings without FLUSH_EXPLICIT publish on use/unmap; explicit-flush
    // mappings are published only by their flush calls.
    bool mappedAutoFlush = true;
    D3D11_MAP mapType = D3D11_MAP_READ;
    void* mappedPtr = nullptr;
    UINT mappedOffset = 0;
    UINT mappedSize = 0;
    // Snapshot of the mapped range at map time / after the last published
    // write.  Persistent mappings stay open across many draws; diffing the
    // live mapped bytes against this snapshot publishes only the spans the
    // client actually changed instead of re-uploading the whole slice.
    std::vector<uint8_t> mapSnapshot;
    bool mapSnapshotValid = false;

    // Lazily created staging buffer for readback / partial writes of
    // non-shadow buffers.  Partial writes map only the requested span, so
    // the staging resource grows to the largest span seen so far instead of
    // always matching the destination.
    ComPtr<ID3D11Buffer> staging;
    UINT stagingCapacity = 0;
    bool mappedShadowOnly = false;
    // Map served from the CPU mirror rather than a direct D3D11 Map (also
    // true for read-only shadow mappings); writable mappings record changed
    // spans as dirty for a deferred GPU push on the next consumer use.
    bool mappedViaShadow = false;

    // Discard-mapped scratch used as the copy source for aligned partial
    // writes into an unshadowed DEFAULT buffer.  A STAGING resource's
    // Map(WRITE) has to wait until every queued copy that reads it has
    // completed (a full render-thread stall per upload); a DYNAMIC resource
    // renamed with Map(WRITE_DISCARD) has no such dependency, so the CPU can
    // queue the next upload while the previous one is still in flight.  The
    // bytes are written at offset 0 and copied out with a box, exactly like
    // the staging path.
    ComPtr<ID3D11Buffer> upload;
    UINT uploadCapacity = 0;

    // Emulated typed-buffer texture (D3D11 feature level 10.x has no Buffer<T>).
    // The cached texture mirrors one byte slice of this buffer: shader element
    // zero corresponds to texelSliceOffset.  Any change to the slice, format or
    // buffer version invalidates the upload.
    ComPtr<ID3D11Texture2D> texelTexture;
    ComPtr<ID3D11ShaderResourceView> texelSrv;
    uint64_t texelVersion = 0;
    uint64_t texelSliceOffset = 0;
    uint64_t texelSliceLength = 0;
    UINT texelWidth = 0;
    UINT texelHeight = 0;
    int texelFormat = -1;
    // Reused upload staging for texel textures; resized in place when the
    // slice or geometry changes instead of allocating on every update.
    std::vector<uint8_t> texelScratch;

    // Byte ranges of the CPU shadow modified since the last texel-texture
    // upload.  Bounded and merged; overflow falls back to a full upload.
    // passSetTexelBuffer copies only the texel rows covering these ranges,
    // so a streaming texel buffer no longer re-uploads its whole slice on
    // every revision.
    struct TexelDirtyRange {
        UINT start;
        UINT end;
    };
    static constexpr size_t kMaxTexelDirtyRanges = 32;
    std::vector<TexelDirtyRange> texelDirtyRanges;
    bool texelDirtyOverflow = false;

    // Ring of staging textures for boxed row uploads into the texel texture.
    // Rotating slots keeps Map(WRITE) from waiting on the copy just queued
    // from the same staging resource.
    struct TexelStagingSlot {
        ComPtr<ID3D11Texture2D> texture;
        UINT width = 0;
        UINT height = 0;
        DXGI_FORMAT format = DXGI_FORMAT_UNKNOWN;
    };
    static constexpr UINT kTexelStagingSlots = 4;
    TexelStagingSlot texelStaging[kTexelStagingSlots];
    UINT texelStagingNext = 0;
    bool closed = false;
};

struct Sampler {
    Device* device = nullptr;
    ComPtr<ID3D11SamplerState> sampler;
    bool closed = false;
};

struct Pipeline {
    Device* device = nullptr;
    ComPtr<ID3D11VertexShader> vs;
    ComPtr<ID3D11PixelShader> ps;
    ComPtr<ID3D11InputLayout> inputLayout;
    ComPtr<ID3D11BlendState> blendState;
    ComPtr<ID3D11DepthStencilState> depthState;
    // Depth half of the pipeline's depth-stencil state.  D3D11 couples depth
    // and stencil into one state object while GL sets them independently, so
    // the stencil fields are filled in from the device at bind time.
    D3D11_DEPTH_STENCIL_DESC depthDesc{};
    ComPtr<ID3D11RasterizerState> rasterState;
    D3D11_PRIMITIVE_TOPOLOGY topology = D3D11_PRIMITIVE_TOPOLOGY_TRIANGLELIST;
    bool usesVertexId = false;
    UINT stride = 0;
    // Effective stride for each of the 16 D3D11 input-assembler vertex slots.
    UINT slotStrides[16] = {};
    std::vector<ComPtr<ID3D11Buffer>> constantBuffers;
    std::vector<UINT> constantBufferSizes;
    // Index into Device::pipelineNames, for device-removal diagnostics.
    uint32_t nameId = 0;
    // Last bytes uploaded to each constant-buffer slot.  When a draw binds a
    // uniform slice whose bytes match the snapshot, the upload is skipped
    // entirely; the slot already holds exactly those bytes.  Cleared when a
    // slot is grown.
    std::vector<std::vector<uint8_t>> uniformSnapshots;
    std::vector<char> uniformSnapshotValid;
    // CPU-side upload image for each constant-buffer slot.  Constant buffers
    // are D3D11_USAGE_DEFAULT and are written with UpdateSubresource(), which
    // snaps the data into the command stream before it returns.  A DYNAMIC
    // buffer written through Map(WRITE_DISCARD) instead has to keep the old
    // allocation alive for every queued draw that still reads it; on WARP that
    // turns each per-draw uniform update into a queue drain, which is the
    // dominant cost of a shader frame.
    std::vector<std::vector<uint8_t>> uniformStaging;
    bool closed = false;
};

struct ComputePipeline {
    Device* device = nullptr;
    ComPtr<ID3D11ComputeShader> cs;
    std::vector<ComPtr<ID3D11Buffer>> constantBuffers;
    std::vector<UINT> constantBufferSizes;
    std::string name;
    bool closed = false;
};

struct RenderPass {
    Device* device = nullptr;
    // Render-target slots in D3D11 order. A null entry is a hole (GL_NONE
    // draw buffer); OMSetRenderTargets accepts holes between bound views.
    std::vector<Texture*> colorTextures;
    std::vector<TextureView*> colorViews;
    Texture* depthTexture = nullptr;
    TextureView* depthView = nullptr;
    Pipeline* pipeline = nullptr;
    // Vertex buffers bound at the 16 D3D11 input-assembler slots (GL
    // ARB_vertex_attrib_binding exposes multiple binding points).
    Buffer* vertexBuffers[16] = {};
    // Bits set for slots whose vertexBuffers entry is non-null, so the
    // per-draw geometry refresh walks only bound slots.
    uint32_t vertexBufferMask = 0;
    Buffer* indexBuffer = nullptr;
    // Strong references to the resources actually bound.  A mod may delete or
    // reallocate a GL buffer while a pass object still exists (for example
    // whenever a render region is resized), and the pass must not keep a
    // dangling pointer into freed native state or bind a destroyed resource.
    ComPtr<ID3D11Buffer> vertexBufferResources[16];
    ComPtr<ID3D11Buffer> indexBufferResource;
    UINT vertexBufferSizes[16] = {};
    UINT indexBufferSize = 0;
    DXGI_FORMAT indexFormat = DXGI_FORMAT_R32_UINT;
    UINT targetWidth = 0;
    UINT targetHeight = 0;
    bool scissorEnabled = false;
    int scissorX = 0;
    int scissorY = 0;
    int scissorWidth = 0;
    int scissorHeight = 0;
    UINT boundSrvCount = 0;
    // GL constant blend colour; D3D11 initializes a NULL factor to
    // {1,1,1,1}, which is kept for engine passes until the GL layer sets it.
    float blendFactor[4] = {1.0f, 1.0f, 1.0f, 1.0f};
    // GL_FRAMEBUFFER_SRGB: selects the sRGB render-target view of every
    // sRGB-capable attachment for draws and clears in this pass.
    bool srgbWrite = false;
    // Last combined depth-stencil state this pass installed through the
    // shared context.  GL stencil state/ref can change between draws without
    // touching the pass, and another pass/clear/present can replace the
    // context state, so every draw re-syncs against these.
    uint64_t appliedDssKey = 0;
    UINT appliedDssRef = 0;
    bool dssApplied = false;
    bool closed = false;
    // Per-pass GPU timestamp slot.  timingFrame indexes passTimingFrames;
    // timingSample indexes its samples vector.
    int32_t timingFrame = -1;
    uint32_t timingSample = 0;

    // Scratch index buffer for emulated triangle fans.
    ComPtr<ID3D11Buffer> fanIndexBuffer;
    UINT fanIndexCapacity = 0;
    // Reusable scratch for the fan expansion; two heap allocations per fan
    // draw used to accompany the readback.
    std::vector<uint32_t> fanSourceScratch;
    std::vector<uint32_t> fanOutputScratch;
};

struct Fence {
    Device* device = nullptr;
    ComPtr<ID3D11Query> query;
    bool closed = false;
};

// GPU timer query (D3D11 timestamp disjoint).  Used only by the debug
// profiler; TimerQuery.FrameProfile polls getValue() until it is present.
struct Query {
    Device* device = nullptr;
    ComPtr<ID3D11Query> disjoint;
    ComPtr<ID3D11Query> start;
    ComPtr<ID3D11Query> end;
    bool begun = false;
    bool ended = false;
    bool hasResult = false;
    int64_t resultNanos = 0;
    // Occlusion queries (GL_SAMPLES_PASSED / GL_ANY_SAMPLES_PASSED) share the
    // object: one D3D11 query, reused after each result is read.
    ComPtr<ID3D11Query> occlusion;
    bool predicate = false;
    uint64_t resultCount = 0;
    bool closed = false;
};

// The most recently submitted draw, retained in a small ring so a device
// removal can report what the GPU was asked to execute.  Fixed-size and
// plain-old-data: recording one entry is a handful of stores with no
// allocation, which keeps the per-draw cost negligible.
struct LastDraw {
    uint32_t pipelineNameId = 0;
    uint32_t indexCount = 0;
    int32_t firstIndex = 0;
    int32_t baseVertex = 0;
    uint32_t instanceCount = 1;
    uint32_t targetWidth = 0;
    uint32_t targetHeight = 0;
    uint32_t stride = 0;
    uint32_t indexElementSize = 0;  // 0 for a non-indexed draw
    uint32_t topology = 0;
    uint32_t vertexBufferSize = 0;
    uint32_t indexBufferSize = 0;
    bool indexed = false;
};

struct Device {
    ComPtr<ID3D11Device> device;
    ComPtr<ID3D11DeviceContext> context;
    ComPtr<ID3D11DeviceContext1> context1;
    ComPtr<IDXGIFactory1> factory;
    ComPtr<IDXGIAdapter1> adapter;

    ComPtr<IDXGISwapChain> swapChain;
    ComPtr<ID3D11Texture2D> backBuffer;
    ComPtr<ID3D11RenderTargetView> backBufferRtv;
    HWND hwnd = nullptr;
    UINT swapWidth = 0;
    UINT swapHeight = 0;
    bool vsync = true;
    bool swapOccluded = false;
    bool hwndIsWindow = false;
    // Set before any swap-chain/device release so a present racing shutdown
    // stops submitting to a window or swapchain that is going away.
    bool closing = false;
    // While the window is occluded Present is skipped except for a periodic
    // probe; the probe is how the swapchain learns it is visible again.
    uint32_t occludedSkip = 0;
    UINT presentCount = 0;
    long lastPresentHr = 0;
    UINT blitCount = 0;

    // Windows presentation/scheduling features.  Tearing is only enabled on
    // swapchains created with DXGI_SWAP_CHAIN_FLAG_ALLOW_TEARING and is only
    // used while vsync is off.  MMCSS registration happens on the render
    // thread at the first Present; the handle must be reverted on that same
    // thread.
    bool tearingSupported = false;   // factory reported support
    bool tearingEnabled = false;     // swapchain carries the flag
    bool mmcssAttempted = false;
    HANDLE mmcssHandle = nullptr;
    HMODULE mmcssModule = nullptr;
    DWORD mmcssThreadId = 0;

    // Device-removal diagnostics.  Counters are cheap increments on the render
    // thread; the ring is only read when an API call reports failure.
    bool removalReported = false;
    uint64_t drawCount = 0;
    uint64_t frameDraws = 0;
    uint64_t framePasses = 0;
    uint64_t lastPresentMillis = 0;
    // Immutable 16-byte constant buffers holding one gl_VertexID offset each,
    // bound at b13 for vertex shaders that read SV_VertexID.  D3D11 excludes
    // BaseVertexLocation/StartVertexLocation from SV_VertexID, so GL semantics
    // add the per-draw offset from a constant buffer; caching one immutable
    // buffer per distinct offset avoids an UpdateSubresource on every draw.
    // The cache is capped and cleared wholesale when full.
    std::unordered_map<UINT, ComPtr<ID3D11Buffer>> vertexIdOffsetBuffers;
    UINT vertexIdOffset = 0;
    bool vertexIdOffsetValid = false;

    // Frame-pacing measurements. A CPU-side profiler can only see the render
    // thread, so it cannot distinguish "WARP is still rasterizing" from
    // "DXGI/compositor is holding the frame". A timestamp query pair measures
    // the GPU timeline directly, and the interval between presents gives the
    // CPU side.
    bool gpuTimerInit = false;
    bool gpuTimerDisabled = false;
    struct GpuTimerSlot {
        ComPtr<ID3D11Query> disjoint;
        ComPtr<ID3D11Query> start;
        ComPtr<ID3D11Query> end;
        bool pending = false;
    };
    GpuTimerSlot gpuTimers[4];
    uint32_t gpuTimerIndex = 0;
    uint32_t currentTimerSlot = 0;
    bool gpuSpanActive = false;
    uint64_t lastGpuMillis = 0;
    bool lastGpuSampleValid = false;
    // Reusable staging texture for copyTextureToBuffer readbacks.  Probes and
    // mods that read back small regions no longer create/destroy a staging
    // texture on every call.
    ComPtr<ID3D11Texture2D> readbackStaging;
    UINT readbackWidth = 0;
    UINT readbackHeight = 0;
    DXGI_FORMAT readbackFormat = DXGI_FORMAT_UNKNOWN;
    // Reusable one-slice staging for volume (3D) readbacks.
    ComPtr<ID3D11Texture3D> readbackStaging3D;
    UINT readback3DWidth = 0;
    UINT readback3DHeight = 0;
    DXGI_FORMAT readback3DFormat = DXGI_FORMAT_UNKNOWN;
    // Per-update clock sampling for the uniform census is optional: the
    // upload itself is only a memcpy + UpdateSubresource, and the clock call
    // is not needed unless someone is diagnosing the uniform path.
    bool uniformTimingEnabled = false;
    // Present-blocked stderr lines are throttled to transitions / 10 s so a
    // slow WARP world cannot flood the log.
    bool presentBlockedActive = false;
    uint64_t presentBlockedSuppressed = 0;
    std::chrono::steady_clock::time_point lastPresentBlockedReport{};
    // Per-pass GPU timing (diagnostic, enabled for the first 120 world
    // frames).  Two timestamp queries per pass share one disjoint bracket per
    // measured frame and are read back six frames later with
    // D3D11_ASYNC_GETDATA_DONOTFLUSH, so the measurement never stalls the
    // pipeline it measures.  Labels come from the Java render-pass wrapper.
    struct PassTimingSample {
        ComPtr<ID3D11Query> start;
        ComPtr<ID3D11Query> end;
        std::string label;
        UINT width = 0;
        UINT height = 0;
        bool ended = false;
    };
    struct PassTimingFrame {
        ComPtr<ID3D11Query> disjoint;
        ComPtr<ID3D11Query> frameStart;
        ComPtr<ID3D11Query> frameEnd;
        std::vector<PassTimingSample> samples;
        size_t cursor = 0;
        uint32_t passes = 0;
        bool pending = false;
    };
    static constexpr uint32_t kPassTimingFrames = 6;
    static constexpr uint32_t kPassTimingMaxFrames = 120;
    static constexpr uint32_t kPassTimingMinPasses = 16;
    PassTimingFrame passTimingFrames[kPassTimingFrames];
    uint32_t passTimingFrameIndex = 0;
    uint32_t currentPassTimingFrame = 0;
    bool passTimingInit = false;
    bool passTimingEnabled = true;
    bool passTimingFrameActive = false;
    uint32_t passTimingMeasuredFrames = 0;
    uint32_t passTimingRejectedPasses = 0;
    bool passTimingHasReported = false;
    std::chrono::steady_clock::time_point passTimingLastReport{};
    double passTimingFrameMillis = 0.0;
    double passTimingCoveredMillis = 0.0;
    double passTimingOverlapMillis = 0.0;
    std::unordered_map<std::string, double> passTimingTotals;
    std::unordered_map<std::string, uint64_t> passTimingCounts;

    // DYNAMIC streaming storage is a real-GPU optimization only: the first
    // write that looks like a ring-buffer reuse promotes the resource and
    // later uploads use Map(WRITE_DISCARD).  On WARP the rename waits for
    // every in-flight draw, so the default is DEFAULT storage everywhere.
    bool dynamicStreamingEnabled = false;
    // CPU time spent outside Present for the frame that just finished, i.e.
    // the gap between the previous Present returning and this one starting.
    // The frame period is this plus lastPresentMillis.
    std::chrono::steady_clock::time_point lastPresentEnd{};
    bool lastPresentEndValid = false;
    // Uniform upload census, reset every reported frame.
    uint64_t frameUniformCalls = 0;
    uint64_t frameUniformSkips = 0;
    uint64_t frameUniformBytes = 0;
    uint64_t frameUniformMicros = 0;
    uint64_t frameUniformMaxMicros = 0;
    // Frame-pacing window. Single frames are too noisy to tell whether the
    // GPU or the compositor owns the frame time, so accumulate world frames
    // and report averages once per window. A window closes after 300 frames
    // or 10 s of wall time, whichever comes first, so very low frame rates
    // still report promptly. Frames without draws (menus, occlusion) are
    // skipped.
    uint32_t pacingWindowFrames = 0;
    uint32_t pacingWindowGpuSamples = 0;
    std::chrono::steady_clock::time_point pacingWindowStart{};
    bool pacingWindowStarted = false;
    uint64_t pacingWindowSubmitMicros = 0;
    uint64_t pacingWindowPresentMicros = 0;
    uint64_t pacingWindowGpuMicros = 0;
    uint64_t pacingWindowDraws = 0;
    uint64_t pacingWindowPasses = 0;
    uint64_t pacingWindowUniformCalls = 0;
    uint64_t pacingWindowUniformSkips = 0;
    uint64_t pacingWindowUniformBytes = 0;
    uint64_t pacingWindowUniformMicros = 0;
    uint64_t pacingWindowUniformMaxMicros = 0;
    std::vector<std::string> pipelineNames;
    LastDraw lastDraws[16];
    unsigned lastDrawCursor = 0;

    D3D_FEATURE_LEVEL featureLevel = D3D_FEATURE_LEVEL_9_1;
    bool clearViewSupported = false;
    std::string adapterName;
    std::string vendorName;
    std::string versionText;
    UINT vendorId = 0;
    UINT deviceId = 0;
    UINT maxTextureSize = 8192;

    D3DCompiler compiler;

    // Fullscreen present blit (samples the main render target with a V flip).
    ComPtr<ID3D11VertexShader> blitVs;
    ComPtr<ID3D11PixelShader> blitPs;
    ComPtr<ID3D11SamplerState> blitSampler;
    ComPtr<ID3D11BlendState> blitBlend;
    ComPtr<ID3D11DepthStencilState> blitDepth;
    ComPtr<ID3D11RasterizerState> blitRaster;

    // GL stencil state (combined with each pipeline's depth half into a
    // cached D3D11 depth-stencil state).  Defaults match GL: disabled,
    // ALWAYS/KEEP, ref 0, all mask bits set.
    bool stencilEnabled = false;
    D3D11_COMPARISON_FUNC stencilFunc = D3D11_COMPARISON_ALWAYS;
    UINT stencilRef = 0;
    UINT8 stencilReadMask = 0xFF;
    UINT8 stencilWriteMask = 0xFF;
    D3D11_STENCIL_OP stencilFail = D3D11_STENCIL_OP_KEEP;
    D3D11_STENCIL_OP stencilDepthFail = D3D11_STENCIL_OP_KEEP;
    D3D11_STENCIL_OP stencilPass = D3D11_STENCIL_OP_KEEP;
    // Combined depth+stencil states created so far, keyed by the exact bit
    // encoding of the depth half and the device's stencil state.
    std::unordered_map<uint64_t, ComPtr<ID3D11DepthStencilState>> dssCache;
    // Set when code outside the pass state cache binds OMSetDepthStencilState
    // directly (clear-region draw, present blit); the next pass draw restores
    // its own combined state even if it thinks it already installed it.
    bool dssExternal = false;

    // High-water marks of SRV/sampler slots actually bound since the last
    // unbind.  unbindPixelAndVertexResources only clears up to these marks:
    // clearing all 128 SRV + 16 sampler slots on both stages on every render
    // pass create/destroy was ~290 redundant driver calls per pass.
    UINT maxBoundSrvSlot = 0;      // exclusive
    UINT maxBoundSamplerSlot = 0;  // exclusive
    // Last SRV/sampler bound on each stage slot.  Content updates to a texel
    // buffer keep the same SRV object; comparing the slot avoids re-issuing
    // the two SetShaderResources calls on every draw whose buffer revision
    // changed.  The context itself retains every bound interface, so these
    // exact pointers stay valid until the slot is explicitly replaced or
    // cleared, and every direct binding site updates the cache alongside the
    // driver call.
    ID3D11ShaderResourceView* boundSrvPs[
        D3D11_COMMONSHADER_INPUT_RESOURCE_SLOT_COUNT] = {};
    ID3D11ShaderResourceView* boundSrvVs[
        D3D11_COMMONSHADER_INPUT_RESOURCE_SLOT_COUNT] = {};
    ID3D11SamplerState* boundSamplerPs[
        D3D11_COMMONSHADER_SAMPLER_SLOT_COUNT] = {};
    ID3D11SamplerState* boundSamplerVs[
        D3D11_COMMONSHADER_SAMPLER_SLOT_COUNT] = {};

    // Passes that are currently alive.  GL resources are unrooted handles:
    // a mod may delete a texture or buffer that a pass still has bound.  The
    // pass keeps its own COM reference for the draw, but these lists let the
    // destroy paths drop the stale descriptors so a later draw can never
    // dereference freed native state.
    std::vector<RenderPass*> openPasses;

    // Views that are currently alive.  Vanilla's RenderTarget destroys the
    // texture before its view, so destroyTexture clears the view->texture
    // back-pointer through this list before the texture object is freed.
    std::vector<TextureView*> openViews;

    // Scissored clear fallback for feature level 10.x, where
    // ID3D11DeviceContext1::ClearView (the only rect-aware clear) is not
    // guaranteed to be available.  Draws a fullscreen triangle with a
    // constant color and SV_Depth, clipped by the scissor rectangle.
    ComPtr<ID3D11VertexShader> clearVs;
    ComPtr<ID3D11PixelShader> clearPs;
    ComPtr<ID3D11Buffer> clearConstants;
    ComPtr<ID3D11BlendState> clearBlend;
    ComPtr<ID3D11DepthStencilState> clearDepth;
    ComPtr<ID3D11RasterizerState> clearRaster;
    // Write-mask variants used by scissored/masked GL clears.
    std::unordered_map<UINT, ComPtr<ID3D11BlendState>> clearBlendCache;

    // Free-buffer pool (render-thread only; see the buffer-pool comment in
    // dx11_device.cpp).  Keyed by (usage, capacity); whole Buffer objects are
    // parked so the ID3D11Buffer, the DYNAMIC upload ring and the CPU shadow
    // survive a close/recreate cycle.  bufferPoolOrder is FIFO (oldest
    // first) and drives eviction once bufferPoolBytes exceeds the budget.
    std::unordered_map<uint64_t, std::vector<Buffer*>> bufferPool;
    std::deque<Buffer*> bufferPoolOrder;
    size_t bufferPoolBytes = 0;
};

// ---------------------------------------------------------------------------
// Device / swapchain.
// ---------------------------------------------------------------------------
Device* createDevice(HWND hwnd, std::string& error);
void destroyDevice(Device* device);

// Ensures the swapchain exists at the requested size and presents the back
// buffer.  `width`/`height` are framebuffer pixels.
bool present(Device* device, UINT width, UINT height, std::string& error);

// Blits a color texture to the current back buffer (with the final Y flip).
bool blitToBackBuffer(Device* device, Texture* source, std::string& error);

// Diagnostics: write mip 0 of a texture (or the swapchain back buffer) to a
// 32-bit BMP.  Rows are written bottom-up, matching the flipped render target
// layout (row 0 is the logical bottom).
bool dumpTexture(Device* device, Texture* texture, const std::string& path, std::string& error);
bool dumpBackBuffer(Device* device, const std::string& path, std::string& error);

// Human-readable swapchain state for the Java log.
std::string presentInfo(Device* device);

// Device-removal diagnostics: on the first failure that reports a removed
// device, log GetDeviceRemovedReason() plus the last submitted draws, and
// return a suffix the caller can append to its error message.
void noteDeviceFailure(Device* device, const char* operation, HRESULT hr);
std::string deviceFailureSuffix(Device* device);

void setVsync(Device* device, bool vsync);

// ---------------------------------------------------------------------------
// Resource creation / destruction.
// ---------------------------------------------------------------------------
Texture* createTexture(
    Device* device,
    int usage,
    int format,
    UINT width,
    UINT height,
    UINT depthOrLayers,
    UINT mipLevels,
    std::string& error);

// Creates a real ID3D11Texture3D.  GL sampler3D is only correct with volume
// storage (trilinear filtering across the Z axis and integer Z coordinates).
Texture* createTexture3D(
    Device* device,
    int usage,
    int format,
    UINT width,
    UINT height,
    UINT depth,
    UINT mipLevels,
    std::string& error);

// Replaces a live 2D texture's storage and recreates its own views and every
// open TextureView of it in place, keeping both pointer identities stable so
// open render passes never hold freed attachment views.
bool redefineTexture(
    Texture* texture,
    int format,
    UINT width,
    UINT height,
    UINT mipLevels,
    std::string& error);
TextureView* createTextureView(
    Device* device,
    Texture* texture,
    UINT baseMip,
    UINT mipLevels,
    std::string& error);

void destroyTexture(Texture* texture);
void destroyTextureView(TextureView* view);

Buffer* createBuffer(
    Device* device,
    int usage,
    UINT size,
    const void* initialData,
    UINT initialSize,
    std::string& error);

void destroyBuffer(Buffer* buffer);

// Buffer-pool maintenance (see the buffer-pool comment in dx11_device.cpp).
bool bufferPoolEligible(const Buffer* buffer);
void bufferPoolPush(Device* device, Buffer* buffer);
Buffer* bufferPoolTake(Device* device, int usage, UINT capacity);
void bufferPoolDestroyOldest(Device* device);
void bufferPoolRelease(Buffer* buffer);

Sampler* createSampler(
    Device* device,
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
    float borderA,
    std::string& error);

void destroySampler(Sampler* sampler);

// Diagnostic descriptions of the actual native view/sampler state.
std::string describeTextureView(TextureView* view);
std::string describeSampler(Sampler* sampler);

// ---------------------------------------------------------------------------
// Commands.
// ---------------------------------------------------------------------------
bool writeToBuffer(
    Buffer* buffer,
    UINT offset,
    const void* data,
    UINT size,
    std::string& error);

// Maps a buffer slice.  Returns the CPU address of the first byte of the slice
// or nullptr on failure.  `read`/`write` follow GpuBuffer usage rules.
void* mapBuffer(
    Buffer* buffer,
    UINT offset,
    UINT size,
    bool read,
    bool write,
    bool autoFlush,
    std::string& error);

// Releases the mapping and publishes pending mapped writes.  Returns true
// when the published mapping reported changed bytes.
bool unmapBuffer(Buffer* buffer);

// Releases an open mapping without publishing its changed spans.  Used when
// the buffer storage is replaced or deleted while a mapping is still open.
void discardMappedBuffer(Buffer* buffer);

// Publishes the changed spans inside [relOffset, relOffset + relSize) of the
// active write mapping.  Offsets are relative to the mapping start, matching
// glFlushMappedBufferRange.  Returns true when the call completed (even with
// no changes); *changed reports whether any bytes differed and were
// published.  Native consumers call this before reading a persistently mapped
// buffer so draws, uniforms, copies and indirect commands see current bytes.
bool flushMappedBuffer(
    Buffer* buffer,
    UINT relOffset,
    UINT relSize,
    bool* changed,
    std::string& error);

bool copyBufferToBuffer(
    Buffer* source,
    UINT sourceOffset,
    Buffer* destination,
    UINT destinationOffset,
    UINT size,
    std::string& error);

bool writeToTexture(
    Texture* texture,
    UINT mip,
    UINT layer,
    UINT x,
    UINT y,
    UINT width,
    UINT height,
    const void* data,
    UINT srcRowStride,
    std::string& error);

bool writeToTexture3D(
    Texture* texture,
    UINT mip,
    UINT x,
    UINT y,
    UINT z,
    UINT width,
    UINT height,
    UINT depth,
    const void* data,
    UINT srcRowStride,
    UINT srcDepthPitch,
    std::string& error);

// Regenerates every mip level from level 0 with the D3D11 box-filter path.
// The texture must have been created with GENERATE_MIPS.  Returns false when
// the native resource cannot generate mipmaps (the caller may then use its
// CPU fallback).
bool generateMips(Texture* texture, std::string& error);

bool copyTextureToBuffer(
    Texture* texture,
    Buffer* buffer,
    UINT bufferOffset,
    UINT mip,
    UINT layer,
    UINT x,
    UINT y,
    UINT width,
    UINT height,
    std::string& error);

bool copyTextureToTexture(
    Texture* source,
    Texture* destination,
    UINT mip,
    UINT srcX,
    UINT srcY,
    UINT dstX,
    UINT dstY,
    UINT width,
    UINT height,
    std::string& error);

bool clearColorTexture(
    Device* device,
    Texture* texture,
    UINT32 argb,
    std::string& error);

bool clearDepthTexture(
    Device* device,
    Texture* texture,
    double depth,
    std::string& error);

// Clears the depth and/or stencil planes of a depth-stencil texture with
// independent flags.  Clearing stencil on a depth-only format drops the
// stencil flag instead of failing.
bool clearDepthStencilTexture(
    Device* device,
    Texture* texture,
    bool clearDepth,
    double depth,
    bool clearStencil,
    int stencil,
    std::string& error);

bool clearColorAndDepthTexture(
    Device* device,
    Texture* color,
    UINT32 argb,
    Texture* depth,
    double depthValue,
    const int* rect,
    std::string& error);

// Clears the actual attachment views of a pass (including mip views) without
// binding render targets or touching any context state.  The GL compatibility
// layer opens a lazy pass and applies its clear immediately, then only
// materializes a native pass if a non-custom draw needs one.
bool clearRenderPassViews(
    Device* device,
    TextureView* colorView,
    bool clearColor,
    UINT32 colorValue,
    TextureView* depthView,
    bool clearDepth,
    double depthValue,
    std::string& error);

// GL-correct colour clear of one attachment view.  `rect` is a GL
// bottom-left rectangle (x, y, width, height) or null for the whole view.
// `mask` is a D3D11_COLOR_WRITE_ENABLE_* bitmask; a full clear with all bits
// set uses ClearRenderTargetView, anything else draws a scissored quad with
// the mask in the blend state.  `srgb` selects the sRGB render-target view of
// an sRGB-capable attachment.
bool clearColorViewEx(
    Device* device,
    TextureView* view,
    const float color[4],
    const int* rect,
    UINT mask,
    bool srgb,
    std::string& error);

// GL-correct depth/stencil clear of one attachment view.  Depth and stencil
// writes honour the GL write masks; a masked or scissored clear uses a
// fullscreen draw with SV_Depth and a REPLACE stencil state.
bool clearDepthStencilViewEx(
    Device* device,
    TextureView* view,
    bool clearDepth,
    float depth,
    bool depthMask,
    bool clearStencil,
    int stencil,
    int stencilWriteMask,
    const int* rect,
    std::string& error);

// ---------------------------------------------------------------------------
// Pipelines.
// ---------------------------------------------------------------------------
Pipeline* createPipeline(
    Device* device, const PipelineDesc& desc,
    int vertexOptimization, int fragmentOptimization,
    std::string& error);
void destroyPipeline(Pipeline* pipeline);

// ---------------------------------------------------------------------------
// Compute (feature level 11.0+).  Feature level 10.x has no compute stage or
// UAVs; the Java layer only advertises GL compute when these are available.
// ---------------------------------------------------------------------------
bool supportsUavFormat(Device* device, int format);

ComputePipeline* createComputePipeline(
    Device* device,
    const std::string& name,
    const std::string& hlsl,
    const std::vector<UINT>& uniformSizes,
    std::string& error);

void destroyComputePipeline(ComputePipeline* pipeline);

// Uploads the constant-buffer bytes and binds the program's SRV/sampler/UAV
// slots for one direct dispatch.  Every binding is released before returning
// so the next graphics pass starts from a clean pipeline stage.
bool dispatchCompute(
    Device* device,
    ComputePipeline* pipeline,
    const void* uniformData,
    UINT uniformLength,
    const std::vector<TextureView*>& srvViews,
    const std::vector<UINT>& srvSlots,
    const std::vector<Sampler*>& samplers,
    const std::vector<UINT>& samplerSlots,
    const std::vector<Texture*>& uavTextures,
    const std::vector<UINT>& uavSlots,
    const std::vector<UINT>& uavMips,
    const std::vector<int>& uavLayers,
    UINT groupsX,
    UINT groupsY,
    UINT groupsZ,
    std::string& error);

// ---------------------------------------------------------------------------
// Render passes.
// ---------------------------------------------------------------------------
RenderPass* createRenderPass(
    Device* device,
    TextureView* colorView,
    TextureView* depthView,
    bool clearColor,
    UINT32 clearColorValue,
    bool clearDepth,
    double clearDepthValue,
    const std::string& label,
    std::string& error);

// Multi-target pass used by the GL compatibility layer. `colorViews` is in
// render-target-slot order; null entries are holes. No attachment is cleared.
RenderPass* createRenderPassMulti(
    Device* device,
    const std::vector<TextureView*>& colorViews,
    TextureView* depthView,
    const std::string& label,
    std::string& error);

void destroyRenderPass(RenderPass* pass);

// GL stencil state for the shared D3D11 context.  Functions/ops use
// D3D11_COMPARISON_FUNC / D3D11_STENCIL_OP values; masks are clamped to 8
// bits.  Applied to a pass at its next pipeline set or draw.
void setStencilState(
    Device* device,
    bool enabled,
    int func,
    int ref,
    int readMask,
    int writeMask,
    int fail,
    int zfail,
    int pass);

void passSetPipeline(RenderPass* pass, Pipeline* pipeline);
void passSetUniform(RenderPass* pass, UINT slot, Buffer* buffer, UINT offset, UINT size);
// Binds an emulated typed buffer (D3D11 FL10.x has no Buffer<T>) as a texture.
// `offset`/`length` select the byte slice of the GL buffer view the shader
// addresses from element zero.  `format` uses the TextureFormat ordinal:
// 0=RGBA8, 1=RED8, 2=RED8I.
void passSetTexelBuffer(
    RenderPass* pass, UINT slot, Buffer* buffer, uint64_t offset,
    uint64_t length, int format);
// Detaches a shader-resource view from a slot on both shader stages.
void passUnbindSrv(RenderPass* pass, UINT srvSlot);
void passBindTexture(
    RenderPass* pass, UINT srvSlot, UINT samplerSlot, TextureView* view,
    Sampler* sampler);
void passSetVertexBuffer(RenderPass* pass, UINT slot, Buffer* buffer);
void passSetIndexBuffer(RenderPass* pass, Buffer* buffer, bool index32);
void passSetBlendFactor(RenderPass* pass, float r, float g, float b, float a);
// GL_FRAMEBUFFER_SRGB: rebinds the pass's render targets to the sRGB views of
// every sRGB-capable attachment (or back to the linear views).
void passSetSrgbWrite(RenderPass* pass, bool srgb);
void passSetScissor(RenderPass* pass, bool enabled, int x, int y, int width, int height);
void passSetViewport(RenderPass* pass, int x, int y, int width, int height);
void passDrawIndexed(RenderPass* pass, UINT firstIndex, UINT indexCount, int baseVertex, UINT instanceCount);
void passDraw(RenderPass* pass, UINT firstVertex, UINT vertexCount, UINT instanceCount);
// Batched draws sharing one pass preparation.  Indexed commands pack four
// ints each: firstIndex, indexCount, baseVertex, instanceCount.  Non-indexed
// commands pack three ints each: firstVertex, vertexCount, instanceCount.
void passDrawIndexedBatch(RenderPass* pass, const int* commands, UINT commandCount);
void passDrawBatch(RenderPass* pass, const int* commands, UINT commandCount);

// ---------------------------------------------------------------------------
// Fences / queries.
// ---------------------------------------------------------------------------
Fence* createFence(Device* device, std::string& error);
bool fenceCompleted(Fence* fence);
bool fenceAwait(Fence* fence, int64_t timeoutNanos);
void destroyFence(Fence* fence);

// Creates and begins a GPU timer query (timestamp disjoint).
Query* createTimerQuery(Device* device, std::string& error);
void timerQueryEnd(Query* query);

// Returns true and writes the elapsed GPU nanoseconds when the result is
// ready; returns false while the GPU has not finished the query yet.  With
// wait=false the poll never blocks the calling thread.
bool queryGetValue(Query* query, int64_t& nanos, bool& ready, bool wait = true);

// GL occlusion queries.  D3D11_QUERY_OCCLUSION counts samples that passed the
// depth/stencil test (GL_SAMPLES_PASSED); D3D11_QUERY_OCCLUSION_PREDICATE is
// the boolean form (GL_ANY_SAMPLES_PASSED).  Begin/End must be issued into the
// same immediate context as the draws they bracket, which is how this backend
// submits everything.
Query* createOcclusionQuery(Device* device, bool predicate, std::string& error);
void occlusionQueryBegin(Query* query);
void occlusionQueryEnd(Query* query);
// Returns true when a result is available.  With wait=true the call blocks
// until the GPU has finished the query, matching GL_QUERY_RESULT.
bool occlusionQueryResult(Query* query, uint64_t& value, bool wait);

void destroyQuery(Query* query);

}  // namespace dx11mc
