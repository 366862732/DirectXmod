#include "dx11_device.h"

#include <algorithm>
#include <array>
#include <atomic>
#include <chrono>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <fstream>
#include <iterator>
#include <limits>
#include <thread>
#include <utility>
#include <vector>
#if defined(_MSC_VER)
#include <intrin.h>
#endif

namespace dx11mc {
namespace {

// Lightweight upload-path counters. The sampler profile only shows that
// nativeWriteToBuffer is hot; these counters split it into the actual D3D11
// path (full UpdateSubresource, staging copy, dynamic map kind, promotion) so
// profiling can attribute the remaining time.
struct BufferWriteStats {
    std::atomic<uint64_t> calls{0};
    std::atomic<uint64_t> bytes{0};
    std::atomic<uint64_t> fullWrites{0};
    std::atomic<uint64_t> stagingWrites{0};
    std::atomic<uint64_t> dynamicWrites{0};
    std::atomic<uint64_t> discardMaps{0};
    std::atomic<uint64_t> restoreMaps{0};
    std::atomic<uint64_t> appendMaps{0};
    std::atomic<uint64_t> promotions{0};
    std::atomic<uint64_t> scratchWrites{0};
    std::atomic<uint64_t> readbacks{0};
};
BufferWriteStats g_bufferWriteStats;
std::atomic<uint64_t> g_lastBufferWriteLogNanos{0};

void maybeLogBufferWriteStats() {
    const uint64_t now = static_cast<uint64_t>(
        std::chrono::duration_cast<std::chrono::nanoseconds>(
            std::chrono::steady_clock::now().time_since_epoch())
            .count());
    uint64_t last = g_lastBufferWriteLogNanos.load(std::memory_order_relaxed);
    if (last != 0 && now - last < 10'000'000'000ull) {
        return;
    }
    if (!g_lastBufferWriteLogNanos.compare_exchange_strong(
            last, now, std::memory_order_relaxed)) {
        return;
    }
    std::fprintf(
        stderr,
        "[dx11] buffer-writes: calls=%llu bytes=%llu full=%llu staging=%llu "
        "dynamic=%llu discard=%llu restore=%llu append=%llu promoted=%llu "
        "scratch=%llu readbacks=%llu\n",
        static_cast<unsigned long long>(
            g_bufferWriteStats.calls.load(std::memory_order_relaxed)),
        static_cast<unsigned long long>(
            g_bufferWriteStats.bytes.load(std::memory_order_relaxed)),
        static_cast<unsigned long long>(
            g_bufferWriteStats.fullWrites.load(std::memory_order_relaxed)),
        static_cast<unsigned long long>(
            g_bufferWriteStats.stagingWrites.load(std::memory_order_relaxed)),
        static_cast<unsigned long long>(
            g_bufferWriteStats.dynamicWrites.load(std::memory_order_relaxed)),
        static_cast<unsigned long long>(
            g_bufferWriteStats.discardMaps.load(std::memory_order_relaxed)),
        static_cast<unsigned long long>(
            g_bufferWriteStats.restoreMaps.load(std::memory_order_relaxed)),
        static_cast<unsigned long long>(
            g_bufferWriteStats.appendMaps.load(std::memory_order_relaxed)),
        static_cast<unsigned long long>(
            g_bufferWriteStats.promotions.load(std::memory_order_relaxed)),
        static_cast<unsigned long long>(
            g_bufferWriteStats.scratchWrites.load(std::memory_order_relaxed)),
        static_cast<unsigned long long>(
            g_bufferWriteStats.readbacks.load(std::memory_order_relaxed)));
}

struct FormatInfo {
    DXGI_FORMAT resource = DXGI_FORMAT_UNKNOWN;
    DXGI_FORMAT srv = DXGI_FORMAT_UNKNOWN;
    DXGI_FORMAT dsv = DXGI_FORMAT_UNKNOWN;
    UINT bytesPerPixel = 4;
    bool depth = false;
    // Optional sRGB render-target view for typeless R8G8B8A8 storage.
    DXGI_FORMAT rtvSrgb = DXGI_FORMAT_UNKNOWN;
    // Concrete format for staging/copy when `resource` is typeless.
    DXGI_FORMAT copy = DXGI_FORMAT_UNKNOWN;
};

FormatInfo formatInfo(int format) {
    switch (format) {
        case 0:  // RGBA8
            return {DXGI_FORMAT_R8G8B8A8_UNORM, DXGI_FORMAT_R8G8B8A8_UNORM,
                    DXGI_FORMAT_UNKNOWN, 4, false};
        case 1:  // RED8
            return {DXGI_FORMAT_R8_UNORM, DXGI_FORMAT_R8_UNORM,
                    DXGI_FORMAT_UNKNOWN, 1, false};
        case 2:  // RED8I (GL_R8I, used by CloudFaces)
            return {DXGI_FORMAT_R8_SINT, DXGI_FORMAT_R8_SINT,
                    DXGI_FORMAT_UNKNOWN, 1, false};
        case 3:  // DEPTH32
            return {DXGI_FORMAT_R32_TYPELESS, DXGI_FORMAT_R32_FLOAT,
                    DXGI_FORMAT_D32_FLOAT, 4, true};
        case 4:  // R32F (GL_R32F through the compat layer)
            return {DXGI_FORMAT_R32_FLOAT, DXGI_FORMAT_R32_FLOAT,
                    DXGI_FORMAT_UNKNOWN, 4, false};
        case 5:  // RGB10_A2 (GL_RGB10_A2, packed 2/10/10/10)
            return {DXGI_FORMAT_R10G10B10A2_UNORM, DXGI_FORMAT_R10G10B10A2_UNORM,
                    DXGI_FORMAT_UNKNOWN, 4, false};
        case 6:  // R11F_G11F_B10F (GL_R11F_G11F_B10F, packed 10/11/11 float)
            return {DXGI_FORMAT_R11G11B10_FLOAT, DXGI_FORMAT_R11G11B10_FLOAT,
                    DXGI_FORMAT_UNKNOWN, 4, false};
        case 7:  // RGBA16 (GL_RGBA16; GL_RGB16 is promoted on upload)
            return {DXGI_FORMAT_R16G16B16A16_UNORM, DXGI_FORMAT_R16G16B16A16_UNORM,
                    DXGI_FORMAT_UNKNOWN, 8, false};
        case 8:  // RG16F (GL_RG16F)
            return {DXGI_FORMAT_R16G16_FLOAT, DXGI_FORMAT_R16G16_FLOAT,
                    DXGI_FORMAT_UNKNOWN, 4, false};
        case 9:  // RGBA16F (GL_RGBA16F; GL_RGB16F is promoted on upload)
            return {DXGI_FORMAT_R16G16B16A16_FLOAT, DXGI_FORMAT_R16G16B16A16_FLOAT,
                    DXGI_FORMAT_UNKNOWN, 8, false};
        case 10:  // RG32F (GL_RG32F)
            return {DXGI_FORMAT_R32G32_FLOAT, DXGI_FORMAT_R32G32_FLOAT,
                    DXGI_FORMAT_UNKNOWN, 8, false};
        case 11:  // RGBA32F (GL_RGBA32F; GL_RGB32F is promoted on upload)
            return {DXGI_FORMAT_R32G32B32A32_FLOAT, DXGI_FORMAT_R32G32B32A32_FLOAT,
                    DXGI_FORMAT_UNKNOWN, 16, false};
        case 12:  // R16F (GL_R16F)
            return {DXGI_FORMAT_R16_FLOAT, DXGI_FORMAT_R16_FLOAT,
                    DXGI_FORMAT_UNKNOWN, 2, false};
        case 13:  // RG16 (GL_RG16)
            return {DXGI_FORMAT_R16G16_UNORM, DXGI_FORMAT_R16G16_UNORM,
                    DXGI_FORMAT_UNKNOWN, 4, false};
        case 14:  // R16 (GL_R16)
            return {DXGI_FORMAT_R16_UNORM, DXGI_FORMAT_R16_UNORM,
                    DXGI_FORMAT_UNKNOWN, 2, false};
        case 15:  // RG8 (GL_RG8)
            return {DXGI_FORMAT_R8G8_UNORM, DXGI_FORMAT_R8G8_UNORM,
                    DXGI_FORMAT_UNKNOWN, 2, false};
        case 16:  // RGBA8_SNORM (GL_RGBA8_SNORM; GL_RGB8_SNORM is promoted)
            return {DXGI_FORMAT_R8G8B8A8_SNORM, DXGI_FORMAT_R8G8B8A8_SNORM,
                    DXGI_FORMAT_UNKNOWN, 4, false};
        case 17:  // R8_SNORM (GL_R8_SNORM)
            return {DXGI_FORMAT_R8_SNORM, DXGI_FORMAT_R8_SNORM,
                    DXGI_FORMAT_UNKNOWN, 1, false};
        case 18:  // RG8_SNORM (GL_RG8_SNORM)
            return {DXGI_FORMAT_R8G8_SNORM, DXGI_FORMAT_R8G8_SNORM,
                    DXGI_FORMAT_UNKNOWN, 2, false};
        case 19:  // R16_SNORM (GL_R16_SNORM)
            return {DXGI_FORMAT_R16_SNORM, DXGI_FORMAT_R16_SNORM,
                    DXGI_FORMAT_UNKNOWN, 2, false};
        case 20:  // RG16_SNORM (GL_RG16_SNORM)
            return {DXGI_FORMAT_R16G16_SNORM, DXGI_FORMAT_R16G16_SNORM,
                    DXGI_FORMAT_UNKNOWN, 4, false};
        case 21:  // RGBA16_SNORM (GL_RGBA16_SNORM)
            return {DXGI_FORMAT_R16G16B16A16_SNORM, DXGI_FORMAT_R16G16B16A16_SNORM,
                    DXGI_FORMAT_UNKNOWN, 8, false};
        case 22:  // R8UI (GL_R8UI, integer image used by voxel light volumes)
            return {DXGI_FORMAT_R8_UINT, DXGI_FORMAT_R8_UINT,
                    DXGI_FORMAT_UNKNOWN, 1, false};
        case 23:  // DEPTH24_STENCIL8 (GL_DEPTH24_STENCIL8; engine DEPTH32)
            return {DXGI_FORMAT_R24G8_TYPELESS,
                    DXGI_FORMAT_R24_UNORM_X8_TYPELESS,
                    DXGI_FORMAT_D24_UNORM_S8_UINT, 4, true,
                    DXGI_FORMAT_UNKNOWN, DXGI_FORMAT_R24_UNORM_X8_TYPELESS};
        case 24:  // SRGB8 / SRGB8_ALPHA8 (GL sRGB colour textures)
            // GL stores the supplied bytes unchanged and only applies the sRGB
            // transfer function when sampling or rendering.  A typeless
            // resource with a linear RTV, an sRGB RTV and an sRGB SRV is the
            // exact D3D11 equivalent.
            return {DXGI_FORMAT_R8G8B8A8_TYPELESS,
                    DXGI_FORMAT_R8G8B8A8_UNORM_SRGB,
                    DXGI_FORMAT_UNKNOWN, 4, false,
                    DXGI_FORMAT_R8G8B8A8_UNORM_SRGB,
                    DXGI_FORMAT_R8G8B8A8_UNORM};
        case 25:  // RGBA8UI (GL_RGBA8UI; integer texel buffer storage)
            return {DXGI_FORMAT_R8G8B8A8_UINT, DXGI_FORMAT_R8G8B8A8_UINT,
                    DXGI_FORMAT_UNKNOWN, 4, false};
        case 26:  // RGBA32UI (GL_RGBA32UI; 32-bit integer texel buffer storage)
            return {DXGI_FORMAT_R32G32B32A32_UINT, DXGI_FORMAT_R32G32B32A32_UINT,
                    DXGI_FORMAT_UNKNOWN, 16, false};
        case 27:  // RG32UI (GL_RG32UI; 2x32-bit unsigned integer target)
            return {DXGI_FORMAT_R32G32_UINT, DXGI_FORMAT_R32G32_UINT,
                    DXGI_FORMAT_UNKNOWN, 8, false};
        case 28:  // R32UI (GL_R32UI; scalar unsigned integer texel buffer)
            return {DXGI_FORMAT_R32_UINT, DXGI_FORMAT_R32_UINT,
                    DXGI_FORMAT_UNKNOWN, 4, false};
        case 29:  // RGBA32I (GL_RGBA32I; signed 32-bit integer texel buffer)
            return {DXGI_FORMAT_R32G32B32A32_SINT, DXGI_FORMAT_R32G32B32A32_SINT,
                    DXGI_FORMAT_UNKNOWN, 16, false};
        case 30:  // RG32I (GL_RG32I; 2x32-bit signed integer texel buffer)
            return {DXGI_FORMAT_R32G32_SINT, DXGI_FORMAT_R32G32_SINT,
                    DXGI_FORMAT_UNKNOWN, 8, false};
        case 31:  // R32I (GL_R32I; scalar signed integer texel buffer)
            return {DXGI_FORMAT_R32_SINT, DXGI_FORMAT_R32_SINT,
                    DXGI_FORMAT_UNKNOWN, 4, false};
        default:
            return {};
    }
}

UINT mipDimension(UINT base, UINT mip) {
    const UINT value = base >> mip;
    return value == 0 ? 1 : value;
}

// Formats for which D3D11's hardware mip generator is defined at feature
// level 10 and above.  GenerateMips silently does nothing for any other
// format, so creation only sets MISC_GENERATE_MIPS for this set; everything
// else keeps the existing (validated) path and the caller falls back to CPU
// generation when asked.
bool supportsGenerateMips(DXGI_FORMAT format) {
    switch (format) {
        case DXGI_FORMAT_R8G8B8A8_UNORM:
        case DXGI_FORMAT_R8G8B8A8_UNORM_SRGB:
        case DXGI_FORMAT_B8G8R8A8_UNORM:
        case DXGI_FORMAT_B8G8R8A8_UNORM_SRGB:
        case DXGI_FORMAT_B8G8R8X8_UNORM:
        case DXGI_FORMAT_B8G8R8X8_UNORM_SRGB:
        case DXGI_FORMAT_R16G16B16A16_FLOAT:
        case DXGI_FORMAT_R16G16B16A16_UNORM:
        case DXGI_FORMAT_R16G16B16A16_SNORM:
        case DXGI_FORMAT_R16G16_FLOAT:
        case DXGI_FORMAT_R16G16_UNORM:
        case DXGI_FORMAT_R16G16_SNORM:
        case DXGI_FORMAT_R32_FLOAT:
        case DXGI_FORMAT_R32G32_FLOAT:
        case DXGI_FORMAT_R32G32B32A32_FLOAT:
        case DXGI_FORMAT_R10G10B10A2_UNORM:
        case DXGI_FORMAT_R11G11B10_FLOAT:
        case DXGI_FORMAT_R8G8B8A8_SNORM:
        case DXGI_FORMAT_R8G8_UNORM:
        case DXGI_FORMAT_R8G8_SNORM:
        case DXGI_FORMAT_R16_FLOAT:
        case DXGI_FORMAT_R16_UNORM:
        case DXGI_FORMAT_R16_SNORM:
        case DXGI_FORMAT_R8_UNORM:
        case DXGI_FORMAT_R8_SNORM:
        case DXGI_FORMAT_A8_UNORM:
            return true;
        default:
            return false;
    }
}

// Extended usage bits understood by this backend in addition to the
// GpuBuffer constants.  USAGE_CPU_SHADOW asks for a CPU copy without
// claiming a D3D11 binding class; the uniform path needs exactly that.
constexpr int kUsageVertex = 32;
constexpr int kUsageIndex = 64;
constexpr int kUsageUniform = 128;
constexpr int kUsageUniformTexel = 256;
constexpr int kUsageCpuShadow = 512;

// D3D11_BIND_CONSTANT_BUFFER is an exclusive binding class: it cannot be
// combined with the vertex/index bind flags.  GL buffer objects are
// target-agnostic though, and mods routinely allocate storage through
// GL_ARRAY_BUFFER and later attach the same object to a uniform block.  A
// mixed-use buffer must therefore stay a vertex/index/copy resource; its
// uniform data is served from the CPU shadow by passSetUniform().
bool isDedicatedConstantBuffer(int usage) {
    return (usage & kUsageUniform) != 0
        && (usage & (kUsageVertex | kUsageIndex | kUsageCpuShadow)) == 0;
}

bool needsShadow(int usage) {
    // USAGE_MAP_READ | USAGE_MAP_WRITE | USAGE_UNIFORM |
    // USAGE_UNIFORM_TEXEL_BUFFER | shadow hint.
    //
    // A writable map is served from this mirror: D3D11 has no CPU-writable
    // DEFAULT storage, and the only Map a DEFAULT resource supports is a
    // staging round-trip that waits for the GPU to finish every queued copy.
    // The shadow is pushed back with UpdateSubresource when the mapping ends.
    //
    // COPY_DST alone does not need a CPU copy: full-buffer writes go straight
    // to UpdateSubresource, and partial writes use a temporary staging copy.
    return (usage
            & (1 | 2 | kUsageUniform | kUsageUniformTexel | kUsageCpuShadow))
           != 0;
}

std::string compileError(const char* stage, HRESULT hr, ID3DBlob* messages) {
    std::string message = "D3DCompile(";
    message += stage;
    message += ") failed: ";
    message += hresultToString(hr);
    if (messages) {
        const char* text = static_cast<const char*>(messages->GetBufferPointer());
        const size_t size = messages->GetBufferSize();
        size_t length = 0;
        while (length < size && text[length] != '\0') {
            ++length;
        }
        if (length > 0) {
            message += " - ";
            message.append(text, length);
        }
    }
    return message;
}

bool compileShader(
    D3DCompiler& compiler,
    const std::string& source,
    const char* sourceName,
    const char* entryPoint,
    const char* target,
    UINT flags,
    ComPtr<ID3DBlob>& bytecode,
    std::string& error) {
    ComPtr<ID3DBlob> messages;
    const HRESULT hr = compiler.compile(
        source.data(),
        source.size(),
        sourceName,
        nullptr,
        nullptr,
        entryPoint,
        target,
        flags,
        0,
        bytecode.GetAddressOf(),
        messages.GetAddressOf());
    if (SUCCEEDED(hr)) {
        return true;
    }
    error = compileError(target, hr, messages.Get());
    return false;
}

// Persistent FXC bytecode cache.  Shader compilation is the largest
// synchronous stall on the render thread when a pack first loads; the compiled
// blob depends only on the HLSL source, entry point, profile and flags, so it
// is safe to reuse across runs and devices.  The key hashes the full source
// plus those inputs; a cache file is validated against its stored header before
// use and a failed validation simply falls back to compiling.
struct ShaderCacheHeader {
    uint32_t magic;
    uint32_t version;
    uint64_t sourceLength;
    uint64_t hashA;
    uint64_t hashB;
};

constexpr uint32_t kShaderCacheMagic = 0x31314844u;  // "DH11"
constexpr uint32_t kShaderCacheVersion = 1;

uint64_t shaderHash(const void* data, size_t length, uint64_t seed) {
    const unsigned char* bytes = static_cast<const unsigned char*>(data);
    uint64_t hash = seed;
    for (size_t i = 0; i < length; ++i) {
        hash ^= bytes[i];
        hash *= 1099511628211ull;
    }
    return hash;
}

uint64_t shaderHashString(uint64_t hash, const char* text) {
    if (!text) {
        return shaderHash(&hash, sizeof(hash), 14695981039346656037ull);
    }
    hash = shaderHash(text, std::strlen(text), hash);
    const unsigned char separator = 0x1F;
    return shaderHash(&separator, 1, hash);
}

std::string shaderCacheDirectory() {
    const char* toggle = std::getenv("DX11_SHADER_CACHE");
    if (toggle && std::strcmp(toggle, "0") == 0) {
        return std::string();
    }
    char base[MAX_PATH] = {};
    DWORD length = GetEnvironmentVariableA("LOCALAPPDATA", base, MAX_PATH);
    if (length == 0 || length >= MAX_PATH) {
        length = GetTempPathA(MAX_PATH, base);
        if (length == 0 || length >= MAX_PATH) {
            return std::string();
        }
    }
    std::string root(base);
    if (!root.empty() && root.back() != '\\' && root.back() != '/') {
        root += '\\';
    }
    const std::string app = root + "dx11mod";
    CreateDirectoryA(app.c_str(), nullptr);
    const std::string cache = app + "\\shadercache";
    CreateDirectoryA(cache.c_str(), nullptr);
    const DWORD attrs = GetFileAttributesA(cache.c_str());
    if (attrs == INVALID_FILE_ATTRIBUTES
        || (attrs & FILE_ATTRIBUTE_DIRECTORY) == 0) {
        return std::string();
    }
    return cache;
}

std::string hex64(uint64_t value) {
    static const char digits[] = "0123456789abcdef";
    std::string text(16, '0');
    for (int i = 15; i >= 0; --i) {
        text[i] = digits[value & 0xF];
        value >>= 4;
    }
    return text;
}

bool buildShaderCacheKey(
    const std::string& source,
    const char* entryPoint,
    const char* target,
    UINT flags,
    D3D_FEATURE_LEVEL featureLevel,
    ShaderCacheHeader& header,
    std::string& path) {
    const std::string cacheDir = shaderCacheDirectory();
    if (cacheDir.empty()) {
        return false;
    }
    header.magic = kShaderCacheMagic;
    header.version = kShaderCacheVersion;
    header.sourceLength = static_cast<uint64_t>(source.size());
    uint64_t hashA = shaderHash(source.data(), source.size(), 14695981039346656037ull);
    uint64_t hashB = shaderHash(source.data(), source.size(), 1099511628211ull);
    hashA = shaderHashString(hashA, entryPoint);
    hashA = shaderHashString(hashA, target);
    hashA = shaderHash(&flags, sizeof(flags), hashA);
    hashA = shaderHash(&featureLevel, sizeof(featureLevel), hashA);
    hashB = shaderHashString(hashB, target);
    hashB = shaderHashString(hashB, entryPoint);
    hashB = shaderHash(&featureLevel, sizeof(featureLevel), hashB);
    hashB = shaderHash(&flags, sizeof(flags), hashB);
    header.hashA = hashA;
    header.hashB = hashB;
    path = cacheDir + "\\" + hex64(hashA) + hex64(hashB) + ".dxbc";
    return true;
}

bool loadShaderCache(
    D3DCompiler& compiler,
    const std::string& path,
    const ShaderCacheHeader& expected,
    ComPtr<ID3DBlob>& bytecode) {
    if (!compiler.module) {
        return false;
    }
    HANDLE file = CreateFileA(
        path.c_str(), GENERIC_READ,
        FILE_SHARE_READ | FILE_SHARE_WRITE | FILE_SHARE_DELETE,
        nullptr, OPEN_EXISTING, FILE_ATTRIBUTE_NORMAL, nullptr);
    if (file == INVALID_HANDLE_VALUE) {
        return false;
    }
    ShaderCacheHeader header{};
    DWORD read = 0;
    bool ok = ReadFile(file, &header, sizeof(header), &read, nullptr)
        && read == sizeof(header)
        && header.magic == expected.magic
        && header.version == expected.version
        && header.sourceLength == expected.sourceLength
        && header.hashA == expected.hashA
        && header.hashB == expected.hashB;
    bool loaded = false;
    LARGE_INTEGER size{};
    if (ok && GetFileSizeEx(file, &size) && size.QuadPart > sizeof(header)
        && size.QuadPart < 64 * 1024 * 1024) {
        const size_t blobSize =
            static_cast<size_t>(size.QuadPart - sizeof(header));
        using D3DCreateBlobFn = HRESULT(WINAPI*)(SIZE_T, ID3DBlob**);
        const auto createBlob = reinterpret_cast<D3DCreateBlobFn>(
            GetProcAddress(compiler.module, "D3DCreateBlob"));
        ComPtr<ID3DBlob> blob;
        if (createBlob && SUCCEEDED(createBlob(blobSize, blob.GetAddressOf()))) {
            DWORD blobRead = 0;
            if (ReadFile(file, blob->GetBufferPointer(),
                         static_cast<DWORD>(blobSize), &blobRead, nullptr)
                && blobRead == static_cast<DWORD>(blobSize)) {
                bytecode = std::move(blob);
                loaded = true;
            }
        }
    }
    CloseHandle(file);
    return loaded;
}

void storeShaderCache(
    const std::string& path,
    const ShaderCacheHeader& header,
    ID3DBlob* bytecode) {
    if (!bytecode || bytecode->GetBufferSize() == 0) {
        return;
    }
    const std::string tempPath = path + "." + std::to_string(GetCurrentProcessId())
        + "." + std::to_string(GetTickCount()) + ".tmp";
    HANDLE file = CreateFileA(
        tempPath.c_str(), GENERIC_WRITE, 0, nullptr, CREATE_ALWAYS,
        FILE_ATTRIBUTE_NORMAL, nullptr);
    if (file == INVALID_HANDLE_VALUE) {
        return;
    }
    DWORD written = 0;
    bool ok = WriteFile(file, &header, sizeof(header), &written, nullptr)
        && written == sizeof(header);
    if (ok) {
        const DWORD blobSize = static_cast<DWORD>(bytecode->GetBufferSize());
        ok = WriteFile(file, bytecode->GetBufferPointer(), blobSize,
                       &written, nullptr)
            && written == blobSize;
    }
    CloseHandle(file);
    // MOVEFILE_WRITE_THROUGH makes the rename wait for the file write to hit
    // the disk.  The cache is a best-effort accelerator that is validated on
    // read, so a plain atomic replace is sufficient and avoids a synchronous
    // stall on the render thread.
    if (!ok || !MoveFileExA(
            tempPath.c_str(), path.c_str(), MOVEFILE_REPLACE_EXISTING)) {
        DeleteFileA(tempPath.c_str());
    }
}

bool compileStage(
    D3DCompiler& compiler,
    const std::string& source,
    const std::string& name,
    const char* entryPoint,
    bool vertex,
    D3D_FEATURE_LEVEL featureLevel,
    UINT flags,
    ComPtr<ID3DBlob>& bytecode,
    std::string& error) {
    const std::string sourceName = name.empty() ? "pipeline" : name;
    // Shader model 5 is the native profile of feature level 11 hardware, and
    // WARP is always at least 11_1 here.  SM5 exposes structured control flow
    // and the full register file, so fxc can keep a shader's loops dynamic
    // instead of unrolling or spilling them the way the SM4 profiles force on
    // the large shader-pack stages.  The HLSL SPIRV-Cross emits is plain SM4
    // syntax, which is forward-compatible, so the same source compiles under
    // every profile.  DX11_SHADER_MODEL=4 keeps the old SM4 path for an A/B
    // test on a driver that prefers it.
    const char* setting = std::getenv("DX11_SHADER_MODEL");
    const bool forceSm4 = setting != nullptr && std::strcmp(setting, "4") == 0;
    const bool preferSm5 =
        !forceSm4 && featureLevel >= D3D_FEATURE_LEVEL_11_0;
    const char* const targets[3] = {
        preferSm5 ? (vertex ? "vs_5_0" : "ps_5_0")
                  : (vertex ? "vs_4_0" : "ps_4_0"),
        vertex ? "vs_4_0" : "ps_4_0",
        vertex ? "vs_4_1" : "ps_4_1",
    };
    const int targetCount =
        (featureLevel >= D3D_FEATURE_LEVEL_10_1) ? 3 : (preferSm5 ? 2 : 1);
    std::string firstError;
    for (int i = 0; i < targetCount; ++i) {
        if (i > 0 && std::strcmp(targets[i], targets[i - 1]) == 0) {
            continue;
        }
        ShaderCacheHeader cacheHeader{};
        std::string cachePath;
        const bool useCache = buildShaderCacheKey(
            source, entryPoint, targets[i], flags, featureLevel,
            cacheHeader, cachePath);
        if (useCache
            && loadShaderCache(compiler, cachePath, cacheHeader, bytecode)) {
            return true;
        }
        std::string attemptError;
        if (compileShader(compiler, source, sourceName.c_str(), entryPoint,
                          targets[i], flags, bytecode, attemptError)) {
            if (useCache) {
                storeShaderCache(cachePath, cacheHeader, bytecode.Get());
            }
            return true;
        }
        if (i == 0) {
            firstError = attemptError;
        } else {
            firstError += "\n";
            firstError += attemptError;
        }
    }
    error = firstError;
    return false;
}

// Slot caches for the pixel/vertex resource and sampler bindings.  The D3D11
// context keeps a reference to every bound interface, so a cached pointer
// compares directly against the next requested object without owning it.
// Skip the driver call when the exact same object is already in the slot:
// texel-buffer updates replace a buffer's contents while its SRV stays the
// same, and re-issuing both stage binds for every revision is pure overhead.
inline void setPixelShaderResourceCached(
    Device* device, UINT slot, ID3D11ShaderResourceView* srv) {
    if (!device->context || slot >= D3D11_COMMONSHADER_INPUT_RESOURCE_SLOT_COUNT
        || device->boundSrvPs[slot] == srv) {
        return;
    }
    device->context->PSSetShaderResources(slot, 1, &srv);
    device->boundSrvPs[slot] = srv;
}

inline void setVertexShaderResourceCached(
    Device* device, UINT slot, ID3D11ShaderResourceView* srv) {
    if (!device->context || slot >= D3D11_COMMONSHADER_INPUT_RESOURCE_SLOT_COUNT
        || device->boundSrvVs[slot] == srv) {
        return;
    }
    device->context->VSSetShaderResources(slot, 1, &srv);
    device->boundSrvVs[slot] = srv;
}

inline void setPixelSamplerCached(
    Device* device, UINT slot, ID3D11SamplerState* sampler) {
    if (!device->context || slot >= D3D11_COMMONSHADER_SAMPLER_SLOT_COUNT
        || device->boundSamplerPs[slot] == sampler) {
        return;
    }
    device->context->PSSetSamplers(slot, 1, &sampler);
    device->boundSamplerPs[slot] = sampler;
}

inline void setVertexSamplerCached(
    Device* device, UINT slot, ID3D11SamplerState* sampler) {
    if (!device->context || slot >= D3D11_COMMONSHADER_SAMPLER_SLOT_COUNT
        || device->boundSamplerVs[slot] == sampler) {
        return;
    }
    device->context->VSSetSamplers(slot, 1, &sampler);
    device->boundSamplerVs[slot] = sampler;
}

// Detaches every pixel/vertex shader resource and sampler.  D3D11 forbids a
// resource from being bound as an SRV and a render target at the same time.
// Only slots actually bound since the last unbind are cleared (tracked by the
// device's high-water marks); a full 128-SRV/16-sampler sweep on both stages
// ran on every render pass create AND destroy.
void unbindPixelAndVertexResources(Device* device) {
    ID3D11ShaderResourceView* nullSrvs[D3D11_COMMONSHADER_INPUT_RESOURCE_SLOT_COUNT] = {};
    ID3D11SamplerState* nullSamplers[D3D11_COMMONSHADER_SAMPLER_SLOT_COUNT] = {};
    const UINT srvCount = std::min<UINT>(
        device->maxBoundSrvSlot, D3D11_COMMONSHADER_INPUT_RESOURCE_SLOT_COUNT);
    const UINT samplerCount = std::min<UINT>(
        device->maxBoundSamplerSlot, D3D11_COMMONSHADER_SAMPLER_SLOT_COUNT);
    device->maxBoundSrvSlot = 0;
    device->maxBoundSamplerSlot = 0;
    if (srvCount == 0 && samplerCount == 0) {
        return;
    }
    if (srvCount > 0) {
        device->context->PSSetShaderResources(0, srvCount, nullSrvs);
        device->context->VSSetShaderResources(0, srvCount, nullSrvs);
        for (UINT i = 0; i < srvCount; ++i) {
            device->boundSrvPs[i] = nullptr;
            device->boundSrvVs[i] = nullptr;
        }
    }
    if (samplerCount > 0) {
        device->context->PSSetSamplers(0, samplerCount, nullSamplers);
        device->context->VSSetSamplers(0, samplerCount, nullSamplers);
        for (UINT i = 0; i < samplerCount; ++i) {
            device->boundSamplerPs[i] = nullptr;
            device->boundSamplerVs[i] = nullptr;
        }
    }
}

void setDefaultViewport(Device* device, UINT width, UINT height) {
    D3D11_VIEWPORT viewport{};
    viewport.TopLeftX = 0.0f;
    viewport.TopLeftY = 0.0f;
    viewport.Width = static_cast<FLOAT>(width);
    viewport.Height = static_cast<FLOAT>(height);
    viewport.MinDepth = 0.0f;
    viewport.MaxDepth = 1.0f;
    device->context->RSSetViewports(1, &viewport);
}

void setFullScissor(Device* device, UINT width, UINT height) {
    D3D11_RECT rect{};
    rect.left = 0;
    rect.top = 0;
    rect.right = static_cast<LONG>(width);
    rect.bottom = static_cast<LONG>(height);
    device->context->RSSetScissorRects(1, &rect);
}

void releaseBackBuffer(Device* device) {
    device->context->OMSetRenderTargets(0, nullptr, nullptr);
    device->backBufferRtv.Reset();
    device->backBuffer.Reset();
}

bool createBackBufferViews(Device* device, std::string& error) {
    device->backBufferRtv.Reset();
    device->backBuffer.Reset();
    HRESULT hr = device->swapChain->GetBuffer(0, IID_PPV_ARGS(device->backBuffer.GetAddressOf()));
    if (FAILED(hr)) {
        error = "GetBuffer failed: " + hresultToString(hr);
        return false;
    }
    hr = device->device->CreateRenderTargetView(
        device->backBuffer.Get(), nullptr, device->backBufferRtv.GetAddressOf());
    if (FAILED(hr)) {
        error = "CreateRenderTargetView failed: " + hresultToString(hr);
        return false;
    }
    return true;
}

bool createSwapChain(Device* device, UINT width, UINT height, std::string& error) {
    // Flip presentation lets the desktop compositor consume the back buffer
    // directly.  The legacy DISCARD model makes the driver copy the whole
    // frame into a DWM-owned surface on every Present, which is pure overhead
    // on WARP and a wasted bandwidth cost on real hardware.  Use flip-discard
    // when the DXGI factory exposes it and fall back to the legacy descriptor
    // for older runtimes.
    device->tearingSupported = false;
    device->tearingEnabled = false;
    ComPtr<IDXGIFactory5> factory5;
    if (SUCCEEDED(device->factory.As(&factory5))) {
        BOOL allowTearing = FALSE;
        if (SUCCEEDED(factory5->CheckFeatureSupport(
                DXGI_FEATURE_PRESENT_ALLOW_TEARING, &allowTearing,
                sizeof(allowTearing)))) {
            device->tearingSupported = allowTearing != FALSE;
        }
    }

    ComPtr<IDXGIFactory2> factory2;
    if (SUCCEEDED(device->factory.As(&factory2))) {
        DXGI_SWAP_CHAIN_DESC1 flip{};
        flip.Width = width;
        flip.Height = height;
        flip.Format = DXGI_FORMAT_R8G8B8A8_UNORM;
        flip.Stereo = FALSE;
        flip.SampleDesc.Count = 1;
        flip.BufferUsage = DXGI_USAGE_RENDER_TARGET_OUTPUT;
        // Three buffers paired with the device's maximum frame latency of two
        // let the render thread queue the next frame while WARP is still
        // executing the previous one. Present can then return after queueing
        // instead of blocking on the earlier frame's GPU work.
        flip.BufferCount = 3;
        flip.Scaling = DXGI_SCALING_STRETCH;
        flip.SwapEffect = DXGI_SWAP_EFFECT_FLIP_DISCARD;
        flip.AlphaMode = DXGI_ALPHA_MODE_IGNORE;
        // A tearing swapchain lets Present(0, ALLOW_TEARING) bypass the
        // desktop compositor when the application disables vsync. The flag is
        // only a capability marker; while vsync is on, presentation stays
        // synchronized and tearing never happens.
        flip.Flags = device->tearingSupported
            ? DXGI_SWAP_CHAIN_FLAG_ALLOW_TEARING
            : 0;
        ComPtr<IDXGISwapChain1> flipChain;
        HRESULT flipHr = factory2->CreateSwapChainForHwnd(
            device->device.Get(), device->hwnd, &flip, nullptr, nullptr,
            flipChain.GetAddressOf());
        if (FAILED(flipHr) && flip.Flags != 0) {
            // Some runtimes report feature support but reject the flag for a
            // windowed HWND swapchain.  Flip presentation matters far more
            // than tearing, so retry without it.
            flip.Flags = 0;
            device->tearingSupported = false;
            flipHr = factory2->CreateSwapChainForHwnd(
                device->device.Get(), device->hwnd, &flip, nullptr, nullptr,
                flipChain.GetAddressOf());
        }
        if (SUCCEEDED(flipHr) && SUCCEEDED(flipChain.As(&device->swapChain))) {
            // Minecraft toggles fullscreen by changing the window style; do
            // not let DXGI swallow Alt+Enter.
            device->factory->MakeWindowAssociation(
                device->hwnd, DXGI_MWA_NO_ALT_ENTER);
            device->swapWidth = width;
            device->swapHeight = height;
            device->tearingEnabled = flip.Flags != 0;
            if (device->tearingEnabled) {
                std::fprintf(
                    stderr,
                    "[dx11] swapchain supports tearing (vsync-off fast path)\n");
            }
            return createBackBufferViews(device, error);
        }
        device->swapChain.Reset();
    }

    DXGI_SWAP_CHAIN_DESC desc{};
    desc.BufferCount = 2;
    desc.BufferDesc.Width = width;
    desc.BufferDesc.Height = height;
    desc.BufferDesc.Format = DXGI_FORMAT_R8G8B8A8_UNORM;
    desc.BufferDesc.RefreshRate.Numerator = 0;
    desc.BufferDesc.RefreshRate.Denominator = 0;
    desc.BufferUsage = DXGI_USAGE_RENDER_TARGET_OUTPUT;
    desc.OutputWindow = device->hwnd;
    desc.SampleDesc.Count = 1;
    desc.Windowed = TRUE;
    desc.SwapEffect = DXGI_SWAP_EFFECT_DISCARD;

    HRESULT hr = device->factory->CreateSwapChain(
        device->device.Get(), &desc, device->swapChain.GetAddressOf());
    if (FAILED(hr)) {
        error = "CreateSwapChain failed: " + hresultToString(hr);
        return false;
    }

    // Minecraft toggles fullscreen by changing the window style; do not let
    // DXGI swallow Alt+Enter.
    device->factory->MakeWindowAssociation(device->hwnd, DXGI_MWA_NO_ALT_ENTER);

    device->swapWidth = width;
    device->swapHeight = height;
    return createBackBufferViews(device, error);
}

bool resizeSwapChain(Device* device, UINT width, UINT height, std::string& error) {
    releaseBackBuffer(device);
    device->context->Flush();

    // A swapchain created with ALLOW_TEARING must keep the flag across
    // ResizeBuffers.  BufferCount 0 keeps the existing buffer count.
    HRESULT hr = device->swapChain->ResizeBuffers(
        0, width, height, DXGI_FORMAT_UNKNOWN,
        device->tearingEnabled ? DXGI_SWAP_CHAIN_FLAG_ALLOW_TEARING : 0);
    if (FAILED(hr)) {
        // Some drivers refuse ResizeBuffers while a reference is still alive.
        // Recreating the swapchain is a safe fallback.
        device->swapChain.Reset();
        device->swapWidth = 0;
        device->swapHeight = 0;
        return createSwapChain(device, width, height, error);
    }

    device->swapWidth = width;
    device->swapHeight = height;
    return createBackBufferViews(device, error);
}

bool ensureSwapChain(Device* device, UINT width, UINT height, std::string& error) {
    if (width == 0 || height == 0) {
        return true;
    }
    if (!device->swapChain) {
        return createSwapChain(device, width, height, error);
    }
    if (width != device->swapWidth || height != device->swapHeight) {
        return resizeSwapChain(device, width, height, error);
    }
    return true;
}

const char* const kBlitVertexShader =
    "struct VSOutput { float4 position : SV_Position; float2 uv : TEXCOORD0; };\n"
    "VSOutput main(uint id : SV_VertexID) {\n"
    "    float2 uv = float2((id << 1) & 2, id & 2);\n"
    "    VSOutput output;\n"
    "    output.position = float4(uv * float2(2.0, -2.0) + float2(-1.0, 1.0), 0.0, 1.0);\n"
    "    output.uv = float2(uv.x, 1.0 - uv.y);\n"
    "    return output;\n"
    "}\n";

const char* const kBlitPixelShader =
    "Texture2D source : register(t0);\n"
    "SamplerState sourceSampler : register(s0);\n"
    "float4 main(float4 position : SV_Position, float2 uv : TEXCOORD0) : SV_Target {\n"
    "    float4 color = source.Sample(sourceSampler, uv);\n"
    "    return float4(color.rgb, 1.0);\n"
    "}\n";

// Rect-aware clear fallback for feature level 10.x.  The pixel shader writes
// both the clear colour and SV_Depth, so one draw resets colour and depth in
// the scissor rectangle (used by the GUI item atlas).
const char* const kClearVertexShader =
    "struct VSOutput { float4 position : SV_Position; };\n"
    "VSOutput main(uint id : SV_VertexID) {\n"
    "    float2 uv = float2((id << 1) & 2, id & 2);\n"
    "    VSOutput output;\n"
    "    output.position = float4(uv * float2(2.0, -2.0) + float2(-1.0, 1.0), 0.0, 1.0);\n"
    "    return output;\n"
    "}\n";

const char* const kClearPixelShader =
    "cbuffer ClearConstants : register(b0) {\n"
    "    float4 clearColor;\n"
    "    float clearDepthValue;\n"
    "    float3 clearPadding;\n"
    "};\n"
    "struct PSOutput { float4 color : SV_Target; float depth : SV_Depth; };\n"
    "PSOutput main(float4 position : SV_Position) {\n"
    "    PSOutput output;\n"
    "    output.color = clearColor;\n"
    "    output.depth = clearDepthValue;\n"
    "    return output;\n"
    "}\n";

bool createBlitResources(Device* device, std::string& error) {
    ComPtr<ID3DBlob> vsBlob;
    ComPtr<ID3DBlob> psBlob;
    if (!compileShader(device->compiler, kBlitVertexShader, "dx11_present.vs",
                       "main", "vs_4_0", D3DCOMPILE_OPTIMIZATION_LEVEL3, vsBlob, error)) {
        return false;
    }
    if (!compileShader(device->compiler, kBlitPixelShader, "dx11_present.ps",
                       "main", "ps_4_0", D3DCOMPILE_OPTIMIZATION_LEVEL3, psBlob, error)) {
        return false;
    }

    HRESULT hr = device->device->CreateVertexShader(
        vsBlob->GetBufferPointer(), vsBlob->GetBufferSize(), nullptr,
        device->blitVs.GetAddressOf());
    if (FAILED(hr)) {
        error = "CreateVertexShader(blit) failed: " + hresultToString(hr);
        return false;
    }
    hr = device->device->CreatePixelShader(
        psBlob->GetBufferPointer(), psBlob->GetBufferSize(), nullptr,
        device->blitPs.GetAddressOf());
    if (FAILED(hr)) {
        error = "CreatePixelShader(blit) failed: " + hresultToString(hr);
        return false;
    }

    D3D11_SAMPLER_DESC sampler{};
    sampler.Filter = D3D11_FILTER_MIN_MAG_MIP_POINT;
    sampler.AddressU = D3D11_TEXTURE_ADDRESS_CLAMP;
    sampler.AddressV = D3D11_TEXTURE_ADDRESS_CLAMP;
    sampler.AddressW = D3D11_TEXTURE_ADDRESS_CLAMP;
    sampler.ComparisonFunc = D3D11_COMPARISON_ALWAYS;
    sampler.MinLOD = 0.0f;
    sampler.MaxLOD = D3D11_FLOAT32_MAX;
    hr = device->device->CreateSamplerState(&sampler, device->blitSampler.GetAddressOf());
    if (FAILED(hr)) {
        error = "CreateSamplerState(blit) failed: " + hresultToString(hr);
        return false;
    }

    D3D11_BLEND_DESC blend{};
    blend.RenderTarget[0].BlendEnable = FALSE;
    blend.RenderTarget[0].RenderTargetWriteMask = D3D11_COLOR_WRITE_ENABLE_ALL;
    hr = device->device->CreateBlendState(&blend, device->blitBlend.GetAddressOf());
    if (FAILED(hr)) {
        error = "CreateBlendState(blit) failed: " + hresultToString(hr);
        return false;
    }

    D3D11_DEPTH_STENCIL_DESC depth{};
    depth.DepthEnable = FALSE;
    depth.DepthWriteMask = D3D11_DEPTH_WRITE_MASK_ZERO;
    depth.DepthFunc = D3D11_COMPARISON_ALWAYS;
    depth.StencilEnable = FALSE;
    hr = device->device->CreateDepthStencilState(&depth, device->blitDepth.GetAddressOf());
    if (FAILED(hr)) {
        error = "CreateDepthStencilState(blit) failed: " + hresultToString(hr);
        return false;
    }

    D3D11_RASTERIZER_DESC raster{};
    raster.FillMode = D3D11_FILL_SOLID;
    raster.CullMode = D3D11_CULL_NONE;
    raster.FrontCounterClockwise = FALSE;
    raster.DepthClipEnable = TRUE;
    raster.ScissorEnable = FALSE;
    hr = device->device->CreateRasterizerState(&raster, device->blitRaster.GetAddressOf());
    if (FAILED(hr)) {
        error = "CreateRasterizerState(blit) failed: " + hresultToString(hr);
        return false;
    }

    // --- Rect-clear fallback resources -----------------------------------
    vsBlob.Reset();
    psBlob.Reset();
    if (!compileShader(device->compiler, kClearVertexShader, "dx11_clear.vs",
                       "main", "vs_4_0", D3DCOMPILE_OPTIMIZATION_LEVEL3, vsBlob, error)) {
        return false;
    }
    if (!compileShader(device->compiler, kClearPixelShader, "dx11_clear.ps",
                       "main", "ps_4_0", D3DCOMPILE_OPTIMIZATION_LEVEL3, psBlob, error)) {
        return false;
    }
    hr = device->device->CreateVertexShader(
        vsBlob->GetBufferPointer(), vsBlob->GetBufferSize(), nullptr,
        device->clearVs.GetAddressOf());
    if (FAILED(hr)) {
        error = "CreateVertexShader(clear) failed: " + hresultToString(hr);
        return false;
    }
    hr = device->device->CreatePixelShader(
        psBlob->GetBufferPointer(), psBlob->GetBufferSize(), nullptr,
        device->clearPs.GetAddressOf());
    if (FAILED(hr)) {
        error = "CreatePixelShader(clear) failed: " + hresultToString(hr);
        return false;
    }

    D3D11_BUFFER_DESC clearBuffer{};
    clearBuffer.ByteWidth = 32;  // float4 color + float depth + 3 floats padding
    clearBuffer.Usage = D3D11_USAGE_DYNAMIC;
    clearBuffer.BindFlags = D3D11_BIND_CONSTANT_BUFFER;
    clearBuffer.CPUAccessFlags = D3D11_CPU_ACCESS_WRITE;
    hr = device->device->CreateBuffer(
        &clearBuffer, nullptr, device->clearConstants.GetAddressOf());
    if (FAILED(hr)) {
        error = "CreateBuffer(clear constants) failed: " + hresultToString(hr);
        return false;
    }

    hr = device->device->CreateBlendState(&blend, device->clearBlend.GetAddressOf());
    if (FAILED(hr)) {
        error = "CreateBlendState(clear) failed: " + hresultToString(hr);
        return false;
    }

    D3D11_DEPTH_STENCIL_DESC clearDepth{};
    clearDepth.DepthEnable = TRUE;
    clearDepth.DepthWriteMask = D3D11_DEPTH_WRITE_MASK_ALL;
    clearDepth.DepthFunc = D3D11_COMPARISON_ALWAYS;
    clearDepth.StencilEnable = FALSE;
    hr = device->device->CreateDepthStencilState(
        &clearDepth, device->clearDepth.GetAddressOf());
    if (FAILED(hr)) {
        error = "CreateDepthStencilState(clear) failed: " + hresultToString(hr);
        return false;
    }

    D3D11_RASTERIZER_DESC clearRaster{};
    clearRaster.FillMode = D3D11_FILL_SOLID;
    clearRaster.CullMode = D3D11_CULL_NONE;
    clearRaster.FrontCounterClockwise = FALSE;
    clearRaster.DepthClipEnable = TRUE;
    clearRaster.ScissorEnable = TRUE;
    hr = device->device->CreateRasterizerState(
        &clearRaster, device->clearRaster.GetAddressOf());
    if (FAILED(hr)) {
        error = "CreateRasterizerState(clear) failed: " + hresultToString(hr);
        return false;
    }
    return true;
}

std::string vendorName(UINT vendorId) {
    switch (vendorId) {
        case 0x8086: return "Intel";
        case 0x10DE: return "NVIDIA";
        case 0x1002: return "AMD";
        case 0x1414: return "Microsoft";
        default: return "Unknown";
    }
}

}  // namespace

// ---------------------------------------------------------------------------
// Device / swapchain
// ---------------------------------------------------------------------------
namespace {
// Defined with the other Windows scheduling helpers below; the declarations
// are repeated here because createDevice/destroyDevice run before them in this
// translation unit.
void optOutOfPowerThrottling();
void releaseMmcss(Device* device);
}  // namespace

Device* createDevice(HWND hwnd, std::string& error) {
    ComPtr<IDXGIFactory1> factory;
    HRESULT hr = CreateDXGIFactory1(IID_PPV_ARGS(factory.GetAddressOf()));
    if (FAILED(hr)) {
        error = "CreateDXGIFactory1 failed: " + hresultToString(hr);
        return nullptr;
    }

    ComPtr<IDXGIAdapter1> adapter;
    ComPtr<IDXGIAdapter1> softwareAdapter;
    for (UINT index = 0;; ++index) {
        ComPtr<IDXGIAdapter1> candidate;
        hr = factory->EnumAdapters1(index, candidate.GetAddressOf());
        if (hr == DXGI_ERROR_NOT_FOUND) {
            break;
        }
        if (FAILED(hr)) {
            error = "EnumAdapters1 failed: " + hresultToString(hr);
            return nullptr;
        }
        DXGI_ADAPTER_DESC1 desc{};
        if (FAILED(candidate->GetDesc1(&desc))) {
            continue;
        }
        if (desc.Flags & DXGI_ADAPTER_FLAG_SOFTWARE) {
            // Keep the first render-only adapter as a fallback. GPU-less CI
            // machines and some VMs only expose WARP this way.
            if (!softwareAdapter) {
                softwareAdapter = candidate;
            }
            continue;
        }
        adapter = candidate;
        break;
    }
    if (!adapter) {
        adapter = softwareAdapter;
    }
    if (!adapter) {
        error = "no DXGI adapter found (hardware or WARP)";
        return nullptr;
    }

    const bool onSoftwareAdapter =
        softwareAdapter && adapter.Get() == softwareAdapter.Get();

    const std::vector<D3D_FEATURE_LEVEL> levels = availableFeatureLevels();
    const UINT levelCount = static_cast<UINT>(levels.size());
    UINT flags = D3D11_CREATE_DEVICE_BGRA_SUPPORT;
    // Opt-in A/B flags for the immediate-context threading model.  Both are
    // off by default: SINGLETHREADED is undefined unless one thread truly owns
    // every device call, and PREVENT_INTERNAL_THREADING_OPTIMIZATIONS is
    // speculative and can help or hurt depending on the runtime.
    const char* singleThreadedEnv = std::getenv("DX11_SINGLETHREADED");
    if (singleThreadedEnv && singleThreadedEnv[0] == '1') {
        flags |= D3D11_CREATE_DEVICE_SINGLETHREADED;
    }
    const char* preventThreadingEnv =
        std::getenv("DX11_PREVENT_THREADING_OPT");
    if (preventThreadingEnv && preventThreadingEnv[0] == '1') {
        flags |= D3D11_CREATE_DEVICE_PREVENT_INTERNAL_THREADING_OPTIMIZATIONS;
    }

    ComPtr<ID3D11Device> d3dDevice;
    ComPtr<ID3D11DeviceContext> context;
    D3D_FEATURE_LEVEL featureLevel = D3D_FEATURE_LEVEL_9_1;
    hr = D3D11CreateDevice(
        adapter.Get(), D3D_DRIVER_TYPE_UNKNOWN, nullptr, flags,
        levels.data(), levelCount, D3D11_SDK_VERSION,
        d3dDevice.GetAddressOf(), &featureLevel, context.GetAddressOf());
    if (hr == E_INVALIDARG && levels.front() == D3D_FEATURE_LEVEL_11_1) {
        // D3D11.1 runtime is not installed; retry without the 11_1 request.
        hr = D3D11CreateDevice(
            adapter.Get(), D3D_DRIVER_TYPE_UNKNOWN, nullptr, flags,
            levels.data() + 1, levelCount - 1, D3D11_SDK_VERSION,
            d3dDevice.GetAddressOf(), &featureLevel, context.GetAddressOf());
    }
    if (FAILED(hr) && !onSoftwareAdapter && softwareAdapter) {
        // A hardware adapter can be enumerated but still fail device creation
        // (broken driver, remote session, ...). Retry with WARP before giving up.
        adapter = softwareAdapter;
        d3dDevice.Reset();
        context.Reset();
        featureLevel = D3D_FEATURE_LEVEL_9_1;
        hr = D3D11CreateDevice(
            adapter.Get(), D3D_DRIVER_TYPE_UNKNOWN, nullptr, flags,
            levels.data(), levelCount, D3D11_SDK_VERSION,
            d3dDevice.GetAddressOf(), &featureLevel, context.GetAddressOf());
        if (hr == E_INVALIDARG && levels.front() == D3D_FEATURE_LEVEL_11_1) {
            hr = D3D11CreateDevice(
                adapter.Get(), D3D_DRIVER_TYPE_UNKNOWN, nullptr, flags,
                levels.data() + 1, levelCount - 1, D3D11_SDK_VERSION,
                d3dDevice.GetAddressOf(), &featureLevel, context.GetAddressOf());
        }
    }
    if (FAILED(hr)) {
        error = "D3D11CreateDevice failed: " + hresultToString(hr);
        return nullptr;
    }
    if (featureLevel < D3D_FEATURE_LEVEL_10_0) {
        error = std::string("D3D11 feature level 10_0 or newer required, got ") +
                featureLevelName(featureLevel);
        return nullptr;
    }
    // The frame rate must not depend on whether the window is focused or the
    // process was recently backgrounded.
    optOutOfPowerThrottling();

    DXGI_ADAPTER_DESC1 adapterDesc{};
    if (FAILED(adapter->GetDesc1(&adapterDesc))) {
        error = "GetDesc1 failed";
        return nullptr;
    }

    Device* device = new Device();
    device->device = d3dDevice;
    device->context = context;
    context.As(&device->context1);
    // Allow one extra frame to be queued ahead of the GPU. The default
    // latency of one makes Present wait for the single outstanding frame;
    // the flip swapchain above carries three buffers to support this depth.
    ComPtr<IDXGIDevice1> dxgiDevice1;
    if (SUCCEEDED(d3dDevice.As(&dxgiDevice1))) {
        dxgiDevice1->SetMaximumFrameLatency(2);
    }
    device->factory = factory;
    device->adapter = adapter;
    device->hwnd = hwnd;
    device->hwndIsWindow = IsWindow(hwnd) != FALSE;
    device->featureLevel = featureLevel;
    const char* uniformTimingEnv = std::getenv("DX11_UNIFORM_TIMING");
    device->uniformTimingEnabled =
        uniformTimingEnv && uniformTimingEnv[0] == '1';
    // Opt-in only: a real GPU can hide a DISCARD rename behind the queue,
    // while WARP serializes it against every in-flight draw.  DEFAULT storage
    // plus UpdateSubresource is the safe default on both.
    const char* dynamicStreaming = std::getenv("DX11_DYNAMIC_STREAMING");
    device->dynamicStreamingEnabled =
        dynamicStreaming && dynamicStreaming[0] == '1';
    if (device->context1) {
        // ClearView is an optional driver capability (and on feature levels
        // below 11_0 its rectangle handling is not something we want to rely
        // on).  Full clears use the always-available Clear*View methods;
        // rect clears only use ClearView when the driver reports support.
        D3D11_FEATURE_DATA_D3D11_OPTIONS options{};
        if (SUCCEEDED(device->device->CheckFeatureSupport(
                D3D11_FEATURE_D3D11_OPTIONS, &options, sizeof(options)))) {
            device->clearViewSupported = options.ClearView != FALSE;
        }
    }
    device->adapterName = narrow(adapterDesc.Description);
    device->vendorId = adapterDesc.VendorId;
    device->deviceId = adapterDesc.DeviceId;
    device->vendorName = vendorName(adapterDesc.VendorId);
    device->maxTextureSize =
        featureLevel >= D3D_FEATURE_LEVEL_11_0 ? 16384u : 8192u;
    device->versionText = featureLevelName(featureLevel);

    if (!device->compiler.load(error)) {
        destroyDevice(device);
        return nullptr;
    }
    if (!createBlitResources(device, error)) {
        destroyDevice(device);
        return nullptr;
    }
    return device;
}

namespace {
// Defined with the pass-timing instrumentation below; declared here so device
// teardown can flush an unfinished measurement window.
void reportPassTiming(Device* device);
}

void destroyDevice(Device* device) {
    if (!device) {
        return;
    }
    device->closing = true;
    // Emit whatever per-pass data was gathered if the session ended before the
    // 120-frame window completed.
    if (!device->passTimingTotals.empty()) {
        reportPassTiming(device);
    }
    releaseMmcss(device);
    // Release pooled buffers before the device goes away: pooled Buffer
    // objects hold the last references to their ID3D11Buffer and DYNAMIC
    // upload rings (see the buffer-pool comment above createBuffer).
    while (!device->bufferPoolOrder.empty()) {
        bufferPoolDestroyOldest(device);
    }
    device->bufferPool.clear();
    device->bufferPoolBytes = 0;
    if (device->context) {
        device->context->ClearState();
        device->context->Flush();
    }
    device->clearRaster.Reset();
    device->clearDepth.Reset();
    device->clearBlend.Reset();
    device->clearConstants.Reset();
    device->clearPs.Reset();
    device->clearVs.Reset();
    device->blitRaster.Reset();
    device->blitDepth.Reset();
    device->blitBlend.Reset();
    device->blitSampler.Reset();
    device->blitPs.Reset();
    device->blitVs.Reset();
    device->backBufferRtv.Reset();
    device->backBuffer.Reset();
    device->swapChain.Reset();
    device->adapter.Reset();
    device->factory.Reset();
    device->context1.Reset();
    device->context.Reset();
    device->device.Reset();
    device->compiler.reset();
    delete device;
}

namespace {

// Registers the presenting thread with the Windows multimedia scheduler.  The
// "Games" task class gives the render thread a scheduling boost without
// raising its base priority above WARP's worker threads.  avrt.dll is loaded
// dynamically so dx11_mc.dll keeps importing only d3d11.dll and dxgi.dll and
// still loads on systems without the multimedia libraries.
void registerMmcss(Device* device) {
    if (device->mmcssAttempted) {
        return;
    }
    device->mmcssAttempted = true;
    HMODULE avrt = LoadLibraryW(L"avrt.dll");
    if (!avrt) {
        return;
    }
    using SetCharacteristicsFn = HANDLE(WINAPI*)(LPCWSTR, LPDWORD);
    auto setCharacteristics = reinterpret_cast<SetCharacteristicsFn>(
        GetProcAddress(avrt, "AvSetMmThreadCharacteristicsW"));
    if (!setCharacteristics) {
        FreeLibrary(avrt);
        return;
    }
    DWORD taskIndex = 0;
    HANDLE handle = setCharacteristics(L"Games", &taskIndex);
    if (!handle) {
        FreeLibrary(avrt);
        return;
    }
    device->mmcssHandle = handle;
    device->mmcssModule = avrt;
    device->mmcssThreadId = GetCurrentThreadId();
    std::fprintf(
        stderr,
        "[dx11] MMCSS Games task registered (index %lu) on thread %lu\n",
        static_cast<unsigned long>(taskIndex),
        static_cast<unsigned long>(device->mmcssThreadId));
}

void releaseMmcss(Device* device) {
    if (!device->mmcssHandle) {
        return;
    }
    // AvRevertMmThreadCharacteristics must run on the registering thread.  If
    // the device is torn down elsewhere the handle is left to process exit
    // rather than reverting it from the wrong thread.
    if (GetCurrentThreadId() != device->mmcssThreadId ||
        !device->mmcssModule) {
        return;
    }
    using RevertFn = BOOL(WINAPI*)(HANDLE);
    auto revert = reinterpret_cast<RevertFn>(
        GetProcAddress(device->mmcssModule, "AvRevertMmThreadCharacteristics"));
    if (revert) {
        revert(device->mmcssHandle);
    }
    device->mmcssHandle = nullptr;
    FreeLibrary(device->mmcssModule);
    device->mmcssModule = nullptr;
}

// Opts the process out of Windows 10/11 EcoQoS ("efficiency mode") CPU
// throttling.  Windows can move a backgrounded window to the low-power
// scheduler, which halves the frame rate while a chunk builds or the window is
// unfocused.  SetProcessInformation is resolved dynamically because the export
// does not exist on Windows 7 and must not become a load-time import.
void optOutOfPowerThrottling() {
    HMODULE kernel = GetModuleHandleW(L"kernel32.dll");
    if (!kernel) {
        return;
    }
    using SetProcessInformationFn = BOOL(WINAPI*)(HANDLE, int, LPVOID, DWORD);
    auto setProcessInformation = reinterpret_cast<SetProcessInformationFn>(
        GetProcAddress(kernel, "SetProcessInformation"));
    if (!setProcessInformation) {
        return;
    }
    struct PowerThrottlingState {
        ULONG version;
        ULONG controlMask;
        ULONG stateMask;
    } state{
        1,   // PROCESS_POWER_THROTTLING_CURRENT_VERSION
        0x1, // PROCESS_POWER_THROTTLING_EXECUTION_SPEED
        0    // StateMask 0 = explicitly opt out
    };
    constexpr int kProcessPowerThrottling = 4;  // PROCESS_INFORMATION_CLASS
    if (setProcessInformation(GetCurrentProcess(), kProcessPowerThrottling,
                              &state, sizeof(state))) {
        std::fprintf(stderr,
                     "[dx11] Windows power throttling (EcoQoS) opt-out enabled\n");
    }
}

}  // namespace

// ---------------------------------------------------------------------------
// Frame-pacing instrumentation
// ---------------------------------------------------------------------------
// A CPU-side profiler can only see the render thread, so a frame blocked
// inside Present is indistinguishable from one where WARP is still
// rasterizing. A timestamp query pair measures the GPU timeline itself: the
// elapsed query time covers every queued command of the frame, including the
// present blit. Reading it four frames later with
// D3D11_ASYNC_GETDATA_DONOTFLUSH costs nothing on the render thread and never
// stalls the pipeline.
namespace {
bool ensureGpuTimers(Device* device) {
    if (device->gpuTimerInit) {
        return !device->gpuTimerDisabled;
    }
    device->gpuTimerInit = true;
    for (auto& slot : device->gpuTimers) {
        D3D11_QUERY_DESC desc{};
        desc.Query = D3D11_QUERY_TIMESTAMP_DISJOINT;
        HRESULT hr = device->device->CreateQuery(
            &desc, slot.disjoint.GetAddressOf());
        if (SUCCEEDED(hr)) {
            desc.Query = D3D11_QUERY_TIMESTAMP;
            hr = device->device->CreateQuery(&desc, slot.start.GetAddressOf());
        }
        if (SUCCEEDED(hr)) {
            hr = device->device->CreateQuery(&desc, slot.end.GetAddressOf());
        }
        if (FAILED(hr)) {
            device->gpuTimerDisabled = true;
            for (auto& other : device->gpuTimers) {
                other.disjoint.Reset();
                other.start.Reset();
                other.end.Reset();
            }
            std::fprintf(
                stderr,
                "[dx11] GPU timestamps unavailable (%s); frame pacing will "
                "report present time only\n",
                hresultToString(hr).c_str());
            return false;
        }
    }
    return true;
}

void collectGpuTiming(Device* device, Device::GpuTimerSlot& slot) {
    if (!slot.pending) {
        return;
    }
    // Each call either harvests a fresh sample or reports none; never let a
    // previous frame's value count twice.
    device->lastGpuSampleValid = false;
    constexpr UINT kFlags = D3D11_ASYNC_GETDATA_DONOTFLUSH;
    D3D11_QUERY_DATA_TIMESTAMP_DISJOINT disjoint{};
    if (device->context->GetData(
            slot.disjoint.Get(), &disjoint, sizeof(disjoint), kFlags) != S_OK) {
        return;
    }
    UINT64 start = 0;
    if (device->context->GetData(slot.start.Get(), &start, sizeof(start), kFlags)
        != S_OK) {
        return;
    }
    UINT64 end = 0;
    if (device->context->GetData(slot.end.Get(), &end, sizeof(end), kFlags)
        != S_OK) {
        return;
    }
    slot.pending = false;
    if (disjoint.Disjoint || disjoint.Frequency == 0 || end <= start) {
        return;
    }
    device->lastGpuMillis = static_cast<uint64_t>(
        static_cast<double>(end - start) * 1000.0
        / static_cast<double>(disjoint.Frequency));
    device->lastGpuSampleValid = true;
}

void beginGpuTiming(Device* device) {
    if (!ensureGpuTimers(device)) {
        return;
    }
    const uint32_t index = device->gpuTimerIndex++ % 4;
    device->currentTimerSlot = index;
    Device::GpuTimerSlot& slot = device->gpuTimers[index];
    collectGpuTiming(device, slot);
    device->context->Begin(slot.disjoint.Get());
    device->context->End(slot.start.Get());
    slot.pending = true;
    device->gpuSpanActive = true;
}

void endGpuTiming(Device* device) {
    if (device->gpuTimerDisabled || !device->gpuSpanActive) {
        return;
    }
    Device::GpuTimerSlot& slot = device->gpuTimers[device->currentTimerSlot];
    device->context->End(slot.end.Get());
    device->context->End(slot.disjoint.Get());
    device->gpuSpanActive = false;
}
}  // namespace

// ---------------------------------------------------------------------------
// Per-pass GPU attribution
// ---------------------------------------------------------------------------
// A single frame-level GPU number ("gpu 500 ms") cannot say which pass owns
// the time.  Two timestamps per pass, sharing one disjoint bracket per
// measured frame, give that split without changing any rendering state.  The
// queries are harvested six frames later with ASYNC_GETDATA_DONOTFLUSH: the
// render thread never waits for the GPU to answer its own profiler.
namespace {
void disablePassTiming(Device* device, const char* reason) {
    device->passTimingEnabled = false;
    device->passTimingFrameActive = false;
    for (auto& frame : device->passTimingFrames) {
        frame.disjoint.Reset();
        frame.frameStart.Reset();
        frame.frameEnd.Reset();
        frame.samples.clear();
        frame.pending = false;
    }
    std::fprintf(stderr, "[dx11] per-pass GPU timing disabled: %s\n", reason);
}

bool ensurePassTimingInit(Device* device) {
    if (device->passTimingInit) {
        return device->passTimingEnabled;
    }
    device->passTimingInit = true;
    const char* setting = std::getenv("DX11_PASS_TIMING");
    if (setting && setting[0] == '0') {
        device->passTimingEnabled = false;
        return false;
    }
    D3D11_QUERY_DESC desc{};
    desc.Query = D3D11_QUERY_TIMESTAMP_DISJOINT;
    D3D11_QUERY_DESC timestampDesc{};
    timestampDesc.Query = D3D11_QUERY_TIMESTAMP;
    for (auto& frame : device->passTimingFrames) {
        HRESULT hr = device->device->CreateQuery(
            &desc, frame.disjoint.GetAddressOf());
        if (SUCCEEDED(hr)) {
            hr = device->device->CreateQuery(
                &timestampDesc, frame.frameStart.GetAddressOf());
        }
        if (SUCCEEDED(hr)) {
            hr = device->device->CreateQuery(
                &timestampDesc, frame.frameEnd.GetAddressOf());
        }
        if (FAILED(hr)) {
            disablePassTiming(
                device, ("CreateQuery(frame timing) failed: "
                         + hresultToString(hr)).c_str());
            return false;
        }
    }
    return true;
}

bool ensurePassSampleQueries(
    Device* device, Device::PassTimingSample& sample) {
    D3D11_QUERY_DESC desc{};
    desc.Query = D3D11_QUERY_TIMESTAMP;
    if (!sample.start
        && FAILED(device->device->CreateQuery(
            &desc, sample.start.GetAddressOf()))) {
        disablePassTiming(device, "CreateQuery(pass start) failed");
        return false;
    }
    if (!sample.end
        && FAILED(device->device->CreateQuery(
            &desc, sample.end.GetAddressOf()))) {
        disablePassTiming(device, "CreateQuery(pass end) failed");
        return false;
    }
    return true;
}

void reportPassTiming(Device* device) {
    const uint32_t frames = device->passTimingMeasuredFrames;
    if (frames == 0 || device->passTimingFrameMillis <= 0.0) {
        return;
    }
    std::vector<std::pair<double, std::string>> entries;
    entries.reserve(device->passTimingTotals.size());
    for (const auto& [key, total] : device->passTimingTotals) {
        entries.emplace_back(total, key);
    }
    std::sort(
        entries.begin(), entries.end(),
        [](const auto& left, const auto& right) {
            return left.first > right.first;
        });
    const double frameMillis = device->passTimingFrameMillis;
    std::fprintf(
        stderr,
        "[dx11] per-pass GPU time over %u frames: %.2f ms GPU/frame "
        "(exclusive of nested passes)\n",
        frames, frameMillis / static_cast<double>(frames));
    for (const auto& [total, key] : entries) {
        const auto countIt = device->passTimingCounts.find(key);
        const uint64_t passes =
            countIt == device->passTimingCounts.end() ? 0 : countIt->second;
        std::fprintf(
            stderr,
            "[dx11]   %5.1f%%  %8.3f ms/frame  %5.1f passes/frame  %s\n",
            total / frameMillis * 100.0,
            total / static_cast<double>(frames),
            static_cast<double>(passes) / static_cast<double>(frames), key.c_str());
    }
    const double overlap = device->passTimingOverlapMillis;
    const double covered = device->passTimingCoveredMillis;
    if (overlap > 0.0005) {
        std::fprintf(
            stderr,
            "[dx11]   %5.1f%%  %8.3f ms/frame  nested-pass overlap (already counted in enclosing pass)\n",
            overlap / frameMillis * 100.0,
            overlap / static_cast<double>(frames));
    }
    const double between = frameMillis - covered;
    std::fprintf(
        stderr,
        "[dx11]   %5.1f%%  %8.3f ms/frame  between-pass work\n",
        between / frameMillis * 100.0,
        between / static_cast<double>(frames));
    device->passTimingTotals.clear();
    device->passTimingCounts.clear();
    device->passTimingOverlapMillis = 0.0;
    device->passTimingCoveredMillis = 0.0;
    device->passTimingMeasuredFrames = 0;
    device->passTimingFrameMillis = 0.0;
}

void harvestPassTiming(Device* device, Device::PassTimingFrame& frame) {
    if (!frame.pending) {
        return;
    }
    frame.pending = false;
    constexpr UINT kFlags = D3D11_ASYNC_GETDATA_DONOTFLUSH;
    D3D11_QUERY_DATA_TIMESTAMP_DISJOINT disjoint{};
    if (device->context->GetData(
            frame.disjoint.Get(), &disjoint, sizeof(disjoint), kFlags)
        != S_OK) {
        return;
    }
    if (disjoint.Disjoint || disjoint.Frequency == 0) {
        return;
    }
    if (frame.passes < Device::kPassTimingMinPasses) {
        // Menus, loading frames and the title screen never reach this many
        // passes; they would only dilute the world-render averages.
        ++device->passTimingRejectedPasses;
        return;
    }
    UINT64 frameStart = 0;
    UINT64 frameEnd = 0;
    if (device->context->GetData(
            frame.frameStart.Get(), &frameStart, sizeof(frameStart), kFlags)
            != S_OK
        || device->context->GetData(
            frame.frameEnd.Get(), &frameEnd, sizeof(frameEnd), kFlags)
            != S_OK
        || frameEnd <= frameStart) {
        return;
    }
    const double frequency = static_cast<double>(disjoint.Frequency);
    const size_t count = frame.cursor;
    std::vector<double> starts(count);
    std::vector<double> ends(count);
    std::vector<double> millis(count);
    for (size_t i = 0; i < count; ++i) {
        UINT64 start = 0;
        UINT64 end = 0;
        if (device->context->GetData(
                frame.samples[i].start.Get(), &start, sizeof(start), kFlags)
                != S_OK
            || device->context->GetData(
                frame.samples[i].end.Get(), &end, sizeof(end), kFlags)
                != S_OK
            || end <= start) {
            // One missing timestamp invalidates the whole frame; partial
            // totals would misattribute the difference.
            return;
        }
        // Relative to the frame bracket so nested/overlapping intervals can
        // be compared directly and clipped to the measured frame.
        starts[i] = static_cast<double>(start > frameStart ? start - frameStart : 0)
                    * 1000.0 / frequency;
        ends[i] = static_cast<double>(end - frameStart) * 1000.0 / frequency;
        if (starts[i] < 0.0) {
            starts[i] = 0.0;
        }
        if (ends[i] < starts[i]) {
            ends[i] = starts[i];
        }
        millis[i] = ends[i] - starts[i];
    }

    // Attribute exclusive time: a nested pass's span is already inside its
    // enclosing pass, so subtract every immediate child from its parent.  The
    // old report summed inclusive spans and clamped between-pass work to zero,
    // which made nested wrapper + inner compat passes look like extra GPU
    // work and hid the swapchain blit whenever the sum exceeded the frame.
    std::vector<double> exclusive = millis;
    for (size_t i = 0; i < count; ++i) {
        int parent = -1;
        for (size_t j = 0; j < count; ++j) {
            if (i == j) {
                continue;
            }
            if (starts[j] <= starts[i] + 1e-6 && ends[j] >= ends[i] - 1e-6
                && millis[j] > millis[i]) {
                if (parent < 0 || millis[j] < millis[parent]) {
                    parent = static_cast<int>(j);
                }
            }
        }
        if (parent >= 0) {
            exclusive[parent] = std::max(0.0, exclusive[parent] - millis[i]);
        }
    }

    // Union of all sample intervals = GPU time actually covered by passes.
    std::vector<std::pair<double, double>> intervals;
    intervals.reserve(count);
    for (size_t i = 0; i < count; ++i) {
        if (millis[i] > 0.0) {
            intervals.emplace_back(starts[i], ends[i]);
        }
    }
    std::sort(intervals.begin(), intervals.end());
    double covered = 0.0;
    double cursor = 0.0;
    bool first = true;
    for (const auto& interval : intervals) {
        if (first) {
            covered = interval.second - interval.first;
            cursor = interval.second;
            first = false;
            continue;
        }
        if (interval.first > cursor) {
            covered += interval.second - interval.first;
            cursor = interval.second;
        } else if (interval.second > cursor) {
            covered += interval.second - cursor;
            cursor = interval.second;
        }
    }
    double inclusive = 0.0;
    for (size_t i = 0; i < count; ++i) {
        inclusive += millis[i];
    }
    const double frameMillis = static_cast<double>(frameEnd - frameStart) * 1000.0 / frequency;
    const double clippedCovered = std::min(covered, frameMillis);
    device->passTimingCoveredMillis += clippedCovered;
    device->passTimingOverlapMillis += std::max(0.0, inclusive - clippedCovered);

    for (size_t i = 0; i < count; ++i) {
        const Device::PassTimingSample& sample = frame.samples[i];
        char key[192];
        std::snprintf(
            key, sizeof(key), "%s %ux%u",
            sample.label.empty() ? "(unlabeled)" : sample.label.c_str(),
            sample.width, sample.height);
        device->passTimingTotals[key] += exclusive[i];
        device->passTimingCounts[key] += 1;
    }
    device->passTimingFrameMillis += frameMillis;
    ++device->passTimingMeasuredFrames;
}

void endPassTimingFrame(Device* device);

void beginPassTimingFrame(Device* device) {
    if (!ensurePassTimingInit(device)) {
        return;
    }
    // A minimized/occluded present can return before endPassTimingFrame.  A
    // D3D11 context supports one active disjoint query at a time, so close the
    // stale frame before opening the next one.
    if (device->passTimingFrameActive) {
        endPassTimingFrame(device);
    }
    const uint32_t index = device->passTimingFrameIndex;
    device->passTimingFrameIndex = (index + 1) % Device::kPassTimingFrames;
    Device::PassTimingFrame& frame = device->passTimingFrames[index];
    // The slot now holds the frame from kPassTimingFrames ago; collect it
    // before it is overwritten by this frame.
    harvestPassTiming(device, frame);
    // Report each full window, then keep measuring so the steady-state pass
    // profile is visible instead of only the startup/loading frames. Repeat
    // reports are limited to one per 15 seconds to bound log noise.
    if (device->passTimingMeasuredFrames >= Device::kPassTimingMaxFrames) {
        const auto now = std::chrono::steady_clock::now();
        if (!device->passTimingHasReported
            || now - device->passTimingLastReport >= std::chrono::seconds(15)) {
            reportPassTiming(device);
            device->passTimingHasReported = true;
            device->passTimingLastReport = now;
        }
    }
    frame.cursor = 0;
    frame.passes = 0;
    for (auto& sample : frame.samples) {
        sample.ended = false;
    }
    device->context->Begin(frame.disjoint.Get());
    device->context->End(frame.frameStart.Get());
    frame.pending = true;
    device->currentPassTimingFrame = index;
    device->passTimingFrameActive = true;
}

void endPassTimingFrame(Device* device) {
    if (!device->passTimingFrameActive) {
        return;
    }
    Device::PassTimingFrame& frame =
        device->passTimingFrames[device->currentPassTimingFrame];
    // A pass can stay open across a present boundary (the GL compat layer
    // caches its current target).  Close its timestamp here so the frame's
    // bracket stays balanced; its measured span is then an upper bound for
    // the work issued while it was open.
    for (size_t i = 0; i < frame.cursor; ++i) {
        Device::PassTimingSample& sample = frame.samples[i];
        if (!sample.ended) {
            device->context->End(sample.end.Get());
            sample.ended = true;
        }
    }
    for (RenderPass* pass : device->openPasses) {
        if (pass->timingFrame == static_cast<int32_t>(
                device->currentPassTimingFrame)) {
            pass->timingFrame = -1;
        }
    }
    frame.passes = static_cast<uint32_t>(frame.cursor);
    device->context->End(frame.frameEnd.Get());
    device->context->End(frame.disjoint.Get());
    frame.pending = true;
    device->passTimingFrameActive = false;
}

void beginPassTimingSample(
    Device* device, RenderPass* pass, const std::string& label) {
    if (!device->passTimingFrameActive) {
        return;
    }
    Device::PassTimingFrame& frame =
        device->passTimingFrames[device->currentPassTimingFrame];
    if (frame.cursor >= frame.samples.size()) {
        frame.samples.emplace_back();
        if (!ensurePassSampleQueries(device, frame.samples.back())) {
            return;
        }
    }
    Device::PassTimingSample& sample = frame.samples[frame.cursor];
    sample.label = label;
    sample.width = pass->targetWidth;
    sample.height = pass->targetHeight;
    sample.ended = false;
    device->context->End(sample.start.Get());
    pass->timingFrame = static_cast<int32_t>(device->currentPassTimingFrame);
    pass->timingSample = static_cast<uint32_t>(frame.cursor);
    ++frame.cursor;
}

void endPassTimingSample(Device* device, RenderPass* pass) {
    if (pass->timingFrame < 0) {
        return;
    }
    const int32_t index = pass->timingFrame;
    pass->timingFrame = -1;
    if (!device->passTimingFrameActive
        || index != static_cast<int32_t>(device->currentPassTimingFrame)) {
        return;
    }
    Device::PassTimingFrame& frame = device->passTimingFrames[index];
    if (pass->timingSample >= frame.cursor) {
        return;
    }
    Device::PassTimingSample& sample = frame.samples[pass->timingSample];
    if (sample.ended) {
        return;
    }
    device->context->End(sample.end.Get());
    sample.ended = true;
}
}  // namespace

bool present(Device* device, UINT width, UINT height, std::string& error) {
    if (!device) {
        error = "no device";
        return false;
    }
    if (device->closing) {
        return true;  // shutdown started; never block in Present on a dying window
    }
    if (width == 0 || height == 0) {
        return true;  // minimized
    }
    if (device->hwnd && device->hwndIsWindow && !IsWindow(device->hwnd)) {
        device->hwndIsWindow = false;
    }
    if (!device->hwndIsWindow) {
        return true;  // window destroyed
    }
    if (IsIconic(device->hwnd)) {
        return true;  // minimized to taskbar: Present would only block
    }
    if (device->swapOccluded && (++device->occludedSkip % 30u) != 0u) {
        return true;  // occluded; probe the swapchain once every 30 frames
    }
    if (!ensureSwapChain(device, width, height, error)) {
        return false;
    }
    registerMmcss(device);
    ++device->presentCount;
    const auto presentStart = std::chrono::steady_clock::now();
    uint64_t submitMicros = 0;
    if (device->lastPresentEndValid) {
        submitMicros = static_cast<uint64_t>(
            std::chrono::duration_cast<std::chrono::microseconds>(
                presentStart - device->lastPresentEnd)
                .count());
    }
    // Close the GPU span that covers every command submitted for this frame.
    // The end marker is queued before the flip so it still measures the frame.
    endPassTimingFrame(device);
    endGpuTiming(device);
    // With vsync off, an ALLOW_TEARING swapchain can present straight to the
    // display without waiting for the desktop compositor.  Vsync intervals
    // still force the synchronized path, so the flag is only passed for
    // unsynchronized presentation.
    const UINT presentFlags =
        (!device->vsync && device->tearingEnabled)
            ? static_cast<UINT>(DXGI_PRESENT_ALLOW_TEARING)
            : 0U;
    HRESULT hr = device->swapChain->Present(
        device->vsync ? 1 : 0, presentFlags);
    if (FAILED(hr) && presentFlags != 0 &&
        (hr == DXGI_ERROR_INVALID_CALL || hr == DXGI_ERROR_UNSUPPORTED)) {
        // This runtime accepted the swapchain flag but rejects the Present
        // flag.  Keep the frame and fall back to the synchronized path.
        device->tearingEnabled = false;
        hr = device->swapChain->Present(device->vsync ? 1 : 0, 0);
    }
    const auto presentEnd = std::chrono::steady_clock::now();
    // Open the next frame's GPU span.  This also harvests the sample from the
    // ring slot four frames back, without ever flushing the context.
    beginGpuTiming(device);
    beginPassTimingFrame(device);
    device->lastPresentEnd = presentEnd;
    device->lastPresentEndValid = true;
    device->lastPresentMillis = static_cast<uint64_t>(
        std::chrono::duration_cast<std::chrono::milliseconds>(
            presentEnd - presentStart)
            .count());
    device->lastPresentHr = static_cast<long>(hr);
    if (hr == DXGI_STATUS_OCCLUDED) {
        device->swapOccluded = true;
        device->occludedSkip = 0;
        device->frameDraws = 0;
        device->framePasses = 0;
        // Do not carry an occluded frame's census into the next sampled one.
        device->frameUniformCalls = 0;
        device->frameUniformSkips = 0;
        device->frameUniformBytes = 0;
        device->frameUniformMicros = 0;
        device->frameUniformMaxMicros = 0;
        return true;
    }
    device->swapOccluded = false;
    device->occludedSkip = 0;
    if (FAILED(hr)) {
        noteDeviceFailure(device, "Present", hr);
        error = "Present failed: " + hresultToString(hr) +
                deviceFailureSuffix(device);
        return false;
    }
    // Lightweight frame statistics: enough to tell whether a world frame is
    // pathologically large without touching the per-draw hot path.
    if (device->frameDraws > 0 &&
        (device->presentCount <= 3 || device->presentCount % 300 == 0 ||
         device->frameDraws >= 2048)) {
        std::fprintf(
            stderr,
            "[dx11] frame %u: %llu draws, %llu passes, present %llu ms, "
            "vsync=%d\n",
            device->presentCount,
            static_cast<unsigned long long>(device->frameDraws),
            static_cast<unsigned long long>(device->framePasses),
            static_cast<unsigned long long>(device->lastPresentMillis),
            device->vsync ? 1 : 0);
    }
    // A software rasterizer can stay inside Present for hundreds of
    // milliseconds on every frame.  Report the transition once, then at most
    // every ten seconds, and report recovery with the suppressed count.  The
    // previous unconditional line produced thousands of identical lines per
    // minute and dominated the log cost it was meant to diagnose.
    const bool presentBlocked = device->lastPresentMillis > 250;
    if (presentBlocked) {
        if (!device->presentBlockedActive) {
            device->presentBlockedActive = true;
            device->presentBlockedSuppressed = 0;
            device->lastPresentBlockedReport = presentEnd;
            std::fprintf(
                stderr,
                "[dx11] Present blocked for %llu ms (frame %u, %llu draws); "
                "the GPU is not keeping up\n",
                static_cast<unsigned long long>(device->lastPresentMillis),
                device->presentCount,
                static_cast<unsigned long long>(device->frameDraws));
        } else {
            ++device->presentBlockedSuppressed;
            if (presentEnd - device->lastPresentBlockedReport >=
                std::chrono::seconds(10)) {
                device->lastPresentBlockedReport = presentEnd;
                std::fprintf(
                    stderr,
                    "[dx11] Present still blocked (%llu ms, frame %u); "
                    "%llu similar frames suppressed\n",
                    static_cast<unsigned long long>(device->lastPresentMillis),
                    device->presentCount,
                    static_cast<unsigned long long>(
                        device->presentBlockedSuppressed));
                device->presentBlockedSuppressed = 0;
            }
        }
    } else if (device->presentBlockedActive) {
        device->presentBlockedActive = false;
        std::fprintf(
            stderr,
            "[dx11] Present recovered after %llu blocked frames\n",
            static_cast<unsigned long long>(device->presentBlockedSuppressed + 1));
        device->presentBlockedSuppressed = 0;
    }
    // Distinct from the line above: this one separates GPU execution from the
    // present wait, so a WARP-bound frame can never be mistaken for a
    // compositor-bound one, and it reports the uniform upload path directly.
    // Averages over a time window (a single frame swings between the
    // queued-work and idle cases and cannot answer the pacing question).
    if (device->frameDraws > 0) {
        const uint64_t presentMicros = static_cast<uint64_t>(
            std::chrono::duration_cast<std::chrono::microseconds>(
                presentEnd - presentStart)
                .count());
        if (!device->pacingWindowStarted) {
            device->pacingWindowStarted = true;
            device->pacingWindowStart = presentStart;
        }
        ++device->pacingWindowFrames;
        if (device->lastGpuSampleValid) {
            ++device->pacingWindowGpuSamples;
            device->pacingWindowGpuMicros += device->lastGpuMillis * 1000;
        }
        device->pacingWindowSubmitMicros += submitMicros;
        device->pacingWindowPresentMicros += presentMicros;
        device->pacingWindowDraws += device->frameDraws;
        device->pacingWindowPasses += device->framePasses;
        device->pacingWindowUniformCalls += device->frameUniformCalls;
        device->pacingWindowUniformSkips += device->frameUniformSkips;
        device->pacingWindowUniformBytes += device->frameUniformBytes;
        device->pacingWindowUniformMicros += device->frameUniformMicros;
        device->pacingWindowUniformMaxMicros =
            std::max(device->pacingWindowUniformMaxMicros,
                     device->frameUniformMaxMicros);
        const auto windowMicros = std::chrono::duration_cast<std::chrono::microseconds>(
            presentEnd - device->pacingWindowStart).count();
        if (device->pacingWindowFrames >= 300 || windowMicros >= 10000000) {
            const double n = static_cast<double>(device->pacingWindowFrames);
            const double submitMs =
                static_cast<double>(device->pacingWindowSubmitMicros) / 1000.0 / n;
            const double presentMs =
                static_cast<double>(device->pacingWindowPresentMicros) / 1000.0 / n;
            const double periodMs = submitMs + presentMs;
            const double fps = periodMs > 0.0 ? 1000.0 / periodMs : 0.0;
            // The timestamp ring harvests four frames late, so a window with
            // no samples means the queries never resolved: print that instead
            // of a fake zero.
            char gpuText[32] = "n/a";
            if (device->pacingWindowGpuSamples > 0) {
                std::snprintf(
                    gpuText, sizeof(gpuText), "%.1f",
                    static_cast<double>(device->pacingWindowGpuMicros) / 1000.0 /
                        static_cast<double>(device->pacingWindowGpuSamples));
            }
            std::fprintf(
                stderr,
                "[dx11] frame-pacing (%u frames): %.1f fps, %.1f ms frame "
                "= %.1f ms submit + %.1f ms present, %s ms gpu, "
                "%.0f draws, %.0f passes, uniforms %.1f sets + %.1f skips, "
                "%.1f KiB, %.0f us avg, %llu us max, vsync=%d\n",
                device->pacingWindowFrames, fps, periodMs, submitMs,
                presentMs, gpuText,
                static_cast<double>(device->pacingWindowDraws) / n,
                static_cast<double>(device->pacingWindowPasses) / n,
                static_cast<double>(device->pacingWindowUniformCalls) / n,
                static_cast<double>(device->pacingWindowUniformSkips) / n,
                static_cast<double>(device->pacingWindowUniformBytes) / 1024.0 / n,
                static_cast<double>(device->pacingWindowUniformMicros) / n,
                static_cast<unsigned long long>(
                    device->pacingWindowUniformMaxMicros),
                device->vsync ? 1 : 0);
            device->pacingWindowFrames = 0;
            device->pacingWindowGpuSamples = 0;
            device->pacingWindowStarted = false;
            device->pacingWindowSubmitMicros = 0;
            device->pacingWindowPresentMicros = 0;
            device->pacingWindowGpuMicros = 0;
            device->pacingWindowDraws = 0;
            device->pacingWindowPasses = 0;
            device->pacingWindowUniformCalls = 0;
            device->pacingWindowUniformSkips = 0;
            device->pacingWindowUniformBytes = 0;
            device->pacingWindowUniformMicros = 0;
            device->pacingWindowUniformMaxMicros = 0;
        }
    }
    device->frameDraws = 0;
    device->framePasses = 0;
    device->frameUniformCalls = 0;
    device->frameUniformSkips = 0;
    device->frameUniformBytes = 0;
    device->frameUniformMicros = 0;
    device->frameUniformMaxMicros = 0;
    return true;
}

bool blitToBackBuffer(Device* device, Texture* source, std::string& error) {
    if (!device || !source || !source->srv) {
        error = "blit: missing device or source texture";
        return false;
    }
    ++device->blitCount;
    // presentTexture() is the only place that knows the real framebuffer size;
    // create or resize the swapchain here before presenting.
    if (!ensureSwapChain(device, source->width, source->height, error)) {
        return false;
    }

    ID3D11RenderTargetView* rtv = device->backBufferRtv.Get();
    device->context->OMSetRenderTargets(1, &rtv, nullptr);
    setDefaultViewport(device, device->swapWidth, device->swapHeight);
    setFullScissor(device, device->swapWidth, device->swapHeight);
    // The fullscreen triangle with the full-target viewport/scissor always
    // covers every pixel, so a diagnostic clear here only doubled the WARP
    // fill work for the back buffer.  A broken blit still fails to present.
    device->context->RSSetState(device->blitRaster.Get());
    device->context->OMSetBlendState(device->blitBlend.Get(), nullptr, 0xFFFFFFFF);
    device->context->OMSetDepthStencilState(device->blitDepth.Get(), 0);
    device->dssExternal = true;
    device->context->IASetInputLayout(nullptr);
    device->context->IASetPrimitiveTopology(D3D11_PRIMITIVE_TOPOLOGY_TRIANGLELIST);
    device->context->VSSetShader(device->blitVs.Get(), nullptr, 0);
    device->context->PSSetShader(device->blitPs.Get(), nullptr, 0);
    ID3D11ShaderResourceView* srv = source->srv.Get();
    ID3D11SamplerState* sampler = device->blitSampler.Get();
    setPixelShaderResourceCached(device, 0, srv);
    setPixelSamplerCached(device, 0, sampler);
    device->context->Draw(3, 0);

    // Unbind so the texture can be used as a render target again.  The
    // sampler has to be released too: the high-water tracking in
    // unbindPixelAndVertexResources() only knows about pass bindings, so a
    // sampler left here would leak into the next render pass.
    setPixelShaderResourceCached(device, 0, nullptr);
    setPixelSamplerCached(device, 0, nullptr);
    device->context->OMSetRenderTargets(0, nullptr, nullptr);
    return true;
}

namespace {

bool writeBmp(
    const std::string& path,
    const uint8_t* pixels,
    UINT width,
    UINT height,
    UINT rowPitch,
    bool bgra,
    std::string& error) {
    const UINT rowBytes = width * 4;
    const UINT imageBytes = rowBytes * height;

    BITMAPFILEHEADER fileHeader{};
    fileHeader.bfType = 0x4D42;
    fileHeader.bfSize = sizeof(BITMAPFILEHEADER) + sizeof(BITMAPINFOHEADER) + imageBytes;
    fileHeader.bfOffBits = sizeof(BITMAPFILEHEADER) + sizeof(BITMAPINFOHEADER);

    BITMAPINFOHEADER infoHeader{};
    infoHeader.biSize = sizeof(BITMAPINFOHEADER);
    infoHeader.biWidth = static_cast<LONG>(width);
    infoHeader.biHeight = static_cast<LONG>(height);
    infoHeader.biPlanes = 1;
    infoHeader.biBitCount = 32;
    infoHeader.biCompression = BI_RGB;
    infoHeader.biSizeImage = imageBytes;

    std::ofstream file(path, std::ios::binary);
    if (!file) {
        error = "writeBmp: cannot open " + path;
        return false;
    }
    file.write(reinterpret_cast<const char*>(&fileHeader), sizeof(fileHeader));
    file.write(reinterpret_cast<const char*>(&infoHeader), sizeof(infoHeader));

    std::vector<uint8_t> row(rowBytes);
    for (UINT y = 0; y < height; ++y) {
        const uint8_t* sourceRow = pixels + static_cast<size_t>(y) * rowPitch;
        for (UINT x = 0; x < width; ++x) {
            const uint8_t* pixel = sourceRow + static_cast<size_t>(x) * 4;
            if (bgra) {
                row[x * 4 + 0] = pixel[0];
                row[x * 4 + 1] = pixel[1];
                row[x * 4 + 2] = pixel[2];
            } else {
                row[x * 4 + 0] = pixel[2];
                row[x * 4 + 1] = pixel[1];
                row[x * 4 + 2] = pixel[0];
            }
            row[x * 4 + 3] = pixel[3];
        }
        file.write(reinterpret_cast<const char*>(row.data()), rowBytes);
    }
    return true;
}

bool dumpTextureToBmp(
    Device* device,
    ID3D11Texture2D* source,
    const std::string& path,
    std::string& error) {
    if (!device || !source) {
        error = "dumpTexture: invalid source";
        return false;
    }
    D3D11_TEXTURE2D_DESC desc{};
    source->GetDesc(&desc);
    if (desc.Format != DXGI_FORMAT_R8G8B8A8_UNORM &&
        desc.Format != DXGI_FORMAT_B8G8R8A8_UNORM) {
        error = "dumpTexture: unsupported format";
        return false;
    }

    D3D11_TEXTURE2D_DESC stagingDesc = desc;
    stagingDesc.MipLevels = 1;
    stagingDesc.ArraySize = 1;
    stagingDesc.Usage = D3D11_USAGE_STAGING;
    stagingDesc.BindFlags = 0;
    stagingDesc.CPUAccessFlags = D3D11_CPU_ACCESS_READ;
    stagingDesc.MiscFlags = 0;

    ComPtr<ID3D11Texture2D> staging;
    HRESULT hr = device->device->CreateTexture2D(
        &stagingDesc, nullptr, staging.GetAddressOf());
    if (FAILED(hr)) {
        error = "dumpTexture: staging creation failed: " + hresultToString(hr);
        return false;
    }

    device->context->CopySubresourceRegion(
        staging.Get(), 0, 0, 0, 0, source, 0, nullptr);

    D3D11_MAPPED_SUBRESOURCE mapped{};
    hr = device->context->Map(staging.Get(), 0, D3D11_MAP_READ, 0, &mapped);
    if (FAILED(hr)) {
        noteDeviceFailure(device, "Map(dump texture)", hr);
        error = "dumpTexture: map failed: " + hresultToString(hr) +
                deviceFailureSuffix(device);
        return false;
    }
    const bool bgra = desc.Format == DXGI_FORMAT_B8G8R8A8_UNORM;
    const bool ok = writeBmp(
        path, static_cast<const uint8_t*>(mapped.pData), desc.Width, desc.Height,
        mapped.RowPitch, bgra, error);
    device->context->Unmap(staging.Get(), 0);
    return ok;
}

}  // namespace

bool dumpTexture(Device* device, Texture* texture, const std::string& path, std::string& error) {
    if (!texture || !texture->texture || texture->is3D) {
        error = "dumpTexture: invalid texture";
        return false;
    }
    return dumpTextureToBmp(device, texture->texture.Get(), path, error);
}

bool dumpBackBuffer(Device* device, const std::string& path, std::string& error) {
    if (!device || !device->backBuffer) {
        error = "dumpBackBuffer: no back buffer";
        return false;
    }
    return dumpTextureToBmp(device, device->backBuffer.Get(), path, error);
}

namespace {
const char* removalReasonName(HRESULT reason) {
    switch (reason) {
        case S_OK: return "S_OK";
        case DXGI_ERROR_DEVICE_REMOVED: return "DXGI_ERROR_DEVICE_REMOVED";
        case DXGI_ERROR_DEVICE_RESET: return "DXGI_ERROR_DEVICE_RESET";
        case DXGI_ERROR_DEVICE_HUNG: return "DXGI_ERROR_DEVICE_HUNG";
        case DXGI_ERROR_DRIVER_INTERNAL_ERROR: return "DXGI_ERROR_DRIVER_INTERNAL_ERROR";
        case E_OUTOFMEMORY: return "E_OUTOFMEMORY";
        default: return "unknown";
    }
}
}  // namespace

std::string deviceFailureSuffix(Device* device) {
    if (!device || !device->device) {
        return {};
    }
    const HRESULT reason = device->device->GetDeviceRemovedReason();
    if (reason == S_OK) {
        return {};
    }
    return "; device removed reason: " + hresultToString(reason);
}

void noteDeviceFailure(Device* device, const char* operation, HRESULT hr) {
    if (!device || !device->device || hr == S_OK || hr == S_FALSE) {
        return;
    }
    const HRESULT reason = device->device->GetDeviceRemovedReason();
    const bool removed =
        reason == DXGI_ERROR_DEVICE_REMOVED ||
        reason == DXGI_ERROR_DEVICE_RESET ||
        reason == DXGI_ERROR_DEVICE_HUNG ||
        reason == DXGI_ERROR_DRIVER_INTERNAL_ERROR ||
        hr == DXGI_ERROR_DEVICE_REMOVED ||
        hr == DXGI_ERROR_DEVICE_RESET ||
        hr == DXGI_ERROR_DEVICE_HUNG ||
        hr == DXGI_ERROR_DRIVER_INTERNAL_ERROR;
    if (!removed || device->removalReported) {
        return;
    }
    device->removalReported = true;

    std::fprintf(
        stderr,
        "[dx11] %s failed with a removed device: hr=%s reason=0x%08lX (%s); "
        "presents=%u frameDraws=%llu framePasses=%llu totalDraws=%llu "
        "lastPresentMs=%llu\n",
        operation,
        hresultToString(hr).c_str(),
        static_cast<unsigned long>(reason),
        removalReasonName(reason),
        device->presentCount,
        static_cast<unsigned long long>(device->frameDraws),
        static_cast<unsigned long long>(device->framePasses),
        static_cast<unsigned long long>(device->drawCount),
        static_cast<unsigned long long>(device->lastPresentMillis));

    const unsigned available = static_cast<unsigned>(
        device->drawCount < 16 ? device->drawCount : 16);
    const unsigned report = available < 8 ? available : 8;
    for (unsigned i = 0; i < report; ++i) {
        const unsigned index = (device->lastDrawCursor + 16 - 1 - i) % 16;
        const LastDraw& draw = device->lastDraws[index];
        const char* pipeline = draw.pipelineNameId < device->pipelineNames.size()
                                   ? device->pipelineNames[draw.pipelineNameId].c_str()
                                   : "?";
        std::fprintf(
            stderr,
            "[dx11]   last draw -%u: pipeline=%s indexed=%d count=%u first=%d "
            "base=%d instances=%u target=%ux%u stride=%u indexBytes=%u "
            "topology=%u vbBytes=%u ibBytes=%u\n",
            i,
            pipeline,
            draw.indexed ? 1 : 0,
            draw.indexCount,
            draw.firstIndex,
            draw.baseVertex,
            draw.instanceCount,
            draw.targetWidth,
            draw.targetHeight,
            draw.stride,
            draw.indexElementSize,
            draw.topology,
            draw.vertexBufferSize,
            draw.indexBufferSize);
    }
    std::fprintf(stderr, "[dx11] %s\n", presentInfo(device).c_str());
}

std::string presentInfo(Device* device) {
    if (!device) {
        return "no device";
    }
    char buffer[256];
    std::snprintf(
        buffer, sizeof(buffer),
        "hwnd=0x%llX isWindow=%d swapchain=%d backBuffer=%d presents=%u lastPresent=0x%08lX occluded=%d blits=%u",
        static_cast<unsigned long long>(reinterpret_cast<uintptr_t>(device->hwnd)),
        device->hwndIsWindow ? 1 : 0,
        device->swapChain ? 1 : 0,
        device->backBufferRtv ? 1 : 0,
        device->presentCount,
        static_cast<unsigned long>(device->lastPresentHr),
        device->swapOccluded ? 1 : 0,
        device->blitCount);
    return buffer;
}

void setVsync(Device* device, bool vsync) {
    if (device) {
        device->vsync = vsync;
    }
}

// ---------------------------------------------------------------------------
// Resources
// ---------------------------------------------------------------------------
Texture* createTexture(
    Device* device,
    int usage,
    int format,
    UINT width,
    UINT height,
    UINT depthOrLayers,
    UINT mipLevels,
    std::string& error) {
    if (!device || width == 0 || height == 0 || depthOrLayers == 0 || mipLevels == 0) {
        error = "createTexture: invalid dimensions";
        return nullptr;
    }

    // D3D11 rejects MipLevels above the full chain for the largest dimension.
    // Vanilla can ask for one extra level (GL tolerates a zero-sized level).
    UINT maxDimension = width > height ? width : height;
    UINT maxMipLevels = 1;
    while (maxDimension > 1) {
        maxDimension >>= 1;
        ++maxMipLevels;
    }
    if (mipLevels > maxMipLevels) {
        mipLevels = maxMipLevels;
    }

    const FormatInfo info = formatInfo(format);
    if (info.resource == DXGI_FORMAT_UNKNOWN) {
        error = "createTexture: unsupported format";
        return nullptr;
    }

    D3D11_TEXTURE2D_DESC desc{};
    desc.Width = width;
    desc.Height = height;
    desc.MipLevels = mipLevels;
    desc.ArraySize = depthOrLayers;
    desc.Format = info.resource;
    desc.SampleDesc.Count = 1;
    desc.SampleDesc.Quality = 0;
    desc.Usage = D3D11_USAGE_DEFAULT;
    desc.BindFlags = 0;
    if (usage & 8) {  // USAGE_RENDER_ATTACHMENT
        desc.BindFlags |= info.depth ? D3D11_BIND_DEPTH_STENCIL : D3D11_BIND_RENDER_TARGET;
    }
    if (usage & 4) {  // USAGE_TEXTURE_BINDING
        desc.BindFlags |= D3D11_BIND_SHADER_RESOURCE;
    }
    if ((usage & 32) && !info.depth) {  // USAGE_STORAGE_IMAGE (FL11.0+)
        desc.BindFlags |= D3D11_BIND_UNORDERED_ACCESS;
    }
    desc.CPUAccessFlags = 0;
    if ((usage & 16) && depthOrLayers == 6) {
        desc.MiscFlags |= D3D11_RESOURCE_MISC_TEXTURECUBE;
    }
    // Mip generation needs render-target + shader-resource binds, DEFAULT
    // usage, and a format the hardware generator supports.  Every color
    // texture the compat layer defines already has the full chain; this flag
    // merely lets glGenerateMipmap fill it in on the GPU instead of reading
    // the surface back and picking one texel per sample.
    const bool canGenerateMips =
        !info.depth && mipLevels > 1 && (usage & 8) && (usage & 4)
        && supportsGenerateMips(info.resource)
        && (depthOrLayers == 1 || ((usage & 16) && depthOrLayers == 6));
    if (canGenerateMips) {
        desc.MiscFlags |= D3D11_RESOURCE_MISC_GENERATE_MIPS;
    }

    Texture* texture = new Texture();
    texture->device = device;
    texture->resourceFormat = info.resource;
    texture->srvFormat = info.srv;
    texture->dsvFormat = info.dsv;
    texture->copyFormat =
        info.copy != DXGI_FORMAT_UNKNOWN ? info.copy : info.resource;
    texture->srgb = info.rtvSrgb != DXGI_FORMAT_UNKNOWN;
    texture->width = width;
    texture->height = height;
    texture->depthOrLayers = depthOrLayers;
    texture->mipLevels = mipLevels;
    texture->bytesPerPixel = info.bytesPerPixel;
    texture->usage = usage;
    texture->depth = info.depth;
    texture->cube = (usage & 16) != 0 && depthOrLayers == 6;
    texture->generateMips = canGenerateMips;

    HRESULT hr = device->device->CreateTexture2D(
        &desc, nullptr, texture->texture.GetAddressOf());
    if (FAILED(hr)) {
        noteDeviceFailure(device, "CreateTexture2D", hr);
        error = "CreateTexture2D failed: " + hresultToString(hr) +
                deviceFailureSuffix(device);
        delete texture;
        return nullptr;
    }

    if (usage & 4) {
        D3D11_SHADER_RESOURCE_VIEW_DESC srv{};
        srv.Format = info.srv;
        if (texture->cube) {
            srv.ViewDimension = D3D11_SRV_DIMENSION_TEXTURECUBE;
            srv.TextureCube.MostDetailedMip = 0;
            srv.TextureCube.MipLevels = mipLevels;
        } else {
            srv.ViewDimension = D3D11_SRV_DIMENSION_TEXTURE2D;
            srv.Texture2D.MostDetailedMip = 0;
            srv.Texture2D.MipLevels = mipLevels;
        }
        hr = device->device->CreateShaderResourceView(
            texture->texture.Get(), &srv, texture->srv.GetAddressOf());
        if (FAILED(hr)) {
            error = "CreateShaderResourceView failed: " + hresultToString(hr);
            destroyTexture(texture);
            return nullptr;
        }
    }

    if ((usage & 8) && !info.depth) {
        D3D11_RENDER_TARGET_VIEW_DESC rtv{};
        // A typeless resource requires an explicit view format.  For sRGB the
        // default `rtv` is the linear view and `rtvSrgb` is the converting one;
        // GL_FRAMEBUFFER_SRGB chooses between them per pass.
        rtv.Format = info.rtvSrgb != DXGI_FORMAT_UNKNOWN
            ? DXGI_FORMAT_R8G8B8A8_UNORM
            : info.srv;
        rtv.ViewDimension = D3D11_RTV_DIMENSION_TEXTURE2D;
        rtv.Texture2D.MipSlice = 0;
        hr = device->device->CreateRenderTargetView(
            texture->texture.Get(), &rtv, texture->rtv.GetAddressOf());
        if (FAILED(hr)) {
            error = "CreateRenderTargetView failed: " + hresultToString(hr);
            destroyTexture(texture);
            return nullptr;
        }
        if (info.rtvSrgb != DXGI_FORMAT_UNKNOWN) {
            rtv.Format = info.rtvSrgb;
            hr = device->device->CreateRenderTargetView(
                texture->texture.Get(), &rtv, texture->rtvSrgb.GetAddressOf());
            if (FAILED(hr)) {
                error = "CreateRenderTargetView(sRGB) failed: " +
                        hresultToString(hr);
                destroyTexture(texture);
                return nullptr;
            }
        }
    }

    if ((usage & 8) && info.depth) {
        D3D11_DEPTH_STENCIL_VIEW_DESC dsv{};
        dsv.Format = info.dsv;
        dsv.ViewDimension = D3D11_DSV_DIMENSION_TEXTURE2D;
        dsv.Texture2D.MipSlice = 0;
        hr = device->device->CreateDepthStencilView(
            texture->texture.Get(), &dsv, texture->dsv.GetAddressOf());
        if (FAILED(hr)) {
            error = "CreateDepthStencilView failed: " + hresultToString(hr);
            destroyTexture(texture);
            return nullptr;
        }
    }

    return texture;
}

Texture* createTexture3D(
    Device* device,
    int usage,
    int format,
    UINT width,
    UINT height,
    UINT depth,
    UINT mipLevels,
    std::string& error) {
    if (!device || width == 0 || height == 0 || depth == 0 || mipLevels == 0) {
        error = "createTexture3D: invalid dimensions";
        return nullptr;
    }

    UINT maxDimension = width > height ? width : height;
    if (depth > maxDimension) {
        maxDimension = depth;
    }
    UINT maxMipLevels = 1;
    while (maxDimension > 1) {
        maxDimension >>= 1;
        ++maxMipLevels;
    }
    if (mipLevels > maxMipLevels) {
        mipLevels = maxMipLevels;
    }

    const FormatInfo info = formatInfo(format);
    if (info.resource == DXGI_FORMAT_UNKNOWN || info.depth) {
        error = "createTexture3D: unsupported format";
        return nullptr;
    }

    D3D11_TEXTURE3D_DESC desc{};
    desc.Width = width;
    desc.Height = height;
    desc.Depth = depth;
    desc.MipLevels = mipLevels;
    desc.Format = info.resource;
    desc.Usage = D3D11_USAGE_DEFAULT;
    desc.BindFlags = 0;
    if (usage & 4) {  // USAGE_TEXTURE_BINDING
        desc.BindFlags |= D3D11_BIND_SHADER_RESOURCE;
    }
    if (usage & 32) {  // USAGE_STORAGE_IMAGE (FL11.0+)
        desc.BindFlags |= D3D11_BIND_UNORDERED_ACCESS;
    }
    desc.CPUAccessFlags = 0;
    // D3D11_RESOURCE_MISC_GENERATE_MIPS is a 2D/cube path: CreateTexture3D
    // rejects it with E_INVALIDARG because a volume texture has no
    // render-target view for the whole resource.  The full mip chain is still
    // allocated (callers may sample a lower level), but GPU mip generation is
    // never advertised for 3D.
    const bool canGenerateMips = false;

    Texture* texture = new Texture();
    texture->device = device;
    texture->resourceFormat = info.resource;
    texture->srvFormat = info.srv;
    texture->dsvFormat = info.dsv;
    texture->copyFormat = info.resource;
    texture->width = width;
    texture->height = height;
    texture->depthOrLayers = depth;
    texture->mipLevels = mipLevels;
    texture->bytesPerPixel = info.bytesPerPixel;
    texture->usage = usage;
    texture->is3D = true;
    texture->generateMips = canGenerateMips;

    HRESULT hr = device->device->CreateTexture3D(
        &desc, nullptr, texture->texture3D.GetAddressOf());
    if (FAILED(hr)) {
        noteDeviceFailure(device, "CreateTexture3D", hr);
        error = "CreateTexture3D failed: " + hresultToString(hr) +
                deviceFailureSuffix(device);
        delete texture;
        return nullptr;
    }

    if (usage & 4) {
        D3D11_SHADER_RESOURCE_VIEW_DESC srv{};
        srv.Format = info.srv;
        srv.ViewDimension = D3D11_SRV_DIMENSION_TEXTURE3D;
        srv.Texture3D.MostDetailedMip = 0;
        srv.Texture3D.MipLevels = mipLevels;
        hr = device->device->CreateShaderResourceView(
            texture->texture3D.Get(), &srv, texture->srv.GetAddressOf());
        if (FAILED(hr)) {
            error = "CreateShaderResourceView(3D) failed: " + hresultToString(hr);
            destroyTexture(texture);
            return nullptr;
        }
    }

    return texture;
}

// Creates the D3D11 SRV/RTV/DSV objects (as requested by the texture's
// usage flags) for one 2D texture view mip range.  The caller's `view` is
// only written after every requested object was created, so an existing view
// keeps its previous handles when creation fails.
static bool create2DViewObjects(
    Device* device,
    const Texture& meta,
    ID3D11Texture2D* resource,
    UINT baseMip,
    UINT mipLevels,
    TextureView& view,
    std::string& error) {
    ComPtr<ID3D11ShaderResourceView> srv;
    ComPtr<ID3D11RenderTargetView> rtv;
    ComPtr<ID3D11RenderTargetView> rtvSrgb;
    ComPtr<ID3D11DepthStencilView> dsv;
    if (meta.usage & 8) {  // USAGE_RENDER_ATTACHMENT
        if (meta.depth) {
            D3D11_DEPTH_STENCIL_VIEW_DESC desc{};
            desc.Format = meta.dsvFormat;
            desc.ViewDimension = D3D11_DSV_DIMENSION_TEXTURE2D;
            desc.Texture2D.MipSlice = baseMip;
            const HRESULT hr = device->device->CreateDepthStencilView(
                resource, &desc, dsv.GetAddressOf());
            if (FAILED(hr)) {
                error = "CreateDepthStencilView(view) failed: " +
                        hresultToString(hr);
                return false;
            }
        } else {
            D3D11_RENDER_TARGET_VIEW_DESC desc{};
            // The linear view is the default; sRGB-capable textures also get
            // the converting view selected by GL_FRAMEBUFFER_SRGB.
            desc.Format = meta.srgb
                ? DXGI_FORMAT_R8G8B8A8_UNORM
                : meta.srvFormat;
            desc.ViewDimension = D3D11_RTV_DIMENSION_TEXTURE2D;
            desc.Texture2D.MipSlice = baseMip;
            HRESULT hr = device->device->CreateRenderTargetView(
                resource, &desc, rtv.GetAddressOf());
            if (FAILED(hr)) {
                error = "CreateRenderTargetView(view) failed: " +
                        hresultToString(hr);
                return false;
            }
            if (meta.srgb) {
                desc.Format = DXGI_FORMAT_R8G8B8A8_UNORM_SRGB;
                hr = device->device->CreateRenderTargetView(
                    resource, &desc, rtvSrgb.GetAddressOf());
                if (FAILED(hr)) {
                    error = "CreateRenderTargetView(sRGB view) failed: " +
                            hresultToString(hr);
                    return false;
                }
            }
        }
    }
    // A view of a depth-only render target (USAGE_RENDER_ATTACHMENT without
    // USAGE_TEXTURE_BINDING) is only used as an attachment.  Creating an SRV
    // for such a texture fails, but the render pass only needs the view's DSV,
    // so leave the SRV empty.
    if (meta.usage & 4) {  // USAGE_TEXTURE_BINDING
        D3D11_SHADER_RESOURCE_VIEW_DESC desc{};
        desc.Format = meta.srvFormat;
        if (meta.cube) {
            desc.ViewDimension = D3D11_SRV_DIMENSION_TEXTURECUBE;
            desc.TextureCube.MostDetailedMip = baseMip;
            desc.TextureCube.MipLevels = mipLevels;
        } else {
            desc.ViewDimension = D3D11_SRV_DIMENSION_TEXTURE2D;
            desc.Texture2D.MostDetailedMip = baseMip;
            desc.Texture2D.MipLevels = mipLevels;
        }
        const HRESULT hr = device->device->CreateShaderResourceView(
            resource, &desc, srv.GetAddressOf());
        if (FAILED(hr)) {
            error = "CreateShaderResourceView(view) failed: " +
                    hresultToString(hr);
            return false;
        }
    }
    view.srv = std::move(srv);
    view.rtv = std::move(rtv);
    view.rtvSrgb = std::move(rtvSrgb);
    view.dsv = std::move(dsv);
    return true;
}

TextureView* createTextureView(
    Device* device,
    Texture* texture,
    UINT baseMip,
    UINT mipLevels,
    std::string& error) {
    if (!device || !texture) {
        error = "createTextureView: invalid texture";
        return nullptr;
    }
    if (baseMip >= texture->mipLevels) {
        error = "createTextureView: base mip out of range";
        return nullptr;
    }
    if (mipLevels == 0 || baseMip + mipLevels > texture->mipLevels) {
        mipLevels = texture->mipLevels - baseMip;
    }

    TextureView* view = new TextureView();
    view->device = device;
    view->texture = texture;
    view->baseMip = baseMip;
    view->mipLevels = mipLevels;

    if (texture->is3D) {
        // Volume textures are sampled only; D3D11 render-target/depth views
        // for them are slice-based and the GL compat layer never attaches
        // one.  Create the sampled view directly.
        if ((texture->usage & 4) == 0) {
            error = "createTextureView: 3D texture has no shader-resource usage";
            delete view;
            return nullptr;
        }
        D3D11_SHADER_RESOURCE_VIEW_DESC srv{};
        srv.Format = texture->srvFormat;
        srv.ViewDimension = D3D11_SRV_DIMENSION_TEXTURE3D;
        srv.Texture3D.MostDetailedMip = baseMip;
        srv.Texture3D.MipLevels = mipLevels;
        const HRESULT hr = device->device->CreateShaderResourceView(
            texture->texture3D.Get(), &srv, view->srv.GetAddressOf());
        if (FAILED(hr)) {
            error = "CreateShaderResourceView(3D view) failed: " +
                    hresultToString(hr);
            delete view;
            return nullptr;
        }
        device->openViews.push_back(view);
        return view;
    }

    if (!create2DViewObjects(
            device, *texture, texture->texture.Get(), baseMip, mipLevels,
            *view, error)) {
        delete view;
        return nullptr;
    }
    device->openViews.push_back(view);
    return view;
}

bool redefineTexture(
    Texture* texture,
    int format,
    UINT width,
    UINT height,
    UINT mipLevels,
    std::string& error) {
    if (!texture || texture->closed) {
        error = "redefineTexture: invalid texture";
        return false;
    }
    if (texture->is3D) {
        error = "redefineTexture: volume textures cannot be redefined";
        return false;
    }
    Device* device = texture->device;
    if (!device || width == 0 || height == 0 || mipLevels == 0) {
        error = "redefineTexture: invalid dimensions";
        return false;
    }
    // Open passes and existing views cache the Texture/TextureView pointers and
    // the pass's target size.  The storage is rebuilt under those same
    // pointers, so the dimensions must stay unchanged.
    if (width != texture->width || height != texture->height) {
        error = "redefineTexture: size change unsupported";
        return false;
    }
    UINT maxDimension = width > height ? width : height;
    UINT maxMipLevels = 1;
    while (maxDimension > 1) {
        maxDimension >>= 1;
        ++maxMipLevels;
    }
    if (mipLevels > maxMipLevels) {
        mipLevels = maxMipLevels;
    }
    const FormatInfo info = formatInfo(format);
    if (info.resource == DXGI_FORMAT_UNKNOWN) {
        error = "redefineTexture: unsupported format";
        return false;
    }
    const int usage = texture->usage;
    D3D11_TEXTURE2D_DESC desc{};
    desc.Width = width;
    desc.Height = height;
    desc.MipLevels = mipLevels;
    desc.ArraySize = texture->depthOrLayers;
    desc.Format = info.resource;
    desc.SampleDesc.Count = 1;
    desc.SampleDesc.Quality = 0;
    desc.Usage = D3D11_USAGE_DEFAULT;
    desc.BindFlags = 0;
    if (usage & 8) {  // USAGE_RENDER_ATTACHMENT
        desc.BindFlags |= info.depth ? D3D11_BIND_DEPTH_STENCIL
                                     : D3D11_BIND_RENDER_TARGET;
    }
    if (usage & 4) {  // USAGE_TEXTURE_BINDING
        desc.BindFlags |= D3D11_BIND_SHADER_RESOURCE;
    }
    if ((usage & 32) && !info.depth) {  // USAGE_STORAGE_IMAGE (FL11.0+)
        desc.BindFlags |= D3D11_BIND_UNORDERED_ACCESS;
    }
    desc.CPUAccessFlags = 0;
    if ((usage & 16) && texture->depthOrLayers == 6) {
        desc.MiscFlags |= D3D11_RESOURCE_MISC_TEXTURECUBE;
    }
    const bool canGenerateMips =
        !info.depth && mipLevels > 1 && (usage & 8) && (usage & 4)
        && supportsGenerateMips(info.resource)
        && (texture->depthOrLayers == 1
            || ((usage & 16) && texture->depthOrLayers == 6));
    if (canGenerateMips) {
        desc.MiscFlags |= D3D11_RESOURCE_MISC_GENERATE_MIPS;
    }

    ComPtr<ID3D11Texture2D> replacement;
    HRESULT hr = device->device->CreateTexture2D(
        &desc, nullptr, replacement.GetAddressOf());
    if (FAILED(hr)) {
        noteDeviceFailure(device, "CreateTexture2D", hr);
        error = "CreateTexture2D failed: " + hresultToString(hr) +
                deviceFailureSuffix(device);
        return false;
    }

    Texture meta = *texture;
    meta.resourceFormat = info.resource;
    meta.srvFormat = info.srv;
    meta.dsvFormat = info.dsv;
    meta.copyFormat =
        info.copy != DXGI_FORMAT_UNKNOWN ? info.copy : info.resource;
    meta.srgb = info.rtvSrgb != DXGI_FORMAT_UNKNOWN;
    meta.cube = (usage & 16) != 0 && texture->depthOrLayers == 6;
    meta.depth = info.depth;
    meta.mipLevels = mipLevels;
    meta.bytesPerPixel = info.bytesPerPixel;

    // Stage the texture-level views and every view created from the texture
    // before swapping anything, so a failed view creation leaves the previous
    // storage and attachment views untouched.
    TextureView textureLevel;
    textureLevel.device = device;
    textureLevel.texture = texture;
    textureLevel.baseMip = 0;
    textureLevel.mipLevels = mipLevels;
    if (!create2DViewObjects(
            device, meta, replacement.Get(), 0, mipLevels, textureLevel,
            error)) {
        return false;
    }

    struct PendingView {
        TextureView* target = nullptr;
        TextureView staged;
    };
    std::vector<PendingView> pending;
    for (TextureView* view : device->openViews) {
        if (!view || view->texture != texture || view->closed) {
            continue;
        }
        if (view->baseMip >= mipLevels) {
            error = "redefineTexture: existing view mip is out of range";
            return false;
        }
        PendingView entry;
        entry.target = view;
        entry.staged.device = device;
        entry.staged.texture = texture;
        entry.staged.baseMip = view->baseMip;
        entry.staged.mipLevels =
            std::min(view->mipLevels, mipLevels - view->baseMip);
        if (!create2DViewObjects(
                device, meta, replacement.Get(), entry.staged.baseMip,
                entry.staged.mipLevels, entry.staged, error)) {
            return false;
        }
        pending.push_back(std::move(entry));
    }

    // Commit in place.  Open render passes keep their Texture*/TextureView*
    // attachment pointers; selectedRtv()/SRV sampling resolve through the same
    // view objects, whose handles now target the replacement storage.
    texture->resourceFormat = meta.resourceFormat;
    texture->srvFormat = meta.srvFormat;
    texture->dsvFormat = meta.dsvFormat;
    texture->copyFormat = meta.copyFormat;
    texture->srgb = meta.srgb;
    texture->cube = meta.cube;
    texture->depth = meta.depth;
    texture->mipLevels = mipLevels;
    texture->bytesPerPixel = info.bytesPerPixel;
    texture->generateMips = canGenerateMips;
    texture->texture = replacement;
    texture->srv = std::move(textureLevel.srv);
    texture->rtv = std::move(textureLevel.rtv);
    texture->rtvSrgb = std::move(textureLevel.rtvSrgb);
    texture->dsv = std::move(textureLevel.dsv);
    texture->uavs.clear();
    for (Texture::UploadStagingSlot& slot : texture->smallUploadStaging) {
        slot.texture.Reset();
        slot.width = 0;
        slot.height = 0;
        slot.format = DXGI_FORMAT_UNKNOWN;
    }
    for (Texture::UploadStagingSlot& slot : texture->largeUploadStaging) {
        slot.texture.Reset();
        slot.width = 0;
        slot.height = 0;
        slot.format = DXGI_FORMAT_UNKNOWN;
    }
    texture->smallUploadStagingNext = 0;
    texture->largeUploadStagingNext = 0;
    for (PendingView& entry : pending) {
        TextureView* view = entry.target;
        view->srv = std::move(entry.staged.srv);
        view->rtv = std::move(entry.staged.rtv);
        view->rtvSrgb = std::move(entry.staged.rtvSrgb);
        view->dsv = std::move(entry.staged.dsv);
        view->mipLevels = entry.staged.mipLevels;
    }
    return true;
}

void destroyTexture(Texture* texture) {
    if (!texture) {
        return;
    }
    for (RenderPass* pass : texture->device->openPasses) {
        bool wasPrimary = false;
        for (size_t i = 0; i < pass->colorTextures.size(); ++i) {
            if (pass->colorTextures[i] == texture) {
                pass->colorTextures[i] = nullptr;
                if (i < pass->colorViews.size()) {
                    pass->colorViews[i] = nullptr;
                }
                if (i == 0) {
                    wasPrimary = true;
                }
            }
        }
        if (wasPrimary) {
            pass->targetWidth = 0;
            pass->targetHeight = 0;
        }
        if (pass->depthTexture == texture) {
            pass->depthTexture = nullptr;
            pass->depthView = nullptr;
        }
    }
    // Vanilla's RenderTarget closes the texture before the matching view, so
    // live views may still hold a back-pointer to this object.  Detach them
    // before the memory is freed; destroyTextureView uses view->device.
    for (TextureView* view : texture->device->openViews) {
        if (view->texture == texture) {
            view->texture = nullptr;
        }
    }
    for (Texture::UploadStagingSlot& slot : texture->smallUploadStaging) {
        slot.texture.Reset();
    }
    for (Texture::UploadStagingSlot& slot : texture->largeUploadStaging) {
        slot.texture.Reset();
    }
    texture->uavs.clear();
    texture->dsv.Reset();
    texture->rtv.Reset();
    texture->srv.Reset();
    texture->texture.Reset();
    texture->texture3D.Reset();
    delete texture;
}

void destroyTextureView(TextureView* view) {
    if (!view) {
        return;
    }
    Device* device = view->device;
    if (device) {
        for (RenderPass* pass : device->openPasses) {
            bool wasPrimary = false;
            for (size_t i = 0; i < pass->colorViews.size(); ++i) {
                if (pass->colorViews[i] == view) {
                    pass->colorViews[i] = nullptr;
                    if (i == 0) {
                        wasPrimary = true;
                    }
                }
            }
            if (wasPrimary) {
                pass->targetWidth = 0;
                pass->targetHeight = 0;
            }
            if (pass->depthView == view) {
                pass->depthView = nullptr;
            }
        }
        for (auto it = device->openViews.begin(); it != device->openViews.end(); ++it) {
            if (*it == view) {
                device->openViews.erase(it);
                break;
            }
        }
    }
    view->dsv.Reset();
    view->rtv.Reset();
    view->srv.Reset();
    delete view;
}

// ---------------------------------------------------------------------------
// Buffer pool (DEFAULT buffers only, see the eligibility note below).
//
// Region arenas (gl4dx11-perf) are destroyed and recreated at the same sizes
// while chunks stream in. On software rasterizers (WARP / Microsoft Basic
// Render Driver), CreateBuffer and especially Release of a multi-megabyte
// buffer are expensive and can synchronize with frames still in flight.
// Closed DEFAULT buffers therefore go into a per-device pool instead of being
// released, and equal-size createBuffer calls take them back out.
//
// DYNAMIC buffers are NOT pooled. A pooled reuse would hit Map(WRITE_DISCARD)
// on its first write each frame while the previous frame's draws still read
// the backing, and WARP serializes that map against the in-flight work instead
// of renaming. Fresh-backing-per-frame allocation keeps DYNAMIC buffers
// stall-free. DEFAULT buffers are unaffected: their writes go through the
// rename-safe DYNAMIC upload ring and CopySubresourceRegion, which enqueues
// asynchronously and never blocks the CPU on the destination's in-flight
// readers.
//
// Safety on reuse: the ID3D11Buffer, the DYNAMIC upload ring and the CPU
// shadow allocation survive the close/recreate cycle (fresh shadow contents
// are written on take, matching CreateBuffer semantics). A pooled buffer is
// handed out with writeEnd = capacity + 1; it is inert for DEFAULT buffers
// (their write path never reads it) but would force a WRITE_DISCARD first
// write if DYNAMIC pooling is ever revisited, avoiding a WRITE_NO_OVERWRITE
// into the previous owner's in-flight backing.
//
// Bound: 128 MiB total, 8 buffers per size class, 64 MiB per single buffer;
// the oldest pooled buffer is released first (FIFO). Everything here is
// render-thread confined like every other device call, so no locking.
// ---------------------------------------------------------------------------
constexpr size_t kBufferPoolMaxBytes = size_t(128) * 1024 * 1024;
constexpr size_t kBufferPoolMaxPerKey = 8;
constexpr UINT kBufferPoolMaxBufferBytes = UINT(64) * 1024 * 1024;

uint64_t bufferPoolKey(int usage, UINT capacity) {
    return (static_cast<uint64_t>(static_cast<uint32_t>(usage)) << 32)
           | capacity;
}

// Buffers carrying lazily created readback (staging) or texel-emulation
// state are never pooled: those side resources must not survive a Java-side
// close. Also excludes anything currently mapped and any resource
// that actually lives in DYNAMIC storage (see the pooling note above).
bool bufferPoolEligible(const Buffer* buffer) {
    return buffer->device && buffer->buffer
           && buffer->capacity <= kBufferPoolMaxBufferBytes && !buffer->staging
           && !buffer->texelTexture && !buffer->texelSrv && !buffer->mapped
           && !buffer->dynamicStorage;
}

// Real teardown of a Buffer object (old destroyBuffer body).
void bufferPoolRelease(Buffer* buffer) {
    if (!buffer) {
        return;
    }
    buffer->texelSrv.Reset();
    buffer->texelTexture.Reset();
    buffer->staging.Reset();
    buffer->stagingCapacity = 0;
    buffer->upload.Reset();
    buffer->uploadCapacity = 0;
    buffer->buffer.Reset();
    delete buffer;
}

// Evicts the oldest pooled buffer (FIFO) and releases it for real.
void bufferPoolDestroyOldest(Device* device) {
    if (device->bufferPoolOrder.empty()) {
        return;
    }
    Buffer* oldest = device->bufferPoolOrder.front();
    device->bufferPoolOrder.pop_front();
    auto it = device->bufferPool.find(
        bufferPoolKey(oldest->usage, oldest->capacity));
    if (it != device->bufferPool.end()) {
        auto& entries = it->second;
        for (size_t i = 0; i < entries.size(); ++i) {
            if (entries[i] == oldest) {
                entries[i] = entries.back();
                entries.pop_back();
                break;
            }
        }
        if (entries.empty()) {
            device->bufferPool.erase(it);
        }
    }
    device->bufferPoolBytes -= oldest->capacity;
    bufferPoolRelease(oldest);
}

void bufferPoolPush(Device* device, Buffer* buffer) {
    // Reset per-use state; keep the ID3D11Buffer, the DYNAMIC upload ring
    // and the shadow allocation (assign() reuses its capacity).  writeEnd
    // is set by bufferPoolTake() when the buffer leaves the pool.
    buffer->version = 1;
    buffer->dirtyStart = Buffer::kNoDirty;
    buffer->dirtyEnd = 0;
    buffer->validEnd = 0;
    buffer->streamPromoted = false;
    buffer->dynamicStorage = false;
    // The allocation is kept for reuse, but whether the new owner needs a
    // shadow is decided by its usage (an on-demand readback may have created
    // one for a usage that normally has none).
    buffer->hasShadow = false;
    buffer->mapped = false;
    buffer->mappedWrite = false;
    buffer->mappedPtr = nullptr;
    buffer->mappedOffset = 0;
    buffer->mappedSize = 0;
    buffer->mappedShadowOnly = false;
    buffer->mappedViaShadow = false;
    buffer->mapSnapshotValid = false;
    buffer->mapSnapshot.clear();
    buffer->texelSrv.Reset();
    buffer->texelTexture.Reset();
    buffer->texelVersion = 0;
    buffer->texelSliceOffset = 0;
    buffer->texelSliceLength = 0;
    buffer->texelWidth = 0;
    buffer->texelHeight = 0;
    buffer->texelFormat = -1;
    buffer->texelScratch.clear();
    buffer->texelDirtyRanges.clear();
    buffer->texelDirtyOverflow = false;
    for (Buffer::TexelStagingSlot& slot : buffer->texelStaging) {
        slot.texture.Reset();
        slot.width = 0;
        slot.height = 0;
        slot.format = DXGI_FORMAT_UNKNOWN;
    }
    buffer->texelStagingNext = 0;
    buffer->closed = false;
    buffer->uploadScratch.clear();
    while (device->bufferPoolBytes + buffer->capacity > kBufferPoolMaxBytes
           && !device->bufferPoolOrder.empty()) {
        bufferPoolDestroyOldest(device);
    }
    auto& entries = device->bufferPool[bufferPoolKey(buffer->usage,
                                                     buffer->capacity)];
    if (entries.size() >= kBufferPoolMaxPerKey) {
        // Size class full: release this one immediately.
        bufferPoolRelease(buffer);
        return;
    }
    entries.push_back(buffer);
    device->bufferPoolOrder.push_back(buffer);
    device->bufferPoolBytes += buffer->capacity;
}

Buffer* bufferPoolTake(Device* device, int usage, UINT capacity) {
    const uint64_t key = bufferPoolKey(usage, capacity);
    auto it = device->bufferPool.find(key);
    if (it == device->bufferPool.end() || it->second.empty()) {
        return nullptr;
    }
    Buffer* buffer = it->second.back();
    it->second.pop_back();
    if (it->second.empty()) {
        device->bufferPool.erase(it);
    }
    // Remove from the eviction order (linear scan; the pool is small).
    for (auto entry = device->bufferPoolOrder.begin();
         entry != device->bufferPoolOrder.end(); ++entry) {
        if (*entry == buffer) {
            device->bufferPoolOrder.erase(entry);
            break;
        }
    }
    device->bufferPoolBytes -= buffer->capacity;
    // Pool entries are always DEFAULT storage (bufferPoolEligible excludes
    // DYNAMIC resources), but reset the semantic state explicitly so a future
    // storage mode cannot leak a stale flag into the new owner.
    buffer->dynamicStorage = false;
    buffer->mappedViaShadow = false;
    buffer->mapSnapshotValid = false;
    buffer->mapSnapshot.clear();
    // Inert for DEFAULT buffers (only the DYNAMIC write/map paths read
    // writeEnd), but it guarantees a WRITE_DISCARD first write if DYNAMIC
    // pooling is ever revisited: without it, a first write above offset 0
    // would append with WRITE_NO_OVERWRITE into the previous owner's
    // backing while its draws may still be in flight.
    buffer->writeEnd = buffer->capacity + 1;
    return buffer;
}

Buffer* createBuffer(
    Device* device,
    int usage,
    UINT size,
    const void* initialData,
    UINT initialSize,
    std::string& error) {
    if (!device || size == 0) {
        error = "createBuffer: invalid size";
        return nullptr;
    }

    const bool dynamic = device->dynamicStreamingEnabled && (usage & 2) != 0;
    const UINT alignment = (usage & kUsageUniform) ? 16u : 4u;
    const UINT capacity = (size + alignment - 1) & ~(alignment - 1);

    // Pooled reuse (see the buffer-pool comment above).  Only no-initial-data
    // requests qualify: the pool holds DEFAULT buffers only, and DEFAULT
    // initial uploads have no cheap replay, so they keep the CreateBuffer
    // path.
    const bool hasInit = initialData && initialSize > 0;
    Buffer* buffer = !hasInit ? bufferPoolTake(device, usage, capacity)
                              : nullptr;
    if (buffer) {
        buffer->size = size;
        buffer->validEnd = 0;
        buffer->streamPromoted = false;
        if (needsShadow(usage)) {
            buffer->hasShadow = true;
            buffer->shadow.assign(size, 0);
        }
        return buffer;
    }

    buffer = new Buffer();
    buffer->device = device;
    buffer->size = size;
    buffer->usage = usage;
    buffer->capacity = capacity;
    buffer->dynamicStorage = dynamic;
    buffer->validEnd = hasInit ? std::min<UINT>(initialSize, size) : 0;
    // Initial data is a write into the resource that a later draw may already
    // be reading.  Treat it as written for the append watermark so a smaller
    // follow-up write is never mistaken for an append.
    buffer->writeEnd = buffer->validEnd;

    D3D11_BUFFER_DESC desc{};
    desc.ByteWidth = capacity;
    desc.Usage = dynamic ? D3D11_USAGE_DYNAMIC : D3D11_USAGE_DEFAULT;
    desc.BindFlags = 0;
    if (usage & 32) {
        desc.BindFlags |= D3D11_BIND_VERTEX_BUFFER;
    }
    if (usage & 64) {
        desc.BindFlags |= D3D11_BIND_INDEX_BUFFER;
    }
    if (isDedicatedConstantBuffer(usage)) {
        desc.BindFlags |= D3D11_BIND_CONSTANT_BUFFER;
    }
    // USAGE_UNIFORM_TEXEL_BUFFER is emulated with a texture; no bind flag.
    desc.CPUAccessFlags = dynamic ? D3D11_CPU_ACCESS_WRITE : 0;

    D3D11_SUBRESOURCE_DATA init{};
    const D3D11_SUBRESOURCE_DATA* initPtr = nullptr;
    std::vector<uint8_t> padded;
    if (initialData && initialSize > 0) {
        if (initialSize >= capacity) {
            init.pSysMem = initialData;
        } else {
            padded.assign(capacity, 0);
            std::memcpy(padded.data(), initialData, initialSize);
            init.pSysMem = padded.data();
        }
        initPtr = &init;
    }

    // A typed buffer (D3D11 feature level 10.x has no Buffer<T>) only ever
    // lives in the CPU shadow; creating an unbound ID3D11Buffer would be
    // rejected by some drivers.  COPY/vertex/index/constant usage still needs
    // a real buffer, while USAGE_CPU_SHADOW alone stays shadow-only.
    const bool needsRealBuffer = (usage & (8 | 16 | 32 | 64 | 128)) != 0;
    if (needsRealBuffer) {
        const HRESULT hr = device->device->CreateBuffer(
            &desc, initPtr, buffer->buffer.GetAddressOf());
        if (FAILED(hr)) {
            noteDeviceFailure(device, "CreateBuffer", hr);
            error = "CreateBuffer failed: " + hresultToString(hr) +
                    deviceFailureSuffix(device);
            delete buffer;
            return nullptr;
        }
    }

    if (needsShadow(usage)) {
        buffer->hasShadow = true;
        buffer->shadow.assign(size, 0);
        if (initialData && initialSize > 0) {
            std::memcpy(buffer->shadow.data(), initialData,
                        std::min(initialSize, size));
        }
    }
    return buffer;
}

void destroyBuffer(Buffer* buffer) {
    if (!buffer) {
        return;
    }
    // A GL buffer name can be deleted while a pass still has it bound (the
    // compat layer keeps raw GL handles).  Drop every descriptor that points
    // at this allocation: the pass keeps a COM reference for the in-flight
    // draw, but no later draw may read the freed or recycled Buffer.
    for (RenderPass* pass : buffer->device->openPasses) {
        for (UINT slot = 0; slot < 16; ++slot) {
            if (pass->vertexBuffers[slot] == buffer) {
                pass->vertexBuffers[slot] = nullptr;
                pass->vertexBufferMask &= ~(1u << slot);
                pass->vertexBufferSizes[slot] = 0;
                pass->vertexBufferResources[slot].Reset();
                if (buffer->device && buffer->device->context) {
                    ID3D11Buffer* none = nullptr;
                    UINT zero = 0;
                    buffer->device->context->IASetVertexBuffers(
                        slot, 1, &none, &zero, &zero);
                }
            }
        }
        if (pass->indexBuffer == buffer) {
            pass->indexBuffer = nullptr;
            pass->indexBufferSize = 0;
            pass->indexBufferResource.Reset();
        }
    }
    buffer->closed = true;
    // Park reusable GPU-resident buffers in the device pool instead of
    // releasing them (see the buffer-pool comment above createBuffer).
    // Readback staging, texel emulation, oversized and mapped buffers take
    // the real teardown.
    if (bufferPoolEligible(buffer)) {
        bufferPoolPush(buffer->device, buffer);
        return;
    }
    bufferPoolRelease(buffer);
}

namespace {

// GL comparison functions (GL_NEVER .. GL_ALWAYS) to D3D11. 0 means the
// sampler is not a shadow/comparison sampler.
D3D11_COMPARISON_FUNC toComparisonFunc(int glCompare) {
    switch (glCompare) {
        case 0x0200: return D3D11_COMPARISON_NEVER;
        case 0x0201: return D3D11_COMPARISON_LESS;
        case 0x0202: return D3D11_COMPARISON_EQUAL;
        case 0x0203: return D3D11_COMPARISON_LESS_EQUAL;
        case 0x0204: return D3D11_COMPARISON_GREATER;
        case 0x0205: return D3D11_COMPARISON_NOT_EQUAL;
        case 0x0206: return D3D11_COMPARISON_GREATER_EQUAL;
        default: return D3D11_COMPARISON_ALWAYS;
    }
}

D3D11_TEXTURE_ADDRESS_MODE toAddressMode(int value) {
    switch (value) {
        case 1: return D3D11_TEXTURE_ADDRESS_WRAP;
        case 2: return D3D11_TEXTURE_ADDRESS_MIRROR;
        case 3: return D3D11_TEXTURE_ADDRESS_CLAMP;
        case 4: return D3D11_TEXTURE_ADDRESS_BORDER;
        case 5: return D3D11_TEXTURE_ADDRESS_MIRROR_ONCE;
        default: return D3D11_TEXTURE_ADDRESS_WRAP;
    }
}

}  // namespace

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
    std::string& error) {
    if (!device) {
        error = "createSampler: no device";
        return nullptr;
    }

    // The Java layer translates GL sampler state into the D3D11_FILTER base
    // value (min/mag/mip bits, or anisotropic).  Accept only the documented
    // filter values instead of letting an out-of-range cast fail opaquely.
    const bool anisotropic = filter == D3D11_FILTER_ANISOTROPIC;
    const bool basicFilter = filter >= 0 && filter <= 0x15
        && (filter & ~0x15) == 0;
    if (!anisotropic && !basicFilter) {
        error = "createSampler: invalid filter";
        return nullptr;
    }

    D3D11_SAMPLER_DESC desc{};
    desc.Filter = static_cast<D3D11_FILTER>(filter);
    desc.AddressU = toAddressMode(addressU);
    desc.AddressV = toAddressMode(addressV);
    desc.AddressW = toAddressMode(addressW);
    desc.MaxAnisotropy = anisotropic
        ? static_cast<UINT>(std::max(1, std::min(maxAnisotropy, 16)))
        : 1;
    const float biasClamped = std::max(-16.0f, std::min(mipLodBias, 15.99f));
    desc.MipLODBias = biasClamped;
    if (comparisonFunc != 0) {
        // Comparison sampling (GL sampler objects created with
        // GL_COMPARE_REF_TO_TEXTURE, used by shadow maps).  The
        // comparison filter variants are the normal filters with bit 0x80
        // set, so this keeps the requested min/mag/anisotropic mode.
        desc.Filter = static_cast<D3D11_FILTER>(desc.Filter | 0x80);
        desc.ComparisonFunc = toComparisonFunc(comparisonFunc);
    } else {
        desc.ComparisonFunc = D3D11_COMPARISON_ALWAYS;
    }
    desc.BorderColor[0] = borderR;
    desc.BorderColor[1] = borderG;
    desc.BorderColor[2] = borderB;
    desc.BorderColor[3] = borderA;
    const float minClamped = std::max(0.0f, minLod);
    const float maxClamped = std::max(minClamped, maxLod);
    desc.MinLOD = minClamped;
    desc.MaxLOD = maxClamped;
    // A zero MaxLOD means mip level 0 only.  With a linear mip filter the
    // hardware still performs the mip interpolation between LOD 0 and the
    // (unused) next level; the point-mip variants are bit-identical at a
    // single LOD and avoid that work.  This changes no sampled value because
    // both levels select level 0.
    if (maxClamped == 0.0f && comparisonFunc == 0) {
        switch (desc.Filter) {
            case D3D11_FILTER_MIN_MAG_MIP_LINEAR:
                desc.Filter = D3D11_FILTER_MIN_MAG_LINEAR_MIP_POINT;
                break;
            case D3D11_FILTER_MIN_MAG_POINT_MIP_LINEAR:
                desc.Filter = D3D11_FILTER_MIN_MAG_MIP_POINT;
                break;
            case D3D11_FILTER_MIN_POINT_MAG_MIP_LINEAR:
                desc.Filter = D3D11_FILTER_MIN_POINT_MAG_LINEAR_MIP_POINT;
                break;
            case D3D11_FILTER_MIN_LINEAR_MAG_POINT_MIP_LINEAR:
                desc.Filter = D3D11_FILTER_MIN_LINEAR_MAG_MIP_POINT;
                break;
            default:
                break;
        }
    }

    Sampler* sampler = new Sampler();
    sampler->device = device;
    const HRESULT hr = device->device->CreateSamplerState(
        &desc, sampler->sampler.GetAddressOf());
    if (FAILED(hr)) {
        error = "CreateSamplerState failed: " + hresultToString(hr);
        delete sampler;
        return nullptr;
    }
    return sampler;
}

void destroySampler(Sampler* sampler) {
    if (!sampler) {
        return;
    }
    sampler->sampler.Reset();
    delete sampler;
}

std::string describeTextureView(TextureView* view) {
    if (!view || !view->srv) {
        return "view=none";
    }
    D3D11_SHADER_RESOURCE_VIEW_DESC desc{};
    view->srv->GetDesc(&desc);
    unsigned mostDetailed = 0;
    unsigned viewMips = 0;
    switch (desc.ViewDimension) {
        case D3D11_SRV_DIMENSION_TEXTURE2D:
        case D3D11_SRV_DIMENSION_TEXTURE2DARRAY:
            mostDetailed = desc.Texture2D.MostDetailedMip;
            viewMips = desc.Texture2D.MipLevels;
            break;
        case D3D11_SRV_DIMENSION_TEXTURECUBE:
            mostDetailed = desc.TextureCube.MostDetailedMip;
            viewMips = desc.TextureCube.MipLevels;
            break;
        case D3D11_SRV_DIMENSION_BUFFER:
            mostDetailed = desc.Buffer.FirstElement;
            viewMips = desc.Buffer.NumElements;
            break;
        default:
            break;
    }
    char text[320];
    std::snprintf(
        text, sizeof(text),
        "view=fmt%d dim%d mip%u+%u tex=%ux%u/%u requested=%u+%u",
        static_cast<int>(desc.Format),
        static_cast<int>(desc.ViewDimension),
        mostDetailed,
        viewMips,
        view->texture ? view->texture->width : 0,
        view->texture ? view->texture->height : 0,
        view->texture ? view->texture->mipLevels : 0,
        view->baseMip,
        view->mipLevels);
    return text;
}

std::string describeSampler(Sampler* sampler) {
    if (!sampler || !sampler->sampler) {
        return "sampler=none";
    }
    D3D11_SAMPLER_DESC desc{};
    sampler->sampler->GetDesc(&desc);
    char text[512];
    std::snprintf(
        text, sizeof(text),
        "sampler=filter0x%x addr%d/%d/%d lodBias%.3f min%.3f max%.3f cmp%d cf%d aniso%u "
        "border%.3f/%.3f/%.3f/%.3f",
        static_cast<unsigned>(desc.Filter),
        static_cast<int>(desc.AddressU),
        static_cast<int>(desc.AddressV),
        static_cast<int>(desc.AddressW),
        static_cast<double>(desc.MipLODBias),
        static_cast<double>(desc.MinLOD),
        static_cast<double>(desc.MaxLOD),
        static_cast<int>(desc.ComparisonFunc),
        (static_cast<unsigned>(desc.Filter) & 0x80u) ? 1 : 0,
        desc.MaxAnisotropy,
        static_cast<double>(desc.BorderColor[0]),
        static_cast<double>(desc.BorderColor[1]),
        static_cast<double>(desc.BorderColor[2]),
        static_cast<double>(desc.BorderColor[3]));
    return text;
}

// ---------------------------------------------------------------------------
// Commands
// ---------------------------------------------------------------------------
namespace {

// Ensures the buffer's staging resource covers at least `needed` bytes.  It
// grows geometrically so a sequence of increasing partial-write spans does not
// recreate the resource on every call.
bool ensureStagingBuffer(Buffer* buffer, UINT needed, std::string& error) {
    if (buffer->staging && buffer->stagingCapacity >= needed) {
        return true;
    }
    UINT capacity = buffer->stagingCapacity > 0 ? buffer->stagingCapacity : needed;
    // The doubling must not wrap UINT on absurd sizes; bail out with an error
    // instead of looping forever or creating a truncated buffer.
    while (capacity < needed && capacity <= 0x7FFFFFFFu) {
        capacity *= 2;
    }
    if (capacity < needed) {
        error = "CreateBuffer(staging) refused: " + std::to_string(needed)
                + " bytes exceeds the maximum buffer size";
        return false;
    }
    D3D11_BUFFER_DESC desc{};
    desc.ByteWidth = capacity;
    desc.Usage = D3D11_USAGE_STAGING;
    desc.BindFlags = 0;
    desc.CPUAccessFlags = D3D11_CPU_ACCESS_READ | D3D11_CPU_ACCESS_WRITE;
    ComPtr<ID3D11Buffer> next;
    const HRESULT hr = buffer->device->device->CreateBuffer(
        &desc, nullptr, next.GetAddressOf());
    if (FAILED(hr)) {
        error = "CreateBuffer(staging) failed: " + hresultToString(hr);
        return false;
    }
    buffer->staging = std::move(next);
    buffer->stagingCapacity = capacity;
    return true;
}

// Ensures the discard-mapped upload scratch covers at least `needed` bytes.
// It is a DYNAMIC resource written at offset 0 and copied out immediately; a
// WRITE_DISCARD map renames the backing instead of waiting for earlier copies
// to finish reading it.  STAGING storage would serialize every upload against
// the GPU queue, which is exactly the stall this scratch removes.
bool ensureUploadBuffer(Buffer* buffer, UINT needed, std::string& error) {
    if (buffer->upload && buffer->uploadCapacity >= needed) {
        return true;
    }
    UINT capacity = buffer->uploadCapacity > 0 ? buffer->uploadCapacity : needed;
    while (capacity < needed && capacity <= 0x7FFFFFFFu) {
        capacity *= 2;
    }
    if (capacity < needed) {
        error = "CreateBuffer(upload) refused: " + std::to_string(needed)
                + " bytes exceeds the maximum buffer size";
        return false;
    }
    D3D11_BUFFER_DESC desc{};
    desc.ByteWidth = capacity;
    desc.Usage = D3D11_USAGE_DYNAMIC;
    // D3D11 rejects a DYNAMIC buffer with no bind flag ("must have at least
    // one BindFlags bit set").  The scratch is only ever a copy source and is
    // never bound, so the cheapest legal binding is enough.
    desc.BindFlags = D3D11_BIND_INDEX_BUFFER;
    desc.CPUAccessFlags = D3D11_CPU_ACCESS_WRITE;
    ComPtr<ID3D11Buffer> next;
    const HRESULT hr = buffer->device->device->CreateBuffer(
        &desc, nullptr, next.GetAddressOf());
    if (FAILED(hr)) {
        error = "CreateBuffer(upload) failed: " + hresultToString(hr);
        return false;
    }
    buffer->upload = std::move(next);
    buffer->uploadCapacity = capacity;
    return true;
}

// Copies [0, capacity) between a buffer and its staging resource.
// CopyResource requires identical byte widths; the staging resource is grown
// by doubling and shared with range writes, so it is usually larger than the
// buffer.  A byte box copies the whole allocation instead.  Buffer copy boxes
// must be 4-byte aligned, and capacity (unlike the logical size) always is.
void copyBufferToStaging(Buffer* buffer, bool toStaging) {
    ID3D11DeviceContext* context = buffer->device->context.Get();
    D3D11_BOX box{};
    box.left = 0;
    box.right = buffer->capacity;
    box.top = 0;
    box.bottom = 1;
    box.front = 0;
    box.back = 1;
    if (toStaging) {
        context->CopySubresourceRegion(
            buffer->staging.Get(), 0, 0, 0, 0, buffer->buffer.Get(), 0, &box);
    } else {
        context->CopySubresourceRegion(
            buffer->buffer.Get(), 0, 0, 0, 0, buffer->staging.Get(), 0, &box);
    }
}

// Writes [offset, offset+size) into a DEFAULT buffer through a staging
// resource and CopySubresourceRegion.  A byte box on UpdateSubresource makes
// the runtime copy-on-write the entire resource: a software rasterizer can
// rebuild a multi-megabyte arena for every small range, which dominated the
// measured render-thread time.  A staging region copy touches only the
// requested bytes.
//
// The staging resource is addressed from offset 0 and sized to the aligned
// span, not to the whole destination: a 512-byte update to a 16 MiB arena
// needs a 512-byte staging buffer, and the Map below never walks megabytes of
// untouched bytes.
//
// Buffer copy boxes are expressed in bytes and must be 4-byte aligned.  An
// unaligned request first pulls the enclosing aligned range out of the
// destination so the untouched neighbours round-trip unchanged.
bool writeBufferRangeViaStaging(
    Buffer* buffer, UINT offset, const void* data, UINT size,
    std::string& error) {
    if (size == 0) {
        return true;
    }
    if (!buffer->buffer) {
        return true;
    }
    if (offset > buffer->capacity || size > buffer->capacity - offset) {
        error = "writeBufferRangeViaStaging: range exceeds the D3D11 buffer";
        return false;
    }
    const UINT start = offset & ~3u;
    UINT end = (offset + size + 3u) & ~3u;
    if (end > buffer->capacity) {
        end = buffer->capacity;  // capacity is 4-byte aligned
    }
    if (end < offset + size) {
        end = offset + size;  // cannot happen; keep the range covered
    }
    const UINT span = end - start;
    ID3D11DeviceContext* context = buffer->device->context.Get();

    // An aligned request overwrites the whole span, so the destination bytes
    // need not be preserved.  Upload through the discard-mapped scratch: a
    // Map(WRITE_DISCARD) rename never waits for earlier copies out of the
    // scratch, while a staging Map(WRITE) does.
    if (start == offset && end == offset + size) {
        if (!ensureUploadBuffer(buffer, span, error)) {
            return false;
        }
        D3D11_MAPPED_SUBRESOURCE mapped{};
        const HRESULT hr = context->Map(
            buffer->upload.Get(), 0, D3D11_MAP_WRITE_DISCARD, 0, &mapped);
        if (FAILED(hr)) {
            noteDeviceFailure(buffer->device, "Map(upload scratch)", hr);
            error = "Map(upload scratch) failed: " + hresultToString(hr) +
                    deviceFailureSuffix(buffer->device);
            return false;
        }
        std::memcpy(static_cast<uint8_t*>(mapped.pData), data, size);
        context->Unmap(buffer->upload.Get(), 0);
        g_bufferWriteStats.scratchWrites.fetch_add(
            1, std::memory_order_relaxed);

        D3D11_BOX sourceBox{};
        sourceBox.left = 0;
        sourceBox.right = span;
        sourceBox.top = 0;
        sourceBox.bottom = 1;
        sourceBox.front = 0;
        sourceBox.back = 1;
        context->CopySubresourceRegion(
            buffer->buffer.Get(), 0, start, 0, 0,
            buffer->upload.Get(), 0, &sourceBox);
        return true;
    }

    // Unaligned: pull the enclosing aligned span out of the destination so
    // the untouched neighbour bytes round-trip unchanged.  This needs a
    // read-modify-write, so it keeps the staging resource.
    if (!ensureStagingBuffer(buffer, span, error)) {
        return false;
    }

    D3D11_BOX destinationBox{};
    destinationBox.left = start;
    destinationBox.right = end;
    destinationBox.top = 0;
    destinationBox.bottom = 1;
    destinationBox.front = 0;
    destinationBox.back = 1;
    context->CopySubresourceRegion(
        buffer->staging.Get(), 0, 0, 0, 0,
        buffer->buffer.Get(), 0, &destinationBox);

    D3D11_MAPPED_SUBRESOURCE mapped{};
    const HRESULT hr = context->Map(
        buffer->staging.Get(), 0, D3D11_MAP_WRITE, 0, &mapped);
    if (FAILED(hr)) {
        noteDeviceFailure(buffer->device, "Map(staging write)", hr);
        error = "Map(staging write) failed: " + hresultToString(hr) +
                deviceFailureSuffix(buffer->device);
        return false;
    }
    std::memcpy(
        static_cast<uint8_t*>(mapped.pData) + (offset - start), data, size);
    context->Unmap(buffer->staging.Get(), 0);

    D3D11_BOX sourceBox{};
    sourceBox.left = 0;
    sourceBox.right = span;
    sourceBox.top = 0;
    sourceBox.bottom = 1;
    sourceBox.front = 0;
    sourceBox.back = 1;
    context->CopySubresourceRegion(
        buffer->buffer.Get(), 0, start, 0, 0,
        buffer->staging.Get(), 0, &sourceBox);
    return true;
}

void markTexelDirtyRange(Buffer* buffer, UINT offset, UINT size);

bool readBackBuffer(Buffer* buffer, std::string& error) {
    if (!buffer->buffer) {
        return true;
    }
    if (buffer->mapped) {
        // A live mapping always carries a mapping pointer (mapBuffer
        // publishes mapped and mappedPtr together).  Refuse an inconsistent
        // half-initialized mapping instead of trying to flush it.
        if (!buffer->mappedPtr) {
            error = "readBackBuffer: mapped buffer has no mapping pointer";
            return false;
        }
        // A mapped D3D11 resource cannot be a copy source.  Publish pending
        // mapped writes into the shadow and materialize the mapped range from
        // mapped memory instead of trying to read the resource back.
        if (buffer->mappedWrite && buffer->mappedAutoFlush
            && buffer->mappedSize > 0) {
            bool changed = false;
            if (!flushMappedBuffer(
                    buffer, 0, buffer->mappedSize, &changed, error)) {
                return false;
            }
        }
        const bool shadowReplaced =
            !buffer->hasShadow || buffer->shadow.size() != buffer->size;
        if (shadowReplaced) {
            buffer->shadow.assign(buffer->size, 0);
        }
        bool copiedFromMapped = false;
        if (buffer->mappedPtr && buffer->mappedSize > 0) {
            const uint8_t* mapped =
                static_cast<const uint8_t*>(buffer->mappedPtr)
                + buffer->mappedOffset;
            if (mapped != buffer->shadow.data() + buffer->mappedOffset) {
                std::memcpy(
                    buffer->shadow.data() + buffer->mappedOffset, mapped,
                    std::min<UINT>(
                        buffer->mappedSize,
                        buffer->shadow.size() - buffer->mappedOffset));
                copiedFromMapped = true;
            }
        }
        buffer->hasShadow = true;
        // Keep incremental texel tracking consistent with the shadow update:
        // a wholesale replacement invalidates every range, while bytes
        // copied from a mapping that does not alias the shadow (for example
        // when the shadow only now exists) must still be marked dirty.
        if (buffer->texelTexture) {
            if (shadowReplaced) {
                buffer->texelDirtyRanges.clear();
                buffer->texelDirtyOverflow = true;
            } else if (copiedFromMapped && buffer->mappedSize > 0) {
                markTexelDirtyRange(
                    buffer, buffer->mappedOffset, buffer->mappedSize);
            }
        }
        return true;
    }
    g_bufferWriteStats.readbacks.fetch_add(1, std::memory_order_relaxed);
    if (buffer->hasShadow && buffer->dirtyStart != Buffer::kNoDirty
        && buffer->shadow.size() == buffer->size) {
        // The CPU shadow is authoritative and holds bytes that have not been
        // pushed to the device yet; reading the GPU copy back would discard
        // them.
        return true;
    }
    if (!ensureStagingBuffer(buffer, buffer->capacity, error)) {
        return false;
    }
    if (buffer->shadow.size() != buffer->size) {
        buffer->shadow.assign(buffer->size, 0);
    }
    ID3D11DeviceContext* context = buffer->device->context.Get();
    copyBufferToStaging(buffer, true);
    D3D11_MAPPED_SUBRESOURCE mapped{};
    HRESULT hr = context->Map(
        buffer->staging.Get(), 0, D3D11_MAP_READ, 0, &mapped);
    if (FAILED(hr)) {
        noteDeviceFailure(buffer->device, "Map(readback)", hr);
        error = "Map(readback) failed: " + hresultToString(hr) +
                deviceFailureSuffix(buffer->device);
        return false;
    }
    std::memcpy(buffer->shadow.data(), mapped.pData, buffer->size);
    context->Unmap(buffer->staging.Get(), 0);
    // Only claim a usable mirror once the copy actually succeeded.
    buffer->hasShadow = true;
    // The mirror was replaced wholesale, so per-range texel tracking no longer
    // describes what the texel texture is missing.
    buffer->texelDirtyRanges.clear();
    buffer->texelDirtyOverflow = true;
    return true;
}

// D3D11 DYNAMIC storage only supports WRITE_DISCARD and WRITE_NO_OVERWRITE.
// A plain D3D11_MAP_WRITE -- the GL idiom for "replace this range and keep
// the rest" -- is invalid on a DYNAMIC resource and returns E_INVALIDARG.
// Untouched bytes are therefore preserved by renaming with DISCARD and
// copying the still-live ranges back from the CPU shadow.
//
// NO_OVERWRITE is only safe at or beyond writeEnd: below that watermark an
// earlier draw may still read the bytes being replaced.  Dynamic constant
// buffers cannot use NO_OVERWRITE on feature level 11.0 drivers, so they
// always take the DISCARD path.
bool chooseDynamicMap(
    Buffer* buffer,
    UINT offset,
    UINT size,
    UINT priorValidEnd,
    D3D11_MAP& mapType,
    bool& restoreDefined,
    std::string& error) {
    const bool whole = offset == 0 && size == buffer->size;
    const bool pooledFirstUse = buffer->writeEnd > buffer->capacity;
    // DISCARD drops everything outside [offset, offset+size).  That is only
    // invisible when the write replaces every defined byte.
    const bool coversDefined = offset == 0 && size >= priorValidEnd;
    const bool appendOnly = offset >= buffer->writeEnd;
    const bool canRestore = buffer->hasShadow
        && buffer->shadow.size() >= buffer->size;

    if (whole || pooledFirstUse || coversDefined) {
        mapType = D3D11_MAP_WRITE_DISCARD;
        restoreDefined = false;
        return true;
    }
    if (appendOnly && !isDedicatedConstantBuffer(buffer->usage)) {
        mapType = D3D11_MAP_WRITE_NO_OVERWRITE;
        restoreDefined = false;
        return true;
    }
    if (!canRestore && !readBackBuffer(buffer, error)) {
        return false;
    }
    mapType = D3D11_MAP_WRITE_DISCARD;
    restoreDefined = true;
    return true;
}

// Attached to Map failures so a single log line identifies the resource
// state that produced E_INVALIDARG without another diagnostic round.
std::string dynamicMapErrorContext(
    const Buffer* buffer, D3D11_MAP mapType, UINT offset, UINT size) {
    D3D11_BUFFER_DESC desc{};
    if (buffer && buffer->buffer) {
        buffer->buffer->GetDesc(&desc);
    }
    char text[320];
    std::snprintf(
        text, sizeof(text),
        " [offset=%u size=%u map=%d desc{bytes=%u usage=%d bind=0x%x "
        "cpu=0x%x} stream=%d valid=%u writeEnd=%u]",
        offset, size, static_cast<int>(mapType), desc.ByteWidth,
        static_cast<int>(desc.Usage), desc.BindFlags, desc.CPUAccessFlags,
        buffer && buffer->streamPromoted ? 1 : 0,
        buffer ? buffer->validEnd : 0, buffer ? buffer->writeEnd : 0);
    return text;
}

// ---------------------------------------------------------------------------
// Buffer binding classes
//
// GL buffer objects are target-agnostic: glBindBuffer(GL_ARRAY_BUFFER, id) and
// glBindBuffer(GL_ELEMENT_ARRAY_BUFFER, id) are independent bindings of the
// same storage, so a mod may allocate through one target and draw through the
// other: a shared quad index buffer can be allocated through GL_ARRAY_BUFFER
// and then bound as the element array buffer.  D3D11
// bind flags, in contrast, are fixed when the resource is created, and binding
// a buffer to a slot whose flag is missing is invalid usage that WARP answers
// with DXGI_ERROR_DRIVER_INTERNAL_ERROR (the device is then removed).
//
// Every GL buffer is therefore created with both geometry bind flags, and a
// buffer that still lacks one (an engine buffer created with a single usage
// bit, or storage allocated through GL_UNIFORM_BUFFER) is upgraded before it
// is bound.
// ---------------------------------------------------------------------------
namespace {

bool createGeometryResource(
    Buffer* buffer, ComPtr<ID3D11Buffer>& out, std::string& error,
    bool includeInitialData = true) {
    const bool dynamic =
        buffer->device->dynamicStreamingEnabled && (buffer->usage & 2) != 0;
    const UINT alignment = (buffer->usage & kUsageUniform) ? 16u : 4u;
    const UINT capacity = (buffer->size + alignment - 1) & ~(alignment - 1);

    D3D11_BUFFER_DESC desc{};
    desc.ByteWidth = capacity;
    desc.Usage = dynamic ? D3D11_USAGE_DYNAMIC : D3D11_USAGE_DEFAULT;
    desc.BindFlags = 0;
    if (buffer->usage & kUsageVertex) {
        desc.BindFlags |= D3D11_BIND_VERTEX_BUFFER;
    }
    if (buffer->usage & kUsageIndex) {
        desc.BindFlags |= D3D11_BIND_INDEX_BUFFER;
    }
    if (isDedicatedConstantBuffer(buffer->usage)) {
        desc.BindFlags |= D3D11_BIND_CONSTANT_BUFFER;
    }
    desc.CPUAccessFlags = dynamic ? D3D11_CPU_ACCESS_WRITE : 0;

    D3D11_SUBRESOURCE_DATA init{};
    const D3D11_SUBRESOURCE_DATA* initPtr = nullptr;
    std::vector<uint8_t> padded;
    if (includeInitialData && buffer->hasShadow && !buffer->shadow.empty()) {
        if (buffer->shadow.size() >= capacity) {
            init.pSysMem = buffer->shadow.data();
        } else {
            padded.assign(capacity, 0);
            std::memcpy(padded.data(), buffer->shadow.data(),
                        buffer->shadow.size());
            init.pSysMem = padded.data();
        }
        initPtr = &init;
    }

    const HRESULT hr = buffer->device->device->CreateBuffer(
        &desc, initPtr, out.GetAddressOf());
    if (FAILED(hr)) {
        noteDeviceFailure(buffer->device, "CreateBuffer(geometry)", hr);
        error = "CreateBuffer(geometry) failed: " + hresultToString(hr) +
                deviceFailureSuffix(buffer->device);
        return false;
    }
    if (initPtr && buffer->shadow.size() >= buffer->size) {
        // The new backing was seeded with every defined byte from the CPU
        // shadow, so every deferred shadow write is now present on the device
        // too.
        buffer->dirtyStart = Buffer::kNoDirty;
        buffer->dirtyEnd = 0;
    }
    buffer->capacity = capacity;
    buffer->dynamicStorage = dynamic;
    // A replacement resource was seeded with every defined byte (or is about
    // to be filled by a DISCARD write), so the whole valid extent is live in
    // the new backing.
    buffer->writeEnd = buffer->validEnd;
    return true;
}

// Keeps every open pass' cached COM reference in sync with a buffer whose
// backing resource was just replaced (bind-flag upgrade or streaming
// promotion).  A pass may have been bound before the replacement and would
// otherwise keep drawing from the old allocation.
void rebindOpenPasses(Buffer* buffer) {
    if (!buffer || !buffer->device) {
        return;
    }
    for (RenderPass* pass : buffer->device->openPasses) {
        for (UINT slot = 0; slot < 16; ++slot) {
            if (pass->vertexBuffers[slot] == buffer) {
                pass->vertexBufferResources[slot] = buffer->buffer;
            }
        }
        if (pass->indexBuffer == buffer) {
            pass->indexBufferResource = buffer->buffer;
        }
    }
}

// The engine's immediate vertex/index buffers are allocated once at their
// high-watermark size and then rewritten from offset 0 for every draw batch.
// They are created as DEFAULT/COPY_DST storage, so each upload used to bounce
// through a staging buffer and CopySubresourceRegion.  A front write is the
// signature of that reuse pattern: promote the resource to DYNAMIC and let
// the write paths map it directly.  The predicate is narrow so a static arena
// filled by offset appends keeps its copy-friendly DEFAULT storage.
bool shouldPromoteStreamingBuffer(
    const Buffer* buffer, UINT offset, UINT size) {
    return buffer && buffer->device && buffer->device->dynamicStreamingEnabled
        && buffer->buffer && !buffer->closed && !buffer->mapped
        && !buffer->streamPromoted && !buffer->hasShadow
        && offset == 0 && size > 0 && size < buffer->size
        && (buffer->usage & (kUsageVertex | kUsageIndex)) != 0
        && (buffer->usage & 8) != 0       // COPY_DST
        && (buffer->usage & 2) == 0       // not already DYNAMIC
        && !isDedicatedConstantBuffer(buffer->usage);
}

// Replaces the DEFAULT resource with a DYNAMIC one of the same size.  When the
// caller may still read bytes past the write that triggered the promotion,
// the old contents are read back once and kept as a CPU shadow: the dynamic
// path renames with DISCARD and restores the untouched range, because D3D11
// has no preserving write map for DYNAMIC storage.
bool promoteStreamingBuffer(
    Buffer* buffer, UINT priorValidEnd, UINT writeSize, std::string& error) {
    if (!buffer || !buffer->buffer || buffer->streamPromoted) {
        return true;
    }
    const bool preserve = priorValidEnd > 0 && writeSize < priorValidEnd;
    if (preserve && !readBackBuffer(buffer, error)) {
        return false;
    }
    const int previousUsage = buffer->usage;
    buffer->usage |= 2;  // USAGE_MAP_WRITE
    ComPtr<ID3D11Buffer> replacement;
    // The triggering write either covers the whole valid extent or the shadow
    // above restores it after the DISCARD map, so a second seed copy at
    // creation would be pure overhead.
    if (!createGeometryResource(buffer, replacement, error, false)) {
        buffer->usage = previousUsage;
        if (preserve) {
            // The readback predates the current write and must not be used as
            // a DEFAULT shadow without it.
            buffer->hasShadow = false;
            buffer->shadow.clear();
            buffer->shadow.shrink_to_fit();
        }
        return false;
    }
    buffer->buffer = std::move(replacement);
    buffer->streamPromoted = true;
    g_bufferWriteStats.promotions.fetch_add(1, std::memory_order_relaxed);
    rebindOpenPasses(buffer);
    return true;
}

}  // namespace

bool ensureBufferBindFlags(Buffer* buffer, int required, std::string& error) {
    if (!buffer) {
        error = "ensureBufferBindFlags: no buffer";
        return false;
    }
    if ((buffer->usage & required) == required && buffer->buffer) {
        return true;
    }
    if (isDedicatedConstantBuffer(buffer->usage)) {
        // D3D11_BIND_CONSTANT_BUFFER is an exclusive class; the resource
        // cannot also become a vertex or index buffer.
        error = "dedicated constant buffer cannot be bound as geometry";
        return false;
    }
    if (!buffer->buffer) {
        // A uniform-only CPU shadow has no device storage to bind.  Create the
        // geometry resource from the shadow, which holds every write.
        if (!buffer->hasShadow) {
            error = "buffer has no device storage or shadow";
            return false;
        }
        buffer->usage |= required;
        ComPtr<ID3D11Buffer> created;
        if (!createGeometryResource(buffer, created, error)) {
            buffer->usage &= ~required;
            return false;
        }
        buffer->buffer = std::move(created);
        return true;
    }
    if (buffer->mapped) {
        error = "buffer is mapped";
        return false;
    }

    // Snapshot the contents through the CPU shadow (read back once when the
    // buffer was never shadowed) so the recreated resource is identical.
    if (!buffer->hasShadow || buffer->shadow.size() < buffer->size) {
        if (!readBackBuffer(buffer, error)) {
            return false;
        }
    }
    const int previousUsage = buffer->usage;
    buffer->usage |= required;
    ComPtr<ID3D11Buffer> replacement;
    if (!createGeometryResource(buffer, replacement, error)) {
        buffer->usage = previousUsage;
        return false;
    }
    buffer->buffer = std::move(replacement);
    // The shadow was just materialized to seed the replacement; keeping it
    // lets later partial DYNAMIC updates restore their untouched range
    // without another GPU readback.
    rebindOpenPasses(buffer);
    return true;
}

// Pushes the shadow bytes that changed since the last GPU push into a DEFAULT
// buffer.  Only the dirty range is uploaded (a whole-buffer push still uses one
// reusable scratch instead of allocating and zeroing a vector per write).
// Full-subresource upload through D3D11.1 when available.  D3D11_COPY_DISCARD
// tells the driver that the previous contents are irrelevant, so it can skip
// the internal copy-on-write/rename work of a plain UpdateSubresource for a
// complete overwrite (uploads, regenerated atlases, ring-buffer sections).
// The flag only exists for feature level 11.0+ and is only valid without a
// destination box, so every other case keeps the legacy call.
void updateFullSubresource(
    Device* device,
    ID3D11Resource* resource,
    UINT subresource,
    const void* data,
    UINT rowPitch,
    UINT depthPitch) {
    if (device->context1 && device->featureLevel >= D3D_FEATURE_LEVEL_11_0) {
        device->context1->UpdateSubresource1(
            resource, subresource, nullptr, data, rowPitch, depthPitch,
            D3D11_COPY_DISCARD);
        return;
    }
    device->context->UpdateSubresource(
        resource, subresource, nullptr, data, rowPitch, depthPitch);
}

bool updateDefaultBufferFromShadow(Buffer* buffer, std::string& error) {
    if (!buffer->buffer) {
        return true;
    }
    if (buffer->dirtyStart == Buffer::kNoDirty) {
        return true;  // GPU copy is already current
    }
    const UINT dirtyEnd = std::min<UINT>(
        std::max<UINT>(buffer->dirtyEnd, buffer->dirtyStart), buffer->size);
    if (dirtyEnd <= buffer->dirtyStart) {
        buffer->dirtyStart = Buffer::kNoDirty;
        buffer->dirtyEnd = 0;
        return true;
    }
    // D3D11 buffer copy boxes are expressed in 4-byte units.  Round the dirty
    // interval out to 4-byte boundaries from the shadow mirror; the shadow
    // holds the full logical image, so the aligned path avoids the
    // destination read-modify-write in writeBufferRangeViaStaging().
    const UINT copyStart = buffer->dirtyStart & ~3u;
    UINT copyEnd = (dirtyEnd + 3u) & ~3u;
    if (copyEnd < dirtyEnd) {
        copyEnd = buffer->capacity;
    }
    copyEnd = std::min<UINT>(copyEnd, buffer->capacity);
    if (copyEnd <= copyStart) {
        buffer->dirtyStart = Buffer::kNoDirty;
        buffer->dirtyEnd = 0;
        return true;
    }

    // Dedicated constant buffers never need this GPU copy at all:
    // passSetUniform() reads the CPU shadow and writes the pipeline's own
    // DYNAMIC constant buffer, and every other reader (copyBufferToBuffer,
    // mapBuffer(read), the texel texture) reads the shadow too.  Mixed
    // vertex/index + uniform storage is not in this class: its GPU resource
    // still feeds draws, so it must keep the normal shadow push.
    if (isDedicatedConstantBuffer(buffer->usage)) {
        buffer->dirtyStart = Buffer::kNoDirty;
        buffer->dirtyEnd = 0;
        return true;
    }

    const uint8_t* source = buffer->shadow.data() + copyStart;
    std::vector<uint8_t>* staged = nullptr;
    if (copyEnd > buffer->shadow.size()) {
        // The aligned tail includes padding bytes past the logical size.
        // Preserve the available shadow bytes and zero the padding in the
        // reusable upload scratch.
        std::vector<uint8_t>& scratch = buffer->uploadScratch;
        const UINT span = copyEnd - copyStart;
        if (scratch.size() < span) {
            scratch.resize(span);
        }
        const size_t valid = copyStart < buffer->shadow.size()
            ? std::min<size_t>(span, buffer->shadow.size() - copyStart)
            : 0;
        if (valid > 0) {
            std::memcpy(scratch.data(), buffer->shadow.data() + copyStart, valid);
        }
        if (valid < span) {
            std::memset(scratch.data() + valid, 0, span - valid);
        }
        source = scratch.data();
        staged = &scratch;
    }
    (void)staged;
    bool ok;
    if (copyStart == 0 && copyEnd >= buffer->capacity) {
        // Whole-resource push: UpdateSubresource needs the padded capacity.
        updateFullSubresource(
            buffer->device, buffer->buffer.Get(), 0, source, 0, 0);
        ok = true;
    } else {
        // Partial push: stage the aligned dirty range and region-copy it in.
        // Never hand D3D11 a byte box on a large resource (see
        // writeBufferRangeViaStaging).
        ok = writeBufferRangeViaStaging(
            buffer, copyStart, source, copyEnd - copyStart, error);
    }
    if (ok) {
        buffer->dirtyStart = Buffer::kNoDirty;
        buffer->dirtyEnd = 0;
    }
    return ok;
}

// Deferred shadow writes for a DYNAMIC resource are rare (a texture readback
// into a promoted buffer).  A DISCARD map renames the backing, so the whole
// defined prefix is restored from the CPU shadow in the same Map/Unmap.
bool syncDynamicBufferShadow(Buffer* buffer, std::string& error) {
    const UINT defined = std::min<UINT>(
        std::max<UINT>(buffer->validEnd, buffer->dirtyEnd), buffer->size);
    if (buffer->shadow.size() < defined) {
        error = "syncDynamicBuffer: shadow is smaller than defined range";
        return false;
    }
    D3D11_MAPPED_SUBRESOURCE mapped{};
    const HRESULT hr = buffer->device->context->Map(
        buffer->buffer.Get(), 0, D3D11_MAP_WRITE_DISCARD, 0, &mapped);
    if (FAILED(hr)) {
        noteDeviceFailure(buffer->device, "Map(dynamic shadow sync)", hr);
        error = "Map(dynamic shadow sync) failed: " + hresultToString(hr) +
                deviceFailureSuffix(buffer->device) +
                dynamicMapErrorContext(
                    buffer, D3D11_MAP_WRITE_DISCARD, 0, defined);
        return false;
    }
    if (defined > 0) {
        std::memcpy(mapped.pData, buffer->shadow.data(), defined);
    }
    buffer->device->context->Unmap(buffer->buffer.Get(), 0);
    buffer->validEnd = std::max(buffer->validEnd, defined);
    buffer->writeEnd = buffer->validEnd;
    buffer->dirtyStart = Buffer::kNoDirty;
    buffer->dirtyEnd = 0;
    return true;
}

// Brings deferred shadow writes up to date in the device resource before a
// draw or GPU copy reads it.  CPU-side consumers (uniform upload, texel
// texture emulation, mapped reads, copy sources) read the shadow directly and
// never call this.
bool makeBufferGpuCurrent(Buffer* buffer, std::string& error) {
    if (!buffer || buffer->closed || !buffer->buffer) {
        return true;
    }
    if (buffer->dirtyStart == Buffer::kNoDirty) {
        return true;
    }
    if (isDedicatedConstantBuffer(buffer->usage)) {
        buffer->dirtyStart = Buffer::kNoDirty;
        buffer->dirtyEnd = 0;
        return true;
    }
    if (buffer->dynamicStorage) {
        // A live direct D3D11 write map owns the resource until Unmap; its
        // writes and the shadow stay in step through the mapping snapshot.
        if (buffer->mapped && !buffer->mappedViaShadow) {
            return true;
        }
        const UINT start = buffer->dirtyStart;
        const UINT end = std::min<UINT>(
            std::max<UINT>(buffer->dirtyEnd, start), buffer->size);
        if (end <= start) {
            buffer->dirtyStart = Buffer::kNoDirty;
            buffer->dirtyEnd = 0;
            return true;
        }
        return syncDynamicBufferShadow(buffer, error);
    }
    return updateDefaultBufferFromShadow(buffer, error);
}

// Records a byte range of the CPU shadow changed since the texel texture last
// mirrored it.  Ranges are kept merged and sorted; when the list grows past
// its bound the next passSetTexelBuffer uploads the whole slice instead.
void markTexelDirtyRange(Buffer* buffer, UINT offset, UINT size) {
    if (!buffer || size == 0 || buffer->texelDirtyOverflow
        || !buffer->texelTexture) {
        return;
    }
    const UINT end = offset + size;
    auto& ranges = buffer->texelDirtyRanges;
    if (!ranges.empty()) {
        auto& last = ranges.back();
        if (offset >= last.start && offset <= last.end) {
            if (end > last.end) {
                last.end = end;
            }
            if (ranges.size() > 1 && last.start <= ranges[ranges.size() - 2].end) {
                Buffer::TexelDirtyRange merged{last.start, last.end};
                ranges.pop_back();
                while (!ranges.empty() && ranges.back().end >= merged.start) {
                    merged.start = std::min(merged.start, ranges.back().start);
                    merged.end = std::max(merged.end, ranges.back().end);
                    ranges.pop_back();
                }
                ranges.push_back(merged);
            }
            return;
        }
    }
    auto it = ranges.begin();
    while (it != ranges.end() && it->end < offset) {
        ++it;
    }
    Buffer::TexelDirtyRange merged{offset, end};
    auto first = it;
    while (it != ranges.end() && it->start <= merged.end) {
        merged.start = std::min(merged.start, it->start);
        merged.end = std::max(merged.end, it->end);
        ++it;
    }
    if (first == it) {
        if (ranges.size() >= Buffer::kMaxTexelDirtyRanges) {
            buffer->texelDirtyOverflow = true;
            ranges.clear();
            return;
        }
        ranges.insert(it, merged);
    } else {
        *first = merged;
        ranges.erase(first + 1, it);
    }
}

}  // namespace

bool writeToBuffer(
    Buffer* buffer,
    UINT offset,
    const void* data,
    UINT size,
    std::string& error) {
    if (!buffer || buffer->closed) {
        error = "writeToBuffer: invalid buffer";
        return false;
    }
    if (!data && size != 0) {
        error = "writeToBuffer: null data";
        return false;
    }
    if (offset > buffer->size || size > buffer->size - offset) {
        error = "writeToBuffer: out of range";
        return false;
    }
    if (buffer->mapped) {
        error = "writeToBuffer: buffer is mapped";
        return false;
    }

    g_bufferWriteStats.calls.fetch_add(1, std::memory_order_relaxed);
    g_bufferWriteStats.bytes.fetch_add(size, std::memory_order_relaxed);
    maybeLogBufferWriteStats();

    // A DYNAMIC resource may carry deferred shadow bytes (for example a
    // texture readback).  Commit them before this write's Map so a later
    // NO_OVERWRITE append cannot strand earlier shadow bytes off the GPU.
    if (buffer->dynamicStorage && buffer->buffer && buffer->hasShadow
        && buffer->dirtyStart != Buffer::kNoDirty) {
        if (!syncDynamicBufferShadow(buffer, error)) {
            return false;
        }
    }

    if (buffer->hasShadow && buffer->shadow.size() >= offset + size) {
        if (size > 0) {
            std::memcpy(buffer->shadow.data() + offset, data, size);
            markTexelDirtyRange(buffer, offset, size);
        }
        ++buffer->version;
        if (size > 0) {
            // Merge the write into the deferred GPU push range (see
            // makeBufferGpuCurrent).  Shadowed DEFAULT buffers upload the
            // merged range only when a draw or GPU copy consumes the
            // resource; shadowed DYNAMIC buffers reach the GPU through the
            // Map below.
            const UINT end = offset + size;
            if (buffer->dirtyStart == Buffer::kNoDirty || offset < buffer->dirtyStart) {
                buffer->dirtyStart = offset;
            }
            if (end > buffer->dirtyEnd) {
                buffer->dirtyEnd = end;
            }
        }
    }

    if (!buffer->buffer) {
        return true;
    }

    // Upper bound of the bytes the caller may read after this write.  It is
    // used both to decide whether a front write may abandon the old backing
    // and to seed a promoted DYNAMIC resource with the bytes that must
    // survive.
    const UINT priorValidEnd = buffer->validEnd;
    if (size > 0) {
        buffer->validEnd = std::max(buffer->validEnd, offset + size);
    }

    // Front-written streaming geometry moves to DYNAMIC storage on its first
    // partial write at offset 0, which turns every later upload into a single
    // Map/memcpy instead of staging Map + CopySubresourceRegion.
    const bool hadShadow = buffer->hasShadow;
    if (shouldPromoteStreamingBuffer(buffer, offset, size)) {
        std::string promoteError;
        if (!promoteStreamingBuffer(buffer, priorValidEnd, size, promoteError)) {
            static bool warned = false;
            if (!warned) {
                warned = true;
                std::fprintf(
                    stderr, "[dx11] streaming buffer promotion failed: %s\n",
                    promoteError.c_str());
            }
        }
    }
    // Promotion can materialize a shadow by reading the backing back after
    // the update at the top of this function already ran (there was no shadow
    // then); merge the new bytes so the CPU copy never lags the GPU.
    if (!hadShadow && buffer->hasShadow
        && buffer->shadow.size() >= offset + size) {
        if (size > 0) {
            std::memcpy(buffer->shadow.data() + offset, data, size);
            markTexelDirtyRange(buffer, offset, size);
        }
        ++buffer->version;
    }

    if (size == 0) {
        return true;
    }

    const bool dynamic = buffer->dynamicStorage;
    if (dynamic) {
        D3D11_MAP mapType = D3D11_MAP_WRITE_DISCARD;
        bool restoreDefined = false;
        if (!chooseDynamicMap(
                buffer, offset, size, priorValidEnd, mapType,
                restoreDefined, error)) {
            return false;
        }
        g_bufferWriteStats.dynamicWrites.fetch_add(1, std::memory_order_relaxed);
        if (mapType == D3D11_MAP_WRITE_DISCARD) {
            g_bufferWriteStats.discardMaps.fetch_add(1, std::memory_order_relaxed);
        } else {
            g_bufferWriteStats.appendMaps.fetch_add(1, std::memory_order_relaxed);
        }
        if (restoreDefined) {
            g_bufferWriteStats.restoreMaps.fetch_add(1, std::memory_order_relaxed);
        }
        D3D11_MAPPED_SUBRESOURCE mapped{};
        const HRESULT hr = buffer->device->context->Map(
            buffer->buffer.Get(), 0, mapType, 0, &mapped);
        if (FAILED(hr)) {
            noteDeviceFailure(buffer->device, "Map(write)", hr);
            error = "Map(write) failed: " + hresultToString(hr)
                    + deviceFailureSuffix(buffer->device)
                    + dynamicMapErrorContext(buffer, mapType, offset, size);
            return false;
        }
        uint8_t* destination = static_cast<uint8_t*>(mapped.pData);
        if (restoreDefined) {
            // The rename dropped every byte outside the written range; put
            // the still-defined ranges back from the shadow.
            if (offset > 0) {
                std::memcpy(destination, buffer->shadow.data(), offset);
            }
            const UINT end = offset + size;
            if (end < priorValidEnd) {
                std::memcpy(destination + end, buffer->shadow.data() + end,
                            priorValidEnd - end);
            }
        }
        std::memcpy(destination + offset, data, size);
        if (offset == 0 && size == buffer->size
            && buffer->capacity > buffer->size) {
            std::memset(destination + buffer->size, 0,
                        buffer->capacity - buffer->size);
        }
        buffer->device->context->Unmap(buffer->buffer.Get(), 0);
        if (mapType == D3D11_MAP_WRITE_DISCARD) {
            // The renamed backing now holds exactly the defined extent.
            buffer->writeEnd = buffer->validEnd;
        } else {
            buffer->writeEnd = std::max(buffer->writeEnd, offset + size);
        }
        // The Map above made the whole GPU copy match the shadow.
        buffer->dirtyStart = Buffer::kNoDirty;
        buffer->dirtyEnd = 0;
        return true;
    }

    // DEFAULT buffer.
    if (buffer->hasShadow) {
        // The shadow holds the new contents and its dirty range was merged
        // above.  A GPU consumer brings them to the device lazily, so
        // shadow-only users (uniform uploads, texel texture emulation, mapped
        // reads, CPU copy sources) never pay a per-write staging upload.
        return true;
    }

    // Constant buffers cannot be partially updated with a byte box; their
    // staging copy is small and rare (dedicated uniform storage normally
    // stays in the CPU shadow and never reaches this path).
    if ((buffer->usage & 128) != 0) {
        if (!ensureStagingBuffer(buffer, buffer->capacity, error)) {
            return false;
        }
        ID3D11DeviceContext* context = buffer->device->context.Get();
        copyBufferToStaging(buffer, true);
        D3D11_MAPPED_SUBRESOURCE mapped{};
        HRESULT hr = context->Map(
            buffer->staging.Get(), 0, D3D11_MAP_READ_WRITE, 0, &mapped);
        if (FAILED(hr)) {
            error = "Map(staging write) failed: " + hresultToString(hr);
            return false;
        }
        if (size > 0) {
            std::memcpy(static_cast<uint8_t*>(mapped.pData) + offset, data, size);
        }
        context->Unmap(buffer->staging.Get(), 0);
        copyBufferToStaging(buffer, false);
        return true;
    }

    const bool fullWrite = offset == 0 && size == buffer->size;
    if (size == 0) {
        return true;
    }
    if (fullWrite) {
        g_bufferWriteStats.fullWrites.fetch_add(1, std::memory_order_relaxed);
        // Complete overwrite of unshadowed storage.  UpdateSubresource1 with
        // D3D11_COPY_DISCARD lets the driver drop the previous contents
        // instead of preserving them.  When the logical size already matches
        // the aligned resource size the caller's bytes are the full
        // subresource, so they go straight to D3D11 without a scratch copy;
        // only the (rare) alignment tail needs the padded path.
        if (buffer->capacity == size) {
            updateFullSubresource(
                buffer->device, buffer->buffer.Get(), 0, data, 0, 0);
            return true;
        }
        std::vector<uint8_t>& padded = buffer->uploadScratch;
        if (padded.size() < buffer->capacity) {
            padded.assign(buffer->capacity, 0);  // zero tail survives reuse
        }
        std::memcpy(padded.data(), data, size);
        if (buffer->capacity > size) {
            std::memset(padded.data() + size, 0, buffer->capacity - size);
        }
        updateFullSubresource(
            buffer->device, buffer->buffer.Get(), 0, padded.data(), 0, 0);
        return true;
    }

    // Partial writes (aligned or not) go through staging at the aligned span.
    // A byte box on UpdateSubresource makes the runtime copy-on-write the
    // entire resource, and a per-buffer DYNAMIC upload ring serializes
    // Map(WRITE_DISCARD) against draws that still read the previous rename.
    g_bufferWriteStats.stagingWrites.fetch_add(1, std::memory_order_relaxed);
    return writeBufferRangeViaStaging(buffer, offset, data, size, error);
}

namespace {

void captureMapSnapshot(Buffer* buffer) {
    if (!buffer) {
        return;
    }
    buffer->mapSnapshot.clear();
    buffer->mapSnapshotValid = false;
    if (!buffer->mapped || !buffer->mappedWrite
        || !buffer->mappedPtr || buffer->mappedSize == 0
        || !buffer->mappedViaShadow) {
        return;
    }
    buffer->mapSnapshot.resize(buffer->mappedSize);
    std::memcpy(
        buffer->mapSnapshot.data(),
        static_cast<const uint8_t*>(buffer->mappedPtr) + buffer->mappedOffset,
        buffer->mappedSize);
    buffer->mapSnapshotValid = true;
}

uint64_t loadUnaligned64(const uint8_t* data) {
    uint64_t value = 0;
    std::memcpy(&value, data, sizeof(value));
    return value;
}

// Keeps an open write mapping consistent when another CPU path (a texture
// readback into the buffer, a buffer-to-buffer copy) writes the CPU shadow.
// Shadows that are not the mapping pointer also have the mapped bytes updated
// so a later unmap cannot overwrite the new data with stale mapped memory.
void publishShadowRangeToMap(Buffer* buffer, UINT offset, UINT size) {
    if (!buffer || !buffer->mapped || !buffer->mappedWrite
        || !buffer->mappedPtr || size == 0
        || !buffer->hasShadow
        || buffer->shadow.size() < static_cast<size_t>(offset) + size) {
        return;
    }
    const UINT end = offset + size;
    const UINT mapStart = buffer->mappedOffset;
    const UINT mapEnd = mapStart + buffer->mappedSize;
    const UINT start = std::max(offset, mapStart);
    const UINT stop = std::min(end, mapEnd);
    if (stop <= start) {
        return;
    }
    uint8_t* mapped =
        static_cast<uint8_t*>(buffer->mappedPtr) + start;
    const uint8_t* shadow = buffer->shadow.data() + start;
    if (mapped != shadow) {
        std::memcpy(mapped, shadow, stop - start);
    }
    if (buffer->mapSnapshotValid
        && buffer->mapSnapshot.size() == buffer->mappedSize) {
        std::memcpy(
            buffer->mapSnapshot.data() + (start - mapStart), shadow,
            stop - start);
    }
}

}  // namespace

bool flushMappedBuffer(
    Buffer* buffer,
    UINT relOffset,
    UINT relSize,
    bool* changed,
    std::string& error) {
    if (changed) {
        *changed = false;
    }
    if (!buffer || buffer->closed) {
        error = "flushMappedBuffer: invalid buffer";
        return false;
    }
    if (!buffer->mapped || !buffer->mappedWrite || !buffer->mappedPtr) {
        error = "flushMappedBuffer: buffer is not mapped for writing";
        return false;
    }
    if (relSize == 0 || relOffset >= buffer->mappedSize) {
        return true;
    }
    const UINT len = std::min(relSize, buffer->mappedSize - relOffset);
    if (len == 0) {
        return true;
    }

    // A direct D3D11 map (or a typed shadow-only buffer) already holds every
    // client byte in its resource or CPU shadow.  There is nothing to diff
    // against a snapshot; mirror the range into the CPU shadow with one bulk
    // copy when the mapping and shadow are separate allocations and report
    // the range as published.
    if (!buffer->mappedViaShadow) {
        const uint8_t* mappedBase =
            static_cast<const uint8_t*>(buffer->mappedPtr);
        const UINT absStart = buffer->mappedOffset + relOffset;
        if (buffer->hasShadow
            && buffer->shadow.size() >= static_cast<size_t>(absStart) + len
            && mappedBase != buffer->shadow.data()) {
            std::memcpy(
                buffer->shadow.data() + absStart, mappedBase + absStart, len);
        }
        if (buffer->hasShadow) {
            markTexelDirtyRange(buffer, absStart, len);
        }
        buffer->validEnd = std::max(buffer->validEnd, absStart + len);
        ++buffer->version;
        if (changed) {
            *changed = true;
        }
        return true;
    }

    if (!buffer->mapSnapshotValid
        || buffer->mapSnapshot.size() != buffer->mappedSize) {
        // A shadow-backed mapping without a snapshot has no baseline to diff
        // against yet; capture it and let the next flush publish the writes.
        captureMapSnapshot(buffer);
        return true;
    }

    const uint8_t* mappedBase = static_cast<const uint8_t*>(buffer->mappedPtr);
    const uint8_t* mappedRange = mappedBase + buffer->mappedOffset;
    const uint8_t* snapshot = buffer->mapSnapshot.data();
    const UINT rangeEnd = relOffset + len;

    // A shadow-backed mapping points at the CPU shadow (or mirrors it), so
    // unchanged bytes between two changed runs already hold the exact shadow
    // content.  Uploading one contiguous span covering the first and last
    // changed byte is therefore semantically identical to one upload per run,
    // without turning fragmented mapped updates into dozens of staging
    // maps/copies per slice.  Word-wise scans skip unchanged prefixes and
    // suffixes eight bytes at a time.
    UINT first = relOffset;
    while (first + 8 <= rangeEnd
           && loadUnaligned64(mappedRange + first)
                  == loadUnaligned64(snapshot + first)) {
        first += 8;
    }
    while (first < rangeEnd && mappedRange[first] == snapshot[first]) {
        ++first;
    }
    if (first >= rangeEnd) {
        return true;
    }
    UINT last = rangeEnd;
    while (last - first >= 8
           && loadUnaligned64(mappedRange + last - 8)
                  == loadUnaligned64(snapshot + last - 8)) {
        last -= 8;
    }
    while (last > first + 1 && mappedRange[last - 1] == snapshot[last - 1]) {
        --last;
    }
    const UINT spanStart = buffer->mappedOffset + first;
    const UINT spanLen = last - first;
    const uint8_t* spanData = mappedBase + spanStart;

    // Defensive mirror for a shadow-backed mapping whose pointer does not
    // alias the shadow vector directly.
    if (buffer->hasShadow && mappedBase != buffer->shadow.data()
        && buffer->shadow.size()
               >= static_cast<size_t>(spanStart) + spanLen) {
        std::memcpy(
            buffer->shadow.data() + spanStart, spanData, spanLen);
    }
    if (buffer->hasShadow) {
        markTexelDirtyRange(buffer, spanStart, spanLen);
    }
    const UINT spanEnd = spanStart + spanLen;
    if (buffer->dirtyStart == Buffer::kNoDirty || spanStart < buffer->dirtyStart) {
        buffer->dirtyStart = spanStart;
    }
    if (spanEnd > buffer->dirtyEnd) {
        buffer->dirtyEnd = spanEnd;
    }
    std::memcpy(
        buffer->mapSnapshot.data() + first, spanData, spanLen);
    buffer->validEnd = std::max(buffer->validEnd, spanStart + spanLen);
    ++buffer->version;
    if (changed) {
        *changed = true;
    }
    return true;
}

void* mapBuffer(
    Buffer* buffer,
    UINT offset,
    UINT size,
    bool read,
    bool write,
    bool autoFlush,
    std::string& error) {
    if (!buffer || buffer->closed) {
        error = "mapBuffer: invalid buffer";
        return nullptr;
    }
    if (buffer->mapped) {
        error = "mapBuffer: buffer is already mapped";
        return nullptr;
    }
    if (offset > buffer->size || size > buffer->size - offset) {
        error = "mapBuffer: out of range";
        return nullptr;
    }

    // Do not mark the buffer mapped until every fallible preparation step
    // (shadow readback, dynamic-map selection) has succeeded and the mapping
    // pointer is ready.  readBackBuffer() treats mapped == true as a live
    // mapping whose pending writes must be flushed; publishing mapped early
    // made preparation call flushMappedBuffer() on a half-built mapping with
    // mappedPtr == nullptr, and also skipped the real GPU readback for read
    // mappings.  Keep mapped == false while preparing, then publish the
    // complete mapping state at once.
    buffer->mappedShadowOnly = false;
    buffer->mappedViaShadow = false;
    buffer->mappedWrite = false;
    buffer->mappedAutoFlush = true;
    buffer->mappedPtr = nullptr;
    buffer->mappedOffset = 0;
    buffer->mappedSize = 0;
    buffer->mapSnapshotValid = false;
    buffer->mapSnapshot.clear();

    auto installMapping = [&](void* base, bool shadowOnly, bool viaShadow) {
        buffer->mapped = true;
        buffer->mappedOffset = offset;
        buffer->mappedSize = size;
        buffer->mappedWrite = write;
        buffer->mappedAutoFlush = autoFlush;
        buffer->mappedShadowOnly = shadowOnly;
        buffer->mappedViaShadow = viaShadow;
        buffer->mappedPtr = base;
        if (write && size > 0) {
            buffer->validEnd = std::max(buffer->validEnd, offset + size);
        }
        captureMapSnapshot(buffer);
        return static_cast<uint8_t*>(base) + offset;
    };

    // Typed buffers are emulated with a texture and have no ID3D11Buffer; map
    // their CPU shadow directly.
    if (!buffer->buffer && buffer->hasShadow) {
        return installMapping(buffer->shadow.data(), true, false);
    }

    if (!write) {
        if (!buffer->hasShadow) {
            if (!readBackBuffer(buffer, error)) {
                return nullptr;
            }
        }
        if (!buffer->hasShadow || buffer->shadow.size() < offset + size) {
            error = "mapBuffer: no readable shadow";
            return nullptr;
        }
        return installMapping(buffer->shadow.data(), false, true);
    }

    const bool dynamic = buffer->dynamicStorage;
    D3D11_MAPPED_SUBRESOURCE mapped{};
    if (dynamic) {
        // Publish any deferred shadow bytes before the new map so the map's
        // DISCARD/NO_OVERWRITE choice starts from a current device resource.
        if (buffer->hasShadow && buffer->dirtyStart != Buffer::kNoDirty
            && !syncDynamicBufferShadow(buffer, error)) {
            return nullptr;
        }
        const UINT priorValidEnd = buffer->validEnd;
        // A read map must expose the current bytes; materialize the shadow
        // once when this buffer never needed one.
        if (read
            && (!buffer->hasShadow || buffer->shadow.size() < buffer->size)) {
            if (!readBackBuffer(buffer, error)) {
                return nullptr;
            }
        }
        D3D11_MAP mapType = D3D11_MAP_WRITE_DISCARD;
        bool restoreAround = false;
        if (!chooseDynamicMap(
                buffer, offset, size, priorValidEnd, mapType,
                restoreAround, error)) {
            return nullptr;
        }
        // A mapped range is not necessarily fully written, so a DISCARD map
        // has to put every defined byte back, not only the ranges around the
        // mapping: GL preserves the mapped range unless the caller explicitly
        // invalidates it.
        UINT restoreEnd = 0;
        if (mapType == D3D11_MAP_WRITE_DISCARD && priorValidEnd > 0) {
            if (!buffer->hasShadow || buffer->shadow.size() < buffer->size) {
                if (!readBackBuffer(buffer, error)) {
                    return nullptr;
                }
            }
            restoreEnd = priorValidEnd;
        }
        const HRESULT hr = buffer->device->context->Map(
            buffer->buffer.Get(), 0, mapType, 0, &mapped);
        if (FAILED(hr)) {
            noteDeviceFailure(buffer->device, "Map(write)", hr);
            error = "Map(write) failed: " + hresultToString(hr)
                    + deviceFailureSuffix(buffer->device)
                    + dynamicMapErrorContext(buffer, mapType, offset, size);
            return nullptr;
        }
        if (restoreEnd > 0) {
            std::memcpy(mapped.pData, buffer->shadow.data(), restoreEnd);
        }
        if (read && buffer->hasShadow
            && buffer->shadow.size() >= offset + size) {
            std::memcpy(static_cast<uint8_t*>(mapped.pData) + offset,
                        buffer->shadow.data() + offset, size);
        }
        buffer->mapType = mapType;
        return installMapping(mapped.pData, false, false);
    }

    // DEFAULT storage: serve the writable map from the CPU mirror.  No
    // GPU copy happens on Map or Unmap.  Every write path keeps the mirror
    // authoritative and queues the changed span as dirty; the next bind or
    // draw uploads it once, so a queue of edits coalesces into one push and
    // no path waits for queued draws the way a staging Map does.
    if (!buffer->hasShadow || buffer->shadow.size() < buffer->size) {
        if (!readBackBuffer(buffer, error)) {
            return nullptr;
        }
    }
    if (!buffer->hasShadow || buffer->shadow.size() < offset + size) {
        error = "mapBuffer: no writable shadow";
        return nullptr;
    }
    return installMapping(buffer->shadow.data(), false, true);
}

bool unmapBuffer(Buffer* buffer) {
    if (!buffer || !buffer->mapped) {
        return false;
    }
    bool changed = false;
    if (buffer->mappedWrite && buffer->mappedAutoFlush) {
        std::string uploadError;
        if (buffer->mappedSize > 0
            && !flushMappedBuffer(
                buffer, 0, buffer->mappedSize, &changed, uploadError)) {
            changed = false;
            static bool warned = false;
            if (!warned) {
                warned = true;
                std::fprintf(
                    stderr,
                    "[dx11] mapped buffer upload failed: %s\n",
                    uploadError.c_str());
            }
        }
        if (!buffer->mappedShadowOnly && !buffer->mappedViaShadow
            && buffer->buffer) {
            // DYNAMIC storage mapped directly through D3D11: Unmap commits
            // the mapped bytes to the resource.
            buffer->device->context->Unmap(buffer->buffer.Get(), 0);
            if (buffer->dynamicStorage) {
                // Keep the append watermark in step with the actual mapping
                // so a later NO_OVERWRITE cannot step on bytes a draw from
                // this epoch may still read.
                if (buffer->mapType == D3D11_MAP_WRITE_DISCARD) {
                    buffer->writeEnd = buffer->validEnd;
                } else {
                    buffer->writeEnd = std::max(
                        buffer->writeEnd,
                        buffer->mappedOffset + buffer->mappedSize);
                }
            }
            // The unmap above made the GPU copy match the shadow across the
            // mapped range.  Keep a dirty range that extends outside this
            // mapping so deferred texture-readback bytes there are still
            // pushed on the next consumer use.
            if (buffer->dynamicStorage) {
                const UINT mapEnd =
                    buffer->mappedOffset + buffer->mappedSize;
                if (buffer->dirtyStart == Buffer::kNoDirty
                    || (buffer->dirtyStart >= buffer->mappedOffset
                        && buffer->dirtyEnd <= mapEnd)) {
                    buffer->dirtyStart = Buffer::kNoDirty;
                    buffer->dirtyEnd = 0;
                }
            }
        }
    }
    if (buffer->mappedWrite && !buffer->mappedAutoFlush
        && !buffer->mappedShadowOnly && !buffer->mappedViaShadow
        && buffer->buffer) {
        // Explicit-flush mappings published their changed spans through
        // glFlushMappedBufferRange; release the direct D3D11 map without a
        // second full-range scan.
        buffer->device->context->Unmap(buffer->buffer.Get(), 0);
        if (buffer->dynamicStorage) {
            if (buffer->mapType == D3D11_MAP_WRITE_DISCARD) {
                buffer->writeEnd = buffer->validEnd;
            } else {
                buffer->writeEnd = std::max(
                    buffer->writeEnd,
                    buffer->mappedOffset + buffer->mappedSize);
            }
            const UINT mapEnd =
                buffer->mappedOffset + buffer->mappedSize;
            if (buffer->dirtyStart == Buffer::kNoDirty
                || (buffer->dirtyStart >= buffer->mappedOffset
                    && buffer->dirtyEnd <= mapEnd)) {
                buffer->dirtyStart = Buffer::kNoDirty;
                buffer->dirtyEnd = 0;
            }
        }
    }
    buffer->mapSnapshotValid = false;
    buffer->mapSnapshot.clear();
    buffer->mapped = false;
    buffer->mappedWrite = false;
    buffer->mappedAutoFlush = true;
    buffer->mappedShadowOnly = false;
    buffer->mappedViaShadow = false;
    buffer->mappedPtr = nullptr;
    buffer->mappedOffset = 0;
    buffer->mappedSize = 0;
    return changed;
}

void discardMappedBuffer(Buffer* buffer) {
    if (!buffer || !buffer->mapped) {
        return;
    }
    if (!buffer->mappedShadowOnly && !buffer->mappedViaShadow
        && buffer->buffer) {
        // A direct D3D11 map has to be released before the resource is
        // rewritten or destroyed, but the CPU-side changes are discarded.
        buffer->device->context->Unmap(buffer->buffer.Get(), 0);
        if (buffer->dynamicStorage) {
            buffer->writeEnd = std::max(
                buffer->writeEnd, buffer->mappedOffset + buffer->mappedSize);
        }
    }
    buffer->mapSnapshotValid = false;
    buffer->mapSnapshot.clear();
    buffer->mapped = false;
    buffer->mappedWrite = false;
    buffer->mappedAutoFlush = true;
    buffer->mappedShadowOnly = false;
    buffer->mappedViaShadow = false;
    buffer->mappedPtr = nullptr;
    buffer->mappedOffset = 0;
    buffer->mappedSize = 0;
}

// Extends the buffer's deferred shadow-to-device push to cover a written range.
void markShadowDirtyRange(Buffer* buffer, UINT offset, UINT size) {
    if (!buffer || size == 0) {
        return;
    }
    const UINT end = offset + size;
    if (buffer->dirtyStart == Buffer::kNoDirty || offset < buffer->dirtyStart) {
        buffer->dirtyStart = offset;
    }
    if (end > buffer->dirtyEnd) {
        buffer->dirtyEnd = end;
    }
}

bool copyBufferToBuffer(
    Buffer* source,
    UINT sourceOffset,
    Buffer* destination,
    UINT destinationOffset,
    UINT size,
    std::string& error) {
    if (!source || !destination || source->closed || destination->closed) {
        error = "copyBufferToBuffer: invalid buffer";
        return false;
    }
    if (sourceOffset > source->size || size > source->size - sourceOffset ||
        destinationOffset > destination->size ||
        size > destination->size - destinationOffset) {
        error = "copyBufferToBuffer: out of range";
        return false;
    }
    if (size == 0) {
        return true;
    }

    // A mapped source slice is read straight from mapped memory below, so it
    // needs no full-mapping snapshot scan.  Only a copy whose range is not
    // fully covered by the mapping falls back to the CPU shadow; publish the
    // mapping only for that uncommon case so the shadow holds current bytes.
    const bool sourceRangeMapped =
        source->mapped && source->mappedWrite && source->mappedPtr
        && source->mappedSize > 0
        && sourceOffset >= source->mappedOffset
        && size <= source->mappedSize
        && sourceOffset - source->mappedOffset <= source->mappedSize - size;
    if (source->mapped && source->mappedWrite && source->mappedAutoFlush
        && source->mappedSize > 0 && !sourceRangeMapped) {
        bool changed = false;
        if (!flushMappedBuffer(source, 0, source->mappedSize, &changed, error)) {
            return false;
        }
    }

    // Prefer a real GPU copy whenever the destination cannot be written
    // through a CPU mapping.  This is the staged-upload pattern:
    // glBufferData fills a temporary copy-source buffer once, then
    // glCopyBufferSubData moves that range into a static arena.  The old code
    // required both sides to be shadow-free, so a CPU-uploaded source was read
    // back (CopyResource + Map + memcpy) before the destination was written,
    // doubling the upload cost on WARP and every real driver.  A DYNAMIC
    // destination must stay on the Map path because D3D11 rejects it as a copy
    // destination; a source whose shadow is ahead of its GPU copy must be
    // uploaded from that shadow instead of copied; and a destination with a
    // CPU shadow must fall through so the shadow update below runs.
    const bool sourceGpuAuthoritative =
        !source->hasShadow || source->dirtyStart == Buffer::kNoDirty;
    if (source->buffer && destination->buffer &&
        !source->mapped && !destination->mapped &&
        sourceGpuAuthoritative && !destination->hasShadow &&
        !isDedicatedConstantBuffer(source->usage) &&
        !destination->dynamicStorage &&
        source != destination) {
        D3D11_BOX box{};
        box.left = sourceOffset;
        box.right = sourceOffset + size;
        box.top = 0;
        box.bottom = 1;
        box.front = 0;
        box.back = 1;
        destination->device->context->CopySubresourceRegion(
            destination->buffer.Get(), 0, destinationOffset, 0, 0,
            source->buffer.Get(), 0, &box);
        destination->validEnd = std::max(
            destination->validEnd, destinationOffset + size);
        return true;
    }

    std::vector<uint8_t> temp;
    const void* sourceData = nullptr;
    if (source->mapped && source->mappedPtr &&
        sourceOffset >= source->mappedOffset &&
        size <= source->mappedSize &&
        sourceOffset - source->mappedOffset <= source->mappedSize - size) {
        // GL clients may flush a persistently mapped buffer and then use it as
        // a copy source.  D3D11
        // rejects CopySubresourceRegion from a mapped resource, so copy from
        // the mapping's CPU address instead of reading the GPU resource back.
        sourceData = static_cast<const uint8_t*>(source->mappedPtr) + sourceOffset;
    } else if (source->hasShadow && source->shadow.size() >= sourceOffset + size) {
        sourceData = source->shadow.data() + sourceOffset;
    } else if (source == destination && source->hasShadow) {
        sourceData = source->shadow.data() + sourceOffset;
    } else {
        if (!readBackBuffer(source, error)) {
            return false;
        }
        sourceData = source->shadow.data() + sourceOffset;
    }

    if (source == destination) {
        temp.assign(static_cast<const uint8_t*>(sourceData),
                    static_cast<const uint8_t*>(sourceData) + size);
        sourceData = temp.data();
    }

    bool destinationHandledThroughMap = false;
    if (!destination->buffer) {
        // Shadow-only (typed) buffer: the CPU shadow is the destination.
        if (destination->hasShadow
            && destination->shadow.size() >= destinationOffset + size) {
            std::memcpy(
                destination->shadow.data() + destinationOffset, sourceData, size);
            ++destination->version;
            publishShadowRangeToMap(destination, destinationOffset, size);
            markTexelDirtyRange(destination, destinationOffset, size);
        }
    } else if (destination->mapped && destination->mappedPtr && destination->mappedWrite &&
               destinationOffset >= destination->mappedOffset &&
               size <= destination->mappedSize &&
               destinationOffset - destination->mappedOffset <= destination->mappedSize - size) {
        // Symmetric case: the destination is persistently mapped, so writing
        // through Map again would be invalid.  The caller owns that mapping
        // until it unmaps; write the range directly.
        uint8_t* mappedDestination =
            static_cast<uint8_t*>(destination->mappedPtr) + destinationOffset;
        std::memmove(mappedDestination, sourceData, size);
        destinationHandledThroughMap = true;
        if (destination->hasShadow
            && destination->mappedPtr != destination->shadow.data()
            && destination->shadow.size() >= destinationOffset + size) {
            std::memcpy(
                destination->shadow.data() + destinationOffset,
                mappedDestination, size);
        }
        if (destination->hasShadow) {
            markTexelDirtyRange(destination, destinationOffset, size);
        }
        if (destination->mappedViaShadow) {
            markShadowDirtyRange(destination, destinationOffset, size);
        }
        if (destination->mapSnapshotValid
            && destination->mapSnapshot.size() == destination->mappedSize) {
            std::memcpy(
                destination->mapSnapshot.data()
                    + (destinationOffset - destination->mappedOffset),
                mappedDestination, size);
        }
    } else if (destination->dynamicStorage) {
        // DYNAMIC destination: the regular write path chooses DISCARD (with
        // shadow restoration for the untouched range) or a legal append, and
        // never uses NO_OVERWRITE on a constant buffer.
        if (!writeToBuffer(
                destination, destinationOffset, sourceData, size, error)) {
            return false;
        }
    } else if (destination->hasShadow) {
        // The CPU shadow is authoritative for the destination.  Update it and
        // merge the range into the deferred GPU push; the next bind or draw
        // syncs it once.
        if (destination->shadow.size() >= destinationOffset + size) {
            std::memcpy(
                destination->shadow.data() + destinationOffset, sourceData, size);
            ++destination->version;
            publishShadowRangeToMap(destination, destinationOffset, size);
            markShadowDirtyRange(destination, destinationOffset, size);
            markTexelDirtyRange(destination, destinationOffset, size);
        }
    } else if (!source->buffer || source->mapped
               || (source->hasShadow
                   && (isDedicatedConstantBuffer(source->usage)
                       || source->dirtyStart != Buffer::kNoDirty))) {
        // The source only lives in its CPU shadow (typed-buffer emulation), or
        // its shadow is ahead of the GPU copy: dedicated constant buffers skip
        // the GPU push (see updateDefaultBufferFromShadow), and a
        // copyTextureToBuffer() write only updates the shadow.  Upload through
        // the normal path instead of copying stale GPU bytes.
        if (!writeToBuffer(
                destination, destinationOffset, sourceData, size, error)) {
            return false;
        }
    } else {
        D3D11_BOX box{};
        box.left = sourceOffset;
        box.right = sourceOffset + size;
        box.top = 0;
        box.bottom = 1;
        box.front = 0;
        box.back = 1;
        destination->device->context->CopySubresourceRegion(
            destination->buffer.Get(), 0, destinationOffset, 0, 0,
            source->buffer.Get(), 0, &box);
    }

    if (destinationHandledThroughMap) {
        ++destination->version;
    }
    if (size > 0) {
        destination->validEnd = std::max(
            destination->validEnd, destinationOffset + size);
    }
    return true;
}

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
    std::string& error) {
    if (!texture || texture->closed) {
        error = "writeToTexture: invalid texture";
        return false;
    }
    if (mip >= texture->mipLevels || layer >= texture->depthOrLayers) {
        error = "writeToTexture: mip/layer out of range";
        return false;
    }
    if (!data || width == 0 || height == 0) {
        return true;
    }
    if (texture->is3D) {
        // The GL path writes one depth slice per call.  The row stride is
        // explicit; the caller has already produced contiguous rows.
        return writeToTexture3D(
            texture, mip, x, y, layer, width, height, 1, data,
            srcRowStride, srcRowStride * height, error);
    }
    const UINT mipWidth = mipDimension(texture->width, mip);
    const UINT mipHeight = mipDimension(texture->height, mip);
    if (x > mipWidth || y > mipHeight || width > mipWidth - x ||
        height > mipHeight - y) {
        error = "writeToTexture: rect out of range";
        return false;
    }

    const UINT subresource = mip + layer * texture->mipLevels;
    const UINT rowBytes = width * texture->bytesPerPixel;
    if (srcRowStride < rowBytes) {
        error = "writeToTexture: source row stride too small";
        return false;
    }
    if (x == 0 && y == 0 && width == mipWidth && height == mipHeight) {
        // Full-subresource overwrite: no box, so the discard fast path is
        // valid (a boxed update would have to preserve everything outside).
        updateFullSubresource(
            texture->device, texture->texture.Get(), subresource, data,
            srcRowStride, 0);
        return true;
    }

    // Partial upload: stage the sub-rect and copy it into the texture.  A
    // single staging texture serializes every Map(WRITE) behind the copy
    // that still reads it, so uploads rotate through a small ring of staging
    // textures.  Small tiles (the atlas/common case) use a deeper ring of
    // tiny slots; larger rects use a short ring to bound memory.  Each slot
    // grows lazily to the largest sub-rect it has carried.
    const bool smallRect =
        static_cast<uint64_t>(rowBytes) * height
        <= Texture::kSmallUploadStagingMaxBytes;
    Texture::UploadStagingSlot* slots = smallRect
        ? texture->smallUploadStaging
        : texture->largeUploadStaging;
    const UINT slotCount = smallRect
        ? Texture::kSmallUploadStagingSlots
        : Texture::kLargeUploadStagingSlots;
    UINT& nextSlot = smallRect
        ? texture->smallUploadStagingNext
        : texture->largeUploadStagingNext;
    Texture::UploadStagingSlot& slot = slots[nextSlot];
    nextSlot = (nextSlot + 1) % slotCount;

    if (!slot.texture
        || slot.format != texture->copyFormat
        || slot.width < width
        || slot.height < height) {
        D3D11_TEXTURE2D_DESC desc{};
        desc.Width = width;
        desc.Height = height;
        desc.MipLevels = 1;
        desc.ArraySize = 1;
        // A typeless resource cannot back a staging texture; use the concrete
        // copy format (linear UNORM for sRGB storage, typed depth for D24S8).
        desc.Format = texture->copyFormat;
        desc.SampleDesc.Count = 1;
        desc.Usage = D3D11_USAGE_STAGING;
        desc.BindFlags = 0;
        desc.CPUAccessFlags = D3D11_CPU_ACCESS_WRITE;
        slot.texture.Reset();
        slot.width = 0;
        slot.height = 0;
        slot.format = DXGI_FORMAT_UNKNOWN;
        const HRESULT hr = texture->device->device->CreateTexture2D(
            &desc, nullptr, slot.texture.GetAddressOf());
        if (FAILED(hr)) {
            error = "CreateTexture2D(staging) failed: " + hresultToString(hr)
                + " (" + std::to_string(width) + "x" + std::to_string(height)
                + " fmt=" + std::to_string(static_cast<int>(desc.Format)) + ")";
            return false;
        }
        slot.width = width;
        slot.height = height;
        slot.format = texture->copyFormat;
    }

    D3D11_MAPPED_SUBRESOURCE mapped{};
    const HRESULT hr = texture->device->context->Map(
        slot.texture.Get(), 0, D3D11_MAP_WRITE, 0, &mapped);
    if (FAILED(hr)) {
        noteDeviceFailure(texture->device, "Map(texture staging)", hr);
        error = "Map(texture staging) failed: " + hresultToString(hr) +
                deviceFailureSuffix(texture->device);
        return false;
    }
    // The staging texture only exists to carry this sub-rect, and the copy
    // below reads from (0, 0).  Write the rows there rather than at (x, y),
    // otherwise glyph/atlas uploads at a non-zero offset would copy
    // uninitialized staging pixels into the destination.
    for (UINT row = 0; row < height; ++row) {
        std::memcpy(
            static_cast<uint8_t*>(mapped.pData) + row * mapped.RowPitch,
            static_cast<const uint8_t*>(data) + row * srcRowStride,
            rowBytes);
    }
    texture->device->context->Unmap(slot.texture.Get(), 0);

    D3D11_BOX sourceBox{};
    sourceBox.left = 0;
    sourceBox.top = 0;
    sourceBox.front = 0;
    sourceBox.right = width;
    sourceBox.bottom = height;
    sourceBox.back = 1;
    texture->device->context->CopySubresourceRegion(
        texture->texture.Get(), subresource, x, y, 0,
        slot.texture.Get(), 0, &sourceBox);
    return true;
}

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
    std::string& error) {
    if (!texture || texture->closed || !texture->is3D || !texture->texture3D) {
        error = "writeToTexture3D: invalid texture";
        return false;
    }
    if (mip >= texture->mipLevels) {
        error = "writeToTexture3D: mip out of range";
        return false;
    }
    if (!data || width == 0 || height == 0 || depth == 0) {
        return true;
    }
    const UINT mipWidth = mipDimension(texture->width, mip);
    const UINT mipHeight = mipDimension(texture->height, mip);
    const UINT mipDepth = mipDimension(texture->depthOrLayers, mip);
    if (x > mipWidth || y > mipHeight || z > mipDepth ||
        width > mipWidth - x || height > mipHeight - y ||
        depth > mipDepth - z) {
        error = "writeToTexture3D: box out of range";
        return false;
    }
    if (srcRowStride < width * texture->bytesPerPixel ||
        srcDepthPitch < srcRowStride * height) {
        error = "writeToTexture3D: source pitch too small";
        return false;
    }

    // A 3D subresource is addressed by mip alone.  UpdateSubresource accepts
    // a box and copies each slice using the supplied depth pitch, so no
    // staging resource is needed even for partial uploads.
    D3D11_BOX box{};
    box.left = x;
    box.top = y;
    box.front = z;
    box.right = x + width;
    box.bottom = y + height;
    box.back = z + depth;
    texture->device->context->UpdateSubresource(
        texture->texture3D.Get(), mip, &box, data, srcRowStride, srcDepthPitch);
    return true;
}

bool generateMips(Texture* texture, std::string& error) {
    if (!texture || texture->closed || !texture->resource() || !texture->srv) {
        error = "generateMips: invalid texture";
        return false;
    }
    if (!texture->generateMips) {
        error = "generateMips: texture was not created with generate-mips support";
        return false;
    }
    if (texture->mipLevels <= 1) {
        return true;
    }

    // D3D11 requires the resource to be unbound from the pipeline while
    // GenerateMips runs.  The GL layer closes its current pass first; clear
    // every stage's SRV/UAV slots and the output-merger bindings so a stale
    // texture unit or compute image cannot make the call a no-op.
    ID3D11ShaderResourceView* nullSrvs[D3D11_COMMONSHADER_INPUT_RESOURCE_SLOT_COUNT] = {};
    ID3D11DeviceContext* context = texture->device->context.Get();
    context->VSSetShaderResources(0, D3D11_COMMONSHADER_INPUT_RESOURCE_SLOT_COUNT, nullSrvs);
    context->HSSetShaderResources(0, D3D11_COMMONSHADER_INPUT_RESOURCE_SLOT_COUNT, nullSrvs);
    context->DSSetShaderResources(0, D3D11_COMMONSHADER_INPUT_RESOURCE_SLOT_COUNT, nullSrvs);
    context->GSSetShaderResources(0, D3D11_COMMONSHADER_INPUT_RESOURCE_SLOT_COUNT, nullSrvs);
    context->PSSetShaderResources(0, D3D11_COMMONSHADER_INPUT_RESOURCE_SLOT_COUNT, nullSrvs);
    context->CSSetShaderResources(0, D3D11_COMMONSHADER_INPUT_RESOURCE_SLOT_COUNT, nullSrvs);
    std::fill(std::begin(texture->device->boundSrvPs),
              std::end(texture->device->boundSrvPs), nullptr);
    std::fill(std::begin(texture->device->boundSrvVs),
              std::end(texture->device->boundSrvVs), nullptr);
    texture->device->maxBoundSrvSlot = 0;
    ID3D11UnorderedAccessView* nullUavs[D3D11_PS_CS_UAV_REGISTER_COUNT] = {};
    context->CSSetUnorderedAccessViews(
        0, D3D11_PS_CS_UAV_REGISTER_COUNT, nullUavs, nullptr);
    context->OMSetRenderTargets(0, nullptr, nullptr);

    context->GenerateMips(texture->srv.Get());
    return true;
}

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
    std::string& error) {
    if (!texture || !buffer || texture->closed || buffer->closed) {
        error = "copyTextureToBuffer: invalid resource";
        return false;
    }
    if (mip >= texture->mipLevels) {
        error = "copyTextureToBuffer: mip out of range";
        return false;
    }
    const UINT mipWidth = mipDimension(texture->width, mip);
    const UINT mipHeight = mipDimension(texture->height, mip);
    const UINT layerCount = texture->is3D
        ? mipDimension(texture->depthOrLayers, mip)
        : std::max<UINT>(1, texture->depthOrLayers);
    if (layer >= layerCount) {
        error = "copyTextureToBuffer: layer out of range";
        return false;
    }
    if (x > mipWidth || y > mipHeight || width > mipWidth - x ||
        height > mipHeight - y) {
        error = "copyTextureToBuffer: rect out of range";
        return false;
    }
    const UINT rowBytes = width * texture->bytesPerPixel;
    const UINT total = rowBytes * height;
    if (bufferOffset > buffer->size || total > buffer->size - bufferOffset) {
        error = "copyTextureToBuffer: destination out of range";
        return false;
    }

    // D3D11 only permits whole-subresource copies for depth-stencil
    // resources: a source box is invalid and leaves the freshly created
    // staging texture at its zero-initialised contents. Stage the whole mip
    // for depth and extract the requested rows on the CPU; colour copies keep
    // the cheaper sub-rect path.
    const bool depthSource = texture->depth;
    Device* device = texture->device;
    HRESULT hr = S_OK;
    ID3D11Resource* stagingResource = nullptr;

    if (texture->is3D) {
        if (depthSource) {
            error = "copyTextureToBuffer: depth volume textures are unsupported";
            return false;
        }
        D3D11_TEXTURE3D_DESC desc{};
        desc.Width = width;
        desc.Height = height;
        desc.Depth = 1;
        desc.MipLevels = 1;
        desc.Format = texture->copyFormat;
        desc.Usage = D3D11_USAGE_STAGING;
        desc.BindFlags = 0;
        desc.CPUAccessFlags = D3D11_CPU_ACCESS_READ;
        desc.MiscFlags = 0;
        if (!device->readbackStaging3D
            || device->readback3DWidth != desc.Width
            || device->readback3DHeight != desc.Height
            || device->readback3DFormat != desc.Format) {
            ComPtr<ID3D11Texture3D> created;
            const HRESULT createHr = device->device->CreateTexture3D(
                &desc, nullptr, created.GetAddressOf());
            if (FAILED(createHr)) {
                error = "CreateTexture3D(readback) failed: " + hresultToString(createHr);
                return false;
            }
            device->readbackStaging3D = std::move(created);
            device->readback3DWidth = desc.Width;
            device->readback3DHeight = desc.Height;
            device->readback3DFormat = desc.Format;
        }
        stagingResource = device->readbackStaging3D.Get();
        D3D11_BOX box{};
        box.left = x;
        box.top = y;
        box.front = layer;
        box.right = x + width;
        box.bottom = y + height;
        box.back = layer + 1;
        device->context->CopySubresourceRegion(
            stagingResource, 0, 0, 0, 0,
            texture->texture3D.Get(), mip, &box);
    } else {
        D3D11_TEXTURE2D_DESC desc{};
        desc.Width = depthSource ? mipWidth : width;
        desc.Height = depthSource ? mipHeight : height;
        desc.MipLevels = 1;
        desc.ArraySize = 1;
        // A typeless resource cannot be used by a staging texture; the concrete
        // copy format (R24_UNORM_X8_TYPELESS for D24S8, linear UNORM for sRGB) is
        // in the same DXGI type group and preserves the stored bytes.
        desc.Format = texture->copyFormat;
        desc.SampleDesc.Count = 1;
        desc.Usage = D3D11_USAGE_STAGING;
        desc.BindFlags = 0;
        desc.CPUAccessFlags = D3D11_CPU_ACCESS_READ;

        if (!device->readbackStaging
            || device->readbackWidth != desc.Width
            || device->readbackHeight != desc.Height
            || device->readbackFormat != desc.Format) {
            ComPtr<ID3D11Texture2D> created;
            const HRESULT createHr = device->device->CreateTexture2D(
                &desc, nullptr, created.GetAddressOf());
            if (FAILED(createHr)) {
                error = "CreateTexture2D(readback) failed: " + hresultToString(createHr);
                return false;
            }
            device->readbackStaging = std::move(created);
            device->readbackWidth = desc.Width;
            device->readbackHeight = desc.Height;
            device->readbackFormat = desc.Format;
        }
        stagingResource = device->readbackStaging.Get();
        const UINT subresource = mip + layer * texture->mipLevels;
        if (depthSource) {
            device->context->CopySubresourceRegion(
                stagingResource, 0, 0, 0, 0,
                texture->texture.Get(), subresource, nullptr);
        } else {
            D3D11_BOX box{};
            box.left = x;
            box.top = y;
            box.front = 0;
            box.right = x + width;
            box.bottom = y + height;
            box.back = 1;
            device->context->CopySubresourceRegion(
                stagingResource, 0, 0, 0, 0,
                texture->texture.Get(), subresource, &box);
        }
    }

    D3D11_MAPPED_SUBRESOURCE mapped{};
    hr = device->context->Map(
        stagingResource, 0, D3D11_MAP_READ, 0, &mapped);
    if (FAILED(hr)) {
        noteDeviceFailure(device, "Map(readback)", hr);
        error = "Map(readback) failed: " + hresultToString(hr) +
                deviceFailureSuffix(device);
        return false;
    }

    if (!buffer->hasShadow || buffer->shadow.size() != buffer->size) {
        buffer->shadow.assign(buffer->size, 0);
        buffer->hasShadow = true;
    }
    const UINT sourceRowPitch = mapped.RowPitch;
    const size_t sourceColumnOffset =
        depthSource ? static_cast<size_t>(x) * texture->bytesPerPixel : 0;
    const UINT sourceFirstRow = depthSource ? y : 0;
    for (UINT row = 0; row < height; ++row) {
        std::memcpy(
            buffer->shadow.data() + bufferOffset + row * rowBytes,
            static_cast<const uint8_t*>(mapped.pData)
                + static_cast<size_t>(sourceFirstRow + row) * sourceRowPitch
                + sourceColumnOffset,
            rowBytes);
    }
    device->context->Unmap(stagingResource, 0);

    // If the destination is currently write-mapped, keep the mapped memory
    // and its snapshot in step with the bytes just copied from the texture.
    publishShadowRangeToMap(buffer, bufferOffset, total);

    // The CPU shadow is what mapBuffer(read) returns.  The copied range is not
    // on the GPU, so remember it as dirty: a later writeToBuffer() push must
    // include it (otherwise only the later write's own range would be sent).
    if (total > 0) {
        const UINT copyEnd = bufferOffset + total;
        if (buffer->dirtyStart == Buffer::kNoDirty
            || bufferOffset < buffer->dirtyStart) {
            buffer->dirtyStart = bufferOffset;
        }
        if (copyEnd > buffer->dirtyEnd) {
            buffer->dirtyEnd = copyEnd;
        }
        buffer->validEnd = std::max(buffer->validEnd, copyEnd);
        markTexelDirtyRange(buffer, bufferOffset, total);
    }
    ++buffer->version;
    return true;
}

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
    std::string& error) {
    if (!source || !destination || source->closed || destination->closed) {
        error = "copyTextureToTexture: invalid texture";
        return false;
    }
    if (source->is3D || destination->is3D) {
        error = "copyTextureToTexture: volume textures are not supported";
        return false;
    }
    if (mip >= source->mipLevels || mip >= destination->mipLevels) {
        error = "copyTextureToTexture: mip out of range";
        return false;
    }
    if (source->copyFormat != destination->copyFormat) {
        error = "copyTextureToTexture: format mismatch";
        return false;
    }
    const UINT sourceWidth = mipDimension(source->width, mip);
    const UINT sourceHeight = mipDimension(source->height, mip);
    if (srcX > sourceWidth || srcY > sourceHeight ||
        width > sourceWidth - srcX || height > sourceHeight - srcY) {
        error = "copyTextureToTexture: source rect out of range";
        return false;
    }
    const UINT destinationWidth = mipDimension(destination->width, mip);
    const UINT destinationHeight = mipDimension(destination->height, mip);
    if (dstX > destinationWidth || dstY > destinationHeight ||
        width > destinationWidth - dstX ||
        height > destinationHeight - dstY) {
        error = "copyTextureToTexture: destination rect out of range";
        return false;
    }

    // D3D11 rejects a source box on a depth-stencil resource and requires
    // destination offsets of zero, so a depth copy is only valid when it
    // covers the whole subresource.  A depth-texture fallback copies the
    // entire screen, which is exactly that case.
    if (source->depth || destination->depth) {
        if (srcX != 0 || srcY != 0 || dstX != 0 || dstY != 0 ||
            width != sourceWidth || height != sourceHeight) {
            error = "copyTextureToTexture: depth copies must cover the whole subresource";
            return false;
        }
        if (sourceWidth != destinationWidth || sourceHeight != destinationHeight) {
            error = "copyTextureToTexture: depth copy size mismatch";
            return false;
        }
        source->device->context->CopySubresourceRegion(
            destination->texture.Get(), mip, 0, 0, 0,
            source->texture.Get(), mip, nullptr);
        return true;
    }

    D3D11_BOX box{};
    box.left = srcX;
    box.top = srcY;
    box.front = 0;
    box.right = srcX + width;
    box.bottom = srcY + height;
    box.back = 1;
    source->device->context->CopySubresourceRegion(
        destination->texture.Get(), mip, dstX, dstY, 0,
        source->texture.Get(), mip, &box);
    return true;
}

bool clearColorTexture(
    Device* device,
    Texture* texture,
    UINT32 argb,
    std::string& error) {
    if (!device || !texture || !texture->rtv) {
        error = "clearColorTexture: invalid color texture";
        return false;
    }
    const FLOAT color[4] = {
        ((argb >> 16) & 0xFF) / 255.0f,
        ((argb >> 8) & 0xFF) / 255.0f,
        (argb & 0xFF) / 255.0f,
        ((argb >> 24) & 0xFF) / 255.0f,
    };
    device->context->ClearRenderTargetView(texture->rtv.Get(), color);
    return true;
}

bool clearDepthStencilTexture(
    Device* device,
    Texture* texture,
    bool clearDepth,
    double depth,
    bool clearStencil,
    int stencil,
    std::string& error) {
    if (!device || !texture || !texture->dsv) {
        error = "clearDepthStencilTexture: invalid depth texture";
        return false;
    }
    UINT flags = 0;
    if (clearDepth) {
        flags |= D3D11_CLEAR_DEPTH;
    }
    if (clearStencil) {
        if (texture->dsvFormat == DXGI_FORMAT_D24_UNORM_S8_UINT) {
            flags |= D3D11_CLEAR_STENCIL;
        } else {
            // A depth-only target has no stencil plane; GL clearing stencil
            // on an incomplete attachment is a no-op rather than a failure.
            static bool warned = false;
            if (!warned) {
                warned = true;
                std::fprintf(
                    stderr,
                    "[dx11] stencil clear on a format without a stencil plane skipped\n");
            }
        }
    }
    if (flags == 0) {
        return true;
    }
    device->context->ClearDepthStencilView(
        texture->dsv.Get(), flags, static_cast<FLOAT>(depth),
        static_cast<UINT>(stencil) & 0xFFu);
    return true;
}

bool clearDepthTexture(
    Device* device,
    Texture* texture,
    double depth,
    std::string& error) {
    return clearDepthStencilTexture(
        device, texture, true, depth, false, 0, error);
}

bool clearRenderPassViews(
    Device* device,
    TextureView* colorView,
    bool clearColor,
    UINT32 colorValue,
    TextureView* depthView,
    bool clearDepth,
    double depthValue,
    std::string& error) {
    if (!device) {
        error = "clearRenderPassViews: invalid device";
        return false;
    }
    if (clearColor) {
        if (!colorView || !colorView->rtv) {
            error = "clearRenderPassViews: color view has no render-target view";
            return false;
        }
    }
    if (clearDepth) {
        if (!depthView || !depthView->dsv) {
            error = "clearRenderPassViews: depth view has no depth-stencil view";
            return false;
        }
    }
    if (clearColor) {
        const FLOAT value[4] = {
            ((colorValue >> 16) & 0xFF) / 255.0f,
            ((colorValue >> 8) & 0xFF) / 255.0f,
            (colorValue & 0xFF) / 255.0f,
            ((colorValue >> 24) & 0xFF) / 255.0f,
        };
        device->context->ClearRenderTargetView(colorView->rtv.Get(), value);
    }
    if (clearDepth) {
        device->context->ClearDepthStencilView(
            depthView->dsv.Get(), D3D11_CLEAR_DEPTH,
            static_cast<FLOAT>(depthValue), 0);
    }
    return true;
}

namespace {

// Defined with the pass state cache below; the clear fallback shares the same
// depth-stencil state cache.
uint64_t depthStencilKey(const D3D11_DEPTH_STENCIL_DESC& desc);
ID3D11DepthStencilState* getOrCreateDepthStencilState(
    Device* device, const D3D11_DEPTH_STENCIL_DESC& combined, uint64_t key);

// Defined with the render-pass state below; clears select the same view the
// pass would bind for GL_FRAMEBUFFER_SRGB.
ID3D11RenderTargetView* selectedRtv(TextureView* view, bool srgbWrite);

bool rectCoversView(const int* rect, UINT width, UINT height) {
    if (!rect) {
        return true;
    }
    const long long left = rect[0];
    const long long top = rect[1];
    const long long right =
        static_cast<long long>(rect[0]) + static_cast<long long>(rect[2]);
    const long long bottom =
        static_cast<long long>(rect[1]) + static_cast<long long>(rect[3]);
    return left <= 0 && top <= 0 &&
           right >= static_cast<long long>(width) &&
           bottom >= static_cast<long long>(height);
}

bool getClearBlendState(Device* device, UINT mask, ID3D11BlendState** out) {
    mask &= D3D11_COLOR_WRITE_ENABLE_ALL;
    auto it = device->clearBlendCache.find(mask);
    if (it != device->clearBlendCache.end()) {
        *out = it->second.Get();
        return true;
    }
    D3D11_BLEND_DESC desc{};
    desc.RenderTarget[0].BlendEnable = FALSE;
    desc.RenderTarget[0].RenderTargetWriteMask = static_cast<UINT8>(mask);
    ComPtr<ID3D11BlendState> created;
    const HRESULT hr = device->device->CreateBlendState(
        &desc, created.GetAddressOf());
    if (FAILED(hr)) {
        return false;
    }
    *out = created.Get();
    device->clearBlendCache.emplace(mask, std::move(created));
    return true;
}

bool getClearDepthStencilState(
    Device* device,
    bool depthEnable,
    bool depthWrite,
    bool stencilEnable,
    UINT stencilWriteMask,
    ID3D11DepthStencilState** out) {
    D3D11_DEPTH_STENCIL_DESC desc{};
    desc.DepthEnable = depthEnable ? TRUE : FALSE;
    desc.DepthWriteMask =
        depthWrite ? D3D11_DEPTH_WRITE_MASK_ALL : D3D11_DEPTH_WRITE_MASK_ZERO;
    desc.DepthFunc = D3D11_COMPARISON_ALWAYS;
    desc.StencilEnable = stencilEnable ? TRUE : FALSE;
    desc.StencilReadMask = 0xFF;
    desc.StencilWriteMask = static_cast<UINT8>(stencilWriteMask & 0xFF);
    desc.FrontFace.StencilFailOp = D3D11_STENCIL_OP_KEEP;
    desc.FrontFace.StencilDepthFailOp = D3D11_STENCIL_OP_KEEP;
    desc.FrontFace.StencilPassOp = D3D11_STENCIL_OP_REPLACE;
    desc.FrontFace.StencilFunc = D3D11_COMPARISON_ALWAYS;
    desc.BackFace = desc.FrontFace;
    *out = getOrCreateDepthStencilState(device, desc, depthStencilKey(desc));
    return *out != nullptr;
}

// Rect-aware masked clear fallback.  A fullscreen triangle writes SV_Depth and
// a constant colour; the rasterizer scissor limits the write to the requested
// region, the blend state carries the GL colour write mask, and the
// depth-stencil state carries the depth write mask plus a REPLACE stencil op.
bool clearViewRegionByDraw(
    Device* device,
    TextureView* colorView,
    bool clearColor,
    const FLOAT color[4],
    UINT colorMask,
    bool srgb,
    TextureView* depthView,
    bool clearDepth,
    FLOAT depthValue,
    bool depthMask,
    bool clearStencil,
    UINT stencilValue,
    UINT stencilMask,
    const int* rect,
    std::string& error) {
    if (!device->clearVs || !device->clearPs || !device->clearConstants ||
        !device->clearBlend || !device->clearDepth || !device->clearRaster) {
        error = "clearViewRegionByDraw: clear resources unavailable";
        return false;
    }
    Texture* sizeTexture = colorView ? colorView->texture : nullptr;
    UINT sizeMip = colorView ? colorView->baseMip : 0;
    if (!sizeTexture && depthView) {
        sizeTexture = depthView->texture;
        sizeMip = depthView->baseMip;
    }
    if (!sizeTexture) {
        return true;
    }
    const UINT width = mipDimension(sizeTexture->width, sizeMip);
    const UINT height = mipDimension(sizeTexture->height, sizeMip);

    LONG left = rect ? rect[0] : 0;
    LONG top = rect ? rect[1] : 0;
    LONG right = left + (rect ? rect[2] : static_cast<int>(width));
    LONG bottom = top + (rect ? rect[3] : static_cast<int>(height));
    left = std::max<LONG>(left, 0);
    top = std::max<LONG>(top, 0);
    right = std::min<LONG>(right, static_cast<LONG>(width));
    bottom = std::min<LONG>(bottom, static_cast<LONG>(height));
    if (right <= left || bottom <= top) {
        return true;
    }

    struct ClearConstants {
        FLOAT color[4];
        FLOAT depth;
        FLOAT padding[3];
    } constants{};
    std::memcpy(constants.color, color, sizeof(constants.color));
    constants.depth = depthValue;

    ID3D11DeviceContext* context = device->context.Get();
    D3D11_MAPPED_SUBRESOURCE mapped{};
    HRESULT hr = context->Map(
        device->clearConstants.Get(), 0, D3D11_MAP_WRITE_DISCARD, 0, &mapped);
    if (FAILED(hr)) {
        noteDeviceFailure(device, "Map(clear constants)", hr);
        error = "Map(clear constants) failed: " + hresultToString(hr) +
                deviceFailureSuffix(device);
        return false;
    }
    std::memcpy(mapped.pData, &constants, sizeof(constants));
    context->Unmap(device->clearConstants.Get(), 0);

    unbindPixelAndVertexResources(device);

    ID3D11RenderTargetView* rtv =
        clearColor ? selectedRtv(colorView, srgb) : nullptr;
    ID3D11DepthStencilView* dsv =
        (clearDepth || clearStencil) && depthView ? depthView->dsv.Get() : nullptr;
    context->OMSetRenderTargets(clearColor ? 1 : 0, clearColor ? &rtv : nullptr, dsv);

    D3D11_VIEWPORT viewport{};
    viewport.Width = static_cast<FLOAT>(width);
    viewport.Height = static_cast<FLOAT>(height);
    viewport.MinDepth = 0.0f;
    viewport.MaxDepth = 1.0f;
    context->RSSetViewports(1, &viewport);

    D3D11_RECT scissor{};
    scissor.left = left;
    scissor.top = top;
    scissor.right = right;
    scissor.bottom = bottom;
    context->RSSetScissorRects(1, &scissor);

    ID3D11BlendState* blend = device->clearBlend.Get();
    if (clearColor) {
        if (!getClearBlendState(device, colorMask, &blend)) {
            error = "clearViewRegionByDraw: CreateBlendState failed";
            return false;
        }
    }
    context->OMSetBlendState(blend, nullptr, 0xFFFFFFFF);

    ID3D11DepthStencilState* depthState = nullptr;
    if (clearDepth || clearStencil) {
        if (!getClearDepthStencilState(
                device, clearDepth, clearDepth && depthMask,
                clearStencil, stencilMask, &depthState)) {
            error = "clearViewRegionByDraw: CreateDepthStencilState failed";
            return false;
        }
        context->OMSetDepthStencilState(depthState, stencilValue & 0xFFu);
    } else {
        context->OMSetDepthStencilState(device->clearDepth.Get(), 0);
    }
    device->dssExternal = true;
    context->RSSetState(device->clearRaster.Get());

    ID3D11Buffer* constantsBuffer = device->clearConstants.Get();
    context->IASetInputLayout(nullptr);
    context->IASetPrimitiveTopology(D3D11_PRIMITIVE_TOPOLOGY_TRIANGLELIST);
    context->IASetIndexBuffer(nullptr, DXGI_FORMAT_UNKNOWN, 0);
    context->IASetVertexBuffers(0, 0, nullptr, nullptr, nullptr);
    context->VSSetShader(device->clearVs.Get(), nullptr, 0);
    context->PSSetShader(device->clearPs.Get(), nullptr, 0);
    context->PSSetConstantBuffers(0, 1, &constantsBuffer);
    context->Draw(3, 0);

    // Leave a neutral state behind; clear calls always happen outside a
    // render pass, and the next pass binds its own state.
    context->OMSetRenderTargets(0, nullptr, nullptr);
    context->VSSetShader(nullptr, nullptr, 0);
    context->PSSetShader(nullptr, nullptr, 0);
    context->IASetInputLayout(nullptr);
    return true;
}

}  // namespace

bool clearColorViewEx(
    Device* device,
    TextureView* view,
    const float color[4],
    const int* rect,
    UINT mask,
    bool srgb,
    std::string& error) {
    if (!device || !view || !view->texture) {
        error = "clearColorViewEx: invalid view";
        return false;
    }
    mask &= D3D11_COLOR_WRITE_ENABLE_ALL;
    if (mask == 0) {
        return true;
    }
    const UINT width = mipDimension(view->texture->width, view->baseMip);
    const UINT height = mipDimension(view->texture->height, view->baseMip);
    if (rectCoversView(rect, width, height) &&
        mask == D3D11_COLOR_WRITE_ENABLE_ALL &&
        selectedRtv(view, srgb)) {
        device->context->ClearRenderTargetView(selectedRtv(view, srgb), color);
        return true;
    }
    const FLOAT clearColor[4] = {color[0], color[1], color[2], color[3]};
    return clearViewRegionByDraw(
        device, view, true, clearColor, mask, srgb,
        nullptr, false, 0.0f, false, false, 0, 0, rect, error);
}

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
    std::string& error) {
    if (!device || !view || !view->texture || !view->dsv) {
        error = "clearDepthStencilViewEx: invalid view";
        return false;
    }
    const bool hasStencil =
        view->texture->dsvFormat == DXGI_FORMAT_D24_UNORM_S8_UINT;
    if (clearStencil && !hasStencil) {
        static bool warned = false;
        if (!warned) {
            warned = true;
            std::fprintf(
                stderr,
                "[dx11] stencil clear on a format without a stencil plane skipped\n");
        }
        clearStencil = false;
    }
    const UINT stencilMask = static_cast<UINT>(stencilWriteMask) & 0xFFu;
    if (!clearDepth || !depthMask) {
        clearDepth = false;
    }
    if (!clearStencil || stencilMask == 0) {
        clearStencil = false;
    }
    if (!clearDepth && !clearStencil) {
        return true;
    }
    const UINT width = mipDimension(view->texture->width, view->baseMip);
    const UINT height = mipDimension(view->texture->height, view->baseMip);
    if (rectCoversView(rect, width, height) &&
        (!clearStencil || stencilMask == 0xFFu)) {
        UINT flags = 0;
        if (clearDepth) {
            flags |= D3D11_CLEAR_DEPTH;
        }
        if (clearStencil) {
            flags |= D3D11_CLEAR_STENCIL;
        }
        device->context->ClearDepthStencilView(
            view->dsv.Get(), flags, depth, static_cast<UINT>(stencil) & 0xFFu);
        return true;
    }
    return clearViewRegionByDraw(
        device, nullptr, false, nullptr, 0, false,
        view, clearDepth, depth, depthMask, clearStencil,
        static_cast<UINT>(stencil) & 0xFFu, stencilMask, rect, error);
}

namespace {

// Rect-aware clear fallback.  ID3D11DeviceContext1::ClearView is an optional
// driver capability (and may be missing entirely on the D3D11.0 runtime), so
// emulate the GL scissored clear with a fullscreen triangle that writes
// SV_Depth and a constant colour.  The rasterizer scissor limits the write to
// the requested region.
bool clearRegionByDraw(
    Device* device,
    Texture* color,
    const FLOAT colorValue[4],
    Texture* depth,
    FLOAT depthValue,
    const int* rect,
    std::string& error) {
    if (!device->clearVs || !device->clearPs || !device->clearConstants ||
        !device->clearBlend || !device->clearDepth || !device->clearRaster) {
        error = "clearRegionByDraw: clear resources unavailable";
        return false;
    }

    LONG left = rect[0];
    LONG top = rect[1];
    LONG right = left + rect[2];
    LONG bottom = top + rect[3];
    const LONG maxWidth = static_cast<LONG>(color->width);
    const LONG maxHeight = static_cast<LONG>(color->height);
    left = std::max<LONG>(left, 0);
    top = std::max<LONG>(top, 0);
    right = std::min<LONG>(right, maxWidth);
    bottom = std::min<LONG>(bottom, maxHeight);
    if (right <= left || bottom <= top) {
        return true;
    }

    struct ClearConstants {
        FLOAT color[4];
        FLOAT depth;
        FLOAT padding[3];
    } constants{};
    std::memcpy(constants.color, colorValue, sizeof(constants.color));
    constants.depth = depthValue;

    ID3D11DeviceContext* context = device->context.Get();
    D3D11_MAPPED_SUBRESOURCE mapped{};
    HRESULT hr = context->Map(
        device->clearConstants.Get(), 0, D3D11_MAP_WRITE_DISCARD, 0, &mapped);
    if (FAILED(hr)) {
        noteDeviceFailure(device, "Map(clear constants)", hr);
        error = "Map(clear constants) failed: " + hresultToString(hr) +
                deviceFailureSuffix(device);
        return false;
    }
    std::memcpy(mapped.pData, &constants, sizeof(constants));
    context->Unmap(device->clearConstants.Get(), 0);

    // The colour/depth attachments must not also be bound as SRVs.
    unbindPixelAndVertexResources(device);

    ID3D11RenderTargetView* rtv = color->rtv.Get();
    ID3D11DepthStencilView* dsv = depth->dsv.Get();
    context->OMSetRenderTargets(1, &rtv, dsv);

    D3D11_VIEWPORT viewport{};
    viewport.Width = static_cast<FLOAT>(color->width);
    viewport.Height = static_cast<FLOAT>(color->height);
    viewport.MinDepth = 0.0f;
    viewport.MaxDepth = 1.0f;
    context->RSSetViewports(1, &viewport);

    D3D11_RECT scissor{};
    scissor.left = left;
    scissor.top = top;
    scissor.right = right;
    scissor.bottom = bottom;
    context->RSSetScissorRects(1, &scissor);

    context->OMSetBlendState(device->clearBlend.Get(), nullptr, 0xFFFFFFFF);
    context->OMSetDepthStencilState(device->clearDepth.Get(), 0);
    device->dssExternal = true;
    context->RSSetState(device->clearRaster.Get());

    ID3D11Buffer* constantsBuffer = device->clearConstants.Get();
    context->IASetInputLayout(nullptr);
    context->IASetPrimitiveTopology(D3D11_PRIMITIVE_TOPOLOGY_TRIANGLELIST);
    context->IASetIndexBuffer(nullptr, DXGI_FORMAT_UNKNOWN, 0);
    context->IASetVertexBuffers(0, 0, nullptr, nullptr, nullptr);
    context->VSSetShader(device->clearVs.Get(), nullptr, 0);
    context->PSSetShader(device->clearPs.Get(), nullptr, 0);
    context->PSSetConstantBuffers(0, 1, &constantsBuffer);
    context->Draw(3, 0);

    // Leave a neutral state behind; clear calls always happen outside a
    // render pass, and the next pass binds its own state.
    context->OMSetRenderTargets(0, nullptr, nullptr);
    context->VSSetShader(nullptr, nullptr, 0);
    context->PSSetShader(nullptr, nullptr, 0);
    context->IASetInputLayout(nullptr);
    return true;
}

}  // namespace

bool clearColorAndDepthTexture(
    Device* device,
    Texture* color,
    UINT32 argb,
    Texture* depth,
    double depthValue,
    const int* rect,
    std::string& error) {
    if (!device || !color || !color->rtv || !depth || !depth->dsv) {
        error = "clearColorAndDepthTexture: invalid textures";
        return false;
    }
    const FLOAT colorValue[4] = {
        ((argb >> 16) & 0xFF) / 255.0f,
        ((argb >> 8) & 0xFF) / 255.0f,
        (argb & 0xFF) / 255.0f,
        ((argb >> 24) & 0xFF) / 255.0f,
    };
    const FLOAT depthClear[4] = {static_cast<FLOAT>(depthValue), 0.0f, 0.0f, 0.0f};

    if (!rect) {
        device->context->ClearRenderTargetView(color->rtv.Get(), colorValue);
        device->context->ClearDepthStencilView(
            depth->dsv.Get(), D3D11_CLEAR_DEPTH, static_cast<FLOAT>(depthValue), 0);
        return true;
    }

    // GL clear/scissor rects use a bottom-left origin, but the global Y flip
    // in every vertex shader makes the render-target memory layout match GL's,
    // so the rect maps directly to D3D's top-left coordinates.
    if (device->clearViewSupported && device->featureLevel >= D3D_FEATURE_LEVEL_11_0) {
        D3D11_RECT colorRect{};
        colorRect.left = rect[0];
        colorRect.top = rect[1];
        colorRect.right = rect[0] + rect[2];
        colorRect.bottom = rect[1] + rect[3];

        D3D11_RECT depthRect{};
        depthRect.left = rect[0];
        depthRect.top = rect[1];
        depthRect.right = rect[0] + rect[2];
        depthRect.bottom = rect[1] + rect[3];

        device->context1->ClearView(color->rtv.Get(), colorValue, &colorRect, 1);
        device->context1->ClearView(depth->dsv.Get(), depthClear, &depthRect, 1);
        return true;
    }

    return clearRegionByDraw(
        device, color, colorValue, depth, static_cast<FLOAT>(depthValue),
        rect, error);
}

// ---------------------------------------------------------------------------
// Pipelines
// ---------------------------------------------------------------------------
namespace {

// Optimization level a stage is compiled at.  Levels 1 and 2 are used for
// stages whose HLSL was size-bounded by the Java compile policy (compact
// SPIR-V or raw glslang); level 3 is the default for ordinary stages.  Control
// flow is left to fxc and the failure-driven [loop] retry: PREFER_FLOW_CONTROL
// is not set, because it steers fxc away from unrolling loops that compact
// SPIR-V left dynamic and costs WARP extra branches.
UINT stageCompileFlags(int level) {
    switch (level) {
        case 1:
            return D3DCOMPILE_OPTIMIZATION_LEVEL1;
        case 2:
            return D3DCOMPILE_OPTIMIZATION_LEVEL2;
        case 3:
            return D3DCOMPILE_OPTIMIZATION_LEVEL3;
        default:
            return D3DCOMPILE_OPTIMIZATION_LEVEL3;
    }
}

}  // namespace

Pipeline* createPipeline(
    Device* device, const PipelineDesc& desc,
    int vertexOptimization, int fragmentOptimization,
    std::string& error) {
    if (!device) {
        error = "createPipeline: no device";
        return nullptr;
    }
    // b13 carries the per-draw vertex-ID offset for shaders that read
    // gl_VertexID, so no pipeline uniform buffer may occupy that register.
    if (desc.usesVertexId
        && desc.uniformBufferSizes.size()
            >= D3D11_COMMONSHADER_CONSTANT_BUFFER_API_SLOT_COUNT) {
        error = "createPipeline: vertex-ID offset reserves constant register b13";
        return nullptr;
    }

    // fxc's optimizer time grows super-linearly with function size.  The Java
    // side requests lower levels for stages that exceeded the performance
    // HLSL budget and were retranslated from compact SPIR-V or raw glslang;
    // the level is per stage so a huge pixel shader cannot downgrade a small
    // vertex shader.  Loops that fxc still refuses to unroll are annotated by
    // the Java-side failure-driven retry rather than pre-emptively pinned.
    const UINT vsFlags = stageCompileFlags(vertexOptimization);
    const UINT psFlags = stageCompileFlags(fragmentOptimization);

    ComPtr<ID3DBlob> vsBlob;
    ComPtr<ID3DBlob> psBlob;
    if (!compileStage(device->compiler, desc.vertexHlsl, desc.name + ".vs", "main",
                      true, device->featureLevel, vsFlags, vsBlob, error)) {
        return nullptr;
    }
    if (!compileStage(device->compiler, desc.fragmentHlsl, desc.name + ".ps", "main",
                      false, device->featureLevel, psFlags, psBlob, error)) {
        return nullptr;
    }

    Pipeline* pipeline = new Pipeline();
    pipeline->device = device;
    pipeline->topology = desc.topology;
    pipeline->usesVertexId = desc.usesVertexId;
    pipeline->stride = desc.stride;
    for (UINT i = 0; i < 16; ++i) {
        pipeline->slotStrides[i] = i == 0 ? desc.stride : 0;
    }
    for (size_t i = 0; i < desc.slotStrides.size() && i < 16; ++i) {
        pipeline->slotStrides[i] = desc.slotStrides[i];
    }
    pipeline->nameId = static_cast<uint32_t>(device->pipelineNames.size());
    device->pipelineNames.push_back(desc.name);

    HRESULT hr = device->device->CreateVertexShader(
        vsBlob->GetBufferPointer(), vsBlob->GetBufferSize(), nullptr,
        pipeline->vs.GetAddressOf());
    if (FAILED(hr)) {
        noteDeviceFailure(device, "CreateVertexShader", hr);
        error = "CreateVertexShader failed: " + hresultToString(hr) +
                deviceFailureSuffix(device);
        destroyPipeline(pipeline);
        return nullptr;
    }
    hr = device->device->CreatePixelShader(
        psBlob->GetBufferPointer(), psBlob->GetBufferSize(), nullptr,
        pipeline->ps.GetAddressOf());
    if (FAILED(hr)) {
        noteDeviceFailure(device, "CreatePixelShader", hr);
        error = "CreatePixelShader failed: " + hresultToString(hr) +
                deviceFailureSuffix(device);
        destroyPipeline(pipeline);
        return nullptr;
    }

    if (!desc.inputs.empty()) {
        std::vector<D3D11_INPUT_ELEMENT_DESC> elements;
        elements.reserve(desc.inputs.size());
        for (const InputElement& input : desc.inputs) {
            D3D11_INPUT_ELEMENT_DESC element{};
            element.SemanticName = input.semantic.c_str();
            element.SemanticIndex = input.semanticIndex;
            element.Format = input.format;
            element.InputSlot = input.inputSlot;
            element.AlignedByteOffset = input.offset;
            element.InputSlotClass = input.slotClass;
            element.InstanceDataStepRate = input.stepRate;
            elements.push_back(element);
        }
        hr = device->device->CreateInputLayout(
            elements.data(), static_cast<UINT>(elements.size()),
            vsBlob->GetBufferPointer(), vsBlob->GetBufferSize(),
            pipeline->inputLayout.GetAddressOf());
        if (FAILED(hr)) {
            noteDeviceFailure(device, "CreateInputLayout", hr);
            error = "CreateInputLayout failed: " + hresultToString(hr) +
                    deviceFailureSuffix(device);
            destroyPipeline(pipeline);
            return nullptr;
        }
    }

    D3D11_BLEND_DESC blend{};
    blend.AlphaToCoverageEnable = FALSE;
    if (!desc.blendTargets.empty()) {
        blend.IndependentBlendEnable = TRUE;
        for (size_t i = 0; i < D3D11_SIMULTANEOUS_RENDER_TARGET_COUNT; ++i) {
            D3D11_RENDER_TARGET_BLEND_DESC& target = blend.RenderTarget[i];
            if (i >= desc.blendTargets.size()) {
                target.RenderTargetWriteMask = 0;
                continue;
            }
            const PipelineDesc::BlendTargetDesc& source = desc.blendTargets[i];
            target.BlendEnable = source.blend ? TRUE : FALSE;
            target.SrcBlend = source.srcColor;
            target.DestBlend = source.dstColor;
            target.BlendOp = source.opColor;
            target.SrcBlendAlpha = source.srcAlpha;
            target.DestBlendAlpha = source.dstAlpha;
            target.BlendOpAlpha = source.opAlpha;
            target.RenderTargetWriteMask =
                source.writeMask & D3D11_COLOR_WRITE_ENABLE_ALL;
        }
    } else {
        blend.IndependentBlendEnable = FALSE;
        D3D11_RENDER_TARGET_BLEND_DESC& target = blend.RenderTarget[0];
        target.BlendEnable = desc.blend ? TRUE : FALSE;
        target.SrcBlend = desc.srcColor;
        target.DestBlend = desc.dstColor;
        target.BlendOp = D3D11_BLEND_OP_ADD;
        target.SrcBlendAlpha = desc.srcAlpha;
        target.DestBlendAlpha = desc.dstAlpha;
        target.BlendOpAlpha = D3D11_BLEND_OP_ADD;
        target.RenderTargetWriteMask = desc.colorWriteMask & D3D11_COLOR_WRITE_ENABLE_ALL;
    }
    hr = device->device->CreateBlendState(&blend, pipeline->blendState.GetAddressOf());
    if (FAILED(hr)) {
        error = "CreateBlendState failed: " + hresultToString(hr);
        destroyPipeline(pipeline);
        return nullptr;
    }

    D3D11_DEPTH_STENCIL_DESC depth{};
    depth.DepthEnable = desc.depthTest ? TRUE : FALSE;
    depth.DepthWriteMask = desc.depthWrite ? D3D11_DEPTH_WRITE_MASK_ALL
                                           : D3D11_DEPTH_WRITE_MASK_ZERO;
    depth.DepthFunc = desc.depthFunc;
    depth.StencilEnable = FALSE;
    pipeline->depthDesc = depth;
    hr = device->device->CreateDepthStencilState(
        &depth, pipeline->depthState.GetAddressOf());
    if (FAILED(hr)) {
        error = "CreateDepthStencilState failed: " + hresultToString(hr);
        destroyPipeline(pipeline);
        return nullptr;
    }

    D3D11_RASTERIZER_DESC raster{};
    raster.FillMode = desc.fillMode;
    raster.CullMode = desc.cull ? D3D11_CULL_BACK : D3D11_CULL_NONE;
    // The Java layer negates gl_Position.y in every vertex shader, which
    // reverses triangle winding, so D3D's default clockwise front face is
    // already correct.
    raster.FrontCounterClockwise = FALSE;
    raster.DepthBias = desc.depthBias;
    raster.DepthBiasClamp = 0.0f;
    raster.SlopeScaledDepthBias = desc.slopeScaledDepthBias;
    raster.DepthClipEnable = TRUE;
    // Scissor is always enabled; a disabled GL scissor becomes a full-target
    // rectangle.  This avoids a second rasterizer state per pipeline.
    raster.ScissorEnable = TRUE;
    raster.MultisampleEnable = FALSE;
    raster.AntialiasedLineEnable = FALSE;
    hr = device->device->CreateRasterizerState(
        &raster, pipeline->rasterState.GetAddressOf());
    if (FAILED(hr)) {
        error = "CreateRasterizerState failed: " + hresultToString(hr);
        destroyPipeline(pipeline);
        return nullptr;
    }

    pipeline->constantBuffers.resize(desc.uniformBufferSizes.size());
    pipeline->constantBufferSizes.resize(desc.uniformBufferSizes.size());
    pipeline->uniformSnapshots.resize(desc.uniformBufferSizes.size());
    pipeline->uniformSnapshotValid.assign(desc.uniformBufferSizes.size(), 0);
    pipeline->uniformStaging.resize(desc.uniformBufferSizes.size());
    for (size_t slot = 0; slot < desc.uniformBufferSizes.size(); ++slot) {
        UINT size = desc.uniformBufferSizes[slot];
        size = std::max<UINT>(size, 16);
        size = (size + 15) & ~15u;
        size = std::min<UINT>(size, D3D11_REQ_CONSTANT_BUFFER_ELEMENT_COUNT * 16);
        pipeline->constantBufferSizes[slot] = size;

        D3D11_BUFFER_DESC bufferDesc{};
        bufferDesc.ByteWidth = size;
        bufferDesc.Usage = D3D11_USAGE_DEFAULT;
        bufferDesc.BindFlags = D3D11_BIND_CONSTANT_BUFFER;
        bufferDesc.CPUAccessFlags = 0;
        hr = device->device->CreateBuffer(
            &bufferDesc, nullptr, pipeline->constantBuffers[slot].GetAddressOf());
        if (FAILED(hr)) {
            error = "CreateBuffer(constant slot " + std::to_string(slot) +
                    ") failed: " + hresultToString(hr);
            destroyPipeline(pipeline);
            return nullptr;
        }
        pipeline->uniformStaging[slot].assign(size, 0);
    }

    return pipeline;
}

void destroyPipeline(Pipeline* pipeline) {
    if (!pipeline) {
        return;
    }
    for (RenderPass* pass : pipeline->device->openPasses) {
        if (pass->pipeline == pipeline) {
            pass->pipeline = nullptr;
        }
    }
    pipeline->constantBuffers.clear();
    pipeline->constantBufferSizes.clear();
    pipeline->rasterState.Reset();
    pipeline->depthState.Reset();
    pipeline->blendState.Reset();
    pipeline->inputLayout.Reset();
    pipeline->ps.Reset();
    pipeline->vs.Reset();
    delete pipeline;
}

// ---------------------------------------------------------------------------
// Compute (feature level 11.0+)
// ---------------------------------------------------------------------------
bool supportsUavFormat(Device* device, int format) {
    if (!device || device->featureLevel < D3D_FEATURE_LEVEL_11_0) {
        return false;
    }
    const FormatInfo info = formatInfo(format);
    if (info.resource == DXGI_FORMAT_UNKNOWN || info.depth) {
        return false;
    }
    UINT support = 0;
    const HRESULT hr = device->device->CheckFormatSupport(info.resource, &support);
    return SUCCEEDED(hr) &&
           (support & D3D11_FORMAT_SUPPORT_TYPED_UNORDERED_ACCESS_VIEW) != 0;
}

namespace {

// Returns the cached typed UAV for one mip/layer pair, creating it on first
// use.  The resource must have been created with BIND_UNORDERED_ACCESS (the
// Java layer sets USAGE_STORAGE_IMAGE only when the format supports it).
ID3D11UnorderedAccessView* getOrCreateUav(Texture* texture, UINT mip, int layer) {
    if (!texture || !texture->resource() || texture->depth) {
        return nullptr;
    }
    if (mip >= texture->mipLevels) {
        return nullptr;
    }
    if (!texture->is3D && layer >= static_cast<int>(texture->depthOrLayers)) {
        return nullptr;
    }
    for (const TextureUav& entry : texture->uavs) {
        if (entry.mip == mip && entry.layer == layer) {
            return entry.uav.Get();
        }
    }

    D3D11_UNORDERED_ACCESS_VIEW_DESC desc{};
    desc.Format = texture->srvFormat;
    if (texture->is3D) {
        desc.ViewDimension = D3D11_UAV_DIMENSION_TEXTURE3D;
        desc.Texture3D.MipSlice = mip;
        desc.Texture3D.FirstWSlice = 0;
        desc.Texture3D.WSize = mipDimension(texture->depthOrLayers, mip);
    } else if (texture->depthOrLayers > 1) {
        desc.ViewDimension = D3D11_UAV_DIMENSION_TEXTURE2DARRAY;
        desc.Texture2DArray.MipSlice = mip;
        if (layer >= 0) {
            desc.Texture2DArray.FirstArraySlice = static_cast<UINT>(layer);
            desc.Texture2DArray.ArraySize = 1;
        } else {
            desc.Texture2DArray.FirstArraySlice = 0;
            desc.Texture2DArray.ArraySize = texture->depthOrLayers;
        }
    } else {
        desc.ViewDimension = D3D11_UAV_DIMENSION_TEXTURE2D;
        desc.Texture2D.MipSlice = mip;
    }

    TextureUav entry;
    entry.mip = mip;
    entry.layer = texture->is3D ? -1
                 : texture->depthOrLayers > 1 ? layer : -1;
    const HRESULT hr = texture->device->device->CreateUnorderedAccessView(
        texture->resource(), &desc, entry.uav.GetAddressOf());
    if (FAILED(hr)) {
        return nullptr;
    }
    texture->uavs.push_back(std::move(entry));
    return texture->uavs.back().uav.Get();
}

bool ensureConstantBuffer(
    Device* device, ComPtr<ID3D11Buffer>& buffer, UINT& currentSize, UINT needed,
    std::string& error) {
    needed = std::max<UINT>(needed, 16u);
    needed = (needed + 15u) & ~15u;
    needed = std::min<UINT>(needed, D3D11_REQ_CONSTANT_BUFFER_ELEMENT_COUNT * 16);
    if (buffer && currentSize >= needed) {
        return true;
    }
    D3D11_BUFFER_DESC desc{};
    desc.ByteWidth = needed;
    desc.Usage = D3D11_USAGE_DYNAMIC;
    desc.BindFlags = D3D11_BIND_CONSTANT_BUFFER;
    desc.CPUAccessFlags = D3D11_CPU_ACCESS_WRITE;
    ComPtr<ID3D11Buffer> grown;
    const HRESULT hr = device->device->CreateBuffer(
        &desc, nullptr, grown.GetAddressOf());
    if (FAILED(hr)) {
        error = "CreateBuffer(compute constant) failed: " + hresultToString(hr);
        return false;
    }
    buffer = std::move(grown);
    currentSize = needed;
    return true;
}

}  // namespace

ComputePipeline* createComputePipeline(
    Device* device,
    const std::string& name,
    const std::string& hlsl,
    const std::vector<UINT>& uniformSizes,
    std::string& error) {
    if (!device) {
        error = "createComputePipeline: no device";
        return nullptr;
    }
    if (device->featureLevel < D3D_FEATURE_LEVEL_11_0) {
        error = "createComputePipeline: compute requires feature level 11.0";
        return nullptr;
    }

    ComPtr<ID3DBlob> blob;
    if (!compileShader(device->compiler, hlsl, name.empty() ? "compute" : name.c_str(),
                       "main", "cs_5_0", D3DCOMPILE_OPTIMIZATION_LEVEL3, blob, error)) {
        return nullptr;
    }

    ComputePipeline* pipeline = new ComputePipeline();
    pipeline->device = device;
    pipeline->name = name;

    HRESULT hr = device->device->CreateComputeShader(
        blob->GetBufferPointer(), blob->GetBufferSize(), nullptr,
        pipeline->cs.GetAddressOf());
    if (FAILED(hr)) {
        noteDeviceFailure(device, "CreateComputeShader", hr);
        error = "CreateComputeShader failed: " + hresultToString(hr) +
                deviceFailureSuffix(device);
        destroyComputePipeline(pipeline);
        return nullptr;
    }

    pipeline->constantBuffers.resize(uniformSizes.size());
    pipeline->constantBufferSizes.resize(uniformSizes.size());
    for (size_t slot = 0; slot < uniformSizes.size(); ++slot) {
        UINT size = std::max<UINT>(uniformSizes[slot], 16);
        size = std::min<UINT>(size, D3D11_REQ_CONSTANT_BUFFER_ELEMENT_COUNT * 16);
        if (!ensureConstantBuffer(
                device, pipeline->constantBuffers[slot],
                pipeline->constantBufferSizes[slot], size, error)) {
            destroyComputePipeline(pipeline);
            return nullptr;
        }
    }
    return pipeline;
}

void destroyComputePipeline(ComputePipeline* pipeline) {
    if (!pipeline) {
        return;
    }
    pipeline->constantBuffers.clear();
    pipeline->constantBufferSizes.clear();
    pipeline->cs.Reset();
    delete pipeline;
}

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
    std::string& error) {
    if (!device || !pipeline || !pipeline->cs) {
        error = "dispatchCompute: invalid pipeline";
        return false;
    }
    if (groupsX == 0 || groupsY == 0 || groupsZ == 0) {
        return true;
    }
    if (groupsX > D3D11_CS_DISPATCH_MAX_THREAD_GROUPS_PER_DIMENSION ||
        groupsY > D3D11_CS_DISPATCH_MAX_THREAD_GROUPS_PER_DIMENSION ||
        groupsZ > D3D11_CS_DISPATCH_MAX_THREAD_GROUPS_PER_DIMENSION) {
        error = "dispatchCompute: work-group count exceeds the D3D11 limit";
        return false;
    }

    ID3D11DeviceContext* context = device->context.Get();

    // Create every requested UAV before binding anything.  A failed view
    // creation must abort the dispatch instead of leaving the shader's writes
    // silently unbound (for example an sRGB or unsupported image format).
    const size_t uavCount = std::min(
        std::min(uavTextures.size(), uavSlots.size()),
        std::min(uavMips.size(), uavLayers.size()));
    UINT maxUavSlot = 0;
    for (size_t i = 0; i < uavCount; ++i) {
        if (uavSlots[i] >= D3D11_PS_CS_UAV_REGISTER_COUNT) {
            error = "dispatchCompute: storage image slot out of range";
            return false;
        }
        maxUavSlot = std::max(maxUavSlot, uavSlots[i]);
    }
    // Fixed register arrays: dispatchCompute is called for every compute
    // image draw and per-call heap vectors showed up in allocation profiles.
    std::array<ID3D11UnorderedAccessView*, D3D11_PS_CS_UAV_REGISTER_COUNT>
        uavArray{};
    UINT uavArraySize = 0;
    if (uavCount > 0) {
        uavArraySize = maxUavSlot + 1;
        for (size_t i = 0; i < uavCount; ++i) {
            ID3D11UnorderedAccessView* uav = getOrCreateUav(
                uavTextures[i], uavMips[i], uavLayers[i]);
            if (!uav) {
                error = "dispatchCompute: could not create a typed UAV for storage image "
                        "slot " + std::to_string(uavSlots[i]) +
                        " (mip " + std::to_string(uavMips[i]) + ")";
                return false;
            }
            uavArray[uavSlots[i]] = uav;
        }
    }

    // Uniform slot 0 is the synthetic GlCompatUniforms block.  Constant
    // buffers are DYNAMIC like the graphics path: map/discard, copy, unmap.
    const UINT constantCount = static_cast<UINT>(std::min<size_t>(
        pipeline->constantBuffers.size(),
        D3D11_COMMONSHADER_CONSTANT_BUFFER_API_SLOT_COUNT));
    if (constantCount > 0 && uniformData != nullptr && uniformLength > 0) {
        if (!ensureConstantBuffer(
                device, pipeline->constantBuffers[0],
                pipeline->constantBufferSizes[0], uniformLength, error)) {
            return false;
        }
        D3D11_MAPPED_SUBRESOURCE mapped{};
        const HRESULT hr = context->Map(
            pipeline->constantBuffers[0].Get(), 0, D3D11_MAP_WRITE_DISCARD, 0, &mapped);
        if (FAILED(hr)) {
            error = "dispatchCompute: Map failed: " + hresultToString(hr);
            return false;
        }
        const UINT copySize = std::min<UINT>(uniformLength, pipeline->constantBufferSizes[0]);
        std::memcpy(mapped.pData, uniformData, copySize);
        if (copySize < pipeline->constantBufferSizes[0]) {
            std::memset(
                static_cast<uint8_t*>(mapped.pData) + copySize, 0,
                pipeline->constantBufferSizes[0] - copySize);
        }
        context->Unmap(pipeline->constantBuffers[0].Get(), 0);
    }

    std::array<ID3D11Buffer*, D3D11_COMMONSHADER_CONSTANT_BUFFER_API_SLOT_COUNT>
        constantBuffers{};
    if (constantCount > 0) {
        for (UINT i = 0; i < constantCount; ++i) {
            constantBuffers[i] = pipeline->constantBuffers[i].Get();
        }
        context->CSSetConstantBuffers(0, constantCount, constantBuffers.data());
    }

    UINT maxSrvSlot = 0;
    const size_t srvCount = std::min(srvViews.size(), srvSlots.size());
    for (size_t i = 0; i < srvCount; ++i) {
        if (srvSlots[i] >= D3D11_COMMONSHADER_INPUT_RESOURCE_SLOT_COUNT) {
            error = "dispatchCompute: sampled image slot out of range";
            return false;
        }
        maxSrvSlot = std::max(maxSrvSlot, srvSlots[i]);
    }
    UINT maxSamplerSlot = 0;
    const size_t samplerCount = std::min(samplers.size(), samplerSlots.size());
    for (size_t i = 0; i < samplerCount; ++i) {
        if (samplerSlots[i] >= D3D11_COMMONSHADER_SAMPLER_SLOT_COUNT) {
            error = "dispatchCompute: sampler slot out of range";
            return false;
        }
        maxSamplerSlot = std::max(maxSamplerSlot, samplerSlots[i]);
    }

    // Sparse GL binding points map onto contiguous D3D11 register arrays; the
    // unused entries stay null.
    std::array<ID3D11ShaderResourceView*, D3D11_COMMONSHADER_INPUT_RESOURCE_SLOT_COUNT>
        srvArray{};
    UINT srvArraySize = 0;
    if (srvCount > 0) {
        srvArraySize = maxSrvSlot + 1;
        for (size_t i = 0; i < srvCount; ++i) {
            TextureView* view = srvViews[i];
            if (view && view->srv) {
                srvArray[srvSlots[i]] = view->srv.Get();
            }
        }
        context->CSSetShaderResources(0, srvArraySize, srvArray.data());
    }

    std::array<ID3D11SamplerState*, D3D11_COMMONSHADER_SAMPLER_SLOT_COUNT>
        samplerArray{};
    UINT samplerArraySize = 0;
    if (samplerCount > 0) {
        samplerArraySize = maxSamplerSlot + 1;
        for (size_t i = 0; i < samplerCount; ++i) {
            Sampler* sampler = samplers[i];
            if (sampler && sampler->sampler) {
                samplerArray[samplerSlots[i]] = sampler->sampler.Get();
            }
        }
        context->CSSetSamplers(0, samplerArraySize, samplerArray.data());
    }

    if (uavArraySize > 0) {
        context->CSSetUnorderedAccessViews(
            0, uavArraySize, uavArray.data(), nullptr);
    }

    context->CSSetShader(pipeline->cs.Get(), nullptr, 0);
    context->Dispatch(groupsX, groupsY, groupsZ);

    // Release everything: a UAV still bound on the CS stage blocks the same
    // texture as an SRV or render target in the next graphics pass.
    context->CSSetShader(nullptr, nullptr, 0);
    if (uavArraySize > 0) {
        std::array<ID3D11UnorderedAccessView*, D3D11_PS_CS_UAV_REGISTER_COUNT>
            nullUavs{};
        context->CSSetUnorderedAccessViews(
            0, uavArraySize, nullUavs.data(), nullptr);
    }
    if (srvArraySize > 0) {
        std::array<ID3D11ShaderResourceView*, D3D11_COMMONSHADER_INPUT_RESOURCE_SLOT_COUNT>
            nullSrvs{};
        context->CSSetShaderResources(0, srvArraySize, nullSrvs.data());
    }
    if (samplerArraySize > 0) {
        std::array<ID3D11SamplerState*, D3D11_COMMONSHADER_SAMPLER_SLOT_COUNT>
            nullSamplers{};
        context->CSSetSamplers(0, samplerArraySize, nullSamplers.data());
    }
    if (constantCount > 0) {
        std::array<ID3D11Buffer*, D3D11_COMMONSHADER_CONSTANT_BUFFER_API_SLOT_COUNT>
            nullBuffers{};
        context->CSSetConstantBuffers(0, constantCount, nullBuffers.data());
    }
    return true;
}

// ---------------------------------------------------------------------------
// Render passes
// ---------------------------------------------------------------------------
namespace {

void bindFullScissor(RenderPass* pass) {
    D3D11_RECT rect{};
    rect.left = 0;
    rect.top = 0;
    rect.right = static_cast<LONG>(pass->targetWidth);
    rect.bottom = static_cast<LONG>(pass->targetHeight);
    pass->device->context->RSSetScissorRects(1, &rect);
}

// Creates / grows the scratch 32-bit index buffer used to emulate
// GL_TRIANGLE_FAN (D3D11 has no fan topology).
bool uploadFanIndices(RenderPass* pass, const uint32_t* indices, UINT count,
                      std::string& error) {
    Device* device = pass->device;
    if (!pass->fanIndexBuffer || pass->fanIndexCapacity < count) {
        UINT capacity = 64;
        while (capacity < count) {
            capacity *= 2;
        }
        D3D11_BUFFER_DESC desc{};
        desc.ByteWidth = capacity * sizeof(uint32_t);
        desc.Usage = D3D11_USAGE_DYNAMIC;
        desc.BindFlags = D3D11_BIND_INDEX_BUFFER;
        desc.CPUAccessFlags = D3D11_CPU_ACCESS_WRITE;
        pass->fanIndexBuffer.Reset();
        const HRESULT hr = device->device->CreateBuffer(
            &desc, nullptr, pass->fanIndexBuffer.GetAddressOf());
        if (FAILED(hr)) {
            error = "CreateBuffer(fan indices) failed: " + hresultToString(hr);
            return false;
        }
        pass->fanIndexCapacity = capacity;
    }

    D3D11_MAPPED_SUBRESOURCE mapped{};
    HRESULT hr = device->context->Map(
        pass->fanIndexBuffer.Get(), 0, D3D11_MAP_WRITE_DISCARD, 0, &mapped);
    if (FAILED(hr)) {
        noteDeviceFailure(device, "Map(fan indices)", hr);
        error = "Map(fan indices) failed: " + hresultToString(hr) +
                deviceFailureSuffix(device);
        return false;
    }
    std::memcpy(mapped.pData, indices, count * sizeof(uint32_t));
    device->context->Unmap(pass->fanIndexBuffer.Get(), 0);
    device->context->IASetIndexBuffer(
        pass->fanIndexBuffer.Get(), DXGI_FORMAT_R32_UINT, 0);
    return true;
}

// Restores the index buffer that was bound before fan emulation replaced it.
void restoreIndexBuffer(RenderPass* pass) {
    if (pass->indexBuffer && pass->indexBuffer->buffer) {
        pass->device->context->IASetIndexBuffer(
            pass->indexBuffer->buffer.Get(), pass->indexFormat, 0);
    } else {
        pass->device->context->IASetIndexBuffer(
            nullptr, DXGI_FORMAT_UNKNOWN, 0);
    }
}

// Converts a triangle fan to a triangle list.  `source` contains `count`
// vertex indices; the result is written to `out`.
bool fanFromIndices(const uint32_t* source, UINT count, int baseVertex,
                    std::vector<uint32_t>& out) {
    if (count < 3) {
        out.clear();
        return true;
    }
    out.resize(static_cast<size_t>(count - 2) * 3);
    size_t cursor = 0;
    for (UINT i = 1; i + 1 < count; ++i) {
        const int64_t center = static_cast<int64_t>(source[0]) + baseVertex;
        const int64_t current = static_cast<int64_t>(source[i]) + baseVertex;
        const int64_t next = static_cast<int64_t>(source[i + 1]) + baseVertex;
        if (center < 0 || current < 0 || next < 0 ||
            center > 0x7FFFFFFF || current > 0x7FFFFFFF || next > 0x7FFFFFFF) {
            return false;
        }
        out[cursor++] = static_cast<uint32_t>(center);
        out[cursor++] = static_cast<uint32_t>(current);
        out[cursor++] = static_cast<uint32_t>(next);
    }
    return true;
}

}  // namespace

namespace {

// The render-target view GL_FRAMEBUFFER_SRGB selects for one attachment.
// Textures without sRGB storage only have the linear view.
ID3D11RenderTargetView* selectedRtv(TextureView* view, bool srgbWrite) {
    if (!view) {
        return nullptr;
    }
    if (srgbWrite && view->rtvSrgb) {
        return view->rtvSrgb.Get();
    }
    return view->rtv.Get();
}

// Re-binds a pass's render targets after the sRGB write mode changed.  Holes
// stay holes so GL_NONE draw buffers keep working.
void bindPassTargets(RenderPass* pass) {
    const UINT maxTargets = static_cast<UINT>(std::min<size_t>(
        pass->colorViews.size(), D3D11_SIMULTANEOUS_RENDER_TARGET_COUNT));
    ID3D11RenderTargetView* rtvs[D3D11_SIMULTANEOUS_RENDER_TARGET_COUNT] = {};
    for (UINT i = 0; i < maxTargets; ++i) {
        rtvs[i] = selectedRtv(pass->colorViews[i], pass->srgbWrite);
    }
    pass->device->context->OMSetRenderTargets(
        maxTargets, maxTargets ? rtvs : nullptr,
        pass->depthView ? pass->depthView->dsv.Get() : nullptr);
}

}  // namespace

static RenderPass* createRenderPassInternal(
    Device* device,
    const std::vector<TextureView*>& colorViews,
    TextureView* depthView,
    bool clearColor,
    UINT32 clearColorValue,
    bool clearDepth,
    double clearDepthValue,
    const std::string& label,
    std::string& error) {
    Texture* depthTexture = depthView ? depthView->texture : nullptr;
    bool anyColor = false;
    for (TextureView* view : colorViews) {
        if (!view) {
            continue;
        }
        if (!view->texture) {
            error = "createRenderPass: color view has no texture";
            return nullptr;
        }
        if (!view->rtv) {
            error = "createRenderPass: color view has no render-target view";
            return nullptr;
        }
        anyColor = true;
    }
    if (!anyColor && !depthView) {
        error = "createRenderPass: no attachment";
        return nullptr;
    }
    if (depthView && !depthView->dsv) {
        error = "createRenderPass: depth view has no depth-stencil view";
        return nullptr;
    }

    RenderPass* pass = new RenderPass();
    pass->device = device;
    ++device->framePasses;
    device->openPasses.push_back(pass);
    pass->colorViews = colorViews;
    pass->colorTextures.resize(colorViews.size());
    for (size_t i = 0; i < colorViews.size(); ++i) {
        pass->colorTextures[i] = colorViews[i] ? colorViews[i]->texture : nullptr;
    }
    pass->depthView = depthView;
    pass->depthTexture = depthTexture;

    Texture* sizeTexture = nullptr;
    UINT sizeMip = 0;
    for (TextureView* view : colorViews) {
        if (view && view->texture) {
            sizeTexture = view->texture;
            sizeMip = view->baseMip;
            break;
        }
    }
    if (!sizeTexture && depthTexture) {
        sizeTexture = depthTexture;
        sizeMip = depthView->baseMip;
    }
    pass->targetWidth = sizeTexture ? mipDimension(sizeTexture->width, sizeMip) : 0;
    pass->targetHeight = sizeTexture ? mipDimension(sizeTexture->height, sizeMip) : 0;

    // Start the per-pass GPU sample before the render-target bind and clears
    // so attachment setup is attributed to the pass that pays for it.
    beginPassTimingSample(device, pass, label);

    // Detach any SRV that may still point at the attachment from a previous
    // pass, otherwise D3D11 will warn and the render-target bind may fail.
    unbindPixelAndVertexResources(device);

    const UINT maxTargets = static_cast<UINT>(
        std::min<size_t>(colorViews.size(), D3D11_SIMULTANEOUS_RENDER_TARGET_COUNT));
    ID3D11RenderTargetView* rtvs[D3D11_SIMULTANEOUS_RENDER_TARGET_COUNT] = {};
    for (UINT i = 0; i < maxTargets; ++i) {
        rtvs[i] = selectedRtv(colorViews[i], pass->srgbWrite);
    }
    ID3D11DepthStencilView* dsv = depthView ? depthView->dsv.Get() : nullptr;
    device->context->OMSetRenderTargets(maxTargets, maxTargets ? rtvs : nullptr, dsv);

    setDefaultViewport(device, pass->targetWidth, pass->targetHeight);
    bindFullScissor(pass);

    if (clearColor) {
        const FLOAT value[4] = {
            ((clearColorValue >> 16) & 0xFF) / 255.0f,
            ((clearColorValue >> 8) & 0xFF) / 255.0f,
            (clearColorValue & 0xFF) / 255.0f,
            ((clearColorValue >> 24) & 0xFF) / 255.0f,
        };
        for (TextureView* view : colorViews) {
            if (view && view->rtv) {
                device->context->ClearRenderTargetView(view->rtv.Get(), value);
            }
        }
    }
    if (clearDepth && depthView) {
        device->context->ClearDepthStencilView(
            depthView->dsv.Get(), D3D11_CLEAR_DEPTH,
            static_cast<FLOAT>(clearDepthValue), 0);
    }
    return pass;
}

RenderPass* createRenderPass(
    Device* device,
    TextureView* colorView,
    TextureView* depthView,
    bool clearColor,
    UINT32 clearColorValue,
    bool clearDepth,
    double clearDepthValue,
    const std::string& label,
    std::string& error) {
    std::vector<TextureView*> colorViews;
    if (colorView) {
        colorViews.push_back(colorView);
    }
    if (!device || (colorViews.empty() && !depthView)) {
        error = "createRenderPass: no attachment";
        return nullptr;
    }
    if ((colorView && colorView->texture && colorView->texture->is3D)
        || (depthView && depthView->texture && depthView->texture->is3D)) {
        error = "createRenderPass: volume texture cannot be an attachment";
        return nullptr;
    }
    return createRenderPassInternal(
        device, colorViews, depthView, clearColor, clearColorValue, clearDepth,
        clearDepthValue, label, error);
}

RenderPass* createRenderPassMulti(
    Device* device,
    const std::vector<TextureView*>& colorViews,
    TextureView* depthView,
    const std::string& label,
    std::string& error) {
    if (!device) {
        error = "createRenderPassMulti: no device";
        return nullptr;
    }
    for (TextureView* view : colorViews) {
        if (view && view->texture && view->texture->is3D) {
            error = "createRenderPassMulti: volume texture cannot be an attachment";
            return nullptr;
        }
    }
    if (depthView && depthView->texture && depthView->texture->is3D) {
        error = "createRenderPassMulti: volume texture cannot be an attachment";
        return nullptr;
    }
    return createRenderPassInternal(
        device, colorViews, depthView, false, 0, false, 0.0, label, error);
}

void destroyRenderPass(RenderPass* pass) {
    if (!pass) {
        return;
    }
    Device* device = pass->device;
    // Close the pass's GPU sample before any state is torn down.
    endPassTimingSample(device, pass);
    for (auto it = device->openPasses.begin(); it != device->openPasses.end(); ++it) {
        if (*it == pass) {
            device->openPasses.erase(it);
            break;
        }
    }
    // Release the render targets and the SRVs that may alias them, so a later
    // pass (or a texture sampled between passes) cannot conflict with this
    // pass's attachments.  Shader / input-layout / vertex / index bindings are
    // left alone: passSetPipeline rebinds all of them before any draw of the
    // next pass can run, and clearing them here cost five redundant driver
    // calls per pass.
    device->context->OMSetRenderTargets(0, nullptr, nullptr);
    unbindPixelAndVertexResources(device);
    for (UINT slot = 0; slot < 16; ++slot) {
        pass->vertexBufferResources[slot].Reset();
    }
    pass->indexBufferResource.Reset();
    pass->fanIndexBuffer.Reset();
    pass->fanIndexCapacity = 0;
    delete pass;
}

namespace {

// Packs every field of a combined depth-stencil description into a 64-bit
// key: both faces of stencil state plus the depth half.  Stencil ops and
// comparison functions are small D3D11 enums (<= 8), so four bits each are
// enough.
uint64_t depthStencilKey(const D3D11_DEPTH_STENCIL_DESC& d) {
    uint64_t key = 0;
    key |= d.DepthEnable ? 1ull : 0ull;
    key |= (d.DepthWriteMask == D3D11_DEPTH_WRITE_MASK_ALL ? 1ull : 0ull) << 1;
    key |= (static_cast<uint64_t>(d.DepthFunc) & 0xFull) << 2;
    key |= (d.StencilEnable ? 1ull : 0ull) << 6;
    key |= (static_cast<uint64_t>(d.StencilReadMask) & 0xFFull) << 7;
    key |= (static_cast<uint64_t>(d.StencilWriteMask) & 0xFFull) << 15;
    auto faceBits = [](const D3D11_DEPTH_STENCILOP_DESC& f) -> uint64_t {
        uint64_t bits = 0;
        bits |= static_cast<uint64_t>(f.StencilFailOp) & 0xFull;
        bits |= (static_cast<uint64_t>(f.StencilDepthFailOp) & 0xFull) << 4;
        bits |= (static_cast<uint64_t>(f.StencilPassOp) & 0xFull) << 8;
        bits |= (static_cast<uint64_t>(f.StencilFunc) & 0xFull) << 12;
        return bits;
    };
    key |= faceBits(d.FrontFace) << 23;
    key |= faceBits(d.BackFace) << 39;
    return key;
}

D3D11_DEPTH_STENCIL_DESC combinedDepthStencil(
    const D3D11_DEPTH_STENCIL_DESC& pipelineDepth, const Device* device) {
    D3D11_DEPTH_STENCIL_DESC combined = pipelineDepth;
    combined.StencilEnable = device->stencilEnabled ? TRUE : FALSE;
    combined.StencilReadMask = device->stencilReadMask;
    combined.StencilWriteMask = device->stencilWriteMask;
    combined.FrontFace.StencilFailOp = device->stencilFail;
    combined.FrontFace.StencilDepthFailOp = device->stencilDepthFail;
    combined.FrontFace.StencilPassOp = device->stencilPass;
    combined.FrontFace.StencilFunc = device->stencilFunc;
    combined.BackFace = combined.FrontFace;
    return combined;
}

ID3D11DepthStencilState* getOrCreateDepthStencilState(
    Device* device,
    const D3D11_DEPTH_STENCIL_DESC& combined,
    uint64_t key) {
    auto it = device->dssCache.find(key);
    if (it != device->dssCache.end()) {
        return it->second.Get();
    }
    ComPtr<ID3D11DepthStencilState> created;
    const HRESULT hr = device->device->CreateDepthStencilState(
        &combined, created.GetAddressOf());
    if (FAILED(hr)) {
        noteDeviceFailure(device, "CreateDepthStencilState", hr);
        return nullptr;
    }
    ID3D11DepthStencilState* raw = created.Get();
    device->dssCache.emplace(key, std::move(created));
    return raw;
}

// Re-installs the pass's combined depth+stencil state before a draw when GL
// stencil state/ref changed or another pass, clear or present replaced the
// context state since this pass last bound it.
bool syncPassDepthStencil(RenderPass* pass) {
    Device* device = pass->device;
    const D3D11_DEPTH_STENCIL_DESC combined =
        combinedDepthStencil(pass->pipeline->depthDesc, device);
    const uint64_t key = depthStencilKey(combined);
    if (pass->dssApplied && !device->dssExternal &&
        pass->appliedDssKey == key &&
        pass->appliedDssRef == device->stencilRef) {
        return true;
    }
    ID3D11DepthStencilState* state =
        getOrCreateDepthStencilState(device, combined, key);
    if (!state) {
        return false;
    }
    device->context->OMSetDepthStencilState(state, device->stencilRef);
    pass->appliedDssKey = key;
    pass->appliedDssRef = device->stencilRef;
    pass->dssApplied = true;
    device->dssExternal = false;
    return true;
}

}  // namespace

void setStencilState(
    Device* device,
    bool enabled,
    int func,
    int ref,
    int readMask,
    int writeMask,
    int fail,
    int zfail,
    int pass) {
    if (!device) {
        return;
    }
    auto clampFunc = [](int value) -> D3D11_COMPARISON_FUNC {
        if (value < static_cast<int>(D3D11_COMPARISON_NEVER) ||
            value > static_cast<int>(D3D11_COMPARISON_ALWAYS)) {
            return D3D11_COMPARISON_ALWAYS;
        }
        return static_cast<D3D11_COMPARISON_FUNC>(value);
    };
    auto clampOp = [](int value) -> D3D11_STENCIL_OP {
        if (value < static_cast<int>(D3D11_STENCIL_OP_KEEP) ||
            value > static_cast<int>(D3D11_STENCIL_OP_DECR)) {
            return D3D11_STENCIL_OP_KEEP;
        }
        return static_cast<D3D11_STENCIL_OP>(value);
    };
    device->stencilEnabled = enabled;
    device->stencilFunc = clampFunc(func);
    device->stencilRef = static_cast<UINT>(ref) & 0xFFu;
    device->stencilReadMask = static_cast<UINT8>(readMask & 0xFF);
    device->stencilWriteMask = static_cast<UINT8>(writeMask & 0xFF);
    device->stencilFail = clampOp(fail);
    device->stencilDepthFail = clampOp(zfail);
    device->stencilPass = clampOp(pass);
}

namespace {

// Per-draw vertex-ID offset for GL gl_VertexID semantics.  The Java shader
// rewrite adds this value to SV_VertexID in every vertex shader that reads
// the builtin; pipelines without it never declare b13.  Offsets are immutable
// once created, and distinct offsets are cached so a draw only issues
// VSSetConstantBuffers when the offset changes.
constexpr size_t kMaxVertexIdOffsetBuffers = 4096;

ID3D11Buffer* getVertexIdOffsetBuffer(Device* device, UINT offset) {
    if (!device) {
        return nullptr;
    }
    auto it = device->vertexIdOffsetBuffers.find(offset);
    if (it != device->vertexIdOffsetBuffers.end()) {
        return it->second.Get();
    }
    if (device->vertexIdOffsetBuffers.size() >= kMaxVertexIdOffsetBuffers) {
        // Drop the cache wholesale rather than evicting entries that in-flight
        // command lists may still reference; D3D11 keeps bound resources alive
        // until the GPU retires the draws that use them.
        device->vertexIdOffsetBuffers.clear();
        device->vertexIdOffsetValid = false;
    }
    D3D11_BUFFER_DESC desc{};
    desc.ByteWidth = 16;
    desc.Usage = D3D11_USAGE_IMMUTABLE;
    desc.BindFlags = D3D11_BIND_CONSTANT_BUFFER;
    desc.CPUAccessFlags = 0;
    const UINT values[4] = {offset, 0u, 0u, 0u};
    D3D11_SUBRESOURCE_DATA initial{};
    initial.pSysMem = values;
    ComPtr<ID3D11Buffer> buffer;
    const HRESULT hr = device->device->CreateBuffer(
        &desc, &initial, buffer.GetAddressOf());
    if (FAILED(hr)) {
        static bool warned = false;
        if (!warned) {
            warned = true;
            std::fprintf(stderr,
                         "[dx11] vertex-ID offset buffer creation failed: %s\n",
                         hresultToString(hr).c_str());
        }
        return nullptr;
    }
    ID3D11Buffer* raw = buffer.Get();
    device->vertexIdOffsetBuffers.emplace(offset, std::move(buffer));
    return raw;
}

void bindVertexIdOffset(Device* device, UINT offset) {
    if (!device) {
        return;
    }
    if (device->vertexIdOffsetValid && device->vertexIdOffset == offset) {
        return;
    }
    ID3D11Buffer* buffer = getVertexIdOffsetBuffer(device, offset);
    if (!buffer) {
        return;
    }
    const UINT slot = static_cast<UINT>(
        D3D11_COMMONSHADER_CONSTANT_BUFFER_API_SLOT_COUNT - 1);
    device->context->VSSetConstantBuffers(slot, 1, &buffer);
    device->vertexIdOffset = offset;
    device->vertexIdOffsetValid = true;
}

void setPassVertexIdOffset(RenderPass* pass, UINT offset) {
    if (!pass || !pass->pipeline || !pass->pipeline->usesVertexId || !pass->device) {
        return;
    }
    bindVertexIdOffset(pass->device, offset);
}

}  // namespace

void passSetPipeline(RenderPass* pass, Pipeline* pipeline) {
    if (!pass || !pipeline || pass->closed) {
        return;
    }
    pass->pipeline = pipeline;
    ID3D11DeviceContext* context = pass->device->context.Get();
    // Opening or closing any other pass unbinds the render targets, and a GL
    // compatibility pass may stay cached across those events. Re-bind this
    // pass's own targets before every pipeline application so a cached pass
    // never draws without its attachments. Holes in the vector are GL_NONE
    // draw buffers and become null RTV slots.  The sRGB mode selects the
    // converting view of every sRGB-capable attachment.
    bindPassTargets(pass);
    context->IASetInputLayout(pipeline->inputLayout.Get());
    context->IASetPrimitiveTopology(
        pipeline->topology == kTopologyTriangleFan
            ? D3D11_PRIMITIVE_TOPOLOGY_TRIANGLELIST
            : pipeline->topology);
    context->VSSetShader(pipeline->vs.Get(), nullptr, 0);
    context->PSSetShader(pipeline->ps.Get(), nullptr, 0);
    context->OMSetBlendState(
        pipeline->blendState.Get(), pass->blendFactor, 0xFFFFFFFF);
    const D3D11_DEPTH_STENCIL_DESC combinedDepth =
        combinedDepthStencil(pipeline->depthDesc, pass->device);
    const uint64_t depthKey = depthStencilKey(combinedDepth);
    ID3D11DepthStencilState* depthState =
        getOrCreateDepthStencilState(pass->device, combinedDepth, depthKey);
    if (depthState) {
        context->OMSetDepthStencilState(depthState, pass->device->stencilRef);
        pass->appliedDssKey = depthKey;
        pass->appliedDssRef = pass->device->stencilRef;
        pass->dssApplied = true;
    } else {
        context->OMSetDepthStencilState(pipeline->depthState.Get(), 0);
        pass->dssApplied = false;
    }
    pass->device->dssExternal = false;
    context->RSSetState(pipeline->rasterState.Get());
    setDefaultViewport(pass->device, pass->targetWidth, pass->targetHeight);

    const UINT count = static_cast<UINT>(std::min<size_t>(
        pipeline->constantBuffers.size(),
        D3D11_COMMONSHADER_CONSTANT_BUFFER_API_SLOT_COUNT));
    if (count > 0) {
        std::array<ID3D11Buffer*, D3D11_COMMONSHADER_CONSTANT_BUFFER_API_SLOT_COUNT>
            buffers{};
        for (UINT i = 0; i < count; ++i) {
            buffers[i] = pipeline->constantBuffers[i].Get();
        }
        context->VSSetConstantBuffers(0, count, buffers.data());
        context->PSSetConstantBuffers(0, count, buffers.data());
    }
    if (pipeline->usesVertexId) {
        // Reinstall the current offset buffer at b13.  Slot 13 is untouched by
        // the uniform loop above because usesVertexId pipelines reserve b0..b12.
        bindVertexIdOffset(pass->device, pass->device->vertexIdOffset);
    } else if (count >
               static_cast<UINT>(D3D11_COMMONSHADER_CONSTANT_BUFFER_API_SLOT_COUNT
                                 - 1)) {
        // Uniform slots cover b13, so the tracking no longer describes what is
        // bound there; the next vertex-ID draw will rebind its offset buffer.
        pass->device->vertexIdOffsetValid = false;
    }

    {
        ID3D11Buffer* vertexBuffers[16] = {};
        UINT strides[16] = {};
        UINT offsets[16] = {};
        for (UINT slot = 0; slot < 16; ++slot) {
            vertexBuffers[slot] = pass->vertexBufferResources[slot].Get();
            strides[slot] = pipeline->slotStrides[slot];
        }
        context->IASetVertexBuffers(0, 16, vertexBuffers, strides, offsets);
    }
    if (pass->indexBufferResource) {
        context->IASetIndexBuffer(
            pass->indexBufferResource.Get(), pass->indexFormat, 0);
    }
}

void passSetBlendFactor(RenderPass* pass, float r, float g, float b, float a) {
    if (!pass || pass->closed) {
        return;
    }
    pass->blendFactor[0] = r;
    pass->blendFactor[1] = g;
    pass->blendFactor[2] = b;
    pass->blendFactor[3] = a;
    if (pass->pipeline && pass->device && pass->device->context) {
        pass->device->context->OMSetBlendState(
            pass->pipeline->blendState.Get(), pass->blendFactor, 0xFFFFFFFF);
    }
}

void passSetSrgbWrite(RenderPass* pass, bool srgb) {
    if (!pass || pass->closed || pass->srgbWrite == srgb) {
        return;
    }
    pass->srgbWrite = srgb;
    // Rebinding is required because ClearRenderTargetView/draws read the
    // output-merger views, not a separate sRGB flag.
    bindPassTargets(pass);
}

void passSetUniform(RenderPass* pass, UINT slot, Buffer* buffer, UINT offset, UINT size) {
    if (!pass || !pass->pipeline || !buffer) {
        return;
    }
    if (slot >= pass->pipeline->constantBuffers.size()) {
        std::fprintf(stderr, "[dx11] setUniform slot %u out of range (%zu)\n",
                     slot, pass->pipeline->constantBuffers.size());
        return;
    }
    if (offset > buffer->size || size > buffer->size - offset) {
        std::fprintf(stderr, "[dx11] setUniform slot %u out of range\n", slot);
        return;
    }
    if (buffer->mapped && buffer->mappedWrite && buffer->mappedAutoFlush
        && buffer->mappedSize > 0) {
        bool changed = false;
        std::string syncError;
        if (!flushMappedBuffer(
                buffer, 0, buffer->mappedSize, &changed, syncError)) {
            static bool warned = false;
            if (!warned) {
                warned = true;
                std::fprintf(
                    stderr, "[dx11] setUniform mapped sync failed: %s\n",
                    syncError.c_str());
            }
            return;
        }
    }

    const uint8_t* source = nullptr;
    if (buffer->hasShadow && buffer->shadow.size() >= offset + size) {
        source = buffer->shadow.data() + offset;
    } else if (buffer->mapped && buffer->mappedPtr) {
        source = static_cast<const uint8_t*>(buffer->mappedPtr) + offset;
    } else {
        std::string ignored;
        if (!readBackBuffer(buffer, ignored)) {
            std::fprintf(stderr, "[dx11] setUniform: %s\n", ignored.c_str());
            return;
        }
        source = buffer->shadow.data() + offset;
    }

    // The Java layer does not know the byte size of a uniform buffer (the
    // RenderPipeline API only stores names), so grow the per-slot constant
    // buffer on demand.  D3D11 requires a constant buffer to be a multiple of
    // 16 bytes and at most 64 KiB.
    UINT needed = (size + 15u) & ~15u;
    needed = std::max<UINT>(needed, 16u);
    needed = std::min<UINT>(needed, D3D11_REQ_CONSTANT_BUFFER_ELEMENT_COUNT * 16);
    if (needed > pass->pipeline->constantBufferSizes[slot]) {
        D3D11_BUFFER_DESC bufferDesc{};
        bufferDesc.ByteWidth = needed;
        bufferDesc.Usage = D3D11_USAGE_DEFAULT;
        bufferDesc.BindFlags = D3D11_BIND_CONSTANT_BUFFER;
        bufferDesc.CPUAccessFlags = 0;
        ComPtr<ID3D11Buffer> grown;
        const HRESULT createHr = pass->device->device->CreateBuffer(
            &bufferDesc, nullptr, grown.GetAddressOf());
        if (FAILED(createHr)) {
            std::fprintf(stderr, "[dx11] setUniform grow failed: %s\n",
                         hresultToString(createHr).c_str());
            return;
        }
        // Preserve the bytes the old buffer held.  A pipeline is shared by
        // every pass that draws with it, and each pass caches "this uniform is
        // already applied" on the Java side.  If growing zeroed the new buffer
        // and only invalidated the native snapshot, a pass that hit its Java
        // cache would skip the upload and draw with zeroed uniforms.
        pass->pipeline->constantBuffers[slot] = std::move(grown);
        pass->pipeline->constantBufferSizes[slot] = needed;
        std::vector<uint8_t>& staging = pass->pipeline->uniformStaging[slot];
        staging.resize(needed, 0);
        pass->device->context->UpdateSubresource(
            pass->pipeline->constantBuffers[slot].Get(), 0, nullptr,
            staging.data(), 0, 0);
        // Rebind every slot because the pipeline may have been set before the
        // buffer was grown.
        const UINT count = static_cast<UINT>(std::min<size_t>(
            pass->pipeline->constantBuffers.size(),
            D3D11_COMMONSHADER_CONSTANT_BUFFER_API_SLOT_COUNT));
        std::array<ID3D11Buffer*, D3D11_COMMONSHADER_CONSTANT_BUFFER_API_SLOT_COUNT>
            buffers{};
        for (UINT i = 0; i < count; ++i) {
            buffers[i] = pass->pipeline->constantBuffers[i].Get();
        }
        pass->device->context->VSSetConstantBuffers(0, count, buffers.data());
        pass->device->context->PSSetConstantBuffers(0, count, buffers.data());
        if (count >
            static_cast<UINT>(D3D11_COMMONSHADER_CONSTANT_BUFFER_API_SLOT_COUNT
                              - 1)) {
            pass->device->vertexIdOffsetValid = false;
        }
    }

    // Skip the upload when the slot already holds exactly these bytes: the
    // snapshot avoids a full-width copy per draw for uniforms that did not
    // change since the last draw.
    if (pass->pipeline->uniformSnapshotValid[slot]
        && pass->pipeline->uniformSnapshots[slot].size() == size
        && size > 0
        && std::memcmp(
               pass->pipeline->uniformSnapshots[slot].data(), source, size)
               == 0) {
        ++pass->device->frameUniformSkips;
        return;
    }

    const bool timing = pass->device->uniformTimingEnabled;
    const auto uploadStart = timing
        ? std::chrono::steady_clock::now()
        : std::chrono::steady_clock::time_point{};
    // Constant buffers are DEFAULT, so the update is a CPU copy into the
    // command stream (UpdateSubresource snaps the source before returning).
    // Nothing waits for draws that are still queued on WARP, unlike
    // Map(WRITE_DISCARD) on a DYNAMIC buffer, where the runtime must keep the
    // previous allocation alive for every in-flight reader.
    const UINT capacity = pass->pipeline->constantBufferSizes[slot];
    if (capacity == size && size > 0) {
        // The common case: the source already fills the padded buffer.  Use
        // it directly and skip the per-call staging copy entirely.
        pass->device->context->UpdateSubresource(
            pass->pipeline->constantBuffers[slot].Get(), 0, nullptr,
            source, 0, 0);
    } else {
        std::vector<uint8_t>& staging = pass->pipeline->uniformStaging[slot];
        if (staging.size() < capacity) {
            staging.assign(capacity, 0);
        }
        if (size > 0) {
            std::memcpy(staging.data(), source, std::min(size, capacity));
        }
        if (capacity > size) {
            // Uniforms that the pass no longer sets must read as zero, exactly
            // as the old Map(WRITE_DISCARD) + memset tail produced.
            std::memset(staging.data() + size, 0, capacity - size);
        }
        pass->device->context->UpdateSubresource(
            pass->pipeline->constantBuffers[slot].Get(), 0, nullptr,
            staging.data(), 0, 0);
    }

    std::vector<uint8_t>& snapshot = pass->pipeline->uniformSnapshots[slot];
    snapshot.resize(size);
    if (size > 0) {
        std::memcpy(snapshot.data(), source, size);
    }
    pass->pipeline->uniformSnapshotValid[slot] = 1;

    ++pass->device->frameUniformCalls;
    pass->device->frameUniformBytes += size;
    if (timing) {
        const auto uploadEnd = std::chrono::steady_clock::now();
        const uint64_t uploadMicros = static_cast<uint64_t>(
            std::chrono::duration_cast<std::chrono::microseconds>(
                uploadEnd - uploadStart)
                .count());
        pass->device->frameUniformMicros += uploadMicros;
        if (uploadMicros > pass->device->frameUniformMaxMicros) {
            pass->device->frameUniformMaxMicros = uploadMicros;
        }
    }
}

namespace {

void passSetSrvSlot(
    RenderPass* pass, UINT slot, ID3D11ShaderResourceView* srv) {
    if (!pass || pass->closed) {
        return;
    }
    setPixelShaderResourceCached(pass->device, slot, srv);
    setVertexShaderResourceCached(pass->device, slot, srv);
    if (srv && pass->device->maxBoundSrvSlot < slot + 1) {
        pass->device->maxBoundSrvSlot = slot + 1;
    }
}

}  // namespace

void passSetTexelBuffer(
    RenderPass* pass, UINT slot, Buffer* buffer, uint64_t offset,
    uint64_t length, int format) {
    if (!pass || pass->closed) {
        return;
    }
    auto fail = [&]() { passSetSrvSlot(pass, slot, nullptr); };
    if (!buffer || buffer->closed) {
        fail();
        return;
    }
    if (buffer->mapped && buffer->mappedWrite && buffer->mappedAutoFlush
        && buffer->mappedSize > 0) {
        bool changed = false;
        std::string syncError;
        if (!flushMappedBuffer(
                buffer, 0, buffer->mappedSize, &changed, syncError)) {
            static bool warned = false;
            if (!warned) {
                warned = true;
                std::fprintf(
                    stderr, "[dx11] setTexelBuffer mapped sync failed: %s\n",
                    syncError.c_str());
            }
            fail();
            return;
        }
    }
    if (!buffer->buffer) {
        fail();
        return;
    }

    // The HLSL rewrite declares `Texture2D<int4>`, so integer texel buffers are
    // expanded into RGBA8_SINT with (value, 0, 0, 1) per element.
    const bool expandInt = format == 2;
    UINT bytesPerPixel = 4;
    DXGI_FORMAT textureFormat = DXGI_FORMAT_R8G8B8A8_UNORM;
    switch (format) {
        case 0:  // RGBA8
            bytesPerPixel = 4;
            textureFormat = DXGI_FORMAT_R8G8B8A8_UNORM;
            break;
        case 1:  // RED8
            bytesPerPixel = 1;
            textureFormat = DXGI_FORMAT_R8_UNORM;
            break;
        case 25:  // RGBA8UI (GL_RGBA8UI, unsigned integer texel buffer)
            bytesPerPixel = 4;
            textureFormat = DXGI_FORMAT_R8G8B8A8_UINT;
            break;
        case 26:  // RGBA32UI (GL_RGBA32UI, 32-bit unsigned integer texel buffer)
            bytesPerPixel = 16;
            textureFormat = DXGI_FORMAT_R32G32B32A32_UINT;
            break;
        case 27:  // RG32UI (GL_RG32UI, 2x32-bit unsigned integer texel buffer)
            bytesPerPixel = 8;
            textureFormat = DXGI_FORMAT_R32G32_UINT;
            break;
        case 4:  // R32F
            bytesPerPixel = 4;
            textureFormat = DXGI_FORMAT_R32_FLOAT;
            break;
        case 11:  // RGBA32F
            bytesPerPixel = 16;
            textureFormat = DXGI_FORMAT_R32G32B32A32_FLOAT;
            break;
        case 28:  // R32UI
            bytesPerPixel = 4;
            textureFormat = DXGI_FORMAT_R32_UINT;
            break;
        case 29:  // RGBA32I
            bytesPerPixel = 16;
            textureFormat = DXGI_FORMAT_R32G32B32A32_SINT;
            break;
        case 30:  // RG32I
            bytesPerPixel = 8;
            textureFormat = DXGI_FORMAT_R32G32_SINT;
            break;
        case 31:  // R32I
            bytesPerPixel = 4;
            textureFormat = DXGI_FORMAT_R32_SINT;
            break;
        case 2:  // RED8I
        default:
            bytesPerPixel = 1;
            textureFormat = DXGI_FORMAT_R8G8B8A8_SINT;
            break;
    }

    // GL buffer-texture views address a byte range of the backing buffer.
    // Clamp against the logical size and start shader element zero at offset.
    const uint64_t logicalSize = buffer->size;
    const uint64_t sliceOffset = std::min<uint64_t>(offset, logicalSize);
    const uint64_t requestedLength = length == 0 ? logicalSize - sliceOffset : length;
    const uint64_t sliceLength = std::min<uint64_t>(
        requestedLength, logicalSize - sliceOffset);

    // Feature level 10.x has no typed buffers (Buffer<T>), so the data is
    // exposed as a 2D texture.  The HLSL rewrite in the Java layer loads with
    // `index & 8191` / `index >> 13`, so multi-row slices must keep the 8192
    // texel row stride.  A single row can use only the slice width, avoiding
    // a full 8192-wide upload for small buffers.
    constexpr UINT kTexelWidth = 8192;
    const uint64_t texelCount = std::max<uint64_t>(
        1, sliceLength / bytesPerPixel);
    const uint64_t height64 =
        (texelCount + kTexelWidth - 1) / kTexelWidth;
    if (height64 > D3D11_REQ_TEXTURE2D_U_OR_V_DIMENSION) {
        static bool warned = false;
        if (!warned) {
            warned = true;
            std::fprintf(stderr,
                         "[dx11] texel buffer slice exceeds texture limits (%llu texels)\n",
                         static_cast<unsigned long long>(texelCount));
        }
        fail();
        return;
    }
    const UINT height = static_cast<UINT>(height64);
    const UINT texelWidth = height == 1
        ? static_cast<UINT>(std::min<uint64_t>(texelCount, kTexelWidth))
        : kTexelWidth;

    const bool textureMatches =
        buffer->texelTexture && buffer->texelFormat == format
        && buffer->texelWidth == texelWidth
        && buffer->texelHeight == height;
    const bool textureRecreated = !textureMatches;
    if (!textureMatches) {
        D3D11_TEXTURE2D_DESC desc{};
        desc.Width = texelWidth;
        desc.Height = height;
        desc.MipLevels = 1;
        desc.ArraySize = 1;
        desc.Format = textureFormat;
        desc.SampleDesc.Count = 1;
        desc.Usage = D3D11_USAGE_DEFAULT;
        desc.BindFlags = D3D11_BIND_SHADER_RESOURCE;
        buffer->texelSrv.Reset();
        buffer->texelTexture.Reset();
        HRESULT hr = buffer->device->device->CreateTexture2D(
            &desc, nullptr, buffer->texelTexture.GetAddressOf());
        if (FAILED(hr)) {
            std::fprintf(stderr, "[dx11] texel texture creation failed: %s\n",
                         hresultToString(hr).c_str());
            buffer->texelWidth = 0;
            buffer->texelHeight = 0;
            buffer->texelFormat = -1;
            buffer->texelVersion = 0;
            fail();
            return;
        }
        hr = buffer->device->device->CreateShaderResourceView(
            buffer->texelTexture.Get(), nullptr, buffer->texelSrv.GetAddressOf());
        if (FAILED(hr)) {
            std::fprintf(stderr, "[dx11] texel SRV creation failed: %s\n",
                         hresultToString(hr).c_str());
            buffer->texelTexture.Reset();
            buffer->texelWidth = 0;
            buffer->texelHeight = 0;
            buffer->texelFormat = -1;
            buffer->texelVersion = 0;
            fail();
            return;
        }
        buffer->texelWidth = texelWidth;
        buffer->texelHeight = height;
        buffer->texelFormat = format;
        buffer->texelVersion = 0;
        buffer->texelDirtyRanges.clear();
        buffer->texelDirtyOverflow = false;
    }
    bool sliceChanged = false;
    if (buffer->texelSliceOffset != sliceOffset
        || buffer->texelSliceLength != sliceLength) {
        buffer->texelSliceOffset = sliceOffset;
        buffer->texelSliceLength = sliceLength;
        buffer->texelVersion = 0;
        sliceChanged = true;
    }

    if (buffer->texelVersion != buffer->version || !buffer->texelSrv) {
        const size_t texels = static_cast<size_t>(texelWidth) * height;
        const size_t inputBytes = expandInt ? texels : texels * bytesPerPixel;
        bool uploaded = false;

        // Incremental path: the texel texture already mirrors the whole
        // slice, so only the shadow ranges changed since the last upload
        // need copying.  Whole texel rows covering each dirty range go
        // through a small ring of staging textures; when the changed ranges
        // cover a large share of the slice (or tracking overflowed), the
        // full upload below is cheaper and avoids large staging resources.
        if (!textureRecreated && !sliceChanged && !expandInt
            && buffer->hasShadow && buffer->texelTexture
            && !buffer->texelDirtyOverflow
            && buffer->shadow.size() >= sliceOffset + sliceLength) {
            uint64_t dirtyBytes = 0;
            for (const Buffer::TexelDirtyRange& dirty
                 : buffer->texelDirtyRanges) {
                const uint64_t start = std::max<uint64_t>(
                    dirty.start, sliceOffset);
                const uint64_t end = std::min<uint64_t>(
                    dirty.end, sliceOffset + sliceLength);
                if (end > start) {
                    dirtyBytes += end - start;
                }
            }
            if (dirtyBytes * 4 < sliceLength) {
                uploaded = true;
                ID3D11DeviceContext* context =
                    buffer->device->context.Get();
                auto uploadRows = [&](UINT firstRow, UINT rowCount) -> bool {
                    const UINT rowBytes =
                        texelWidth * static_cast<UINT>(bytesPerPixel);
                    Buffer::TexelStagingSlot& slot =
                        buffer->texelStaging[buffer->texelStagingNext];
                    buffer->texelStagingNext =
                        (buffer->texelStagingNext + 1)
                        % Buffer::kTexelStagingSlots;
                    if (!slot.texture || slot.format != textureFormat
                        || slot.width != texelWidth
                        || slot.height < rowCount) {
                        D3D11_TEXTURE2D_DESC desc{};
                        desc.Width = texelWidth;
                        desc.Height = std::max<UINT>(slot.height, rowCount);
                        desc.MipLevels = 1;
                        desc.ArraySize = 1;
                        desc.Format = textureFormat;
                        desc.SampleDesc.Count = 1;
                        desc.Usage = D3D11_USAGE_STAGING;
                        desc.BindFlags = 0;
                        desc.CPUAccessFlags = D3D11_CPU_ACCESS_WRITE;
                        slot.texture.Reset();
                        slot.width = 0;
                        slot.height = 0;
                        slot.format = DXGI_FORMAT_UNKNOWN;
                        const HRESULT hr =
                            buffer->device->device->CreateTexture2D(
                                &desc, nullptr,
                                slot.texture.GetAddressOf());
                        if (FAILED(hr)) {
                            return false;
                        }
                        slot.width = texelWidth;
                        slot.height = desc.Height;
                        slot.format = textureFormat;
                    }
                    D3D11_MAPPED_SUBRESOURCE mapped{};
                    const HRESULT hr = context->Map(
                        slot.texture.Get(), 0, D3D11_MAP_WRITE, 0, &mapped);
                    if (FAILED(hr)) {
                        return false;
                    }
                    for (UINT row = 0; row < rowCount; ++row) {
                        uint8_t* out = static_cast<uint8_t*>(mapped.pData)
                            + static_cast<size_t>(row) * mapped.RowPitch;
                        std::memset(out, 0, rowBytes);
                        const uint64_t texelStart =
                            static_cast<uint64_t>(firstRow + row) * texelWidth;
                        const uint64_t rowByteOffset =
                            texelStart * static_cast<uint64_t>(bytesPerPixel);
                        if (texelStart >= texelCount
                            || rowByteOffset >= sliceLength) {
                            continue;
                        }
                        const size_t srcOffset = static_cast<size_t>(
                            sliceOffset + rowByteOffset);
                        const size_t copyBytes = static_cast<size_t>(
                            std::min<uint64_t>(
                                static_cast<uint64_t>(texelWidth)
                                    * bytesPerPixel,
                                sliceLength - rowByteOffset));
                        if (copyBytes > 0
                            && buffer->shadow.size() >= srcOffset + copyBytes) {
                            std::memcpy(
                                out, buffer->shadow.data() + srcOffset,
                                copyBytes);
                        }
                    }
                    context->Unmap(slot.texture.Get(), 0);
                    D3D11_BOX box{};
                    box.left = 0;
                    box.top = 0;
                    box.front = 0;
                    box.right = texelWidth;
                    box.bottom = rowCount;
                    box.back = 1;
                    context->CopySubresourceRegion(
                        buffer->texelTexture.Get(), 0, 0, firstRow, 0,
                        slot.texture.Get(), 0, &box);
                    return true;
                };
                for (const Buffer::TexelDirtyRange& dirty
                     : buffer->texelDirtyRanges) {
                    const uint64_t clippedStart = std::max<uint64_t>(
                        dirty.start, sliceOffset);
                    const uint64_t clippedEnd = std::min<uint64_t>(
                        dirty.end, sliceOffset + sliceLength);
                    if (clippedEnd <= clippedStart) {
                        continue;
                    }
                    const uint64_t relStart = clippedStart - sliceOffset;
                    const uint64_t relEnd = clippedEnd - sliceOffset;
                    uint64_t firstTexel = relStart / bytesPerPixel;
                    uint64_t lastTexel =
                        (relEnd + bytesPerPixel - 1) / bytesPerPixel;
                    if (firstTexel >= texelCount) {
                        continue;
                    }
                    lastTexel = std::min<uint64_t>(lastTexel, texelCount);
                    if (lastTexel <= firstTexel) {
                        continue;
                    }
                    const UINT firstRow =
                        static_cast<UINT>(firstTexel / texelWidth);
                    const UINT lastRow = static_cast<UINT>(
                        (lastTexel + texelWidth - 1) / texelWidth);
                    if (!uploadRows(firstRow, lastRow - firstRow)) {
                        uploaded = false;
                        break;
                    }
                }
            }
        }

        if (!uploaded) {
            std::vector<uint8_t>& padded = buffer->texelScratch;
            padded.assign(inputBytes, 0);
            bool haveData = false;
            if (buffer->hasShadow && !buffer->shadow.empty()) {
                const size_t copyBytes = static_cast<size_t>(std::min<uint64_t>(
                    sliceLength,
                    std::min<uint64_t>(
                        inputBytes,
                        buffer->shadow.size() > sliceOffset
                            ? buffer->shadow.size() - sliceOffset : 0)));
                if (copyBytes > 0) {
                    std::memcpy(
                        padded.data(), buffer->shadow.data() + sliceOffset,
                        copyBytes);
                }
                haveData = true;
            } else {
                // Large buffers keep no CPU shadow.  Read the resource back
                // through the staging buffer only when its contents changed; the
                // copy is synchronous but happens at most once per version.
                std::string stagingError;
                if (ensureStagingBuffer(buffer, buffer->capacity, stagingError)) {
                    ID3D11DeviceContext* context = buffer->device->context.Get();
                    copyBufferToStaging(buffer, true);
                    D3D11_MAPPED_SUBRESOURCE mapped{};
                    if (SUCCEEDED(context->Map(
                            buffer->staging.Get(), 0, D3D11_MAP_READ, 0, &mapped))) {
                        const size_t copyBytes = static_cast<size_t>(
                            std::min<uint64_t>(
                                sliceLength,
                                std::min<uint64_t>(
                                    inputBytes,
                                    mapped.pData && buffer->capacity > sliceOffset
                                        ? buffer->capacity - sliceOffset : 0)));
                        if (copyBytes > 0 && mapped.pData) {
                            std::memcpy(
                                padded.data(),
                                static_cast<const uint8_t*>(mapped.pData)
                                    + sliceOffset,
                                copyBytes);
                        }
                        context->Unmap(buffer->staging.Get(), 0);
                        haveData = mapped.pData != nullptr;
                    }
                }
                if (!haveData) {
                    static bool warned = false;
                    if (!warned) {
                        warned = true;
                        std::fprintf(
                            stderr, "[dx11] setTexelBuffer readback failed for %u bytes\n",
                            buffer->size);
                    }
                    fail();
                    return;
                }
            }
            if (expandInt) {
                // R8I -> R8G8B8A8_SINT: (value, 0, 0, 1) per element.
                std::vector<uint8_t> expanded(texels * 4, 0);
                for (size_t i = 0; i < texels; ++i) {
                    expanded[i * 4 + 0] = padded[i];
                    expanded[i * 4 + 3] = 1;
                }
                updateFullSubresource(
                    buffer->device, buffer->texelTexture.Get(), 0,
                    expanded.data(), texelWidth * 4, 0);
            } else {
                updateFullSubresource(
                    buffer->device, buffer->texelTexture.Get(), 0,
                    padded.data(), texelWidth * bytesPerPixel, 0);
            }
        }
        buffer->texelVersion = buffer->version;
        buffer->texelDirtyRanges.clear();
        buffer->texelDirtyOverflow = false;
    }

    passSetSrvSlot(pass, slot, buffer->texelSrv.Get());
}

void passUnbindSrv(RenderPass* pass, UINT srvSlot) {
    if (!pass || pass->closed) {
        return;
    }
    ID3D11ShaderResourceView* nullSrv = nullptr;
    passSetSrvSlot(pass, srvSlot, nullSrv);
}

void passBindTexture(
    RenderPass* pass, UINT srvSlot, UINT samplerSlot, TextureView* view,
    Sampler* sampler) {
    if (!pass || pass->closed) {
        return;
    }
    ID3D11ShaderResourceView* srv = view ? view->srv.Get() : nullptr;
    ID3D11SamplerState* samplerState = sampler ? sampler->sampler.Get() : nullptr;
    passSetSrvSlot(pass, srvSlot, srv);
    // A program with more than 16 active samplers groups equal sampler states
    // onto one register, so the sampler register is independent of the SRV
    // slot.
    setPixelSamplerCached(pass->device, samplerSlot, samplerState);
    setVertexSamplerCached(pass->device, samplerSlot, samplerState);
    if (pass->device->maxBoundSamplerSlot < samplerSlot + 1) {
        pass->device->maxBoundSamplerSlot = samplerSlot + 1;
    }
}

// A buffer's backing resource can change while a pass keeps it bound (a
// streaming promotion or a bind-flag upgrade).  The active context then still
// points at the old allocation, so re-check the two cached resources right
// before every draw.  This is two pointer comparisons on the hot path and
// closes the window between a promotion and the next setPipeline call.
static inline UINT lowestSetBitIndex(uint32_t mask) {
#if defined(_MSC_VER)
    unsigned long index = 0;
    _BitScanForward(&index, static_cast<unsigned long>(mask));
    return static_cast<UINT>(index);
#else
    return static_cast<UINT>(__builtin_ctz(mask));
#endif
}

void refreshGeometryResources(RenderPass* pass) {
    if (!pass || pass->closed) {
        return;
    }
    std::string error;
    auto syncMapped = [&](Buffer* buffer) {
        if (!buffer) {
            return;
        }
        error.clear();
        if (buffer->mapped && buffer->mappedWrite && buffer->mappedAutoFlush
            && buffer->mappedSize > 0) {
            bool changed = false;
            if (!flushMappedBuffer(
                    buffer, 0, buffer->mappedSize, &changed, error)) {
                static bool warned = false;
                if (!warned) {
                    warned = true;
                    std::fprintf(
                        stderr,
                        "[dx11] geometry mapped sync failed: %s\n",
                        error.c_str());
                }
                return;
            }
        }
        if (!makeBufferGpuCurrent(buffer, error)) {
            static bool warned = false;
            if (!warned) {
                warned = true;
                std::fprintf(
                    stderr,
                    "[dx11] geometry shadow sync failed: %s\n",
                    error.c_str());
            }
        }
    };
    uint32_t mask = pass->vertexBufferMask;
    while (mask) {
        const UINT slot = lowestSetBitIndex(mask);
        mask &= mask - 1;
        syncMapped(pass->vertexBuffers[slot]);
    }
    syncMapped(pass->indexBuffer);
    ID3D11DeviceContext* context = pass->device->context.Get();
    mask = pass->vertexBufferMask;
    while (mask) {
        const UINT slot = lowestSetBitIndex(mask);
        mask &= mask - 1;
        Buffer* bound = pass->vertexBuffers[slot];
        if (bound && bound->buffer
            && pass->vertexBufferResources[slot].Get() != bound->buffer.Get()) {
            pass->vertexBufferResources[slot] = bound->buffer;
            pass->vertexBufferSizes[slot] = bound->size;
            if (pass->pipeline) {
                ID3D11Buffer* vertexBuffer =
                    pass->vertexBufferResources[slot].Get();
                UINT stride = pass->pipeline->slotStrides[slot];
                UINT offset = 0;
                context->IASetVertexBuffers(
                    slot, 1, &vertexBuffer, &stride, &offset);
            }
        }
    }
    if (pass->indexBuffer && pass->indexBuffer->buffer
        && pass->indexBufferResource.Get() != pass->indexBuffer->buffer.Get()) {
        pass->indexBufferResource = pass->indexBuffer->buffer;
        pass->indexBufferSize = pass->indexBuffer->size;
        context->IASetIndexBuffer(
            pass->indexBufferResource.Get(), pass->indexFormat, 0);
    }
}

void passSetVertexBuffer(RenderPass* pass, UINT slot, Buffer* buffer) {
    if (!pass || pass->closed || slot >= 16) {
        return;
    }
    pass->vertexBuffers[slot] = buffer;
    if (buffer) {
        pass->vertexBufferMask |= (1u << slot);
    } else {
        pass->vertexBufferMask &= ~(1u << slot);
    }
    pass->vertexBufferResources[slot].Reset();
    pass->vertexBufferSizes[slot] = 0;
    if (!buffer) {
        if (pass->device && pass->device->context) {
            ID3D11Buffer* none = nullptr;
            UINT zero = 0;
            pass->device->context->IASetVertexBuffers(
                slot, 1, &none, &zero, &zero);
        }
        return;
    }
    std::string error;
    if (!ensureBufferBindFlags(buffer, kUsageVertex, error)) {
        static bool warned = false;
        if (!warned) {
            warned = true;
            std::fprintf(
                stderr,
                "[dx11] vertex buffer cannot be bound as D3D11_BIND_VERTEX_BUFFER: %s\n",
                error.c_str());
        }
        return;
    }
    if (!makeBufferGpuCurrent(buffer, error)) {
        static bool warned = false;
        if (!warned) {
            warned = true;
            std::fprintf(
                stderr,
                "[dx11] vertex buffer shadow sync failed: %s\n",
                error.c_str());
        }
        return;
    }
    pass->vertexBufferResources[slot] = buffer->buffer;
    pass->vertexBufferSizes[slot] = buffer->size;
    if (pass->pipeline && pass->vertexBufferResources[slot]) {
        ID3D11Buffer* vertexBuffer = pass->vertexBufferResources[slot].Get();
        UINT stride = pass->pipeline->slotStrides[slot];
        UINT offset = 0;
        pass->device->context->IASetVertexBuffers(
            slot, 1, &vertexBuffer, &stride, &offset);
    }
}

void passSetIndexBuffer(RenderPass* pass, Buffer* buffer, bool index32) {
    if (!pass || pass->closed) {
        return;
    }
    pass->indexBuffer = buffer;
    pass->indexBufferResource.Reset();
    pass->indexBufferSize = 0;
    pass->indexFormat = index32 ? DXGI_FORMAT_R32_UINT : DXGI_FORMAT_R16_UINT;
    if (!buffer) {
        return;
    }
    std::string error;
    if (!ensureBufferBindFlags(buffer, kUsageIndex, error)) {
        static bool warned = false;
        if (!warned) {
            warned = true;
            std::fprintf(
                stderr,
                "[dx11] index buffer cannot be bound as D3D11_BIND_INDEX_BUFFER: %s\n",
                error.c_str());
        }
        return;
    }
    if (!makeBufferGpuCurrent(buffer, error)) {
        static bool warned = false;
        if (!warned) {
            warned = true;
            std::fprintf(
                stderr,
                "[dx11] index buffer shadow sync failed: %s\n",
                error.c_str());
        }
        return;
    }
    pass->indexBufferResource = buffer->buffer;
    pass->indexBufferSize = buffer->size;
    if (pass->indexBufferResource) {
        pass->device->context->IASetIndexBuffer(
            pass->indexBufferResource.Get(), pass->indexFormat, 0);
    }
}

void passSetScissor(RenderPass* pass, bool enabled, int x, int y, int width, int height) {
    if (!pass || pass->closed) {
        return;
    }
    pass->scissorEnabled = enabled;
    pass->scissorX = x;
    pass->scissorY = y;
    pass->scissorWidth = width;
    pass->scissorHeight = height;
    if (!enabled) {
        bindFullScissor(pass);
        return;
    }

    // GL scissor coordinates have a bottom-left origin, but the global Y flip
    // in every vertex shader makes the render-target memory layout match GL's
    // (row 0 = logical bottom), so D3D's top-left rect uses the same y.
    LONG top = y;
    LONG left = x;
    LONG right = static_cast<LONG>(x) + width;
    LONG bottom = top + height;
    left = std::max<LONG>(left, 0);
    top = std::max<LONG>(top, 0);
    right = std::min<LONG>(right, static_cast<LONG>(pass->targetWidth));
    bottom = std::min<LONG>(bottom, static_cast<LONG>(pass->targetHeight));
    if (right < left) {
        right = left;
    }
    if (bottom < top) {
        bottom = top;
    }

    D3D11_RECT rect{};
    rect.left = left;
    rect.top = top;
    rect.right = right;
    rect.bottom = bottom;
    pass->device->context->RSSetScissorRects(1, &rect);
}

void passSetViewport(RenderPass* pass, int x, int y, int width, int height) {
    if (!pass || pass->closed || width <= 0 || height <= 0) {
        return;
    }
    // Same coordinate convention as passSetScissor: the shader-level Y flip
    // makes D3D's top row hold GL's bottom row, so GL's bottom-left viewport
    // rectangle maps to D3D11 without a Y conversion.
    D3D11_VIEWPORT viewport{};
    viewport.TopLeftX = static_cast<FLOAT>(x);
    viewport.TopLeftY = static_cast<FLOAT>(y);
    viewport.Width = static_cast<FLOAT>(width);
    viewport.Height = static_cast<FLOAT>(height);
    viewport.MinDepth = 0.0f;
    viewport.MaxDepth = 1.0f;
    pass->device->context->RSSetViewports(1, &viewport);
}

namespace {
void recordDraw(
    RenderPass* pass,
    bool indexed,
    UINT count,
    UINT first,
    int baseVertex,
    UINT instanceCount,
    UINT indexElementSize,
    UINT topology) {
    Device* device = pass->device;
    LastDraw& draw = device->lastDraws[device->lastDrawCursor];
    device->lastDrawCursor = (device->lastDrawCursor + 1) % 16;
    draw = LastDraw{};
    draw.pipelineNameId = pass->pipeline ? pass->pipeline->nameId : 0;
    draw.indexCount = count;
    draw.firstIndex = static_cast<int32_t>(first);
    draw.baseVertex = baseVertex;
    draw.instanceCount = instanceCount;
    draw.targetWidth = pass->targetWidth;
    draw.targetHeight = pass->targetHeight;
    draw.stride = pass->pipeline ? pass->pipeline->slotStrides[0] : 0;
    draw.indexElementSize = indexElementSize;
    draw.topology = topology;
    draw.indexed = indexed;
    draw.vertexBufferSize = pass->vertexBufferSizes[0];
    draw.indexBufferSize = pass->indexBufferSize;
    ++device->drawCount;
    ++device->frameDraws;
}

// A removal is reported by the *next* API call that checks, which is usually
// unrelated to the command that broke the device. Sampling the reason
// periodically (and on any failed call) keeps attribution without paying a
// driver call on every single draw under a software rasterizer.
void probeDeviceAfterDraw(Device* device, const char* operation) {
    if (!device || !device->device || device->removalReported) {
        return;
    }
    if ((device->drawCount & 0x3Fu) != 0u) {
        return;
    }
    const HRESULT reason = device->device->GetDeviceRemovedReason();
    if (reason != S_OK) {
        noteDeviceFailure(device, operation, reason);
    }
}
}  // namespace

void passDrawIndexed(RenderPass* pass, UINT firstIndex, UINT indexCount,
                     int baseVertex, UINT instanceCount) {
    if (!pass || !pass->pipeline || indexCount == 0) {
        return;
    }
    refreshGeometryResources(pass);
    for (UINT slot = 0; slot < 16; ++slot) {
        if (pass->vertexBuffers[slot] && !pass->vertexBufferResources[slot]) {
            // A buffer was requested but could not be given the vertex bind
            // flag (for example, a dedicated constant buffer).  Drawing
            // without it would be invalid D3D11 usage, so skip the draw.
            static bool warned = false;
            if (!warned) {
                warned = true;
                std::fprintf(stderr,
                             "[dx11] indexed draw with an unbindable vertex buffer; skipped\n");
            }
            return;
        }
    }
    if (!pass->indexBufferResource || !pass->indexBuffer) {
        static bool warned = false;
        if (!warned) {
            warned = true;
            std::fprintf(stderr,
                         "[dx11] indexed draw without a bound index buffer; skipped\n");
        }
        return;
    }
    if (instanceCount == 0) {
        return;
    }

    const UINT bytesPerIndex =
        pass->indexFormat == DXGI_FORMAT_R32_UINT ? 4u : 2u;
    // A draw whose index range runs past the index buffer is malformed (a
    // caller passed a byte offset or a stale size).  D3D11 treats it as
    // undefined usage; WARP can remove the device.  Reject it instead.
    if (static_cast<uint64_t>(firstIndex) + indexCount >
        pass->indexBufferSize / bytesPerIndex) {
        static bool warned = false;
        if (!warned) {
            warned = true;
            std::fprintf(
                stderr,
                "[dx11] indexed draw range out of bounds; skipped "
                "(first=%u count=%u indexBytes=%u ibBytes=%u)\n",
                firstIndex, indexCount, bytesPerIndex, pass->indexBufferSize);
        }
        return;
    }

    if (pass->pipeline->topology == kTopologyTriangleFan) {
        std::string error;
        if (!pass->indexBuffer->hasShadow &&
            !readBackBuffer(pass->indexBuffer, error)) {
            std::fprintf(stderr, "[dx11] fan index readback failed: %s\n", error.c_str());
            return;
        }
        std::vector<uint32_t>& source = pass->fanSourceScratch;
        source.resize(static_cast<size_t>(indexCount));
        const uint8_t* raw = pass->indexBuffer->shadow.data() +
                             static_cast<size_t>(firstIndex) * bytesPerIndex;
        for (UINT i = 0; i < indexCount; ++i) {
            source[i] = bytesPerIndex == 4
                            ? reinterpret_cast<const uint32_t*>(raw)[i]
                            : reinterpret_cast<const uint16_t*>(raw)[i];
        }
        std::vector<uint32_t>& fan = pass->fanOutputScratch;
        if (!fanFromIndices(source.data(), indexCount, baseVertex, fan) || fan.empty()) {
            return;
        }
        if (!uploadFanIndices(pass, fan.data(), static_cast<UINT>(fan.size()), error)) {
            std::fprintf(stderr, "[dx11] fan index upload failed: %s\n", error.c_str());
            return;
        }
        if (!syncPassDepthStencil(pass)) {
            return;
        }
        // fanFromIndices bakes baseVertex into the expanded indices, so the
        // D3D11 SV_VertexID already equals the GL gl_VertexID.
        setPassVertexIdOffset(pass, 0u);
        recordDraw(
            pass,
            true,
            static_cast<UINT>(fan.size()),
            0,
            0,
            instanceCount,
            4,
            static_cast<UINT>(D3D11_PRIMITIVE_TOPOLOGY_TRIANGLELIST));
        pass->device->context->IASetPrimitiveTopology(
            D3D11_PRIMITIVE_TOPOLOGY_TRIANGLELIST);
        pass->device->context->DrawIndexedInstanced(
            static_cast<UINT>(fan.size()), instanceCount, 0, 0, 0);
        restoreIndexBuffer(pass);
        probeDeviceAfterDraw(pass->device, "DrawIndexedInstanced(fan)");
        return;
    }

    if (!syncPassDepthStencil(pass)) {
        return;
    }
    // D3D11 excludes BaseVertexLocation from SV_VertexID; GL adds it.
    setPassVertexIdOffset(pass, static_cast<UINT>(baseVertex));
    recordDraw(
        pass,
        true,
        indexCount,
        firstIndex,
        baseVertex,
        instanceCount,
        bytesPerIndex,
        static_cast<UINT>(pass->pipeline->topology));
    pass->device->context->DrawIndexedInstanced(
        indexCount, instanceCount, firstIndex, baseVertex, 0);
    probeDeviceAfterDraw(pass->device, "DrawIndexedInstanced");
}

void passDraw(RenderPass* pass, UINT firstVertex, UINT vertexCount, UINT instanceCount) {
    if (!pass || !pass->pipeline || vertexCount == 0) {
        return;
    }
    refreshGeometryResources(pass);
    for (UINT slot = 0; slot < 16; ++slot) {
        if (pass->vertexBuffers[slot] && !pass->vertexBufferResources[slot]) {
            static bool warned = false;
            if (!warned) {
                warned = true;
                std::fprintf(stderr,
                             "[dx11] draw with an unbindable vertex buffer; skipped\n");
            }
            return;
        }
    }
    if (instanceCount == 0) {
        return;
    }

    if (pass->pipeline->topology == kTopologyTriangleFan) {
        if (vertexCount < 3) {
            return;
        }
        std::vector<uint32_t>& source = pass->fanSourceScratch;
        source.resize(static_cast<size_t>(vertexCount));
        for (UINT i = 0; i < vertexCount; ++i) {
            source[i] = firstVertex + i;
        }
        std::vector<uint32_t>& fan = pass->fanOutputScratch;
        if (!fanFromIndices(source.data(), vertexCount, 0, fan) || fan.empty()) {
            return;
        }
        std::string error;
        if (!uploadFanIndices(pass, fan.data(), static_cast<UINT>(fan.size()), error)) {
            std::fprintf(stderr, "[dx11] fan index upload failed: %s\n", error.c_str());
            return;
        }
        if (!syncPassDepthStencil(pass)) {
            return;
        }
        // The expanded indices carry firstVertex, matching GL gl_VertexID.
        setPassVertexIdOffset(pass, 0u);
        recordDraw(
            pass,
            true,
            static_cast<UINT>(fan.size()),
            0,
            0,
            instanceCount,
            4,
            static_cast<UINT>(D3D11_PRIMITIVE_TOPOLOGY_TRIANGLELIST));
        pass->device->context->IASetPrimitiveTopology(
            D3D11_PRIMITIVE_TOPOLOGY_TRIANGLELIST);
        pass->device->context->DrawIndexedInstanced(
            static_cast<UINT>(fan.size()), instanceCount, 0, 0, 0);
        restoreIndexBuffer(pass);
        probeDeviceAfterDraw(pass->device, "DrawIndexedInstanced(fan)");
        return;
    }

    if (!syncPassDepthStencil(pass)) {
        return;
    }
    // D3D11 excludes StartVertexLocation from SV_VertexID; GL adds it.
    setPassVertexIdOffset(pass, firstVertex);
    recordDraw(
        pass,
        false,
        vertexCount,
        firstVertex,
        0,
        instanceCount,
        0,
        static_cast<UINT>(pass->pipeline->topology));
    pass->device->context->DrawInstanced(vertexCount, instanceCount, firstVertex, 0);
    probeDeviceAfterDraw(pass->device, "DrawInstanced");
}

void passDrawIndexedBatch(RenderPass* pass, const int* commands, UINT commandCount) {
    if (!pass || !pass->pipeline || !commands || commandCount == 0) {
        return;
    }
    refreshGeometryResources(pass);
    for (UINT slot = 0; slot < 16; ++slot) {
        if (pass->vertexBuffers[slot] && !pass->vertexBufferResources[slot]) {
            static bool warned = false;
            if (!warned) {
                warned = true;
                std::fprintf(stderr,
                             "[dx11] indexed draw with an unbindable vertex buffer; skipped\n");
            }
            return;
        }
    }
    if (!pass->indexBufferResource || !pass->indexBuffer) {
        static bool warned = false;
        if (!warned) {
            warned = true;
            std::fprintf(stderr,
                         "[dx11] indexed draw without a bound index buffer; skipped\n");
        }
        return;
    }
    if (pass->pipeline->topology == kTopologyTriangleFan) {
        // Triangle fans expand into a temporary index buffer per command, so
        // keep the single-draw path for that rare topology.
        for (UINT i = 0; i < commandCount; ++i) {
            const int* command = commands + static_cast<size_t>(i) * 4;
            if (command[1] <= 0 || command[3] <= 0) {
                continue;
            }
            passDrawIndexed(
                pass,
                static_cast<UINT>(command[0]),
                static_cast<UINT>(command[1]),
                command[2],
                static_cast<UINT>(command[3]));
        }
        return;
    }
    const UINT bytesPerIndex =
        pass->indexFormat == DXGI_FORMAT_R32_UINT ? 4u : 2u;
    const UINT indexCapacity = pass->indexBufferSize / bytesPerIndex;
    const UINT topology = static_cast<UINT>(pass->pipeline->topology);
    if (!syncPassDepthStencil(pass)) {
        return;
    }
    ID3D11DeviceContext* context = pass->device->context.Get();
    for (UINT i = 0; i < commandCount; ++i) {
        const int* command = commands + static_cast<size_t>(i) * 4;
        if (command[1] <= 0 || command[3] <= 0) {
            continue;
        }
        const UINT firstIndex = static_cast<UINT>(command[0]);
        const UINT indexCount = static_cast<UINT>(command[1]);
        const int baseVertex = command[2];
        const UINT instanceCount = static_cast<UINT>(command[3]);
        if (static_cast<uint64_t>(firstIndex) + indexCount > indexCapacity) {
            static bool warned = false;
            if (!warned) {
                warned = true;
                std::fprintf(
                    stderr,
                    "[dx11] indexed draw range out of bounds; skipped "
                    "(first=%u count=%u indexBytes=%u ibBytes=%u)\n",
                    firstIndex, indexCount, bytesPerIndex, pass->indexBufferSize);
            }
            continue;
        }
        setPassVertexIdOffset(pass, static_cast<UINT>(baseVertex));
        recordDraw(
            pass,
            true,
            indexCount,
            firstIndex,
            baseVertex,
            instanceCount,
            bytesPerIndex,
            topology);
        context->DrawIndexedInstanced(
            indexCount, instanceCount, firstIndex, baseVertex, 0);
        probeDeviceAfterDraw(pass->device, "DrawIndexedInstanced");
    }
}

void passDrawBatch(RenderPass* pass, const int* commands, UINT commandCount) {
    if (!pass || !pass->pipeline || !commands || commandCount == 0) {
        return;
    }
    refreshGeometryResources(pass);
    for (UINT slot = 0; slot < 16; ++slot) {
        if (pass->vertexBuffers[slot] && !pass->vertexBufferResources[slot]) {
            static bool warned = false;
            if (!warned) {
                warned = true;
                std::fprintf(stderr,
                             "[dx11] draw with an unbindable vertex buffer; skipped\n");
            }
            return;
        }
    }
    if (pass->pipeline->topology == kTopologyTriangleFan) {
        for (UINT i = 0; i < commandCount; ++i) {
            const int* command = commands + static_cast<size_t>(i) * 3;
            if (command[1] <= 0 || command[2] <= 0) {
                continue;
            }
            passDraw(
                pass,
                static_cast<UINT>(command[0]),
                static_cast<UINT>(command[1]),
                static_cast<UINT>(command[2]));
        }
        return;
    }
    if (!syncPassDepthStencil(pass)) {
        return;
    }
    ID3D11DeviceContext* context = pass->device->context.Get();
    const UINT topology = static_cast<UINT>(pass->pipeline->topology);
    for (UINT i = 0; i < commandCount; ++i) {
        const int* command = commands + static_cast<size_t>(i) * 3;
        if (command[1] <= 0 || command[2] <= 0) {
            continue;
        }
        const UINT firstVertex = static_cast<UINT>(command[0]);
        const UINT vertexCount = static_cast<UINT>(command[1]);
        const UINT instanceCount = static_cast<UINT>(command[2]);
        setPassVertexIdOffset(pass, firstVertex);
        recordDraw(
            pass,
            false,
            vertexCount,
            firstVertex,
            0,
            instanceCount,
            0,
            topology);
        context->DrawInstanced(vertexCount, instanceCount, firstVertex, 0);
        probeDeviceAfterDraw(pass->device, "DrawInstanced");
    }
}

// ---------------------------------------------------------------------------
// Fences / queries
// ---------------------------------------------------------------------------
Fence* createFence(Device* device, std::string& error) {
    if (!device) {
        error = "createFence: no device";
        return nullptr;
    }
    D3D11_QUERY_DESC desc{};
    desc.Query = D3D11_QUERY_EVENT;
    Fence* fence = new Fence();
    fence->device = device;
    const HRESULT hr = device->device->CreateQuery(
        &desc, fence->query.GetAddressOf());
    if (FAILED(hr)) {
        noteDeviceFailure(device, "CreateQuery(event)", hr);
        error = "CreateQuery(event) failed: " + hresultToString(hr) +
                deviceFailureSuffix(device);
        delete fence;
        return nullptr;
    }
    // Mark the current position in the command stream.
    device->context->End(fence->query.Get());
    return fence;
}

bool fenceCompleted(Fence* fence) {
    if (!fence || !fence->query) {
        return true;
    }
    const HRESULT hr = fence->device->context->GetData(
        fence->query.Get(), nullptr, 0, 0);
    if (hr == S_OK) {
        return true;
    }
    if (hr == S_FALSE) {
        return false;
    }
    noteDeviceFailure(fence->device, "fence GetData", hr);
    // A device error is not a reason to make a GL status query spin forever.
    return true;
}

bool fenceAwait(Fence* fence, int64_t timeoutNanos) {
    if (!fence || !fence->query) {
        return true;
    }
    // GpuFence.awaitCompletion follows glClientWaitSync: the timeout is in
    // nanoseconds.  Long.MAX_VALUE is the "wait forever" sentinel.
    const bool infinite =
        timeoutNanos < 0 || timeoutNanos == std::numeric_limits<int64_t>::max();
    const auto deadline = std::chrono::steady_clock::now() +
                          std::chrono::nanoseconds(infinite ? 0 : timeoutNanos);

    // GetData on an event query returns S_FALSE until the GPU has processed
    // the query.  The query is only submitted when the immediate context is
    // flushed or presented.  During shutdown the last world frame may never be
    // presented, so the fence would remain pending until the client shutdown
    // watchdog fires.  Submit pending commands once, but only when the query
    // is not already complete, to keep the normal path allocation-free.
    static std::atomic<bool> loggedFlush{false};
    HRESULT hr = fence->device->context->GetData(
        fence->query.Get(), nullptr, 0, 0);
    if (hr == S_FALSE) {
        fence->device->context->Flush();
        if (!loggedFlush.exchange(true)) {
            std::fprintf(
                stderr,
                "[dx11] fenceAwait: flushed pending context (%s %s)\n",
                __DATE__,
                __TIME__);
        }
        hr = fence->device->context->GetData(
            fence->query.Get(), nullptr, 0, 0);
    }
    for (;;) {
        if (hr == S_OK) {
            return true;
        }
        if (hr != S_FALSE) {
            noteDeviceFailure(fence->device, "fence GetData", hr);
            return false;
        }
        if (!infinite && std::chrono::steady_clock::now() >= deadline) {
            return false;
        }
        std::this_thread::sleep_for(std::chrono::microseconds(100));
        hr = fence->device->context->GetData(
            fence->query.Get(), nullptr, 0, 0);
    }
}

void destroyFence(Fence* fence) {
    if (!fence) {
        return;
    }
    fence->query.Reset();
    delete fence;
}

Query* createTimerQuery(Device* device, std::string& error) {
    if (!device) {
        error = "createTimerQuery: no device";
        return nullptr;
    }
    Query* query = new Query();
    query->device = device;

    D3D11_QUERY_DESC desc{};
    desc.Query = D3D11_QUERY_TIMESTAMP_DISJOINT;
    HRESULT hr = device->device->CreateQuery(
        &desc, query->disjoint.GetAddressOf());
    if (FAILED(hr)) {
        error = "CreateQuery(timestamp disjoint) failed: " + hresultToString(hr);
        destroyQuery(query);
        return nullptr;
    }
    desc.Query = D3D11_QUERY_TIMESTAMP;
    hr = device->device->CreateQuery(&desc, query->start.GetAddressOf());
    if (FAILED(hr)) {
        error = "CreateQuery(timestamp start) failed: " + hresultToString(hr);
        destroyQuery(query);
        return nullptr;
    }
    hr = device->device->CreateQuery(&desc, query->end.GetAddressOf());
    if (FAILED(hr)) {
        error = "CreateQuery(timestamp end) failed: " + hresultToString(hr);
        destroyQuery(query);
        return nullptr;
    }

    device->context->Begin(query->disjoint.Get());
    device->context->End(query->start.Get());
    query->begun = true;
    return query;
}

void timerQueryEnd(Query* query) {
    if (!query || !query->begun || query->ended) {
        return;
    }
    query->device->context->End(query->end.Get());
    query->device->context->End(query->disjoint.Get());
    query->ended = true;
}

bool queryGetValue(Query* query, int64_t& nanos, bool& ready, bool wait) {
    ready = false;
    if (!query || !query->ended) {
        return false;
    }
    if (query->hasResult) {
        nanos = query->resultNanos;
        ready = true;
        return true;
    }

    const UINT flags = wait ? 0 : D3D11_ASYNC_GETDATA_DONOTFLUSH;
    D3D11_QUERY_DATA_TIMESTAMP_DISJOINT disjoint{};
    HRESULT hr = query->device->context->GetData(
        query->disjoint.Get(), &disjoint, sizeof(disjoint), flags);
    if (hr == S_FALSE) {
        return false;
    }
    if (FAILED(hr)) {
        query->hasResult = true;
        query->resultNanos = 0;
        ready = true;
        return true;
    }

    UINT64 start = 0;
    UINT64 end = 0;
    hr = query->device->context->GetData(
        query->start.Get(), &start, sizeof(start), flags);
    if (hr == S_FALSE) {
        return false;
    }
    if (SUCCEEDED(hr)) {
        hr = query->device->context->GetData(
            query->end.Get(), &end, sizeof(end), flags);
    }
    if (hr == S_FALSE) {
        return false;
    }

    query->hasResult = true;
    if (FAILED(hr) || disjoint.Disjoint || disjoint.Frequency == 0 ||
        end < start) {
        query->resultNanos = 0;
    } else {
        query->resultNanos = static_cast<int64_t>(
            static_cast<double>(end - start) * 1.0e9 /
            static_cast<double>(disjoint.Frequency));
    }
    nanos = query->resultNanos;
    ready = true;
    return true;
}

Query* createOcclusionQuery(Device* device, bool predicate, std::string& error) {
    if (!device) {
        error = "createOcclusionQuery: no device";
        return nullptr;
    }
    Query* query = new Query();
    query->device = device;
    query->predicate = predicate;

    D3D11_QUERY_DESC desc{};
    desc.Query = predicate ? D3D11_QUERY_OCCLUSION_PREDICATE
                           : D3D11_QUERY_OCCLUSION;
    const HRESULT hr = device->device->CreateQuery(
        &desc, query->occlusion.GetAddressOf());
    if (FAILED(hr)) {
        error = "CreateQuery(occlusion) failed: " + hresultToString(hr);
        destroyQuery(query);
        return nullptr;
    }
    return query;
}

void occlusionQueryBegin(Query* query) {
    if (!query || !query->occlusion || query->closed || query->begun) {
        return;
    }
    query->device->context->Begin(query->occlusion.Get());
    query->begun = true;
    query->ended = false;
    query->hasResult = false;
    query->resultCount = 0;
}

void occlusionQueryEnd(Query* query) {
    if (!query || !query->occlusion || query->closed || !query->begun
        || query->ended) {
        return;
    }
    query->device->context->End(query->occlusion.Get());
    query->ended = true;
    // D3D11 requires End before the next Begin.  Leaving begun set made every
    // later begin/end on this query a no-op, so all results after the first
    // repeated the first bracket's sample count.
    query->begun = false;
}

bool occlusionQueryResult(Query* query, uint64_t& value, bool wait) {
    if (!query || !query->occlusion || query->closed || !query->ended) {
        return false;
    }
    if (query->hasResult) {
        value = query->resultCount;
        return true;
    }
    const UINT flags = wait ? 0 : D3D11_ASYNC_GETDATA_DONOTFLUSH;
    HRESULT hr = S_OK;
    if (query->predicate) {
        // D3D11 returns a 4-byte BOOL for the predicate form.
        BOOL passed = FALSE;
        hr = query->device->context->GetData(
            query->occlusion.Get(), &passed, sizeof(passed), flags);
        if (hr == S_OK) {
            query->resultCount = passed ? 1u : 0u;
        }
    } else {
        UINT64 samples = 0;
        hr = query->device->context->GetData(
            query->occlusion.Get(), &samples, sizeof(samples), flags);
        if (hr == S_OK) {
            query->resultCount = samples;
        }
    }
    if (hr == S_OK) {
        query->hasResult = true;
        value = query->resultCount;
        return true;
    }
    if (FAILED(hr)) {
        // A removed device cannot answer; report zero instead of spinning.
        query->resultCount = 0;
        query->hasResult = true;
        value = 0;
        return true;
    }
    return false;
}

void destroyQuery(Query* query) {
    if (!query) {
        return;
    }
    query->occlusion.Reset();
    query->end.Reset();
    query->start.Reset();
    query->disjoint.Reset();
    delete query;
}

}  // namespace dx11mc
