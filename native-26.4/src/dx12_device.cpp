#include "dx12_device.h"
#include "dx12_rt_scene.h"
#include "ngx_dlss.h"
#include "ngx_dlss_render.h"
#include "dxcapi.h"

#include <dxgi.h>

#include <cstdio>
#include <cstdarg>
#include <cstdlib>
#include <cstring>
#include <cmath>
#include <algorithm>
#include <array>
#include <filesystem>
#include <fstream>
#include <memory>
#include <sstream>
#include <string>
#include <vector>
#include <atomic>
#include <chrono>
#include <condition_variable>
#include <mutex>
#include <thread>
#include <unordered_map>

namespace dx12mc {

Dx12Surface* gActiveSurface = nullptr;  // P18：当前 active surface（渲染线程单例）

namespace {

DeviceContext gCtx;
// D3D12 pipeline/root-signature creation is serialized: Iris compiles PSOs on
// worker threads while the render thread may also create pipelines, and the
// debug-layer/InfoQueue state is not safe for concurrent failures.
std::mutex gPipelineCreateMutex;

// P6：延迟销毁（官方 queueForDestroy 语义）。D3D12 资源若被一个"打开但
// 未提交"的命令列表引用（如共享渲染 encoder 长时间打开期间 vanilla 临时
// 创建并 close 的 staging buffer），立即释放会在 Close 时报 E_INVALIDARG
// （"was deleted prior to closing the command list"）。因此 destroyObject
// 只登记到 pending，等所有打开的命令列表都提交完成（submit 同步等待后）
// 才统一 delete。
// P46 fix：待删对象 + 其"必须已完成的 queue fence 值"。
// 仅凭"没有打开的命令列表"就判定可释放是**不够的**：命令列表可以已经 Close
// 并 ExecuteCommandLists 提交，但仍在 GPU 上飞行（三帧飞行）。此时 Release
// 底层 ID3D12Resource 会被调试层判定为 CORRUPTION：
//   ID3D12Resource3::<final-release>: CORRUPTION: An ID3D12Resource object
//   (...) is referenced by GPU operations in-flight on Command Queue (...)
// → RaiseException(0x0000087D) → 无调试器时进程终止（本次实测崩溃根因）。
// 现在每个对象登记释放门槛，flush 时只释放 gCtx.queueFence 已完成到该值的
// 条目，未满足的留到后续帧，不阻塞渲染线程。
struct PendingDelete {
    Dx12Object* obj;
    UINT64 requiredFence;
};
std::vector<PendingDelete> gPendingDeletes;
std::atomic<int> gOpenListCount{0};  // 当前打开（已 begin 未提交）的命令列表数

// P47 fix（#921 CORRUPTION 根因）：destroyObject 发生时若仍有**打开**的命令列表
// （gOpenListCount>0），该对象可能被这条"尚未提交"的列表引用，而它的提交时刻
// 未知——可能远在若干帧之后（queue fence 值高得多）。此时用 destroy 当下的
// queueFenceValue 作为门槛必然偏低。
// 实测场景：加载期存在一条长期保持打开的共享列表，装载尾声才一次性
// Close→Execute 提交（qf=54）；而在此期间被 destroy 的 12381 个对象记录的
// requiredFence 全部 ≤53，于是 flush 在 gpuDone=53 时把这批资源 final-release，
// 而引用它们的 qf=54 提交仍在 GPU 在飞 → 调试层 #921 CORRUPTION → RaiseException。
// 解决办法：这类对象先登记"阻塞哨兵值"，直到所有打开列表都已提交
// （flush 时 gOpenListCount 归零）才回填真实门槛（见 flushPendingDeletes）。
const UINT64 kFenceBlockedByOpenList = UINT64_MAX;

// P44 诊断：flushPendingDeletes 崩溃定位用。崩溃过滤器读取这些值即可知道
// 崩溃发生在哪个延迟删除对象上（delete 前的最后一次记录），无需逐行日志。
Dx12Object* volatile gPdDeletingObj = nullptr;  // 当前正在 delete 的对象
volatile long gPdDeletingIndex = -1;            // 其在 gPendingDeletes 中的下标
volatile long gPdDeletingTotal = 0;             // 本次 flush 的待删对象总数
volatile long gPdInProgress = 0;                // flush 重入保护（Interlocked）

// P6：SRV / sampler 描述符堆槽位复用。纹理 view 与 sampler 长会话累积分配，
// gNextSrv 单调递增会耗尽 4096 槽位（窗口 resize 触发 RenderTarget 重建 view
// 时崩溃："srv heap exhausted"）。对象销毁时把槽位归还 free-list。
std::vector<UINT> gFreeSrvSlots;
std::vector<UINT> gFreeSamplerSlots;

// P45 fix（崩溃根因）：以上两个容器会被多线程并发访问——
//   渲染线程：present 后 flushPendingDeletes() 遍历 gPendingDeletes 并
//             向 gFree*Slots 归还槽位；
//   主线程  ：JNI destroyObject() push_back、allocSrvSlot/allocSamplerSlot
//             从 gFree*Slots 取用。
// 此前完全无锁：渲染线程正在遍历 pending 时，主线程 push_back 触发 vector
// 扩容 → 渲染线程的迭代器指向已被释放的旧缓冲区 → 读到旧/垃圾 Dx12Object*
// → delete 已释放对象 → ComPtr<ID3D12Resource>::Release() 落到已析构内存
// → D3D12 调试层（D3D12SDKLayers.dll）判定 CORRUPTION 并
// RaiseException(0x0000087D) → 无调试器时进程终止。这就是"加载末期
// flushPendingDeletes: begin count=12425 后立刻 FATAL"的成因。
// 下面两个互斥量把所有对上述容器的访问串行化。
std::mutex gPendingMutex;   // 保护 gPendingDeletes
std::mutex gFreeSlotMutex;  // 保护 gFreeSrvSlots / gFreeSamplerSlots

// ---------------------------------------------------------------------------
// P60：Buffer 复用池（deferred-free allocator）。
//
// 现象：稳态采样显示主线程热点是 dx12CreateBuffer（每采样窗 20–31 次），
// 调用链 StagedVertexBuffer$GpuBufferPool.endFrame → close → dx12DestroyResource
// → 下一帧 acquire 池空 → Dx12GpuBuffer.<init> → dx12CreateBuffer。官方池每帧
// 都会 close 掉 available 池（其 Vulkan 实现下重新分配来自廉价的内存池，故无碍），
// 而我们的 close 会真正走 CreateCommittedResource：D3D12 最小分配粒度 64KB，
// DEFAULT 堆还需驱动侧零初始化 → 每帧风暴。
//
// 方案：复用既有「fence 门控延迟删除」路径——flushPendingDeletes 释放
// Kind::Buffer 时不再 delete，而是把对象转入按 (heapType, 256 对齐容量) 分档的
// 空闲池；createBuffer 优先取出复用其 ID3D12Resource。
// 安全性：入池仅发生在 requiredFence 已被 queue fence 覆盖之后（GPU 已不再引用
// 该资源），故复用无 hazard。容量封顶，超限即真释放，避免长会话内存膨胀。
// ---------------------------------------------------------------------------
struct PooledBuffer {
    Dx12Object* obj;  // 保持存活的对象（resource 已 Unmap、无在飞引用）
};
std::vector<PooledBuffer> gFreeBuffers;
size_t gFreeBufferBytes = 0;
std::mutex gFreeBufferMutex;  // 保护 gFreeBuffers / gFreeBufferBytes
constexpr size_t kMaxFreeBufferBytes = 96ull * 1024 * 1024;  // 96MB 封顶

// buffer 的 D3D12 资源容量（真实资源宽度；回退到逻辑 size 的 256 对齐）。
// 复用后 obj->size 会被设为更小的请求值，必须用资源真实宽度记账/匹配，
// 否则池内条目容量被低估，后续更大请求无法命中。
UINT64 bufferCapacity(const Dx12Object* o) {
    if (o->resource) {
        return (UINT64)o->resource->GetDesc().Width;
    }
    return ((UINT64)o->size + 255ULL) & ~255ULL;
}

// 从复用池取出容量 >= 请求值的 buffer（best-fit，最小可用者）；无匹配返回 nullptr。
// 之前要求容量完全相等，而实体渲染的 StagedVertexBuffer 尺寸逐帧变化 → 几乎每帧
// 全部 miss、走 CreateCommittedResource（D3D12 最小分配粒度 64KB + DEFAULT 堆
// 零初始化，是主线程最大热点）。改为「不小于请求值即可复用」，底层资源更大无害
// （消费方用的是 obj->size 逻辑长度）。
Dx12Object* takePooledBuffer(D3D12_HEAP_TYPE heapType, UINT64 capacity,
    D3D12_RESOURCE_FLAGS flags = D3D12_RESOURCE_FLAG_NONE) {
    std::lock_guard<std::mutex> lk(gFreeBufferMutex);
    size_t best = SIZE_MAX;
    UINT64 bestCap = 0;
    // P69：要求 UAV 的 buffer 绝不能复用没带 ALLOW_UNORDERED_ACCESS 的资源，
    // 否则 CreateUnorderedAccessView / 状态过渡会失败。
    const bool needUav =
        (flags & D3D12_RESOURCE_FLAG_ALLOW_UNORDERED_ACCESS) != 0;
    for (size_t i = 0; i < gFreeBuffers.size(); ++i) {
        PooledBuffer& pb = gFreeBuffers[i];
        if (pb.obj->heapType != heapType) continue;
        if (needUav && pb.obj->resource &&
            (pb.obj->resource->GetDesc().Flags &
             D3D12_RESOURCE_FLAG_ALLOW_UNORDERED_ACCESS) == 0) {
            continue;
        }
        UINT64 cap = bufferCapacity(pb.obj);
        if (cap < capacity) continue;
        if (best == SIZE_MAX || cap < bestCap) {
            best = i;
            bestCap = cap;
        }
    }
    if (best == SIZE_MAX) return nullptr;
    Dx12Object* obj = gFreeBuffers[best].obj;
    gFreeBufferBytes -= bestCap;
    gFreeBuffers[best] = gFreeBuffers.back();
    gFreeBuffers.pop_back();
    return obj;
}

// 把 fence 已覆盖的 buffer 归还复用池；超容量则真释放。
void recyclePooledBuffer(Dx12Object* obj) {
    UINT64 capacity = bufferCapacity(obj);
    {
        std::lock_guard<std::mutex> lk(gFreeBufferMutex);
        if (gFreeBufferBytes + capacity <= kMaxFreeBufferBytes) {
            gFreeBuffers.push_back(PooledBuffer{obj});
            gFreeBufferBytes += capacity;
            return;
        }
    }
    delete obj;
}

// 释放所有 pending 删除对象。调用前提：没有打开的命令列表（全部已提交并
// 同步等待完成），此时被删资源不再被任何命令列表引用，可安全释放。
// 定义在匿名 namespace 外，以便 destroySurface 等跨编译单元调用。
// （见 dx12_device.cpp 第 235 行之后）

// 描述符堆槽位分配（P2 简单递增；P3 渲染层再做槽位回收）
UINT gNextSrv = 0;
UINT gNextRtv = 0;        // 持久 RTV 槽位（surface backbuffer 用，不随帧清零）
thread_local UINT gNextFrameRtv = 0;   // P24：帧级瞬态 RTV 槽位（beginRenderPass/clearColorTexture）
thread_local UINT gNextDsv = 0;
UINT gNextSampler = 0;

// P6 修复（srv heap exhausted）：Minecraft 资源包加载/窗口 resize 的瞬时
// 峰值会同时持有数千个 texture view（旧 view 在 pending 删除队列尚未归还
// 槽位 + 新 view 批量创建），4096 槽位实测耗尽 → 资源包被移除 → GUI draws
// 为空 → 渲染目标只剩 clear 色 → 黑屏（按钮有声音）。D3D12 CBV_SRV_UAV
// SHADER_VISIBLE 堆上限 1,000,000（Tier1），一次性开大彻底消除该崩溃点；
// free-list 槽位复用仍保留，覆盖长期会话的泄漏兜底。
// Issue #10：图集上传期间 TextureAtlas.uploadInitialContents 会为每个
// sprite 的每个 mip 级各创建一个 GpuTextureView（mipLevelCount ×
// staticSprites.size() 个），且整轮资源重载期间共享 encoder 的命令列表一直
// 未提交（gOpenListCount>0）→ 延迟删除的 view 槽位无法回收 → 累计 view 数
// 等于累计 draw 数。原 65536 在大整合包下同样接近耗尽（此前的 32768 ring
// 崩溃即发生在此阈值之前）。提升到 262144，为累计 view 留出约 4 倍余量。
constexpr UINT kSrvHeapSize = 262144;
constexpr UINT kRtvHeapSize = 2048;
// P24：帧级瞬态 RTV 堆容量。单帧 render pass 附件 + clear 数量远小于 256；
// 每帧从 0 复用（submit 阻塞等待 GPU 完成，CPU 侧重写描述符安全）。
constexpr UINT kFrameRtvHeapSize = 256;
constexpr UINT kDsvHeapSize = 256;
// 注意：D3D12 对 SAMPLER 描述符堆有硬上限 2048（所有 feature level），
// 扩到此值即为最大；再大 CreateDescriptorHeap 直接失败（曾设为 4096 导致
// 堆创建失败 → ensureDevice 半初始化 → createSampler 解引用 null 堆 AV）。
constexpr UINT kSamplerHeapSize = 2048;

// P6：瞬时描述符堆（drawHeap）每帧半区容量 + 总数（ring x4，配合三帧飞行）
// 注意：D3D12 root signature 的 descriptor table 从 heapBase 绝对寻址，
// GPU 命令列表在提交后仍会持续读取这些描述符直到 fence 完成。
// 三帧飞行（N、N+1、N+2 同时在空中），需要 4 个半区确保帧 N+2 写时
// 不会覆盖帧 N（GPU 仍在读）所使用的半区。
// P33 async：每帧段槽位数 = 同步 ring 保留区 + 各 worker 分区之和。
// 开启异步分区后，每段起始 kAsyncSyncRingReserve 个槽位归同步路径 ring，
// 其余 kAsyncWorkerSlotsPerSection 个槽位按 worker 均分（见
// PartitionedDescriptorAllocator::init）。两区严格互不重叠，故此处必须等于
// 二者之和，否则 worker 分区会越界写入相邻帧段。
constexpr UINT kDrawHeapPerFrame = kAsyncSyncRingReserve + kAsyncWorkerSlotsPerSection;
constexpr UINT kDrawHeapSections = 4;
constexpr UINT kDrawHeapSize = kDrawHeapPerFrame * kDrawHeapSections;
// Iris/DX12: transient sampler descriptor ring (separate SAMPLER heap, 2048 max).
constexpr UINT kDrawSamplerPerFrame = 512;
constexpr UINT kDrawSamplerHeapSize = kDrawSamplerPerFrame * kDrawHeapSections;

// P33 async：同步 ring 在当前帧段内可用的槽位数。
// 未开启异步分区（syncRingReserve==0）时同步路径独占整段；开启后每段起始的
// syncRingReserve 个槽位归同步 ring，其余归 worker 分区，二者绝不重叠。
inline UINT syncRingCapacity() {
    return gCtx.syncRingReserve > 0 ? gCtx.syncRingReserve : kDrawHeapPerFrame;
}

// P45 fix：pending 列表 / free-list 的加锁访问辅助（供本文件各处复用）。
size_t pendingDeletesCount() {
    std::lock_guard<std::mutex> lk(gPendingMutex);
    return gPendingDeletes.size();
}
int popFreeSrvSlot() {
    std::lock_guard<std::mutex> lk(gFreeSlotMutex);
    if (gFreeSrvSlots.empty()) return -1;
    int slot = (int)gFreeSrvSlots.back();
    gFreeSrvSlots.pop_back();
    return slot;
}
int popFreeSamplerSlot() {
    std::lock_guard<std::mutex> lk(gFreeSlotMutex);
    if (gFreeSamplerSlots.empty()) return -1;
    int slot = (int)gFreeSamplerSlots.back();
    gFreeSamplerSlots.pop_back();
    return slot;
}
size_t freeSrvSlotCount() {
    std::lock_guard<std::mutex> lk(gFreeSlotMutex);
    return gFreeSrvSlots.size();
}
size_t freeSamplerSlotCount() {
    std::lock_guard<std::mutex> lk(gFreeSlotMutex);
    return gFreeSamplerSlots.size();
}

// 从 free-list 复用或从堆尾分配一个 SRV 槽位；失败填充 err 返回 -1。
int allocSrvSlot(std::string& err) {
    int slot = popFreeSrvSlot();
    if (slot >= 0) return slot;
    // P6 兜底：堆满但存在未 flush 的延迟删除对象且没有打开的命令列表时，
    // 先 flush 一次再重试（正常路径 submit 后已 flush，此分支仅防御性的
    // 覆盖"批量 create+destroy 夹在两次 submit 之间"的时序）。
    // 注意：flush 内部会取 gFreeSlotMutex，故上面必须先释放锁（popFree*
    // 为独立作用域），否则死锁。
    if (gNextSrv >= kSrvHeapSize && gOpenListCount == 0 && pendingDeletesCount() > 0) {
        flushPendingDeletes();
        slot = popFreeSrvSlot();
        if (slot >= 0) return slot;
    }
    if (gNextSrv >= kSrvHeapSize) {
        // 诊断：若仍耗尽，打印堆使用画像定位泄漏（live 近似 = next - free，
        // 实际持有者 = next - free - pending 中未 flush 的 view）。
        err = "srv heap exhausted (next=" + std::to_string((long long)gNextSrv)
            + " free=" + std::to_string((long long)freeSrvSlotCount())
            + " pending=" + std::to_string((long long)pendingDeletesCount())
            + " openLists=" + std::to_string(gOpenListCount.load()) + ")";
        return -1;
    }
    return (int)gNextSrv++;
}

// 同上，sampler 槽位。
int allocSamplerSlot(std::string& err) {
    int slot = popFreeSamplerSlot();
    if (slot >= 0) return slot;
    if (gNextSampler >= kSamplerHeapSize && gOpenListCount == 0 && pendingDeletesCount() > 0) {
        flushPendingDeletes();
        slot = popFreeSamplerSlot();
        if (slot >= 0) return slot;
    }
    if (gNextSampler >= kSamplerHeapSize) {
        err = "sampler heap exhausted (next=" + std::to_string((long long)gNextSampler)
            + " free=" + std::to_string((long long)freeSamplerSlotCount())
            + " pending=" + std::to_string((long long)pendingDeletesCount())
            + " openLists=" + std::to_string(gOpenListCount.load()) + ")";
        return -1;
    }
    return (int)gNextSampler++;
}

bool createHeap(ID3D12Device* dev, D3D12_DESCRIPTOR_HEAP_TYPE type,
    UINT count, D3D12_DESCRIPTOR_HEAP_FLAGS flags, ComPtr<ID3D12DescriptorHeap>& out) {
    D3D12_DESCRIPTOR_HEAP_DESC desc{};
    desc.Type = type;
    desc.NumDescriptors = count;
    desc.Flags = flags;
    return SUCCEEDED(dev->CreateDescriptorHeap(&desc, IID_PPV_ARGS(&out)));
}

std::string hrText(HRESULT hr) {
    char buf[64];
    snprintf(buf, sizeof(buf), "HRESULT 0x%08lX", (unsigned long)hr);
    return buf;
}

// 创建 adapter 查询用的 factory + LUID 适配器枚举
std::string queryAdapterName(ID3D12Device* dev) {
    try {
        ComPtr<IDXGIFactory4> factory;
        if (FAILED(CreateDXGIFactory1(IID_PPV_ARGS(&factory)))) return "<factory failed>";
        ComPtr<IDXGIAdapter> adapter;
        if (FAILED(factory->EnumAdapterByLuid(dev->GetAdapterLuid(), IID_PPV_ARGS(&adapter))))
            return "<enum adapter failed>";
        DXGI_ADAPTER_DESC desc{};
        if (FAILED(adapter->GetDesc(&desc))) return "<get desc failed>";
        char name[256] = {};
        WideCharToMultiByte(CP_UTF8, 0, desc.Description, -1, name, sizeof(name), nullptr, nullptr);
        return name;
    } catch (...) {
        return "<exception>";
    }
}

// 设备移除诊断：GetDeviceRemovedReason + 调试层最近消息（定位 0x887A0005 根因）。
std::string deviceStatusText() {
    std::string s;
    if (!gCtx.device) return s;
    HRESULT reason = gCtx.device->GetDeviceRemovedReason();
    s += "GetDeviceRemovedReason=" + hrText(reason);
    if (gCtx.infoQueue) {
        UINT64 count = gCtx.infoQueue->GetNumStoredMessages();
        UINT64 start = count > 24 ? count - 24 : 0;
        for (UINT64 i = start; i < count; ++i) {
            SIZE_T len = 0;
            if (FAILED(gCtx.infoQueue->GetMessage((UINT)i, nullptr, &len))) continue;
            std::vector<char> buf(len > 0 ? len : 1);
            D3D12_MESSAGE* msg = reinterpret_cast<D3D12_MESSAGE*>(buf.data());
            if (SUCCEEDED(gCtx.infoQueue->GetMessage((UINT)i, msg, &len))) {
                s += " | msg[" + std::to_string((long long)i) + "](";
                s += msg->pDescription ? msg->pDescription : "";
                s += ")";
            }
        }
    }
    return s;
}

// P6 诊断：转储并清空调试层 InfoQueue 消息（每帧开始时调用）。验证错误
// （ERROR/CORRUPTION）在 API 调用时写入 InfoQueue，但多数不导致崩溃，若
// 不主动读就会静默累积；打印出来可定位非法调用（UPLOAD heap 非法 transition、
// 未绑定/越界描述符、root 参数未设置、PSO 与 root signature 不匹配等）。
void dumpInfoQueueMessages() {
    if (!gCtx.infoQueue) return;
    UINT64 count = gCtx.infoQueue->GetNumStoredMessages();
    if (count == 0) return;
    UINT64 start = count > 16 ? count - 16 : 0;
    for (UINT64 i = start; i < count; ++i) {
        SIZE_T len = 0;
        if (FAILED(gCtx.infoQueue->GetMessage((UINT)i, nullptr, &len))) continue;
        std::vector<char> buf(len > 0 ? len : 1);
        D3D12_MESSAGE* msg = reinterpret_cast<D3D12_MESSAGE*>(buf.data());
        if (SUCCEEDED(gCtx.infoQueue->GetMessage((UINT)i, msg, &len))) {
            const char* sev = "?";
            switch (msg->Severity) {
                case D3D12_MESSAGE_SEVERITY_CORRUPTION: sev = "CORRUPTION"; break;
                case D3D12_MESSAGE_SEVERITY_ERROR: sev = "ERROR"; break;
                case D3D12_MESSAGE_SEVERITY_WARNING: sev = "WARNING"; break;
                case D3D12_MESSAGE_SEVERITY_INFO: sev = "INFO"; break;
                default: break;
            }
            dbgLog("InfoQueue[%s] %s", sev, msg->pDescription ? msg->pDescription : "");
        }
    }
    gCtx.infoQueue->ClearStoredMessages();
}

}  // namespace

// 释放所有 pending 删除对象。调用前提：没有打开的命令列表（全部已提交并
// 同步等待完成），此时被删资源不再被任何命令列表引用，可安全释放。
// 定义在此处（匿名 namespace 外）以便 destroySurface 等跨编译单元调用。
void flushPendingDeletes(bool force) {
    // P44：重入/并发保护。flush 可能来自渲染线程（present 后）、主线程
    // （allocSrvSlot 堆满兜底）或 destroyCommandEncoder；若两处同时进入，
    // 会并发遍历/修改同一个 std::vector → 迭代器失效 + double free。
    // 拿到锁的线程先跑完，另一线程直接返回（对象留待下次 flush）。
    if (InterlockedExchange(&gPdInProgress, 1) != 0) {
        dbgLog("flushPendingDeletes: concurrent/re-entrant call skipped (pending=%lld)",
            (long long)pendingDeletesCount());
        return;
    }
    // P46 fix：只摘出 GPU 确已完成（queueFence 已推进到 requiredFence）的条目。
    // force=true 用于进程退出：此时必须释放全部，否则遗留 live object；
    // 调用方须自行保证 GPU 已空闲（见 destroyDevice 的 fence drain）。
    UINT64 gpuDone = UINT64_MAX;
    if (!force && gCtx.queueFence) {
        gpuDone = gCtx.queueFence->GetCompletedValue();
    }
    // P45 fix：在锁内把可释放条目摘出到本地，随后在锁外逐个 delete。
    // 这样既杜绝与主线程 destroyObject() 的 push_back 竞争（扩容导致迭代器
    // 失效 → double free），又不会在耗时的 delete 期间长时间持锁。
    //
    // P47 fix（#921 根因）：先把"阻塞于打开列表"（kFenceBlockedByOpenList）的
    // 条目回填为真实门槛。前提是此刻没有打开的命令列表（各调用点均以
    // gOpenListCount==0 为前提）——说明 destroy 时那些打开的列表现已全部提交，
    // 其 queue fence 值必然 ≤ 当前 gCtx.queueFenceValue（含 present flip 的推进），
    // 故以当前值作为这些对象的上界门槛，再按 gpuDone 判定是否可释放。
    const bool canResolveBlocked = (gOpenListCount == 0);
    const UINT64 resolveFence = gCtx.queueFenceValue;
    std::vector<PendingDelete> local;
    {
        std::lock_guard<std::mutex> lk(gPendingMutex);
        std::vector<PendingDelete> keep;
        keep.reserve(gPendingDeletes.size());
        for (PendingDelete& pd : gPendingDeletes) {
            if (force) {
                local.push_back(pd);
                continue;
            }
            if (pd.requiredFence == kFenceBlockedByOpenList) {
                if (!canResolveBlocked) { keep.push_back(pd); continue; }
                pd.requiredFence = resolveFence;  // 回填后随下一帧 gpuDone 推进释放
            }
            if (pd.requiredFence <= gpuDone) {
                local.push_back(pd);
            } else {
                keep.push_back(pd);
            }
        }
        gPendingDeletes.swap(keep);
    }
    gPdDeletingTotal = (long)local.size();
    if (gPdDeletingTotal > 0) {
        // 逐帧诊断（每帧 1 次 stderr+文件 flush）→ DEBUG，需 DX12_LOG_VERBOSE=1 才输出。
        dbgLogDebug("flushPendingDeletes: begin count=%ld deferred=%lld gpuDone=%llu",
            gPdDeletingTotal, (long long)pendingDeletesCount(),
            (unsigned long long)gpuDone);
    }
    long idx = 0;
    for (const PendingDelete& pd : local) {
        Dx12Object* o = pd.obj;
        gPdDeletingObj = o;
        gPdDeletingIndex = idx++;
        // 先归还描述符堆槽位（delete 后句柄失效，须在此前完成）
        if (o->descSlot >= 0) {
            std::lock_guard<std::mutex> lk(gFreeSlotMutex);
            if (o->kind == Dx12Object::Kind::TextureView) {
                gFreeSrvSlots.push_back((UINT)o->descSlot);
            } else if (o->kind == Dx12Object::Kind::Sampler) {
                gFreeSamplerSlots.push_back((UINT)o->descSlot);
            }
        }
        // P60：Buffer 转入复用池（而非 delete），供 createBuffer 复用底层
        // ID3D12Resource，消除每帧 CreateCommittedResource 风暴。force=true
        // （设备销毁）时仍直接释放，避免残留资源。
        if (!force && o->kind == Dx12Object::Kind::Buffer) {
            recyclePooledBuffer(o);
            continue;
        }
        delete o;
    }
    gPdDeletingObj = nullptr;
    gPdDeletingIndex = -1;
    gPdDeletingTotal = 0;
    InterlockedExchange(&gPdInProgress, 0);
    // 逐帧诊断 → DEBUG，需 DX12_LOG_VERBOSE=1 才输出。
    dbgLogDebug("flushPendingDeletes: done");
}

// 毫秒时间戳（QPC），供诊断插桩打印精确阻塞点（渲染线程卡死排查用）。
double nowMs() {
    LARGE_INTEGER f, c;
    QueryPerformanceFrequency(&f);
    QueryPerformanceCounter(&c);
    return (double)c.QuadPart * 1000.0 / (double)f.QuadPart;
}

// P15: 日志级别 - 默认只输出 WARNING 及以上；设置环境变量 DX12_LOG_VERBOSE=1 开启 INFO/DEBUG
static int gLogLevel = 1; // WARN=1; ERR=0, WARN=1, INFO=2, DEBUG=3

// 诊断插桩：打印到 stderr（PCL 启动器会写入游戏日志；不影响 debug.log）。
// P12：同时镜像写入独立日志文件——PCL 启动器死锁/游戏异常退出时
// stderr 重定向的游戏日志丢失，此独立文件随写随刷，进程挂起也能看到卡死点
// 的最后一条原生调用（fence 等待 / destroy 路径）。
// P30：镜像写入仅当环境变量 DX12_NATIVE_LOG_FILE 非空时启用；复用 static
// FILE* 句柄（首次 fopen 后保持打开，进程退出时无需刻意关闭），删除逐行
// fopen/fclose，避免渲染热路径每次日志的系统调用开销。
static void mirrorLogToFile(const char* line) {
    static FILE* s_mirrorFile = nullptr;
    const char* path = std::getenv("DX12_NATIVE_LOG_FILE");
    if (!path || !*path) return;  // 未显式启用则不写镜像文件
    if (!s_mirrorFile) {
        s_mirrorFile = std::fopen(path, "a");
        if (!s_mirrorFile) return;
    }
    std::fprintf(s_mirrorFile, "%s\n", line);
    std::fflush(s_mirrorFile);
}

void dbgLog(const char* fmt, ...) {
    if (gLogLevel < 1) return; // WARN=1, ERR=0
    char line[2048];
    va_list ap;
    va_start(ap, fmt);
    std::vsnprintf(line, sizeof(line), fmt, ap);
    va_end(ap);
    double t = nowMs();
    char full[2304];
    std::snprintf(full, sizeof(full), "[dx12][t=%8.1fms] %s", t, line);
    std::fprintf(stderr, "%s\n", full);
    fflush(stderr);
    mirrorLogToFile(full);
}
void dbgLogInfo(const char* fmt, ...) {
    if (gLogLevel < 2) return; // INFO=2
    char line[2048];
    va_list ap;
    va_start(ap, fmt);
    std::vsnprintf(line, sizeof(line), fmt, ap);
    va_end(ap);
    double t = nowMs();
    char full[2304];
    std::snprintf(full, sizeof(full), "[dx12][t=%8.1fms] %s", t, line);
    std::fprintf(stderr, "%s\n", full);
    fflush(stderr);
    mirrorLogToFile(full);
}
void dbgLogDebug(const char* fmt, ...) {
    if (gLogLevel < 3) return; // DEBUG=3
    char line[2048];
    va_list ap;
    va_start(ap, fmt);
    std::vsnprintf(line, sizeof(line), fmt, ap);
    va_end(ap);
    double t = nowMs();
    char full[2304];
    std::snprintf(full, sizeof(full), "[dx12][t=%8.1fms] %s", t, line);
    std::fprintf(stderr, "%s\n", full);
    fflush(stderr);
    mirrorLogToFile(full);
}
void setLogLevel(int level) {
    gLogLevel = (level < 0) ? 0 : (level > 3) ? 3 : level;
}

// P44 诊断：D3D12 调试层同步消息回调。
// 调试层判定 CORRUPTION（severity=0）时默认 break——无调试器时表现为
// RaiseException(0x87D) → 未处理异常 → 进程终止。此时 InfoQueue 轮询根本
// 来不及，只有同步回调能在抛异常前抓到这条消息。仅打印 WARNING 及以上
// （0=CORRUPTION 1=ERROR 2=WARNING），避免 INFO 级信息洪流拖慢帧率。
DWORD gInfoQueueCookie = 0;
void CALLBACK dx12DebugMessageCallback(D3D12_MESSAGE_CATEGORY /*category*/,
    D3D12_MESSAGE_SEVERITY severity, D3D12_MESSAGE_ID id,
    LPCSTR description, void* /*context*/) {
    if ((int)severity > (int)D3D12_MESSAGE_SEVERITY_WARNING) return;
    static const char* kSev[] = { "CORRUPTION", "ERROR", "WARNING", "INFO", "MESSAGE" };
    int si = (int)severity;
    const char* sevName = (si >= 0 && si <= 4) ? kSev[si] : "?";
    std::fprintf(stderr, "[dx12][D3D12 %s #%d] %s\n", sevName, (int)id,
        description ? description : "(null)");
    std::fflush(stderr);
}

// ---------------------------------------------------------------------------
// 设备生命周期
// ---------------------------------------------------------------------------

// P33 诊断：全局未处理异常过滤器。上一次运行在第二次 dx12CreateSurface 内部静默崩溃
// （无错误输出、无 JVM 崩溃日志），无法定位。这里在进程因原生异常终止前打印异常码、
// 出错地址及其所属模块（DLL 名），便于判断崩溃发生在 nvapi/DXGI 还是本模块。
LONG WINAPI dx12CrashFilter(EXCEPTION_POINTERS* ep) {
    if (ep != nullptr && ep->ExceptionRecord != nullptr) {
        EXCEPTION_RECORD* rec = ep->ExceptionRecord;
        char modPath[MAX_PATH] = "<unknown>";
        HMODULE mod = nullptr;
        if (GetModuleHandleExA(GET_MODULE_HANDLE_EX_FLAG_FROM_ADDRESS |
                               GET_MODULE_HANDLE_EX_FLAG_UNCHANGED_REFCOUNT,
                               reinterpret_cast<LPCSTR>(rec->ExceptionAddress), &mod)) {
            GetModuleFileNameA(mod, modPath, MAX_PATH);
        }
        std::fprintf(stderr,
            "[dx12] FATAL native exception code=0x%08X addr=%p tid=%lu module=%s\n",
            (unsigned)rec->ExceptionCode, rec->ExceptionAddress,
            (unsigned long)GetCurrentThreadId(), modPath);
        // P44 诊断：延迟删除状态。若崩溃发生在 flushPendingDeletes 内，
        // 这里能直接看到正被 delete 的对象指针 / 下标 / 本批总数。
        std::fprintf(stderr,
            "[dx12] FATAL context: pendingDeletes=%lld openList=%d flushInProgress=%ld "
            "deletingObj=%p deletingIndex=%ld deletingTotal=%ld\n",
            (long long)gPendingDeletes.size(), gOpenListCount.load(), (long)gPdInProgress,
            (void*)gPdDeletingObj, (long)gPdDeletingIndex, (long)gPdDeletingTotal);
        // P44 诊断：正被 delete 的对象详情。若该对象确为 Texture/Buffer
        // （resource != null），说明崩溃在其 ID3D12Resource::Release()。
        Dx12Object* dObj = gPdDeletingObj;
        if (dObj) {
            std::fprintf(stderr,
                "[dx12] FATAL deletingObj: kind=%d descSlot=%d resource=%p "
                "sourceTexture=%p mappedPtr=%p size=%lld\n",
                (int)dObj->kind, dObj->descSlot, (void*)dObj->resource.Get(),
                (void*)dObj->sourceTexture, dObj->mappedPtr, (long long)dObj->size);
        }
        // P44 诊断：设备移除原因。若此前 GPU 已挂（TDR/页错误），后续任意
        // D3D12 调用都会被调试层报为 CORRUPTION → break。此值可区分两者。
        if (gCtx.device) {
            std::fprintf(stderr, "[dx12] FATAL deviceRemovedReason=0x%08X\n",
                (unsigned)gCtx.device->GetDeviceRemovedReason());
        }
        // P44 诊断：栈回溯（模块名 + RVA）。即使没有 PDB 也能定位到"哪个模块的
        // 哪段代码"；本 DLL 的 RVA 可用同版本 map/PDB 反查函数名。
        void* frames[48];
        USHORT nframes = RtlCaptureStackBackTrace(0, 48, frames, nullptr);
        std::fprintf(stderr, "[dx12] FATAL backtrace: %u frames\n", (unsigned)nframes);
        for (USHORT i = 0; i < nframes; ++i) {
            HMODULE fm = nullptr;
            char fpath[MAX_PATH] = "<unknown>";
            unsigned long long rva = 0;
            if (GetModuleHandleExA(GET_MODULE_HANDLE_EX_FLAG_FROM_ADDRESS |
                                   GET_MODULE_HANDLE_EX_FLAG_UNCHANGED_REFCOUNT,
                                   reinterpret_cast<LPCSTR>(frames[i]), &fm)) {
                GetModuleFileNameA(fm, fpath, MAX_PATH);
                rva = (unsigned long long)((uintptr_t)frames[i] - (uintptr_t)fm);
            }
            const char* fb = fpath;
            for (const char* p = fpath; *p; ++p) {
                if (*p == '\\' || *p == '/') fb = p + 1;
            }
            std::fprintf(stderr, "  [%02u] %s+0x%llx\n",
                (unsigned)i, fb, rva);
        }
        std::fflush(stderr);
    }
    return EXCEPTION_EXECUTE_HANDLER;  // 按原行为终止进程
}

// 仅安装一次（进程级）。
void installCrashHandlerOnce() {
    static bool installed = false;
    if (installed) return;
    installed = true;
    SetUnhandledExceptionFilter(&dx12CrashFilter);
}

bool ensureDevice(std::string& errorOut) {
    installCrashHandlerOnce();
    // P6 修复：guard 必须同时校验描述符堆齐备。若上次调用在堆创建中途失败
    // （如 Sampler 堆 4096 超过 D3D12 上限 2048），gCtx.device 已置位但堆为
    // null，此 guard 若只看 device 会短路返回 true，后续 createSampler/
    // createTextureView 解引用 null 堆 → 原生 AV。堆全建成功才视为初始化完成。
    if (gCtx.device && gCtx.srvHeap && gCtx.srvCpuHeap && gCtx.rtvHeap &&
        gCtx.frameRtvHeap && gCtx.dsvHeap && gCtx.samplerHeap && gCtx.samplerCpuHeap &&
        gCtx.drawHeap && gCtx.drawSamplerHeap && gCtx.clearUavCpuHeap) return true;

    // 诊断：D3D12 调试层默认**关闭**。调试层会对每次 API 调用做完整状态校验，
    // 实测使绘制热路径每 draw 多出约 3µs（~800ns/命令），是帧率的主要瓶颈之一。
    // 需要排查设备移除 / 描述符越界 / 状态错误时，设 DX12_DEBUG_LAYER=1 重新启用。
    bool debugEnabled = false;
    const char* dbgLayerEnv = std::getenv("DX12_DEBUG_LAYER");
    if (dbgLayerEnv && dbgLayerEnv[0] == '1') {
        ComPtr<ID3D12Debug> debug;
        if (SUCCEEDED(D3D12GetDebugInterface(IID_PPV_ARGS(&debug)))) {
            debug->EnableDebugLayer();
            debugEnabled = true;
        }
    }

    const D3D_FEATURE_LEVEL levels[] = {
        // P66：优先请求 FL 12_2（DX12 Ultimate：DXR 1.0/1.1、Mesh Shader、VRS、
        // Sampler Feedback 全特性）。不支持时逐级回退，行为与之前一致。
        D3D_FEATURE_LEVEL_12_2,
        D3D_FEATURE_LEVEL_12_1, D3D_FEATURE_LEVEL_12_0,
        D3D_FEATURE_LEVEL_11_1, D3D_FEATURE_LEVEL_11_0,
    };
    ComPtr<ID3D12Device> device;
    for (auto level : levels) {
        if (SUCCEEDED(D3D12CreateDevice(nullptr, level, IID_PPV_ARGS(&device)))) {
            gCtx.featureLevel = level;
            break;
        }
    }
    if (!device && debugEnabled) {
        // 部分系统缺少 SDK 调试层：D3D12CreateDevice 会失败，回退到无调试层重试。
        debugEnabled = false;
        for (auto level : levels) {
            if (SUCCEEDED(D3D12CreateDevice(nullptr, level, IID_PPV_ARGS(&device)))) {
                gCtx.featureLevel = level;
                break;
            }
        }
    }
    if (!device) {
        errorOut = "D3D12CreateDevice failed at all feature levels";
        return false;
    }
    gCtx.device = device;
    gCtx.adapterName = queryAdapterName(device.Get());
    // NGX（DLSS）接入层：记录设备并在已配置 App ID 时尝试初始化。
    // 未配置时只写一条日志，不改变任何渲染路径。
    ngxInitForDevice(device.Get());
    // P66：探测 DX12 Ultimate（FL 12_2）能力。这一步只做查询，不改变任何渲染路径；
    // 目的是确认 DXR / Mesh Shader / VRS / Sampler Feedback 是否可用，为后续
    // 光线追踪实验提供入口（ID3D12Device5）。
    {
        D3D12_FEATURE_DATA_D3D12_OPTIONS5 opts5{};
        if (SUCCEEDED(device->CheckFeatureSupport(D3D12_FEATURE_D3D12_OPTIONS5,
                &opts5, sizeof(opts5)))) {
            gCtx.raytracingTier = (int)opts5.RaytracingTier;
        }
        D3D12_FEATURE_DATA_D3D12_OPTIONS7 opts7{};
        if (SUCCEEDED(device->CheckFeatureSupport(D3D12_FEATURE_D3D12_OPTIONS7,
                &opts7, sizeof(opts7)))) {
            gCtx.meshShaderTier = (int)opts7.MeshShaderTier;
            gCtx.samplerFeedbackTier = (int)opts7.SamplerFeedbackTier;
        }
        // VRS 的能力位在 OPTIONS6（OPTIONS9 是 mesh shader 统计/原子操作等）。
        D3D12_FEATURE_DATA_D3D12_OPTIONS6 opts6{};
        if (SUCCEEDED(device->CheckFeatureSupport(D3D12_FEATURE_D3D12_OPTIONS6,
                &opts6, sizeof(opts6)))) {
            gCtx.vrsTier = (int)opts6.VariableShadingRateTier;
        }
        if (gCtx.raytracingTier >= (int)D3D12_RAYTRACING_TIER_1_0) {
            device.As(&gCtx.device5);
        }
        int fl = (int)gCtx.featureLevel;
        // MeshShaderTier: 0=不支持 / 10=Tier 1；SamplerFeedbackTier: 0 / 90(0.9) / 100(1.0)。
        const char* meshText = gCtx.meshShaderTier > 0 ? "1" : "none";
        const char* sfText = gCtx.samplerFeedbackTier >= 100 ? "1.0"
                           : (gCtx.samplerFeedbackTier >= 90 ? "0.9" : "none");
        dbgLog("device: FL %d_%d, DXR tier %d.%d (device5=%d), mesh shader tier %s, "
               "VRS tier %d, sampler feedback tier %s",
            (fl >> 12) & 0xF, (fl >> 8) & 0xF,
            gCtx.raytracingTier / 10, gCtx.raytracingTier % 10,
            gCtx.device5 ? 1 : 0, meshText, gCtx.vrsTier, sfText);
        if (gCtx.raytracingTier == 0) {
            dbgLog("device: DXR not supported by this adapter/runtime");
        } else if (!gCtx.device5) {
            dbgLog("device: DXR tier %d reported but ID3D12Device5 unavailable",
                gCtx.raytracingTier);
        }
    }
    // 存储与 device 绑定的 DXGI adapter（供 swapchain 创建使用，避免 factory/adapter 不匹配）。
    {
        LUID luid = device->GetAdapterLuid();
        ComPtr<IDXGIFactory4> tmpFactory;
        if (SUCCEEDED(CreateDXGIFactory1(IID_PPV_ARGS(&tmpFactory)))) {
            tmpFactory->EnumAdapterByLuid(luid, IID_PPV_ARGS(&gCtx.adapter));
        }
    }
    // 取 InfoQueue（调试层启用后可用）用于设备移除时回读验证消息。
    if (debugEnabled) {
        if (FAILED(device->QueryInterface(IID_PPV_ARGS(&gCtx.infoQueue)))) {
            gCtx.infoQueue = nullptr;
        }
        // P44 诊断：注册同步消息回调。调试层对 CORRUPTION 级消息默认 break
        // （RaiseException → 崩溃），轮询 InfoQueue 拿不到那条消息；同步回调
        // 能在抛异常前把确切的错误描述写入日志。
        if (gCtx.infoQueue) {
            ComPtr<ID3D12InfoQueue1> iq1;
            if (SUCCEEDED(gCtx.infoQueue.As(&iq1)) && iq1) {
                if (FAILED(iq1->RegisterMessageCallback(&dx12DebugMessageCallback,
                        D3D12_MESSAGE_CALLBACK_FLAG_NONE, nullptr, &gInfoQueueCookie))) {
                    dbgLog("infoQueue: RegisterMessageCallback failed");
                } else {
                    dbgLogInfo("infoQueue: message callback registered cookie=%lu",
                        (unsigned long)gInfoQueueCookie);
                }
            }
        }
    }

    // 命令队列（P3 提交用）
    D3D12_COMMAND_QUEUE_DESC qd{};
    qd.Type = D3D12_COMMAND_LIST_TYPE_DIRECT;
    if (FAILED(device->CreateCommandQueue(&qd, IID_PPV_ARGS(&gCtx.queue)))) {
        errorOut = "CreateCommandQueue failed";
        return false;
    }
    // 时间戳频率（DeviceInfo.timestampPeriod = 1/freq 用）；失败则保持 0。
    gCtx.queue->GetTimestampFrequency(&gCtx.timestampFrequency);

    // P6：全局队列 fence（createFence token 用，见 waitForQueueFenceValue）。
    if (FAILED(device->CreateFence(0, D3D12_FENCE_FLAG_NONE, IID_PPV_ARGS(&gCtx.queueFence)))) {
        errorOut = "CreateFence(queue) failed";
        return false;
    }
    if (FAILED(device->CreateFence(0, D3D12_FENCE_FLAG_NONE, IID_PPV_ARGS(&gCtx.submitFence)))) {
        errorOut = "CreateFence(submit) failed";
        return false;
    }

    // 描述符堆
    if (!createHeap(device.Get(), D3D12_DESCRIPTOR_HEAP_TYPE_CBV_SRV_UAV,
            kSrvHeapSize, D3D12_DESCRIPTOR_HEAP_FLAG_SHADER_VISIBLE, gCtx.srvHeap) ||
        // P6：SRV 的 CPU-only 镜像堆（CopyDescriptorsSimple 复制源必须非
        // SHADER_VISIBLE；texture view 的 cpuHandle 指向这里）
        !createHeap(device.Get(), D3D12_DESCRIPTOR_HEAP_TYPE_CBV_SRV_UAV,
            kSrvHeapSize, D3D12_DESCRIPTOR_HEAP_FLAG_NONE, gCtx.srvCpuHeap) ||
        !createHeap(device.Get(), D3D12_DESCRIPTOR_HEAP_TYPE_RTV,
            kRtvHeapSize, D3D12_DESCRIPTOR_HEAP_FLAG_NONE, gCtx.rtvHeap) ||
        // P24：帧级瞬态 RTV 专用堆（与 backbuffer 持久 RTV 分离，见 beginRenderPass）
        !createHeap(device.Get(), D3D12_DESCRIPTOR_HEAP_TYPE_RTV,
            kFrameRtvHeapSize, D3D12_DESCRIPTOR_HEAP_FLAG_NONE, gCtx.frameRtvHeap) ||
        !createHeap(device.Get(), D3D12_DESCRIPTOR_HEAP_TYPE_DSV,
            kDsvHeapSize, D3D12_DESCRIPTOR_HEAP_FLAG_NONE, gCtx.dsvHeap) ||
        !createHeap(device.Get(), D3D12_DESCRIPTOR_HEAP_TYPE_SAMPLER,
            kSamplerHeapSize, D3D12_DESCRIPTOR_HEAP_FLAG_SHADER_VISIBLE, gCtx.samplerHeap) ||
        !createHeap(device.Get(), D3D12_DESCRIPTOR_HEAP_TYPE_SAMPLER,
            kSamplerHeapSize, D3D12_DESCRIPTOR_HEAP_FLAG_NONE, gCtx.samplerCpuHeap) ||
        // P6：瞬时 draw 描述符堆（ring x4，支持三帧飞行）
        !createHeap(device.Get(), D3D12_DESCRIPTOR_HEAP_TYPE_CBV_SRV_UAV,
            kDrawHeapSize, D3D12_DESCRIPTOR_HEAP_FLAG_SHADER_VISIBLE, gCtx.drawHeap) ||
        !createHeap(device.Get(), D3D12_DESCRIPTOR_HEAP_TYPE_SAMPLER,
            kDrawSamplerHeapSize, D3D12_DESCRIPTOR_HEAP_FLAG_SHADER_VISIBLE, gCtx.drawSamplerHeap) ||
        // CPU-only single descriptor for ClearUnorderedAccessView* ViewCPUHandle.
        !createHeap(device.Get(), D3D12_DESCRIPTOR_HEAP_TYPE_CBV_SRV_UAV,
            1, D3D12_DESCRIPTOR_HEAP_FLAG_NONE, gCtx.clearUavCpuHeap)) {
        errorOut = "CreateDescriptorHeap failed";
        return false;
    }
    gCtx.srvInc = device->GetDescriptorHandleIncrementSize(D3D12_DESCRIPTOR_HEAP_TYPE_CBV_SRV_UAV);
    gCtx.rtvInc = device->GetDescriptorHandleIncrementSize(D3D12_DESCRIPTOR_HEAP_TYPE_RTV);
    gCtx.dsvInc = device->GetDescriptorHandleIncrementSize(D3D12_DESCRIPTOR_HEAP_TYPE_DSV);
    gCtx.samplerInc = device->GetDescriptorHandleIncrementSize(D3D12_DESCRIPTOR_HEAP_TYPE_SAMPLER);
    gCtx.drawInc = gCtx.srvInc;  // 同属 CBV_SRV_UAV 类型，增量相同

    // P6：ExecuteIndirect 用 command signature
    {
        D3D12_INDIRECT_ARGUMENT_DESC arg{};
        arg.Type = D3D12_INDIRECT_ARGUMENT_TYPE_DRAW_INDEXED;
        D3D12_COMMAND_SIGNATURE_DESC cs{};
        cs.NumArgumentDescs = 1;
        cs.pArgumentDescs = &arg;
        cs.ByteStride = 20;  // indexCount, instanceCount, startIndexLocation, baseVertexLocation, startInstanceLocation
        if (FAILED(device->CreateCommandSignature(&cs, nullptr, IID_PPV_ARGS(&gCtx.cmdSigIndexed)))) {
            errorOut = "CreateCommandSignature(indexed) failed";
            return false;
        }
        arg.Type = D3D12_INDIRECT_ARGUMENT_TYPE_DRAW;
        cs.ByteStride = 16;  // vertexCount, instanceCount, startVertexLocation, startInstanceLocation
        if (FAILED(device->CreateCommandSignature(&cs, nullptr, IID_PPV_ARGS(&gCtx.cmdSigNonIndexed)))) {
            errorOut = "CreateCommandSignature(non-indexed) failed";
            return false;
        }
        // Iris/DX12: DispatchIndirect command signature.
        arg = {};
        arg.Type = D3D12_INDIRECT_ARGUMENT_TYPE_DISPATCH;
        cs = {};
        cs.NumArgumentDescs = 1;
        cs.pArgumentDescs = &arg;
        cs.ByteStride = 12;
        if (FAILED(device->CreateCommandSignature(&cs, nullptr, IID_PPV_ARGS(&gCtx.cmdSigDispatch)))) {
            errorOut = "CreateCommandSignature(dispatch) failed";
            return false;
        }
    }
    return true;
}

// 帧生成资源清理（实现在本文件后部的帧生成模块中）。
void destroyFrameGenResources();
static void resetMipGenResources();

void destroyDevice() {
    dbgLog("destroyDevice: enter");
    if (gCtx.queueFenceEvent) {
        CloseHandle(gCtx.queueFenceEvent);
        gCtx.queueFenceEvent = nullptr;
    }
    // P46：延迟删除队列里的对象现在带 fence 门槛，正常路径会在后续帧被 GPU
    // 追平后释放。进程退出时不会再有后续帧，这里先尽力等 queue fence 追平
    // （最多 1s），再强制释放全部，避免遗留 live object。
    if (gCtx.queue && gCtx.queueFence) {
        UINT64 target = gCtx.queueFenceValue;
        if (gCtx.queueFence->GetCompletedValue() < target) {
            HANDLE evt = CreateEventW(nullptr, FALSE, FALSE, nullptr);
            if (evt) {
                if (SUCCEEDED(gCtx.queueFence->SetEventOnCompletion(target, evt))) {
                    WaitForSingleObject(evt, 1000);
                }
                CloseHandle(evt);
            }
        }
    }
    // 帧生成：历史纹理 / SRV 堆 / 独立 CommandContext 必须在设备销毁前释放，
    // 否则 D3D12 调试层会报 live object。
    destroyFrameGenResources();
    resetMipGenResources();
    // NGX：必须在 ID3D12Device 释放前关闭，否则 NGX 内部仍持有设备引用。
    ngxShutdown();
    // 进程退出前释放所有延迟删除对象（若此后不再有 submit，pending 不会
    // 被 flush，需在此兜底）。
    flushPendingDeletes(/*force=*/true);
    resetDxrDemo();
    rtResetAll();
    gCtx = DeviceContext{};
    dbgLog("destroyDevice: done");
}

DeviceContext& deviceContextForJni() {
    return gCtx;
}

std::string deviceCapabilities() {
    int fl = (int)gCtx.featureLevel;
    // MeshShaderTier: 0 / 10(Tier 1)；SamplerFeedbackTier: 0 / 90(0.9) / 100(1.0)。
    const char* meshText = gCtx.meshShaderTier > 0 ? "1" : "none";
    const char* sfText = gCtx.samplerFeedbackTier >= 100 ? "1.0"
                       : (gCtx.samplerFeedbackTier >= 90 ? "0.9" : "none");
    char buf[192];
    snprintf(buf, sizeof(buf),
        "featureLevel=%d_%d;raytracing=%d.%d;device5=%d;meshShader=%s;vrs=%d;samplerFeedback=%s",
        (fl >> 12) & 0xF, (fl >> 8) & 0xF,
        gCtx.raytracingTier / 10, gCtx.raytracingTier % 10,
        gCtx.device5 ? 1 : 0, meshText, gCtx.vrsTier, sfText);
    return buf;
}

uintptr_t getDeviceHandle() {
    return reinterpret_cast<uintptr_t>(gCtx.device.Get());
}

uintptr_t getQueueHandle() {
    return reinterpret_cast<uintptr_t>(gCtx.queue.Get());
}

uintptr_t createHiddenWindow(int width, int height) {
    WNDCLASSW wc{};
    wc.lpfnWndProc   = DefWindowProcW;
    wc.hInstance      = GetModuleHandleW(nullptr);
    wc.lpszClassName  = L"Dx12HiddenTest";
    wc.hCursor = LoadCursorW(nullptr, (LPCWSTR)32512);  // IDC_ARROW
    if (!RegisterClassW(&wc)) return 0;
    HWND hwnd = CreateWindowExW(
        WS_EX_APPWINDOW,
        L"Dx12HiddenTest",
        L"DX12 Render Test",
        WS_POPUP,
        0, 0, width, height,
        nullptr, nullptr, GetModuleHandleW(nullptr), nullptr);
    if (!hwnd) { UnregisterClassW(L"Dx12HiddenTest", wc.hInstance); return 0; }
    ShowWindow(hwnd, SW_HIDE);
    UpdateWindow(hwnd);
    return reinterpret_cast<uintptr_t>(hwnd);
}

void destroyHiddenWindow(uintptr_t hwnd) {
    if (hwnd) {
        DestroyWindow(reinterpret_cast<HWND>(hwnd));
        UnregisterClassW(L"Dx12HiddenTest", GetModuleHandleW(nullptr));
    }
}

D3D12_CPU_DESCRIPTOR_HANDLE allocRtvHandle(std::string& err) {
    if (gNextRtv >= kRtvHeapSize) {
        err = "RTV descriptor heap exhausted";
        return D3D12_CPU_DESCRIPTOR_HANDLE{};
    }
    D3D12_CPU_DESCRIPTOR_HANDLE h = gCtx.rtvHeap->GetCPUDescriptorHandleForHeapStart();
    h.ptr += (SIZE_T)gNextRtv * gCtx.rtvInc;
    ++gNextRtv;
    return h;
}

// ---------------------------------------------------------------------------
// 格式映射：官方 GpuFormat ordinal -> DXGI_FORMAT
// 注意：DXGI 无 RGB/RGB16/RGB32 三通道格式，近似为 RGBA（同位数）。
// ---------------------------------------------------------------------------

DXGI_FORMAT toDxgiFormat(int gpuFormat) {
    switch (gpuFormat) {
        case 0:  return DXGI_FORMAT_R8_UNORM;              // R8_UNORM
        case 1:  return DXGI_FORMAT_R8_SNORM;              // R8_SNORM
        case 2:  return DXGI_FORMAT_R8G8_UNORM;            // RG8_UNORM
        case 3:  return DXGI_FORMAT_R8G8_SNORM;            // RG8_SNORM
        case 4:  return DXGI_FORMAT_R8G8B8A8_UNORM;        // RGB8_UNORM (近似)
        case 5:  return DXGI_FORMAT_R8G8B8A8_SNORM;        // RGB8_SNORM (近似)
        case 6:  return DXGI_FORMAT_R8G8B8A8_UNORM;        // RGBA8_UNORM
        case 7:  return DXGI_FORMAT_R8G8B8A8_SNORM;        // RGBA8_SNORM
        case 8:  return DXGI_FORMAT_R16_UNORM;             // R16_UNORM
        case 9:  return DXGI_FORMAT_R16_SNORM;             // R16_SNORM
        case 10: return DXGI_FORMAT_R16G16_UNORM;          // RG16_UNORM
        case 11: return DXGI_FORMAT_R16G16_SNORM;          // RG16_SNORM
        case 12: return DXGI_FORMAT_R16G16B16A16_UNORM;    // RGB16_UNORM (近似)
        case 13: return DXGI_FORMAT_R16G16B16A16_SNORM;    // RGB16_SNORM (近似)
        case 14: return DXGI_FORMAT_R16G16B16A16_UNORM;    // RGBA16_UNORM
        case 15: return DXGI_FORMAT_R16G16B16A16_SNORM;    // RGBA16_SNORM
        case 16: return DXGI_FORMAT_R8_UINT;               // R8_UINT
        case 17: return DXGI_FORMAT_R8_SINT;               // R8_SINT
        case 18: return DXGI_FORMAT_R8G8_UINT;             // RG8_UINT
        case 19: return DXGI_FORMAT_R8G8_SINT;             // RG8_SINT
        case 20: return DXGI_FORMAT_R8G8B8A8_UINT;         // RGB8_UINT (近似)
        case 21: return DXGI_FORMAT_R8G8B8A8_SINT;         // RGB8_SINT (近似)
        case 22: return DXGI_FORMAT_R8G8B8A8_UINT;         // RGBA8_UINT
        case 23: return DXGI_FORMAT_R8G8B8A8_SINT;         // RGBA8_SINT
        case 24: return DXGI_FORMAT_R16_UINT;              // R16_UINT
        case 25: return DXGI_FORMAT_R16_SINT;              // R16_SINT
        case 26: return DXGI_FORMAT_R16G16_UINT;           // RG16_UINT
        case 27: return DXGI_FORMAT_R16G16_SINT;           // RG16_SINT
        case 28: return DXGI_FORMAT_R16G16B16A16_UINT;     // RGB16_UINT (近似)
        case 29: return DXGI_FORMAT_R16G16B16A16_SINT;     // RGB16_SINT (近似)
        case 30: return DXGI_FORMAT_R16G16B16A16_UINT;     // RGBA16_UINT
        case 31: return DXGI_FORMAT_R16G16B16A16_SINT;     // RGBA16_SINT
        case 32: return DXGI_FORMAT_R32_UINT;              // R32_UINT
        case 33: return DXGI_FORMAT_R32_SINT;              // R32_SINT
        case 34: return DXGI_FORMAT_R32G32_UINT;           // RG32_UINT
        case 35: return DXGI_FORMAT_R32G32_SINT;           // RG32_SINT
        case 36: return DXGI_FORMAT_R32G32B32A32_UINT;     // RGB32_UINT (近似)
        case 37: return DXGI_FORMAT_R32G32B32A32_SINT;     // RGB32_SINT (近似)
        case 38: return DXGI_FORMAT_R32G32B32A32_UINT;     // RGBA32_UINT
        case 39: return DXGI_FORMAT_R32G32B32A32_SINT;     // RGBA32_SINT
        case 40: return DXGI_FORMAT_R16_FLOAT;             // R16_FLOAT
        case 41: return DXGI_FORMAT_R16G16_FLOAT;          // RG16_FLOAT
        case 42: return DXGI_FORMAT_R16G16B16A16_FLOAT;    // RGB16_FLOAT (近似)
        case 43: return DXGI_FORMAT_R16G16B16A16_FLOAT;    // RGBA16_FLOAT
        case 44: return DXGI_FORMAT_R32_FLOAT;             // R32_FLOAT
        case 45: return DXGI_FORMAT_R32G32_FLOAT;          // RG32_FLOAT
        case 46: return DXGI_FORMAT_R32G32B32_FLOAT;    // RGB32_FLOAT (12B)
        case 47: return DXGI_FORMAT_R32G32B32A32_FLOAT; // RGBA32_FLOAT (16B)
        case 48: return DXGI_FORMAT_R10G10B10A2_UNORM;     // RGB10A2_UNORM
        case 49: return DXGI_FORMAT_R10G10B10A2_UINT;      // RGB10A2_UINT
        case 50: return DXGI_FORMAT_R11G11B10_FLOAT;       // RG11B10_FLOAT
        case 51: return DXGI_FORMAT_D32_FLOAT;             // D32_FLOAT
        case 52: return DXGI_FORMAT_D32_FLOAT_S8X24_UINT;  // D32_FLOAT_S8_UINT
        case 53: return DXGI_FORMAT_D24_UNORM_S8_UINT;     // D24_UNORM_S8_UINT
        case 54: return DXGI_FORMAT_D16_UNORM;             // D16_UNORM
        case 55: return DXGI_FORMAT_UNKNOWN;
        // Iris enum-mixin formats appended by MixinGpuFormat.
        case 56: return DXGI_FORMAT_B5G6R5_UNORM;          // IRIS_RGB565_UNORM
        case 57: return DXGI_FORMAT_B5G5R5A1_UNORM;        // IRIS_RGB5A1_UNORM
        case 58: return DXGI_FORMAT_B4G4R4A4_UNORM;        // IRIS_RGBA4_UNORM
        case 59: return DXGI_FORMAT_R9G9B9E5_SHAREDEXP;    // IRIS_RGB9E5_FLOAT               // S8_UINT (无独立格式)
        default: return DXGI_FORMAT_UNKNOWN;
    }
}

// 顶点输入布局格式：RGB32_* 使用精确三分量格式。
// R32G32B32_FLOAT/UINT/SINT 在 D3D11/D3D12 中都是合法的顶点输入格式
// （仅不能用于纹理/RT 采样）。P25 fix：此前把 RGB32_FLOAT 加宽成 RGBA32_FLOAT，
// 导致 POSITION 元素吃掉 16 字节（offset0-15），与 offset=12 的 TEXCOORD 重叠，
// position.w 读到 TEXCOORD/未初始化内存 → NaN → 齐次裁剪丢弃全部三角形 → 黑屏。
// 用精确三分量后 D3D12 自动为 HLSL float4 语义补 w=1.0。
DXGI_FORMAT toDxgiVertexFormat(int gpuFormat) {
    switch (gpuFormat) {
        case 36: return DXGI_FORMAT_R32G32B32_UINT;     // RGB32_UINT (12B)
        case 37: return DXGI_FORMAT_R32G32B32_SINT;     // RGB32_SINT (12B)
        case 45: return DXGI_FORMAT_R32G32_FLOAT;     // RG32_FLOAT (8B)
        case 46: return DXGI_FORMAT_R32G32B32_FLOAT;  // RGB32_FLOAT (12B)
        default: return toDxgiFormat(gpuFormat);
    }
}

namespace {

// 是否有 depth 面（官方 GpuFormat.hasDepthAspect）
bool hasDepthAspect(int fmt) { return fmt == 51 || fmt == 52 || fmt == 53 || fmt == 54; }

D3D12_HEAP_TYPE pickBufferHeapType(int usage) {
    if (usage & 2) return D3D12_HEAP_TYPE_UPLOAD;     // MAP_WRITE → CPU 直接写入
    if (usage & 1) return D3D12_HEAP_TYPE_READBACK;   // MAP_READ（无 MAP_WRITE）→ CPU 直接读回
    return D3D12_HEAP_TYPE_DEFAULT;                   // uniform/vertex → GPU 专属，copy 上传
}

D3D12_RESOURCE_STATES initialStateFor(D3D12_HEAP_TYPE heap) {
    switch (heap) {
        case D3D12_HEAP_TYPE_UPLOAD:   return D3D12_RESOURCE_STATE_GENERIC_READ;
        case D3D12_HEAP_TYPE_READBACK: return D3D12_RESOURCE_STATE_COPY_DEST;
        default:                       return D3D12_RESOURCE_STATE_COMMON;
    }
}

D3D12_RESOURCE_FLAGS textureFlags(int usage, int format) {
    D3D12_RESOURCE_FLAGS flags = D3D12_RESOURCE_FLAG_NONE;
    if (usage & 8) {  // RENDER_ATTACHMENT
        flags |= hasDepthAspect(format) ? D3D12_RESOURCE_FLAG_ALLOW_DEPTH_STENCIL
                                        : D3D12_RESOURCE_FLAG_ALLOW_RENDER_TARGET;
    }
    // P68：光影包的自定义位 32 = UAV（光追 pass 的 RWTexture2D 输出目标）。
    // 原版 GpuTexture 没有 UAV 概念，这里复用其 usage 位域的空闲位。
    if (usage & (32 | 1048576)) {
        flags |= D3D12_RESOURCE_FLAG_ALLOW_UNORDERED_ACCESS;
    }
    return flags;
}

}  // namespace

// ---------------------------------------------------------------------------
// 资源创建
// ---------------------------------------------------------------------------

Dx12Object* createTexture(int usage, int format, int width, int height,
    int depthOrLayers, int mipLevels, std::string& err) {
    std::string e;
    if (!ensureDevice(e)) { err = e; return nullptr; }

    DXGI_FORMAT dxgi = toDxgiFormat(format);
    if (dxgi == DXGI_FORMAT_UNKNOWN) { err = "unsupported format ordinal " + std::to_string(format); return nullptr; }

    // usage 位 64 = 3D 体积纹理（光影包的 sampler3D 噪声卷）。原版 GpuTexture 的
    // 位域里没有这个语义，这里复用空闲位：Dimension 切 TEXTURE3D，depthOrLayers
    // 直接作为深度（不是数组层）。
    const bool isVolume = (usage & 64) != 0;
    D3D12_RESOURCE_DESC desc{};
    desc.Dimension = isVolume ? D3D12_RESOURCE_DIMENSION_TEXTURE3D
                              : D3D12_RESOURCE_DIMENSION_TEXTURE2D;
    desc.Width = std::max(1u, (UINT)width);
    desc.Height = std::max(1u, (UINT)height);
    desc.DepthOrArraySize = std::max(1u, (UINT)depthOrLayers);
    desc.MipLevels = std::max(1u, (UINT)mipLevels);
    desc.Format = dxgi;
    desc.SampleDesc.Count = 1;
    desc.Flags = textureFlags(usage, format);

    D3D12_HEAP_PROPERTIES heap{};
    heap.Type = D3D12_HEAP_TYPE_DEFAULT;

    auto obj = std::make_unique<Dx12Object>();
    obj->kind = Dx12Object::Kind::Texture;
    obj->usage = usage;
    obj->size = (long long)desc.Width * desc.Height * (isVolume ? desc.DepthOrArraySize : 1);
    obj->dxgiFormat = dxgi;
    HRESULT hr = gCtx.device->CreateCommittedResource(
        &heap, D3D12_HEAP_FLAG_NONE, &desc, D3D12_RESOURCE_STATE_COMMON,
        nullptr, IID_PPV_ARGS(&obj->resource));
    if (FAILED(hr)) {
        err = "CreateCommittedResource(texture): " + hrText(hr);
        if (hr == DXGI_ERROR_DEVICE_REMOVED || hr == DXGI_ERROR_DEVICE_RESET ||
            hr == DXGI_ERROR_DEVICE_HUNG) {
            err += " — " + deviceStatusText();
        }
        return nullptr;
    }
    // P6 诊断：只打印 RENDER_ATTACHMENT（usage & 8）纹理——GUI 中间渲染目标/
    // 主场景 RT 都带此标志，blit 源纹理也在其中（定位 54EE180 之类 handle）。
    if (usage & 8) {
        dbgLogInfo("createTexture: RTA handle=%p w=%d h=%d layers=%d mips=%d fmt=%d usage=0x%x",
            (void*)obj.get(), width, height, depthOrLayers, mipLevels, format, usage);
    }
    if (usage & 16) {  // CUBEMAP_COMPATIBLE
        dbgLogInfo("createTexture: CUBE handle=%p w=%d h=%d layers=%d mips=%d fmt=%d usage=0x%x",
            (void*)obj.get(), width, height, depthOrLayers, mipLevels, format, usage);
    }
    return obj.release();
}

Dx12Object* createBuffer(int usage, long long size, std::string& err) {
    std::string e;
    if (!ensureDevice(e)) { err = e; return nullptr; }
    if (size <= 0) { err = "buffer size must be positive"; return nullptr; }

    D3D12_HEAP_TYPE heapType = pickBufferHeapType(usage);
    // P69：UAV buffer（compute 写入的顶点/计数缓冲）。DEFAULT 堆才允许 UAV。
    D3D12_RESOURCE_FLAGS bufferFlags =
        (usage & kBufferUsageUav) ? D3D12_RESOURCE_FLAG_ALLOW_UNORDERED_ACCESS
                                  : D3D12_RESOURCE_FLAG_NONE;

    // P60：优先复用池中 (heapType, 容量) 完全匹配的空闲 buffer，跳过
    // CreateCommittedResource（D3D12 最小分配粒度 64KB + DEFAULT 堆零初始化）。
    // 池内对象均为 fence 已覆盖（GPU 不再引用）者，复用安全。
    const UINT64 alignedSize = ((UINT64)size + 255ULL) & ~255ULL;
    if (Dx12Object* reused = takePooledBuffer(heapType, alignedSize, bufferFlags)) {
        reused->usage = usage;
        reused->size = size;
        reused->mappedPtr = nullptr;
        DBG_LOG_DEBUG("createBuffer: reused pooled buffer size=%lld usage=0x%x",
            (long long)size, usage);
        return reused;
    }

    D3D12_HEAP_PROPERTIES heap{};
    heap.Type = heapType;

    D3D12_RESOURCE_DESC desc{};
    desc.Dimension = D3D12_RESOURCE_DIMENSION_BUFFER;
    // P6：统一 256 对齐分配（D3D12 资源分配粒度本就 64KB，无额外浪费），
    // 保证任意 uniform 切片的 CBV（SizeInBytes 向上取整 256）不越界。
    desc.Width = alignedSize;
    desc.Height = 1;
    desc.DepthOrArraySize = 1;
    desc.MipLevels = 1;
    desc.SampleDesc.Count = 1;
    desc.Layout = D3D12_TEXTURE_LAYOUT_ROW_MAJOR;
    desc.Flags = bufferFlags;

    auto obj = std::make_unique<Dx12Object>();
    obj->kind = Dx12Object::Kind::Buffer;
    obj->usage = usage;
    obj->size = size;
    obj->heapType = heapType;
    HRESULT hr = gCtx.device->CreateCommittedResource(
        &heap, D3D12_HEAP_FLAG_NONE, &desc, initialStateFor(heapType),
        nullptr, IID_PPV_ARGS(&obj->resource));
    if (FAILED(hr)) {
        char extra[192];
        snprintf(extra, sizeof(extra),
            " (size=%lld aligned=%llu usage=0x%x heap=%d pendingDeletes=%zu openLists=%d)",
            (long long)size, (unsigned long long)alignedSize, usage, (int)heapType,
            pendingDeletesCount(), gOpenListCount.load());
        err = "CreateCommittedResource(buffer): " + hrText(hr) + extra;
        if (hr == DXGI_ERROR_DEVICE_REMOVED || hr == DXGI_ERROR_DEVICE_RESET ||
            hr == DXGI_ERROR_DEVICE_HUNG) {
            err += " — " + deviceStatusText();
        }
        return nullptr;
    }
    return obj.release();
}

Dx12Object* createSampler(int addressU, int addressV, int minFilter,
    int magFilter, int maxAnisotropy, float maxLod, std::string& err) {
    std::string e;
    if (!ensureDevice(e)) { err = e; return nullptr; }

    D3D12_SAMPLER_DESC desc{};
    // address: 0=REPEAT(WRAP), 1=CLAMP_TO_EDGE(CLAMP)
    desc.AddressU = (addressU == 0) ? D3D12_TEXTURE_ADDRESS_MODE_WRAP : D3D12_TEXTURE_ADDRESS_MODE_CLAMP;
    desc.AddressV = (addressV == 0) ? D3D12_TEXTURE_ADDRESS_MODE_WRAP : D3D12_TEXTURE_ADDRESS_MODE_CLAMP;
    desc.AddressW = D3D12_TEXTURE_ADDRESS_MODE_CLAMP;
    desc.ComparisonFunc = D3D12_COMPARISON_FUNC_NEVER;
    desc.MinLOD = 0.0f;
    desc.MaxLOD = maxLod > 0.0f ? maxLod : 16.0f;
    if (maxAnisotropy > 1) {
        desc.Filter = D3D12_FILTER_ANISOTROPIC;
        desc.MaxAnisotropy = (UINT)maxAnisotropy;
    } else {
        bool linear = (minFilter == 1) || (magFilter == 1);
        desc.Filter = linear ? D3D12_FILTER_MIN_MAG_MIP_LINEAR : D3D12_FILTER_MIN_MAG_MIP_POINT;
    }

    int slot = allocSamplerSlot(err);
    if (slot < 0) { return nullptr; }
    D3D12_CPU_DESCRIPTOR_HANDLE cpu = gCtx.samplerCpuHeap->GetCPUDescriptorHandleForHeapStart();
    cpu.ptr += (SIZE_T)slot * gCtx.samplerInc;
    D3D12_CPU_DESCRIPTOR_HANDLE gpuCpu = gCtx.samplerHeap->GetCPUDescriptorHandleForHeapStart();
    gpuCpu.ptr += (SIZE_T)slot * gCtx.samplerInc;
    D3D12_GPU_DESCRIPTOR_HANDLE gpu = gCtx.samplerHeap->GetGPUDescriptorHandleForHeapStart();
    gpu.ptr += (SIZE_T)slot * gCtx.samplerInc;

    gCtx.device->CreateSampler(&desc, cpu);
    gCtx.device->CreateSampler(&desc, gpuCpu);

    auto obj = std::make_unique<Dx12Object>();
    obj->kind = Dx12Object::Kind::Sampler;
    obj->cpuHandle = cpu;
    obj->gpuHandle = gpu;
    obj->descSlot = slot;  // 销毁时归还 sampler 槽位
    return obj.release();
}

// Iris/DX12 sampler: full filter/mip/comparison control.
Dx12Object* createSamplerEx(int addressMode, int minLinear, int magLinear,
    int mipLinear, int mipmapped, int comparison, float maxLod, std::string& err) {
    std::string e;
    if (!ensureDevice(e)) { err = e; return nullptr; }

    D3D12_SAMPLER_DESC desc{};
    D3D12_TEXTURE_ADDRESS_MODE addr = (addressMode == 1)
        ? D3D12_TEXTURE_ADDRESS_MODE_CLAMP : D3D12_TEXTURE_ADDRESS_MODE_WRAP;
    desc.AddressU = addr;
    desc.AddressV = addr;
    desc.AddressW = addr;
    D3D12_FILTER filter = (D3D12_FILTER)(
        (minLinear ? 0x10 : 0) | (magLinear ? 0x4 : 0) |
        (mipmapped && mipLinear ? 0x1 : 0) | (comparison ? 0x80 : 0));
    desc.Filter = filter;
    desc.MaxAnisotropy = 1;
    desc.ComparisonFunc = comparison ? D3D12_COMPARISON_FUNC_LESS_EQUAL
                                     : D3D12_COMPARISON_FUNC_NEVER;
    desc.BorderColor[0] = 0.0f; desc.BorderColor[1] = 0.0f;
    desc.BorderColor[2] = 0.0f; desc.BorderColor[3] = 1.0f;
    desc.MinLOD = 0.0f;
    desc.MaxLOD = !mipmapped ? 0.0f
        : (maxLod > 0.0f ? maxLod : D3D12_FLOAT32_MAX);

    int slot = allocSamplerSlot(err);
    if (slot < 0) return nullptr;
    D3D12_CPU_DESCRIPTOR_HANDLE cpu = gCtx.samplerCpuHeap->GetCPUDescriptorHandleForHeapStart();
    cpu.ptr += (SIZE_T)slot * gCtx.samplerInc;
    D3D12_CPU_DESCRIPTOR_HANDLE gpuCpu = gCtx.samplerHeap->GetCPUDescriptorHandleForHeapStart();
    gpuCpu.ptr += (SIZE_T)slot * gCtx.samplerInc;
    D3D12_GPU_DESCRIPTOR_HANDLE gpu = gCtx.samplerHeap->GetGPUDescriptorHandleForHeapStart();
    gpu.ptr += (SIZE_T)slot * gCtx.samplerInc;
    gCtx.device->CreateSampler(&desc, cpu);
    gCtx.device->CreateSampler(&desc, gpuCpu);

    auto obj = std::make_unique<Dx12Object>();
    obj->kind = Dx12Object::Kind::Sampler;
    obj->cpuHandle = cpu;
    obj->gpuHandle = gpu;
    obj->descSlot = slot;
    return obj.release();
}

Dx12Object* createTextureView(Dx12Object* texture, int baseMipLevel,
    int mipLevels, std::string& err) {
    std::string e;
    if (!ensureDevice(e)) { err = e; return nullptr; }
    if (!texture || texture->kind != Dx12Object::Kind::Texture) {
        err = "createTextureView: invalid texture handle"; return nullptr;
    }
    // P29：放宽 TEXTURE_BINDING 硬校验。深度/自绘纹理可能只有 RENDER_ATTACHMENT
    // 而无 TEXTURE_BINDING（如 GuiItemAtlas 的 depth 图集 usage=9，官方 Vulkan 后端
    // 创建 view 时不校验 usage），D3D12 对未设 DENY_SHADER_RESOURCE 的资源均可创建
    // SRV，且采样前的状态切换（transitionTo SHADER_RESOURCE）不依赖此位——故降级为
    // 警告而非硬错误，避免 GuiItemAtlas.<init> 渲染崩溃。
    if (!(texture->usage & 4)) {
        dbgLog("createTextureView: texture usage=0x%x lacks TEXTURE_BINDING (fmt=%d) — creating SRV anyway",
            texture->usage, (int)texture->dxgiFormat);
    }

    int slot = allocSrvSlot(err);
    if (slot < 0) { return nullptr; }
    // P6：CPU-only 镜像堆创建描述符（CopyDescriptorsSimple 复制源必须非
    // SHADER_VISIBLE）；同槽位在 SHADER_VISIBLE 堆再创建一份供 GPU 直接引用。
    D3D12_CPU_DESCRIPTOR_HANDLE cpu = gCtx.srvCpuHeap->GetCPUDescriptorHandleForHeapStart();
    cpu.ptr += (SIZE_T)slot * gCtx.srvInc;
    D3D12_CPU_DESCRIPTOR_HANDLE gpuCpu = gCtx.srvHeap->GetCPUDescriptorHandleForHeapStart();
    gpuCpu.ptr += (SIZE_T)slot * gCtx.srvInc;
    D3D12_GPU_DESCRIPTOR_HANDLE gpu = gCtx.srvHeap->GetGPUDescriptorHandleForHeapStart();
    gpu.ptr += (SIZE_T)slot * gCtx.srvInc;

    D3D12_SHADER_RESOURCE_VIEW_DESC srv{};
    // 深度格式（D32_FLOAT/D16_UNORM/D32_FLOAT_S8X24_UINT/D24_UNORM_S8_UINT）
    // 不能直接作为 SRV 格式（调试层：'The format cannot be used with a
    // ShaderResource view'）——需换成同格式族内的只读视图格式（读深度为
    // float/uint），纹理本体仍保持深度格式用于 DSV。
    DXGI_FORMAT viewFormat = texture->resource->GetDesc().Format;
    switch (viewFormat) {
        case DXGI_FORMAT_D32_FLOAT:            viewFormat = DXGI_FORMAT_R32_FLOAT; break;
        case DXGI_FORMAT_D16_UNORM:            viewFormat = DXGI_FORMAT_R16_UNORM; break;
        case DXGI_FORMAT_D32_FLOAT_S8X24_UINT: viewFormat = DXGI_FORMAT_R32_FLOAT_X8X24_TYPELESS; break;
        case DXGI_FORMAT_D24_UNORM_S8_UINT:    viewFormat = DXGI_FORMAT_R24_UNORM_X8_TYPELESS; break;
        default: break;
    }
    srv.Format = viewFormat;
    srv.Shader4ComponentMapping = D3D12_DEFAULT_SHADER_4_COMPONENT_MAPPING;
    const bool isVolume =
        texture->resource->GetDesc().Dimension == D3D12_RESOURCE_DIMENSION_TEXTURE3D;
    if (isVolume) {
        // 3D 体积纹理（sampler3D / texture3D）：subresource 只有 mip 维度，
        // SRV 也必须用 Texture3D 描述，否则 D3D12 调试层直接把 view 判为非法。
        srv.ViewDimension = D3D12_SRV_DIMENSION_TEXTURE3D;
        srv.Texture3D.MipLevels = (UINT)std::max(1, mipLevels);
        srv.Texture3D.MostDetailedMip = (UINT)std::max(0, baseMipLevel);
        dbgLogDebug("createTextureView: 3D srv slot=%d fmt=%d mip=%d most=%d depth=%d",
            slot, (int)texture->dxgiFormat, (int)srv.Texture3D.MipLevels,
            (int)srv.Texture3D.MostDetailedMip,
            (int)texture->resource->GetDesc().DepthOrArraySize);
    } else if (texture->usage & 16) {  // CUBEMAP_COMPATIBLE
        srv.ViewDimension = D3D12_SRV_DIMENSION_TEXTURECUBE;
        srv.TextureCube.MipLevels = (UINT)std::max(1, mipLevels);
        srv.TextureCube.MostDetailedMip = (UINT)std::max(0, baseMipLevel);
        dbgLogDebug("createTextureView: CUBE srv slot=%d fmt=%d mip=%d most=%d layers=%d",
            slot, (int)texture->dxgiFormat, (int)srv.TextureCube.MipLevels,
            (int)srv.TextureCube.MostDetailedMip,
            (int)texture->resource->GetDesc().DepthOrArraySize);
    } else {
        srv.ViewDimension = D3D12_SRV_DIMENSION_TEXTURE2D;
        srv.Texture2D.MipLevels = (UINT)std::max(1, mipLevels);
        srv.Texture2D.MostDetailedMip = (UINT)std::max(0, baseMipLevel);
    }
    gCtx.device->CreateShaderResourceView(texture->resource.Get(), &srv, cpu);
    // 同槽位在 SHADER_VISIBLE 堆再创建一份（gpuHandle 供 GPU 直接引用）。
    gCtx.device->CreateShaderResourceView(texture->resource.Get(), &srv, gpuCpu);

    auto obj = std::make_unique<Dx12Object>();
    obj->kind = Dx12Object::Kind::TextureView;
    obj->cpuHandle = cpu;
    obj->gpuHandle = gpu;
    obj->descSlot = slot;  // 销毁时归还 SRV 槽位
    obj->sourceTexture = texture;  // 采样前据此 transition 底层纹理状态
    return obj.release();
}

void destroyObject(Dx12Object* obj) {
    if (!obj) return;
    if (obj->mappedPtr) {
        if (obj->resource) obj->resource->Unmap(0, nullptr);
        obj->mappedPtr = nullptr;
    }
    // P12 诊断：关闭阶段定位用（destroyCommandEncoder 之后的销毁路径原本
    // 全静默，卡死时无法判断 Java 侧 transientMemory/管线缓存关闭进行到哪）。
    DBG_LOG_DEBUG("destroyObject: kind=%d size=%lld", (int)obj->kind, (long long)obj->size);
    // P6：延迟销毁（官方 VulkanGpuBuffer.close() 的 queueForDestroy 语义）。
    // 若资源正被打开的命令列表引用，立即 delete 会在 Close 时报
    // "deleted prior to closing the command list"（E_INVALIDARG）。登记到
    // pending，等所有打开的命令列表提交完成（submitCommandList 同步等待后
    // 调用 flushPendingDeletes）再统一释放。
    // P45 fix：与渲染线程 flushPendingDeletes() 的 swap 互斥（见 gPendingMutex
    // 注释）。此前无锁的 push_back 会在渲染线程遍历期间触发扩容 → 迭代器失效。
    //
    // P46 fix：登记"必须已完成"的 queue fence 值。submitCommandList 每次提交
    // 都会 `++gCtx.queueFenceValue` 并 Signal gCtx.queueFence，所以
    // 「下一次提交的 fence 值」就覆盖了任何可能引用本对象的在飞命令列表。
    //
    // P47 fix（#921 根因）：分两种情况——
    //   - 仍有打开的命令列表：该对象可能被这条未提交的列表引用，而它的提交时刻
    //     未知（可能很多帧之后、fence 值远高于当前）。登记阻塞哨兵值，待所有
    //     打开列表都提交完毕后再回填门槛（见 flushPendingDeletes）。
    //   - 无打开列表：新列表无法再引用它（Java 句柄已销毁），只需等"当前已提交/
    //     正在提交"的所有 GPU 工作完成，即 queueFenceValue+1（+1 覆盖并发中
    //     尚未 Signal 的那次提交，消除 endCommandList 与 ++queueFenceValue 之间的
    //     竞态窗口）。
    UINT64 required = (gOpenListCount > 0)
        ? kFenceBlockedByOpenList
        : (gCtx.queueFenceValue + 1);
    {
        std::lock_guard<std::mutex> lk(gPendingMutex);
        gPendingDeletes.push_back(PendingDelete{obj, required});
    }
}

// ---------------------------------------------------------------------------
// Buffer 映射（对应官方 GpuBuffer.map：read 需 MAP_READ，write 需 MAP_WRITE）
// ---------------------------------------------------------------------------

void* mapBuffer(Dx12Object* buffer, long long offset, long long length,
    bool read, bool write, std::string& err) {
    if (!buffer || buffer->kind != Dx12Object::Kind::Buffer) {
        err = "mapBuffer: invalid buffer handle"; return nullptr;
    }
    if (read && !(buffer->usage & 1)) { err = "mapBuffer: buffer lacks MAP_READ"; return nullptr; }
    if (write && !(buffer->usage & 2)) { err = "mapBuffer: buffer lacks MAP_WRITE"; return nullptr; }
    if (offset < 0 || length < 0 || offset + length > buffer->size) {
        err = "mapBuffer: range out of bounds"; return nullptr;
    }
    if (buffer->heapType != D3D12_HEAP_TYPE_UPLOAD && buffer->heapType != D3D12_HEAP_TYPE_READBACK) {
        err = "mapBuffer: buffer is not host-visible (use MAP_WRITE/MAP_READ usage)"; return nullptr;
    }

    if (!buffer->mappedPtr) {
        void* base = nullptr;
        HRESULT hr = buffer->resource->Map(0, nullptr, &base);
        if (FAILED(hr)) { err = "Map: " + hrText(hr); return nullptr; }
        buffer->mappedPtr = base;
    }
    return static_cast<char*>(buffer->mappedPtr) + offset;
}

void unmapBuffer(Dx12Object* buffer) {
    if (!buffer || buffer->kind != Dx12Object::Kind::Buffer) return;
    if (buffer->mappedPtr) {
        buffer->resource->Unmap(0, nullptr);
        buffer->mappedPtr = nullptr;
    }
}

// ---------------------------------------------------------------------------
// 资源层自检：创建 texture/buffer/sampler/view，map 写读验证，再销毁
// ---------------------------------------------------------------------------

std::string runResourceSelfTest() {
    std::string err;
    if (!ensureDevice(err)) return "SELF-TEST FAILED: " + err;

    // 1) texture: RGBA8_UNORM(6), 64x64, TEXTURE_BINDING|RENDER_ATTACHMENT
    Dx12Object* tex = createTexture(4 | 8, 6, 64, 64, 1, 1, err);
    if (!tex) return "SELF-TEST FAILED: texture - " + err;

    // 2) buffer: VERTEX|COPY_DST|MAP_WRITE, 1024
    Dx12Object* buf = createBuffer(32 | 8 | 2, 1024, err);
    if (!buf) { destroyObject(tex); return "SELF-TEST FAILED: buffer - " + err; }

    // 3) map 写入并读回验证
    void* p = mapBuffer(buf, 0, 1024, false, true, err);
    if (!p) { destroyObject(buf); destroyObject(tex); return "SELF-TEST FAILED: map - " + err; }
    memset(p, 0x5A, 1024);
    bool dataOk = (static_cast<unsigned char*>(p)[0] == 0x5A) &&
                  (static_cast<unsigned char*>(p)[1023] == 0x5A);
    unmapBuffer(buf);

    // 4) sampler: REPEAT/REPEAT, NEAREST/NEAREST, aniso=1, maxLod=16
    Dx12Object* sampler = createSampler(0, 0, 0, 0, 1, 16.0f, err);
    if (!sampler) { destroyObject(buf); destroyObject(tex); return "SELF-TEST FAILED: sampler - " + err; }

    // 5) texture view
    Dx12Object* view = createTextureView(tex, 0, 1, err);
    if (!view) { destroyObject(sampler); destroyObject(buf); destroyObject(tex);
        return "SELF-TEST FAILED: texture view - " + err; }

    std::string result = "SELF-TEST OK (map write/read " + std::string(dataOk ? "verified" : "MISMATCH") + ")";

    destroyObject(view);
    destroyObject(sampler);
    destroyObject(buf);
    destroyObject(tex);
    return result;
}

// ---------------------------------------------------------------------------
// 命令层（P3）
// ---------------------------------------------------------------------------

namespace {

// initialStateFor 已在 P2 资源层匿名 namespace 中定义（同一翻译单元内不得重复）。
// 注意：UPLOAD heap 的 staging buffer 初始态为 GENERIC_READ，但 CopyBuffer/CopyTexture
// 操作要求源资源必须显式处于 COPY_SOURCE。不能将 GENERIC_READ 视为 COPY_SOURCE 的等价
// 状态而跳过 barrier——D3D12 Debug Layer 会报 "Before state must be COPY_SOURCE" 错误。
// from==to 的冗余跳过由 transitionTo/resourceBarrier 内部保护。
bool needTransition(D3D12_RESOURCE_STATES from, D3D12_RESOURCE_STATES to) {
    if (from == to) return false;
    return true;
}

// 将 D3D12_RESOURCE_STATES 转为可读名称，用于诊断日志。
// 注意：D3D12_RESOURCE_STATE_PRESENT 和 D3D12_RESOURCE_STATE_COMMON 在此 SDK
// 版本中均为 0（flip model 下等价），不可同时作为独立 case。
static const char* stateNameFor(D3D12_RESOURCE_STATES s) {
    switch (s) {
        case D3D12_RESOURCE_STATE_COMMON:                         return "COMMON";
        case D3D12_RESOURCE_STATE_VERTEX_AND_CONSTANT_BUFFER:     return "VB_CB";
        case D3D12_RESOURCE_STATE_INDEX_BUFFER:                   return "IB";
        case D3D12_RESOURCE_STATE_RENDER_TARGET:                  return "RT";
        case D3D12_RESOURCE_STATE_UNORDERED_ACCESS:               return "UA";
        case D3D12_RESOURCE_STATE_DEPTH_WRITE:                    return "DEPTH_W";
        case D3D12_RESOURCE_STATE_DEPTH_READ:                     return "DEPTH_R";
        case D3D12_RESOURCE_STATE_NON_PIXEL_SHADER_RESOURCE:      return "NPSR";
        case D3D12_RESOURCE_STATE_PIXEL_SHADER_RESOURCE:          return "PSR";
        case D3D12_RESOURCE_STATE_STREAM_OUT:                     return "SO";
        case D3D12_RESOURCE_STATE_COPY_DEST:                      return "COPY_D";
        case D3D12_RESOURCE_STATE_COPY_SOURCE:                    return "COPY_S";
        case D3D12_RESOURCE_STATE_RESOLVE_DEST:                   return "RESOLVE_D";
        case D3D12_RESOURCE_STATE_RESOLVE_SOURCE:                 return "RESOLVE_S";
        case D3D12_RESOURCE_STATE_INDIRECT_ARGUMENT:              return "INDIRECT";
        default: return "???";
    }
}

void resourceBarrier(ID3D12GraphicsCommandList* list, ID3D12Resource* res,
    D3D12_RESOURCE_STATES from, D3D12_RESOURCE_STATES to) {
    // D3D12 要求 StateBefore != StateAfter；相同状态发出 barrier 会触发
    // ID3D12CommandList::ResourceBarrier 验证 ERROR（0x80004005）。
    // 此处做保护性跳过，并记录诊断日志。
    if (from == to) {
        DBG_LOG_DEBUG("resourceBarrier: SKIP (from==to=%s) res=%p", stateNameFor(from), (void*)res);
        return;
    }
    D3D12_RESOURCE_BARRIER b{};
    b.Type = D3D12_RESOURCE_BARRIER_TYPE_TRANSITION;
    b.Transition.pResource = res;
    b.Transition.Subresource = D3D12_RESOURCE_BARRIER_ALL_SUBRESOURCES;
    b.Transition.StateBefore = from;
    b.Transition.StateAfter = to;
    // P27：resourceBarrier 在加载期可被调用数万次（上传纹理回切 COMMON），
    // 逐条 dbgLog 写文件曾拖死主线程（加载条冻结 4.7s+、窗口未响应）。
    // 降级为 DBG_LOG_DEBUG（DX12_LOG_VERBOSE=1 才输出）。
    DBG_LOG_DEBUG("resourceBarrier: %p %s -> %s", (void*)res, stateNameFor(from), stateNameFor(to));
    list->ResourceBarrier(1, &b);
}

// DXGI_FORMAT -> 每 texel 字节数（仅非压缩格式；压缩格式返回 16 = 4x4 块）。
// 用于 CopyTextureRegion 的 footprint 行距计算。
UINT blockSizeFor(DXGI_FORMAT f) {
    switch (f) {
        case DXGI_FORMAT_R32G32B32A32_TYPELESS:
        case DXGI_FORMAT_R32G32B32A32_FLOAT:
        case DXGI_FORMAT_R32G32B32A32_UINT:
        case DXGI_FORMAT_R32G32B32A32_SINT: return 16;
        case DXGI_FORMAT_R32G32B32_TYPELESS:
        case DXGI_FORMAT_R32G32B32_FLOAT:
        case DXGI_FORMAT_R32G32B32_UINT:
        case DXGI_FORMAT_R32G32B32_SINT: return 12;
        case DXGI_FORMAT_R16G16B16A16_TYPELESS:
        case DXGI_FORMAT_R16G16B16A16_FLOAT:
        case DXGI_FORMAT_R16G16B16A16_UNORM:
        case DXGI_FORMAT_R16G16B16A16_UINT:
        case DXGI_FORMAT_R16G16B16A16_SNORM:
        case DXGI_FORMAT_R16G16B16A16_SINT:
        case DXGI_FORMAT_R32G32_TYPELESS:
        case DXGI_FORMAT_R32G32_FLOAT:
        case DXGI_FORMAT_R32G32_UINT:
        case DXGI_FORMAT_R32G32_SINT:
        case DXGI_FORMAT_D32_FLOAT: return 8;
        case DXGI_FORMAT_R32_FLOAT:
        case DXGI_FORMAT_R32_UINT:
        case DXGI_FORMAT_R32_SINT:
        case DXGI_FORMAT_D32_FLOAT_S8X24_UINT: return 4;
        case DXGI_FORMAT_R8G8B8A8_TYPELESS:
        case DXGI_FORMAT_R8G8B8A8_UNORM:
        case DXGI_FORMAT_R8G8B8A8_UNORM_SRGB:
        case DXGI_FORMAT_R8G8B8A8_UINT:
        case DXGI_FORMAT_R8G8B8A8_SNORM:
        case DXGI_FORMAT_R8G8B8A8_SINT:
        case DXGI_FORMAT_B8G8R8A8_UNORM:
        case DXGI_FORMAT_B8G8R8A8_UNORM_SRGB:
        case DXGI_FORMAT_R16G16_TYPELESS:
        case DXGI_FORMAT_R16G16_FLOAT:
        case DXGI_FORMAT_R16G16_UNORM:
        case DXGI_FORMAT_R16G16_UINT:
        case DXGI_FORMAT_R16G16_SNORM:
        case DXGI_FORMAT_R16G16_SINT:
        case DXGI_FORMAT_D24_UNORM_S8_UINT:
        case DXGI_FORMAT_R10G10B10A2_UNORM:
        case DXGI_FORMAT_R11G11B10_FLOAT: return 4;
        case DXGI_FORMAT_R16_FLOAT:
        case DXGI_FORMAT_R16_UNORM:
        case DXGI_FORMAT_R16_UINT:
        case DXGI_FORMAT_R16_SNORM:
        case DXGI_FORMAT_R16_SINT:
        case DXGI_FORMAT_R8G8_TYPELESS:
        case DXGI_FORMAT_R8G8_UNORM:
        case DXGI_FORMAT_R8G8_UINT:
        case DXGI_FORMAT_R8G8_SNORM:
        case DXGI_FORMAT_R8G8_SINT: return 2;
        case DXGI_FORMAT_R8_UNORM:
        case DXGI_FORMAT_R8_UINT:
        case DXGI_FORMAT_R8_SNORM:
        case DXGI_FORMAT_R8_SINT:
        case DXGI_FORMAT_A8_UNORM: return 1;
        case DXGI_FORMAT_BC1_TYPELESS:
        case DXGI_FORMAT_BC1_UNORM:
        case DXGI_FORMAT_BC1_UNORM_SRGB:
        case DXGI_FORMAT_BC4_TYPELESS:
        case DXGI_FORMAT_BC4_UNORM:
        case DXGI_FORMAT_BC4_SNORM: return 8;   // 4x4 块
        case DXGI_FORMAT_BC2_TYPELESS:
        case DXGI_FORMAT_BC2_UNORM:
        case DXGI_FORMAT_BC2_UNORM_SRGB:
        case DXGI_FORMAT_BC3_TYPELESS:
        case DXGI_FORMAT_BC3_UNORM:
        case DXGI_FORMAT_BC3_UNORM_SRGB:
        case DXGI_FORMAT_BC5_TYPELESS:
        case DXGI_FORMAT_BC5_UNORM:
        case DXGI_FORMAT_BC5_SNORM:
        case DXGI_FORMAT_BC6H_TYPELESS:
        case DXGI_FORMAT_BC6H_UF16:
        case DXGI_FORMAT_BC6H_SF16:
        case DXGI_FORMAT_BC7_TYPELESS:
        case DXGI_FORMAT_BC7_UNORM:
        case DXGI_FORMAT_BC7_UNORM_SRGB: return 16;  // 4x4 块
        default: return 4;
    }
}

// 在指定队列上执行瞬时提交并等待完成（query 读回 / getTimestampNow 用）。
// 等待有界（5s）：GPU 队列卡住时返回错误而不是无限挂起（黑屏无响应根因嫌疑）。
bool flushAndWait(ID3D12CommandList* list, std::string& err) {
    dbgLog("flushAndWait: enter");
    ID3D12CommandList* lists[] = { list };
    gCtx.queue->ExecuteCommandLists(1, lists);
    ComPtr<ID3D12Fence> fence;
    if (FAILED(gCtx.device->CreateFence(0, D3D12_FENCE_FLAG_NONE, IID_PPV_ARGS(&fence)))) {
        err = "flushAndWait: CreateFence failed"; return false;
    }
    UINT64 fv = 1;
    if (FAILED(gCtx.queue->Signal(fence.Get(), fv))) {
        err = "flushAndWait: Signal failed"; return false;
    }
    HANDLE evt = CreateEventW(nullptr, FALSE, FALSE, nullptr);
    if (!evt) { err = "flushAndWait: CreateEvent failed"; return false; }
    while (fence->GetCompletedValue() < fv) {
        fence->SetEventOnCompletion(fv, evt);
        if (WaitForSingleObject(evt, 5000) != WAIT_OBJECT_0) {
            CloseHandle(evt);
            err = "flushAndWait: timed out waiting for queue completion";
            dbgLog("flushAndWait: TIMEOUT (queue stalled)");
            return false;
        }
    }
    CloseHandle(evt);
    dbgLog("flushAndWait: done");
    return true;
}

}  // namespace

// 按本 command list 已跟踪状态把资源过渡到 to。fromInitial 为资源创建时的
// 初始状态（texture=COMMON，buffer=initialStateFor(heapType)）；若本 list 内
// 已跟踪过该资源则以跟踪状态为准。绝不在 list 内回退到 COMMON（D3D12 禁止
// 从已提升状态显式回 COMMON；decay 由命令列表执行完成时隐式处理）。
// beginCommandList 无条件清空 tracking（submit 阻塞等待 GPU 完成，资源已
// 隐式 decay 回 COMMON；此处按初始态开始录制是正确且保守的）。
// 定义在匿名 namespace 之外：transitionTextureTo 供 dx12_surface.cpp 使用。
void transitionTo(CommandContext* ctx, ID3D12Resource* res,
    D3D12_RESOURCE_STATES fromInitial, D3D12_RESOURCE_STATES to) {
    if (!ctx || !res) return;
    auto& m = ctx->resourceState;
    D3D12_RESOURCE_STATES from;
    auto it = m.find(res);
    if (it != m.end()) {
        from = it->second;
    } else {
        from = fromInitial;
        if (!needTransition(from, to)) return;
    }
    if (from == to) return;
    resourceBarrier(ctx->commandList, res, from, to);
    m[res] = to;
}

// buffer 按跟踪状态过渡（不回落初始状态）。UPLOAD heap staging buffer 被
// transition 到 COPY_SOURCE 时，同时记录到 stagingCopySourceResources，
// 以便 endCommandList 将其回切 GENERIC_READ（而非 COMMON）。
void transitionBufferTo(CommandContext* ctx, Dx12Object* buf,
    D3D12_RESOURCE_STATES to) {
    if (!buf || !buf->resource) return;
    transitionTo(ctx, buf->resource.Get(), initialStateFor(buf->heapType), to);
    // 记录 staging buffer 的 COPY_SOURCE 状态，供 endCommandList 回切到 GENERIC_READ。
    if (buf->heapType == D3D12_HEAP_TYPE_UPLOAD && to == D3D12_RESOURCE_STATE_COPY_SOURCE) {
        auto& m = ctx->resourceState;
        auto it = m.find(buf->resource.Get());
        if (it != m.end() && it->second == D3D12_RESOURCE_STATE_COPY_SOURCE) {
            ctx->stagingCopySourceResources.insert(buf->resource.Get());
        }
    }
}

// texture 按跟踪状态过渡（初始锚点 COMMON；不回落 COMMON）。
void transitionTextureTo(CommandContext* ctx, Dx12Object* tex,
    D3D12_RESOURCE_STATES to) {
    if (!tex || !tex->resource) return;
    transitionTo(ctx, tex->resource.Get(), D3D12_RESOURCE_STATE_COMMON, to);
}

// 阻塞等待 GPU 队列空闲：Signal 新 fence 并等待其完成。
// 用于销毁 swapchain/设备前，确保 backbuffer 等资源不再被 GPU 使用。
// 等待有界（5s）：队列卡住时返回错误，避免销毁路径无限挂起。
bool deviceWaitIdle(std::string& err) {
    if (!gCtx.device || !gCtx.queue) {
        err = "deviceWaitIdle: device not initialized";
        return false;
    }
    dbgLogDebug("deviceWaitIdle: enter");
    // 关键：先读当前已完成值，再信号一个绝对高于它的值。
    // 原逻辑 fv = ++gCtx.queueFenceValue 存在竞态——若 GPU 已处理到更高的 fence
    // 值（Java 线程在 awaitCompletion 后提交更多帧），fv 会低于已完成值，
    // GetCompletedValue() >= fv 导致 while 循环立即退出，后续 ResizeBuffers
    // 看到 DWM 仍持有 backbuffer 引用而失败（DXGI_ERROR_INVALID_CALL）。
    UINT64 cv = gCtx.queueFence->GetCompletedValue();
    UINT64 fv = cv + 1;
    // 防御：若 fv 已等于或超过 queueFenceValue（说明有并发提交更新了计数器），
    // 继续递增直到 fv > queueFenceValue，保证我们等待的值是尚未被 GPU 处理过的。
    while (fv <= gCtx.queueFenceValue) {
        ++fv;
    }
    if (FAILED(gCtx.queue->Signal(gCtx.queueFence.Get(), fv))) {
        err = "deviceWaitIdle: Signal failed";
        return false;
    }
    HANDLE evt = CreateEventW(nullptr, FALSE, FALSE, nullptr);
    if (!evt) {
        err = "deviceWaitIdle: CreateEvent failed";
        return false;
    }
    while (gCtx.queueFence->GetCompletedValue() < fv) {
        gCtx.queueFence->SetEventOnCompletion(fv, evt);
        if (WaitForSingleObject(evt, 5000) != WAIT_OBJECT_0) {
            CloseHandle(evt);
            err = "deviceWaitIdle: timed out waiting for queue completion";
            dbgLog("deviceWaitIdle: TIMEOUT (queue stalled)");
            return false;
        }
    }
    CloseHandle(evt);
    // 关键：把全局计数器推进到刚等待过的值。否则后续 ++gCtx.queueFenceValue
    // 会复用已被 GPU 完成的 fence 值（计数器回退），导致依赖该值的同步判断
    // 立即通过，资源可能在 GPU 仍使用时被释放。
    if (fv > gCtx.queueFenceValue) gCtx.queueFenceValue = fv;
    dbgLogDebug("deviceWaitIdle: done (waited for fv=%llu)", (unsigned long long)fv);
    return true;
}

CommandContext* createCommandEncoderWithRing(UINT ringSlots, std::string& err) {
    if (!ensureDevice(err)) return nullptr;
    DBG_LOG_DEBUG("createCommandEncoder: enter");
    if (ringSlots < 1) ringSlots = 1;
    if (ringSlots > kMaxCommandRing) ringSlots = kMaxCommandRing;
    auto ctx = std::make_unique<CommandContext>();
    ctx->ringSize = ringSlots;
    for (UINT i = 0; i < ringSlots; ++i) {
        if (FAILED(gCtx.device->CreateCommandAllocator(
                D3D12_COMMAND_LIST_TYPE_DIRECT, IID_PPV_ARGS(&ctx->allocators[i])))) {
            err = "createCommandEncoder: CreateCommandAllocator failed"; return nullptr;
        }
    }
    // P55：每条 command list 与 allocator 一一对应（多帧飞行）。
    for (UINT i = 0; i < ringSlots; ++i) {
        if (FAILED(gCtx.device->CreateCommandList(0, D3D12_COMMAND_LIST_TYPE_DIRECT,
                ctx->allocators[i].Get(), nullptr, IID_PPV_ARGS(&ctx->commandLists[i])))) {
            err = "createCommandEncoder: CreateCommandList failed"; return nullptr;
        }
        // 初始 closed 状态；beginCommandList 时 Reset。
        ctx->commandLists[i]->Close();
    }
    ctx->currentListSlot = 0;
    ctx->commandList = ctx->commandLists[0].Get();
    if (FAILED(gCtx.device->CreateFence(0, D3D12_FENCE_FLAG_NONE, IID_PPV_ARGS(&ctx->fence)))) {
        err = "createCommandEncoder: CreateFence failed"; return nullptr;
    }
    ctx->fenceEvent = CreateEventW(nullptr, FALSE, FALSE, nullptr);
    if (!ctx->fenceEvent) { err = "createCommandEncoder: CreateEvent failed"; return nullptr; }
    dbgLogInfo("createCommandEncoder: done ctx=%p ring=%u", (void*)ctx.get(), ringSlots);
    return ctx.release();
}

CommandContext* createCommandEncoder(std::string& err) {
    return createCommandEncoderWithRing(3, err);
}

void destroyCommandEncoder(CommandContext* ctx) {
    if (!ctx) return;
    DBG_LOG_DEBUG("destroyCommandEncoder: enter fenceValue=%llu", (unsigned long long)ctx->fenceValue);
    // 该 ctx 可能仍有未执行的已提交命令（如 createBuffer(data) 的 submit 后
    // 立即 close）；先等它全部完成再销毁 allocator，否则 GPU 在使用已释放的
    // allocator 会导致 DXGI_ERROR_DEVICE_REMOVED。
    if (ctx->fenceValue > 0) {
        std::string err;
        if (!waitForFenceValue(ctx, ctx->fenceValue, 5000000000ULL, err)) {
            dbgLog("destroyCommandEncoder: wait FAILED: %s", err.c_str());
        }
    }
    // 若该 ctx 仍处于打开（begin 后从未 submit）状态：命令列表即将销毁，
    // 从未进入 GPU 执行队列，引用它的资源随之不再被任何命令列表引用，
    // 因此计入的打开计数一并释放；计数归零时顺带 flush 延迟删除对象。
    if (ctx->listOpen) {
        ctx->listOpen = 0;
        if (gOpenListCount > 0) --gOpenListCount;
        dbgLog("destroyCommandEncoder: openList now=%d", gOpenListCount.load());
        if (gOpenListCount == 0) flushPendingDeletes();
    }
    if (ctx->fenceEvent) CloseHandle(ctx->fenceEvent);
    delete ctx;
    dbgLogInfo("destroyCommandEncoder: done ctx=%p", (void*)ctx);
}

bool beginCommandList(CommandContext* ctx, std::string& err) {
    if (!ctx) { err = "beginCommandList: null ctx"; return false; }
    // P33 fix：若列表已打开（构造函数或先前调用已打开），幂等返回——不再 Reset
    // 同一 allocator，避免 E_FAIL（allocator 仍在 GPU 使用中）。
    if (ctx->listOpen) return true;
    // P55（command list 三路 ring）：选一个 ring 槽位 = fenceValue % 3。
    // 此前只有单条 commandList，主线程必须等**上一帧**（fenceValue）GPU 执行完
    // 才能 Reset 同一条 list，导致 CPU 录制与 GPU 执行完全串行（实测 GPU 33%/
    // CPU 29% 却只跑到 ~680 FPS）。现在 list 与 allocator 一一对应同一槽位，
    // 录制帧 N 时用的是帧 N-3 的槽位，只需等该槽位**上一次**提交的 per-list
    // fence（slotFence[slot]）完成，即可与最近两帧的 GPU 执行重叠。
    UINT slot = (UINT)(ctx->fenceValue % (UINT64)ctx->ringSize);
    ctx->currentListSlot = slot;
    ctx->commandList = ctx->commandLists[slot].Get();
    // P55：DX12_CMD_RING=0 回退为旧的串行行为（等最近一次提交的 per-list fence，
    // 即帧 N-1），便于 AB 对比/出问题快速回退。默认开启三路 ring。
    static const bool sCmdRing = [] {
        const char* v = getenv("DX12_CMD_RING");
        return !(v && v[0] == '0');
    }();
    UINT64 waitVal = sCmdRing ? ctx->slotFence[slot] : ctx->fenceValue;
    return beginCommandListWithWait(ctx, waitVal, err);
}

bool beginCommandListWithWait(CommandContext* ctx, UINT64 waitForValue, std::string& err) {
    if (!ctx) { err = "beginCommandListWithWait: null ctx"; return false; }
    // P6 诊断：转储上一帧累积的验证错误（Close 成功后不打印不代表无错）。
    if (gLogLevel >= 3) dumpInfoQueueMessages();
    DBG_LOG_DEBUG("beginCommandListWithWait: fenceValue=%llu waitValue=%llu",
        (unsigned long long)ctx->fenceValue, (unsigned long long)waitForValue);
    // P33 async：若 waitForValue > 0，先等 GPU 完成对应提交后再 Reset allocator。
    // 这是对齐官方 Vulkan 双缓冲模式的关键——Vulkan 在 signalSemaphore(idx) 后
    // awaitSubmitCompletion(idx-2) 再 reset command pool，保证 GPU 不再引用。
    // D3D12 等效：Signal(fence, N) → beginCommandList 等 fence=N 完成。
    //
    // P40 fix：改用 per-command-list fence（ctx->fence）而非 queue fence。
    // queue fence 仅表示命令已入队执行，GPU 可能仍在处理；
    // per-command-list fence 在 GPU 真正执行完该命令列表后才 signal，
    // 保证 allocator 不再被 GPU 引用，Reset 不会 hang。
    // 等待 per-command-list fence 完成，确保 GPU 已实际执行完引用该 allocator
    // 的所有命令，再 Reset——避免 allocator->Reset() 内部 hang。
    // 注意：waitForValue 来自 ctx->fenceValue / slotFence（per-context 时间线），
    // 不能用它去等待全局 queueFence（那是另一条独立递增的时间线），否则会
    // 把当前帧阻塞在毫不相干的全局 fence 上（实测帧生成路径 1.5ms+ 卡顿）。
    if (waitForValue > 0) {
        std::string fenceErr;
        if (!waitForFenceValue(ctx, waitForValue, 5'000'000'000ULL, fenceErr)) {
            dbgLog("beginCommandListWithWait: per-list fence wait FAILED: %s", fenceErr.c_str());
            return false;
        }
        dbgLogDebug("beginCommandListWithWait: per-list fence wait done val=%llu",
            (unsigned long long)waitForValue);
    }
    dbgLogDebug("beginCommandListWithWait: begin allocator reset");
    HRESULT hr = ctx->currentAllocator()->Reset();
    if (FAILED(hr)) { err = "beginCommandListWithWait: allocator Reset " + hrText(hr); return false; }
    dbgLogDebug("beginCommandListWithWait: allocator reset ok");
    dbgLogDebug("beginCommandListWithWait: begin list reset");
    hr = ctx->commandList->Reset(ctx->currentAllocator().Get(), nullptr);
    if (FAILED(hr)) { err = "beginCommandListWithWait: list Reset " + hrText(hr); return false; }
    dbgLogDebug("beginCommandListWithWait: list reset ok");
    dbgLogDebug("beginCommandListWithWait: pre-increment ctx=%p", (void*)ctx);
    ctx->listOpen = 1;
    ctx->inRenderPass = 0;
    ctx->colorTargetsWritten = false;  // 新 command list 从零开始追踪绘制状态
    ++gOpenListCount;  // 延迟销毁：登记打开计数，submit 完成前不释放资源
    dbgLogDebug("beginCommandListWithWait: post-increment openList=%d ctx=%p", gOpenListCount.load(), (void*)ctx);
    // submit 阻塞等待 GPU 完成（见 submitCommandList），此处清空 resourceState
    // 后一切资源视为初始态是正确且保守的（D3D12 驱动会按实际 GPU 状态纠正）。
    ctx->resourceState.clear();
    // P20 fix：使用 4 个半区（ring x4）确保三帧飞行时安全交替。
    // fenceValue % 4 保证帧 N+2 写入的半区 ≠ 帧 N/N+1 GPU 正在读的半区。
    ctx->drawHeapSlotBase = (UINT)(ctx->fenceValue % kDrawHeapSections) * kDrawHeapPerFrame;
    ctx->nextDrawSlot = 0;
    ctx->drawSamplerSlotBase = (UINT)(ctx->fenceValue % kDrawHeapSections) * kDrawSamplerPerFrame;
    ctx->nextSamplerSlot = 0;
    ctx->pipelineSamplerState.clear();
    ctx->mipSrvSlotBase = (UINT)(ctx->fenceValue % 4) * 1024;
    ctx->mipSrvNextSlot = 0;
    // RTV/DSV 是 CPU-only 描述符堆：命令列表提交时驱动已捕获描述符内容，
    // 双 allocator + value-2 完成等待保证旧命令已结束，可每帧从 0 复用。
    // P24：仅帧级瞬态堆（frameRtvHeap/dsvHeap）每帧清零；rtvHeap 上的
    // backbuffer RTV 由 allocRtvHandle 持久分配，绝不能覆盖（曾致 blit 把
    // 颜色纹理当 RT 绑定 → 黑屏）。
    gNextFrameRtv = 0;
    gNextDsv = 0;
    // P64：帧级 RTV/DSV 句柄随堆槽位清零而失效；setPipeline 快速路径同理（新 list 无
    // 已绑定的 PSO/根签名）。必须与本 list 的生命周期严格一致。
    ctx->rtvCache.clear();
    ctx->dsvCache.clear();
    ctx->cachedPso = nullptr;
    ID3D12DescriptorHeap* drawHeaps[] = { gCtx.drawHeap.Get(), gCtx.drawSamplerHeap.Get() };
    ctx->commandList->SetDescriptorHeaps(2, drawHeaps);
    return true;
}

bool endCommandList(CommandContext* ctx, std::string& err) {
    if (!ctx) { err = "endCommandList: null ctx"; return false; }
    if (!ctx->listOpen) return true;  // 幂等
    // 采样纹理在本 list 内被 transition 到 SHADER_RESOURCE 后，命令列表结束时
    // 必须回切 COMMON，保持"列表结束一切资源回 COMMON"的约定。否则下一
    // command list 在 beginCommandList 清空 resourceState 后按 COMMON 写 Before
    // 状态，与 GPU 上遗留的 SHADER_RESOURCE 错配 → 每帧验证 ERROR
    // （"Before state ... does not match ... preceding ResourceBarrier"）。
    for (auto it = ctx->resourceState.begin(); it != ctx->resourceState.end(); ) {
        if (it->second & (D3D12_RESOURCE_STATE_NON_PIXEL_SHADER_RESOURCE
                         | D3D12_RESOURCE_STATE_PIXEL_SHADER_RESOURCE)) {
            if (it->second != D3D12_RESOURCE_STATE_COMMON)
                resourceBarrier(ctx->commandList, it->first, it->second,
                    D3D12_RESOURCE_STATE_COMMON);
            it = ctx->resourceState.erase(it);
        } else {
            ++it;
        }
    }
    // copy 操作（copyBufferToBuffer 等）会把源/目的缓冲区留在 COPY_SOURCE /
    // COPY_DEST；若不清理，下一帧 beginCommandList 清空 resourceState 后
    // 按 INITIAL 写 Before，GPU 实际仍在 COPY_SOURCE/COPY_DEST → 验证 ERROR。
    //
    // UPLOAD heap staging buffer（COPY_SOURCE）必须回切 GENERIC_READ（初始态），
    // 因为 beginCommandList 以 GENERIC_READ 为假设值。其他 COPY_SOURCE/COPY_DEST
    // 资源回切 COMMON。
    for (auto it = ctx->resourceState.begin(); it != ctx->resourceState.end(); ) {
        D3D12_RESOURCE_STATES target = D3D12_RESOURCE_STATE_COMMON;
        if (it->second == D3D12_RESOURCE_STATE_COPY_SOURCE
            && ctx->stagingCopySourceResources.count(it->first)) {
            target = D3D12_RESOURCE_STATE_GENERIC_READ;
        }
        if (it->second == target) {
            it = ctx->resourceState.erase(it);
        } else {
            resourceBarrier(ctx->commandList, it->first, it->second, target);
            it = ctx->resourceState.erase(it);
        }
    }
    ctx->stagingCopySourceResources.clear();
    HRESULT hr = ctx->commandList->Close();
    if (FAILED(hr)) {
        // P6 诊断：Close 返回 E_INVALIDARG 通常是 debug layer 的验证错误
        // （UPLOAD heap 非法 transition、未绑定/越界描述符、root 参数未设置、
        // PSO 与 root signature 不匹配等）。附加 InfoQueue 最近消息定位具体
        // 非法调用——这是 Close 失败时唯一的确定性证据。
        err = "endCommandList: Close " + hrText(hr) + " — " + deviceStatusText();
        return false;
    }
    ctx->listOpen = 0;
    // P44 fix：gOpenListCount 必须与 listOpen 严格一一对应。
    // 此前 endCommandList 只置 listOpen=0 而不递减计数，导致一次性
    // （device==null）encoder 的 close() 路径（先 end 后 destroy）永远
    // 泄漏计数：destroy 时 listOpen 已为 0，不再递减 → 计数单调上涨 →
    // flushPendingDeletes 饥饿 → 加载末期一次性释放大批对象时崩溃。
    // 现在统一由“listOpen 1→0”的唯一收口点递减；submit / destroy / 渲染
    // 线程 abort 路径不再重复递减。注意此处**不**触发 flush——延迟删除
    // 必须等到渲染线程 present fence 之后（见 renderThread post-present）。
    if (gOpenListCount > 0) --gOpenListCount;
    dbgLogDebug("endCommandList: openList now=%d ctx=%p", gOpenListCount.load(), (void*)ctx);
    return true;
}

UINT64 submitCommandList(CommandContext* ctx, std::string& err) {
    if (!ctx) { err = "submitCommandList: null ctx"; return 0; }
    // P33 fix：命令列表未打开说明本帧没有任何录制内容。此时若仍执行
    // ExecuteCommandLists，会把**上一条已提交的命令列表**再执行一遍
    // （D3D12 中重复执行同一条 list 是合法的，但会重复写入同一批资源）。
    // 这里按“空帧”处理：不执行，但仍返回当前 queue fence 让调用方继续 present。
    if (!ctx->listOpen) {
        dbgLog("submitCommandList: no open list — skip execute (empty frame) ctx=%p", (void*)ctx);
        return gCtx.queueFenceValue > 0 ? gCtx.queueFenceValue : 1;
    }
    if (!endCommandList(ctx, err)) return 0;
    UINT64 value = ctx->fenceValue + 1;
    // P15 诊断：每 30 帧打印 submit 摘要（含 fence 值 + queueFence）
    if ((value % 30ULL) == 1) {
        dbgLogInfo("submitCommandList: frame=%llu ctx=%p queueFence=%llu",
            (unsigned long long)value, (void*)ctx,
            (unsigned long long)gCtx.queueFenceValue);
    }
    DBG_LOG_DEBUG("submit: ExecuteCommandLists enter (v->%llu)", (unsigned long long)value);
    ID3D12CommandList* lists[] = { ctx->commandList };
    gCtx.queue->ExecuteCommandLists(1, lists);
    value = ++ctx->fenceValue;
    // P55：记录本槽位（currentListSlot）最后一次提交的 per-list fence，供 3 帧后
    // 的 beginCommandList 等待该槽位 GPU 执行完成后再 Reset 其 list/allocator。
    ctx->slotFence[ctx->currentListSlot] = value;
    DBG_LOG_DEBUG("submit: executed, Signal v=%llu", (unsigned long long)value);
    if (FAILED(gCtx.queue->Signal(ctx->fence.Get(), value))) {
        err = "submitCommandList: Signal failed"; return 0;
    }
    // 全局队列 fence 同步推进：createFence token 的完成条件 = 下一次提交。
    // 官方语义（共享 encoder 的 submit index）下，fence 在任意 ctx 的下一次
    // ExecuteCommandLists 后完成；这里用设备级计数器复现。
    {
        UINT64 qv = ++gCtx.queueFenceValue;
        if (FAILED(gCtx.queue->Signal(gCtx.queueFence.Get(), qv))) {
            err = "submitCommandList: Signal(queue) failed"; return 0;
        }
        UINT64 sv = (UINT64)InterlockedIncrement64(
            reinterpret_cast<volatile LONG64*>(&gCtx.submitFenceValue));
        if (FAILED(gCtx.queue->Signal(gCtx.submitFence.Get(), sv))) {
            err = "submitCommandList: Signal(submit) failed"; return 0;
        }
        // P33 async：记录本次 submit 的 queue fence 值，供 beginCommandListWithWait
        // 等待。下一帧 begin 时传入此值，确保 GPU 完成当前帧后才 Reset allocator。
        ctx->lastSubmitQueueFence = qv;
        // P40：记录 per-command-list fence 值，确保 GPU 实际执行完引用该
        // allocator 的所有命令后再 Reset——这是避免 hang 的关键同步点。
        ctx->prevFenceValue = value;
        dbgLogDebug("renderThread: submitCommandList done ctx=%p value=%llu qf=%llu lastQF=%llu",
            (void*)ctx, (unsigned long long)value, (unsigned long long)gCtx.queueFenceValue,
            (unsigned long long)ctx->lastSubmitQueueFence);
    }
    // P18：记录 per-backbuffer fence 值，供 acquireSurface 按需同步（非阻塞）。
    // submit 本身不等待 GPU，改为在 acquireSurface 中检查重用的 back buffer
    // 是否仍被 GPU 使用（上次 blit 未完成时等待），避免渲染线程阻塞导致鼠标卡顿。
    Dx12Surface* s = getActiveSurface();
    if (s) {
        int idx = s->currentImageIndex;
        if (idx >= 0 && idx < (int)kSurfaceBufferCount) {
            if (s->surfaceFences.size() < (size_t)kSurfaceBufferCount)
                s->surfaceFences.resize(kSurfaceBufferCount, 0);
            s->surfaceFences[(size_t)idx] = gCtx.queueFenceValue;
        }
    }
    DBG_LOG_DEBUG("submit: done v=%llu qf=%llu", (unsigned long long)value,
        (unsigned long long)gCtx.queueFenceValue);
    // 提交并同步等待完成：本命令列表已执行完，其引用的资源可安全释放。
    // 注意：flushPendingDeletes() 不在 submit 时调用，而是延迟到渲染线程
    // presentSurface + present fence signal 之后执行，确保 GPU 工作（含 display
    // controller flip）完成后才释放延迟删除对象。
    // P44 fix：openList 的递减已统一由 endCommandList（listOpen 1→0 的唯一
    // 收口点）完成，此处不再重复递减（否则会双重递减导致计数提前归零）。
    return gCtx.queueFenceValue;
}

bool waitForFenceValue(CommandContext* ctx, UINT64 value, UINT64 timeoutNs,
    std::string& err) {
    if (!ctx) { err = "waitForFenceValue: null ctx"; return false; }
    UINT64 cv = ctx->fence->GetCompletedValue();
    DBG_LOG_DEBUG("waitFence: value=%llu completed=%llu", (unsigned long long)value, (unsigned long long)cv);
    if (cv >= value) return true;
    HRESULT hr = ctx->fence->SetEventOnCompletion(value, ctx->fenceEvent);
    if (FAILED(hr)) { err = "waitForFenceValue: SetEventOnCompletion " + hrText(hr); return false; }
    DWORD ms = (DWORD)((timeoutNs + 999999ULL) / 1000000ULL);
    if (WaitForSingleObject(ctx->fenceEvent, ms) != WAIT_OBJECT_0) {
        err = "waitForFenceValue: timed out after " + std::to_string(timeoutNs) + "ns";
        dbgLog("waitFence: TIMEOUT value=%llu completed=%llu",
            (unsigned long long)value,
            (unsigned long long)ctx->fence->GetCompletedValue());
        return false;
    }
    dbgLogDebug("waitFence: OK value=%llu", (unsigned long long)value);
    return true;
}

UINT64 currentFenceValue(CommandContext* ctx) {
    return ctx ? ctx->fenceValue : 0;
}

// 全局队列 fence 等待（createFence token 的 awaitCompletion）：等待对象是
// 设备级 queueFence，目标值 = 创建时 queueFenceValue+1，下一次任意 ctx 的
// 提交后完成（官方"共享 encoder 的 submit index"语义）。
// P60：改为每线程复用一个 auto-reset 事件（原实现每次调用 CreateEventW +
// CloseHandle；该路径由 StagedVertexBuffer 每帧大量轮询触发，是 dx12WaitForFence
// 热度来源）。因同一事件上可能残留更早（更低 fence 值）的 SetEventOnCompletion
// 注册，等待返回后必须回读 GetCompletedValue 复核，避免把"更早的值到达"误判为
// 本次目标已完成（否则会提前回收在飞 buffer）。auto-reset 事件在每次
// WaitForSingleObject 消费后自动复位，故复核失败可安全重试。
bool waitForQueueFenceValue(UINT64 value, UINT64 timeoutNs, std::string& err) {
    if (!gCtx.queueFence) {
        err = "waitForQueueFenceValue: queue fence not initialized";
        return false;
    }
    UINT64 cv = gCtx.queueFence->GetCompletedValue();
    dbgLogDebug("waitQFence: value=%llu completed=%llu", (unsigned long long)value,
        (unsigned long long)cv);
    if (cv >= value) return true;
    // P60 快路径：零超时 = 纯轮询（官方 GpuFence.awaitCompletion(0) 语义，官方
    // StagedVertexBuffer 回收 buffer 依赖它）。已确认未完成，直接返回 false，
    // 不创建事件对象——原路径每次都会 CreateEventW/SetEventOnCompletion/
    // WaitForSingleObject(0)/CloseHandle。
    if (timeoutNs == 0) {
        err = "waitForQueueFenceValue: timed out after 0ns";
        return false;
    }
    static thread_local HANDLE t_queueFenceEvent = nullptr;
    if (!t_queueFenceEvent) {
        t_queueFenceEvent = CreateEventW(nullptr, FALSE, FALSE, nullptr);
        if (!t_queueFenceEvent) {
            err = "waitForQueueFenceValue: CreateEvent failed";
            return false;
        }
    }
    // 上限钳制：Java awaitCompletion(Long.MAX_VALUE) 换算后的纳秒数溢出 DWORD，
    // 直接 cast 会得到很小的毫秒数（把"永久等待"变成瞬时轮询）。钳到 ~49.7 天。
    UINT64 ms64 = (timeoutNs + 999999ULL) / 1000000ULL;
    DWORD ms = ms64 > 0xFFFFFFF0ULL ? 0xFFFFFFF0ULL : (DWORD)ms64;
    for (;;) {
        HRESULT hr = gCtx.queueFence->SetEventOnCompletion(value, t_queueFenceEvent);
        if (FAILED(hr)) {
            err = "waitForQueueFenceValue: SetEventOnCompletion " + hrText(hr);
            return false;
        }
        DWORD wr = WaitForSingleObject(t_queueFenceEvent, ms);
        // 回读复核：事件可能被同一事件上更早的注册误触发。
        if (gCtx.queueFence->GetCompletedValue() >= value) {
            DBG_LOG_DEBUG("waitQFence: OK value=%llu", (unsigned long long)value);
            return true;
        }
        if (wr != WAIT_OBJECT_0) {
            err = "waitForQueueFenceValue: timed out after " + std::to_string(timeoutNs) + "ns";
            dbgLog("waitQFence: TIMEOUT value=%llu completed=%llu",
                (unsigned long long)value,
                (unsigned long long)gCtx.queueFence->GetCompletedValue());
            return false;
        }
        // 被更早注册误触发：继续等待本次目标值。
    }
}

UINT64 currentQueueFenceValue() {
    return gCtx.queueFenceValue;
}

UINT64 currentSubmitFenceValue() {
    return (UINT64)InterlockedCompareExchange64(
        reinterpret_cast<volatile LONG64*>(&gCtx.submitFenceValue), 0, 0);
}

bool waitForSubmitFenceValue(UINT64 value, UINT64 timeoutNs, std::string& err) {
    if (!gCtx.submitFence) {
        err = "waitForSubmitFenceValue: submit fence not initialized";
        return false;
    }
    if (gCtx.submitFence->GetCompletedValue() >= value) return true;
    if (timeoutNs == 0) {
        err = "waitForSubmitFenceValue: timed out after 0ns";
        return false;
    }
    static thread_local HANDLE t_submitFenceEvent = nullptr;
    if (!t_submitFenceEvent) {
        t_submitFenceEvent = CreateEventW(nullptr, FALSE, FALSE, nullptr);
        if (!t_submitFenceEvent) {
            err = "waitForSubmitFenceValue: CreateEvent failed";
            return false;
        }
    }
    UINT64 ms64 = (timeoutNs + 999999ULL) / 1000000ULL;
    DWORD ms = ms64 > 0xFFFFFFF0ULL ? 0xFFFFFFF0ULL : (DWORD)ms64;
    for (;;) {
        HRESULT hr = gCtx.submitFence->SetEventOnCompletion(value, t_submitFenceEvent);
        if (FAILED(hr)) {
            err = "waitForSubmitFenceValue: SetEventOnCompletion " + hrText(hr);
            return false;
        }
        DWORD wr = WaitForSingleObject(t_submitFenceEvent, ms);
        if (gCtx.submitFence->GetCompletedValue() >= value) {
            return true;
        }
        if (wr != WAIT_OBJECT_0) {
            err = "waitForSubmitFenceValue: timed out after " + std::to_string(timeoutNs) + "ns";
            dbgLog("waitSFence: TIMEOUT value=%llu completed=%llu",
                (unsigned long long)value,
                (unsigned long long)gCtx.submitFence->GetCompletedValue());
            return false;
        }
    }
}

// 读回单个 timestamp 的通用实现：录制 EndQuery + ResolveQueryData 到 READBACK
// buffer，提交并等待，然后 map 读。list 在调用前必须已 Close。
bool resolveQuery(QueryPool* pool, int start, int count, long long* out,
    std::string& err) {
    if (!pool) { err = "resolveQuery: null pool"; return false; }
    if (start < 0 || count <= 0 || start + count > pool->size) {
        err = "resolveQuery: invalid range"; return false;
    }
    ComPtr<ID3D12CommandAllocator> alloc;
    ComPtr<ID3D12GraphicsCommandList> list;
    if (FAILED(gCtx.device->CreateCommandAllocator(
            D3D12_COMMAND_LIST_TYPE_DIRECT, IID_PPV_ARGS(&alloc))) ||
        FAILED(gCtx.device->CreateCommandList(0, D3D12_COMMAND_LIST_TYPE_DIRECT,
            alloc.Get(), nullptr, IID_PPV_ARGS(&list)))) {
        err = "resolveQuery: create command list failed"; return false;
    }
    D3D12_HEAP_PROPERTIES heap{};
    heap.Type = D3D12_HEAP_TYPE_READBACK;
    D3D12_RESOURCE_DESC desc{};
    desc.Dimension = D3D12_RESOURCE_DIMENSION_BUFFER;
    desc.Width = (UINT64)count * sizeof(long long);
    desc.Height = 1;
    desc.DepthOrArraySize = 1;
    desc.MipLevels = 1;
    desc.SampleDesc.Count = 1;
    desc.Layout = D3D12_TEXTURE_LAYOUT_ROW_MAJOR;
    ComPtr<ID3D12Resource> readback;
    if (FAILED(gCtx.device->CreateCommittedResource(&heap, D3D12_HEAP_FLAG_NONE,
            &desc, D3D12_RESOURCE_STATE_COPY_DEST, nullptr, IID_PPV_ARGS(&readback)))) {
        err = "resolveQuery: readback alloc failed"; return false;
    }
    list->ResolveQueryData(pool->heap.Get(), D3D12_QUERY_TYPE_TIMESTAMP,
        (UINT)start, (UINT)count, readback.Get(), 0);
    list->Close();
    if (!flushAndWait(list.Get(), err)) return false;
    void* p = nullptr;
    readback->Map(0, nullptr, &p);
    memcpy(out, p, (size_t)count * sizeof(long long));
    readback->Unmap(0, nullptr);
    return true;
}

long long getTimestampNow(CommandContext* ctx, std::string& err) {
    (void)ctx;
    if (!ensureDevice(err)) return 0;
    QueryPool* pool = createQueryPool(1, err);
    if (!pool) return 0;
    ComPtr<ID3D12CommandAllocator> alloc;
    ComPtr<ID3D12GraphicsCommandList> list;
    if (FAILED(gCtx.device->CreateCommandAllocator(
            D3D12_COMMAND_LIST_TYPE_DIRECT, IID_PPV_ARGS(&alloc))) ||
        FAILED(gCtx.device->CreateCommandList(0, D3D12_COMMAND_LIST_TYPE_DIRECT,
            alloc.Get(), nullptr, IID_PPV_ARGS(&list)))) {
        destroyQueryPool(pool); err = "getTimestampNow: create command list failed"; return 0;
    }
    D3D12_HEAP_PROPERTIES heap{};
    heap.Type = D3D12_HEAP_TYPE_READBACK;
    D3D12_RESOURCE_DESC desc{};
    desc.Dimension = D3D12_RESOURCE_DIMENSION_BUFFER;
    desc.Width = sizeof(long long);
    desc.Height = 1;
    desc.DepthOrArraySize = 1;
    desc.MipLevels = 1;
    desc.SampleDesc.Count = 1;
    desc.Layout = D3D12_TEXTURE_LAYOUT_ROW_MAJOR;
    ComPtr<ID3D12Resource> readback;
    if (FAILED(gCtx.device->CreateCommittedResource(&heap, D3D12_HEAP_FLAG_NONE,
            &desc, D3D12_RESOURCE_STATE_COPY_DEST, nullptr, IID_PPV_ARGS(&readback)))) {
        destroyQueryPool(pool); err = "getTimestampNow: readback alloc failed"; return 0;
    }
    list->EndQuery(pool->heap.Get(), D3D12_QUERY_TYPE_TIMESTAMP, 0);
    list->ResolveQueryData(pool->heap.Get(), D3D12_QUERY_TYPE_TIMESTAMP, 0, 1,
        readback.Get(), 0);
    list->Close();
    if (!flushAndWait(list.Get(), err)) { destroyQueryPool(pool); return 0; }
    long long ts = 0;
    void* p = nullptr;
    readback->Map(0, nullptr, &p);
    memcpy(&ts, p, sizeof(ts));
    readback->Unmap(0, nullptr);
    destroyQueryPool(pool);
    return ts;
}

// ---------------------------------------------------------------------------
// 命令录制（P3）：copy / clear / render pass / timestamp
// ---------------------------------------------------------------------------

bool copyBufferToBuffer(CommandContext* ctx, Dx12Object* src, long long srcOffset,
    Dx12Object* dst, long long dstOffset, long long size, std::string& err) {
    if (!ctx || !ctx->listOpen) { err = "copyBufferToBuffer: no open command list"; return false; }
    if (!src || !dst || src->kind != Dx12Object::Kind::Buffer ||
        dst->kind != Dx12Object::Kind::Buffer) {
        err = "copyBufferToBuffer: invalid buffer handle"; return false;
    }
    if (srcOffset < 0 || dstOffset < 0 || size < 0 ||
        srcOffset + size > src->size || dstOffset + size > dst->size) {
        err = "copyBufferToBuffer: range out of bounds"; return false;
    }
    // P56：移除 P6/P23 遗留的两段 UPLOAD 源诊断（每次拷贝都 Map + 扫描/格式化 + Unmap）。
    // 它们不受日志级别保护、在 Release 中依然无条件执行，而顶点/UBO 上传正是每帧高频
    // 路径（StagedVertexBuffer / GlobalSettingsUniform / UberGpuBuffer），曾把 dx12CopyBuffer
    // 抬到 P53 热点约 12%。语义不变：CopyBufferRegion 本就不改写源数据。
    transitionBufferTo(ctx, src, D3D12_RESOURCE_STATE_COPY_SOURCE);
    transitionBufferTo(ctx, dst, D3D12_RESOURCE_STATE_COPY_DEST);
    ctx->commandList->CopyBufferRegion(dst->resource.Get(), (UINT64)dstOffset,
        src->resource.Get(), (UINT64)srcOffset, (UINT64)size);
    // DEFAULT（显存）缓冲不能在拷贝后停在 COPY_DEST：体素顶点/索引缓冲搬到
    // DEFAULT 堆后，下一帧 IASetVertexBuffers/Draw 会以 COPY_DEST 状态读取，
    // 表现为黑屏/丢面。UPLOAD 源不需要额外处理，这里只回切 DEFAULT 目标。
    if (dst->heapType == D3D12_HEAP_TYPE_DEFAULT) {
        transitionBufferTo(ctx, dst, D3D12_RESOURCE_STATE_GENERIC_READ);
    }
    return true;
}

// 构建绑定到指定 mip slice 的 RTV 描述符。原实现用 nullptr desc → 恒绑 mip0，
// 官方 TextureAtlas 图集上传对每个 mipViews[level] 发起 render pass（逐级写入
// mip1..N），mip0 以外的层级从未被写入 → 远处/大 LOD 采样到未初始化内容
// （黑色远区块 / 个别方块呈 4px 粗颗粒模糊）。2D array / cubemap 保持整 array
// 语义（与 nullptr desc 一致），仅修正 mip slice。
static D3D12_RENDER_TARGET_VIEW_DESC makeRtvDesc(Dx12Object* tex, int mip) {
    D3D12_RENDER_TARGET_VIEW_DESC d{};
    d.Format = tex->dxgiFormat;
    auto rd = tex->resource->GetDesc();
    int mips = (int)rd.MipLevels;
    UINT mipU = (UINT)std::max(0, std::min(mip, mips - 1));
    if (rd.Dimension == D3D12_RESOURCE_DIMENSION_TEXTURE2D && rd.DepthOrArraySize > 1) {
        d.ViewDimension = D3D12_RTV_DIMENSION_TEXTURE2DARRAY;
        d.Texture2DArray.MipSlice = mipU;
        d.Texture2DArray.FirstArraySlice = 0;
        d.Texture2DArray.ArraySize = rd.DepthOrArraySize;
        d.Texture2DArray.PlaneSlice = 0;
    } else {
        d.ViewDimension = D3D12_RTV_DIMENSION_TEXTURE2D;
        d.Texture2D.MipSlice = mipU;
        d.Texture2D.PlaneSlice = 0;
    }
    return d;
}

// 构建绑定到指定 mip slice 的 DSV 描述符（用途同 makeRtvDesc）。
static D3D12_DEPTH_STENCIL_VIEW_DESC makeDsvDesc(Dx12Object* tex, int mip) {
    D3D12_DEPTH_STENCIL_VIEW_DESC d{};
    d.Format = tex->dxgiFormat;
    auto rd = tex->resource->GetDesc();
    int mips = (int)rd.MipLevels;
    UINT mipU = (UINT)std::max(0, std::min(mip, mips - 1));
    if (rd.Dimension == D3D12_RESOURCE_DIMENSION_TEXTURE2D && rd.DepthOrArraySize > 1) {
        d.ViewDimension = D3D12_DSV_DIMENSION_TEXTURE2DARRAY;
        d.Texture2DArray.MipSlice = mipU;
        d.Texture2DArray.FirstArraySlice = 0;
        d.Texture2DArray.ArraySize = rd.DepthOrArraySize;
    } else {
        d.ViewDimension = D3D12_DSV_DIMENSION_TEXTURE2D;
        d.Texture2D.MipSlice = mipU;
    }
    return d;
}

// P64：取（或创建）(资源, mip) 对应的帧级瞬态 RTV。同一命令列表内复用同一 CPU 句柄，
// 免去重复的 CreateRenderTargetView 驱动调用。句柄有效性由 beginCommandList 中
// gNextFrameRtv 清零 + rtvCache.clear() 同步保证（两者必须同点发生）。
static bool frameRtvFor(CommandContext* ctx, Dx12Object* tex, int mip,
    D3D12_CPU_DESCRIPTOR_HANDLE& out, std::string& err) {
    RtvDsvKey key{ tex->resource.Get(), (UINT)mip };
    auto it = ctx->rtvCache.find(key);
    if (it != ctx->rtvCache.end()) { out = it->second; return true; }
    if (gNextFrameRtv >= kFrameRtvHeapSize) {
        err = "frameRtvFor: frame rtv heap exhausted";
        return false;
    }
    D3D12_CPU_DESCRIPTOR_HANDLE cpu = gCtx.frameRtvHeap->GetCPUDescriptorHandleForHeapStart();
    cpu.ptr += (SIZE_T)gNextFrameRtv * gCtx.rtvInc;
    ++gNextFrameRtv;
    D3D12_RENDER_TARGET_VIEW_DESC desc = makeRtvDesc(tex, mip);
    gCtx.device->CreateRenderTargetView(tex->resource.Get(), &desc, cpu);
    ctx->rtvCache.emplace(key, cpu);
    out = cpu;
    return true;
}

// P64：DSV 版（语义同上，句柄来自 dsvHeap）。
static bool frameDsvFor(CommandContext* ctx, Dx12Object* tex, int mip,
    D3D12_CPU_DESCRIPTOR_HANDLE& out, std::string& err) {
    RtvDsvKey key{ tex->resource.Get(), (UINT)mip };
    auto it = ctx->dsvCache.find(key);
    if (it != ctx->dsvCache.end()) { out = it->second; return true; }
    if (gNextDsv >= kDsvHeapSize) {
        err = "frameDsvFor: dsv heap exhausted";
        return false;
    }
    D3D12_CPU_DESCRIPTOR_HANDLE cpu = gCtx.dsvHeap->GetCPUDescriptorHandleForHeapStart();
    cpu.ptr += (SIZE_T)gNextDsv * gCtx.dsvInc;
    ++gNextDsv;
    D3D12_DEPTH_STENCIL_VIEW_DESC desc = makeDsvDesc(tex, mip);
    gCtx.device->CreateDepthStencilView(tex->resource.Get(), &desc, cpu);
    ctx->dsvCache.emplace(key, cpu);
    out = cpu;
    return true;
}

bool clearColorTexture(CommandContext* ctx, Dx12Object* tex,
    float r, float g, float b, float a, std::string& err) {
    if (!ctx || !ctx->listOpen) { err = "clearColorTexture: no open command list"; return false; }
    if (!tex || tex->kind != Dx12Object::Kind::Texture) {
        err = "clearColorTexture: invalid texture"; return false;
    }
    if (!(tex->usage & 8)) {  // RENDER_ATTACHMENT
        err = "clearColorTexture: texture lacks RENDER_ATTACHMENT"; return false;
    }
    // P24：帧级瞬态 RTV（frameRtvHeap），每帧从 0 复用，不与 backbuffer RTV 冲突。
    // P64：同一命令列表内 (资源, mip=0) 的 RTV 走缓存，只创建一次。
    D3D12_CPU_DESCRIPTOR_HANDLE cpu{};
    if (!frameRtvFor(ctx, tex, 0, cpu, err)) return false;
    transitionTextureTo(ctx, tex, D3D12_RESOURCE_STATE_RENDER_TARGET);
    const float color[4] = { r, g, b, a };
    ctx->commandList->ClearRenderTargetView(cpu, color, 0, nullptr);
    // P64：不再回切 COMMON。若随后 beginRenderPass 以同一纹理为附件，可省去
    // COMMON→RENDER_TARGET 的重复 barrier；否则由 endCommandList 的收尾循环统一
    // 回切（该循环已覆盖 RENDER_TARGET/DEPTH_WRITE 等非提升状态）。
    return true;
}

bool clearDepthTexture(CommandContext* ctx, Dx12Object* tex, double depth,
    std::string& err) {
    if (!ctx || !ctx->listOpen) { err = "clearDepthTexture: no open command list"; return false; }
    if (!tex || tex->kind != Dx12Object::Kind::Texture) {
        err = "clearDepthTexture: invalid texture"; return false;
    }
    D3D12_CPU_DESCRIPTOR_HANDLE cpu{};
    if (!frameDsvFor(ctx, tex, 0, cpu, err)) return false;
    transitionTextureTo(ctx, tex, D3D12_RESOURCE_STATE_DEPTH_WRITE);
    ctx->commandList->ClearDepthStencilView(cpu,
        D3D12_CLEAR_FLAG_DEPTH | D3D12_CLEAR_FLAG_STENCIL, (FLOAT)depth, 0, 0, nullptr);
    // P64：不再回切 COMMON（同 clearColorTexture：后续 beginRenderPass 复用 DEPTH_WRITE，
    // 彻底未用的由 endCommandList 收尾回切）。
    return true;
}

bool clearColorTextureRegion(CommandContext* ctx, Dx12Object* tex,
    float r, float g, float b, float a, int x, int y, int w, int h,
    std::string& err) {
    if (!ctx || !ctx->listOpen) { err = "clearColorTextureRegion: no open command list"; return false; }
    if (!tex || tex->kind != Dx12Object::Kind::Texture) {
        err = "clearColorTextureRegion: invalid texture"; return false;
    }
    if (!(tex->usage & 8)) {  // RENDER_ATTACHMENT
        err = "clearColorTextureRegion: texture lacks RENDER_ATTACHMENT"; return false;
    }
    if (w <= 0 || h <= 0) return true;  // 空区域：无事可做
    D3D12_CPU_DESCRIPTOR_HANDLE cpu{};
    if (!frameRtvFor(ctx, tex, 0, cpu, err)) return false;
    transitionTextureTo(ctx, tex, D3D12_RESOURCE_STATE_RENDER_TARGET);
    const float color[4] = { r, g, b, a };
    D3D12_RECT rc{ x, y, x + w, y + h };
    ctx->commandList->ClearRenderTargetView(cpu, color, 1, &rc);
    // P64：不回切 COMMON（与 clearColorTexture 一致，交由 endCommandList 收尾）。
    return true;
}

bool clearDepthTextureRegion(CommandContext* ctx, Dx12Object* tex, double depth,
    int x, int y, int w, int h, std::string& err) {
    if (!ctx || !ctx->listOpen) { err = "clearDepthTextureRegion: no open command list"; return false; }
    if (!tex || tex->kind != Dx12Object::Kind::Texture) {
        err = "clearDepthTextureRegion: invalid texture"; return false;
    }
    if (w <= 0 || h <= 0) return true;  // 空区域：无事可做
    D3D12_CPU_DESCRIPTOR_HANDLE cpu{};
    if (!frameDsvFor(ctx, tex, 0, cpu, err)) return false;
    transitionTextureTo(ctx, tex, D3D12_RESOURCE_STATE_DEPTH_WRITE);
    D3D12_RECT rc{ x, y, x + w, y + h };
    ctx->commandList->ClearDepthStencilView(cpu,
        D3D12_CLEAR_FLAG_DEPTH | D3D12_CLEAR_FLAG_STENCIL, (FLOAT)depth, 0, 1, &rc);
    // P64：不回切 COMMON（与 clearDepthTexture 一致，交由 endCommandList 收尾）。
    return true;
}

static bool isIntegerUavFormat(DXGI_FORMAT fmt) {
    switch (fmt) {
        case DXGI_FORMAT_R8_UINT:
        case DXGI_FORMAT_R8_SINT:
        case DXGI_FORMAT_R8G8_UINT:
        case DXGI_FORMAT_R8G8_SINT:
        case DXGI_FORMAT_R8G8B8A8_UINT:
        case DXGI_FORMAT_R8G8B8A8_SINT:
        case DXGI_FORMAT_R16_UINT:
        case DXGI_FORMAT_R16_SINT:
        case DXGI_FORMAT_R16G16_UINT:
        case DXGI_FORMAT_R16G16_SINT:
        case DXGI_FORMAT_R16G16B16A16_UINT:
        case DXGI_FORMAT_R16G16B16A16_SINT:
        case DXGI_FORMAT_R32_UINT:
        case DXGI_FORMAT_R32_SINT:
        case DXGI_FORMAT_R32G32_UINT:
        case DXGI_FORMAT_R32G32_SINT:
        case DXGI_FORMAT_R32G32B32A32_UINT:
        case DXGI_FORMAT_R32G32B32A32_SINT:
        case DXGI_FORMAT_R10G10B10A2_UINT:
            return true;
        default:
            return false;
    }
}

bool clearUavTexture(CommandContext* ctx, Dx12Object* tex, std::string& err) {
    if (!ctx || !ctx->listOpen) { err = "clearUavTexture: no open command list"; return false; }
    if (!tex || tex->kind != Dx12Object::Kind::Texture || !tex->resource) {
        err = "clearUavTexture: invalid texture"; return false;
    }
    if (!(tex->usage & (32 | 1048576))) {
        err = "clearUavTexture: texture lacks UNORDERED_ACCESS usage"; return false;
    }
    if (!gCtx.drawHeap || !gCtx.drawSamplerHeap || !gCtx.clearUavCpuHeap) {
        err = "clearUavTexture: descriptor heaps not initialized"; return false;
    }
    const D3D12_RESOURCE_DESC rdesc = tex->resource->GetDesc();
    if (!(rdesc.Flags & D3D12_RESOURCE_FLAG_ALLOW_UNORDERED_ACCESS)) {
        err = "clearUavTexture: resource lacks ALLOW_UNORDERED_ACCESS"; return false;
    }
    if (ctx->nextDrawSlot + 1 > syncRingCapacity()) {
        err = "clearUavTexture: draw descriptor heap exhausted (next="
            + std::to_string((long long)ctx->nextDrawSlot)
            + " cap=" + std::to_string((long long)syncRingCapacity())
            + " fence=" + std::to_string((long long)ctx->fenceValue) + ")";
        return false;
    }

    const UINT slot = ctx->drawHeapSlotBase + ctx->nextDrawSlot++;
    D3D12_CPU_DESCRIPTOR_HANDLE gpuCpu = gCtx.drawHeap->GetCPUDescriptorHandleForHeapStart();
    gpuCpu.ptr += (SIZE_T)slot * gCtx.drawInc;
    D3D12_GPU_DESCRIPTOR_HANDLE gpu = gCtx.drawHeap->GetGPUDescriptorHandleForHeapStart();
    gpu.ptr += (UINT64)slot * gCtx.drawInc;
    const D3D12_CPU_DESCRIPTOR_HANDLE cpu =
        gCtx.clearUavCpuHeap->GetCPUDescriptorHandleForHeapStart();

    D3D12_UNORDERED_ACCESS_VIEW_DESC uav{};
    uav.Format = rdesc.Format;
    if (rdesc.Dimension == D3D12_RESOURCE_DIMENSION_TEXTURE3D) {
        uav.ViewDimension = D3D12_UAV_DIMENSION_TEXTURE3D;
        uav.Texture3D.MipSlice = 0;
        uav.Texture3D.FirstWSlice = 0;
        uav.Texture3D.WSize = rdesc.DepthOrArraySize;
    } else if (rdesc.DepthOrArraySize > 1) {
        uav.ViewDimension = D3D12_UAV_DIMENSION_TEXTURE2DARRAY;
        uav.Texture2DArray.MipSlice = 0;
        uav.Texture2DArray.FirstArraySlice = 0;
        uav.Texture2DArray.ArraySize = rdesc.DepthOrArraySize;
        uav.Texture2DArray.PlaneSlice = 0;
    } else {
        uav.ViewDimension = D3D12_UAV_DIMENSION_TEXTURE2D;
        uav.Texture2D.MipSlice = 0;
        uav.Texture2D.PlaneSlice = 0;
    }
    gCtx.device->CreateUnorderedAccessView(tex->resource.Get(), nullptr, &uav, gpuCpu);
    gCtx.device->CreateUnorderedAccessView(tex->resource.Get(), nullptr, &uav, cpu);

    // ClearUnorderedAccessView* reads the GPU descriptor from the currently
    // bound shader-visible heap; make sure the draw heaps are current.
    ID3D12DescriptorHeap* heaps[] = { gCtx.drawHeap.Get(), gCtx.drawSamplerHeap.Get() };
    ctx->commandList->SetDescriptorHeaps(2, heaps);
    transitionTextureTo(ctx, tex, D3D12_RESOURCE_STATE_UNORDERED_ACCESS);
    // ClearUAV is unordered like a UAV write: bracket it with UAV barriers.
    D3D12_RESOURCE_BARRIER uavBarrier{};
    uavBarrier.Type = D3D12_RESOURCE_BARRIER_TYPE_UAV;
    uavBarrier.UAV.pResource = tex->resource.Get();
    ctx->commandList->ResourceBarrier(1, &uavBarrier);
    if (isIntegerUavFormat(rdesc.Format)) {
        const UINT zeros[4] = { 0, 0, 0, 0 };
        ctx->commandList->ClearUnorderedAccessViewUint(
            gpu, cpu, tex->resource.Get(), zeros, 0, nullptr);
    } else {
        const FLOAT zeros[4] = { 0.0f, 0.0f, 0.0f, 0.0f };
        ctx->commandList->ClearUnorderedAccessViewFloat(
            gpu, cpu, tex->resource.Get(), zeros, 0, nullptr);
    }
    ctx->commandList->ResourceBarrier(1, &uavBarrier);
    DBG_LOG_DEBUG("clearUavTexture: tex=%p fmt=%d dim=%d size=%ux%ux%u", (void*)tex,
        (int)rdesc.Format, (int)rdesc.Dimension, rdesc.Width, rdesc.Height,
        rdesc.DepthOrArraySize);
    return true;
}

bool copyBufferToTexture(CommandContext* ctx, Dx12Object* srcBuf, long long srcOffset,
    int srcWidth, int srcHeight, Dx12Object* dstTex, int mip, int layer,
    int dstX, int dstY, int w, int h, std::string& err) {
    if (!ctx || !ctx->listOpen) { err = "copyBufferToTexture: no open command list"; return false; }
    if (!srcBuf || srcBuf->kind != Dx12Object::Kind::Buffer ||
        !dstTex || dstTex->kind != Dx12Object::Kind::Texture) {
        err = "copyBufferToTexture: invalid handle"; return false;
    }
    if (w <= 0 || h <= 0 || srcWidth <= 0 || srcHeight <= 0) {
        err = "copyBufferToTexture: non-positive size"; return false;
    }
    UINT block = blockSizeFor(dstTex->dxgiFormat);
    UINT rowBytes = (UINT)w * block;
    UINT srcRowBytes = (UINT)srcWidth * block;  // 源 buffer 每行实际间距（texel*block）

    // D3D12 要求 footprint RowPitch 为 256 的倍数；Minecraft 的 CPU 侧数据是
    // 紧凑打包的，因此整块 RowPitch 未对齐时逐行拷贝以保证正确。
    constexpr UINT kPitchAlign = D3D12_TEXTURE_DATA_PITCH_ALIGNMENT;
    bool aligned = (srcRowBytes % kPitchAlign) == 0 && srcWidth == w;

    transitionBufferTo(ctx, srcBuf, D3D12_RESOURCE_STATE_COPY_SOURCE);
    transitionTextureTo(ctx, dstTex, D3D12_RESOURCE_STATE_COPY_DEST);

    // 3D 体积纹理的 subresource 只有 mip 一维，切片序号必须作为 dstZ 传入；
    // 2D 数组纹理才把 layer 编进 subresource。
    const bool isVolume =
        dstTex->resource->GetDesc().Dimension == D3D12_RESOURCE_DIMENSION_TEXTURE3D;
    UINT subresource = isVolume
        ? (UINT)mip
        : (UINT)(mip + layer * dstTex->resource->GetDesc().MipLevels);
    UINT dstZ = isVolume ? (UINT)std::max(0, layer) : 0u;
    if (dstTex->usage & 16) {  // CUBEMAP_COMPATIBLE：确认 6 个面是否逐一上传
        DBG_LOG_DEBUG("copyBufferToTexture: CUBE dst=%p mip=%d layer=%d subres=%u srcOff=%lld srcW=%d srcH=%d w=%d h=%d rowBytes=%u aligned=%d",
            (void*)dstTex, mip, layer, subresource, (long long)srcOffset,
            srcWidth, srcHeight, w, h, srcRowBytes, (int)aligned);
    }
    if (aligned) {
        D3D12_TEXTURE_COPY_LOCATION src{};
        src.pResource = srcBuf->resource.Get();
        src.Type = D3D12_TEXTURE_COPY_TYPE_PLACED_FOOTPRINT;
        src.PlacedFootprint.Offset = (UINT64)srcOffset;
        src.PlacedFootprint.Footprint.Format = dstTex->dxgiFormat;
        src.PlacedFootprint.Footprint.Width = (UINT)w;
        src.PlacedFootprint.Footprint.Height = (UINT)h;
        src.PlacedFootprint.Footprint.Depth = 1;
        src.PlacedFootprint.Footprint.RowPitch = srcRowBytes;
        D3D12_TEXTURE_COPY_LOCATION dst{};
        dst.pResource = dstTex->resource.Get();
        dst.Type = D3D12_TEXTURE_COPY_TYPE_SUBRESOURCE_INDEX;
        dst.SubresourceIndex = subresource;
        ctx->commandList->CopyTextureRegion(&dst, dstX, dstY, dstZ, &src, nullptr);
    } else {
        // 逐行拷贝：每行 1 像素高，footprint 行距 = 源行距（可能未 256 对齐，
        // 部分驱动允许；这是紧凑数据上传的常见做法）。
        for (int row = 0; row < h; ++row) {
            D3D12_TEXTURE_COPY_LOCATION src{};
            src.pResource = srcBuf->resource.Get();
            src.Type = D3D12_TEXTURE_COPY_TYPE_PLACED_FOOTPRINT;
            src.PlacedFootprint.Offset = (UINT64)srcOffset + (UINT64)row * srcRowBytes;
            src.PlacedFootprint.Footprint.Format = dstTex->dxgiFormat;
            src.PlacedFootprint.Footprint.Width = (UINT)w;
            src.PlacedFootprint.Footprint.Height = 1;
            src.PlacedFootprint.Footprint.Depth = 1;
            src.PlacedFootprint.Footprint.RowPitch = rowBytes;
            D3D12_TEXTURE_COPY_LOCATION dst{};
            dst.pResource = dstTex->resource.Get();
            dst.Type = D3D12_TEXTURE_COPY_TYPE_SUBRESOURCE_INDEX;
            dst.SubresourceIndex = subresource;
            ctx->commandList->CopyTextureRegion(&dst, dstX, dstY + row, dstZ, &src, nullptr);
        }
    }
    // P11：目标纹理显式回切 COMMON（显式进入的 COPY_DEST 不会随命令列表完成
    // decay；回切后下一 command list 的 Before=COMMON 假设才成立）。
    transitionTextureTo(ctx, dstTex, D3D12_RESOURCE_STATE_COMMON);
    return true;
}

bool copyTextureToBuffer(CommandContext* ctx, Dx12Object* srcTex, int mip, int layer,
    int srcX, int srcY, int w, int h, Dx12Object* dstBuf, long long dstOffset,
    std::string& err) {
    if (!ctx || !ctx->listOpen) { err = "copyTextureToBuffer: no open command list"; return false; }
    if (!srcTex || srcTex->kind != Dx12Object::Kind::Texture ||
        !dstBuf || dstBuf->kind != Dx12Object::Kind::Buffer) {
        err = "copyTextureToBuffer: invalid handle"; return false;
    }
    if (w <= 0 || h <= 0) { err = "copyTextureToBuffer: non-positive size"; return false; }
    UINT block = blockSizeFor(srcTex->dxgiFormat);
    UINT rowBytes = (UINT)w * block;

    transitionTextureTo(ctx, srcTex, D3D12_RESOURCE_STATE_COPY_SOURCE);
    transitionBufferTo(ctx, dstBuf, D3D12_RESOURCE_STATE_COPY_DEST);

    UINT subresource = (UINT)(mip + layer * srcTex->resource->GetDesc().MipLevels);
    // 客户端（Minecraft）按紧凑行距访问读回数据，且读回 buffer 只分配了
    // 紧凑大小（rowBytes*h）。D3D12 要求 footprint RowPitch 为 256 的倍数，
    // 因此行距未对齐时逐行紧凑拷贝（每行 Height=1）。
    constexpr UINT kPitchAlign = D3D12_TEXTURE_DATA_PITCH_ALIGNMENT;
    bool aligned = (rowBytes % kPitchAlign) == 0;
    if (dstOffset + (UINT64)rowBytes * h > (UINT64)dstBuf->size) {
        err = "copyTextureToBuffer: destination buffer too small";
        return false;
    }

    D3D12_TEXTURE_COPY_LOCATION src{};
    src.pResource = srcTex->resource.Get();
    src.Type = D3D12_TEXTURE_COPY_TYPE_SUBRESOURCE_INDEX;
    src.SubresourceIndex = subresource;
    if (aligned) {
        D3D12_TEXTURE_COPY_LOCATION dst{};
        dst.pResource = dstBuf->resource.Get();
        dst.Type = D3D12_TEXTURE_COPY_TYPE_PLACED_FOOTPRINT;
        dst.PlacedFootprint.Offset = (UINT64)dstOffset;
        dst.PlacedFootprint.Footprint.Format = srcTex->dxgiFormat;
        dst.PlacedFootprint.Footprint.Width = (UINT)w;
        dst.PlacedFootprint.Footprint.Height = (UINT)h;
        dst.PlacedFootprint.Footprint.Depth = 1;
        dst.PlacedFootprint.Footprint.RowPitch = rowBytes;
        D3D12_BOX srcBox{ (UINT)srcX, (UINT)srcY, 0, (UINT)(srcX + w), (UINT)(srcY + h), 1 };
        ctx->commandList->CopyTextureRegion(&dst, 0, 0, 0, &src, &srcBox);
    } else {
        // 逐行拷贝：目标 buffer 紧凑布局，RowPitch=rowBytes（每行 1 像素高）。
        // flipY 时把源第 row 行写到 buffer 第 h-1-row 行（GPU 侧完成上下翻转，
        // 避免 CPU 写 D3D12 READBACK heap——该 heap 仅保证 CPU 可读，CPU 写入
        // 会导致截图行错位/花屏）。MC 的截图读回仍按 GL 习惯做一次 Y 翻转，
        // 两者配合得到正向图像。
        for (int row = 0; row < h; ++row) {
            int dstRow = row;
            D3D12_TEXTURE_COPY_LOCATION dst{};
            dst.pResource = dstBuf->resource.Get();
            dst.Type = D3D12_TEXTURE_COPY_TYPE_PLACED_FOOTPRINT;
            dst.PlacedFootprint.Offset = (UINT64)dstOffset + (UINT64)dstRow * rowBytes;
            dst.PlacedFootprint.Footprint.Format = srcTex->dxgiFormat;
            dst.PlacedFootprint.Footprint.Width = (UINT)w;
            dst.PlacedFootprint.Footprint.Height = 1;
            dst.PlacedFootprint.Footprint.Depth = 1;
            dst.PlacedFootprint.Footprint.RowPitch = rowBytes;
            D3D12_BOX srcBox{ (UINT)srcX, (UINT)(srcY + row), 0,
                (UINT)(srcX + w), (UINT)(srcY + row + 1), 1 };
            ctx->commandList->CopyTextureRegion(&dst, 0, 0, 0, &src, &srcBox);
        }
    }
    // P11：源纹理显式回切 COMMON（显式进入的 COPY_SOURCE 不会随命令列表完成
    // decay；回切后下一 command list 的 Before=COMMON 假设才成立）。
    transitionTextureTo(ctx, srcTex, D3D12_RESOURCE_STATE_COMMON);
    return true;
}

bool copyTextureToTexture(CommandContext* ctx, Dx12Object* srcTex, Dx12Object* dstTex,
    int mip, int layer, int srcX, int srcY, int dstX, int dstY, int w, int h,
    std::string& err) {
    if (!ctx || !ctx->listOpen) { err = "copyTextureToTexture: no open command list"; return false; }
    if (!srcTex || srcTex->kind != Dx12Object::Kind::Texture ||
        !dstTex || dstTex->kind != Dx12Object::Kind::Texture) {
        err = "copyTextureToTexture: invalid handle"; return false;
    }
    if (w <= 0 || h <= 0) { err = "copyTextureToTexture: non-positive size"; return false; }
    if (srcTex->dxgiFormat != dstTex->dxgiFormat) {
        err = "copyTextureToTexture: format mismatch"; return false;
    }
    transitionTextureTo(ctx, srcTex, D3D12_RESOURCE_STATE_COPY_SOURCE);
    transitionTextureTo(ctx, dstTex, D3D12_RESOURCE_STATE_COPY_DEST);

    UINT srcSub = (UINT)(mip + layer * srcTex->resource->GetDesc().MipLevels);
    UINT dstSub = (UINT)(mip + layer * dstTex->resource->GetDesc().MipLevels);
    D3D12_TEXTURE_COPY_LOCATION src{};
    src.pResource = srcTex->resource.Get();
    src.Type = D3D12_TEXTURE_COPY_TYPE_SUBRESOURCE_INDEX;
    src.SubresourceIndex = srcSub;
    D3D12_TEXTURE_COPY_LOCATION dst{};
    dst.pResource = dstTex->resource.Get();
    dst.Type = D3D12_TEXTURE_COPY_TYPE_SUBRESOURCE_INDEX;
    dst.SubresourceIndex = dstSub;
    D3D12_BOX srcBox{ (UINT)srcX, (UINT)srcY, 0, (UINT)(srcX + w), (UINT)(srcY + h), 1 };
    ctx->commandList->CopyTextureRegion(&dst, dstX, dstY, 0, &src, &srcBox);
    // P11：src/dst 显式回切 COMMON（显式进入的 COPY_SOURCE/COPY_DEST 不会随
    // 命令列表完成 decay；回切后下一 command list 的 Before=COMMON 假设才成立）。
    transitionTextureTo(ctx, srcTex, D3D12_RESOURCE_STATE_COMMON);
    transitionTextureTo(ctx, dstTex, D3D12_RESOURCE_STATE_COMMON);
    return true;
}

bool beginRenderPass(CommandContext* ctx, Dx12Object* const* colorViews,
    int colorCount, const int* colorMips, const int* colorClearFlags,
    const float* clearColors,
    Dx12Object* depthView, int depthMip, int depthClearFlag, double depthClearValue,
    int x, int y, int w, int h, std::string& err) {
    if (!ctx || !ctx->listOpen) { err = "beginRenderPass: no open command list"; return false; }
    if (ctx->inRenderPass) { err = "beginRenderPass: render pass already open"; return false; }
    if (colorCount < 0) { err = "beginRenderPass: negative color count"; return false; }

    // P11：本 pass 的附件在 endRenderPass 时需显式回切 COMMON（见 endRenderPass），
    // 先清空上次记录（防御：上次 pass 未正常 end）。
    ctx->activeColorTargets.clear();
    ctx->activeColorTargetsTouched.clear();
    ctx->activeDepthTarget = nullptr;

    std::vector<D3D12_CPU_DESCRIPTOR_HANDLE> rtvs;
    rtvs.reserve((size_t)colorCount);
    for (int i = 0; i < colorCount; ++i) {
        Dx12Object* tex = colorViews[i];
        if (!tex) continue;  // withUnusedColorAttachment 占位
        if (tex->kind != Dx12Object::Kind::Texture || !(tex->usage & 8)) {
            err = "beginRenderPass: invalid color attachment (needs RENDER_ATTACHMENT)"; return false;
        }
        // P24：帧级瞬态 RTV（frameRtvHeap），每帧从 0 复用，不与 backbuffer RTV
        // 冲突。此前共用 rtvHeap + gNextRtv 导致每帧覆盖 surface 的 backbuffer RTV，
        // blit 的 OMSetRenderTargets 绑到颜色纹理 → 资源状态 0xC0 错误 → 黑屏。
        // P3b fix：RTV 绑定 view 的真实 mip slice（官方对每个 mipViews[level]
        // 发起 render pass 逐级写入图集 mip1..N）。P64：(资源, mip) 走缓存。
        int mip = colorMips ? colorMips[i] : 0;
        D3D12_CPU_DESCRIPTOR_HANDLE cpu{};
        if (!frameRtvFor(ctx, tex, mip, cpu, err)) return false;
        rtvs.push_back(cpu);
        ctx->activeColorTargets.push_back(tex);
        // P27：beginRenderPass 加载期可调用数千次，逐条 dbgLog 写文件拖死主线程，
        // 降级为 DBG_LOG_DEBUG（DX12_LOG_VERBOSE=1 才输出）。
        DBG_LOG_DEBUG("beginRenderPass color[%d] tex=%p rtv=%p mip=%d dims=%ux%u fmt=%d",
            i, (void*)tex, (void*)cpu.ptr, mip, (UINT)tex->resource->GetDesc().Width,
            (UINT)tex->resource->GetDesc().Height, (int)tex->dxgiFormat);
        transitionTextureTo(ctx, tex, D3D12_RESOURCE_STATE_RENDER_TARGET);
        if (colorClearFlags && colorClearFlags[i] && clearColors) {
            const float* c = clearColors + i * 4;
            // 仅清理 RenderArea 子区域（与 Vulkan loadOp CLEAR 的 renderArea 语义一致）。
            // 关键场景：GuiItemAtlas 对 STALE 槽位用带 clear 的 render pass 重绘；
            // 若此处清整张图集，会把其它已缓存的物品图标全部抹掉，滚动列表时物品消失。
            if (x >= 0 && y >= 0 && w > 0 && h > 0) {
                D3D12_RECT clearRect{ (LONG)x, (LONG)y, (LONG)(x + w), (LONG)(y + h) };
                ctx->commandList->ClearRenderTargetView(cpu, c, 1, &clearRect);
            } else {
                ctx->commandList->ClearRenderTargetView(cpu, c, 0, nullptr);
            }
            // P6 诊断：每 60 帧打印一次 clear 颜色（确认画面底色=clear 值）。
            static int rpDbg = 0;
            if ((++rpDbg % 60) == 1) {
                dbgLogDebug("beginRenderPass clear[%d] = (%.3f, %.3f, %.3f, %.3f) area=%d,%d %dx%d",
                    i, (double)c[0], (double)c[1], (double)c[2], (double)c[3], x, y, w, h);
            }
        }
    }

    D3D12_CPU_DESCRIPTOR_HANDLE dsv{};
    bool hasDsv = false;
    if (depthView) {
        if (depthView->kind != Dx12Object::Kind::Texture) {
            err = "beginRenderPass: invalid depth attachment"; return false;
        }
        // P3b fix：DSV 绑定真实 mip slice（默认 0，语义不变）。P64：(资源, mip) 走缓存。
        if (!frameDsvFor(ctx, depthView, depthMip, dsv, err)) return false;
        hasDsv = true;
        ctx->activeDepthTarget = depthView;
        transitionTextureTo(ctx, depthView, D3D12_RESOURCE_STATE_DEPTH_WRITE);
        // reverse-Z 修复：Minecraft 26.x 使用反向深度（depthFunc=GREATER_EQUAL），
        // 深度 clear 值为 0.0（远平面）。vanilla 在创建主渲染 pass 前已通过
        // clearDepthTexture(..., 0.0) pre-clear（同一 command encoder，顺序有保证），
        // 主 pass 的 depth attachment clearValue 为 empty → depthClearFlag=0（LOAD）。
        // 原 P21 在 LOAD 时无条件回退 clear=1.0，覆盖了 pre-clear 的 0.0，导致
        // GREATER_EQUAL 深度测试丢弃几乎所有片元 → 全黑屏。
        // 正确行为：LOAD 不 clear（保持 pre-clear 值），仅显式 CLEAR 时 clear。
        if (depthClearFlag) {
            if (x >= 0 && y >= 0 && w > 0 && h > 0) {
                D3D12_RECT clearRect{ (LONG)x, (LONG)y, (LONG)(x + w), (LONG)(y + h) };
                ctx->commandList->ClearDepthStencilView(dsv,
                    D3D12_CLEAR_FLAG_DEPTH | D3D12_CLEAR_FLAG_STENCIL,
                    (FLOAT)depthClearValue, 0, 1, &clearRect);
            } else {
                ctx->commandList->ClearDepthStencilView(dsv,
                    D3D12_CLEAR_FLAG_DEPTH | D3D12_CLEAR_FLAG_STENCIL,
                    (FLOAT)depthClearValue, 0, 0, nullptr);
            }
            // P27：降级（数千次 pass 调用 × 高频写文件）。
            DBG_LOG_DEBUG("beginRenderPass depth clear=explicit val=%.3f area=%d,%d %dx%d",
                (FLOAT)depthClearValue, x, y, w, h);
        } else {
            DBG_LOG_DEBUG("beginRenderPass depth load (no clear)");
        }
    }

    ctx->commandList->OMSetRenderTargets((UINT)rtvs.size(),
        rtvs.empty() ? nullptr : rtvs.data(), false, hasDsv ? &dsv : nullptr);
    // viewport 始终覆盖整张附件纹理；RenderArea 只作为裁剪区域。
    // 之前把 viewport 设为 RenderArea 子矩形，GuiItemAtlas 的槽位 pass
    // 会把按整张图集投影的物品再压进 32x32 子区域 → 物品图标空白。
    // viewport 尺寸必须跟随 attachment 的真实 mip slice（TextureAtlas 会对
    // mipViews[level] 逐级发起 render pass 写入图集 mip；用 mip0 尺寸做 viewport
    // 会把 mip1+ 只渲染到错误子区域，导致方块贴图/图标采样串图、出现蓝块）。
    UINT targetW = 0, targetH = 0;
    for (int i = 0; i < colorCount; ++i) {
        if (colorViews[i] && colorViews[i]->resource) {
            auto rd = colorViews[i]->resource->GetDesc();
            int mip = colorMips ? colorMips[i] : 0;
            if (mip < 0) mip = 0;
            targetW = std::max(1u, (UINT)rd.Width >> mip);
            targetH = std::max(1u, (UINT)rd.Height >> mip);
            break;
        }
    }
    if ((targetW == 0 || targetH == 0) && depthView && depthView->resource) {
        auto rd = depthView->resource->GetDesc();
        int mip = depthMip < 0 ? 0 : depthMip;
        targetW = std::max(1u, (UINT)rd.Width >> mip);
        targetH = std::max(1u, (UINT)rd.Height >> mip);
    }
    if (targetW == 0) targetW = (UINT)std::max(1, w);
    if (targetH == 0) targetH = (UINT)std::max(1, h);
    D3D12_VIEWPORT vp{ 0.0f, 0.0f, (FLOAT)targetW, (FLOAT)targetH, 0.0f, 1.0f };
    ctx->commandList->RSSetViewports(1, &vp);
    D3D12_RECT scissor{ x, y, x + w, y + h };
    ctx->commandList->RSSetScissorRects(1, &scissor);
    ctx->inRenderPass = 1;
    // P6 诊断：确认渲染 pass 绑定的附件（blit 源纹理应出现在 color[0]）。
    // P27：降级为 DBG_LOG_DEBUG（数千次 pass 调用 × 高频写文件拖死主线程）。
    DBG_LOG_DEBUG("beginRenderPass: ctx=%p colorCount=%d area=%d,%d %dx%d depth=%s",
        (void*)ctx, colorCount, x, y, w, h, depthView ? "yes" : "no");
    for (int i = 0; i < colorCount; ++i) {
        if (colorViews[i]) {
            auto* tex = colorViews[i];
            auto desc = tex->resource->GetDesc();
            const float* cc = clearColors ? (clearColors + i * 4) : nullptr;
            DBG_LOG_DEBUG("beginRenderPass color[%d] tex=%p dims=%ux%u fmt=%d clear=(%.3f,%.3f,%.3f,%.3f)",
                i, (void*)tex, (UINT)desc.Width, (UINT)desc.Height,
                (int)tex->dxgiFormat,
                cc ? (double)cc[0] : 0.0, cc ? (double)cc[1] : 0.0,
                cc ? (double)cc[2] : 0.0, cc ? (double)cc[3] : 0.0);
            // BUG-01 fix：diag loop 只打印日志，不再重复 push_back（主循环 L1701 已添加）。
        }
    }
    return true;
}

bool endRenderPass(CommandContext* ctx, std::string& err) {
    if (!ctx) { err = "endRenderPass: null ctx"; return false; }
    if (!ctx->inRenderPass) return true;  // 幂等
    DBG_LOG_DEBUG("endRenderPass: ctx=%p", (void*)ctx);
    // P11 修复：附件必须显式回切 COMMON。D3D12 的 RENDER_TARGET/DEPTH_WRITE 属
    // "非可提升状态"，命令列表执行完成时【不会】隐式 decay 回 COMMON（只有
    // COPY_SOURCE/COPY_DEST/UAV 等可提升状态才会）。若此处不显式回切，下一
    // command list 的 beginRenderPass/blit 会按 COMMON 写 barrier 的 Before 状态，
    // 与资源实际状态错配 → 每帧验证 ERROR（"Before state ... does not match"）→
    // GPU 状态错乱 → TDR 冻结（游戏挂死，启动器同 GPU 渲染也卡死）。
    // transitionTextureTo 按本 list 已跟踪状态回切（进入时为 RENDER_TARGET/
    // DEPTH_WRITE），from==to 时自动跳过，幂等。
    for (Dx12Object* tex : ctx->activeColorTargets) {
        if (tex) transitionTextureTo(ctx, tex, D3D12_RESOURCE_STATE_COMMON);
    }
    if (ctx->activeDepthTarget) {
        transitionTextureTo(ctx, ctx->activeDepthTarget, D3D12_RESOURCE_STATE_COMMON);
    }
    // P6 诊断：记录 endRenderPass 前绑定的颜色附件，便于确认渲染目标正确性。
    // P27：降级为 DBG_LOG_DEBUG（数千次 pass 调用 × 高频写文件拖死主线程）。
    if (ctx->activeColorTargets.size() > 0) {
        for (Dx12Object* tex : ctx->activeColorTargets) {
            if (tex && tex->resource) {
                auto desc = tex->resource->GetDesc();
                DBG_LOG_DEBUG("endRenderPass colorAttach tex=%p dims=%ux%u fmt=%d touched=%d",
                    (void*)tex, (UINT)desc.Width, (UINT)desc.Height,
                    (int)tex->dxgiFormat,
                    (int)std::distance(ctx->activeColorTargets.begin(),
                        std::find(ctx->activeColorTargets.begin(), ctx->activeColorTargets.end(), tex)));
            }
        }
    }
    ctx->activeColorTargets.clear();
    ctx->activeColorTargetsTouched.clear();
    ctx->activeDepthTarget = nullptr;
    ctx->inRenderPass = 0;
    return true;
}

// ---------------------------------------------------------------------------
// Timestamp query pool（P3）
// ---------------------------------------------------------------------------

QueryPool* createQueryPool(int size, std::string& err) {
    if (!ensureDevice(err)) return nullptr;
    if (size <= 0) { err = "createQueryPool: size must be positive"; return nullptr; }
    D3D12_QUERY_HEAP_DESC desc{};
    desc.Type = D3D12_QUERY_HEAP_TYPE_TIMESTAMP;
    desc.Count = (UINT)size;
    auto pool = std::make_unique<QueryPool>();
    if (FAILED(gCtx.device->CreateQueryHeap(&desc, IID_PPV_ARGS(&pool->heap)))) {
        err = "createQueryPool: CreateQueryHeap failed"; return nullptr;
    }
    pool->size = size;
    return pool.release();
}

void destroyQueryPool(QueryPool* pool) {
    delete pool;
}

bool writeTimestampToPool(CommandContext* ctx, QueryPool* pool, int index,
    std::string& err) {
    if (!ctx || !ctx->listOpen) { err = "writeTimestampToPool: no open command list"; return false; }
    if (!pool || index < 0 || index >= pool->size) {
        err = "writeTimestampToPool: invalid index"; return false;
    }
    ctx->commandList->EndQuery(pool->heap.Get(), D3D12_QUERY_TYPE_TIMESTAMP, (UINT)index);
    return true;
}

bool readQueryValue(QueryPool* pool, int index, long long& out, std::string& err) {
    return readQueryValues(pool, index, 1, &out, err);
}

bool readQueryValues(QueryPool* pool, int start, int count, long long* out,
    std::string& err) {
    return resolveQuery(pool, start, count, out, err);
}

unsigned long long getTimestampFrequency() {
    return gCtx.timestampFrequency;
}

// ---------------------------------------------------------------------------
// P4: 图形管线（D3DCompile + root signature + 双 PSO）
// ---------------------------------------------------------------------------

namespace {

// MC BlendFactor ordinal -> D3D12_BLEND（枚举声明顺序）
D3D12_BLEND toD3d12BlendFactor(uint8_t f) {
    switch (f) {
        case 0: return D3D12_BLEND_BLEND_FACTOR;      // CONSTANT_ALPHA
        case 1: return D3D12_BLEND_BLEND_FACTOR;      // CONSTANT_COLOR
        case 2: return D3D12_BLEND_DEST_ALPHA;        // DST_ALPHA
        case 3: return D3D12_BLEND_DEST_COLOR;        // DST_COLOR
        case 4: return D3D12_BLEND_ONE;               // ONE
        case 5: return D3D12_BLEND_INV_BLEND_FACTOR;  // ONE_MINUS_CONSTANT_ALPHA
        case 6: return D3D12_BLEND_INV_BLEND_FACTOR;  // ONE_MINUS_CONSTANT_COLOR
        case 7: return D3D12_BLEND_INV_DEST_ALPHA;    // ONE_MINUS_DST_ALPHA
        case 8: return D3D12_BLEND_INV_DEST_COLOR;    // ONE_MINUS_DST_COLOR
        case 9: return D3D12_BLEND_INV_SRC_ALPHA;     // ONE_MINUS_SRC_ALPHA
        case 10: return D3D12_BLEND_INV_SRC_COLOR;    // ONE_MINUS_SRC_COLOR
        case 11: return D3D12_BLEND_SRC_ALPHA;        // SRC_ALPHA
        case 12: return D3D12_BLEND_SRC_ALPHA_SAT;    // SRC_ALPHA_SATURATE
        case 13: return D3D12_BLEND_SRC_COLOR;        // SRC_COLOR
        case 14: return D3D12_BLEND_ZERO;             // ZERO
        default: return D3D12_BLEND_ONE;
    }
}

// MC BlendOp ordinal -> D3D12_BLEND_OP
D3D12_BLEND_OP toD3d12BlendOp(uint8_t op) {
    switch (op) {
        case 0: return D3D12_BLEND_OP_ADD;            // ADD
        case 1: return D3D12_BLEND_OP_SUBTRACT;       // SUBTRACT
        case 2: return D3D12_BLEND_OP_REV_SUBTRACT;   // REVERSE_SUBTRACT
        case 3: return D3D12_BLEND_OP_MIN;            // MIN
        case 4: return D3D12_BLEND_OP_MAX;            // MAX
        default: return D3D12_BLEND_OP_ADD;
    }
}

// MC CompareOp ordinal -> D3D12_COMPARISON_FUNC
D3D12_COMPARISON_FUNC toD3d12Compare(uint8_t c) {
    switch (c) {
        case 0: return D3D12_COMPARISON_FUNC_ALWAYS;         // ALWAYS_PASS
        case 1: return D3D12_COMPARISON_FUNC_LESS;           // LESS_THAN
        case 2: return D3D12_COMPARISON_FUNC_LESS_EQUAL;     // LESS_THAN_OR_EQUAL
        case 3: return D3D12_COMPARISON_FUNC_EQUAL;          // EQUAL
        case 4: return D3D12_COMPARISON_FUNC_NOT_EQUAL;      // NOT_EQUAL
        case 5: return D3D12_COMPARISON_FUNC_GREATER_EQUAL;  // GREATER_THAN_OR_EQUAL
        case 6: return D3D12_COMPARISON_FUNC_GREATER;        // GREATER_THAN
        case 7: return D3D12_COMPARISON_FUNC_NEVER;          // NEVER_PASS
        default: return D3D12_COMPARISON_FUNC_ALWAYS;
    }
}

// MC PrimitiveTopology ordinal -> D3D12_PRIMITIVE_TOPOLOGY_TYPE
D3D12_PRIMITIVE_TOPOLOGY_TYPE toTopologyType(int t) {
    switch (t) {
        // RenderPearl LINES (0) is MC's screen-space line shader: each line is
        // expanded into a quad and drawn with generated triangle-list indices
        // (official Vulkan maps it to VK_TRIANGLE_LIST as well).
        case 0: return D3D12_PRIMITIVE_TOPOLOGY_TYPE_TRIANGLE;              // LINES (quad-expanded triangles)
        case 1: case 2: return D3D12_PRIMITIVE_TOPOLOGY_TYPE_LINE;          // DEBUG_LINES/DEBUG_LINE_STRIP
        case 3: return D3D12_PRIMITIVE_TOPOLOGY_TYPE_POINT;                 // POINTS
        default: return D3D12_PRIMITIVE_TOPOLOGY_TYPE_TRIANGLE;             // TRIANGLES/STRIP/FAN/QUADS
    }
}

// MC PrimitiveTopology ordinal -> 命令列表级 D3D_PRIMITIVE_TOPOLOGY。
// D3D12 命令列表初始 topology 是 UNDEFINED，任何 draw 前必须 IASetPrimitiveTopology，
// 否则 GPU 丢弃全部图元（纯 clear 色黑屏根因）。QUADS 无原生支持，回退 TRIANGLELIST。
D3D12_PRIMITIVE_TOPOLOGY toPrimitiveTopology(int t) {
    switch (t) {
        // Match official VulkanConst.toVk: LINES is drawn as indexed triangles
        // (the line shader expands quads; RenderSystem supplies quad indices).
        case 0: return D3D_PRIMITIVE_TOPOLOGY_TRIANGLELIST;         // LINES (quad-expanded)
        case 1: return D3D_PRIMITIVE_TOPOLOGY_LINELIST;             // DEBUG_LINES
        case 2: return D3D_PRIMITIVE_TOPOLOGY_LINESTRIP;            // DEBUG_LINE_STRIP
        case 3: return D3D_PRIMITIVE_TOPOLOGY_POINTLIST;            // POINTS
        case 5: return D3D_PRIMITIVE_TOPOLOGY_TRIANGLESTRIP;        // TRIANGLE_STRIP
        case 6: return D3D_PRIMITIVE_TOPOLOGY_TRIANGLEFAN;          // TRIANGLE_FAN
        case 7: return D3D_PRIMITIVE_TOPOLOGY_TRIANGLELIST;         // QUADS
        default: return D3D_PRIMITIVE_TOPOLOGY_TRIANGLELIST;        // TRIANGLES 等
    }
}

// ---------------------------------------------------------------------------
// On-disk shader bytecode cache (DXBC/DXIL) shared with the Java HLSL cache.
// Key = SHA-256(schema + compiler + stage + target + source).  Entry format:
//   char[8] magic "DX12NBC1"; u32le schema=1; u32le len; u8[32] sha256(payload);
//   u8[len] payload.
// Writes go to a temporary file in the cache directory followed by an atomic
// MoveFileExW replace.  Corrupt/truncated files are deleted and recompiled.
// ---------------------------------------------------------------------------
std::mutex gShaderCacheCfgMutex;
std::string gShaderCacheDir;
std::atomic<uint64_t> gShaderCacheHits{0};
std::atomic<uint64_t> gShaderCacheMisses{0};
std::atomic<uint64_t> gShaderCacheWrites{0};
std::atomic<uint64_t> gShaderCacheCorrupt{0};
std::atomic<uint64_t> gShaderCacheErrors{0};
std::atomic<uint64_t> gShaderCacheDedup{0};

std::string currentShaderCacheDir() {
    std::lock_guard<std::mutex> lock(gShaderCacheCfgMutex);
    return gShaderCacheDir;
}

struct Sha256 {
    uint32_t h[8] = {0x6a09e667u, 0xbb67ae85u, 0x3c6ef372u, 0xa54ff53au,
                     0x510e527fu, 0x9b05688cu, 0x1f83d9abu, 0x5be0cd19u};
    uint8_t buf[64]{};
    size_t bufLen = 0;
    uint64_t total = 0;

    static uint32_t rotr(uint32_t x, uint32_t n) { return (x >> n) | (x << (32 - n)); }

    void transform(const uint8_t* block) {
        static const uint32_t k[64] = {
            0x428a2f98u,0x71374491u,0xb5c0fbcfu,0xe9b5dba5u,0x3956c25bu,0x59f111f1u,
            0x923f82a4u,0xab1c5ed5u,0xd807aa98u,0x12835b01u,0x243185beu,0x550c7dc3u,
            0x72be5d74u,0x80deb1feu,0x9bdc06a7u,0xc19bf174u,0xe49b69c1u,0xefbe4786u,
            0x0fc19dc6u,0x240ca1ccu,0x2de92c6fu,0x4a7484aau,0x5cb0a9dcu,0x76f988dau,
            0x983e5152u,0xa831c66du,0xb00327c8u,0xbf597fc7u,0xc6e00bf3u,0xd5a79147u,
            0x06ca6351u,0x14292967u,0x27b70a85u,0x2e1b2138u,0x4d2c6dfcu,0x53380d13u,
            0x650a7354u,0x766a0abbu,0x81c2c92eu,0x92722c85u,0xa2bfe8a1u,0xa81a664bu,
            0xc24b8b70u,0xc76c51a3u,0xd192e819u,0xd6990624u,0xf40e3585u,0x106aa070u,
            0x19a4c116u,0x1e376c08u,0x2748774cu,0x34b0bcb5u,0x391c0cb3u,0x4ed8aa4au,
            0x5b9cca4fu,0x682e6ff3u,0x748f82eeu,0x78a5636fu,0x84c87814u,0x8cc70208u,
            0x90befffau,0xa4506cebu,0xbef9a3f7u,0xc67178f2u};
        uint32_t w[64];
        for (int i = 0; i < 16; ++i) {
            w[i] = (uint32_t)block[i * 4] << 24 | (uint32_t)block[i * 4 + 1] << 16
                 | (uint32_t)block[i * 4 + 2] << 8 | (uint32_t)block[i * 4 + 3];
        }
        for (int i = 16; i < 64; ++i) {
            uint32_t s0 = rotr(w[i - 15], 7) ^ rotr(w[i - 15], 18) ^ (w[i - 15] >> 3);
            uint32_t s1 = rotr(w[i - 2], 17) ^ rotr(w[i - 2], 19) ^ (w[i - 2] >> 10);
            w[i] = w[i - 16] + s0 + w[i - 7] + s1;
        }
        uint32_t a = h[0], b = h[1], c = h[2], d = h[3];
        uint32_t e = h[4], f = h[5], g = h[6], hh = h[7];
        for (int i = 0; i < 64; ++i) {
            uint32_t s1 = rotr(e, 6) ^ rotr(e, 11) ^ rotr(e, 25);
            uint32_t ch = (e & f) ^ (~e & g);
            uint32_t t1 = hh + s1 + ch + k[i] + w[i];
            uint32_t s0 = rotr(a, 2) ^ rotr(a, 13) ^ rotr(a, 22);
            uint32_t maj = (a & b) ^ (a & c) ^ (b & c);
            uint32_t t2 = s0 + maj;
            hh = g; g = f; f = e; e = d + t1;
            d = c; c = b; b = a; a = t1 + t2;
        }
        h[0] += a; h[1] += b; h[2] += c; h[3] += d;
        h[4] += e; h[5] += f; h[6] += g; h[7] += hh;
    }

    void update(const void* data, size_t len) {
        const uint8_t* p = static_cast<const uint8_t*>(data);
        total += len;
        while (len > 0) {
            size_t take = std::min(len, sizeof(buf) - bufLen);
            std::memcpy(buf + bufLen, p, take);
            bufLen += take;
            p += take;
            len -= take;
            if (bufLen == 64) {
                transform(buf);
                bufLen = 0;
            }
        }
    }

    void updateStr(const std::string& s) {
        uint32_t len = (uint32_t)s.size();
        uint8_t le[4] = {(uint8_t)(len & 0xFF), (uint8_t)((len >> 8) & 0xFF),
                         (uint8_t)((len >> 16) & 0xFF), (uint8_t)((len >> 24) & 0xFF)};
        update(le, 4);
        update(s.data(), s.size());
    }

    std::array<uint8_t, 32> finish() {
        uint64_t bits = total * 8;
        uint8_t pad = 0x80;
        update(&pad, 1);
        uint8_t zero = 0;
        while (bufLen != 56) update(&zero, 1);
        uint8_t lenBytes[8];
        for (int i = 0; i < 8; ++i) lenBytes[i] = (uint8_t)(bits >> (56 - i * 8));
        update(lenBytes, 8);
        std::array<uint8_t, 32> out{};
        for (int i = 0; i < 8; ++i) {
            out[i * 4] = (uint8_t)(h[i] >> 24);
            out[i * 4 + 1] = (uint8_t)(h[i] >> 16);
            out[i * 4 + 2] = (uint8_t)(h[i] >> 8);
            out[i * 4 + 3] = (uint8_t)(h[i]);
        }
        return out;
    }
};

std::string bytesToHex(const uint8_t* data, size_t len) {
    static const char* hex = "0123456789abcdef";
    std::string out;
    out.resize(len * 2);
    for (size_t i = 0; i < len; ++i) {
        out[i * 2] = hex[data[i] >> 4];
        out[i * 2 + 1] = hex[data[i] & 0xF];
    }
    return out;
}

std::wstring utf8ToWidePath(const std::string& s) {
    if (s.empty()) return L"";
    int n = MultiByteToWideChar(CP_UTF8, 0, s.c_str(), (int)s.size(), nullptr, 0);
    if (n <= 0) return L"";
    std::wstring out((size_t)n, L'\0');
    MultiByteToWideChar(CP_UTF8, 0, s.c_str(), (int)s.size(), out.data(), n);
    return out;
}

std::string makeNativeBytecodeCacheKey(bool useDxc, const char* stageName,
    const char* target, const std::vector<uint8_t>& src) {
    Sha256 h;
    h.updateStr("dx12-native-bytecode-cache-v1");
    uint8_t flag = useDxc ? 1 : 0;
    h.update(&flag, 1);
    h.updateStr(stageName ? stageName : "");
    h.updateStr(target ? target : "");
    uint32_t len = (uint32_t)src.size();
    uint8_t le[4] = {(uint8_t)(len & 0xFF), (uint8_t)((len >> 8) & 0xFF),
                     (uint8_t)((len >> 16) & 0xFF), (uint8_t)((len >> 24) & 0xFF)};
    h.update(le, 4);
    if (!src.empty()) h.update(src.data(), src.size());
    auto digest = h.finish();
    return bytesToHex(digest.data(), digest.size());
}

static const char kNativeCacheMagic[8] = {'D', 'X', '1', '2', 'N', 'B', 'C', '1'};
static const uint32_t kNativeCacheSchema = 1;

bool readNativeBytecodeCache(const std::string& key, std::vector<uint8_t>& outPayload) {
    std::string dir = currentShaderCacheDir();
    if (dir.empty()) return false;
    namespace fs = std::filesystem;
    fs::path path = fs::path(utf8ToWidePath(dir)) / (L"n_" + utf8ToWidePath(key) + L".bin");
    std::error_code ec;
    if (!fs::is_regular_file(path, ec) || ec) {
        gShaderCacheMisses.fetch_add(1, std::memory_order_relaxed);
        return false;
    }
    auto failCorrupt = [&](bool removeFile) {
        gShaderCacheCorrupt.fetch_add(1, std::memory_order_relaxed);
        gShaderCacheMisses.fetch_add(1, std::memory_order_relaxed);
        if (removeFile) {
            std::error_code re;
            fs::remove(path, re);
        }
        return false;
    };
    uintmax_t size = fs::file_size(path, ec);
    if (ec || size < 8 + 4 + 4 + 32 || size > 64ull * 1024 * 1024) {
        return failCorrupt(!ec);
    }
    std::ifstream in(path, std::ios::binary);
    if (!in) {
        gShaderCacheErrors.fetch_add(1, std::memory_order_relaxed);
        return false;
    }
    std::vector<uint8_t> data((size_t)size);
    in.read(reinterpret_cast<char*>(data.data()), (std::streamsize)data.size());
    if (!in || (size_t)in.gcount() != data.size()) {
        gShaderCacheErrors.fetch_add(1, std::memory_order_relaxed);
        return false;
    }
    if (std::memcmp(data.data(), kNativeCacheMagic, 8) != 0) return failCorrupt(true);
    uint32_t schema = (uint32_t)data[8] | ((uint32_t)data[9] << 8)
        | ((uint32_t)data[10] << 16) | ((uint32_t)data[11] << 24);
    uint32_t payloadLen = (uint32_t)data[12] | ((uint32_t)data[13] << 8)
        | ((uint32_t)data[14] << 16) | ((uint32_t)data[15] << 24);
    if (schema != kNativeCacheSchema || payloadLen > 64u * 1024u * 1024u
        || data.size() != (size_t)16 + 32 + (size_t)payloadLen) {
        return failCorrupt(true);
    }
    Sha256 sh;
    sh.update(data.data() + 48, payloadLen);
    auto digest = sh.finish();
    if (std::memcmp(digest.data(), data.data() + 16, 32) != 0) return failCorrupt(true);
    outPayload.assign(data.begin() + 48, data.end());
    gShaderCacheHits.fetch_add(1, std::memory_order_relaxed);
    return true;
}

void writeNativeBytecodeCache(const std::string& key, const void* payload, size_t payloadLen) {
    std::string dir = currentShaderCacheDir();
    if (dir.empty() || !payload || payloadLen == 0 || payloadLen > 64u * 1024u * 1024u) return;
    namespace fs = std::filesystem;
    fs::path dirPath(utf8ToWidePath(dir));
    std::error_code ec;
    fs::create_directories(dirPath, ec);
    if (ec) {
        gShaderCacheErrors.fetch_add(1, std::memory_order_relaxed);
        return;
    }
    Sha256 sh;
    sh.update(payload, payloadLen);
    auto digest = sh.finish();
    std::vector<uint8_t> data;
    data.reserve(48 + payloadLen);
    data.insert(data.end(), kNativeCacheMagic, kNativeCacheMagic + 8);
    auto putU32 = [&](uint32_t v) {
        data.push_back((uint8_t)(v & 0xFF));
        data.push_back((uint8_t)((v >> 8) & 0xFF));
        data.push_back((uint8_t)((v >> 16) & 0xFF));
        data.push_back((uint8_t)((v >> 24) & 0xFF));
    };
    putU32(kNativeCacheSchema);
    putU32((uint32_t)payloadLen);
    data.insert(data.end(), digest.begin(), digest.end());
    const uint8_t* p = static_cast<const uint8_t*>(payload);
    data.insert(data.end(), p, p + payloadLen);

    std::wstring tempName = L"n_" + utf8ToWidePath(key)
        + L"." + std::to_wstring((unsigned long)GetCurrentProcessId())
        + L"." + std::to_wstring((unsigned long)GetCurrentThreadId()) + L".tmp";
    fs::path tempPath = dirPath / tempName;
    fs::path targetPath = dirPath / (L"n_" + utf8ToWidePath(key) + L".bin");
    HANDLE file = CreateFileW(tempPath.wstring().c_str(), GENERIC_WRITE, 0, nullptr,
        CREATE_ALWAYS, FILE_ATTRIBUTE_NORMAL, nullptr);
    bool ok = file != INVALID_HANDLE_VALUE;
    if (ok) {
        size_t writtenTotal = 0;
        while (writtenTotal < data.size()) {
            DWORD chunk = (DWORD)std::min<size_t>(data.size() - writtenTotal, 1u << 20);
            DWORD written = 0;
            if (!WriteFile(file, data.data() + writtenTotal, chunk, &written, nullptr)
                || written == 0) {
                ok = false;
                break;
            }
            writtenTotal += written;
        }
        if (ok) FlushFileBuffers(file);
        CloseHandle(file);
    }
    if (ok) {
        ok = MoveFileExW(tempPath.wstring().c_str(), targetPath.wstring().c_str(),
            MOVEFILE_REPLACE_EXISTING | MOVEFILE_WRITE_THROUGH) != 0;
    }
    if (!ok) {
        DeleteFileW(tempPath.wstring().c_str());
        gShaderCacheErrors.fetch_add(1, std::memory_order_relaxed);
        return;
    }
    gShaderCacheWrites.fetch_add(1, std::memory_order_relaxed);
}

struct ShaderCompileSlot {
    bool done = false;
    bool ok = false;
    ComPtr<ID3DBlob> blob;
    std::string error;
};

struct DxcRuntime {
    HMODULE dxcModule = nullptr;
    HMODULE dxilModule = nullptr;
    DxcCreateInstanceProc createInstance = nullptr;
    bool attempted = false;
    std::string error;
};

DxcRuntime& dxcRuntime() {
    static DxcRuntime rt;
    return rt;
}

std::wstring nativeModuleDirectory() {
    HMODULE self = nullptr;
    if (!GetModuleHandleExW(GET_MODULE_HANDLE_EX_FLAG_FROM_ADDRESS |
                            GET_MODULE_HANDLE_EX_FLAG_UNCHANGED_REFCOUNT,
            reinterpret_cast<LPCWSTR>(&nativeModuleDirectory), &self) || !self) {
        return L"";
    }
    std::vector<wchar_t> buf(4096);
    DWORD n = GetModuleFileNameW(self, buf.data(), (DWORD)buf.size());
    if (n == 0 || n >= buf.size()) return L"";
    std::wstring path(buf.data(), n);
    size_t slash = path.find_last_of(L"\\/");
    if (slash == std::wstring::npos) return L"";
    return path.substr(0, slash);
}

std::string wideToUtf8(const std::wstring& s) {
    if (s.empty()) return "";
    int n = WideCharToMultiByte(CP_UTF8, 0, s.c_str(), (int)s.size(), nullptr, 0,
        nullptr, nullptr);
    if (n <= 0) return "";
    std::string out((size_t)n, '\0');
    WideCharToMultiByte(CP_UTF8, 0, s.c_str(), (int)s.size(), out.data(), n,
        nullptr, nullptr);
    return out;
}

bool ensureDxcLoaded(std::string& err) {
    static std::mutex m;
    std::lock_guard<std::mutex> lock(m);
    DxcRuntime& rt = dxcRuntime();
    if (!rt.attempted) {
        rt.attempted = true;
        std::wstring dir = nativeModuleDirectory();
        if (dir.empty()) {
            rt.error = "cannot locate dx12_mc.dll directory for DXC";
        } else {
            std::wstring dxilPath = dir + L"\\dxil.dll";
            std::wstring dxcPath = dir + L"\\dxcompiler.dll";
            // Preload dxil.dll from the same directory; dxcompiler loads it
            // lazily during validation/signing.
            HMODULE dxil = LoadLibraryW(dxilPath.c_str());
            if (!dxil) {
                rt.error = "failed to load " + wideToUtf8(dxilPath)
                    + " (GetLastError=" + std::to_string(GetLastError()) + ")";
            } else {
                HMODULE dxc = LoadLibraryW(dxcPath.c_str());
                if (!dxc) {
                    rt.error = "failed to load " + wideToUtf8(dxcPath)
                        + " (GetLastError=" + std::to_string(GetLastError()) + ")";
                } else {
                    auto proc = reinterpret_cast<DxcCreateInstanceProc>(
                        GetProcAddress(dxc, "DxcCreateInstance"));
                    if (!proc) {
                        rt.error = "GetProcAddress(DxcCreateInstance) failed";
                    } else {
                        rt.dxilModule = dxil;
                        rt.dxcModule = dxc;
                        rt.createInstance = proc;
                    }
                }
            }
        }
    }
    if (rt.createInstance) return true;
    err = rt.error.empty() ? "DXC runtime unavailable" : rt.error;
    return false;
}

bool compileWithDxc(const std::vector<uint8_t>& src, const char* stageName,
    const char* target, ComPtr<ID3DBlob>& out, std::string& err, std::string& message) {
    (void)stageName;
    if (!ensureDxcLoaded(err)) {
        message = "DXC load failed: " + err;
        std::fprintf(stderr, "[dx12] COMPILE FAIL %s: %s\n", target, err.c_str());
        return false;
    }
    DxcRuntime& rt = dxcRuntime();
    ComPtr<IDxcCompiler3> compiler;
    HRESULT hr = rt.createInstance(CLSID_DxcCompiler, IID_PPV_ARGS(&compiler));
    if (FAILED(hr) || !compiler) {
        message = "DxcCreateInstance failed: " + hrText(hr);
        err = message;
        std::fprintf(stderr, "[dx12] COMPILE FAIL %s: %s\n", target, message.c_str());
        return false;
    }
    std::wstring wtarget;
    for (const char* p = target; *p; ++p) {
        wtarget.push_back(static_cast<wchar_t>(static_cast<unsigned char>(*p)));
    }
    LPCWSTR args[] = { L"-E", L"main", L"-T", wtarget.c_str(), L"-HV", L"2018",
        L"-Wno-return-type" };
    DxcBuffer source{};
    source.Ptr = src.data();
    source.Size = src.size();
    source.Encoding = DXC_CP_UTF8;
    ComPtr<IDxcResult> result;
    hr = compiler->Compile(&source, args, static_cast<UINT32>(sizeof(args) / sizeof(args[0])),
        nullptr, IID_PPV_ARGS(&result));
    if (FAILED(hr) || !result) {
        message = "DXC Compile call failed: " + hrText(hr);
        err = message;
        std::fprintf(stderr, "[dx12] COMPILE FAIL %s: %s\n", target, message.c_str());
        return false;
    }
    HRESULT status = E_FAIL;
    result->GetStatus(&status);
    std::string log;
    ComPtr<IDxcBlobEncoding> errors;
    if (SUCCEEDED(result->GetErrorBuffer(&errors)) && errors && errors->GetBufferSize() > 0) {
        log.assign(static_cast<const char*>(errors->GetBufferPointer()),
            errors->GetBufferSize());
    }
    if (FAILED(status)) {
        message = std::string("DXC(") + target + ") " + hrText(status)
            + (log.empty() ? "" : "\n" + log);
        err = message;
        std::fprintf(stderr, "[dx12] COMPILE FAIL %s\n%s\n", target, log.c_str());
        return false;
    }
    ComPtr<IDxcBlob> blob;
    hr = result->GetResult(&blob);
    if (FAILED(hr) || !blob || blob->GetBufferSize() == 0) {
        message = std::string("DXC(") + target + ") GetResult failed: "
            + hrText(hr) + (log.empty() ? "" : "\n" + log);
        err = message;
        std::fprintf(stderr, "[dx12] COMPILE FAIL %s\n%s\n", target, message.c_str());
        return false;
    }
    ComPtr<ID3DBlob> d3dBlob;
    hr = D3DCreateBlob(blob->GetBufferSize(), &d3dBlob);
    if (FAILED(hr) || !d3dBlob) {
        message = std::string("DXC(") + target + ") D3DCreateBlob failed: " + hrText(hr);
        err = message;
        std::fprintf(stderr, "[dx12] COMPILE FAIL %s: %s\n", target, message.c_str());
        return false;
    }
    std::memcpy(d3dBlob->GetBufferPointer(), blob->GetBufferPointer(), blob->GetBufferSize());
    if (!log.empty() && gLogLevel >= 2) {
        std::fprintf(stderr, "[dx12] DXC %s warnings:\n%s\n", target, log.c_str());
    }
    out = d3dBlob;
    return true;
}

bool compileShaderBytecodeEx(const std::vector<uint8_t>& src, const char* stageName,
    const char* target, bool useDxc, ComPtr<ID3DBlob>& out, std::string& err) {
    // Iris/sodium pipeline preparation invokes createGraphicsPipeline once per
    // PSO variant, and several shader programs share identical HLSL. Cache the
    // compiled bytecode by compiler+stage+target+source and deduplicate
    // concurrent requests, so large shader-pack fragments compile once.
    std::string key;
    key.reserve(src.size() + 32);
    key.append(useDxc ? "dxc" : "fxc");
    key.push_back('\0');
    key.append(stageName);
    key.push_back('\0');
    key.append(target);
    key.push_back('\0');
    key.append(reinterpret_cast<const char*>(src.data()), src.size());

    static std::mutex cacheMutex;
    static std::condition_variable cacheCv;
    static std::unordered_map<std::string, std::shared_ptr<ShaderCompileSlot>> cache;
    std::shared_ptr<ShaderCompileSlot> slot;
    bool leader = false;
    {
        std::lock_guard<std::mutex> lock(cacheMutex);
        auto it = cache.find(key);
        if (it == cache.end()) {
            slot = std::make_shared<ShaderCompileSlot>();
            cache.emplace(key, slot);
            leader = true;
        } else {
            slot = it->second;
        }
    }
    if (!leader) {
        gShaderCacheDedup.fetch_add(1, std::memory_order_relaxed);
        std::unique_lock<std::mutex> lock(cacheMutex);
        cacheCv.wait(lock, [&slot]() { return slot->done; });
        if (!slot->ok) {
            err = slot->error;
            return false;
        }
        out = slot->blob;
        return true;
    }

    std::string diskKey = makeNativeBytecodeCacheKey(useDxc, stageName, target, src);
    std::vector<uint8_t> diskPayload;
    if (readNativeBytecodeCache(diskKey, diskPayload)) {
        ComPtr<ID3DBlob> cachedBlob;
        if (SUCCEEDED(D3DCreateBlob(diskPayload.size(), &cachedBlob)) && cachedBlob) {
            std::memcpy(cachedBlob->GetBufferPointer(), diskPayload.data(), diskPayload.size());
            {
                std::lock_guard<std::mutex> lock(cacheMutex);
                slot->ok = true;
                slot->blob = cachedBlob;
                slot->done = true;
            }
            cacheCv.notify_all();
            out = cachedBlob;
            return true;
        }
        gShaderCacheErrors.fetch_add(1, std::memory_order_relaxed);
    }

    ComPtr<ID3DBlob> resultBlob;
    std::string message;
    bool ok = false;
    if (useDxc) {
        ok = compileWithDxc(src, stageName, target, resultBlob, err, message);
        if (!ok && err.empty()) err = message;
    } else {
        ComPtr<ID3DBlob> errBlob;
        HRESULT hr = D3DCompile(src.data(), src.size(), stageName, nullptr, nullptr,
            "main", target, 0, 0, &resultBlob, &errBlob);
        ok = SUCCEEDED(hr);
        if (!ok) {
            std::string msg;
            if (errBlob && errBlob->GetBufferSize() > 0) {
                const char* m = static_cast<const char*>(errBlob->GetBufferPointer());
                msg.assign(m, errBlob->GetBufferSize());
            }
            message = std::string("D3DCompile(") + target + ") " + hrText(hr)
                + (msg.empty() ? "" : "\n" + msg);
            std::fprintf(stderr, "[dx12] COMPILE FAIL %s\n%s\n", target, msg.c_str());
        }
    }
    if (ok && resultBlob && resultBlob->GetBufferSize() > 0) {
        writeNativeBytecodeCache(diskKey, resultBlob->GetBufferPointer(),
            (size_t)resultBlob->GetBufferSize());
    }
    {
        std::lock_guard<std::mutex> lock(cacheMutex);
        slot->ok = ok;
        slot->blob = resultBlob;
        slot->error = message;
        slot->done = true;
    }
    cacheCv.notify_all();
    if (!ok) {
        if (err.empty()) err = message;
        return false;
    }
    out = resultBlob;
    return true;
}

bool compileShaderBytecode(const std::vector<uint8_t>& src, const char* stageName,
    const char* target, ComPtr<ID3DBlob>& out, std::string& err) {
    return compileShaderBytecodeEx(src, stageName, target, false, out, err);
}

bool compileShaderBytecodeDxc(const std::vector<uint8_t>& src, const char* stageName,
    const char* target, ComPtr<ID3DBlob>& out, std::string& err) {
    return compileShaderBytecodeEx(src, stageName, target, true, out, err);
}

}  // namespace

void setShaderCacheDir(const std::string& dir) {
    std::lock_guard<std::mutex> lock(gShaderCacheCfgMutex);
    gShaderCacheDir = dir;
}

std::string shaderCacheStats() {
    std::string dir = currentShaderCacheDir();
    std::ostringstream os;
    os << "enabled=" << (dir.empty() ? "false" : "true")
       << " dir=" << (dir.empty() ? "<disabled>" : dir)
       << " hits=" << gShaderCacheHits.load(std::memory_order_relaxed)
       << " misses=" << gShaderCacheMisses.load(std::memory_order_relaxed)
       << " writes=" << gShaderCacheWrites.load(std::memory_order_relaxed)
       << " corrupt=" << gShaderCacheCorrupt.load(std::memory_order_relaxed)
       << " errors=" << gShaderCacheErrors.load(std::memory_order_relaxed)
       << " dedup=" << gShaderCacheDedup.load(std::memory_order_relaxed);
    return os.str();
}

D3D12_PRIMITIVE_TOPOLOGY_TYPE detectGsInputTopologyType(
    const std::vector<uint8_t>& gsBytes) {
    std::string src(reinterpret_cast<const char*>(gsBytes.data()), gsBytes.size());
    auto has = [&](const char* prim) {
        return src.find(std::string(prim) + " SPIRV_Cross_Input") != std::string::npos;
    };
    if (has("triangleadj") || has("triangle")) return D3D12_PRIMITIVE_TOPOLOGY_TYPE_TRIANGLE;
    if (has("lineadj") || has("line")) return D3D12_PRIMITIVE_TOPOLOGY_TYPE_LINE;
    if (has("point")) return D3D12_PRIMITIVE_TOPOLOGY_TYPE_POINT;
    return D3D12_PRIMITIVE_TOPOLOGY_TYPE_TRIANGLE;
}

Dx12Pipeline* createGraphicsPipeline(const PipelineDesc& desc, std::string& err) {
    std::lock_guard<std::mutex> pipelineCreateLock(gPipelineCreateMutex);
    if (!ensureDevice(err)) return nullptr;

    std::vector<uint8_t> vsBytes = desc.vsBytes;
    std::vector<uint8_t> psBytes = desc.psBytes;
    std::vector<uint8_t> gsBytes = desc.gsBytes;
    // P7 诊断：打印前 2 个真实管线 HLSL（stderr 输出，帮助排查着色器数据流问题）
    if (gLogLevel >= 3) {
        static int hlslDump = 0;
        if (hlslDump < 2) {
            ++hlslDump;
            std::string vsStr((const char*)vsBytes.data(), vsBytes.size());
            std::string psStr((const char*)psBytes.data(), psBytes.size());
            std::fprintf(stderr,
                "[dx12] === HLSL #%d vs (%zuB) ===\n%s\n"
                "[dx12] === HLSL #%d ps (%zuB) ===\n%s\n",
                hlslDump, vsBytes.size(), vsStr.c_str(),
                hlslDump, psBytes.size(), psStr.c_str());
        }
    }
    // 1) HLSL -> DXBC（vs_5_1 / ps_5_1，入口 main）
    // Iris shader packs compile with DXC SM6.0 so full SPIR-V features (wave
    // ops, NumWorkgroups, structured control flow) translate cleanly; vanilla
    // pipelines keep the FXC SM5.1 path.
    ComPtr<ID3DBlob> vsBlob, psBlob, gsBlob;
    if (desc.irisStyle) {
        if (!compileShaderBytecodeDxc(vsBytes, "vertex", "vs_6_0", vsBlob, err)) return nullptr;
        if (!gsBytes.empty()) {
            if (!compileShaderBytecodeDxc(gsBytes, "geometry", "gs_6_0", gsBlob, err)) return nullptr;
        }
        if (!compileShaderBytecodeDxc(psBytes, "fragment", "ps_6_0", psBlob, err)) return nullptr;
    } else {
        if (!compileShaderBytecode(vsBytes, "vertex", "vs_5_1", vsBlob, err)) return nullptr;
        if (!gsBytes.empty()) {
            if (!compileShaderBytecode(gsBytes, "geometry", "gs_5_1", gsBlob, err)) return nullptr;
        }
        if (!compileShaderBytecode(psBytes, "fragment", "ps_5_1", psBlob, err)) return nullptr;
    }

    // 2) root signature：CBV 走 root descriptor（每 draw 直接
    //    SetGraphicsRootConstantBufferView，地址烘焙进命令列表，零描述符堆写入）；
    //    SRV 汇入单个 descriptor table（每批只写一次 + 一次
    //    SetGraphicsRootDescriptorTable）+ static sampler（仅 SAMPLED_IMAGE 条目）。
    //    root 参数索引：第 k 个 CBV -> k（按 binding 顺序稠密编号），SRV 表 -> cbvCount。
    //    shader register 仍取 binding 的 reg（= 条目序号），与 HLSL 声明一一对应。
    std::vector<uint8_t> cbvRegs;
    std::vector<D3D12_DESCRIPTOR_RANGE> srvRanges;
    std::vector<D3D12_DESCRIPTOR_RANGE> uavRanges;
    std::vector<D3D12_DESCRIPTOR_RANGE> samplerRanges;
    std::vector<D3D12_STATIC_SAMPLER_DESC> staticSamplers;
    cbvRegs.reserve(desc.bindings.size());
    srvRanges.reserve(desc.bindings.size());
    uavRanges.reserve(8);
    samplerRanges.reserve(32);
    for (const PipelineDesc::Binding& b : desc.bindings) {
        if (b.type == 0) {
            cbvRegs.push_back(b.reg);
            continue;
        }
        if (b.type == 5 || b.type == 9 || b.type == 11) {
            // UAV（SSBO）：单独一张描述符表，root 参数排在 SRV 表之后。
            D3D12_DESCRIPTOR_RANGE r{};
            r.NumDescriptors = 1;
            r.RegisterSpace = 0;
            r.OffsetInDescriptorsFromTableStart = D3D12_DESCRIPTOR_RANGE_OFFSET_APPEND;
            r.BaseShaderRegister = b.reg;
            r.RangeType = D3D12_DESCRIPTOR_RANGE_TYPE_UAV;
            uavRanges.push_back(r);
            continue;
        }
        D3D12_DESCRIPTOR_RANGE r{};
        r.NumDescriptors = 1;
        r.RegisterSpace = 0;
        r.OffsetInDescriptorsFromTableStart = D3D12_DESCRIPTOR_RANGE_OFFSET_APPEND;
        r.BaseShaderRegister = b.reg;
        r.RangeType = D3D12_DESCRIPTOR_RANGE_TYPE_SRV;
        srvRanges.push_back(r);
        if (b.type == 8) {
            D3D12_DESCRIPTOR_RANGE sr{};
            sr.NumDescriptors = 1;
            sr.RegisterSpace = 0;
            sr.OffsetInDescriptorsFromTableStart = D3D12_DESCRIPTOR_RANGE_OFFSET_APPEND;
            sr.BaseShaderRegister = b.reg;
            sr.RangeType = D3D12_DESCRIPTOR_RANGE_TYPE_SAMPLER;
            samplerRanges.push_back(sr);
        }
        if (b.type == 1 || b.type == 3 || b.type == 4 || b.type == 7) {
            D3D12_STATIC_SAMPLER_DESC s{};
            // type=1：原版渲染路径（point + WRAP），对齐 MC 默认采样器；
            // type=3：光影包后处理（linear + CLAMP），供全屏 pass 采样输入纹理；
            // type=4：体素 LOD（min linear + mag point + mip linear + CLAMP）。
            //         放大仍用 point：近处 LOD 保持方块像素感（linear 放大正是
            //         “近处发软”的原因）；缩小改用 linear：之前 min 也是 point，
            //         每像素在 mip 里只挑最近的一个 texel，斜视的地面/树冠会随相机
            //         移动“跳 texel”，远景呈整片雪花噪点——这是混叠的主因。
            //         mip 仍线性过渡；覆盖遮罩 t1 也走这个采样器，但它的采样点正好
            //         落在像素中心，linear 与 point 结果一致，不影响 0/1 判定。
            // type=7：光影包 3D 噪声卷（linear + WRAP），对应 .mcmeta 的 clamp=false。
            s.Filter = (b.type == 3 || b.type == 7)
                ? D3D12_FILTER_MIN_MAG_MIP_LINEAR
                : (b.type == 4 ? D3D12_FILTER_MIN_LINEAR_MAG_POINT_MIP_LINEAR
                               : D3D12_FILTER_MIN_MAG_MIP_POINT);
            if (b.type == 3 || b.type == 4) {
                s.AddressU = D3D12_TEXTURE_ADDRESS_MODE_CLAMP;
                s.AddressV = D3D12_TEXTURE_ADDRESS_MODE_CLAMP;
                s.AddressW = D3D12_TEXTURE_ADDRESS_MODE_CLAMP;
            } else {
                // 地址模式用 WRAP 对齐 MC 的默认采样器（AbstractTexture 为 REPEAT/REPEAT）。
                // 此前用 CLAMP 会让任何 UV 超出 [0,1] 的纹理采样退化到边缘像素：天气粒子
                // (rain/snow) 的 v = y*0.25 + offset 可达 16~40，被 CLAMP 后整根雨柱都取
                // 边缘行 → 渲染成贯穿屏幕的实心竖条（BUG：雨一条一条）。改为 WRAP 后 v 正常
                // 平铺，恢复短虚线雨滴。对 UV 已在 [0,1] 内的纹理（图集/字体/lightmap）
                // WRAP 与 CLAMP 等价，无副作用。
                s.AddressU = D3D12_TEXTURE_ADDRESS_MODE_WRAP;
                s.AddressV = D3D12_TEXTURE_ADDRESS_MODE_WRAP;
                s.AddressW = D3D12_TEXTURE_ADDRESS_MODE_WRAP;
            }
            s.MipLODBias = 0.0f;
            s.MaxAnisotropy = 1;
            s.ComparisonFunc = D3D12_COMPARISON_FUNC_NEVER;
            s.BorderColor = D3D12_STATIC_BORDER_COLOR_OPAQUE_BLACK;
            s.MinLOD = 0.0f;
            s.MaxLOD = D3D12_FLOAT32_MAX;
            s.ShaderRegister = b.reg;
            s.RegisterSpace = 0;
            s.ShaderVisibility = D3D12_SHADER_VISIBILITY_ALL;
            staticSamplers.push_back(s);
        }
    }
    // srvRanges 必须先填满再取 data()（否则 params 内的指针会因扩容而悬空）。
    std::vector<D3D12_ROOT_PARAMETER> params;
    params.reserve(cbvRegs.size() + 3);
    for (uint8_t reg : cbvRegs) {
        D3D12_ROOT_PARAMETER p{};
        p.ParameterType = D3D12_ROOT_PARAMETER_TYPE_CBV;
        p.Descriptor.ShaderRegister = reg;
        p.Descriptor.RegisterSpace = 0;
        p.ShaderVisibility = D3D12_SHADER_VISIBILITY_ALL;
        params.push_back(p);
    }
    if (!srvRanges.empty()) {
        D3D12_ROOT_DESCRIPTOR_TABLE table{};
        table.NumDescriptorRanges = (UINT)srvRanges.size();
        table.pDescriptorRanges = srvRanges.data();
        D3D12_ROOT_PARAMETER p{};
        p.ParameterType = D3D12_ROOT_PARAMETER_TYPE_DESCRIPTOR_TABLE;
        p.DescriptorTable = table;
        p.ShaderVisibility = D3D12_SHADER_VISIBILITY_ALL;
        params.push_back(p);
    }
    if (!uavRanges.empty()) {
        D3D12_ROOT_DESCRIPTOR_TABLE table{};
        table.NumDescriptorRanges = (UINT)uavRanges.size();
        table.pDescriptorRanges = uavRanges.data();
        D3D12_ROOT_PARAMETER p{};
        p.ParameterType = D3D12_ROOT_PARAMETER_TYPE_DESCRIPTOR_TABLE;
        p.DescriptorTable = table;
        p.ShaderVisibility = D3D12_SHADER_VISIBILITY_ALL;
        params.push_back(p);
    }
    if (!samplerRanges.empty()) {
        D3D12_ROOT_DESCRIPTOR_TABLE table{};
        table.NumDescriptorRanges = (UINT)samplerRanges.size();
        table.pDescriptorRanges = samplerRanges.data();
        D3D12_ROOT_PARAMETER p{};
        p.ParameterType = D3D12_ROOT_PARAMETER_TYPE_DESCRIPTOR_TABLE;
        p.DescriptorTable = table;
        p.ShaderVisibility = D3D12_SHADER_VISIBILITY_ALL;
        params.push_back(p);
    }
    D3D12_ROOT_SIGNATURE_DESC rsDesc{};
    rsDesc.NumParameters = (UINT)params.size();
    rsDesc.pParameters = params.empty() ? nullptr : params.data();
    rsDesc.NumStaticSamplers = (UINT)staticSamplers.size();
    rsDesc.pStaticSamplers = staticSamplers.empty() ? nullptr : staticSamplers.data();
    rsDesc.Flags = D3D12_ROOT_SIGNATURE_FLAG_ALLOW_INPUT_ASSEMBLER_INPUT_LAYOUT;

    ComPtr<ID3DBlob> rsBlob, rsErr;
    HRESULT hr = D3D12SerializeRootSignature(&rsDesc, D3D_ROOT_SIGNATURE_VERSION_1_0,
        &rsBlob, &rsErr);
    if (FAILED(hr)) {
        err = "createGraphicsPipeline: D3D12SerializeRootSignature hr=0x" + hrText(hr);
        return nullptr;
    }
    ComPtr<ID3D12RootSignature> rootSig;
    hr = gCtx.device->CreateRootSignature(0, rsBlob->GetBufferPointer(),
        rsBlob->GetBufferSize(), IID_PPV_ARGS(&rootSig));
    if (FAILED(hr)) {
        err = "createGraphicsPipeline: CreateRootSignature hr=0x" + hrText(hr);
        return nullptr;
    }

    // 3) 输入布局：语义名称来自 Java 侧 HLSL 解析；空串时回退到 TEXCOORD<location>
    //    D3D12 要求 SemanticName 不能以数字结尾，数字必须放在 SemanticIndex 字段。
    //    注意：SemanticName 是 const char*，必须指向持久化内存，不能指向局部 string 的 c_str()。
    std::vector<D3D12_INPUT_ELEMENT_DESC> inputLayout;
    inputLayout.reserve(desc.inputElements.size());
    std::vector<std::string> semanticStore;  // 持久化存储，防止 c_str() 悬空
    semanticStore.reserve(desc.inputElements.size());
    std::string inputDescStr;
    for (const PipelineDesc::InputElement& el : desc.inputElements) {
        D3D12_INPUT_ELEMENT_DESC ie{};
        // 解析 semantic：如 "TEXCOORD0" → name="TEXCOORD", index=0；"COLOR" → name="COLOR", index=0
        std::string baseName;
        UINT semanticIndex = 0;
        if (!el.semanticName.empty()) {
            const std::string& sn = el.semanticName;
            size_t lastNonDigit = sn.find_last_not_of("0123456789");
            if (lastNonDigit == std::string::npos) {
                // 全是数字（如 "0"），视为 index=0，name=""
                baseName = "";
            } else {
                baseName = sn.substr(0, lastNonDigit + 1);
                if (lastNonDigit + 1 < sn.size()) {
                    semanticIndex = (UINT)std::stoi(sn.substr(lastNonDigit + 1));
                }
            }
        } else {
            baseName = "TEXCOORD";
            semanticIndex = (UINT)el.location;
        }
        semanticStore.push_back(baseName);
        ie.SemanticName = semanticStore.back().c_str();
        ie.SemanticIndex = semanticIndex;
        ie.Format = toDxgiVertexFormat(el.format);
        // P26 debug: 打印 format ordinal -> DXGI enum + 字符串名
        auto dxgiFmtName = [](DXGI_FORMAT f) -> const char* {
            switch(f) {
                case DXGI_FORMAT_R8_UNORM:            return "R8_UNORM";
                case DXGI_FORMAT_R8_SNORM:            return "R8_SNORM";
                case DXGI_FORMAT_R8G8_UNORM:          return "R8G8_UNORM";
                case DXGI_FORMAT_R8G8_SNORM:          return "R8G8_SNORM";
                case DXGI_FORMAT_R8G8B8A8_UNORM:      return "R8G8B8A8_UNORM";
                case DXGI_FORMAT_R8G8B8A8_SNORM:      return "R8G8B8A8_SNORM";
                case DXGI_FORMAT_R16_UNORM:           return "R16_UNORM";
                case DXGI_FORMAT_R16G16_UNORM:        return "R16G16_UNORM";
                case DXGI_FORMAT_R16G16B16A16_UNORM:  return "R16G16B16A16_UNORM";
                case DXGI_FORMAT_R16G16B16A16_UINT:   return "R16G16B16A16_UINT";
                case DXGI_FORMAT_R32_UINT:            return "R32_UINT";
                case DXGI_FORMAT_R32G32_UINT:         return "R32G32_UINT";
                case DXGI_FORMAT_R32_FLOAT:           return "R32_FLOAT";
                case DXGI_FORMAT_R32G32_FLOAT:        return "R32G32_FLOAT";
                case DXGI_FORMAT_R32G32B32_FLOAT:     return "R32G32B32_FLOAT";
                case DXGI_FORMAT_R32G32B32A32_FLOAT:  return "R32G32B32A32_FLOAT";
                case DXGI_FORMAT_R16G16_FLOAT:        return "R16G16_FLOAT";
                case DXGI_FORMAT_R16_FLOAT:           return "R16_FLOAT";
                case DXGI_FORMAT_R10G10B10A2_UNORM:   return "R10G10B10A2_UNORM";
                case DXGI_FORMAT_R11G11B10_FLOAT:     return "R11G11B10_FLOAT";
                case DXGI_FORMAT_D32_FLOAT:           return "D32_FLOAT";
                case DXGI_FORMAT_D24_UNORM_S8_UINT:   return "D24_UNORM_S8_UINT";
                case DXGI_FORMAT_D16_UNORM:           return "D16_UNORM";
                case DXGI_FORMAT_R8G8B8A8_UINT:       return "R8G8B8A8_UINT";
                case DXGI_FORMAT_R8G8B8A8_SINT:       return "R8G8B8A8_SINT";
                default:                              return "UNKNOWN";
            }
        };
        if (gLogLevel >= 3) {
            std::fprintf(stderr, "[dx12] P26 DIAG: ord=%d -> dxgi_fmt=%u (%s) semantic=%s\n",
                el.format, (unsigned)ie.Format, dxgiFmtName(ie.Format), ie.SemanticName);
        }
        ie.InputSlot = (UINT)el.binding;
        ie.AlignedByteOffset = (UINT)el.offset;
        if (el.stepRate > 0) {
            ie.InputSlotClass = D3D12_INPUT_CLASSIFICATION_PER_INSTANCE_DATA;
            ie.InstanceDataStepRate = (UINT)el.stepRate;
        } else {
            ie.InputSlotClass = D3D12_INPUT_CLASSIFICATION_PER_VERTEX_DATA;
            ie.InstanceDataStepRate = 0;
        }
        char buf[128];
        snprintf(buf, sizeof(buf), "  loc=%d bind=%d fmt=%d off=%d stride=%d step=%d semantic=%s idx=%u\n",
            el.location, el.binding, el.format, el.offset, el.stride, el.stepRate,
            el.semanticName.empty() ? "(fallback TEXCOORD)" : el.semanticName.c_str(),
            semanticIndex);
        inputDescStr += buf;
        inputLayout.push_back(ie);
    }
    // 修正 stride：Java 侧 getVertexSize() 可能不准确，按 DXGI_FORMAT 实际字节数计算 end-offset。
    // 修正 stride：按 gpuFormat ordinal 直接算字节数，不依赖 DXGI 枚举值（某些 SDK 枚举值非标准）。
    auto ordinalByteSize = [](int ord) -> UINT {
        switch (ord) {
            case 36: return 12u; // RGB32_UINT
            case 37: return 12u; // RGB32_SINT
            case 45: return  8u; // RG32_FLOAT
            case 46: return 12u; // RGB32_FLOAT
            case 47: return 16u; // RGBA32_FLOAT
            case 44: return  4u; // R32_FLOAT
            case 40: return  2u; // R16_FLOAT
            case 41: return  4u; // RG16_FLOAT
            case 42: return  8u; // RGB16_FLOAT
            case 43: return  8u; // RGBA16_FLOAT
            case 48: return  4u; // RGB10A2_UNORM
            case 49: return  4u; // RGB10A2_UINT
            case 50: return  4u; // RG11B10_FLOAT
            case  0: return  1u; // R8_UNORM
            case  1: return  1u; // R8_SNORM
            case  2: return  2u; // RG8_UNORM
            case  3: return  2u; // RG8_SNORM
            case  4: return  4u; // RGB8_UNORM
            case  5: return  4u; // RGB8_SNORM
            case  6: return  4u; // RGBA8_UNORM
            case  7: return  4u; // RGBA8_SNORM
            case  8: return  2u; // R16_UNORM
            case  9: return  2u; // R16_SNORM
            case 10: return  4u; // RG16_UNORM
            case 11: return  4u; // RG16_SNORM
            case 12: return  8u; // RGB16_UNORM
            case 13: return  8u; // RGB16_SNORM
            case 14: return  8u; // RGBA16_UNORM
            case 15: return  8u; // RGBA16_SNORM
            case 16: return  1u; // R8_UINT
            case 17: return  1u; // R8_SINT
            case 18: return  2u; // RG8_UINT
            case 19: return  2u; // RG8_SINT
            case 20: return  4u; // RGB8_UINT
            case 21: return  4u; // RGB8_SINT
            case 22: return  4u; // RGBA8_UINT
            case 23: return  4u; // RGBA8_SINT
            case 24: return  2u; // R16_UINT
            case 25: return  2u; // R16_SINT
            case 26: return  4u; // RG16_UINT
            case 27: return  4u; // RG16_SINT
            case 28: return  8u; // RGB16_UINT
            case 29: return  8u; // RGB16_SINT
            case 30: return  8u; // RGBA16_UINT
            case 31: return  8u; // RGBA16_SINT
            case 32: return  4u; // R32_UINT
            case 33: return  4u; // R32_SINT
            case 34: return  8u; // RG32_UINT
            case 35: return  8u; // RG32_SINT
            case 38: return 16u; // RGBA32_UINT
            case 39: return 16u; // RGBA32_SINT
            case 51: return  4u; // D32_FLOAT
            case 52: return  4u; // D32_FLOAT_S8
            case 53: return  4u; // D24_UNORM_S8
            case 54: return  2u; // D16_UNORM
            default: return  4u; // fallback
        }
    };
    // Per-slot fallback strides (only used if Java sent stride <= 0).
    std::unordered_map<int, UINT> fallbackSlotStride;
    for (const PipelineDesc::InputElement& el : desc.inputElements) {
        UINT sz = ordinalByteSize(el.format);
        UINT end = (UINT)el.offset + sz;
        UINT& best = fallbackSlotStride[el.binding];
        if (end > best) best = end;
    }
    if (!desc.inputElements.empty()) {
        // 重新构建 inputLayout，语义名称从 semanticStore 恢复（避免悬空指针）。
        // 先清空 semanticStore 以便重新填充。
        semanticStore.clear();
        semanticStore.reserve(desc.inputElements.size());
        inputDescStr.clear();
        inputLayout.clear();
        for (size_t k = 0; k < desc.inputElements.size(); ++k) {
            const PipelineDesc::InputElement& el = desc.inputElements[k];
            D3D12_INPUT_ELEMENT_DESC ie{};
            std::string baseName;
            UINT semanticIndex = 0;
            if (!el.semanticName.empty()) {
                const std::string& sn = el.semanticName;
                size_t lastNonDigit = sn.find_last_not_of("0123456789");
                if (lastNonDigit == std::string::npos) {
                    baseName = "";
                } else {
                    baseName = sn.substr(0, lastNonDigit + 1);
                    if (lastNonDigit + 1 < sn.size()) {
                        semanticIndex = (UINT)std::stoi(sn.substr(lastNonDigit + 1));
                    }
                }
            } else {
                baseName = "TEXCOORD";
                semanticIndex = (UINT)el.location;
            }
            semanticStore.push_back(baseName);
            ie.SemanticName = semanticStore.back().c_str();
            ie.SemanticIndex = semanticIndex;
            ie.Format = toDxgiVertexFormat(el.format);
            // P26 debug (second loop)
            if (gLogLevel >= 3) {
                std::fprintf(stderr, "[dx12] P26 DIAG2: ord=%d -> dxgi_fmt=%u semantic=%s\n",
                    el.format, (unsigned)ie.Format, ie.SemanticName);
            }
            ie.InputSlot = (UINT)el.binding;
            ie.AlignedByteOffset = (UINT)el.offset;
            if (el.stepRate > 0) {
                ie.InputSlotClass = D3D12_INPUT_CLASSIFICATION_PER_INSTANCE_DATA;
                ie.InstanceDataStepRate = (UINT)el.stepRate;
            } else {
                ie.InputSlotClass = D3D12_INPUT_CLASSIFICATION_PER_VERTEX_DATA;
                ie.InstanceDataStepRate = 0;
            }
            char buf[128];
            UINT shownStride = el.stride > 0 ? (UINT)el.stride
                : fallbackSlotStride[el.binding];
            snprintf(buf, sizeof(buf), "  loc=%d bind=%d fmt=%d off=%d stride=%d step=%d semantic=%s idx=%u\n",
                el.location, el.binding, el.format, el.offset, shownStride, el.stepRate,
                el.semanticName.empty() ? "(fallback TEXCOORD)" : el.semanticName.c_str(),
                semanticIndex);
            inputDescStr += buf;
            inputLayout.push_back(ie);
        }
    }
    dbgLogInfo("createGraphicsPipeline: inputElements=%zu\n%s",
        desc.inputElements.size(), inputDescStr.c_str());

    // 4) PSO 共享状态：混合 + 光栅化
    D3D12_BLEND_DESC blend{};
    blend.AlphaToCoverageEnable = FALSE;
    blend.IndependentBlendEnable = TRUE;
    int numRT = 0;
    for (int i = 0; i < desc.colorCount; ++i) {
        const PipelineDesc::ColorTarget& ct = desc.colorTargets[i];
        if (ct.format < 0) continue;  // 未使用槽位
        numRT = i + 1;
        D3D12_RENDER_TARGET_BLEND_DESC& rt = blend.RenderTarget[i];
        rt.BlendEnable = ct.blendEnabled;
        rt.LogicOpEnable = FALSE;
        rt.SrcBlend = toD3d12BlendFactor(ct.srcColor);
        rt.DestBlend = toD3d12BlendFactor(ct.dstColor);
        rt.BlendOp = toD3d12BlendOp(ct.colorOp);
        rt.SrcBlendAlpha = toD3d12BlendFactor(ct.srcAlpha);
        rt.DestBlendAlpha = toD3d12BlendFactor(ct.dstAlpha);
        rt.BlendOpAlpha = toD3d12BlendOp(ct.alphaOp);
        rt.LogicOp = D3D12_LOGIC_OP_NOOP;
        rt.RenderTargetWriteMask = (UINT8)(ct.writeMask & 0xF);  // MC 掩码位序与 D3D12 一致（R=1,G=2,B=4,A=8）
    }

    D3D12_RASTERIZER_DESC rs{};
    rs.FillMode = (desc.polygonMode == 1) ? D3D12_FILL_MODE_WIREFRAME : D3D12_FILL_MODE_SOLID;
    rs.CullMode = desc.cullEnabled ? D3D12_CULL_MODE_BACK : D3D12_CULL_MODE_NONE;
    // MC 前端为逆时针（官方 Vulkan frontFace=CCW），D3D12 默认按顺时针判定，需翻转。
    rs.FrontCounterClockwise = desc.flipWinding ? FALSE : TRUE;
    rs.DepthBias = desc.depthBiasConstant != 0.0f
        ? (INT)std::lround(desc.depthBiasConstant) : 0;                    // P6 细化 depthBiasConstant/ScaleFactor
    rs.DepthBiasClamp = 0.0f;
    rs.SlopeScaledDepthBias = desc.depthBiasSlope;
    rs.DepthClipEnable = TRUE;
    rs.MultisampleEnable = FALSE;
    rs.AntialiasedLineEnable = FALSE;
    rs.ForcedSampleCount = 0;
    rs.ConservativeRaster = D3D12_CONSERVATIVE_RASTERIZATION_MODE_OFF;

    // 5) 双 PSO：withDepth 总是创建（DSV=D32_FLOAT，镜像官方 depthAttachmentFormat=126）；
    //    仅当管线无深度状态时再创建 withoutDepth（DSV=UNKNOWN，无深度附件）。
    D3D12_PRIMITIVE_TOPOLOGY_TYPE psoTopologyType = toTopologyType(desc.topology);
    bool suppressDraw = false;
    if (!gsBytes.empty()) {
        D3D12_PRIMITIVE_TOPOLOGY_TYPE gsType = detectGsInputTopologyType(gsBytes);
        if (gsType != psoTopologyType) {
            dbgLogDebug("createGraphicsPipeline: GS input primitive type %d differs from pipeline "
                "topology type %d; suppressing draws for this pipeline",
                (int)gsType, (int)psoTopologyType);
            psoTopologyType = gsType;
            suppressDraw = true;
        }
    }
    auto pipeline = std::make_unique<Dx12Pipeline>();
    pipeline->rootSignature = rootSig;
    pipeline->topology = desc.topology;
    pipeline->suppressDraw = suppressDraw;

    // 其实注释想怎么写都可以
    pipeline->dynamicSamplerCount = 0;
    for (const PipelineDesc::Binding& b : desc.bindings) {
        if (b.type == 8) ++pipeline->dynamicSamplerCount;
    }
    // 记录 per-slot 修正 stride，供 setVertexBuffer 覆盖 Java 传入的错误值。
    // Use the real per-slot stride reported by Java (VertexFormat.getVertexSize /
    // CreateInfo vertexBuffers stride).  Shaders may consume only a subset of a vertex
    // format (e.g. entity_shadow uses Position/Color/UV0 while ENTITY vertices are
    // 36 bytes); deriving stride from only the consumed elements reduces it to 24 and
    // corrupts those draws.  Fall back to max(offset+size) per slot only when the
    // reported stride is missing/non-positive.
    for (const PipelineDesc::InputElement& el : desc.inputElements) {
        int slot = (int)el.binding;
        UINT stride = el.stride > 0 ? (UINT)el.stride : fallbackSlotStride[el.binding];
        if (!pipeline->vertexStrides.count(slot) || stride > pipeline->vertexStrides[slot])
            pipeline->vertexStrides[slot] = stride;
    }
    // Iris optional explicit per-slot stride overrides (0 is valid for zero buffer).
    for (const auto& ov : desc.strideOverrides) {
        pipeline->vertexStrides[ov.first] = (UINT)std::max(0, ov.second);
    }

    auto buildPso = [&](DXGI_FORMAT dsvFormat, bool depthEnable,
        D3D12_DEPTH_WRITE_MASK depthWrite, D3D12_COMPARISON_FUNC depthFunc,
        ComPtr<ID3D12PipelineState>& out, std::string& e) -> bool {
        // P19：DX12_DBG_DISABLE_DEPTH=1 时强制关闭深度测试，用于排查黑屏是否由深度配置错误导致。
        static bool forceNoDepth = []() -> bool {
            const char* v = std::getenv("DX12_DBG_DISABLE_DEPTH");
            return v && *v;
        }();
        D3D12_DEPTH_STENCIL_DESC ds{};
        ds.DepthEnable = depthEnable && !forceNoDepth;
        if (forceNoDepth && depthEnable) {
            dbgLog("buildPso: depth test forcibly DISABLED (DX12_DBG_DISABLE_DEPTH=1)");
        }
        ds.DepthWriteMask = depthWrite;
        ds.DepthFunc = depthFunc;
        ds.StencilEnable = FALSE;
        ds.StencilReadMask = D3D12_DEFAULT_STENCIL_READ_MASK;
        ds.StencilWriteMask = D3D12_DEFAULT_STENCIL_WRITE_MASK;

        D3D12_GRAPHICS_PIPELINE_STATE_DESC pso{};
        pso.pRootSignature = rootSig.Get();
        pso.VS.pShaderBytecode = vsBlob->GetBufferPointer();
        pso.VS.BytecodeLength = vsBlob->GetBufferSize();
        if (gsBlob) {
            pso.GS.pShaderBytecode = gsBlob->GetBufferPointer();
            pso.GS.BytecodeLength = gsBlob->GetBufferSize();
        }
        pso.PS.pShaderBytecode = psBlob->GetBufferPointer();
        pso.PS.BytecodeLength = psBlob->GetBufferSize();
        pso.InputLayout.NumElements = (UINT)inputLayout.size();
        pso.InputLayout.pInputElementDescs =
            inputLayout.empty() ? nullptr : inputLayout.data();
        pso.BlendState = blend;
        pso.RasterizerState = rs;
        pso.DepthStencilState = ds;
        pso.PrimitiveTopologyType = psoTopologyType;
        pso.NumRenderTargets = (UINT)numRT;
        for (int i = 0; i < desc.colorCount; ++i) {
            const PipelineDesc::ColorTarget& ct = desc.colorTargets[i];
            pso.RTVFormats[i] = ct.format < 0 ? DXGI_FORMAT_UNKNOWN
                                              : toDxgiFormat(ct.format);
        }
        pso.DSVFormat = dsvFormat;
        pso.SampleDesc.Count = 1;
        pso.SampleDesc.Quality = 0;
        pso.SampleMask = UINT_MAX;
        // 诊断：打印 PSO 关键字段
        if (gLogLevel >= 3) {
            std::string descInfo =
                "inputElements=" + std::to_string(inputLayout.size()) +
                " numRT=" + std::to_string(numRT) +
                " colorCount=" + std::to_string(desc.colorCount) +
                " topology=" + std::to_string((int)desc.topology) +
                " hasDepth=" + std::to_string(desc.hasDepth) +
                " dsv=" + std::to_string((int)dsvFormat);
            for (int i = 0; i < desc.colorCount; ++i) {
                descInfo += " rt" + std::to_string(i) + "=" + std::to_string((int)pso.RTVFormats[i]);
            }
            dbgLog("createGraphicsPipeline: PSO=[%s]\n", descInfo.c_str());
        }
        // 诊断：打印 HLSL 前 400 字符，便于检查语义声明格式
        if (gLogLevel >= 3) {
            std::string vsStr((const char*)vsBytes.data(), vsBytes.size());
            std::string psStr((const char*)psBytes.data(), psBytes.size());
            int vsLen = std::min((int)vsStr.size(), 400);
            int psLen = std::min((int)psStr.size(), 400);
            dbgLog("createGraphicsPipeline: vs(%zuB)=[%.*s...]\nps(%zuB)=[%.*s...]",
                vsBytes.size(), vsLen, vsStr.c_str(), psBytes.size(), psLen, psStr.c_str());
        }
        // 详细 PSO 字段诊断（定位 E_INVALIDARG 根因）
        if (gLogLevel >= 3) {
            char buf[512];
            snprintf(buf, sizeof(buf),
                "  pso_fields: rootSig=%p vsPtr=%p vsSize=%u psPtr=%p psSize=%u "
                "inputElts=%u rtCount=%u dsvFmt=%d topType=%d "
                "blendIndep=%d depthEnable=%d depthWrite=%d depthFunc=%d",
                (void*)pso.pRootSignature,
                (void*)pso.VS.pShaderBytecode, (UINT)pso.VS.BytecodeLength,
                (void*)pso.PS.pShaderBytecode, (UINT)pso.PS.BytecodeLength,
                (UINT)pso.InputLayout.NumElements,
                (UINT)pso.NumRenderTargets, (int)pso.DSVFormat,
                (int)pso.PrimitiveTopologyType,
                (int)pso.BlendState.IndependentBlendEnable,
                (int)pso.DepthStencilState.DepthEnable,
                (int)pso.DepthStencilState.DepthWriteMask,
                (int)pso.DepthStencilState.DepthFunc);
            dbgLog(buf);
            // 打印每个输入元素的完整描述
            for (UINT i = 0; i < pso.InputLayout.NumElements; ++i) {
                const D3D12_INPUT_ELEMENT_DESC& ie = inputLayout[i];
                snprintf(buf, sizeof(buf),
                    "  inputEl[%u]: fmt=%d slot=%u offset=%u class=%u step=%u semantic=%s",
                    i, (int)ie.Format, ie.InputSlot, ie.AlignedByteOffset,
                    ie.InputSlotClass, ie.InstanceDataStepRate,
                    ie.SemanticName);
                dbgLog(buf);
            }
        }
        HRESULT h = gCtx.device->CreateGraphicsPipelineState(&pso, IID_PPV_ARGS(&out));
        if (FAILED(h)) {
            e = "createGraphicsPipeline: CreateGraphicsPipelineState hr=" + hrText(h);
            dbgLog("  === D3D12 validation messages ===");
            if (gCtx.infoQueue) {
                UINT64 count = gCtx.infoQueue->GetNumStoredMessages();
                dbgLog("  InfoQueue stored=%llu", (unsigned long long)count);
                UINT64 start = count > 64 ? count - 64 : 0;
                for (UINT64 i = start; i < count; ++i) {
                    SIZE_T len = 0;
                    if (FAILED(gCtx.infoQueue->GetMessage((UINT)i, nullptr, &len))) continue;
                    std::vector<char> buf(len > 0 ? len : 1);
                    D3D12_MESSAGE* msg = reinterpret_cast<D3D12_MESSAGE*>(buf.data());
                    if (SUCCEEDED(gCtx.infoQueue->GetMessage((UINT)i, msg, &len))) {
                        const char* sev = "?";
                        switch (msg->Severity) {
                            case D3D12_MESSAGE_SEVERITY_CORRUPTION: sev = "CORRUPTION"; break;
                            case D3D12_MESSAGE_SEVERITY_ERROR: sev = "ERROR"; break;
                            case D3D12_MESSAGE_SEVERITY_WARNING: sev = "WARNING"; break;
                            default: break;
                        }
                        dbgLog("  InfoQueue[%s] %s", sev, msg->pDescription ? msg->pDescription : "");
                    }
                }
            }
            return false;
        }
        return true;
    };

    D3D12_DEPTH_WRITE_MASK depthWrite = (desc.hasDepth && desc.depthWrite)
        ? D3D12_DEPTH_WRITE_MASK_ALL : D3D12_DEPTH_WRITE_MASK_ZERO;
    D3D12_COMPARISON_FUNC depthFunc = desc.hasDepth
        ? toD3d12Compare((uint8_t)desc.depthCompareOp) : D3D12_COMPARISON_FUNC_ALWAYS;

    // 始终同时创建两个 PSO：withDepth（DSV=D32_FLOAT）和
    // withoutDepth（DSV=UNKNOWN，depthEnable=false），以支持运行时 hasDepth 与
    // 编译时 desc.hasDepth 不一致的场景（如 pipeline/gui 编译时无深度，但渲染
    // pass 请求 hasDepth=true）。
    // 关键：withDepth 的 depthEnable/depthFunc 必须跟随 desc.hasDepth，
    // 否则无深度管线（如 GUI）会被强制开启深度测试并拿到无效 depthFunc（如 8）→ 全黑。
    bool wDepthEnable = desc.hasDepth;
    D3D12_COMPARISON_FUNC wDepthFunc = desc.hasDepth
        ? toD3d12Compare((uint8_t)desc.depthCompareOp) : D3D12_COMPARISON_FUNC_ALWAYS;
    DXGI_FORMAT depthDsv = DXGI_FORMAT_D32_FLOAT;
    if (desc.hasDepth) {
        DXGI_FORMAT mapped = toDxgiFormat(desc.depthFormat);
        if (mapped == DXGI_FORMAT_D32_FLOAT || mapped == DXGI_FORMAT_D32_FLOAT_S8X24_UINT ||
            mapped == DXGI_FORMAT_D24_UNORM_S8_UINT || mapped == DXGI_FORMAT_D16_UNORM) {
            depthDsv = mapped;
        }
    }
    if (!buildPso(depthDsv, wDepthEnable, depthWrite, wDepthFunc,
        pipeline->withDepth, err)) {
        return nullptr;
    }
    if (!buildPso(DXGI_FORMAT_UNKNOWN, false, D3D12_DEPTH_WRITE_MASK_ZERO,
        D3D12_COMPARISON_FUNC_ALWAYS, pipeline->withoutDepth, err)) {
        return nullptr;
    }
    return pipeline.release();
}

void destroyPipeline(Dx12Pipeline* pipeline) {
    DBG_LOG_DEBUG("destroyPipeline: pso=%p", (void*)pipeline);
    delete pipeline;
    DBG_LOG_DEBUG("destroyPipeline: done");
}

// ---------------------------------------------------------------------------
// P69: compute 管线（LOD 网格 GPU 生成）
//
// 根签名：b0 = 32bit root constants（可选）+ 单个描述符表（SRV t0.. 然后 UAV u0..）。
// 描述符堆按命令列表在飞槽位（3 段 ring）划分，dispatch 只覆写自己那段。
// ---------------------------------------------------------------------------
namespace {
constexpr UINT kComputeRing = 3;
}

Dx12ComputePipeline* createComputePipeline(const void* csSource, int csLen,
    int srvCount, int uavCount, int constCount, std::string& err) {
    std::lock_guard<std::mutex> pipelineCreateLock(gPipelineCreateMutex);
    if (!ensureDevice(err)) return nullptr;
    if (!csSource || csLen <= 0) { err = "createComputePipeline: empty source"; return nullptr; }
    if (srvCount < 0 || uavCount < 0 || srvCount + uavCount > 60) {
        err = "createComputePipeline: bad binding counts"; return nullptr;
    }
    if (constCount < 0) constCount = 0;
    if (constCount > 64) { err = "createComputePipeline: constCount > 64"; return nullptr; }

    std::vector<uint8_t> src((const uint8_t*)csSource,
        (const uint8_t*)csSource + (size_t)csLen);
    ComPtr<ID3DBlob> csBlob;
    if (!compileShaderBytecode(src, "compute", "cs_5_1", csBlob, err)) return nullptr;

    std::vector<D3D12_DESCRIPTOR_RANGE> ranges;
    ranges.reserve(2);
    if (srvCount > 0) {
        D3D12_DESCRIPTOR_RANGE r{};
        r.RangeType = D3D12_DESCRIPTOR_RANGE_TYPE_SRV;
        r.NumDescriptors = (UINT)srvCount;
        r.BaseShaderRegister = 0;
        r.RegisterSpace = 0;
        r.OffsetInDescriptorsFromTableStart = 0;
        ranges.push_back(r);
    }
    if (uavCount > 0) {
        D3D12_DESCRIPTOR_RANGE r{};
        r.RangeType = D3D12_DESCRIPTOR_RANGE_TYPE_UAV;
        r.NumDescriptors = (UINT)uavCount;
        r.BaseShaderRegister = 0;
        r.RegisterSpace = 0;
        r.OffsetInDescriptorsFromTableStart = (UINT)srvCount;
        ranges.push_back(r);
    }

    std::vector<D3D12_ROOT_PARAMETER> params;
    params.reserve(2);
    if (constCount > 0) {
        // 必须最先填 b0，索引固定为 0（dispatchCompute 依赖该顺序）。
        D3D12_ROOT_PARAMETER p{};
        p.ParameterType = D3D12_ROOT_PARAMETER_TYPE_32BIT_CONSTANTS;
        p.Constants.ShaderRegister = 0;
        p.Constants.RegisterSpace = 0;
        p.Constants.Num32BitValues = (UINT)constCount;
        p.ShaderVisibility = D3D12_SHADER_VISIBILITY_ALL;
        params.push_back(p);
    }
    if (!ranges.empty()) {
        D3D12_ROOT_PARAMETER p{};
        p.ParameterType = D3D12_ROOT_PARAMETER_TYPE_DESCRIPTOR_TABLE;
        p.DescriptorTable.NumDescriptorRanges = (UINT)ranges.size();
        p.DescriptorTable.pDescriptorRanges = ranges.data();
        p.ShaderVisibility = D3D12_SHADER_VISIBILITY_ALL;
        params.push_back(p);
    }

    D3D12_ROOT_SIGNATURE_DESC rsDesc{};
    rsDesc.NumParameters = (UINT)params.size();
    rsDesc.pParameters = params.empty() ? nullptr : params.data();
    rsDesc.NumStaticSamplers = 0;
    rsDesc.pStaticSamplers = nullptr;
    rsDesc.Flags = D3D12_ROOT_SIGNATURE_FLAG_NONE;

    ComPtr<ID3DBlob> rsBlob, rsErr;
    HRESULT hr = D3D12SerializeRootSignature(&rsDesc, D3D_ROOT_SIGNATURE_VERSION_1_0,
        &rsBlob, &rsErr);
    if (FAILED(hr)) {
        err = "createComputePipeline: D3D12SerializeRootSignature hr=0x" + hrText(hr);
        return nullptr;
    }
    ComPtr<ID3D12RootSignature> rootSig;
    hr = gCtx.device->CreateRootSignature(0, rsBlob->GetBufferPointer(),
        rsBlob->GetBufferSize(), IID_PPV_ARGS(&rootSig));
    if (FAILED(hr)) {
        err = "createComputePipeline: CreateRootSignature hr=0x" + hrText(hr);
        return nullptr;
    }

    D3D12_COMPUTE_PIPELINE_STATE_DESC psoDesc{};
    psoDesc.pRootSignature = rootSig.Get();
    psoDesc.CS = { csBlob->GetBufferPointer(), csBlob->GetBufferSize() };
    psoDesc.NodeMask = 0;
    psoDesc.Flags = D3D12_PIPELINE_STATE_FLAG_NONE;
    ComPtr<ID3D12PipelineState> pso;
    hr = gCtx.device->CreateComputePipelineState(&psoDesc, IID_PPV_ARGS(&pso));
    if (FAILED(hr)) {
        err = "createComputePipeline: CreateComputePipelineState hr=0x" + hrText(hr);
        return nullptr;
    }

    auto pipeline = std::make_unique<Dx12ComputePipeline>();
    pipeline->rootSig = rootSig;
    pipeline->pso = pso;
    pipeline->srvCount = srvCount;
    pipeline->uavCount = uavCount;
    pipeline->constCount = constCount;
    pipeline->inc = gCtx.device->GetDescriptorHandleIncrementSize(
        D3D12_DESCRIPTOR_HEAP_TYPE_CBV_SRV_UAV);

    const UINT perSlot = (UINT)(srvCount + uavCount);
    if (perSlot > 0) {
        D3D12_DESCRIPTOR_HEAP_DESC hd{};
        hd.Type = D3D12_DESCRIPTOR_HEAP_TYPE_CBV_SRV_UAV;
        hd.NumDescriptors = perSlot * kComputeRing;
        hd.Flags = D3D12_DESCRIPTOR_HEAP_FLAG_SHADER_VISIBLE;
        hr = gCtx.device->CreateDescriptorHeap(&hd, IID_PPV_ARGS(&pipeline->heap));
        if (FAILED(hr)) {
            err = "createComputePipeline: CreateDescriptorHeap hr=0x" + hrText(hr);
            return nullptr;
        }
    }
    dbgLogInfo("createComputePipeline: srv=%d uav=%d consts=%d pso=%p",
        srvCount, uavCount, constCount, (void*)pipeline->pso.Get());
    return pipeline.release();
}

void destroyComputePipeline(Dx12ComputePipeline* pipeline) {
    DBG_LOG_DEBUG("destroyComputePipeline: pso=%p", (void*)pipeline);
    delete pipeline;
}

bool dispatchCompute(CommandContext* ctx, Dx12ComputePipeline* pipeline,
    const int* constants, int constCount, const ComputeBinding* srvs, int srvCount,
    const ComputeBinding* uavs, int uavCount, int groupX, int groupY, int groupZ,
    std::string& err) {
    if (!ctx || !ctx->listOpen) { err = "dispatchCompute: no open command list"; return false; }
    if (!pipeline || !pipeline->pso || !pipeline->rootSig) {
        err = "dispatchCompute: invalid pipeline"; return false;
    }
    if (srvCount != pipeline->srvCount || uavCount != pipeline->uavCount) {
        err = "dispatchCompute: binding count mismatch"; return false;
    }
    if (constCount < 0) constCount = 0;
    if (constCount > pipeline->constCount) constCount = pipeline->constCount;
    if (constCount > 0 && !constants) {
        err = "dispatchCompute: null constants"; return false;
    }
    const UINT perSlot = (UINT)(pipeline->srvCount + pipeline->uavCount);
    if (perSlot == 0 || !pipeline->heap) {
        err = "dispatchCompute: pipeline has no bindings"; return false;
    }

    const UINT slot = ctx->currentListSlot % kComputeRing;
    const UINT baseIndex = slot * perSlot;
    D3D12_CPU_DESCRIPTOR_HANDLE cpu =
        pipeline->heap->GetCPUDescriptorHandleForHeapStart();
    cpu.ptr += (SIZE_T)baseIndex * pipeline->inc;
    D3D12_GPU_DESCRIPTOR_HANDLE gpu =
        pipeline->heap->GetGPUDescriptorHandleForHeapStart();
    gpu.ptr += (UINT64)baseIndex * pipeline->inc;

    // 写本槽位描述符：先 SRV（t0..），再 UAV（u0..）。
    for (int i = 0; i < srvCount; ++i) {
        const ComputeBinding& b = srvs[i];
        D3D12_CPU_DESCRIPTOR_HANDLE dst = cpu;
        dst.ptr += (SIZE_T)i * pipeline->inc;
        if (b.view) {
            // 纹理 SRV：直接复制 view 已经建好的描述符（和图形管线同一套），
            // 再把源纹理切到非像素着色器可读状态——compute 里读深度/颜色图。
            if (b.view->kind != Dx12Object::Kind::TextureView
                || b.view->cpuHandle.ptr == 0 || !b.view->sourceTexture) {
                err = "dispatchCompute: invalid texture srv binding"; return false;
            }
            if (b.view->sourceTexture->heapType == D3D12_HEAP_TYPE_DEFAULT) {
                transitionTextureTo(ctx, b.view->sourceTexture,
                    D3D12_RESOURCE_STATE_NON_PIXEL_SHADER_RESOURCE);
            }
            gCtx.device->CopyDescriptorsSimple(1, dst, b.view->cpuHandle,
                D3D12_DESCRIPTOR_HEAP_TYPE_CBV_SRV_UAV);
            continue;
        }
        if (!b.buffer || !b.buffer->resource || b.count <= 0 || b.stride <= 0) {
            err = "dispatchCompute: invalid srv binding"; return false;
        }
        // UPLOAD/READBACK 堆的资源必须常驻初始态（GENERIC_READ / COPY_DEST），
        // D3D12 不允许对它们发 state transition；只有 DEFAULT 堆才需要切到 SRV。
        if (b.buffer->heapType == D3D12_HEAP_TYPE_DEFAULT) {
            transitionBufferTo(ctx, b.buffer, D3D12_RESOURCE_STATE_NON_PIXEL_SHADER_RESOURCE);
        }
        D3D12_SHADER_RESOURCE_VIEW_DESC sd{};
        sd.Format = DXGI_FORMAT_UNKNOWN;
        sd.ViewDimension = D3D12_SRV_DIMENSION_BUFFER;
        sd.Shader4ComponentMapping = D3D12_DEFAULT_SHADER_4_COMPONENT_MAPPING;
        sd.Buffer.FirstElement = (UINT64)b.offset;
        sd.Buffer.NumElements = (UINT)b.count;
        sd.Buffer.StructureByteStride = (UINT)b.stride;
        sd.Buffer.Flags = D3D12_BUFFER_SRV_FLAG_NONE;
        gCtx.device->CreateShaderResourceView(b.buffer->resource.Get(), &sd, dst);
    }
    for (int i = 0; i < uavCount; ++i) {
        const ComputeBinding& b = uavs[i];
        if (!b.buffer || !b.buffer->resource || b.count <= 0 || b.stride <= 0) {
            err = "dispatchCompute: invalid uav binding"; return false;
        }
        transitionBufferTo(ctx, b.buffer, D3D12_RESOURCE_STATE_UNORDERED_ACCESS);
        D3D12_UNORDERED_ACCESS_VIEW_DESC ud{};
        ud.Format = DXGI_FORMAT_UNKNOWN;
        ud.ViewDimension = D3D12_UAV_DIMENSION_BUFFER;
        ud.Buffer.FirstElement = (UINT64)b.offset;
        ud.Buffer.NumElements = (UINT)b.count;
        ud.Buffer.StructureByteStride = (UINT)b.stride;
        ud.Buffer.CounterOffsetInBytes = 0;
        ud.Buffer.Flags = D3D12_BUFFER_UAV_FLAG_NONE;
        D3D12_CPU_DESCRIPTOR_HANDLE dst = cpu;
        dst.ptr += (SIZE_T)(srvCount + i) * pipeline->inc;
        gCtx.device->CreateUnorderedAccessView(b.buffer->resource.Get(), nullptr, &ud, dst);
    }

    ID3D12DescriptorHeap* heaps[] = { pipeline->heap.Get() };
    ctx->commandList->SetDescriptorHeaps(1, heaps);
    ctx->commandList->SetComputeRootSignature(pipeline->rootSig.Get());
    ctx->commandList->SetPipelineState(pipeline->pso.Get());
    if (pipeline->constCount > 0) {
        ctx->commandList->SetComputeRoot32BitConstants(0, (UINT)constCount,
            constants, 0);
    }
    ctx->commandList->SetComputeRootDescriptorTable(
        pipeline->constCount > 0 ? 1 : 0, gpu);
    ctx->commandList->Dispatch(
        (UINT)std::max(0, groupX), (UINT)std::max(0, groupY), (UINT)std::max(0, groupZ));

    // UAV 写完之后立刻可能被当作顶点/索引缓冲读取（同一个命令列表内），
    // 显式插 UAV barrier 保证写入对后续读取可见。
    for (int i = 0; i < uavCount; ++i) {
        if (!uavs[i].buffer || !uavs[i].buffer->resource) continue;
        D3D12_RESOURCE_BARRIER ub{};
        ub.Type = D3D12_RESOURCE_BARRIER_TYPE_UAV;
        ub.UAV.pResource = uavs[i].buffer->resource.Get();
        ctx->commandList->ResourceBarrier(1, &ub);
    }

    // 恢复图形描述符堆并作废 setPipeline 快速路径缓存（根签名已换成 compute 的）。
    if (gCtx.drawHeap) {
        ID3D12DescriptorHeap* drawHeaps[] = { gCtx.drawHeap.Get(), gCtx.drawSamplerHeap.Get() };
        ctx->commandList->SetDescriptorHeaps(2, drawHeaps);
    }
    ctx->cachedPso = nullptr;
    ctx->currentPipeline = nullptr;
    return true;
}

// ---------------------------------------------------------------------------
// P6: draw 命令录制（渲染 pass 内）
// ---------------------------------------------------------------------------

bool setPipeline(CommandContext* ctx, Dx12Pipeline* pipeline, bool hasDepth, std::string& err) {
    if (!ctx || !ctx->listOpen) { err = "setPipeline: no open command list"; return false; }
    if (!pipeline) { err = "setPipeline: null pipeline"; return false; }
    ID3D12PipelineState* pso = hasDepth ? pipeline->withDepth.Get() : pipeline->withoutDepth.Get();
    if (!pso) pso = pipeline->withDepth.Get();  // 无深度渲染但管线未建 withoutDepth 时回退
    if (!pipeline->rootSignature) { err = "setPipeline: null root signature"; return false; }
    // P64：快速路径——同一命令列表内重复设置同一 PSO 时，root signature / PSO /
    // topology 三者均未变，跳过 3 次驱动调用（GUI/串行路径同一管线连续 draw 常见）。
    // 比较 PSO 裸指针：管线被销毁重建会得到新的 ID3D12PipelineState，不会误命中。
    if (pso == ctx->cachedPso) {
        ctx->currentPipeline = pipeline;  // 保持 setVertexBuffer 的 stride 修正
        return true;
    }
    // P6 崩溃修复（第 5 轮）：D3D12 规定使用任何 root 参数（SetGraphicsRootDescriptorTable
    // 等）前必须先 SetGraphicsRootSignature。此前缺失 → UMD 首次真实 draw 时对 NULL root
    // signature 解引用崩溃（hs_err：NVIDIA UMD 内读 NULL+0x2b88，AV，PC 0x7ffcd70e8fa3）。
    ctx->commandList->SetGraphicsRootSignature(pipeline->rootSignature.Get());
    ctx->commandList->SetPipelineState(pso);
    ctx->currentPipeline = pipeline;
    ctx->cachedPso = pso;
    // P6 纯色黑屏修复：D3D12 命令列表初始 topology 是 UNDEFINED，必须显式
    // IASetPrimitiveTopology，否则 GPU 丢弃全部图元（只有 clear 色可见）。
    D3D12_PRIMITIVE_TOPOLOGY topo = toPrimitiveTopology(pipeline->topology);
    ctx->commandList->IASetPrimitiveTopology(topo);
    // P27：setPipeline 每 draw 调用一次（可上万次/帧），降级为 DEBUG 日志。
    DBG_LOG_DEBUG("setPipeline rootSig=%p pso=%p hasDepth=%d topoOrdinal=%d topo=%d",
        (void*)pipeline->rootSignature.Get(), (void*)pso, (int)hasDepth,
        (int)pipeline->topology, (int)topo);
    return true;
}

bool setScissor(CommandContext* ctx, int x, int y, int w, int h, std::string& err) {
    if (!ctx || !ctx->listOpen) { err = "setScissor: no open command list"; return false; }
    D3D12_RECT rect{ (LONG)x, (LONG)y, (LONG)x + w, (LONG)y + h };
    ctx->commandList->RSSetScissorRects(1, &rect);
    return true;
}

bool setVertexBuffer(CommandContext* ctx, int slot, Dx12Object* buffer, long long offset, int stride, std::string& err) {
    if (!ctx || !ctx->listOpen) { err = "setVertexBuffer: no open command list"; return false; }
    if (slot < 0 || slot >= 16) { err = "setVertexBuffer: slot out of range"; return false; }
    if (!buffer || buffer->kind != Dx12Object::Kind::Buffer) {
        err = "setVertexBuffer: invalid buffer handle"; return false;
    }
    if (offset < 0 || offset >= buffer->size) { err = "setVertexBuffer: offset out of bounds"; return false; }
    transitionBufferTo(ctx, buffer, D3D12_RESOURCE_STATE_VERTEX_AND_CONSTANT_BUFFER);
    // P6：使用管线中记录的修正 stride（覆盖 Java 传入的错误值）
    UINT effectiveStride = (UINT)stride;
    if (ctx->currentPipeline && ctx->currentPipeline->vertexStrides.count(slot))
        effectiveStride = ctx->currentPipeline->vertexStrides[slot];
    D3D12_VERTEX_BUFFER_VIEW vb{};
    vb.BufferLocation = buffer->resource->GetGPUVirtualAddress() + (UINT64)offset;
    vb.SizeInBytes = (UINT)(buffer->size - offset);
    vb.StrideInBytes = effectiveStride;
    ctx->commandList->IASetVertexBuffers((UINT)slot, 1, &vb);
    // P6 诊断：确认每帧 draw 前确实绑定了顶点缓冲（内容尺寸/stride）。
    DBG_LOG_DEBUG("setVertexBuffer: slot=%d buf=%p size=%lld off=%lld javaStride=%d effStride=%d heap=%d",
        slot, (void*)buffer, (long long)buffer->size, (long long)offset,
        (int)stride, (int)effectiveStride, (int)buffer->heapType);
#ifdef DIAG_READBACK_COLOR_TEX
    // P20 诊断：每次 drawIndexed 立即读回顶点前 16 floats，不依赖频率计数。
    // 与 beginRenderPass color target 日志配合，确认顶点数据非零。
    {
        static bool vb_done = false;
        if (!vb_done) {
            vb_done = true;
            dbgLog("setVB[diag]: reading vertex buffer first 16 floats (%lld bytes)",
                (long long)std::min<long long>(buffer->size - offset, 128));
            dbgReadbackBufferBytes(buffer, offset < 0 ? 0 : offset, 128, "vb_once");
        }
    }
#endif
    return true;
}

bool setIndexBuffer(CommandContext* ctx, Dx12Object* buffer, int indexType, std::string& err) {
    if (!ctx || !ctx->listOpen) { err = "setIndexBuffer: no open command list"; return false; }
    if (!buffer || buffer->kind != Dx12Object::Kind::Buffer) {
        err = "setIndexBuffer: invalid buffer handle"; return false;
    }
    transitionBufferTo(ctx, buffer, D3D12_RESOURCE_STATE_INDEX_BUFFER);
    D3D12_INDEX_BUFFER_VIEW ib{};
    ib.BufferLocation = buffer->resource->GetGPUVirtualAddress();
    ib.SizeInBytes = (UINT)buffer->size;
    ib.Format = indexType == 1 ? DXGI_FORMAT_R32_UINT : DXGI_FORMAT_R16_UINT;
    ctx->commandList->IASetIndexBuffer(&ib);
    // P6 诊断：确认每帧 draw 前确实绑定了索引缓冲（内容尺寸/索引宽度）。
    DBG_LOG_DEBUG("setIndexBuffer: buf=%p size=%lld idxWidth=%d heap=%d",
        (void*)buffer, (long long)buffer->size, indexType == 1 ? 4 : 2,
        (int)buffer->heapType);
    return true;
}

bool pushDescriptors(CommandContext* ctx, const std::vector<DrawBinding>& bindings, std::string& err) {
    if (!ctx || !ctx->listOpen) { err = "pushDescriptors: no open command list"; return false; }
    UINT count = (UINT)bindings.size();
    if (count == 0) return true;
    // B：CBV 走 root descriptor（不占堆槽位），SRV / UAV 都需要写瞬时描述符堆。
    UINT cbvCount = 0;
    UINT srvCount = 0;
    UINT uavCount = 0;
    for (const DrawBinding& b : bindings) {
        if (b.type == 0) {
            ++cbvCount;
        } else if (b.type == 5) {
            ++uavCount;
        } else {
            ++srvCount;
        }
    }
    if (ctx->nextDrawSlot + srvCount + uavCount > syncRingCapacity()) {
        // 诊断：带上槽位画像，便于定位是哪条路径的 burst 超限（图集上传等）。
        err = "pushDescriptors: draw descriptor heap exhausted for this frame (next="
            + std::to_string((long long)ctx->nextDrawSlot)
            + " need=" + std::to_string((long long)(srvCount + uavCount))
            + " cap=" + std::to_string((long long)syncRingCapacity())
            + " section=" + std::to_string((long long)kDrawHeapPerFrame)
            + " fence=" + std::to_string((long long)ctx->fenceValue) + ")";
        return false;
    }
    // P16 诊断：每帧首 pushDescriptors 打印 binding 数量（确认 uniform/texture 被推送）
    static int pdFrameCount = 0;
    if ((int)ctx->fenceValue != pdFrameCount) {
        pdFrameCount = (int)ctx->fenceValue;
        dbgLogDebug("pushDescriptors[%llu]: count=%u firstBuf=%p firstView=%p",
            (unsigned long long)ctx->fenceValue, count,
            (void*)(count > 0 ? (void*)bindings[0].buffer : nullptr),
            (void*)(count > 0 ? (void*)bindings[0].view : nullptr));
        // P21 诊断：打印每个 binding 的 buffer/offset，定位 UBO shader 读取偏移
        for (UINT j = 0; j < count && j < 8; ++j) {
            const DrawBinding& bj = bindings[j];
            const char* tname = bj.type == 0 ? "CBV" : bj.type == 1 ? "SRV" : bj.type == 2 ? "BUF" : "?";
            dbgLogDebug("pushDesc BIND[%u]: type=%s buf=%p off=%lld len=%lld view=%p heap=%d",
                (unsigned)j, tname,
                (void*)(bj.buffer ? bj.buffer : nullptr),
                (long long)bj.offset, (long long)bj.length,
                (void*)(bj.view ? bj.view : nullptr),
                (int)(bj.buffer ? bj.buffer->heapType : -1));
        }
    }
    SIZE_T base = (SIZE_T)(ctx->drawHeapSlotBase + ctx->nextDrawSlot) * gCtx.drawInc;
    D3D12_CPU_DESCRIPTOR_HANDLE cpu = gCtx.drawHeap->GetCPUDescriptorHandleForHeapStart();
    cpu.ptr += base;
    // 稠密编号：cbvIdx -> root 参数索引；srvIdx -> SRV 堆槽 / SRV 表内序号；
    // uavIdx -> UAV 堆槽（紧跟在 SRV 槽之后）/ UAV 表内序号。
    UINT cbvIdx = 0;
    UINT srvIdx = 0;
    UINT uavIdx = 0;
    for (UINT i = 0; i < count; ++i) {
        const DrawBinding& b = bindings[i];
        DBG_LOG_DEBUG("pushDesc[%u] type=%d buf=%p view=%p off=%lld len=%lld texel=%d",
            (unsigned)i, (int)b.type, (void*)b.buffer, (void*)b.view,
            (long long)b.offset, (long long)b.length, b.texelFormat);
        switch (b.type) {
            case 0: {  // CBV -> root descriptor（地址烘焙进命令列表，不写描述符堆）
                if (!b.buffer || b.buffer->kind != Dx12Object::Kind::Buffer || !b.buffer->resource) {
                    dbgLog("pushDesc[%u] INVALID CBV buffer", (unsigned)i);
                    err = "pushDescriptors: invalid buffer for CBV entry " + std::to_string(i);
                    return false;
                }
                transitionBufferTo(ctx, b.buffer, D3D12_RESOURCE_STATE_VERTEX_AND_CONSTANT_BUFFER);
                D3D12_GPU_VIRTUAL_ADDRESS va =
                    b.buffer->resource->GetGPUVirtualAddress() + (UINT64)b.offset;
                // P20：诊断 CBV 地址（每帧首 pushDescriptors 打印）
                static UINT64 lastPdFrame = 0;
                if ((UINT64)ctx->fenceValue != lastPdFrame) {
                    lastPdFrame = (UINT64)ctx->fenceValue;
                    dbgLogDebug("pushDesc CBV[%u]: bufGVA=%llx off=%lld rootVA=%llx heap=%d",
                        (unsigned)i,
                        (unsigned long long)b.buffer->resource->GetGPUVirtualAddress(),
                        (long long)b.offset,
                        (unsigned long long)va,
                        (int)b.buffer->heapType);
                    // P21：额外诊断 binding[1]（DynamicTransforms UBO）的 offset，确认 shader 读取位置
                    if (i == 0 && count > 1) {
                        const DrawBinding& b1 = bindings[1];
                        dbgLogDebug("pushDesc UBO_BIND[1]: bufGVA=%llx off=%lld len=%lld heap=%d",
                            (unsigned long long)b1.buffer ? (unsigned long long)b1.buffer->resource->GetGPUVirtualAddress() : 0ULL,
                            (long long)b1.offset, (long long)b1.length,
                            (int)(b1.buffer ? b1.buffer->heapType : -1));
                    }
                }
                ctx->commandList->SetGraphicsRootConstantBufferView(cbvIdx, va);
                ++cbvIdx;
                break;
            }
            case 7:   // type=7：SRV + 线性/WRAP 静态采样器（3D 噪声卷）
            case 3:   // type=3：SRV + 线性/CLAMP 静态采样器（光影包路径）
            case 1: {  // SRV：复制 texture view 的现有描述符
                D3D12_CPU_DESCRIPTOR_HANDLE dst{ cpu.ptr + (SIZE_T)srvIdx * gCtx.drawInc };
                if (!b.view || b.view->cpuHandle.ptr == 0) {
                    dbgLog("pushDesc[%u] INVALID view", (unsigned)i);
                    err = "pushDescriptors: missing view for SRV entry " + std::to_string(i);
                    return false;
                }
                // 关键修复：普通纹理（字体/logo/panorama 等）上传后处于 COMMON，
                // 采样前必须显式 transition 到 SHADER_RESOURCE，否则 D3D12 在
                // COMMON 状态采样是未定义行为（NVIDIA 驱动静默返回黑）→ 全黑屏。
                if (b.view->sourceTexture) {
                    if (b.view->sourceTexture->usage & 16) {
                        dbgLogDebug("pushDesc SRV: CUBE view=%p srcTex=%p -> SHADER_RESOURCE",
                            (void*)b.view, (void*)b.view->sourceTexture);
                    }
                    transitionTextureTo(ctx, b.view->sourceTexture,
                        D3D12_RESOURCE_STATE_NON_PIXEL_SHADER_RESOURCE
                            | D3D12_RESOURCE_STATE_PIXEL_SHADER_RESOURCE);
#if 1
                    // P20 诊断：首次 SRV 绑定读回纹理像素，确认纹理内容是否非空。
                    // deviceWaitIdle 开销大，仅首次执行（static 标志）。DEBUG 模式（gLogLevel>=3）才启用。
                    if (gLogLevel >= 3) {
                        static bool srk_done = false;
                        if (!srk_done) {
                            srk_done = true;
                            dbgLog("pushDesc SRV[0]: reading back sourceTexture pixels (may block)");
                            dbgReadbackTexturePixels(b.view->sourceTexture, "srv_tex_readback");
                        }
                    }
                    // P29 诊断：跟踪字体纹理（256×256 RGBA8）并每 30 帧读回一次，
                    // 验证字形数据是否正确上传到字体纹理。DEBUG 模式（gLogLevel>=3）才启用。
                    if (gLogLevel >= 3) {
                        static Dx12Object* fontTex = nullptr;
                        static int fontPdFrame = -1;
                        ID3D12Resource* rsrc = b.view->sourceTexture->resource.Get();
                        if (rsrc) {
                            D3D12_RESOURCE_DESC td = rsrc->GetDesc();
                            if (td.Width == 256 && td.Height == 256 &&
                                (b.view->sourceTexture->dxgiFormat == DXGI_FORMAT_R8G8B8A8_UNORM ||
                                 b.view->sourceTexture->dxgiFormat == DXGI_FORMAT_R8_UNORM)) {
                                if (fontTex != b.view->sourceTexture) {
                                    fontTex = b.view->sourceTexture;
                                    dbgLog("pushDesc SRV[diag]: font tex detected fmt=%d",
                                        (int)b.view->sourceTexture->dxgiFormat);
                                }
                            }
                        }
                        if (fontTex && ((int)ctx->fenceValue - fontPdFrame) >= 30) {
                            fontPdFrame = (int)ctx->fenceValue;
                            dbgLog("pushDesc SRV[diag]: periodic font tex readback (fence=%llu)",
                                (unsigned long long)ctx->fenceValue);
                            dbgReadbackTexturePixels(fontTex, "font_tex_readback");
                        }
                    }
#endif
                }
                gCtx.device->CopyDescriptorsSimple(1, dst, b.view->cpuHandle,
                    D3D12_DESCRIPTOR_HEAP_TYPE_CBV_SRV_UAV);
                ++srvIdx;
                break;
            }
            case 2: {  // SRV：texel buffer
                D3D12_CPU_DESCRIPTOR_HANDLE dst{ cpu.ptr + (SIZE_T)srvIdx * gCtx.drawInc };
                if (!b.buffer || b.buffer->kind != Dx12Object::Kind::Buffer || !b.buffer->resource) {
                    dbgLog("pushDesc[%u] INVALID texel buffer", (unsigned)i);
                    err = "pushDescriptors: invalid texel buffer handle";
                    return false;
                }
                transitionBufferTo(ctx, b.buffer,
                    D3D12_RESOURCE_STATE_NON_PIXEL_SHADER_RESOURCE
                        | D3D12_RESOURCE_STATE_PIXEL_SHADER_RESOURCE);
                D3D12_SHADER_RESOURCE_VIEW_DESC srv{};
                srv.Format = toDxgiFormat(b.texelFormat);
                if (srv.Format == DXGI_FORMAT_UNKNOWN) {
                    err = "pushDescriptors: unsupported texel buffer format " + std::to_string(b.texelFormat);
                    return false;
                }
                srv.ViewDimension = D3D12_SRV_DIMENSION_BUFFER;
                srv.Shader4ComponentMapping = D3D12_DEFAULT_SHADER_4_COMPONENT_MAPPING;
                UINT elementBytes = std::max<UINT>(1u, blockSizeFor(srv.Format));
                srv.Buffer.FirstElement = (UINT)(b.offset / elementBytes);
                srv.Buffer.NumElements = (UINT)(b.length / elementBytes);
                gCtx.device->CreateShaderResourceView(b.buffer->resource.Get(), &srv, dst);
                ++srvIdx;
                break;
            }
            default:
                if (b.type == 5) {  // UAV：结构化缓冲（SSBO）
                    D3D12_CPU_DESCRIPTOR_HANDLE dst{
                        cpu.ptr + (SIZE_T)(srvCount + uavIdx) * gCtx.drawInc };
                    if (!b.buffer || b.buffer->kind != Dx12Object::Kind::Buffer
                        || !b.buffer->resource) {
                        err = "pushDescriptors: invalid buffer for UAV entry " + std::to_string(i);
                        return false;
                    }
                    if (!(b.buffer->usage & kBufferUsageUav)) {
                        err = "pushDescriptors: UAV buffer was not created with kBufferUsageUav (1024)";
                        return false;
                    }
                    transitionBufferTo(ctx, b.buffer, D3D12_RESOURCE_STATE_UNORDERED_ACCESS);
                    const UINT stride = (UINT)std::max(1, b.texelFormat);
                    D3D12_UNORDERED_ACCESS_VIEW_DESC uav{};
                    uav.Format = DXGI_FORMAT_UNKNOWN;
                    uav.ViewDimension = D3D12_UAV_DIMENSION_BUFFER;
                    uav.Buffer.FirstElement = (UINT)(b.offset / stride);
                    uav.Buffer.NumElements = (UINT)(b.length / stride);
                    uav.Buffer.StructureByteStride = stride;
                    uav.Buffer.CounterOffsetInBytes = 0;
                    uav.Buffer.Flags = D3D12_BUFFER_UAV_FLAG_NONE;
                    gCtx.device->CreateUnorderedAccessView(b.buffer->resource.Get(),
                        nullptr, &uav, dst);
                    ++uavIdx;
                    break;
                }
                if (b.type == 6) {  // SRV：结构化缓冲（SSBO 只读）
                    D3D12_CPU_DESCRIPTOR_HANDLE dst{ cpu.ptr + (SIZE_T)srvIdx * gCtx.drawInc };
                    if (!b.buffer || b.buffer->kind != Dx12Object::Kind::Buffer
                        || !b.buffer->resource) {
                        err = "pushDescriptors: invalid buffer for structured SRV entry "
                            + std::to_string(i);
                        return false;
                    }
                    transitionBufferTo(ctx, b.buffer,
                        D3D12_RESOURCE_STATE_NON_PIXEL_SHADER_RESOURCE
                            | D3D12_RESOURCE_STATE_PIXEL_SHADER_RESOURCE);
                    const UINT stride = (UINT)std::max(1, b.texelFormat);
                    D3D12_SHADER_RESOURCE_VIEW_DESC srv{};
                    srv.Format = DXGI_FORMAT_UNKNOWN;
                    srv.ViewDimension = D3D12_SRV_DIMENSION_BUFFER;
                    srv.Shader4ComponentMapping = D3D12_DEFAULT_SHADER_4_COMPONENT_MAPPING;
                    srv.Buffer.FirstElement = (UINT)(b.offset / stride);
                    srv.Buffer.NumElements = (UINT)(b.length / stride);
                    srv.Buffer.StructureByteStride = stride;
                    srv.Buffer.Flags = D3D12_BUFFER_SRV_FLAG_NONE;
                    gCtx.device->CreateShaderResourceView(b.buffer->resource.Get(),
                        &srv, dst);
                    ++srvIdx;
                    break;
                }
                err = "pushDescriptors: unknown binding type " + std::to_string(b.type);
                return false;
        }
    }
    ctx->nextDrawSlot += srvCount + uavCount;
    // SRV 表位于 root 参数索引 cbvCount（在 CBV root descriptor 之后），
    // UAV 表紧随其后（cbvCount + 1，仅当本管线存在 SRV 表时偏移 1）。
    // gpuRoot 必须指向本帧实际写入位置（ring buffer 偏移 base），
    // 而不是 heap 起始处。否则多帧飞环时每帧的命令列表都把根表绑定到
    // 同一 GPU 地址（heap start），导致 GPU 读到前帧残留的描述符 → 黑屏。
    if (srvCount > 0) {
        D3D12_GPU_DESCRIPTOR_HANDLE gpuRoot =
            gCtx.drawHeap->GetGPUDescriptorHandleForHeapStart();
        gpuRoot.ptr += base;
        // P20：诊断 root descriptor table 绑定地址（指向本帧写入位置）
        static UINT64 lastGpuFrame = 0;
        if ((UINT64)ctx->fenceValue != lastGpuFrame) {
            lastGpuFrame = (UINT64)ctx->fenceValue;
            dbgLogDebug("pushDesc SET_ROOT_TABLE[%u]: heapBase=%llx writeBase=%llx slotCount=%u",
                cbvCount,
                (unsigned long long)gCtx.drawHeap->GetGPUDescriptorHandleForHeapStart().ptr,
                (unsigned long long)base, (unsigned)srvCount);
        }
        ctx->commandList->SetGraphicsRootDescriptorTable(cbvCount, gpuRoot);
    }
    if (uavCount > 0) {
        D3D12_GPU_DESCRIPTOR_HANDLE gpuRoot =
            gCtx.drawHeap->GetGPUDescriptorHandleForHeapStart();
        gpuRoot.ptr += base + (SIZE_T)srvCount * gCtx.drawInc;
        ctx->commandList->SetGraphicsRootDescriptorTable(
            cbvCount + (srvCount > 0 ? 1u : 0u), gpuRoot);
        // UAV 之间的写后读必须显式插 UAV barrier（状态过渡不覆盖这一语义）。
        for (UINT i = 0; i < count; ++i) {
            const DrawBinding& b = bindings[i];
            if (b.type != 5 || !b.buffer || !b.buffer->resource) continue;
            D3D12_RESOURCE_BARRIER barrier{};
            barrier.Type = D3D12_RESOURCE_BARRIER_TYPE_UAV;
            barrier.Flags = D3D12_RESOURCE_BARRIER_FLAG_NONE;
            barrier.UAV.pResource = b.buffer->resource.Get();
            ctx->commandList->ResourceBarrier(1, &barrier);
        }
    }
    return true;
}

// ---------------------------------------------------------------------------
// P33 async：把瞬时描述符写到 drawHeap 的绝对槽位（worker 分区区域内）。
// 不做 transition（bundle 内禁止 ResourceBarrier），调用方须先在主列表上过渡。
// ---------------------------------------------------------------------------
namespace {

// 绝对槽位 -> drawHeap 的 CPU 句柄。
D3D12_CPU_DESCRIPTOR_HANDLE drawHeapCpuSlot(UINT slot) {
    D3D12_CPU_DESCRIPTOR_HANDLE h = gCtx.drawHeap->GetCPUDescriptorHandleForHeapStart();
    h.ptr += (SIZE_T)slot * gCtx.drawInc;
    return h;
}

bool drawHeapSlotInRange(UINT slot, const char* what, std::string& err) {
    if (!gCtx.drawHeap || !gCtx.device) {
        err = std::string(what) + ": drawHeap/device not ready";
        return false;
    }
    if (slot >= (UINT)gCtx.drawHeap->GetDesc().NumDescriptors) {
        err = std::string(what) + ": slot out of range";
        return false;
    }
    return true;
}

}  // namespace

bool writeCBVToDrawHeap(UINT slot, Dx12Object* buf, long long offset, long long size,
    std::string& err) {
    if (!drawHeapSlotInRange(slot, "writeCBVToDrawHeap", err)) return false;
    if (!buf || buf->kind != Dx12Object::Kind::Buffer || !buf->resource) {
        err = "writeCBVToDrawHeap: invalid buffer";
        return false;
    }
    D3D12_CONSTANT_BUFFER_VIEW_DESC cbv{};
    cbv.BufferLocation = buf->resource->GetGPUVirtualAddress() + (UINT64)offset;
    UINT64 cbvSize = (UINT64)size;
    cbvSize = (cbvSize + 255) & ~255ULL;
    if (cbvSize == 0) cbvSize = 256;
    cbv.SizeInBytes = (UINT)cbvSize;
    gCtx.device->CreateConstantBufferView(&cbv, drawHeapCpuSlot(slot));
    return true;
}

bool writeTextureSRVToDrawHeap(UINT slot, Dx12Object* view, std::string& err) {
    if (!drawHeapSlotInRange(slot, "writeTextureSRVToDrawHeap", err)) return false;
    if (!view || view->cpuHandle.ptr == 0) {
        err = "writeTextureSRVToDrawHeap: invalid texture view";
        return false;
    }
    gCtx.device->CopyDescriptorsSimple(1, drawHeapCpuSlot(slot), view->cpuHandle,
        D3D12_DESCRIPTOR_HEAP_TYPE_CBV_SRV_UAV);
    return true;
}

bool writeBufferSRVToDrawHeap(UINT slot, Dx12Object* buf, long long offset,
    long long length, int texelFormat, std::string& err) {
    if (!drawHeapSlotInRange(slot, "writeBufferSRVToDrawHeap", err)) return false;
    if (!buf || buf->kind != Dx12Object::Kind::Buffer || !buf->resource) {
        err = "writeBufferSRVToDrawHeap: invalid buffer";
        return false;
    }
    D3D12_SHADER_RESOURCE_VIEW_DESC srv{};
    srv.Format = toDxgiFormat(texelFormat);
    if (srv.Format == DXGI_FORMAT_UNKNOWN) {
        err = "writeBufferSRVToDrawHeap: unsupported texel buffer format "
            + std::to_string(texelFormat);
        return false;
    }
    srv.ViewDimension = D3D12_SRV_DIMENSION_BUFFER;
    srv.Shader4ComponentMapping = D3D12_DEFAULT_SHADER_4_COMPONENT_MAPPING;
    UINT elementBytes = std::max<UINT>(1u, blockSizeFor(srv.Format));
    srv.Buffer.FirstElement = (UINT)((UINT64)offset / elementBytes);
    srv.Buffer.NumElements = (UINT)((UINT64)length / elementBytes);
    gCtx.device->CreateShaderResourceView(buf->resource.Get(), &srv, drawHeapCpuSlot(slot));
    return true;
}

bool drawIndexedInstanced(CommandContext* ctx, UINT indexCount, UINT instanceCount,
    INT startIndexLocation, INT baseVertexLocation, UINT startInstanceLocation, std::string& err) {
    if (!ctx || !ctx->listOpen) { err = "drawIndexed: no open command list"; return false; }
    if (!ctx->inRenderPass) { err = "drawIndexed: no open render pass"; return false; }
    if (ctx->currentPipeline && ctx->currentPipeline->suppressDraw) return true;
    // P17 诊断：每次 drawIndexed 都记录（验证 GUI pass 是否有实际 draw call）
    // 使用静态计数器区分同一 command list 内的多个 pass（如 512x256 + 854x480）
    static UINT64 lastFence = 0;
    static int passCount = 0;
    if (ctx->fenceValue != lastFence) {
        lastFence = ctx->fenceValue;
        passCount = 0;
    }
    passCount++;
    // P27：drawIndexed 每 draw 一次（重帧上万次），降级为 DEBUG 日志。
    if (indexCount == 0) {
        DBG_LOG_DEBUG("drawIndexed[%llu] PASS#%d: ZERO-COUNT (skip) topo=%d",
            (unsigned long long)ctx->fenceValue, passCount,
            (int)(ctx->currentPipeline ? ctx->currentPipeline->topology : -1));
    } else {
        DBG_LOG_DEBUG("drawIndexed[%llu] PASS#%d: count=%u inst=%u first=%d base=%d topo=%d",
            (unsigned long long)ctx->fenceValue, passCount, indexCount, instanceCount,
            startIndexLocation, baseVertexLocation,
            (int)(ctx->currentPipeline ? ctx->currentPipeline->topology : -1));
    }
    // P17：标记当前 render pass 的所有 color target 为"已写入"
    for (size_t i = 0; i < ctx->activeColorTargets.size(); ++i) {
        if (i < ctx->activeColorTargetsTouched.size())
            ctx->activeColorTargetsTouched[i] = true;
    }
    ctx->colorTargetsWritten = true;
    DBG_LOG_DEBUG("drawIndexed[%llu] colorTargetsWritten -> %d",
        (unsigned long long)ctx->fenceValue, (int)ctx->colorTargetsWritten);
    ctx->commandList->DrawIndexedInstanced(indexCount, instanceCount,
        startIndexLocation, baseVertexLocation, startInstanceLocation);
#ifdef DIAG_READBACK_COLOR_TEX
    // P20 诊断：drawIndexed 后立即读回 color target，确认绘制是否写入像素。
    // 只执行一次（static 标志），避免每帧 deviceWaitIdle 的开销。
    {
        static bool dr_done = false;
        if (!dr_done && !ctx->activeColorTargets.empty()) {
            dr_done = true;
            Dx12Object* ct = ctx->activeColorTargets[0];
            dbgLog("drawIdx[diag]: reading back activeColorTarget[0] after draw");
            dbgReadbackTexturePixels(ct, "color_after_draw");
        }
    }
#endif
    return true;
}

// MC PrimitiveTopology.QUADS（ordinal 7）在 D3D12 没有原生拓扑，使用共享
// 32 位索引缓冲把每 4 个顶点展开成两个三角形（0,1,2, 0,2,3）。
static bool ensureQuadIndexBuffer(UINT vertexCount, std::string& err) {
    UINT quads = vertexCount / 4;
    if (quads == 0) return true;
    if (gCtx.quadIb && gCtx.quadIbVertexCapacity >= vertexCount) return true;

    UINT newCapVertices = 65536;
    while (newCapVertices < vertexCount) {
        if (newCapVertices > 0x40000000u) { err = "ensureQuadIndexBuffer: too many vertices"; return false; }
        newCapVertices *= 2;
    }
    newCapVertices = (newCapVertices / 4) * 4;
    UINT quadCount = newCapVertices / 4;
    UINT indexCount = quadCount * 6;
    UINT64 bytes = (UINT64)indexCount * sizeof(UINT);

    D3D12_HEAP_PROPERTIES hp{};
    hp.Type = D3D12_HEAP_TYPE_UPLOAD;
    D3D12_RESOURCE_DESC rd{};
    rd.Dimension = D3D12_RESOURCE_DIMENSION_BUFFER;
    rd.Width = bytes;
    rd.Height = 1;
    rd.DepthOrArraySize = 1;
    rd.MipLevels = 1;
    rd.Format = DXGI_FORMAT_UNKNOWN;
    rd.SampleDesc.Count = 1;
    rd.Layout = D3D12_TEXTURE_LAYOUT_ROW_MAJOR;

    ComPtr<ID3D12Resource> res;
    HRESULT hr = gCtx.device->CreateCommittedResource(&hp, D3D12_HEAP_FLAG_NONE, &rd,
        D3D12_RESOURCE_STATE_GENERIC_READ, nullptr, IID_PPV_ARGS(&res));
    if (FAILED(hr)) {
        err = "ensureQuadIndexBuffer: CreateCommittedResource failed " + hrText(hr);
        return false;
    }
    void* mapped = nullptr;
    hr = res->Map(0, nullptr, &mapped);
    if (FAILED(hr) || !mapped) {
        err = "ensureQuadIndexBuffer: Map failed " + hrText(hr);
        return false;
    }
    UINT* idx = static_cast<UINT*>(mapped);
    for (UINT q = 0; q < quadCount; ++q) {
        UINT b = q * 4;
        UINT o = q * 6;
        idx[o + 0] = b + 0;
        idx[o + 1] = b + 1;
        idx[o + 2] = b + 2;
        idx[o + 3] = b + 0;
        idx[o + 4] = b + 2;
        idx[o + 5] = b + 3;
    }
    res->Unmap(0, nullptr);
    gCtx.quadIb = res;
    gCtx.quadIbVertexCapacity = newCapVertices;
    return true;
}

bool drawInstanced(CommandContext* ctx, UINT vertexCount, UINT instanceCount,
    UINT firstVertex, UINT startInstanceLocation, std::string& err) {
    if (!ctx || !ctx->listOpen) { err = "draw: no open command list"; return false; }
    if (!ctx->inRenderPass) { err = "draw: no open render pass"; return false; }
    if (ctx->currentPipeline && ctx->currentPipeline->suppressDraw) return true;
    DBG_LOG_DEBUG("draw: vertexCount=%u instance=%u firstVertex=%u topology=%d",
        vertexCount, instanceCount, firstVertex,
        ctx->currentPipeline ? ctx->currentPipeline->topology : -1);
    if (ctx->currentPipeline && (ctx->currentPipeline->topology == 0 ||
            ctx->currentPipeline->topology == 7) && vertexCount >= 4) {
        if (!ensureQuadIndexBuffer(vertexCount, err)) return false;
        D3D12_INDEX_BUFFER_VIEW ibv{};
        ibv.BufferLocation = gCtx.quadIb->GetGPUVirtualAddress();
        ibv.SizeInBytes = gCtx.quadIbVertexCapacity / 4 * 6 * sizeof(UINT);
        ibv.Format = DXGI_FORMAT_R32_UINT;
        ctx->commandList->IASetIndexBuffer(&ibv);
        UINT indexCount = (vertexCount / 4) * 6;
        // vertexCount 对应的索引模式从 0 开始；firstVertex 通过 BaseVertexLocation 叠加。
        ctx->commandList->DrawIndexedInstanced(indexCount, instanceCount,
            0, (INT)firstVertex, startInstanceLocation);
        return true;
    }
    ctx->commandList->DrawInstanced(vertexCount, instanceCount, firstVertex, startInstanceLocation);
    return true;
}

bool drawIndexedIndirect(CommandContext* ctx, Dx12Object* commands, long long offset,
    UINT drawCount, std::string& err) {
    if (!ctx || !ctx->listOpen) { err = "drawIndexedIndirect: no open command list"; return false; }
    if (!ctx->inRenderPass) { err = "drawIndexedIndirect: no open render pass"; return false; }
    if (ctx->currentPipeline && ctx->currentPipeline->suppressDraw) return true;
    if (!commands || commands->kind != Dx12Object::Kind::Buffer) {
        err = "drawIndexedIndirect: invalid buffer handle"; return false;
    }
    if (!gCtx.cmdSigIndexed) { err = "drawIndexedIndirect: no indexed command signature"; return false; }
    // ExecuteIndirect 要求参数缓冲处于 INDIRECT_ARGUMENT 状态；compute 生成参数时
    // 它上一刻是 UNORDERED_ACCESS，这里按跟踪状态切过去（endCommandList 会回切 COMMON）。
    transitionBufferTo(ctx, commands, D3D12_RESOURCE_STATE_INDIRECT_ARGUMENT);
    ctx->commandList->ExecuteIndirect(gCtx.cmdSigIndexed.Get(), drawCount,
        commands->resource.Get(), (UINT64)offset, nullptr, 0);
    return true;
}

bool drawIndexedIndirectCount(CommandContext* ctx, Dx12Object* commands, long long offset,
    Dx12Object* countBuffer, long long countOffset, UINT maxCommandCount,
    std::string& err) {
    if (!ctx || !ctx->listOpen) { err = "drawIndexedIndirectCount: no open command list"; return false; }
    if (!ctx->inRenderPass) { err = "drawIndexedIndirectCount: no open render pass"; return false; }
    if (ctx->currentPipeline && ctx->currentPipeline->suppressDraw) return true;
    if (!commands || commands->kind != Dx12Object::Kind::Buffer) {
        err = "drawIndexedIndirectCount: invalid commands buffer"; return false;
    }
    if (!countBuffer || countBuffer->kind != Dx12Object::Kind::Buffer) {
        err = "drawIndexedIndirectCount: invalid count buffer"; return false;
    }
    if (!gCtx.cmdSigIndexed) {
        err = "drawIndexedIndirectCount: no indexed command signature"; return false;
    }
    // 参数缓冲和计数缓冲都必须是 INDIRECT_ARGUMENT。计数缓冲通常刚被 compute
    // 以 UAV 写完，这里按跟踪状态切过去（endCommandList 会回切 COMMON）。
    transitionBufferTo(ctx, commands, D3D12_RESOURCE_STATE_INDIRECT_ARGUMENT);
    transitionBufferTo(ctx, countBuffer, D3D12_RESOURCE_STATE_INDIRECT_ARGUMENT);
    ctx->commandList->ExecuteIndirect(gCtx.cmdSigIndexed.Get(), maxCommandCount,
        commands->resource.Get(), (UINT64)offset,
        countBuffer->resource.Get(), (UINT64)countOffset);
    return true;
}

bool drawIndirect(CommandContext* ctx, Dx12Object* commands, long long offset,
    UINT drawCount, std::string& err) {
    if (!ctx || !ctx->listOpen) { err = "drawIndirect: no open command list"; return false; }
    if (!ctx->inRenderPass) { err = "drawIndirect: no open render pass"; return false; }
    if (ctx->currentPipeline && ctx->currentPipeline->suppressDraw) return true;
    if (!commands || commands->kind != Dx12Object::Kind::Buffer) {
        err = "drawIndirect: invalid buffer handle"; return false;
    }
    if (!gCtx.cmdSigNonIndexed) { err = "drawIndirect: no non-indexed command signature"; return false; }
    transitionBufferTo(ctx, commands, D3D12_RESOURCE_STATE_INDIRECT_ARGUMENT);
    ctx->commandList->ExecuteIndirect(gCtx.cmdSigNonIndexed.Get(), drawCount,
        commands->resource.Get(), (UINT64)offset, nullptr, 0);
    return true;
}

// ---------------------------------------------------------------------------
// P6 诊断：读回纹理/buffer 内容（纯色黑屏定位用）。
// 内部先等 GPU 空闲（已提交命令全部完成、资源隐式 decay 回初始状态），再用
// 一次性命令列表拷贝到 readback staging。调用点每 ~60 帧触发一次，同步开销可忽略。
// ---------------------------------------------------------------------------

void dbgReadbackTexturePixels(Dx12Object* tex, const char* tag) {
    // P33: 禁止在 ASYNC 管道活跃时执行读回——static command list 会竞争
    //      gCtx.queue 与 render thread 的 submitCommandList，触发
    //      "Command lists must be closed before execution" → device removed。
    if (gAsyncRenderCtx != nullptr) return;
    if (!tex || tex->kind != Dx12Object::Kind::Texture || !tex->resource) return;
    std::string err;
    if (!deviceWaitIdle(err)) return;
    ID3D12Resource* r = tex->resource.Get();
    D3D12_RESOURCE_DESC td = r->GetDesc();
    UINT w = (UINT)td.Width, h = td.Height;
    if (w == 0 || h == 0 || w > 16384 || h > 16384) return;

    // 根据纹理实际格式计算每像素字节数和读回足迹格式。
    // 硬编码 R8G8B8A8_UNORM（原代码）对 R16 类格式（fmt=28/30/31等）会导致
    // 字节偏移错位（*4 vs *8）和 staging buffer 容量不足（total 减半）。
    DXGI_FORMAT fmt = td.Format;
    UINT bpp = 4;
    DXGI_FORMAT fbFmt = DXGI_FORMAT_R8G8B8A8_UNORM;
    switch (fmt) {
        case DXGI_FORMAT_R8G8B8A8_UNORM:
        case DXGI_FORMAT_R8G8B8A8_UINT:
        case DXGI_FORMAT_B8G8R8A8_UNORM:
        case DXGI_FORMAT_R8G8B8A8_SNORM:
        case DXGI_FORMAT_R8G8B8A8_SINT:
            bpp = 4; fbFmt = DXGI_FORMAT_R8G8B8A8_UNORM; break;
        case DXGI_FORMAT_R16G16B16A16_UNORM:
        case DXGI_FORMAT_R16G16B16A16_SNORM:
        case DXGI_FORMAT_R16G16B16A16_UINT:
        case DXGI_FORMAT_R16G16B16A16_SINT:
        case DXGI_FORMAT_R16G16B16A16_FLOAT:
            bpp = 8; fbFmt = DXGI_FORMAT_R16G16B16A16_UNORM; break;
        case DXGI_FORMAT_R32G32B32A32_FLOAT:
        case DXGI_FORMAT_R32G32B32A32_UINT:
        case DXGI_FORMAT_R32G32B32A32_SINT:
            bpp = 16; fbFmt = DXGI_FORMAT_R32G32_FLOAT; break;
        case DXGI_FORMAT_R8_UNORM:
        case DXGI_FORMAT_R8_UINT:
        case DXGI_FORMAT_R8_SNORM:
        case DXGI_FORMAT_R8_SINT:
            bpp = 1; fbFmt = DXGI_FORMAT_R8_UNORM; break;
        default:
            // 未知格式：按4字节处理（多数常见格式兼容）
            bpp = 4; fbFmt = DXGI_FORMAT_R8G8B8A8_UNORM; break;
    }
    UINT64 rowBytes = (UINT64)w * bpp;
    UINT64 pitch = (rowBytes + D3D12_TEXTURE_DATA_PITCH_ALIGNMENT - 1)
        & ~(UINT64)(D3D12_TEXTURE_DATA_PITCH_ALIGNMENT - 1);
    UINT64 total = pitch * h;

    static ComPtr<ID3D12Resource> staging;
    if (!staging || staging->GetDesc().Width < total) {
        D3D12_RESOURCE_DESC desc{};
        desc.Dimension = D3D12_RESOURCE_DIMENSION_BUFFER;
        desc.Width = total;
        desc.Height = 1;
        desc.DepthOrArraySize = 1;
        desc.MipLevels = 1;
        desc.SampleDesc.Count = 1;
        desc.Layout = D3D12_TEXTURE_LAYOUT_ROW_MAJOR;
        desc.Flags = D3D12_RESOURCE_FLAG_NONE;
        D3D12_HEAP_PROPERTIES hp{};
        hp.Type = D3D12_HEAP_TYPE_READBACK;
        hp.CPUPageProperty = D3D12_CPU_PAGE_PROPERTY_UNKNOWN;
        hp.MemoryPoolPreference = D3D12_MEMORY_POOL_UNKNOWN;
        hp.CreationNodeMask = 0;
        hp.VisibleNodeMask = 0;
        if (FAILED(gCtx.device->CreateCommittedResource(&hp, D3D12_HEAP_FLAG_NONE,
            &desc, D3D12_RESOURCE_STATE_COPY_DEST, nullptr, IID_PPV_ARGS(&staging)))) return;
    }
    static ComPtr<ID3D12CommandAllocator> alloc;
    static ComPtr<ID3D12GraphicsCommandList> cl;
    if (!alloc && FAILED(gCtx.device->CreateCommandAllocator(D3D12_COMMAND_LIST_TYPE_DIRECT,
            IID_PPV_ARGS(&alloc)))) return;
    if (!cl) {
        if (FAILED(gCtx.device->CreateCommandList(0, D3D12_COMMAND_LIST_TYPE_DIRECT,
                alloc.Get(), nullptr, IID_PPV_ARGS(&cl)))) return;
    } else {
        alloc->Reset();
        cl->Reset(alloc.Get(), nullptr);
    }
    // deviceWaitIdle 后未保持状态的纹理隐式 decay 回 COMMON。
    D3D12_RESOURCE_BARRIER b{};
    b.Type = D3D12_RESOURCE_BARRIER_TYPE_TRANSITION;
    b.Transition.pResource = r;
    b.Transition.Subresource = D3D12_RESOURCE_BARRIER_ALL_SUBRESOURCES;
    b.Transition.StateBefore = D3D12_RESOURCE_STATE_COMMON;
    b.Transition.StateAfter = D3D12_RESOURCE_STATE_COPY_SOURCE;
    cl->ResourceBarrier(1, &b);

    D3D12_TEXTURE_COPY_LOCATION src{};
    src.pResource = r;
    src.Type = D3D12_TEXTURE_COPY_TYPE_SUBRESOURCE_INDEX;
    src.SubresourceIndex = 0;
    D3D12_TEXTURE_COPY_LOCATION dst{};
    dst.pResource = staging.Get();
    dst.Type = D3D12_TEXTURE_COPY_TYPE_PLACED_FOOTPRINT;
    dst.PlacedFootprint.Offset = 0;
    dst.PlacedFootprint.Footprint.Format = fbFmt;
    dst.PlacedFootprint.Footprint.Width = w;
    dst.PlacedFootprint.Footprint.Height = h;
    dst.PlacedFootprint.Footprint.Depth = 1;
    dst.PlacedFootprint.Footprint.RowPitch = (UINT)pitch;
    cl->CopyTextureRegion(&dst, 0, 0, 0, &src, nullptr);

    b.Transition.StateBefore = D3D12_RESOURCE_STATE_COPY_SOURCE;
    b.Transition.StateAfter = D3D12_RESOURCE_STATE_COMMON;
    cl->ResourceBarrier(1, &b);
    cl->Close();

    ID3D12CommandList* lists[] = { cl.Get() };
    gCtx.queue->ExecuteCommandLists(1, lists);
    UINT64 fv = ++gCtx.queueFenceValue;
    if (FAILED(gCtx.queue->Signal(gCtx.queueFence.Get(), fv))) return;
    if (!waitForQueueFenceValue(fv, 5'000'000'000ULL, err)) return;

    void* ptr = nullptr;
    if (FAILED(staging->Map(0, nullptr, &ptr))) return;
    const uint8_t* base = (const uint8_t*)ptr;
    int xs[3] = { 0, (int)w / 2, (int)w - 1 };
    int ys[3] = { 0, (int)h / 2, (int)h - 1 };
    for (int yi = 0; yi < 3; ++yi) {
        for (int xi = 0; xi < 3; ++xi) {
            const uint8_t* p = base + (UINT64)ys[yi] * pitch + (UINT64)xs[xi] * bpp;
            dbgLog("rbTex[%s][%ux%u] (%d,%d) = RGBA(%3d,%3d,%3d,%3d)",
                tag, w, h, xs[xi], ys[yi], p[0], p[1], p[2], p[3]);
        }
    }
    if (gLogLevel >= 3) dbgDumpPixelsToFile(base, w, h, pitch, tag);
    staging->Unmap(0, nullptr);
}

// P6 诊断：把 RGBA8 像素完整导出（BMP 文件 + 日志 ASCII 缩略图）。
// BMP：32bpp BGRA，bottom-up 行序，写到当前工作目录 dx12_dump_<tag>.bmp。
// ASCII：缩略到 <=96 列，亮度映射 .:-=+*#%@ 字符，高饱和度用色相字母标注
// （R/G/B/Y/M/C），用于快速识别画面内容（全景/按钮/文字）。
void dbgDumpPixelsToFile(const uint8_t* rgba, UINT w, UINT h, UINT64 pitch,
    const char* tag) {
    if (!rgba || w == 0 || h == 0 || w > 16384 || h > 16384) return;

    // ---- 1) 写 BMP 文件 ----
    {
        char path[256];
        snprintf(path, sizeof(path), "dx12_dump_%s.bmp", tag);
        FILE* f = fopen(path, "wb");
        if (f) {
            UINT64 rowBytes = (UINT64)w * 4;
            UINT64 padded = (rowBytes + 3) & ~3ULL;  // BMP 行 4 字节对齐（RGBA 已对齐）
            UINT64 imgSize = padded * h;
            uint32_t bfSize = (uint32_t)(54 + imgSize);
            // BITMAPFILEHEADER (14)
            uint8_t hdr[54] = {0};
            hdr[0] = 'B'; hdr[1] = 'M';
            hdr[2] = (uint8_t)(bfSize & 0xFF); hdr[3] = (uint8_t)((bfSize >> 8) & 0xFF);
            hdr[4] = (uint8_t)((bfSize >> 16) & 0xFF); hdr[5] = (uint8_t)((bfSize >> 24) & 0xFF);
            hdr[10] = 54;  // pixel data offset
            // BITMAPINFOHEADER (40)
            hdr[14] = 40;
            hdr[18] = (uint8_t)(w & 0xFF); hdr[19] = (uint8_t)((w >> 8) & 0xFF);
            hdr[20] = (uint8_t)((w >> 16) & 0xFF); hdr[21] = (uint8_t)((w >> 24) & 0xFF);
            uint32_t hh = h;
            hdr[22] = (uint8_t)(hh & 0xFF); hdr[23] = (uint8_t)((hh >> 8) & 0xFF);
            hdr[24] = (uint8_t)((hh >> 16) & 0xFF); hdr[25] = (uint8_t)((hh >> 24) & 0xFF);
            hdr[26] = 1;    // planes
            hdr[28] = 32;   // bpp
            hdr[34] = (uint8_t)(imgSize & 0xFF); hdr[35] = (uint8_t)((imgSize >> 8) & 0xFF);
            hdr[36] = (uint8_t)((imgSize >> 16) & 0xFF); hdr[37] = (uint8_t)((imgSize >> 24) & 0xFF);
            fwrite(hdr, 1, 54, f);
            // bottom-up：BMP 首行是图片最后一行
            for (UINT y = h; y > 0; --y) {
                const uint8_t* row = rgba + (UINT64)(y - 1) * pitch;
                for (UINT x = 0; x < w; ++x) {
                    uint8_t bgr[4];
                    bgr[0] = row[x * 4 + 2];  // B
                    bgr[1] = row[x * 4 + 1];  // G
                    bgr[2] = row[x * 4 + 0];  // R
                    bgr[3] = row[x * 4 + 3];  // A
                    fwrite(bgr, 1, 4, f);
                }
            }
            fclose(f);
            dbgLog("dump[%s] BMP saved %ux%u -> %s (rgba=%p)", tag, w, h, path,
                (const void*)rgba);
        } else {
            dbgLog("dump[%s] BMP open failed (%s)", tag, path);
        }
    }

    // ---- 2) 日志 ASCII 缩略图（亮度字符 + 色相字母）----
    const int cols = 96;
    const char* lumaChars = " .:-=+*#%@";
    int rows = (int)((UINT64)h * cols / w);
    if (rows < 1) rows = 1;
    if (rows > 64) rows = 64;
    std::string art;
    art.reserve((size_t)cols * rows + rows);
    for (int ry = 0; ry < rows; ++ry) {
        UINT y0 = (UINT)((UINT64)ry * h / rows);
        UINT y1 = (UINT)((UINT64)(ry + 1) * h / rows);
        if (y1 <= y0) y1 = y0 + 1;
        if (y1 > h) y1 = h;
        for (int rx = 0; rx < cols; ++rx) {
            UINT x0 = (UINT)((UINT64)rx * w / cols);
            UINT x1 = (UINT)((UINT64)(rx + 1) * w / cols);
            if (x1 <= x0) x1 = x0 + 1;
            if (x1 > w) x1 = w;
            unsigned r = 0, g = 0, b = 0, a = 0;
            UINT cnt = 0;
            for (UINT y = y0; y < y1; ++y) {
                const uint8_t* row = rgba + (UINT64)y * pitch;
                for (UINT x = x0; x < x1; ++x) {
                    r += row[x * 4 + 0];
                    g += row[x * 4 + 1];
                    b += row[x * 4 + 2];
                    a += row[x * 4 + 3];
                    ++cnt;
                }
            }
            if (cnt == 0) { art += ' '; continue; }
            r /= cnt; g /= cnt; b /= cnt; a /= cnt;
            // 亮度 + 饱和度（判断用亮度字符还是色相字母）
            int mx = (int)r, mn = (int)r;
            if ((int)g > mx) mx = g; if ((int)b > mx) mx = b;
            if ((int)g < mn) mn = g; if ((int)b < mn) mn = b;
            int luma = (r * 299 + g * 587 + b * 114) / 1000;
            int sat = (mx == 0) ? 0 : (mx - mn) * 255 / mx;
            if (sat > 90 && luma > 40) {
                // 高饱和度：用色相字母标出主色
                char hue = '?';
                if (r > g && r > b) hue = 'R';
                else if (g > r && g > b) hue = 'G';
                else if (b > r && b > g) hue = 'B';
                else if (r > 120 && g > 120 && b < 90) hue = 'Y';
                else if (r > 120 && b > 120 && g < 90) hue = 'M';
                else if (g > 120 && b > 120 && r < 90) hue = 'C';
                else if (r > 180 && g > 180 && b > 180) hue = 'W';
                art += hue;
            } else {
                int idx = luma * 9 / 255;
                if (idx > 9) idx = 9;
                art += lumaChars[idx];
            }
        }
        art += '\n';
    }
    dbgLog("dump[%s] ASCII %dx%d (grid %dx%d):\n%s", tag, w, h, cols, rows,
        art.c_str());
}

void dbgReadbackBufferBytes(Dx12Object* buf, long long offset, int len, const char* tag) {
    // P33: 禁止在 ASYNC 管道活跃时执行读回——static command list 会竞争
    //      gCtx.queue 与 render thread 的 submitCommandList。
    if (gAsyncRenderCtx != nullptr) return;
    if (!buf || buf->kind != Dx12Object::Kind::Buffer || !buf->resource) return;
    if (offset < 0 || offset >= buf->size) return;
    long long avail = buf->size - offset;
    if (len <= 0) len = (int)std::min(avail, 128LL);
    len = (int)std::min((long long)len, avail);
    if (len <= 0) return;

    void* ptr = nullptr;
    ID3D12Resource* unmapRes = nullptr;
    if (buf->heapType == D3D12_HEAP_TYPE_UPLOAD) {
        // UPLOAD：CPU 已写可见，直接 Map 读。P26 fix：必须带 offset 的 D3D12_RANGE，
        // 否则 Map 返回的指针恒指向缓冲区基址，offset>0 时读到错误位置
        // （日志 rbBuf[ubo] off=256 读到 base 内容 → 误判 UBO 为垃圾）。
        D3D12_RANGE range{ (SIZE_T)offset, (SIZE_T)(offset + len) };
        if (FAILED(buf->resource->Map(0, &range, &ptr))) return;
        unmapRes = buf->resource.Get();
    } else {
        std::string err;
        if (!deviceWaitIdle(err)) return;
        UINT64 total = ((UINT64)len + 255) & ~255ULL;
        static ComPtr<ID3D12Resource> staging;
        if (!staging || staging->GetDesc().Width < total) {
            D3D12_RESOURCE_DESC desc{};
            desc.Dimension = D3D12_RESOURCE_DIMENSION_BUFFER;
            desc.Width = total;
            desc.Height = 1;
            desc.DepthOrArraySize = 1;
            desc.MipLevels = 1;
            desc.SampleDesc.Count = 1;
            desc.Layout = D3D12_TEXTURE_LAYOUT_ROW_MAJOR;
            desc.Flags = D3D12_RESOURCE_FLAG_NONE;
            D3D12_HEAP_PROPERTIES hp{};
            hp.Type = D3D12_HEAP_TYPE_READBACK;
            hp.CPUPageProperty = D3D12_CPU_PAGE_PROPERTY_UNKNOWN;
            hp.MemoryPoolPreference = D3D12_MEMORY_POOL_UNKNOWN;
            hp.CreationNodeMask = 0;
            hp.VisibleNodeMask = 0;
            if (FAILED(gCtx.device->CreateCommittedResource(&hp, D3D12_HEAP_FLAG_NONE,
                &desc, D3D12_RESOURCE_STATE_COPY_DEST, nullptr, IID_PPV_ARGS(&staging)))) return;
        }
        static ComPtr<ID3D12CommandAllocator> alloc;
        static ComPtr<ID3D12GraphicsCommandList> cl;
        if (!alloc && FAILED(gCtx.device->CreateCommandAllocator(D3D12_COMMAND_LIST_TYPE_DIRECT,
                IID_PPV_ARGS(&alloc)))) return;
        if (!cl) {
            if (FAILED(gCtx.device->CreateCommandList(0, D3D12_COMMAND_LIST_TYPE_DIRECT,
                    alloc.Get(), nullptr, IID_PPV_ARGS(&cl)))) return;
        } else {
            alloc->Reset();
            cl->Reset(alloc.Get(), nullptr);
        }
        D3D12_RESOURCE_BARRIER b{};
        b.Type = D3D12_RESOURCE_BARRIER_TYPE_TRANSITION;
        b.Transition.pResource = buf->resource.Get();
        b.Transition.Subresource = D3D12_RESOURCE_BARRIER_ALL_SUBRESOURCES;
        b.Transition.StateBefore = D3D12_RESOURCE_STATE_COMMON;
        b.Transition.StateAfter = D3D12_RESOURCE_STATE_COPY_SOURCE;
        cl->ResourceBarrier(1, &b);
        cl->CopyBufferRegion(staging.Get(), 0, buf->resource.Get(), (UINT64)offset, (UINT64)len);
        b.Transition.StateBefore = D3D12_RESOURCE_STATE_COPY_SOURCE;
        b.Transition.StateAfter = D3D12_RESOURCE_STATE_COMMON;
        cl->ResourceBarrier(1, &b);
        cl->Close();

        ID3D12CommandList* lists[] = { cl.Get() };
        gCtx.queue->ExecuteCommandLists(1, lists);
        UINT64 fv = ++gCtx.queueFenceValue;
        if (FAILED(gCtx.queue->Signal(gCtx.queueFence.Get(), fv))) return;
        if (!waitForQueueFenceValue(fv, 5'000'000'000ULL, err)) return;
        if (FAILED(staging->Map(0, nullptr, &ptr))) return;
        unmapRes = staging.Get();
    }

    const float* f = (const float*)ptr;
    const uint8_t* b8 = (const uint8_t*)ptr;
    std::string fs;
    int nf = std::min(len / 4, 12);
    for (int i = 0; i < nf; ++i) {
        char t[32];
        snprintf(t, sizeof(t), "%g ", (double)f[i]);
        fs += t;
    }
    std::string hs;
    int nh = std::min(len, 16);
    for (int i = 0; i < nh; ++i) {
        char t[8];
        snprintf(t, sizeof(t), "%02X ", b8[i]);
        hs += t;
    }
    dbgLog("rbBuf[%s] off=%lld len=%d heap=%d floats=[%s] hex=[%s]",
        tag, offset, len, (int)buf->heapType, fs.c_str(), hs.c_str());
    unmapRes->Unmap(0, nullptr);
}

// 枚举所有 D3D12 支持的适配器，返回 JSON 字符串
std::string enumerateAdaptersJson() {
    std::string result = "[";
    bool first = true;
    try {
        ComPtr<IDXGIFactory4> factory;
        if (FAILED(CreateDXGIFactory1(IID_PPV_ARGS(&factory)))) {
            return "[{\"error\":\"CreateDXGIFactory1 failed\"}]";
        }
        for (UINT i = 0; ; ++i) {
            ComPtr<IDXGIAdapter> adapter;
            if (FAILED(factory->EnumAdapters(i, &adapter))) break;
            DXGI_ADAPTER_DESC desc{};
            HRESULT hr = adapter->GetDesc(&desc);
            if (FAILED(hr)) continue;
            // 只返回支持 D3D12 的适配器
            ComPtr<ID3D12Device> probe;
            hr = D3D12CreateDevice(adapter.Get(), D3D_FEATURE_LEVEL_12_0,
                IID_PPV_ARGS(&probe));
            if (FAILED(hr)) continue;
            if (!first) result += ",";
            first = false;
            char nameBuf[256] = {};
            WideCharToMultiByte(CP_UTF8, 0, desc.Description, -1,
                nameBuf, sizeof(nameBuf), nullptr, nullptr);
            long long vramGb = (long long)(desc.DedicatedVideoMemory / (1024LL * 1024 * 1024));
            result += "{\"name\":\"";
            result += nameBuf;
            result += "\",\"luid\":\"";
            char luidBuf[32];
            snprintf(luidBuf, sizeof(luidBuf), "%08X%08X",
                desc.AdapterLuid.LowPart, desc.AdapterLuid.HighPart);
            result += luidBuf;
            result += "\",\"vid\":0x";
            char vidBuf[16];
            snprintf(vidBuf, sizeof(vidBuf), "%08X", desc.VendorId);
            result += vidBuf;
            result += "\",\"did\":0x";
            char didBuf[16];
            snprintf(didBuf, sizeof(didBuf), "%08X", desc.DeviceId);
            result += didBuf;
            result += "\",\"vram_gb\":";
            result += std::to_string(vramGb);
            result += "}";
        }
    } catch (...) {
        return "[{\"error\":\"exception during enumeration\"}]";
    }
    result += "]";
    return result;
}

// ---------------------------------------------------------------------------
// P22: Blit 管线（全屏四边形，绕过 CopyTextureRegion 格式不兼容）
// ---------------------------------------------------------------------------
namespace {

// VS: 把 2D 位置直接作为 SV_Position 输出；texcoord 透传给 PS。
static const char kBlitVS[] =
    "struct VS_OUT { float4 pos : SV_Position; float2 tc : TEXCOORD0; };\n"
    "VS_OUT main(float2 pos : POSITION, float2 tc : TEXCOORD0) {\n"
    "    VS_OUT o;\n"
    "    o.pos = float4(pos, 0.0f, 1.0f);\n"
    "    o.tc = tc;\n"
    "    return o;\n"
    "}\n";

// PS: 对源纹理线性采样，输出到 backbuffer；GPU 光栅器自动处理格式转换。
// 注意：'sampler' 是 HLSL 保留字，不能作变量名；PS 单独编译，须自带 VS_OUT 定义。
static const char kBlitPS[] =
    "struct VS_OUT { float4 pos : SV_Position; float2 tc : TEXCOORD0; };\n"
    "Texture2D<float4> srcTex : register(t0, space0);\n"
    "SamplerState blitSampler : register(s0, space0);\n"
    "float4 main(VS_OUT IN) : SV_Target {\n"
    "    return srcTex.Sample(blitSampler, IN.tc);\n"
    "}\n";

// PS: 锐化上采样（渲染缩放 < 100% 时使用）。以源像素尺寸做 5 抽头 unsharp mask，
// 抵消双线性放大带来的模糊。参数由根常量 b0 提供。
static const char kBlitSharpenPS[] =
    "struct VS_OUT { float4 pos : SV_Position; float2 tc : TEXCOORD0; };\n"
    "Texture2D<float4> srcTex : register(t0, space0);\n"
    "SamplerState blitSampler : register(s0, space0);\n"
    "cbuffer BlitParams : register(b0, space0) {\n"
    "    float sharpness;\n"
    "    float2 texelSize;\n"
    "    float pad;\n"
    "};\n"
    "float4 main(VS_OUT IN) : SV_Target {\n"
    "    float4 c = srcTex.Sample(blitSampler, IN.tc);\n"
    "    float3 n = srcTex.Sample(blitSampler, IN.tc + float2(0.0, -texelSize.y)).rgb;\n"
    "    float3 s = srcTex.Sample(blitSampler, IN.tc + float2(0.0,  texelSize.y)).rgb;\n"
    "    float3 e = srcTex.Sample(blitSampler, IN.tc + float2( texelSize.x, 0.0)).rgb;\n"
    "    float3 w = srcTex.Sample(blitSampler, IN.tc + float2(-texelSize.x, 0.0)).rgb;\n"
    "    float3 blur = (n + s + e + w) * 0.25;\n"
    "    float3 diff = clamp((c.rgb - blur) * sharpness, -0.15, 0.15);\n"
    "    return float4(saturate(c.rgb + diff), c.a);\n"
    "}\n";

// 上采样全局配置（由 Java 侧 dx12SetUpscaleParams 写入，渲染线程读取）。
static int gBlitUpscaleMode = 0;
static float gBlitUpscaleSharpness = 0.0f;

}  // namespace

void setBlitUpscaleParams(int mode, float sharpness) {
    gBlitUpscaleMode = mode == 1 ? 1 : 0;
    gBlitUpscaleSharpness = sharpness < 0.0f ? 0.0f : (sharpness > 1.0f ? 1.0f : sharpness);
}

void getBlitUpscaleParams(int& mode, float& sharpness) {
    mode = gBlitUpscaleMode;
    sharpness = gBlitUpscaleSharpness;
}

void initBlitPipeline(std::string& err) {
    if (!ensureDevice(err)) return;
    if (gCtx.blitPipeline) return;  // 已初始化

    auto bp = std::make_unique<BlitPipeline>();

    ComPtr<ID3D12RootSignature> rootSig;
    {
        // 单个 descriptor table：SRV(t0) + static sampler(s0)
        D3D12_DESCRIPTOR_RANGE srvRange{};
        srvRange.RangeType = D3D12_DESCRIPTOR_RANGE_TYPE_SRV;
        srvRange.NumDescriptors = 1;
        srvRange.BaseShaderRegister = 0;
        srvRange.RegisterSpace = 0;
        srvRange.OffsetInDescriptorsFromTableStart = D3D12_DESCRIPTOR_RANGE_OFFSET_APPEND;

        D3D12_DESCRIPTOR_RANGE ranges[] = { srvRange };

        D3D12_ROOT_DESCRIPTOR_TABLE table{};
        table.NumDescriptorRanges = 1;
        table.pDescriptorRanges = ranges;

        D3D12_ROOT_PARAMETER params[2] = {};
        params[0].ParameterType = D3D12_ROOT_PARAMETER_TYPE_DESCRIPTOR_TABLE;
        params[0].DescriptorTable = table;
        params[0].ShaderVisibility = D3D12_SHADER_VISIBILITY_PIXEL;

        // b0：锐化上采样参数（sharpness, texelSize.xy, pad）
        params[1].ParameterType = D3D12_ROOT_PARAMETER_TYPE_32BIT_CONSTANTS;
        params[1].Constants.ShaderRegister = 0;
        params[1].Constants.RegisterSpace = 0;
        params[1].Constants.Num32BitValues = 4;
        params[1].ShaderVisibility = D3D12_SHADER_VISIBILITY_PIXEL;

        D3D12_STATIC_SAMPLER_DESC staticSam{};
        staticSam.Filter = D3D12_FILTER_MIN_MAG_MIP_LINEAR;
        staticSam.AddressU = D3D12_TEXTURE_ADDRESS_MODE_CLAMP;
        staticSam.AddressV = D3D12_TEXTURE_ADDRESS_MODE_CLAMP;
        staticSam.AddressW = D3D12_TEXTURE_ADDRESS_MODE_CLAMP;
        staticSam.MipLODBias = 0.0f;
        staticSam.MaxAnisotropy = 1;
        staticSam.ComparisonFunc = D3D12_COMPARISON_FUNC_NEVER;
        staticSam.BorderColor = D3D12_STATIC_BORDER_COLOR_OPAQUE_BLACK;
        staticSam.MinLOD = 0.0f;
        staticSam.MaxLOD = D3D12_FLOAT32_MAX;
        staticSam.ShaderRegister = 0;
        staticSam.RegisterSpace = 0;
        staticSam.ShaderVisibility = D3D12_SHADER_VISIBILITY_PIXEL;

        D3D12_ROOT_SIGNATURE_DESC rsDesc{};
        rsDesc.NumParameters = 2;
        rsDesc.pParameters = params;
        rsDesc.NumStaticSamplers = 1;
        rsDesc.pStaticSamplers = &staticSam;
        rsDesc.Flags = D3D12_ROOT_SIGNATURE_FLAG_ALLOW_INPUT_ASSEMBLER_INPUT_LAYOUT;

        ComPtr<ID3DBlob> rsBlob, rsErr;
        HRESULT hr = D3D12SerializeRootSignature(&rsDesc, D3D_ROOT_SIGNATURE_VERSION_1_0,
            &rsBlob, &rsErr);
        if (FAILED(hr)) {
            err = "initBlitPipeline: SerializeRootSignature hr=0x" + hrText(hr);
            return;
        }
        hr = gCtx.device->CreateRootSignature(0, rsBlob->GetBufferPointer(),
            rsBlob->GetBufferSize(), IID_PPV_ARGS(&rootSig));
        if (FAILED(hr)) {
            err = "initBlitPipeline: CreateRootSignature hr=0x" + hrText(hr);
            return;
        }
    }

    // 编译 VS / PS（双线性 + 锐化两个 PS 变体）
    ComPtr<ID3DBlob> vsBlob, psBlob, sharpenBlob;
    std::vector<uint8_t> vsBytes(kBlitVS, kBlitVS + sizeof(kBlitVS));
    std::vector<uint8_t> psBytes(kBlitPS, kBlitPS + sizeof(kBlitPS));
    std::vector<uint8_t> sharpenBytes(kBlitSharpenPS, kBlitSharpenPS + sizeof(kBlitSharpenPS));
    if (!compileShaderBytecode(vsBytes, "blit_vs", "vs_5_1", vsBlob, err)) return;
    if (!compileShaderBytecode(psBytes, "blit_ps", "ps_5_1", psBlob, err)) return;
    if (!compileShaderBytecode(sharpenBytes, "blit_sharpen_ps", "ps_5_1", sharpenBlob, err)) return;

    // 创建 PSO（同一份状态，仅 PS 不同）
    ComPtr<ID3D12PipelineState> pso;
    ComPtr<ID3D12PipelineState> psoSharpen;
    auto createBlitPso = [&](ID3DBlob* ps, const char* label,
                             ComPtr<ID3D12PipelineState>& out) -> bool {
        D3D12_INPUT_ELEMENT_DESC ie[2] = {};
        ie[0].SemanticName = "POSITION";
        ie[0].SemanticIndex = 0;
        ie[0].Format = DXGI_FORMAT_R32G32_FLOAT;
        ie[0].InputSlot = 0;
        ie[0].AlignedByteOffset = 0;
        ie[0].InputSlotClass = D3D12_INPUT_CLASSIFICATION_PER_VERTEX_DATA;
        ie[0].InstanceDataStepRate = 0;

        ie[1].SemanticName = "TEXCOORD";
        ie[1].SemanticIndex = 0;
        ie[1].Format = DXGI_FORMAT_R32G32_FLOAT;
        ie[1].InputSlot = 0;
        ie[1].AlignedByteOffset = 8;
        ie[1].InputSlotClass = D3D12_INPUT_CLASSIFICATION_PER_VERTEX_DATA;
        ie[1].InstanceDataStepRate = 0;

        D3D12_RENDER_TARGET_BLEND_DESC rtBlend{};
        rtBlend.BlendEnable = FALSE;
        rtBlend.LogicOpEnable = FALSE;
        rtBlend.SrcBlend = D3D12_BLEND_ONE;
        rtBlend.DestBlend = D3D12_BLEND_ZERO;
        rtBlend.BlendOp = D3D12_BLEND_OP_ADD;
        rtBlend.SrcBlendAlpha = D3D12_BLEND_ONE;
        rtBlend.DestBlendAlpha = D3D12_BLEND_ZERO;
        rtBlend.BlendOpAlpha = D3D12_BLEND_OP_ADD;
        rtBlend.LogicOp = D3D12_LOGIC_OP_NOOP;
        rtBlend.RenderTargetWriteMask = D3D12_COLOR_WRITE_ENABLE_ALL;

        D3D12_BLEND_DESC blendDesc{};
        blendDesc.AlphaToCoverageEnable = FALSE;
        blendDesc.IndependentBlendEnable = FALSE;
        blendDesc.RenderTarget[0] = rtBlend;

        D3D12_RASTERIZER_DESC rasterDesc{};
        rasterDesc.FillMode = D3D12_FILL_MODE_SOLID;
        rasterDesc.CullMode = D3D12_CULL_MODE_NONE;   // 全屏 quad，无背面剔除
        rasterDesc.FrontCounterClockwise = FALSE;
        rasterDesc.DepthBias = D3D12_DEFAULT_DEPTH_BIAS;
        rasterDesc.DepthBiasClamp = D3D12_DEFAULT_DEPTH_BIAS_CLAMP;
        rasterDesc.SlopeScaledDepthBias = D3D12_DEFAULT_SLOPE_SCALED_DEPTH_BIAS;
        rasterDesc.DepthClipEnable = TRUE;
        rasterDesc.MultisampleEnable = FALSE;
        rasterDesc.AntialiasedLineEnable = FALSE;

        D3D12_DEPTH_STENCIL_DESC dsDesc{};
        dsDesc.DepthEnable = FALSE;
        dsDesc.DepthWriteMask = D3D12_DEPTH_WRITE_MASK_ZERO;
        dsDesc.StencilEnable = FALSE;

        D3D12_GRAPHICS_PIPELINE_STATE_DESC psoDesc{};
        psoDesc.pRootSignature = rootSig.Get();
        psoDesc.VS = { vsBlob->GetBufferPointer(), vsBlob->GetBufferSize() };
        psoDesc.PS = { ps->GetBufferPointer(), ps->GetBufferSize() };
        psoDesc.InputLayout = { ie, 2 };
        psoDesc.PrimitiveTopologyType = D3D12_PRIMITIVE_TOPOLOGY_TYPE_TRIANGLE;
        psoDesc.NumRenderTargets = 1;
        psoDesc.RTVFormats[0] = DXGI_FORMAT_R8G8B8A8_UNORM;  // 匹配 backbuffer
        psoDesc.DSVFormat = DXGI_FORMAT_UNKNOWN;
        psoDesc.SampleDesc.Count = 1;
        psoDesc.SampleMask = UINT_MAX;   // P25 fix：漏设 SampleMask → 0 → sample-mask 测试
                                          // 丢弃所有片元（dx12-native.log 632 行 WARNING）
        psoDesc.BlendState = blendDesc;
        psoDesc.RasterizerState = rasterDesc;
        psoDesc.DepthStencilState = dsDesc;
        psoDesc.Flags = D3D12_PIPELINE_STATE_FLAGS(0);

        HRESULT hr = gCtx.device->CreateGraphicsPipelineState(&psoDesc,
            IID_PPV_ARGS(&out));
        if (FAILED(hr)) {
            err = std::string("initBlitPipeline: CreateGraphicsPipelineState(") + label
                + ") hr=0x" + hrText(hr);
            return false;
        }
        return true;
    };
    if (!createBlitPso(psBlob.Get(), "linear", pso)) return;
    if (!createBlitPso(sharpenBlob.Get(), "sharpen", psoSharpen)) return;

    // 顶点缓冲：4 顶点，R32G32(position) + R32G32(texcoord)，upload heap
    {
        struct Vertex { float x, y; float u, v; };
        Vertex verts[4] = {
            {-1.0f, -1.0f, 0.0f, 1.0f},   // bottom-left
            { 1.0f, -1.0f, 1.0f, 1.0f},   // bottom-right
            {-1.0f,  1.0f, 0.0f, 0.0f},   // top-left
            { 1.0f,  1.0f, 1.0f, 0.0f},   // top-right
        };
        D3D12_HEAP_PROPERTIES hp{};
        hp.Type = D3D12_HEAP_TYPE_UPLOAD;
        hp.CPUPageProperty = D3D12_CPU_PAGE_PROPERTY_UNKNOWN;
        hp.MemoryPoolPreference = D3D12_MEMORY_POOL_UNKNOWN;
        D3D12_RESOURCE_DESC rd{};
        rd.Dimension = D3D12_RESOURCE_DIMENSION_BUFFER;
        rd.Width = sizeof(verts);
        rd.Height = 1;
        rd.DepthOrArraySize = 1;
        rd.MipLevels = 1;
        rd.SampleDesc.Count = 1;
        rd.Layout = D3D12_TEXTURE_LAYOUT_ROW_MAJOR;
        rd.Flags = D3D12_RESOURCE_FLAG_NONE;
        HRESULT hr = gCtx.device->CreateCommittedResource(&hp, D3D12_HEAP_FLAG_NONE,
            &rd, D3D12_RESOURCE_STATE_GENERIC_READ, nullptr,
            IID_PPV_ARGS(&bp->vertBuf));
        if (FAILED(hr)) { err = "initBlitPipeline: vertBuf create hr=0x" + hrText(hr); return; }
        void* p = nullptr;
        hr = bp->vertBuf->Map(0, nullptr, &p);
        if (SUCCEEDED(hr) && p) {
            std::memcpy(p, verts, sizeof(verts));
            bp->vertBuf->Unmap(0, nullptr);
        }
        bp->vbView.BufferLocation = bp->vertBuf->GetGPUVirtualAddress();
        bp->vbView.SizeInBytes = sizeof(verts);
        bp->vbView.StrideInBytes = sizeof(Vertex);
    }

    // 索引缓冲：2 个三角形（顺时针，CullMode=NONE，顺序无关）
    {
        uint16_t idxs[6] = {0, 1, 2, 1, 3, 2};
        D3D12_HEAP_PROPERTIES hp{};
        hp.Type = D3D12_HEAP_TYPE_UPLOAD;
        D3D12_RESOURCE_DESC rd{};
        rd.Dimension = D3D12_RESOURCE_DIMENSION_BUFFER;
        rd.Width = sizeof(idxs);
        rd.Height = 1; rd.DepthOrArraySize = 1; rd.MipLevels = 1;
        rd.SampleDesc.Count = 1; rd.Layout = D3D12_TEXTURE_LAYOUT_ROW_MAJOR;
        rd.Flags = D3D12_RESOURCE_FLAG_NONE;
        HRESULT hr = gCtx.device->CreateCommittedResource(&hp, D3D12_HEAP_FLAG_NONE,
            &rd, D3D12_RESOURCE_STATE_GENERIC_READ, nullptr,
            IID_PPV_ARGS(&bp->idxBuf));
        if (FAILED(hr)) { err = "initBlitPipeline: idxBuf create hr=0x" + hrText(hr); return; }
        void* p = nullptr;
        hr = bp->idxBuf->Map(0, nullptr, &p);
        if (SUCCEEDED(hr) && p) {
            std::memcpy(p, idxs, sizeof(idxs));
            bp->idxBuf->Unmap(0, nullptr);
        }
        bp->ibView.BufferLocation = bp->idxBuf->GetGPUVirtualAddress();
        bp->ibView.SizeInBytes = sizeof(idxs);
        bp->ibView.Format = DXGI_FORMAT_R16_UINT;
    }

    bp->rootSig = rootSig;
    bp->pso = pso;
    bp->psoSharpen = psoSharpen;
    gCtx.blitPipeline = std::move(bp);
    dbgLogInfo("initBlitPipeline: done rootSig=%p pso=%p psoSharpen=%p",
        (void*)rootSig.Get(), (void*)pso.Get(), (void*)psoSharpen.Get());
}

const BlitPipeline* getBlitPipeline() {
    return gCtx.blitPipeline.get();
}

bool blitBindSourceTexture(CommandContext* ctx, Dx12Object* srcTex,
    ID3D12GraphicsCommandList* cmd, std::string& err) {
    if (!srcTex || !srcTex->resource) {
        err = "blitBindSourceTexture: null or invalid srcTex";
        return false;
    }
    // 源纹理过渡到 PIXEL_SHADER_RESOURCE（采样必需）。
    transitionTextureTo(ctx, srcTex,
        D3D12_RESOURCE_STATE_NON_PIXEL_SHADER_RESOURCE
        | D3D12_RESOURCE_STATE_PIXEL_SHADER_RESOURCE);
    return blitBindRawTextureSRV(ctx, srcTex->resource.Get(), cmd, err);
}

bool blitBindRawTextureSRV(CommandContext* ctx, ID3D12Resource* res,
    ID3D12GraphicsCommandList* cmd, std::string& err) {
    if (!ctx || !res) {
        err = "blitBindRawTextureSRV: null ctx/resource";
        return false;
    }
    // P24 fix（黑屏根因之一）：SRV 必须写入命令列表当前设置的堆。
    // 此前在 srvHeap 分配 SRV 并直接 SetGraphicsRootDescriptorTable，但
    // beginCommandList 只 SetDescriptorHeaps({drawHeap}) → 每帧验证错误
    // "descriptor heap containing handle is different from currently set
    // descriptor heap"（dx12-native.log 658 行），根表绑定无效。
    // 改为复用 pushDescriptors 的机制：把 SRV 写到本帧 drawHeap 瞬态槽位，
    // root table 绑定该槽位的 GPU 句柄（与命令列表当前堆一致）。
    if (ctx->nextDrawSlot + 1 > syncRingCapacity()) {
        err = "blitBindRawTextureSRV: draw descriptor heap exhausted for this frame";
        return false;
    }
    SIZE_T base = (SIZE_T)(ctx->drawHeapSlotBase + ctx->nextDrawSlot) * gCtx.drawInc;
    D3D12_CPU_DESCRIPTOR_HANDLE srvCpu = gCtx.drawHeap->GetCPUDescriptorHandleForHeapStart();
    srvCpu.ptr += base;
    ctx->nextDrawSlot += 1;

    DXGI_FORMAT viewFmt = res->GetDesc().Format;
    switch (viewFmt) {
        case DXGI_FORMAT_D32_FLOAT:            viewFmt = DXGI_FORMAT_R32_FLOAT; break;
        case DXGI_FORMAT_D16_UNORM:            viewFmt = DXGI_FORMAT_R16_UNORM; break;
        default: break;
    }
    D3D12_SHADER_RESOURCE_VIEW_DESC srvDesc{};
    srvDesc.Format = viewFmt;
    srvDesc.Shader4ComponentMapping = D3D12_DEFAULT_SHADER_4_COMPONENT_MAPPING;
    srvDesc.ViewDimension = D3D12_SRV_DIMENSION_TEXTURE2D;
    srvDesc.Texture2D.MipLevels = 1;
    srvDesc.Texture2D.MostDetailedMip = 0;
    gCtx.device->CreateShaderResourceView(res, &srvDesc, srvCpu);

    // 绑定根描述符表（表 0 = blit 的 SRV；drawHeap 已是命令列表当前设置的堆）。
    D3D12_GPU_DESCRIPTOR_HANDLE srvGpu = gCtx.drawHeap->GetGPUDescriptorHandleForHeapStart();
    srvGpu.ptr += base;
    cmd->SetGraphicsRootDescriptorTable(0, srvGpu);
    // 逐帧诊断（每帧 1 次 stderr+文件 flush）→ DEBUG，需 DX12_LOG_VERBOSE=1 才输出。
    dbgLogDebug("blitBindRawTextureSRV: drawHeapSlotBase=%u nextDrawSlot=%u srvGpu=%llx",
        ctx->drawHeapSlotBase, ctx->nextDrawSlot, (unsigned long long)srvGpu.ptr);
    return true;
}

// ---------------------------------------------------------------------------
// 图形增强：帧生成（自研帧间线性插值，非 NVIDIA DLSS-G）
// ---------------------------------------------------------------------------
//
// 原理：显卡每渲染一帧真实画面并 present 之后，再额外 present 一张由
// 「上一真实帧」与「当前真实帧」按权重混合出的插值帧，使显示器收到的帧数翻倍。
// DLSS-G 需要引擎提供运动矢量 + jitter 并由光流网络做像素级重投影；本模组没有
// 这些输入，因此这里是纯屏幕空间的线性插值：快速运动时会出现轻微重影，
// 插值权重可在视频设置中调节。
//
// 全部历史帧状态都只在渲染线程内维护（避免跨线程索引竞争）：
//   1. CopyResource: 真实 backbuffer → hist[write]
//   2. 全屏 quad 绘制 lerp(hist[read], hist[write], weight) → 新 backbuffer
//   3. present 新 backbuffer
namespace {

// 自研帧生成 PS：在上一真实帧 hist0 与当前真实帧 hist1 之间按运动矢量
// 重投影采样。静态 UI（两帧同位像素一致）保持原样不参与扭曲；运动区域先用
// 当前帧 MV 分别向历史/当前方向采样，再对遮挡/不连续像素回退到最近真实帧，
// 避免简单屏幕空间 cross-fade 造成的拖影与闪动。
static const char kFrameGenPS[] =
    "struct VS_OUT { float4 pos : SV_Position; float2 tc : TEXCOORD0; };\n"
    "Texture2D<float4> hist0 : register(t0, space0);\n"
    "Texture2D<float4> hist1 : register(t1, space0);\n"
    "Texture2D<float2> motionTex : register(t2, space0);\n"
    "SamplerState fgSampler : register(s0, space0);\n"
    "cbuffer FrameGenParams : register(b0, space0) {\n"
    "    float weight;\n"
    "    float hist0IsPrev;\n"
    "    float hasMotion;\n"
    "    float pad0;\n"
    "    float2 outSize;\n"
    "    float2 mvSize;\n"
    "};\n"
    "float4 main(VS_OUT IN) : SV_Target {\n"
    "    float2 uv = IN.tc;\n"
    "    float4 c0 = hist0.Sample(fgSampler, uv);\n"
    "    float4 c1 = hist1.Sample(fgSampler, uv);\n"
    "    float4 prevCol = hist0IsPrev > 0.5f ? c0 : c1;\n"
    "    float4 curCol = hist0IsPrev > 0.5f ? c1 : c0;\n"
    "    float3 sameDV = abs(c0.rgb - c1.rgb);\n"
    "    float sameDiff = max(sameDV.r, max(sameDV.g, sameDV.b));\n"
    "    float3 baseBlend = lerp(prevCol.rgb, curCol.rgb, weight);\n"
    "    // HUD/GUI/静态贴图：两帧几乎一致，按权重稳定混合，不能直接返回 c0\n"
    "    // （hist0 在奇偶帧分别是 prev/cur，会交替闪 1 个色阶）。\n"
    "    if (sameDiff < 0.012f) return float4(baseBlend, 1.0f);\n"
    "    // 统一 tie：t=0.5 永远取当前真实帧，避免奇偶帧在 prev/cur 间抖动。\n"
    "    float3 nearest = weight < 0.5f ? prevCol.rgb : curCol.rgb;\n"
    "    if (hasMotion < 0.5f) {\n"
    "        float3 d = abs(prevCol.rgb - curCol.rgb);\n"
    "        float diff = max(d.r, max(d.g, d.b));\n"
    "        float keep = saturate((diff - 0.05f) / 0.16f);\n"
    "        return float4(lerp(baseBlend, nearest, keep), 1.0f);\n"
    "    }\n"
    "    float2 mv = motionTex.Sample(fgSampler, uv).xy;\n"
    "    float2 invMv = 1.0f / max(mvSize, float2(1.0f, 1.0f));\n"
    "    float2 mvUV = mv * invMv;\n"
    "    // 无效/过大运动矢量（切镜头、NaN、越界）直接回退真实帧。\n"
    "    if (!(mv.x == mv.x) || !(mv.y == mv.y) || dot(mvUV, mvUV) > 0.36f) {\n"
    "        return float4(nearest, 1.0f);\n"
    "    }\n"
    "    float2 uvPrev = uv + weight * mvUV;\n"
    "    float2 uvCur = uv + (weight - 1.0f) * mvUV;\n"
    "    float4 pWarp = hist0IsPrev > 0.5f ? hist0.Sample(fgSampler, uvPrev)\n"
    "                                     : hist1.Sample(fgSampler, uvPrev);\n"
    "    float4 cWarp = hist0IsPrev > 0.5f ? hist1.Sample(fgSampler, uvCur)\n"
    "                                     : hist0.Sample(fgSampler, uvCur);\n"
    "    float3 wd = abs(pWarp.rgb - cWarp.rgb);\n"
    "    float warpDiff = max(wd.r, max(wd.g, wd.b));\n"
    "    // 运动补偿只有确实比同位采样更一致时才采用（UI/手部/动画贴图走同位路径）。\n"
    "    float useWarp = step(warpDiff + 0.015f, sameDiff);\n"
    "    float reject = saturate((warpDiff - 0.06f) / 0.18f);\n"
    "    float3 warped = lerp(pWarp.rgb, cWarp.rgb, weight);\n"
    "    float3 motionResult = lerp(warped, nearest, reject);\n"
    "    float sameKeep = saturate((sameDiff - 0.05f) / 0.16f);\n"
    "    float3 sameResult = lerp(baseBlend, nearest, sameKeep);\n"
    "    return float4(lerp(sameResult, motionResult, useWarp), 1.0f);\n"
    "}\n";

struct FrameGenResources {
    bool ready = false;
    UINT width = 0;
    UINT height = 0;
    DXGI_FORMAT format = DXGI_FORMAT_R8G8B8A8_UNORM;
    ComPtr<ID3D12Resource> histTex[2];                 // 历史真实帧（backbuffer 尺寸）
    ComPtr<ID3D12Resource> dummyMv;                    // 1x1 R16G16 dummy（无 MV 时绑定）
    ComPtr<ID3D12DescriptorHeap> srvHeap;              // 5 个 SRV 槽位（shader visible）
    D3D12_CPU_DESCRIPTOR_HANDLE srvCpu[5]{};           // 0/1=hist0/1, 2..4=各槽位 MV
    D3D12_GPU_DESCRIPTOR_HANDLE srvGpu[5]{};
    ID3D12Resource* boundMvRes[3]{};                   // 各槽位当前绑定到 2..4 的 MV 资源
    int writeIndex = 0;                                // 下一帧写入的 hist 下标
    int filledIndex = 0;                               // 本帧已捕获的 hist 下标（= 当前真实帧）
    bool haveHistory = false;                          // 是否已有一帧可供插值
    UINT64 realFrameCounter = 0;                       // 真实帧序号（每帧递增）
    UINT64 histFrameCounter = 0;                       // 最后一次成功捕获时的帧序号
    ComPtr<ID3D12RootSignature> rootSig;
    ComPtr<ID3D12PipelineState> pso;
    CommandContext* ctx = nullptr;                     // 帧生成专用命令上下文
};

static FrameGenResources gFrameGen;
static int gFrameGenMode = 0;
static float gFrameGenWeight = 0.5f;
static int gFrameGenFrames = 1;

// 释放历史纹理与 SRV 堆（先等 GPU 完成上一笔帧生成提交，避免 use-after-free）。
void fgReleaseHistory() {
    if (gFrameGen.ctx && gFrameGen.ctx->fenceValue > 0) {
        std::string e;
        if (!waitForFenceValue(gFrameGen.ctx, gFrameGen.ctx->fenceValue,
                5'000'000'000ULL, e)) {
            dbgLog("frameGen: wait before release FAILED: %s", e.c_str());
        }
    }
    gFrameGen.histTex[0].Reset();
    gFrameGen.histTex[1].Reset();
    gFrameGen.dummyMv.Reset();
    gFrameGen.srvHeap.Reset();
    for (auto& r : gFrameGen.boundMvRes) r = nullptr;
    gFrameGen.width = 0;
    gFrameGen.height = 0;
    gFrameGen.ready = false;
    gFrameGen.haveHistory = false;
    gFrameGen.writeIndex = 0;
    gFrameGen.filledIndex = 0;
}

// 根签名：table(hist t0,t1) + table(motion t2) + b0(8 x 32bit) + static sampler s0。
bool fgCreatePipeline(DXGI_FORMAT rtFormat, std::string& err) {
    D3D12_DESCRIPTOR_RANGE srvRange{};
    srvRange.RangeType = D3D12_DESCRIPTOR_RANGE_TYPE_SRV;
    srvRange.NumDescriptors = 2;                       // t0/t1 = hist0/hist1
    srvRange.BaseShaderRegister = 0;
    srvRange.RegisterSpace = 0;
    srvRange.OffsetInDescriptorsFromTableStart = D3D12_DESCRIPTOR_RANGE_OFFSET_APPEND;

    D3D12_ROOT_DESCRIPTOR_TABLE table{};
    table.NumDescriptorRanges = 1;
    table.pDescriptorRanges = &srvRange;

    D3D12_DESCRIPTOR_RANGE mvRange{};
    mvRange.RangeType = D3D12_DESCRIPTOR_RANGE_TYPE_SRV;
    mvRange.NumDescriptors = 1;                        // t2 = 当前帧运动矢量
    mvRange.BaseShaderRegister = 2;
    mvRange.RegisterSpace = 0;
    mvRange.OffsetInDescriptorsFromTableStart = D3D12_DESCRIPTOR_RANGE_OFFSET_APPEND;

    D3D12_ROOT_DESCRIPTOR_TABLE mvTable{};
    mvTable.NumDescriptorRanges = 1;
    mvTable.pDescriptorRanges = &mvRange;

    D3D12_ROOT_PARAMETER params[3] = {};
    params[0].ParameterType = D3D12_ROOT_PARAMETER_TYPE_DESCRIPTOR_TABLE;
    params[0].DescriptorTable = table;
    params[0].ShaderVisibility = D3D12_SHADER_VISIBILITY_PIXEL;
    params[1].ParameterType = D3D12_ROOT_PARAMETER_TYPE_DESCRIPTOR_TABLE;
    params[1].DescriptorTable = mvTable;
    params[1].ShaderVisibility = D3D12_SHADER_VISIBILITY_PIXEL;
    params[2].ParameterType = D3D12_ROOT_PARAMETER_TYPE_32BIT_CONSTANTS;
    params[2].Constants.ShaderRegister = 0;
    params[2].Constants.RegisterSpace = 0;
    params[2].Constants.Num32BitValues = 8;
    params[2].ShaderVisibility = D3D12_SHADER_VISIBILITY_PIXEL;

    D3D12_STATIC_SAMPLER_DESC staticSam{};
    staticSam.Filter = D3D12_FILTER_MIN_MAG_MIP_LINEAR;
    staticSam.AddressU = D3D12_TEXTURE_ADDRESS_MODE_CLAMP;
    staticSam.AddressV = D3D12_TEXTURE_ADDRESS_MODE_CLAMP;
    staticSam.AddressW = D3D12_TEXTURE_ADDRESS_MODE_CLAMP;
    staticSam.MipLODBias = 0.0f;
    staticSam.MaxAnisotropy = 1;
    staticSam.ComparisonFunc = D3D12_COMPARISON_FUNC_NEVER;
    staticSam.BorderColor = D3D12_STATIC_BORDER_COLOR_OPAQUE_BLACK;
    staticSam.MinLOD = 0.0f;
    staticSam.MaxLOD = D3D12_FLOAT32_MAX;
    staticSam.ShaderRegister = 0;
    staticSam.RegisterSpace = 0;
    staticSam.ShaderVisibility = D3D12_SHADER_VISIBILITY_PIXEL;

    D3D12_ROOT_SIGNATURE_DESC rsDesc{};
    rsDesc.NumParameters = 3;
    rsDesc.pParameters = params;
    rsDesc.NumStaticSamplers = 1;
    rsDesc.pStaticSamplers = &staticSam;
    rsDesc.Flags = D3D12_ROOT_SIGNATURE_FLAG_ALLOW_INPUT_ASSEMBLER_INPUT_LAYOUT;

    ComPtr<ID3DBlob> rsBlob, rsErr;
    HRESULT hr = D3D12SerializeRootSignature(&rsDesc, D3D_ROOT_SIGNATURE_VERSION_1_0,
        &rsBlob, &rsErr);
    if (FAILED(hr)) {
        err = "frameGen: SerializeRootSignature hr=0x" + hrText(hr);
        return false;
    }
    hr = gCtx.device->CreateRootSignature(0, rsBlob->GetBufferPointer(),
        rsBlob->GetBufferSize(), IID_PPV_ARGS(&gFrameGen.rootSig));
    if (FAILED(hr)) {
        err = "frameGen: CreateRootSignature hr=0x" + hrText(hr);
        return false;
    }

    // VS 复用 blit 的顶点输入布局（POSITION + TEXCOORD，即 kBlitVS）。
    std::vector<uint8_t> vsBytes(kBlitVS, kBlitVS + sizeof(kBlitVS));
    std::vector<uint8_t> psBytes(kFrameGenPS, kFrameGenPS + sizeof(kFrameGenPS));
    ComPtr<ID3DBlob> vsBlob, psBlob;
    if (!compileShaderBytecode(vsBytes, "framegen_vs", "vs_5_1", vsBlob, err)) return false;
    if (!compileShaderBytecode(psBytes, "framegen_ps", "ps_5_1", psBlob, err)) return false;

    D3D12_INPUT_ELEMENT_DESC ie[2] = {};
    ie[0].SemanticName = "POSITION";
    ie[0].Format = DXGI_FORMAT_R32G32_FLOAT;
    ie[0].InputSlot = 0;
    ie[0].AlignedByteOffset = 0;
    ie[0].InputSlotClass = D3D12_INPUT_CLASSIFICATION_PER_VERTEX_DATA;
    ie[1].SemanticName = "TEXCOORD";
    ie[1].Format = DXGI_FORMAT_R32G32_FLOAT;
    ie[1].InputSlot = 0;
    ie[1].AlignedByteOffset = 8;
    ie[1].InputSlotClass = D3D12_INPUT_CLASSIFICATION_PER_VERTEX_DATA;

    D3D12_RENDER_TARGET_BLEND_DESC rtBlend{};
    rtBlend.BlendEnable = FALSE;
    rtBlend.LogicOpEnable = FALSE;
    rtBlend.SrcBlend = D3D12_BLEND_ONE;
    rtBlend.DestBlend = D3D12_BLEND_ZERO;
    rtBlend.BlendOp = D3D12_BLEND_OP_ADD;
    rtBlend.SrcBlendAlpha = D3D12_BLEND_ONE;
    rtBlend.DestBlendAlpha = D3D12_BLEND_ZERO;
    rtBlend.BlendOpAlpha = D3D12_BLEND_OP_ADD;
    rtBlend.LogicOp = D3D12_LOGIC_OP_NOOP;
    rtBlend.RenderTargetWriteMask = D3D12_COLOR_WRITE_ENABLE_ALL;

    D3D12_BLEND_DESC blendDesc{};
    blendDesc.AlphaToCoverageEnable = FALSE;
    blendDesc.IndependentBlendEnable = FALSE;
    blendDesc.RenderTarget[0] = rtBlend;

    D3D12_RASTERIZER_DESC rasterDesc{};
    rasterDesc.FillMode = D3D12_FILL_MODE_SOLID;
    rasterDesc.CullMode = D3D12_CULL_MODE_NONE;
    rasterDesc.FrontCounterClockwise = FALSE;
    rasterDesc.DepthBias = D3D12_DEFAULT_DEPTH_BIAS;
    rasterDesc.DepthBiasClamp = D3D12_DEFAULT_DEPTH_BIAS_CLAMP;
    rasterDesc.SlopeScaledDepthBias = D3D12_DEFAULT_SLOPE_SCALED_DEPTH_BIAS;
    rasterDesc.DepthClipEnable = TRUE;
    rasterDesc.MultisampleEnable = FALSE;
    rasterDesc.AntialiasedLineEnable = FALSE;

    D3D12_DEPTH_STENCIL_DESC dsDesc{};
    dsDesc.DepthEnable = FALSE;
    dsDesc.DepthWriteMask = D3D12_DEPTH_WRITE_MASK_ZERO;
    dsDesc.StencilEnable = FALSE;

    D3D12_GRAPHICS_PIPELINE_STATE_DESC psoDesc{};
    psoDesc.pRootSignature = gFrameGen.rootSig.Get();
    psoDesc.VS = { vsBlob->GetBufferPointer(), vsBlob->GetBufferSize() };
    psoDesc.PS = { psBlob->GetBufferPointer(), psBlob->GetBufferSize() };
    psoDesc.InputLayout = { ie, 2 };
    psoDesc.PrimitiveTopologyType = D3D12_PRIMITIVE_TOPOLOGY_TYPE_TRIANGLE;
    psoDesc.NumRenderTargets = 1;
    psoDesc.RTVFormats[0] = rtFormat;
    psoDesc.DSVFormat = DXGI_FORMAT_UNKNOWN;
    psoDesc.SampleDesc.Count = 1;
    psoDesc.SampleMask = UINT_MAX;
    psoDesc.BlendState = blendDesc;
    psoDesc.RasterizerState = rasterDesc;
    psoDesc.DepthStencilState = dsDesc;
    hr = gCtx.device->CreateGraphicsPipelineState(&psoDesc, IID_PPV_ARGS(&gFrameGen.pso));
    if (FAILED(hr)) {
        err = "frameGen: CreateGraphicsPipelineState hr=0x" + hrText(hr);
        return false;
    }
    return true;
}

// 确保历史纹理 / SRV / 管线与当前 surface 尺寸一致（尺寸变化时重建）。
bool fgEnsure(Dx12Surface* s, std::string& err) {
    if (!gCtx.device) { err = "frameGen: device not initialized"; return false; }
    if (gFrameGen.ready && gFrameGen.width == s->width &&
        gFrameGen.height == s->height && gFrameGen.format == s->format) {
        return true;
    }
    const bool formatChanged = gFrameGen.format != s->format;
    fgReleaseHistory();
    if (formatChanged) {
        gFrameGen.pso.Reset();
        gFrameGen.rootSig.Reset();
    }

    for (int i = 0; i < 2; ++i) {
        D3D12_HEAP_PROPERTIES hp{};
        hp.Type = D3D12_HEAP_TYPE_DEFAULT;
        D3D12_RESOURCE_DESC rd{};
        rd.Dimension = D3D12_RESOURCE_DIMENSION_TEXTURE2D;
        rd.Width = s->width;
        rd.Height = s->height;
        rd.DepthOrArraySize = 1;
        rd.MipLevels = 1;
        rd.Format = s->format;
        rd.SampleDesc.Count = 1;
        rd.Flags = D3D12_RESOURCE_FLAG_NONE;
        HRESULT hr = gCtx.device->CreateCommittedResource(&hp, D3D12_HEAP_FLAG_NONE,
            &rd, D3D12_RESOURCE_STATE_COMMON, nullptr,
            IID_PPV_ARGS(&gFrameGen.histTex[i]));
        if (FAILED(hr)) {
            err = "frameGen: create hist texture hr=0x" + hrText(hr);
            fgReleaseHistory();
            return false;
        }
    }

    {
        D3D12_HEAP_PROPERTIES hp{};
        hp.Type = D3D12_HEAP_TYPE_DEFAULT;
        D3D12_RESOURCE_DESC rd{};
        rd.Dimension = D3D12_RESOURCE_DIMENSION_TEXTURE2D;
        rd.Width = 1;
        rd.Height = 1;
        rd.DepthOrArraySize = 1;
        rd.MipLevels = 1;
        rd.Format = DXGI_FORMAT_R16G16_FLOAT;
        rd.SampleDesc.Count = 1;
        rd.Flags = D3D12_RESOURCE_FLAG_NONE;
        HRESULT hr = gCtx.device->CreateCommittedResource(&hp, D3D12_HEAP_FLAG_NONE,
            &rd, D3D12_RESOURCE_STATE_COMMON, nullptr,
            IID_PPV_ARGS(&gFrameGen.dummyMv));
        if (FAILED(hr)) {
            err = "frameGen: create dummy motion texture hr=0x" + hrText(hr);
            fgReleaseHistory();
            return false;
        }
    }

    D3D12_DESCRIPTOR_HEAP_DESC hd{};
    hd.Type = D3D12_DESCRIPTOR_HEAP_TYPE_CBV_SRV_UAV;
    hd.NumDescriptors = 5;  // hist0, hist1, 3 个槽位的当前帧 MV
    hd.Flags = D3D12_DESCRIPTOR_HEAP_FLAG_SHADER_VISIBLE;
    HRESULT hr = gCtx.device->CreateDescriptorHeap(&hd, IID_PPV_ARGS(&gFrameGen.srvHeap));
    if (FAILED(hr)) {
        err = "frameGen: create srv heap hr=0x" + hrText(hr);
        fgReleaseHistory();
        return false;
    }
    const UINT inc = gCtx.device->GetDescriptorHandleIncrementSize(
        D3D12_DESCRIPTOR_HEAP_TYPE_CBV_SRV_UAV);
    D3D12_CPU_DESCRIPTOR_HANDLE cpu0 = gFrameGen.srvHeap->GetCPUDescriptorHandleForHeapStart();
    D3D12_GPU_DESCRIPTOR_HANDLE gpu0 = gFrameGen.srvHeap->GetGPUDescriptorHandleForHeapStart();
    for (int i = 0; i < 5; ++i) {
        gFrameGen.srvCpu[i] = cpu0;
        gFrameGen.srvCpu[i].ptr += (SIZE_T)i * inc;
        gFrameGen.srvGpu[i] = gpu0;
        gFrameGen.srvGpu[i].ptr += (UINT64)i * inc;
    }

    // 颜色 SRV 固定绑定 hist0→t0 / hist1→t1；运动矢量 SRV 在 2..4，
    // 按当前命令槽位取用，避免运行中覆盖 GPU 仍在读取的描述符。
    D3D12_SHADER_RESOURCE_VIEW_DESC sd{};
    sd.Format = s->format;
    sd.ViewDimension = D3D12_SRV_DIMENSION_TEXTURE2D;
    sd.Shader4ComponentMapping = D3D12_DEFAULT_SHADER_4_COMPONENT_MAPPING;
    sd.Texture2D.MipLevels = 1;
    gCtx.device->CreateShaderResourceView(gFrameGen.histTex[0].Get(), &sd, gFrameGen.srvCpu[0]);
    gCtx.device->CreateShaderResourceView(gFrameGen.histTex[1].Get(), &sd, gFrameGen.srvCpu[1]);

    D3D12_SHADER_RESOURCE_VIEW_DESC mvSd{};
    mvSd.Format = DXGI_FORMAT_R16G16_FLOAT;
    mvSd.ViewDimension = D3D12_SRV_DIMENSION_TEXTURE2D;
    mvSd.Shader4ComponentMapping = D3D12_DEFAULT_SHADER_4_COMPONENT_MAPPING;
    mvSd.Texture2D.MipLevels = 1;
    for (int i = 0; i < 3; ++i) {
        gCtx.device->CreateShaderResourceView(gFrameGen.dummyMv.Get(), &mvSd,
            gFrameGen.srvCpu[2 + i]);
        gFrameGen.boundMvRes[i] = gFrameGen.dummyMv.Get();
    }

    if (!gFrameGen.pso) {
        if (!fgCreatePipeline(s->format, err)) { fgReleaseHistory(); return false; }
    }
    if (!gFrameGen.ctx) {
        // 每真实帧最多 1 次捕获 + 5 张生成帧，用 16 路 ring 避免被刚提交的
        // per-list fence 阻塞（否则生成循环会被主帧 GPU 执行时间串行化）。
        gFrameGen.ctx = createCommandEncoderWithRing(kMaxCommandRing, err);
        if (!gFrameGen.ctx) { fgReleaseHistory(); return false; }
    }

    gFrameGen.width = s->width;
    gFrameGen.height = s->height;
    gFrameGen.format = s->format;
    gFrameGen.ready = true;
    gFrameGen.haveHistory = false;
    gFrameGen.writeIndex = 0;
    gFrameGen.filledIndex = 0;
    dbgLogInfo("frameGen: history ready %ux%u fmt=%d", s->width, s->height, (int)s->format);
    return true;
}

// 捕获本真实帧到 hist[write]。**必须在 present 之前调用**：Present 之后
// backbuffer 归 DXGI 所有，再读属于未定义行为。
// canInterp 输出「上一帧的历史是否仍然有效」——若帧生成刚被关闭过若干帧，
// 历史帧会过期，此时不插值（否则会出现跨越大段时间的诡异混合）。
bool fgCapture(Dx12Surface* s, bool& canInterp, std::string& err) {
    canInterp = false;
    CommandContext* ctx = gFrameGen.ctx;
    if (!ctx || !gFrameGen.ready) { err = "frameGen: not ready"; return false; }
    if (!s || s->currentImageIndex < 0 ||
        s->currentImageIndex >= (int)s->backBuffers.size()) {
        err = "frameGen: no acquired back buffer";
        return false;
    }
    ID3D12Resource* bb = s->backBuffers[(size_t)s->currentImageIndex].Get();
    ID3D12Resource* dst = gFrameGen.histTex[gFrameGen.writeIndex].Get();
    if (!bb || !dst) { err = "frameGen: null resource"; return false; }

    canInterp = gFrameGen.haveHistory &&
        (gFrameGen.realFrameCounter - gFrameGen.histFrameCounter == 1);

    if (!beginCommandList(ctx, err)) return false;
    ID3D12GraphicsCommandList* cmd = ctx->commandList;
    // PRESENT 与 COMMON 同为 0，backbuffer 的锚点统一用 COMMON。
    transitionTo(ctx, bb, D3D12_RESOURCE_STATE_COMMON, D3D12_RESOURCE_STATE_COPY_SOURCE);
    transitionTo(ctx, dst, D3D12_RESOURCE_STATE_COMMON, D3D12_RESOURCE_STATE_COPY_DEST);
    cmd->CopyResource(dst, bb);
    transitionTo(ctx, dst, D3D12_RESOURCE_STATE_COPY_DEST, D3D12_RESOURCE_STATE_COMMON);
    transitionTo(ctx, bb, D3D12_RESOURCE_STATE_COPY_SOURCE, D3D12_RESOURCE_STATE_COMMON);
    if (submitCommandList(ctx, err) == 0) return false;

    gFrameGen.haveHistory = true;
    gFrameGen.histFrameCounter = gFrameGen.realFrameCounter;
    // 记录本帧落在哪个槽位，并翻转下一帧的写入槽位（无论插值帧是否绘制成功，
    // 历史槽位必须轮转，否则下一帧会把刚捕获的帧覆盖掉）。
    gFrameGen.filledIndex = gFrameGen.writeIndex;
    gFrameGen.writeIndex ^= 1;
    return true;
}

bool fgUpdateMotionSrv(int slot, ID3D12Resource* mv, std::string& err) {
    if (!gFrameGen.ready || slot < 0 || slot >= 3) return false;
    ID3D12Resource* res = (mv && mv != gFrameGen.dummyMv.Get())
        ? mv : gFrameGen.dummyMv.Get();
    if (!res) { err = "frameGen: no motion resource"; return false; }
    if (gFrameGen.boundMvRes[slot] == res) return true;
    D3D12_SHADER_RESOURCE_VIEW_DESC sd{};
    sd.Format = DXGI_FORMAT_R16G16_FLOAT;
    sd.ViewDimension = D3D12_SRV_DIMENSION_TEXTURE2D;
    sd.Shader4ComponentMapping = D3D12_DEFAULT_SHADER_4_COMPONENT_MAPPING;
    sd.Texture2D.MipLevels = 1;
    gCtx.device->CreateShaderResourceView(res, &sd, gFrameGen.srvCpu[2 + slot]);
    gFrameGen.boundMvRes[slot] = res;
    return true;
}

// 用新 acquire 的 backbuffer 绘制 prev/cur 之间 phase=logicalT(0..1) 的帧。
// motion 非空时使用该槽位捕获的当前帧深度/MV 做运动补偿重投影；否则回退到
// 静态/屏幕空间混合。调用方负责在返回成功后 present 并处理 present fence。
bool fgDraw(Dx12Surface* s, float logicalT, const NgxDlssFrameMotion* motion,
    int motionSlot, int& presentedIdx, std::string& err) {
    presentedIdx = -1;
    CommandContext* ctx = gFrameGen.ctx;
    if (!ctx || !gFrameGen.ready) { err = "frameGen: not ready"; return false; }

    // 复用 blit 管线的顶点/索引缓冲（全屏四边形）。
    initBlitPipeline(err);
    const BlitPipeline* bp = getBlitPipeline();
    if (!bp) { err = "frameGen: blit pipeline not ready"; return false; }

    if (!acquireSurfaceForFrameGen(s, err)) return false;
    const int idx = s->currentImageIndex;
    if (idx < 0 || idx >= (int)s->rtvHandles.size()) {
        err = "frameGen: bad back buffer index";
        return false;
    }
    ID3D12Resource* dst = s->backBuffers[(size_t)idx].Get();
    ID3D12Resource* prev = gFrameGen.histTex[gFrameGen.filledIndex ^ 1].Get();
    ID3D12Resource* cur = gFrameGen.histTex[gFrameGen.filledIndex].Get();
    const UINT w = s->width;
    const UINT h = s->height;

    const bool hasMotion = motion && motion->valid && motion->mv
        && motion->renderW > 0 && motion->renderH > 0
        && motionSlot >= 0 && motionSlot < 3;
    if (hasMotion && !fgUpdateMotionSrv(motionSlot, motion->mv, err)) return false;
    ID3D12Resource* mvRes = hasMotion ? motion->mv : nullptr;

    if (!beginCommandList(ctx, err)) return false;
    ID3D12GraphicsCommandList* cmd = ctx->commandList;

    transitionTo(ctx, dst, D3D12_RESOURCE_STATE_COMMON, D3D12_RESOURCE_STATE_RENDER_TARGET);
    transitionTo(ctx, prev, D3D12_RESOURCE_STATE_COMMON, D3D12_RESOURCE_STATE_PIXEL_SHADER_RESOURCE);
    transitionTo(ctx, cur, D3D12_RESOURCE_STATE_COMMON, D3D12_RESOURCE_STATE_PIXEL_SHADER_RESOURCE);
    if (mvRes) {
        transitionTo(ctx, mvRes, D3D12_RESOURCE_STATE_COMMON,
            D3D12_RESOURCE_STATE_PIXEL_SHADER_RESOURCE);
    }

    // 帧生成使用独立描述符堆，块结束前不切回 drawHeap。
    ID3D12DescriptorHeap* heaps[] = { gFrameGen.srvHeap.Get() };
    cmd->SetDescriptorHeaps(1, heaps);
    cmd->SetGraphicsRootSignature(gFrameGen.rootSig.Get());
    cmd->SetPipelineState(gFrameGen.pso.Get());
    cmd->SetGraphicsRootDescriptorTable(0, gFrameGen.srvGpu[0]);
    cmd->SetGraphicsRootDescriptorTable(1,
        gFrameGen.srvGpu[2 + (hasMotion ? motionSlot : 0)]);
    // cbuffer: weight, hist0IsPrev, hasMotion, pad, outSize, mvSize
    const float t = std::max(0.0f, std::min(1.0f, logicalT));
    const float params[8] = {
        t,
        (gFrameGen.filledIndex == 1) ? 1.0f : 0.0f,
        hasMotion ? 1.0f : 0.0f,
        0.0f,
        (float)w, (float)h,
        hasMotion ? (float)motion->renderW : 1.0f,
        hasMotion ? (float)motion->renderH : 1.0f
    };
    cmd->SetGraphicsRoot32BitConstants(2, 8, params, 0);

    D3D12_CPU_DESCRIPTOR_HANDLE rtv = s->rtvHandles[(size_t)idx];
    cmd->OMSetRenderTargets(1, &rtv, FALSE, nullptr);
    D3D12_VIEWPORT vp{ 0.0f, 0.0f, (FLOAT)w, (FLOAT)h, 0.0f, 1.0f };
    D3D12_RECT rect{ 0, 0, (LONG)w, (LONG)h };
    cmd->RSSetViewports(1, &vp);
    cmd->RSSetScissorRects(1, &rect);
    cmd->IASetPrimitiveTopology(D3D_PRIMITIVE_TOPOLOGY_TRIANGLELIST);
    cmd->IASetVertexBuffers(0, 1, &bp->vbView);
    cmd->IASetIndexBuffer(&bp->ibView);
    cmd->DrawIndexedInstanced(6, 1, 0, 0, 0);

    transitionTo(ctx, dst, D3D12_RESOURCE_STATE_RENDER_TARGET, D3D12_RESOURCE_STATE_COMMON);
    if (mvRes) {
        transitionTo(ctx, mvRes, D3D12_RESOURCE_STATE_PIXEL_SHADER_RESOURCE,
            D3D12_RESOURCE_STATE_COMMON);
    }

    if (submitCommandList(ctx, err) == 0) return false;
    presentedIdx = idx;
    return true;
}

}  // namespace

void setFrameGenParams(int mode, float weight, int frames) {
    gFrameGenMode = mode == 1 ? 1 : 0;
    gFrameGenWeight = weight < 0.0f ? 0.0f : (weight > 1.0f ? 1.0f : weight);
    gFrameGenFrames = std::max(1, std::min(5, frames));
}

void getFrameGenParams(int& mode, float& weight, int& frames) {
    mode = gFrameGenMode;
    weight = gFrameGenWeight;
    frames = gFrameGenFrames;
}

// Present 节拍：把一帧生成的 N 张图按真实帧周期均匀铺开。实测周期用 EMA
// 平滑；周期异常（加载/暂停/切场景）时忽略并重置。只影响呈现时刻，不改
// F3/Sodium 的生成帧计数。
namespace {
std::chrono::steady_clock::time_point gPaceLastStart{};
bool gPaceHaveLast = false;
uint64_t gPaceEmaNs = 0;
uint64_t gPaceStartNs = 0;
uint64_t gPaceSlotNs = 0;

inline uint64_t steadyNowNs() {
    return (uint64_t)std::chrono::duration_cast<std::chrono::nanoseconds>(
        std::chrono::steady_clock::now().time_since_epoch()).count();
}
}  // namespace

void beginFrameGenPacing(int totalPresents) {
    uint64_t now = steadyNowNs();
    if (gPaceHaveLast) {
        uint64_t dt = now - gPaceStartNs;
        // 只接受正常游戏帧间隔；加载/切场景的大间隔直接丢弃并重置，且把
        // 周期上限压在 40ms（6x 时最长铺开 33ms），远低于主线程 100ms
        // waitForPendingPresents 超时阈值，避免把主线程卡到超时后抢锁。
        if (dt > 500'000ULL && dt < 50'000'000ULL) {
            gPaceEmaNs = gPaceEmaNs == 0
                ? dt
                : (gPaceEmaNs * 7ULL + dt * 3ULL) / 10ULL;
            if (gPaceEmaNs > 40'000'000ULL) gPaceEmaNs = 40'000'000ULL;
        } else if (dt >= 50'000'000ULL) {
            gPaceEmaNs = 0;
        }
    }
    gPaceLastStart = std::chrono::steady_clock::now();
    gPaceHaveLast = true;
    gPaceStartNs = now;
    int slots = std::max(1, totalPresents);
    gPaceSlotNs = gPaceEmaNs > 0 ? gPaceEmaNs / (uint64_t)slots : 0;
}

void paceFrameGenPresent(int index) {
    if (index <= 0 || gPaceSlotNs == 0) return;
    uint64_t target = gPaceStartNs + (uint64_t)index * gPaceSlotNs;
    for (;;) {
        if (!gRenderRunning) return;
        uint64_t now = steadyNowNs();
        if (now >= target) return;
        uint64_t rem = target - now;
        if (rem > 2'000'000ULL) {
            std::this_thread::sleep_for(std::chrono::microseconds((rem - 1'000'000ULL) / 1000ULL));
        } else if (rem > 120'000ULL) {
            std::this_thread::yield();
        }
        // 最后 ~120us 自旋，保持亚毫秒级均匀间隔。
    }
}

void destroyFrameGenResources() {
    fgReleaseHistory();
    if (gFrameGen.ctx) {
        destroyCommandEncoder(gFrameGen.ctx);
        gFrameGen.ctx = nullptr;
    }
    gFrameGen.rootSig.Reset();
    gFrameGen.pso.Reset();
    gFrameGen.realFrameCounter = 0;
    gFrameGen.histFrameCounter = 0;
    gFrameGenMode = 0;
}

// ---------------------------------------------------------------------------
// P33 async：独立的 C++ 渲染线程
// ---------------------------------------------------------------------------
namespace {

// 四阶段 Windows events（manual-reset，多线程安全）
HANDLE gEvtBeginFrame     = nullptr;  // 主线程→渲染线程：开始新帧
HANDLE gEvtRecordingReady = nullptr;  // 渲染线程→主线程：可以 push 命令了
HANDLE gEvtCommandsReady  = nullptr;  // 主线程→渲染线程：所有命令已入队
HANDLE gEvtSubmitDone     = nullptr;  // 渲染线程→主线程：命令已提交（不再等 Present）

// P48（多帧飞行）：Present 完成护栏。
// 主线程不再每帧等 Present 返回，因此它可能在上一帧 Present 尚未完成时就去
// acquire 下一个 back buffer。GetCurrentBackBufferIndex 只在 Present 之后轮转，
// 提前 acquire 会拿到同一个 buffer（两帧写同一处 → 闪帧/撕裂）。
// acquireSurface 在真正 acquire 前等待「已提交帧数 == 已完成 Present 帧数」，
// 通常为 0ms（主线程录制耗时 ≫ 渲染线程 Present 耗时）。
std::mutex gPresentMtx;
std::condition_variable gPresentCv;
UINT64 gSubmittedFrames = 0;   // 已完成 ExecuteCommandLists 的帧数
UINT64 gPresentedFrames = 0;   // 已完成 Present 的帧数

// 渲染线程函数
static DWORD WINAPI renderThreadFunc(LPVOID /*param*/) {
    // 主线程每帧都会阻塞等待本线程完成提交，因此本线程处于帧关键路径上。
    // 原为 THREAD_PRIORITY_LOWEST，会被 MC 的区块构建 worker 抢占，拉长主线程
    // 的等待时间；提升到 NORMAL 以减少每帧固定同步开销。工作内容仍是
    // Close + Execute + Present，不会与主线程长时间竞争 CPU。
    SetThreadPriority(GetCurrentThread(), THREAD_PRIORITY_NORMAL);
    // P33 诊断：记录渲染线程 OS 线程 id，便于与崩溃报告里的 tid 对照，
    // 判断异常发生在渲染线程还是主线程。
    dbgLogInfo("renderThread: started tid=%lu", (unsigned long)GetCurrentThreadId());

    while (true) {
        // 步骤 1：等待主线程请求开始新帧（500ms 超时 + 每轮检查 gRenderRunning 退出）
        for (;;) {
            if (!gRenderRunning) return 0;
            DWORD r = WaitForSingleObject(gEvtBeginFrame, 500);
            if (r == WAIT_OBJECT_0) break;
            if (r == WAIT_TIMEOUT && !gRenderRunning) return 0;
        }
        if (!gRenderRunning) return 0;
        if (!gAsyncRenderCtx) continue;

        CommandContext* ctx = gAsyncRenderCtx;
        std::string err;

        // P33 fix（帧序倒置修复）：命令录制发生在主线程调用 submit() **之前**，
        // 因此渲染线程绝不能再 Reset allocator / command list —— 那会把主线程刚录制
        // 的全部命令（render pass / clear / blit / draw）丢掉，back buffer 永远不被
        // 写入，Present 只能显示未初始化内容（窗口闪烁各种颜色的根因）。
        //
        // 现在本线程只负责：Close + ExecuteCommandLists + Present。
        // allocator 的 Reset 与列表 begin 由主线程在帧开始时调用 beginCommandList
        // 完成（内部按 fenceValue-2 等待 allocator 不再被 GPU 占用）。
        // P30/P45：以下握手日志处于**每帧关键路径**（主线程阻塞等待本线程），
        // 且发生在 SetEvent(RecordingReady) 之前——stderr/文件写会直接拉长主线程
        // 的等待时间。默认日志级别（WARN=1）下必须静默，故降为 DEBUG（级别 3）。
        dbgLogDebug("renderThread: wake ctx=%p listOpen=%d", (void*)ctx, ctx->listOpen);

        // 步骤 2/3：acquireSurface 与 GPU fence 等待均已移交主线程
        // （dx12AcquireSurface + beginCommandList），本线程不再触碰 allocator/list。

        // 步骤 5：通知主线程命令已可提交
        dbgLogDebug("renderThread: signaling recordingReady ctx=%p", (void*)ctx);
        SetEvent(gEvtRecordingReady);

        // 步骤 6：等待主线程完成命令录制（超时保护：5s 后放弃当前帧）
        dbgLogDebug("renderThread: waiting for gEvtCommandsReady ctx=%p", (void*)ctx);
        int commandsWaitLoops = 0;
        for (;;) {
            if (!gRenderRunning) { destroySurfaceNoWaitIdle(getActiveSurface()); return 0; }
            DWORD r = WaitForSingleObject(gEvtCommandsReady, 500);
            if (r == WAIT_OBJECT_0) { dbgLogDebug("renderThread: commandsReady ctx=%p", (void*)ctx); break; }
            if (r == WAIT_TIMEOUT && !gRenderRunning) { destroySurfaceNoWaitIdle(getActiveSurface()); return 0; }
            // P41：超时保护——5s 内未收到 CommandsReady，说明主线程卡死，放弃本帧
            if (++commandsWaitLoops >= 10) {
                dbgLog("renderThread: commandsReady timeout after %ds, aborting frame ctx=%p",
                    commandsWaitLoops * 500 / 1000, (void*)ctx);
                if (ctx->listOpen) {
                    // P44 fix：endCommandList 内部已统一递减 gOpenListCount，
                    // 此处不再重复递减。
                    endCommandList(ctx, err);
                }
                gAsyncRenderCtx = nullptr;
                SetEvent(gEvtSubmitDone);
                break;
            }
        }

        // 步骤 7：end + submit + present
        std::string submitErr;
        UINT64 value = submitCommandList(ctx, submitErr);
        if (value == 0) {
            dbgLog("renderThread: submitCommandList FAILED: %s", submitErr.c_str());
            // P41 fix：不清除 surface（submit 失败不代表 surface 无效）
            if (gAsyncRenderCtx == ctx) gAsyncRenderCtx = nullptr;
            SetEvent(gEvtSubmitDone);
            continue;
        }

        // 全局 queue fence（submitCommandList 已推进 gCtx.queueFenceValue）
        ctx->lastSubmitQueueFence = gCtx.queueFenceValue;
        // 本帧的主命令槽位；Java 下一帧可能很快开始改写 ctx->currentListSlot，
        // 之后读取本帧运动矢量/写 present fence 必须用这里捕获的值。
        const int submitSlot = (int)ctx->currentListSlot;

        // per-backbuffer fence
        Dx12Surface* s = getActiveSurface();
        // P33 fix：back buffer index 必须在 presentSurface 之前捕获——presentSurface
        // 结尾会把 currentImageIndex 重置为 -1（释放 backbuffer 所有权），之后再读
        // 就只能拿到 -1，导致 surfaceFences / surfacePresentFences 永远写不进去。
        const int bbIdx = (s && s->currentImageIndex >= 0) ? s->currentImageIndex : -1;
        if (s && bbIdx >= 0) {
            if (s->surfaceFences.size() < (size_t)kSurfaceBufferCount)
                s->surfaceFences.resize(kSurfaceBufferCount, 0);
            s->surfaceFences[(size_t)bbIdx] = gCtx.queueFenceValue;
        }

        DBG_LOG_DEBUG("renderThread: submit done v=%llu qf=%llu",
            (unsigned long long)value, (unsigned long long)gCtx.queueFenceValue);

        // P48（多帧飞行）：命令已入队（ExecuteCommandLists + Signal 完成）。
        // 主线程只需知道「命令已提交」即可继续录制下一帧，**不必**再等 Present
        // 返回——把 submitDone 提前到 present 之前置位，让主线程的下一帧录制与
        // 本帧 Present 重叠执行（Present 实测 0.13-1.7ms，原为主线程每帧死等）。
        // 正确性由两点保证：
        //  1) back buffer 的 acquire 已推迟到 blit 之前，且 acquireSurface 会等待
        //     上一帧 Present 完成（gPresentCv），不会两帧写同一 back buffer；
        //  2) beginCommandList 等待本帧的 per-list fence 完成，命令列表不会被
        //     主线程在 GPU 执行期间 Reset。
        // P33 fix：标记本帧 Present 由本线程完成，让 Java 侧 present() 跳过重复
        // Present（重复 Present 会让 swapchain 连续 flip 两次 → 窗口闪烁各种颜色）。
        gAsyncOwnsPresent = true;
        {
            std::lock_guard<std::mutex> lk(gPresentMtx);
            ++gSubmittedFrames;
        }
        SetEvent(gEvtSubmitDone);

        // ---- DLSS-G：依次 Present 生成帧 + 保留的真实帧 ----
        // 必须在自定义帧生成的捕获/绘制之前执行：DLSS-G 会自己完成 Present，
        // 此时 backbuffer 已交给 DXGI，不能再被自研插值路径读取或覆盖。
        std::vector<int> dlssPresented;
        bool dlssHandledPresent = false;
        if (s) {
            std::string dlssErr;
            if (ngxDlssPresentGeneratedFrames(s, ctx, dlssPresented, dlssErr)) {
                dlssHandledPresent = true;
            } else if (!dlssErr.empty()) {
                static std::string lastDlssPresentErr;
                if (dlssErr != lastDlssPresentErr) {
                    lastDlssPresentErr = dlssErr;
                    dbgLog("renderThread: DLSS-G present: %s", dlssErr.c_str());
                }
            }
        }

        // ---- 图形增强：帧生成（自研帧间线性插值，非 NVIDIA DLSS-G）----
        // 捕获必须在本帧 present **之前**：Present 之后 backbuffer 归 DXGI 所有，
        // 再 CopyResource 读取属于未定义行为。
        bool fgWillDraw = false;
        int fgFrames = 1;
        float fgWeight = 0.5f;
        NgxDlssFrameMotion fgMotion{};
        bool hasFgMotion = false;
        {
            int fgMode = 0;
            getFrameGenParams(fgMode, fgWeight, fgFrames);
            ++gFrameGen.realFrameCounter;
            if (fgMode == 1 && s && !dlssHandledPresent && !ngxDlssIsFgActive()
                && ngxDlssIsSoftwareFgActive()) {
                std::string fgErr;
                if (!fgEnsure(s, fgErr)) {
                    static bool fgLogged = false;
                    if (!fgLogged) { fgLogged = true; dbgLog("frameGen: ensure FAILED: %s", fgErr.c_str()); }
                } else {
                    bool canInterp = false;
                    if (fgCapture(s, canInterp, fgErr)) fgWillDraw = canInterp;
                    else {
                        static bool fgLoggedCap = false;
                        if (!fgLoggedCap) { fgLoggedCap = true; dbgLog("frameGen: capture FAILED: %s", fgErr.c_str()); }
                    }
                    // 运动矢量绑定必须在本帧 blit 时已经写入该主命令槽位；
                    // 槽位环 3 帧内不会被下一帧覆盖。
                    hasFgMotion = ngxDlssGetSoftwareFgMotion(submitSlot, fgMotion);
                }
            }
        }

        // ---- 图形增强：帧生成（先 present prev→cur 插值帧，最后 present 真实帧）----
        // 必须保持真实帧顺序与节奏：每张生成帧都插在上一真实帧与当前真实帧之间，
        // 因此先呈现生成帧，再把当前真实帧呈现为这一段帧序列的最后一帧（与 DLSS-G
        // 指南一致）。若先 present 真实帧再 present 旧区间插值帧，画面会来回跳变，
        // 看起来像闪屏/撕裂。
        // 本段必须在 ++gPresentedFrames 之前完成，避免主线程提前 acquire 同一 back buffer。
        std::vector<int> fgPresented;
        bool fgHandledPresent = false;
        if (fgWillDraw && !dlssHandledPresent) {
            Dx12Surface* fgSurface = getActiveSurface();
            const int count = std::max(1, std::min(5, fgFrames));
            bool anyPresented = false;
            bool genOk = true;
            beginFrameGenPacing(count + 1);
            // 多张生成帧始终在 prev -> cur 之间等间距相位，不受 strength 滑块
            // 中心偏移影响（100% 会把多帧挤到 t=1 造成重复/抖动）。
            (void)fgWeight;
            for (int i = 1; i <= count; ++i) {
                const float t = (float)i / (float)(count + 1);
                paceFrameGenPresent(i - 1);
                int fgIdx = -1;
                std::string fgErr;
                if (!fgDraw(fgSurface, t, hasFgMotion ? &fgMotion : nullptr,
                        submitSlot, fgIdx, fgErr)) {
                    static bool fgLoggedDraw = false;
                    if (!fgLoggedDraw) { fgLoggedDraw = true; dbgLog("frameGen: draw FAILED: %s", fgErr.c_str()); }
                    genOk = false;
                    break;
                }
                presentSurfaceInterpolated(fgSurface);
                if (fgIdx >= 0) fgPresented.push_back(fgIdx);
                anyPresented = true;
            }
            if (genOk) {
                // 真实帧已经由 fgCapture 保存在 hist[filledIndex]；这里以 weight=1
                // 精确复现当前真实帧，按正常 Present（遵循 vsync）呈现，不丢真实帧。
                paceFrameGenPresent(count);
                int realIdx = -1;
                std::string fgErr;
                if (fgDraw(fgSurface, 1.0f, nullptr, submitSlot, realIdx, fgErr)) {
                    presentSurface(fgSurface);
                    if (realIdx >= 0) fgPresented.push_back(realIdx);
                    fgHandledPresent = true;
                } else {
                    static bool fgLoggedReal = false;
                    if (!fgLoggedReal) { fgLoggedReal = true; dbgLog("frameGen: real draw FAILED: %s", fgErr.c_str()); }
                    fgHandledPresent = anyPresented;
                }
            } else {
                // 生成帧失败：若尚未呈现任何帧，当前 backbuffer 仍是真实帧，回退普通 Present。
                fgHandledPresent = anyPresented;
            }
        }

        // present（presentSurface 返回 void）
        // DLSS-G / 自建帧生成已接管 Present 时跳过普通 present。
        dbgLogDebug("renderThread: about to presentSurface qf=%llu bbIdx=%d dlss=%d fg=%d",
            (unsigned long long)gCtx.queueFenceValue, bbIdx,
            (int)dlssHandledPresent, (int)fgHandledPresent);
        if (!dlssHandledPresent && !fgHandledPresent) {
            presentSurface(getActiveSurface());
        }

        // P48：Present 完成，放行主线程的 back buffer acquire。
        {
            std::lock_guard<std::mutex> lk(gPresentMtx);
            ++gPresentedFrames;
        }
        gPresentCv.notify_all();

        // P33 fix：signal per-surface present fence，确保 Display Controller 完成
        // flip 后再销毁 surface。deviceWaitIdle 仅等命令队列，不等待 display controller。
        // DLSS-G 一次 Present 多张 backbuffer：全部完成后 signal 一个 fence，
        // 并把它写到每一个实际使用过的 backbuffer 下标上。
        if (!dlssPresented.empty()) {
            UINT64 pv = signalQueueFence();
            if (s) {
                if (s->surfacePresentFences.size() < (size_t)kSurfaceBufferCount)
                    s->surfacePresentFences.resize(kSurfaceBufferCount, 0);
                for (int idx : dlssPresented) {
                    if (idx >= 0 && idx < (int)kSurfaceBufferCount) {
                        s->surfacePresentFences[(size_t)idx] = pv;
                    }
                }
            }
        } else if (s && (bbIdx >= 0 || !fgPresented.empty())) {
            UINT64 pv = signalQueueFence();
            if (s->surfacePresentFences.size() < (size_t)kSurfaceBufferCount)
                s->surfacePresentFences.resize(kSurfaceBufferCount, 0);
            if (bbIdx >= 0) s->surfacePresentFences[(size_t)bbIdx] = pv;
            for (int idx : fgPresented) {
                if (idx >= 0 && idx < (int)kSurfaceBufferCount) {
                    s->surfacePresentFences[(size_t)idx] = pv;
                }
            }
        }

        // P33 fix：在 present fence signal 之后才 flush 延迟删除对象，确保所有
        // GPU 工作（含 display controller flip）完成后才释放资源，避免 CORRUPTION。
        dbgLogDebug("renderThread: post-present qf=%llu openList=%d",
            (unsigned long long)gCtx.queueFenceValue, gOpenListCount.load());
        if (gOpenListCount == 0) flushPendingDeletes();

        // 步骤 8：本帧结束。submitDone 已在本帧 present **之前**置位（P48 多帧飞行），
        // 以便主线程的下一帧录制与本帧 Present 重叠，这里不再重复置位。
        dbgLogDebug("renderThread: frame done, looping back");
    }

    return 0;
}

}  // namespace

// P33 async renderer thread（外部可访问，供 destroySurface 调用）
std::thread gRenderThread;
// P33：渲染线程运行标志（外部可访问）
bool gRenderRunning = false;
// P33：当前正在处理的 ctx（外部可访问，供诊断读回检测 ASYNC 管道活跃）
CommandContext* gAsyncRenderCtx = nullptr;
// P33：本帧 Present 已由渲染线程完成（Java 侧 present() 需跳过，避免重复 Present）
bool gAsyncOwnsPresent = false;

// P48（多帧飞行）：等待所有已提交帧完成 Present。
// 主线程的 back buffer acquire 已推迟到 blit 之前（见 Dx12GpuSurface），
// 此时上一帧 Present 通常早已完成（渲染线程耗时 ≪ 主线程录制耗时）→ 通常 0ms。
// 若渲染线程落后则在此短暂阻塞——这是必要的正确性保证：GetCurrentBackBufferIndex
// 只在 Present 之后轮转，提前 acquire 会拿到同一个 back buffer（两帧写同一处
// → 闪帧/撕裂）。超时（100ms）后放行并告警，避免渲染线程异常时主线程永久挂起。
void waitForPendingPresents() {
    if (!gRenderRunning) return;
    std::unique_lock<std::mutex> lk(gPresentMtx);
    if (gPresentedFrames >= gSubmittedFrames) return;
    if (!gPresentCv.wait_for(lk, std::chrono::milliseconds(100),
            [] { return gPresentedFrames >= gSubmittedFrames || !gRenderRunning; })) {
        dbgLog("waitForPendingPresents: TIMEOUT submitted=%llu presented=%llu (render thread stalled)",
            (unsigned long long)gSubmittedFrames, (unsigned long long)gPresentedFrames);
    }
}

// 在队列上信号一个新的全局 fence 并返回其值。
// DLSS-G 一次提交后要连续 Present 多张生成帧 + 真实帧；全部 Present 完成后
// 用同一个 fence 标记所有使用过的 back buffer，destroySurface 等待该值即可
// 确保 display controller 不再持有任何一张。
UINT64 signalQueueFence() {
    if (!gCtx.queue || !gCtx.queueFence) return gCtx.queueFenceValue;
    UINT64 value = ++gCtx.queueFenceValue;
    if (FAILED(gCtx.queue->Signal(gCtx.queueFence.Get(), value))) {
        dbgLog("signalQueueFence: Signal failed value=%llu",
            (unsigned long long)value);
    }
    return value;
}

// 等待渲染线程完成当前帧：信号 beginFrame + 等 submitDone，不销毁线程本身。
// 用于 destroySurface 场景：确保渲染线程不再并发操作 swapchain 后再调用 deviceWaitIdle。
void waitForRenderThreadSubmit() {
    if (!gRenderRunning || !gRenderThread.joinable()) return;
    // 若渲染线程正在 WaitForSingleObject(gEvtBeginFrame)，SetEvent 会唤醒它；
    // 若渲染线程已完成帧循环等待 gEvtSubmitDone，SetEvent 无效（不影响）。
    SetEvent(gEvtBeginFrame);
    // 等待本帧提交完成（10s 超时，避免永久阻塞）。
    DWORD r = WaitForSingleObject(gEvtSubmitDone, 10000);
    if (r != WAIT_OBJECT_0) {
        dbgLog("waitForRenderThreadSubmit: timeout (render thread may be stuck)");
    }
    // P48：submitDone 现在在 Present **之前**置位，这里再等 Present 真正完成，
    // 保证后续 destroySurface 的 swapchain 操作（ResizeBuffers/Release）不与
    // 并发的 Present 竞争。
    waitForPendingPresents();
}

bool initAsyncRenderer(UINT workerCount) {
    std::string initErr;
    if (!ensureDevice(initErr)) return false;
    if (gRenderRunning) return true;

    // P33 fix：gEvtBeginFrame 必须是 **auto-reset**（每帧一次的触发信号）。
    // 若用 manual-reset 且无人 Reset，渲染线程完成一帧后回到等待点会立刻再次通过
    // （信号仍有效），在主线程尚未 asyncRenderBeginFrame 的情况下自旋进入下一帧；
    // 此时 gAsyncRenderCtx 可能已被 asyncRenderWaitComplete 置空、或 ctx 已被
    // destroyCommandEncoder 释放，渲染线程随即在 waitForFenceValue 里解引用悬垂
    // 指针 → 0xC0000005（ACCESS_VIOLATION）。
    // 其余三个事件保持 manual-reset（广播语义：多个等待者需同时被唤醒）。
    gEvtBeginFrame     = CreateEventW(nullptr, FALSE, FALSE, nullptr);
    gEvtRecordingReady = CreateEventW(nullptr, TRUE,  FALSE, nullptr);
    gEvtCommandsReady  = CreateEventW(nullptr, TRUE,  FALSE, nullptr);
    gEvtSubmitDone     = CreateEventW(nullptr, TRUE,  FALSE, nullptr);
    if (!gEvtBeginFrame || !gEvtRecordingReady || !gEvtCommandsReady || !gEvtSubmitDone) {
        dbgLog("initAsyncRenderer: CreateEvent failed");
        if (gEvtBeginFrame)     CloseHandle(gEvtBeginFrame);
        if (gEvtRecordingReady) CloseHandle(gEvtRecordingReady);
        if (gEvtCommandsReady)  CloseHandle(gEvtCommandsReady);
        if (gEvtSubmitDone)     CloseHandle(gEvtSubmitDone);
        return false;
    }

    gAsyncRenderCtx = nullptr;
    // P48：重置 Present 护栏计数（submit / present 各一，保持平衡）。
    {
        std::lock_guard<std::mutex> lk(gPresentMtx);
        gSubmittedFrames = 0;
        gPresentedFrames = 0;
    }
    gRenderRunning = true;
    gRenderThread = std::thread([]() {
        DWORD ret = renderThreadFunc(nullptr);
        (void)ret;
    });

    dbgLogInfo("initAsyncRenderer: started render thread");
    return true;
}

void destroyAsyncRenderer() {
    if (!gRenderRunning) return;

    if (gRenderThread.joinable()) {
        // 先发信号让渲染线程从任何等待点苏醒（manual-reset events 持久有效）
        SetEvent(gEvtBeginFrame);
        SetEvent(gEvtRecordingReady);
        SetEvent(gEvtCommandsReady);
        SetEvent(gEvtSubmitDone);
        // 再设标志，线程在下一次循环检查时看到 false 并退出
        gRenderRunning = false;
        gRenderThread.join();
    } else {
        gRenderRunning = false;
    }

    if (gEvtBeginFrame)     { CloseHandle(gEvtBeginFrame);     gEvtBeginFrame = nullptr; }
    if (gEvtRecordingReady) { CloseHandle(gEvtRecordingReady); gEvtRecordingReady = nullptr; }
    if (gEvtCommandsReady)  { CloseHandle(gEvtCommandsReady);  gEvtCommandsReady  = nullptr; }
    if (gEvtSubmitDone)     { CloseHandle(gEvtSubmitDone);     gEvtSubmitDone     = nullptr; }
    gAsyncRenderCtx = nullptr;
    dbgLogInfo("destroyAsyncRenderer: done");
}

bool asyncRenderBeginFrame(CommandContext* ctx, std::string& err) {
    if (!gRenderRunning) {
        // 渲染线程未运行 → 本帧必然走 SYNC 路径，Java 侧 present() 必须真正
        // 执行 Present，因此清除上一帧遗留的所有权标记。
        gAsyncOwnsPresent = false;
        err = "asyncRenderBeginFrame: renderer not running";
        return false;
    }
    if (getActiveSurface() == nullptr) {
        // 初始化阶段无 surface（窗口未创建），回退到同步路径
        dbgLogInfo("asyncRenderBeginFrame: no active surface, fallback sync");
        gAsyncOwnsPresent = false;
        return false;
    }
    if (gAsyncRenderCtx != nullptr) { err = "asyncRenderBeginFrame: previous frame not complete"; return false; }
    gAsyncRenderCtx = ctx;
    // P33 fix：新一帧开始，撤销上一帧的 Present 所有权标记。本帧稍后由渲染线程
    // present 后重新置 true；若本帧走 SYNC fallback（不经过本函数），标记保持
    // false，Java 侧 present() 会正常执行真正的 Present。
    gAsyncOwnsPresent = false;
    // Reset events for this frame
    ResetEvent(gEvtRecordingReady);
    ResetEvent(gEvtCommandsReady);
    ResetEvent(gEvtSubmitDone);
    // Signal start
    SetEvent(gEvtBeginFrame);
    dbgLogDebug("asyncRenderBeginFrame: signaled beginFrame ctx=%p prevFence=%llu",
        (void*)ctx, (unsigned long long)ctx->prevFenceValue);
    return true;
}

bool asyncRenderWaitComplete(CommandContext* ctx, UINT64 timeoutMs, std::string& err) {
    (void)ctx;
    if (!gRenderRunning) return false;
    // 等待 SUBMIT_DONE
    DWORD r = WaitForSingleObject(gEvtSubmitDone, (DWORD)timeoutMs);
    if (r == WAIT_OBJECT_0) {
        gAsyncRenderCtx = nullptr;
        dbgLogInfo("asyncRenderWaitComplete: OK timeout=%llu", (unsigned long long)timeoutMs);
        return true;
    }
    err = "asyncRenderWaitComplete: timeout";
    dbgLogInfo("asyncRenderWaitComplete: TIMEOUT timeout=%llu", (unsigned long long)timeoutMs);
    return false;
}

bool asyncRenderIsRecordingReady(CommandContext* ctx) {
    (void)ctx;
    if (!gRenderRunning) return false;
    // 检查 RECORDING_READY 是否已设置
    // 用 0 timeout 查询（非阻塞）
    DWORD r = WaitForSingleObject(gEvtRecordingReady, 0);
    return r == WAIT_OBJECT_0;
}

bool asyncRenderWaitRecordingReady(CommandContext* ctx, UINT64 timeoutMs) {
    (void)ctx;
    if (!gRenderRunning) return false;
    // 阻塞等待渲染线程发出 RECORDING_READY（每帧一开始就置位，正常为微秒级）。
    // 直接用 WaitForSingleObject 取代 Java 的 sleep(1) 轮询：休眠 1ms 会带来
    // 调度器/timer 粒度级别的固定开销，而本等待在主线程的帧关键路径上。
    DWORD r = WaitForSingleObject(gEvtRecordingReady, (DWORD)timeoutMs);
    return r == WAIT_OBJECT_0;
}

bool isListOpen(CommandContext* ctx) {
    return ctx && ctx->listOpen;
}

UINT currentDrawFrameSlot(CommandContext* ctx) {
    if (!ctx) return 0;
    return (UINT)(ctx->fenceValue % kDrawHeapSections);
}

void asyncSendCommandsReady(CommandContext* ctx) {
    (void)ctx;
    if (!gRenderRunning) return;
    SetEvent(gEvtCommandsReady);
}

void clearAsyncRenderCtx() {
    gAsyncRenderCtx = nullptr;
}

// ---------------------------------------------------------------------------
// Iris/DX12 backend extensions
// ---------------------------------------------------------------------------
namespace {

bool bindDescriptorsEx(CommandContext* ctx, const std::vector<DrawBinding>& bindings,
    bool compute, std::string& err) {
    if (!ctx || !ctx->listOpen) {
        err = compute ? "irisComputeDispatch: no open command list"
                      : "pushDescriptorsEx: no open command list";
        return false;
    }
    const UINT count = (UINT)bindings.size();
    if (count == 0) return true;

    UINT cbvCount = 0, srvCount = 0, uavCount = 0, samplerCount = 0;
    for (const DrawBinding& b : bindings) {
        if (b.type == 0) ++cbvCount;
        else if (b.type == 5 || b.type == 9 || b.type == 11) ++uavCount;
        else {
            ++srvCount;
            if (b.type == 8) ++samplerCount;
        }
    }
    if (ctx->nextDrawSlot + srvCount + uavCount > syncRingCapacity()) {
        err = "bindDescriptorsEx: draw descriptor heap exhausted (next="
            + std::to_string((long long)ctx->nextDrawSlot)
            + " need=" + std::to_string((long long)(srvCount + uavCount))
            + " cap=" + std::to_string((long long)syncRingCapacity()) + ")";
        return false;
    }

    // 按 pipeline（PSO）隔离的每帧 sampler 段：
    UINT allocSamplerOffset = ctx->nextSamplerSlot;
    bool samplerNeedsWrite = false;
    std::vector<Dx12Object*> curSamplers;
    curSamplers.reserve(samplerCount);
    for (const DrawBinding& b : bindings) {
        if (b.type == 8) {
            curSamplers.push_back(b.sampler);
        }
    }
    const void* pipelineKey = ctx->cachedPso
        ? (const void*)ctx->cachedPso
        : (const void*)ctx->currentPipeline;
    if (samplerCount > 0) {
        auto it = ctx->pipelineSamplerState.find(pipelineKey);
        if (it == ctx->pipelineSamplerState.end()) {
            if (ctx->nextSamplerSlot + samplerCount > kDrawSamplerPerFrame) {
                err = "bindDescriptorsEx: sampler descriptor ring exhausted";
                return false;
            }
            CommandContext::PipelineSamplerState state;
            state.offset = ctx->nextSamplerSlot;
            state.samplers = curSamplers;
            allocSamplerOffset = state.offset;
            ctx->nextSamplerSlot += samplerCount;
            ctx->pipelineSamplerState.emplace(pipelineKey, std::move(state));
            samplerNeedsWrite = true;
            ++ctx->samplerCacheMisses;
        } else {
            allocSamplerOffset = it->second.offset;
            if (it->second.samplers != curSamplers) {
                it->second.samplers = curSamplers;
                samplerNeedsWrite = true;
                ++ctx->samplerCacheMisses;
            } else {
                ++ctx->samplerCacheHits;
            }
        }
    }

    ID3D12DescriptorHeap* heaps[] = { gCtx.drawHeap.Get(), gCtx.drawSamplerHeap.Get() };
    ctx->commandList->SetDescriptorHeaps(2, heaps);

    const SIZE_T drawBase = (SIZE_T)(ctx->drawHeapSlotBase + ctx->nextDrawSlot) * gCtx.drawInc;
    D3D12_CPU_DESCRIPTOR_HANDLE drawCpu = gCtx.drawHeap->GetCPUDescriptorHandleForHeapStart();
    drawCpu.ptr += drawBase;
    const SIZE_T samplerBase = (SIZE_T)(ctx->drawSamplerSlotBase + allocSamplerOffset) * gCtx.samplerInc;
    D3D12_CPU_DESCRIPTOR_HANDLE samplerCpu = gCtx.drawSamplerHeap->GetCPUDescriptorHandleForHeapStart();
    samplerCpu.ptr += samplerBase;

    UINT cbvIdx = 0, srvIdx = 0, uavIdx = 0, samplerIdx = 0;
    for (const DrawBinding& b : bindings) {
        switch (b.type) {
            case 0: {
                if (!b.buffer || b.buffer->kind != Dx12Object::Kind::Buffer || !b.buffer->resource) {
                    err = "bindDescriptorsEx: invalid CBV buffer";
                    return false;
                }
                transitionBufferTo(ctx, b.buffer, D3D12_RESOURCE_STATE_VERTEX_AND_CONSTANT_BUFFER);
                D3D12_GPU_VIRTUAL_ADDRESS va =
                    b.buffer->resource->GetGPUVirtualAddress() + (UINT64)b.offset;
                if (compute) {
                    ctx->commandList->SetComputeRootConstantBufferView(cbvIdx, va);
                } else {
                    ctx->commandList->SetGraphicsRootConstantBufferView(cbvIdx, va);
                }
                ++cbvIdx;
                break;
            }
            case 8: {
                // SRV texture + dynamic sampler descriptor
                D3D12_CPU_DESCRIPTOR_HANDLE dst{ drawCpu.ptr + (SIZE_T)srvIdx * gCtx.drawInc };
                if (!b.view || b.view->cpuHandle.ptr == 0) {
                    err = "bindDescriptorsEx: missing texture view for dynamic sampler binding";
                    return false;
                }
                if (b.view->sourceTexture) {
                    transitionTextureTo(ctx, b.view->sourceTexture,
                        D3D12_RESOURCE_STATE_NON_PIXEL_SHADER_RESOURCE
                            | D3D12_RESOURCE_STATE_PIXEL_SHADER_RESOURCE);
                }
                gCtx.device->CopyDescriptorsSimple(1, dst, b.view->cpuHandle,
                    D3D12_DESCRIPTOR_HEAP_TYPE_CBV_SRV_UAV);
                ++srvIdx;
                if (samplerNeedsWrite) {
                    D3D12_CPU_DESCRIPTOR_HANDLE sdst{
                        samplerCpu.ptr + (SIZE_T)samplerIdx * gCtx.samplerInc };
                    if (!b.sampler || b.sampler->kind != Dx12Object::Kind::Sampler ||
                        b.sampler->cpuHandle.ptr == 0) {
                        err = "bindDescriptorsEx: missing sampler for dynamic sampler binding";
                        return false;
                    }
                    gCtx.device->CopyDescriptorsSimple(1, sdst, b.sampler->cpuHandle,
                        D3D12_DESCRIPTOR_HEAP_TYPE_SAMPLER);
                }
                ++samplerIdx;
                break;
            }
            case 1: case 3: case 4: case 7: {
                // SRV texture (static sampler in root signature)
                D3D12_CPU_DESCRIPTOR_HANDLE dst{ drawCpu.ptr + (SIZE_T)srvIdx * gCtx.drawInc };
                if (!b.view || b.view->cpuHandle.ptr == 0) {
                    err = "bindDescriptorsEx: missing view for SRV entry";
                    return false;
                }
                if (b.view->sourceTexture) {
                    transitionTextureTo(ctx, b.view->sourceTexture,
                        D3D12_RESOURCE_STATE_NON_PIXEL_SHADER_RESOURCE
                            | D3D12_RESOURCE_STATE_PIXEL_SHADER_RESOURCE);
                }
                gCtx.device->CopyDescriptorsSimple(1, dst, b.view->cpuHandle,
                    D3D12_DESCRIPTOR_HEAP_TYPE_CBV_SRV_UAV);
                ++srvIdx;
                break;
            }
            case 2: {
                D3D12_CPU_DESCRIPTOR_HANDLE dst{ drawCpu.ptr + (SIZE_T)srvIdx * gCtx.drawInc };
                if (!b.buffer || b.buffer->kind != Dx12Object::Kind::Buffer || !b.buffer->resource) {
                    err = "bindDescriptorsEx: invalid texel buffer";
                    return false;
                }
                transitionBufferTo(ctx, b.buffer,
                    D3D12_RESOURCE_STATE_NON_PIXEL_SHADER_RESOURCE
                        | D3D12_RESOURCE_STATE_PIXEL_SHADER_RESOURCE);
                D3D12_SHADER_RESOURCE_VIEW_DESC srv{};
                srv.Format = toDxgiFormat(b.texelFormat);
                if (srv.Format == DXGI_FORMAT_UNKNOWN) {
                    err = "bindDescriptorsEx: unsupported texel buffer format";
                    return false;
                }
                srv.ViewDimension = D3D12_SRV_DIMENSION_BUFFER;
                srv.Shader4ComponentMapping = D3D12_DEFAULT_SHADER_4_COMPONENT_MAPPING;
                UINT elementBytes = std::max<UINT>(1u, blockSizeFor(srv.Format));
                srv.Buffer.FirstElement = (UINT)((UINT64)b.offset / elementBytes);
                srv.Buffer.NumElements = (UINT)((UINT64)b.length / elementBytes);
                gCtx.device->CreateShaderResourceView(b.buffer->resource.Get(), &srv, dst);
                ++srvIdx;
                break;
            }
            case 6: {
                // structured buffer SRV (kept for compatibility)
                D3D12_CPU_DESCRIPTOR_HANDLE dst{ drawCpu.ptr + (SIZE_T)srvIdx * gCtx.drawInc };
                if (!b.buffer || b.buffer->kind != Dx12Object::Kind::Buffer || !b.buffer->resource) {
                    err = "bindDescriptorsEx: invalid structured SRV buffer";
                    return false;
                }
                transitionBufferTo(ctx, b.buffer,
                    D3D12_RESOURCE_STATE_NON_PIXEL_SHADER_RESOURCE
                        | D3D12_RESOURCE_STATE_PIXEL_SHADER_RESOURCE);
                const UINT stride = (UINT)std::max(1, b.texelFormat);
                D3D12_SHADER_RESOURCE_VIEW_DESC srv{};
                srv.Format = DXGI_FORMAT_UNKNOWN;
                srv.ViewDimension = D3D12_SRV_DIMENSION_BUFFER;
                srv.Shader4ComponentMapping = D3D12_DEFAULT_SHADER_4_COMPONENT_MAPPING;
                srv.Buffer.FirstElement = (UINT)(b.offset / stride);
                srv.Buffer.NumElements = (UINT)(b.length / stride);
                srv.Buffer.StructureByteStride = stride;
                srv.Buffer.Flags = D3D12_BUFFER_SRV_FLAG_NONE;
                gCtx.device->CreateShaderResourceView(b.buffer->resource.Get(), &srv, dst);
                ++srvIdx;
                break;
            }
            case 10: {
                // raw SSBO SRV (ByteAddressBuffer)
                D3D12_CPU_DESCRIPTOR_HANDLE dst{ drawCpu.ptr + (SIZE_T)srvIdx * gCtx.drawInc };
                if (!b.buffer || b.buffer->kind != Dx12Object::Kind::Buffer || !b.buffer->resource) {
                    err = "bindDescriptorsEx: invalid raw SRV buffer";
                    return false;
                }
                transitionBufferTo(ctx, b.buffer,
                    D3D12_RESOURCE_STATE_NON_PIXEL_SHADER_RESOURCE
                        | D3D12_RESOURCE_STATE_PIXEL_SHADER_RESOURCE);
                D3D12_SHADER_RESOURCE_VIEW_DESC srv{};
                srv.Format = DXGI_FORMAT_R32_TYPELESS;
                srv.ViewDimension = D3D12_SRV_DIMENSION_BUFFER;
                srv.Shader4ComponentMapping = D3D12_DEFAULT_SHADER_4_COMPONENT_MAPPING;
                srv.Buffer.FirstElement = (UINT)(b.offset / 4);
                srv.Buffer.NumElements = (UINT)(b.length / 4);
                srv.Buffer.StructureByteStride = 0;
                srv.Buffer.Flags = D3D12_BUFFER_SRV_FLAG_RAW;
                gCtx.device->CreateShaderResourceView(b.buffer->resource.Get(), &srv, dst);
                ++srvIdx;
                break;
            }
            case 5: {
                // structured buffer UAV
                D3D12_CPU_DESCRIPTOR_HANDLE dst{ drawCpu.ptr + (SIZE_T)(srvCount + uavIdx) * gCtx.drawInc };
                if (!b.buffer || b.buffer->kind != Dx12Object::Kind::Buffer || !b.buffer->resource) {
                    err = "bindDescriptorsEx: invalid structured UAV buffer";
                    return false;
                }
                if (!(b.buffer->usage & kBufferUsageUav)) {
                    err = "bindDescriptorsEx: UAV buffer missing kBufferUsageUav";
                    return false;
                }
                transitionBufferTo(ctx, b.buffer, D3D12_RESOURCE_STATE_UNORDERED_ACCESS);
                const UINT stride = (UINT)std::max(1, b.texelFormat);
                D3D12_UNORDERED_ACCESS_VIEW_DESC uav{};
                uav.Format = DXGI_FORMAT_UNKNOWN;
                uav.ViewDimension = D3D12_UAV_DIMENSION_BUFFER;
                uav.Buffer.FirstElement = (UINT)(b.offset / stride);
                uav.Buffer.NumElements = (UINT)(b.length / stride);
                uav.Buffer.StructureByteStride = stride;
                uav.Buffer.CounterOffsetInBytes = 0;
                uav.Buffer.Flags = D3D12_BUFFER_UAV_FLAG_NONE;
                gCtx.device->CreateUnorderedAccessView(b.buffer->resource.Get(), nullptr, &uav, dst);
                ++uavIdx;
                break;
            }
            case 9: {
                // raw SSBO UAV (RWByteAddressBuffer)
                D3D12_CPU_DESCRIPTOR_HANDLE dst{ drawCpu.ptr + (SIZE_T)(srvCount + uavIdx) * gCtx.drawInc };
                if (!b.buffer || b.buffer->kind != Dx12Object::Kind::Buffer || !b.buffer->resource) {
                    err = "bindDescriptorsEx: invalid raw UAV buffer";
                    return false;
                }
                if (!(b.buffer->usage & kBufferUsageUav)) {
                    err = "bindDescriptorsEx: raw UAV buffer missing kBufferUsageUav";
                    return false;
                }
                transitionBufferTo(ctx, b.buffer, D3D12_RESOURCE_STATE_UNORDERED_ACCESS);
                D3D12_UNORDERED_ACCESS_VIEW_DESC uav{};
                uav.Format = DXGI_FORMAT_R32_TYPELESS;
                uav.ViewDimension = D3D12_UAV_DIMENSION_BUFFER;
                uav.Buffer.FirstElement = (UINT)(b.offset / 4);
                uav.Buffer.NumElements = (UINT)(b.length / 4);
                uav.Buffer.StructureByteStride = 0;
                uav.Buffer.CounterOffsetInBytes = 0;
                uav.Buffer.Flags = D3D12_BUFFER_UAV_FLAG_RAW;
                gCtx.device->CreateUnorderedAccessView(b.buffer->resource.Get(), nullptr, &uav, dst);
                ++uavIdx;
                break;
            }
            case 11: {
                // storage image UAV (RWTexture2D / RWTexture3D)
                D3D12_CPU_DESCRIPTOR_HANDLE dst{ drawCpu.ptr + (SIZE_T)(srvCount + uavIdx) * gCtx.drawInc };
                if (!b.view || b.view->kind != Dx12Object::Kind::TextureView ||
                    !b.view->sourceTexture || !b.view->sourceTexture->resource) {
                    err = "bindDescriptorsEx: invalid storage image view";
                    return false;
                }
                Dx12Object* tex = b.view->sourceTexture;
                transitionTextureTo(ctx, tex, D3D12_RESOURCE_STATE_UNORDERED_ACCESS);
                D3D12_UNORDERED_ACCESS_VIEW_DESC uav{};
                DXGI_FORMAT fmt = tex->dxgiFormat;
                if (fmt == DXGI_FORMAT_UNKNOWN) {
                    err = "bindDescriptorsEx: storage image has unknown format";
                    return false;
                }
                uav.Format = fmt;
                auto rd = tex->resource->GetDesc();
                if (rd.Dimension == D3D12_RESOURCE_DIMENSION_TEXTURE3D) {
                    uav.ViewDimension = D3D12_UAV_DIMENSION_TEXTURE3D;
                    uav.Texture3D.MipSlice = 0;
                    uav.Texture3D.FirstWSlice = 0;
                    uav.Texture3D.WSize = (UINT)-1;
                } else if (rd.DepthOrArraySize > 1) {
                    uav.ViewDimension = D3D12_UAV_DIMENSION_TEXTURE2DARRAY;
                    uav.Texture2DArray.MipSlice = 0;
                    uav.Texture2DArray.FirstArraySlice = 0;
                    uav.Texture2DArray.ArraySize = rd.DepthOrArraySize;
                    uav.Texture2DArray.PlaneSlice = 0;
                } else {
                    uav.ViewDimension = D3D12_UAV_DIMENSION_TEXTURE2D;
                    uav.Texture2D.MipSlice = 0;
                    uav.Texture2D.PlaneSlice = 0;
                }
                gCtx.device->CreateUnorderedAccessView(tex->resource.Get(), nullptr, &uav, dst);
                ++uavIdx;
                break;
            }
            default:
                err = "bindDescriptorsEx: unknown binding type " + std::to_string(b.type);
                return false;
        }
    }
    ctx->nextDrawSlot += srvCount + uavCount;

    auto setTable = [&](UINT rootIndex, D3D12_GPU_DESCRIPTOR_HANDLE handle) {
        if (compute) ctx->commandList->SetComputeRootDescriptorTable(rootIndex, handle);
        else ctx->commandList->SetGraphicsRootDescriptorTable(rootIndex, handle);
    };
    const UINT srvRoot = cbvCount;
    const UINT uavRoot = cbvCount + (srvCount > 0 ? 1u : 0u);
    const UINT samplerRoot = uavRoot + (uavCount > 0 ? 1u : 0u);
    if (srvCount > 0) {
        D3D12_GPU_DESCRIPTOR_HANDLE gpu = gCtx.drawHeap->GetGPUDescriptorHandleForHeapStart();
        gpu.ptr += (UINT64)drawBase;
        setTable(srvRoot, gpu);
    }
    if (uavCount > 0) {
        D3D12_GPU_DESCRIPTOR_HANDLE gpu = gCtx.drawHeap->GetGPUDescriptorHandleForHeapStart();
        gpu.ptr += (UINT64)drawBase + (UINT64)srvCount * gCtx.drawInc;
        setTable(uavRoot, gpu);
    }
    if (samplerCount > 0) {
        D3D12_GPU_DESCRIPTOR_HANDLE gpu = gCtx.drawSamplerHeap->GetGPUDescriptorHandleForHeapStart();
        gpu.ptr += (UINT64)samplerBase;
        setTable(samplerRoot, gpu);
    }
    // UAV barriers for all writable resources used by this draw/dispatch.
    if (uavCount > 0) {
        for (const DrawBinding& b : bindings) {
            ID3D12Resource* res = nullptr;
            if ((b.type == 5 || b.type == 9) && b.buffer && b.buffer->resource) {
                res = b.buffer->resource.Get();
            } else if (b.type == 11 && b.view && b.view->sourceTexture &&
                       b.view->sourceTexture->resource) {
                res = b.view->sourceTexture->resource.Get();
            }
            if (!res) continue;
            D3D12_RESOURCE_BARRIER barrier{};
            barrier.Type = D3D12_RESOURCE_BARRIER_TYPE_UAV;
            barrier.Flags = D3D12_RESOURCE_BARRIER_FLAG_NONE;
            barrier.UAV.pResource = res;
            ctx->commandList->ResourceBarrier(1, &barrier);
        }
    }
    return true;
}

}  // namespace

bool pushDescriptorsEx(CommandContext* ctx, const std::vector<DrawBinding>& bindings,
    std::string& err) {
    return bindDescriptorsEx(ctx, bindings, false, err);
}

bool setViewport(CommandContext* ctx, int x, int y, int w, int h, std::string& err) {
    if (!ctx || !ctx->listOpen) { err = "setViewport: no open command list"; return false; }
    D3D12_VIEWPORT vp{ (FLOAT)x, (FLOAT)y, (FLOAT)std::max(1, w), (FLOAT)std::max(1, h), 0.0f, 1.0f };
    ctx->commandList->RSSetViewports(1, &vp);
    return true;
}

namespace {

constexpr UINT kMipGenSrvSections = 4;
constexpr UINT kMipGenSrvPerFrame = 1024;

const char kMipGenVS[] =
    "struct VS_OUT { float4 pos : SV_Position; float2 uv : TEXCOORD0; };\n"
    "VS_OUT main(uint id : SV_VertexID) {\n"
    "    float2 p = float2((id << 1) & 2, id & 2);\n"
    "    VS_OUT o;\n"
    "    o.pos = float4(p * 2.0f - 1.0f, 0.0f, 1.0f);\n"
    "    o.uv = float2(p.x, 1.0f - p.y);\n"
    "    return o;\n"
    "}\n";

const char kMipGenColorPS[] =
    "struct VS_OUT { float4 pos : SV_Position; float2 uv : TEXCOORD0; };\n"
    "Texture2D<float4> srcTex : register(t0);\n"
    "SamplerState mipSampler : register(%s);\n"
    "float4 main(VS_OUT IN) : SV_Target {\n"
    "    return srcTex.SampleLevel(mipSampler, IN.uv, 0.0f);\n"
    "}\n";

const char kMipGenDepthPS[] =
    "struct VS_OUT { float4 pos : SV_Position; float2 uv : TEXCOORD0; };\n"
    "Texture2D<float4> srcDepth : register(t0);\n"
    "SamplerState mipSampler : register(s0);\n"
    "struct PS_OUT { float depth : SV_Depth; };\n"
    "PS_OUT main(VS_OUT IN) {\n"
    "    PS_OUT o;\n"
    "    o.depth = srcDepth.SampleLevel(mipSampler, IN.uv, 0.0f).x;\n"
    "    return o;\n"
    "}\n";

struct MipGenState {
    ComPtr<ID3D12RootSignature> rootSig;
    ComPtr<ID3D12DescriptorHeap> srvHeap;
    ComPtr<ID3DBlob> vsBlob;
    ComPtr<ID3DBlob> psColorLinear;
    ComPtr<ID3DBlob> psColorPoint;
    ComPtr<ID3DBlob> psDepth;
    std::unordered_map<int, ComPtr<ID3D12PipelineState>> colorLinear;
    std::unordered_map<int, ComPtr<ID3D12PipelineState>> colorPoint;
    std::unordered_map<int, ComPtr<ID3D12PipelineState>> depth;
    UINT srvInc = 0;
    UINT srvCount = 0;
};

MipGenState gMipGen;

bool isDepthDxgi(DXGI_FORMAT f) {
    return f == DXGI_FORMAT_D32_FLOAT || f == DXGI_FORMAT_D16_UNORM ||
           f == DXGI_FORMAT_D32_FLOAT_S8X24_UINT || f == DXGI_FORMAT_D24_UNORM_S8_UINT;
}

bool isIntegerDxgi(DXGI_FORMAT f) {
    switch (f) {
        case DXGI_FORMAT_R8_UINT: case DXGI_FORMAT_R8_SINT:
        case DXGI_FORMAT_R8G8_UINT: case DXGI_FORMAT_R8G8_SINT:
        case DXGI_FORMAT_R8G8B8A8_UINT: case DXGI_FORMAT_R8G8B8A8_SINT:
        case DXGI_FORMAT_R16_UINT: case DXGI_FORMAT_R16_SINT:
        case DXGI_FORMAT_R16G16_UINT: case DXGI_FORMAT_R16G16_SINT:
        case DXGI_FORMAT_R16G16B16A16_UINT: case DXGI_FORMAT_R16G16B16A16_SINT:
        case DXGI_FORMAT_R32_UINT: case DXGI_FORMAT_R32_SINT:
        case DXGI_FORMAT_R32G32_UINT: case DXGI_FORMAT_R32G32_SINT:
        case DXGI_FORMAT_R32G32B32A32_UINT: case DXGI_FORMAT_R32G32B32A32_SINT:
        case DXGI_FORMAT_R10G10B10A2_UINT:
            return true;
        default:
            return false;
    }
}

DXGI_FORMAT mipDepthSampleFormat(DXGI_FORMAT f) {
    switch (f) {
        case DXGI_FORMAT_D32_FLOAT: return DXGI_FORMAT_R32_FLOAT;
        case DXGI_FORMAT_D16_UNORM: return DXGI_FORMAT_R16_UNORM;
        case DXGI_FORMAT_D32_FLOAT_S8X24_UINT: return DXGI_FORMAT_R32_FLOAT_X8X24_TYPELESS;
        case DXGI_FORMAT_D24_UNORM_S8_UINT: return DXGI_FORMAT_R24_UNORM_X8_TYPELESS;
        default: return f;
    }
}

bool ensureMipGen(std::string& err) {
    if (gMipGen.rootSig && gMipGen.srvHeap && gMipGen.vsBlob &&
        gMipGen.psColorLinear && gMipGen.psColorPoint && gMipGen.psDepth) {
        return true;
    }
    std::vector<uint8_t> vsSrc(kMipGenVS, kMipGenVS + sizeof(kMipGenVS) - 1);
    std::string psLinearSrc = std::string(kMipGenColorPS);
    psLinearSrc.replace(psLinearSrc.find("%s"), 2, "s0");
    std::string psPointSrc = std::string(kMipGenColorPS);
    psPointSrc.replace(psPointSrc.find("%s"), 2, "s1");
    std::vector<uint8_t> psLinear(psLinearSrc.begin(), psLinearSrc.end());
    std::vector<uint8_t> psPoint(psPointSrc.begin(), psPointSrc.end());
    std::vector<uint8_t> psDepthSrc(kMipGenDepthPS, kMipGenDepthPS + sizeof(kMipGenDepthPS) - 1);
    if (!compileShaderBytecode(vsSrc, "mipgen_vs", "vs_5_1", gMipGen.vsBlob, err)) return false;
    if (!compileShaderBytecode(psLinear, "mipgen_ps_color_linear", "ps_5_1",
            gMipGen.psColorLinear, err)) return false;
    if (!compileShaderBytecode(psPoint, "mipgen_ps_color_point", "ps_5_1",
            gMipGen.psColorPoint, err)) return false;
    if (!compileShaderBytecode(psDepthSrc, "mipgen_ps_depth", "ps_5_1",
            gMipGen.psDepth, err)) return false;

    D3D12_DESCRIPTOR_RANGE srvRange{};
    srvRange.RangeType = D3D12_DESCRIPTOR_RANGE_TYPE_SRV;
    srvRange.NumDescriptors = 1;
    srvRange.BaseShaderRegister = 0;
    srvRange.RegisterSpace = 0;
    srvRange.OffsetInDescriptorsFromTableStart = D3D12_DESCRIPTOR_RANGE_OFFSET_APPEND;

    D3D12_ROOT_DESCRIPTOR_TABLE srvTable{};
    srvTable.NumDescriptorRanges = 1;
    srvTable.pDescriptorRanges = &srvRange;

    D3D12_ROOT_PARAMETER param{};
    param.ParameterType = D3D12_ROOT_PARAMETER_TYPE_DESCRIPTOR_TABLE;
    param.DescriptorTable = srvTable;
    param.ShaderVisibility = D3D12_SHADER_VISIBILITY_PIXEL;

    D3D12_STATIC_SAMPLER_DESC samplers[2]{};
    samplers[0].Filter = D3D12_FILTER_MIN_MAG_MIP_LINEAR;
    samplers[0].AddressU = D3D12_TEXTURE_ADDRESS_MODE_CLAMP;
    samplers[0].AddressV = D3D12_TEXTURE_ADDRESS_MODE_CLAMP;
    samplers[0].AddressW = D3D12_TEXTURE_ADDRESS_MODE_CLAMP;
    samplers[0].MipLODBias = 0.0f;
    samplers[0].MaxAnisotropy = 1;
    samplers[0].ComparisonFunc = D3D12_COMPARISON_FUNC_NEVER;
    samplers[0].BorderColor = D3D12_STATIC_BORDER_COLOR_OPAQUE_BLACK;
    samplers[0].MinLOD = 0.0f;
    samplers[0].MaxLOD = D3D12_FLOAT32_MAX;
    samplers[0].ShaderRegister = 0;
    samplers[0].RegisterSpace = 0;
    samplers[0].ShaderVisibility = D3D12_SHADER_VISIBILITY_PIXEL;
    samplers[1] = samplers[0];
    samplers[1].Filter = D3D12_FILTER_MIN_MAG_MIP_POINT;
    samplers[1].ShaderRegister = 1;

    D3D12_ROOT_SIGNATURE_DESC rsDesc{};
    rsDesc.NumParameters = 1;
    rsDesc.pParameters = &param;
    rsDesc.NumStaticSamplers = 2;
    rsDesc.pStaticSamplers = samplers;
    rsDesc.Flags = D3D12_ROOT_SIGNATURE_FLAG_NONE;
    ComPtr<ID3DBlob> blob, rsErr;
    HRESULT hr = D3D12SerializeRootSignature(&rsDesc, D3D_ROOT_SIGNATURE_VERSION_1_0,
        &blob, &rsErr);
    if (FAILED(hr)) {
        err = "ensureMipGen: SerializeRootSignature hr=0x" + hrText(hr);
        return false;
    }
    hr = gCtx.device->CreateRootSignature(0, blob->GetBufferPointer(), blob->GetBufferSize(),
        IID_PPV_ARGS(&gMipGen.rootSig));
    if (FAILED(hr)) {
        err = "ensureMipGen: CreateRootSignature hr=0x" + hrText(hr);
        return false;
    }

    gMipGen.srvCount = kMipGenSrvSections * kMipGenSrvPerFrame;
    D3D12_DESCRIPTOR_HEAP_DESC hd{};
    hd.Type = D3D12_DESCRIPTOR_HEAP_TYPE_CBV_SRV_UAV;
    hd.NumDescriptors = gMipGen.srvCount;
    hd.Flags = D3D12_DESCRIPTOR_HEAP_FLAG_SHADER_VISIBLE;
    hr = gCtx.device->CreateDescriptorHeap(&hd, IID_PPV_ARGS(&gMipGen.srvHeap));
    if (FAILED(hr)) {
        err = "ensureMipGen: CreateDescriptorHeap hr=0x" + hrText(hr);
        return false;
    }
    gMipGen.srvInc = gCtx.device->GetDescriptorHandleIncrementSize(
        D3D12_DESCRIPTOR_HEAP_TYPE_CBV_SRV_UAV);
    return true;
}

bool getMipGenPSO(DXGI_FORMAT fmt, bool depth, bool linear,
    ID3D12PipelineState** out, std::string& err) {
    if (!ensureMipGen(err)) return false;
    auto& map = depth ? gMipGen.depth
                      : (linear ? gMipGen.colorLinear : gMipGen.colorPoint);
    int key = (int)fmt;
    auto it = map.find(key);
    if (it != map.end()) {
        *out = it->second.Get();
        return true;
    }
    D3D12_RENDER_TARGET_BLEND_DESC rtBlend{};
    rtBlend.BlendEnable = FALSE;
    rtBlend.LogicOpEnable = FALSE;
    rtBlend.SrcBlend = D3D12_BLEND_ONE;
    rtBlend.DestBlend = D3D12_BLEND_ZERO;
    rtBlend.BlendOp = D3D12_BLEND_OP_ADD;
    rtBlend.SrcBlendAlpha = D3D12_BLEND_ONE;
    rtBlend.DestBlendAlpha = D3D12_BLEND_ZERO;
    rtBlend.BlendOpAlpha = D3D12_BLEND_OP_ADD;
    rtBlend.LogicOp = D3D12_LOGIC_OP_NOOP;
    rtBlend.RenderTargetWriteMask = D3D12_COLOR_WRITE_ENABLE_ALL;

    D3D12_BLEND_DESC blendDesc{};
    blendDesc.AlphaToCoverageEnable = FALSE;
    blendDesc.IndependentBlendEnable = FALSE;
    blendDesc.RenderTarget[0] = rtBlend;

    D3D12_RASTERIZER_DESC raster{};
    raster.FillMode = D3D12_FILL_MODE_SOLID;
    raster.CullMode = D3D12_CULL_MODE_NONE;
    raster.FrontCounterClockwise = FALSE;
    raster.DepthBias = D3D12_DEFAULT_DEPTH_BIAS;
    raster.DepthBiasClamp = D3D12_DEFAULT_DEPTH_BIAS_CLAMP;
    raster.SlopeScaledDepthBias = D3D12_DEFAULT_SLOPE_SCALED_DEPTH_BIAS;
    raster.DepthClipEnable = TRUE;
    raster.MultisampleEnable = FALSE;
    raster.AntialiasedLineEnable = FALSE;

    D3D12_DEPTH_STENCIL_DESC ds{};
    if (depth) {
        ds.DepthEnable = TRUE;
        ds.DepthWriteMask = D3D12_DEPTH_WRITE_MASK_ALL;
        ds.DepthFunc = D3D12_COMPARISON_FUNC_ALWAYS;
        ds.StencilEnable = FALSE;
    } else {
        ds.DepthEnable = FALSE;
        ds.DepthWriteMask = D3D12_DEPTH_WRITE_MASK_ZERO;
        ds.DepthFunc = D3D12_COMPARISON_FUNC_ALWAYS;
        ds.StencilEnable = FALSE;
    }

    ID3DBlob* ps = depth ? gMipGen.psDepth.Get()
                         : (linear ? gMipGen.psColorLinear.Get() : gMipGen.psColorPoint.Get());
    D3D12_GRAPHICS_PIPELINE_STATE_DESC psoDesc{};
    psoDesc.pRootSignature = gMipGen.rootSig.Get();
    psoDesc.VS = { gMipGen.vsBlob->GetBufferPointer(), gMipGen.vsBlob->GetBufferSize() };
    psoDesc.PS = { ps->GetBufferPointer(), ps->GetBufferSize() };
    psoDesc.BlendState = blendDesc;
    psoDesc.SampleMask = UINT_MAX;
    psoDesc.RasterizerState = raster;
    psoDesc.DepthStencilState = ds;
    psoDesc.InputLayout = { nullptr, 0 };
    psoDesc.PrimitiveTopologyType = D3D12_PRIMITIVE_TOPOLOGY_TYPE_TRIANGLE;
    if (depth) {
        psoDesc.NumRenderTargets = 0;
        psoDesc.DSVFormat = fmt;
    } else {
        psoDesc.NumRenderTargets = 1;
        psoDesc.RTVFormats[0] = fmt;
        psoDesc.DSVFormat = DXGI_FORMAT_UNKNOWN;
    }
    psoDesc.SampleDesc.Count = 1;
    ComPtr<ID3D12PipelineState> pso;
    HRESULT hr = gCtx.device->CreateGraphicsPipelineState(&psoDesc, IID_PPV_ARGS(&pso));
    if (FAILED(hr)) {
        err = "getMipGenPSO: CreateGraphicsPipelineState hr=0x" + hrText(hr)
            + " fmt=" + std::to_string((int)fmt) + (depth ? " depth" : " color");
        return false;
    }
    ID3D12PipelineState* raw = pso.Get();
    map.emplace(key, std::move(pso));
    *out = raw;
    return true;
}

void resourceBarrierSub(ID3D12GraphicsCommandList* list, ID3D12Resource* res, UINT sub,
    D3D12_RESOURCE_STATES from, D3D12_RESOURCE_STATES to) {
    if (!list || !res || from == to) return;
    D3D12_RESOURCE_BARRIER b{};
    b.Type = D3D12_RESOURCE_BARRIER_TYPE_TRANSITION;
    b.Transition.pResource = res;
    b.Transition.Subresource = sub;
    b.Transition.StateBefore = from;
    b.Transition.StateAfter = to;
    list->ResourceBarrier(1, &b);
}

bool mipGenFallbackCopy(CommandContext* ctx, Dx12Object* tex, const D3D12_RESOURCE_DESC& rd,
    UINT mips) {
    const UINT layers = rd.DepthOrArraySize;
    for (UINT layer = 0; layer < layers; ++layer) {
        for (UINT m = 1; m < mips; ++m) {
            UINT dstW = std::max(1u, (UINT)rd.Width >> m);
            UINT dstH = std::max(1u, (UINT)rd.Height >> m);
            UINT srcSub = (m - 1) + layer * mips;
            UINT dstSub = m + layer * mips;
            D3D12_TEXTURE_COPY_LOCATION src{};
            src.pResource = tex->resource.Get();
            src.Type = D3D12_TEXTURE_COPY_TYPE_SUBRESOURCE_INDEX;
            src.SubresourceIndex = srcSub;
            D3D12_TEXTURE_COPY_LOCATION dst{};
            dst.pResource = tex->resource.Get();
            dst.Type = D3D12_TEXTURE_COPY_TYPE_SUBRESOURCE_INDEX;
            dst.SubresourceIndex = dstSub;
            D3D12_BOX box{ 0, 0, 0, dstW, dstH, 1 };
            ctx->commandList->CopyTextureRegion(&dst, 0, 0, 0, &src, &box);
        }
    }
    return true;
}

}  // namespace

static void resetMipGenResources() {
    gMipGen = MipGenState{};
}

bool generateMipmaps(CommandContext* ctx, Dx12Object* tex, bool linear,
    std::string& err) {
    if (!ctx || !ctx->listOpen) { err = "generateMipmaps: no open command list"; return false; }
    if (!tex || tex->kind != Dx12Object::Kind::Texture || !tex->resource) {
        err = "generateMipmaps: invalid texture"; return false;
    }
    auto rd = tex->resource->GetDesc();
    UINT mips = rd.MipLevels;
    if (mips <= 1) return true;
    if (rd.Dimension != D3D12_RESOURCE_DIMENSION_TEXTURE2D) return true;

    // Normalize whole-resource state, then forget the tracked entry so the
    // per-subresource barriers below fully own the transitions.
    transitionTextureTo(ctx, tex, D3D12_RESOURCE_STATE_COMMON);
    ctx->resourceState.erase(tex->resource.Get());

    const DXGI_FORMAT fmt = tex->dxgiFormat;
    const bool depth = isDepthDxgi(fmt);
    const bool supported = rd.DepthOrArraySize == 1 && !isIntegerDxgi(fmt) &&
        (depth || !isDepthDxgi(fmt));
    if (!supported || ctx->inRenderPass) {
        dbgLog("generateMipmaps: fallback copy (unsupported or inRenderPass)");
        bool ok = mipGenFallbackCopy(ctx, tex, rd, mips);
        ctx->cachedPso = nullptr;
        ctx->currentPipeline = nullptr;
        return ok;
    }

    ID3D12PipelineState* pso = nullptr;
    if (!getMipGenPSO(fmt, depth, linear, &pso, err)) {
        // Keep rendering alive even if the mip pipeline could not be created.
        dbgLog("generateMipmaps: pipeline unavailable, fallback copy: %s", err.c_str());
        err.clear();
        bool ok = mipGenFallbackCopy(ctx, tex, rd, mips);
        ctx->cachedPso = nullptr;
        ctx->currentPipeline = nullptr;
        return ok;
    }
    if (ctx->mipSrvNextSlot + (mips - 1) > kMipGenSrvPerFrame) {
        dbgLog("generateMipmaps: fallback copy (srv slots exhausted)");
        bool ok = mipGenFallbackCopy(ctx, tex, rd, mips);
        ctx->cachedPso = nullptr;
        ctx->currentPipeline = nullptr;
        return ok;
    }

    const DXGI_FORMAT sampleFmt = depth ? mipDepthSampleFormat(fmt) : fmt;
    std::vector<D3D12_RESOURCE_STATES> states(mips, D3D12_RESOURCE_STATE_COMMON);
    const D3D12_RESOURCE_STATES writeState = depth ? D3D12_RESOURCE_STATE_DEPTH_WRITE
                                                   : D3D12_RESOURCE_STATE_RENDER_TARGET;
    ID3D12GraphicsCommandList* cmd = ctx->commandList;
    ID3D12DescriptorHeap* mipHeaps[] = { gMipGen.srvHeap.Get() };
    cmd->SetDescriptorHeaps(1, mipHeaps);
    cmd->SetGraphicsRootSignature(gMipGen.rootSig.Get());
    cmd->SetPipelineState(pso);
    cmd->IASetPrimitiveTopology(D3D_PRIMITIVE_TOPOLOGY_TRIANGLELIST);

    bool ok = true;
    for (UINT m = 1; m < mips && ok; ++m) {
        UINT src = m - 1;
        UINT dst = m;
        resourceBarrierSub(cmd, tex->resource.Get(), src, states[src],
            D3D12_RESOURCE_STATE_PIXEL_SHADER_RESOURCE);
        states[src] = D3D12_RESOURCE_STATE_PIXEL_SHADER_RESOURCE;
        resourceBarrierSub(cmd, tex->resource.Get(), dst, states[dst], writeState);
        states[dst] = writeState;

        UINT slot = ctx->mipSrvSlotBase + ctx->mipSrvNextSlot++;
        D3D12_CPU_DESCRIPTOR_HANDLE srvCpu = gMipGen.srvHeap->GetCPUDescriptorHandleForHeapStart();
        srvCpu.ptr += (SIZE_T)slot * gMipGen.srvInc;
        D3D12_GPU_DESCRIPTOR_HANDLE srvGpu = gMipGen.srvHeap->GetGPUDescriptorHandleForHeapStart();
        srvGpu.ptr += (UINT64)slot * gMipGen.srvInc;
        D3D12_SHADER_RESOURCE_VIEW_DESC srv{};
        srv.Format = sampleFmt;
        srv.Shader4ComponentMapping = D3D12_DEFAULT_SHADER_4_COMPONENT_MAPPING;
        srv.ViewDimension = D3D12_SRV_DIMENSION_TEXTURE2D;
        srv.Texture2D.MostDetailedMip = src;
        srv.Texture2D.MipLevels = 1;
        gCtx.device->CreateShaderResourceView(tex->resource.Get(), &srv, srvCpu);

        D3D12_CPU_DESCRIPTOR_HANDLE target{};
        if (depth) {
            if (!frameDsvFor(ctx, tex, (int)dst, target, err)) { ok = false; break; }
        } else {
            if (!frameRtvFor(ctx, tex, (int)dst, target, err)) { ok = false; break; }
        }
        UINT dstW = std::max(1u, (UINT)rd.Width >> m);
        UINT dstH = std::max(1u, (UINT)rd.Height >> m);
        D3D12_VIEWPORT vp{ 0.0f, 0.0f, (FLOAT)dstW, (FLOAT)dstH, 0.0f, 1.0f };
        D3D12_RECT rect{ 0, 0, (LONG)dstW, (LONG)dstH };
        cmd->RSSetViewports(1, &vp);
        cmd->RSSetScissorRects(1, &rect);
        cmd->SetGraphicsRootDescriptorTable(0, srvGpu);
        if (depth) {
            cmd->OMSetRenderTargets(0, nullptr, FALSE, &target);
        } else {
            cmd->OMSetRenderTargets(1, &target, FALSE, nullptr);
        }
        cmd->DrawInstanced(3, 1, 0, 0);
    }

    for (UINT i = 0; i < mips; ++i) {
        resourceBarrierSub(cmd, tex->resource.Get(), i, states[i],
            D3D12_RESOURCE_STATE_COMMON);
    }
    ctx->resourceState.erase(tex->resource.Get());

    ID3D12DescriptorHeap* restoreHeaps[] = { gCtx.drawHeap.Get(), gCtx.drawSamplerHeap.Get() };
    cmd->SetDescriptorHeaps(2, restoreHeaps);
    cmd->OMSetRenderTargets(0, nullptr, FALSE, nullptr);
    ctx->cachedPso = nullptr;
    ctx->currentPipeline = nullptr;
    return ok;
}

Dx12ComputePipelineEx* createIrisComputePipeline(const PipelineDesc& desc, std::string& err) {
    std::lock_guard<std::mutex> pipelineCreateLock(gPipelineCreateMutex);
    if (!ensureDevice(err)) return nullptr;
    std::vector<uint8_t> csBytes = desc.vsBytes;
    ComPtr<ID3DBlob> csBlob;
    if (!compileShaderBytecodeDxc(csBytes, "compute", "cs_6_0", csBlob, err)) return nullptr;

    std::vector<uint8_t> cbvRegs;
    std::vector<D3D12_DESCRIPTOR_RANGE> srvRanges, uavRanges, samplerRanges;
    for (const PipelineDesc::Binding& b : desc.bindings) {
        if (b.type == 0) { cbvRegs.push_back(b.reg); continue; }
        if (b.type == 5 || b.type == 9 || b.type == 11) {
            D3D12_DESCRIPTOR_RANGE r{};
            r.NumDescriptors = 1;
            r.RegisterSpace = 0;
            r.OffsetInDescriptorsFromTableStart = D3D12_DESCRIPTOR_RANGE_OFFSET_APPEND;
            r.BaseShaderRegister = b.reg;
            r.RangeType = D3D12_DESCRIPTOR_RANGE_TYPE_UAV;
            uavRanges.push_back(r);
            continue;
        }
        D3D12_DESCRIPTOR_RANGE r{};
        r.NumDescriptors = 1;
        r.RegisterSpace = 0;
        r.OffsetInDescriptorsFromTableStart = D3D12_DESCRIPTOR_RANGE_OFFSET_APPEND;
        r.BaseShaderRegister = b.reg;
        r.RangeType = D3D12_DESCRIPTOR_RANGE_TYPE_SRV;
        srvRanges.push_back(r);
        if (b.type == 8) {
            D3D12_DESCRIPTOR_RANGE sr{};
            sr.NumDescriptors = 1;
            sr.RegisterSpace = 0;
            sr.OffsetInDescriptorsFromTableStart = D3D12_DESCRIPTOR_RANGE_OFFSET_APPEND;
            sr.BaseShaderRegister = b.reg;
            sr.RangeType = D3D12_DESCRIPTOR_RANGE_TYPE_SAMPLER;
            samplerRanges.push_back(sr);
        }
    }
    std::vector<D3D12_ROOT_PARAMETER> params;
    params.reserve(cbvRegs.size() + 3);
    for (uint8_t reg : cbvRegs) {
        D3D12_ROOT_PARAMETER p{};
        p.ParameterType = D3D12_ROOT_PARAMETER_TYPE_CBV;
        p.Descriptor.ShaderRegister = reg;
        p.Descriptor.RegisterSpace = 0;
        p.ShaderVisibility = D3D12_SHADER_VISIBILITY_ALL;
        params.push_back(p);
    }
    auto addTable = [&](std::vector<D3D12_DESCRIPTOR_RANGE>& ranges) {
        if (ranges.empty()) return;
        D3D12_ROOT_DESCRIPTOR_TABLE table{};
        table.NumDescriptorRanges = (UINT)ranges.size();
        table.pDescriptorRanges = ranges.data();
        D3D12_ROOT_PARAMETER p{};
        p.ParameterType = D3D12_ROOT_PARAMETER_TYPE_DESCRIPTOR_TABLE;
        p.DescriptorTable = table;
        p.ShaderVisibility = D3D12_SHADER_VISIBILITY_ALL;
        params.push_back(p);
    };
    addTable(srvRanges);
    addTable(uavRanges);
    addTable(samplerRanges);

    // Dedicated root-constant CBV at b15 for gl_NumWorkGroups (uint3).
    // It is appended after the plan-derived parameters so bindDescriptorsEx
    // parameter indexing is unchanged; irisComputeDispatch updates it per call.
    const UINT numWorkgroupsParam = (UINT)params.size();
    {
        D3D12_ROOT_PARAMETER p{};
        p.ParameterType = D3D12_ROOT_PARAMETER_TYPE_32BIT_CONSTANTS;
        p.Constants.ShaderRegister = 15;
        p.Constants.RegisterSpace = 0;
        p.Constants.Num32BitValues = 3;
        p.ShaderVisibility = D3D12_SHADER_VISIBILITY_ALL;
        params.push_back(p);
    }

    D3D12_ROOT_SIGNATURE_DESC rsDesc{};
    rsDesc.NumParameters = (UINT)params.size();
    rsDesc.pParameters = params.empty() ? nullptr : params.data();
    rsDesc.NumStaticSamplers = 0;
    rsDesc.pStaticSamplers = nullptr;
    rsDesc.Flags = D3D12_ROOT_SIGNATURE_FLAG_NONE;

    ComPtr<ID3DBlob> rsBlob, rsErr;
    HRESULT hr = D3D12SerializeRootSignature(&rsDesc, D3D_ROOT_SIGNATURE_VERSION_1_0,
        &rsBlob, &rsErr);
    if (FAILED(hr)) {
        err = "createIrisComputePipeline: D3D12SerializeRootSignature hr=0x" + hrText(hr);
        return nullptr;
    }
    ComPtr<ID3D12RootSignature> rootSig;
    hr = gCtx.device->CreateRootSignature(0, rsBlob->GetBufferPointer(),
        rsBlob->GetBufferSize(), IID_PPV_ARGS(&rootSig));
    if (FAILED(hr)) {
        err = "createIrisComputePipeline: CreateRootSignature hr=0x" + hrText(hr);
        return nullptr;
    }

    D3D12_COMPUTE_PIPELINE_STATE_DESC psoDesc{};
    psoDesc.pRootSignature = rootSig.Get();
    psoDesc.CS = { csBlob->GetBufferPointer(), csBlob->GetBufferSize() };
    psoDesc.NodeMask = 0;
    psoDesc.Flags = D3D12_PIPELINE_STATE_FLAG_NONE;
    ComPtr<ID3D12PipelineState> pso;
    hr = gCtx.device->CreateComputePipelineState(&psoDesc, IID_PPV_ARGS(&pso));
    if (FAILED(hr)) {
        err = "createIrisComputePipeline: CreateComputePipelineState hr=0x" + hrText(hr);
        return nullptr;
    }
    auto pipeline = std::make_unique<Dx12ComputePipelineEx>();
    pipeline->rootSig = rootSig;
    pipeline->pso = pso;
    pipeline->numWorkgroupsParam = numWorkgroupsParam;
    return pipeline.release();
}

void destroyIrisComputePipeline(Dx12ComputePipelineEx* pipeline) {
    delete pipeline;
}

bool irisComputeDispatch(CommandContext* ctx, Dx12ComputePipelineEx* pipeline,
    const std::vector<DrawBinding>& bindings, bool indirect, Dx12Object* indirectBuffer,
    long long indirectOffset, int groupX, int groupY, int groupZ, std::string& err) {
    if (!ctx || !ctx->listOpen) { err = "irisComputeDispatch: no open command list"; return false; }
    if (!pipeline || !pipeline->rootSig || !pipeline->pso) {
        err = "irisComputeDispatch: invalid pipeline"; return false;
    }
    ctx->commandList->SetComputeRootSignature(pipeline->rootSig.Get());
    ctx->commandList->SetPipelineState(pipeline->pso.Get());
    if (!bindDescriptorsEx(ctx, bindings, true, err)) return false;
    if (pipeline->numWorkgroupsParam != static_cast<UINT>(-1)) {
        UINT groups[3] = {
            (UINT)std::max(0, groupX),
            (UINT)std::max(0, groupY),
            (UINT)std::max(0, groupZ),
        };
        ctx->commandList->SetComputeRoot32BitConstants(
            pipeline->numWorkgroupsParam, 3, groups, 0);
    }
    if (indirect) {
        if (!indirectBuffer || indirectBuffer->kind != Dx12Object::Kind::Buffer ||
            !indirectBuffer->resource) {
            err = "irisComputeDispatch: invalid indirect buffer"; return false;
        }
        transitionBufferTo(ctx, indirectBuffer, D3D12_RESOURCE_STATE_INDIRECT_ARGUMENT);
        ctx->commandList->ExecuteIndirect(gCtx.cmdSigDispatch.Get(), 1,
            indirectBuffer->resource.Get(), (UINT64)indirectOffset, nullptr, 0);
    } else {
        ctx->commandList->Dispatch((UINT)std::max(0, groupX), (UINT)std::max(0, groupY),
            (UINT)std::max(0, groupZ));
    }
    return true;
}

}  // namespace dx12mc
