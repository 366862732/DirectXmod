package com.xgdt.dx12.lod;

import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 3D 体素 LOD 的区块网格缓存。
 *
 * <p>读 region 文件 + 网格化一块 16×16×384 的区块要几十毫秒，绝不能放在渲染线程上。
 * 这里用三条后台线程按需建网，主线程只取已经建好的结果；没建好的先跳过，下一帧再取，
 * 于是地形从近往远逐步补齐，不会卡住一帧。
 *
 * <p>顶点坐标是「世界坐标 − 锚点」：着色器里会用 {@code CameraPos} 做相机相对变换，
 * 锚点只在玩家走远 8000 方块时才换一次，所以缓存不会因为正常移动而失效。
 */
public final class LodVoxelCache {

    private static final Logger LOGGER = LoggerFactory.getLogger("Dx12LodCache");

    /**
     * 已建好网格的区块上限。
     *
     * <p>当前可见集合约 4087 个近区块（16×64 方阵）+ 3713 个远景超块；同一个区块
     * 移动中会留下 shift0/shift1 两个变体，再加一次换中心前的旧位置，约 1.6 万。
     * 留到 2.4 万足够覆盖「当前 + 上一位置」，又不会像以前 6 万那样在长距离飞行
     * 后把几 GB 顶点字节全留在堆里（F3 里 20GB 堆被吃满、分配速率 244MB/s）。
     * LRU 淘汰的只会是已离开视野的旧网格，不会淘汰正在画的那一批。
     */
    private static final int MAX_MESHES = 24000;
    /** 确认读不到数据的区块上限，避免反复重读同一个未生成的区块。 */
    private static final int MAX_MISSING = 32768;
    /** 后台建网线程数。CPU 有 20 线程，3 条太慢：远景一圈圈长出来要几十秒。 */
    private static final int WORKERS = 6;
    /** 待建队列上限。 */
    private static final int QUEUE_LIMIT = 16384;
    /**
     * 换锚点时对齐到相机所在的 64 方块格，和远景超块边界重合。
     */
    private static final int ANCHOR_ALIGN = 64;
    /**
     * 相机离当前锚点超过这个距离（任一轴）才换锚点。
     *
     * <p>以前锚点吸附在 16384 的<b>全局网格</b>上，世界原点正好是格子边界：
     * 相机在 z=0 附近走一步（0 → -1），锚点就在 0 和 -16384 之间反复跳，
     * 每次跳都清空整份网格缓存、雾跟着收到 256 格 —— 画面就是近处地形反复
     * 「全量重载」并被白雾盖住。现在锚点是<b>相对相机</b>的：只有离当前锚点
     * 超过 8192 才换一次，换完新锚点就在相机脚下（距离 0），不会来回抖。
     * 8192 + 远景 2048 仍在 float 精确范围内（约 0.001 格）。
     */
    private static final int ANCHOR_LIMIT = 8192;

    private record Key(int x, int z, int shift) {
    }

    /** 远景超级块缓存键：x/z 以超级块为单位（一块 = size*16 方块）。 */
    private record RegionKey(int x, int z, int shift, int size) {
    }

    /**
     * 远景超级块网格上限。2048 半径约 3713 个 4×4 区块超块；按距离有 shift1/2
     * 两种档位，同一个超块移动中会留下两个变体。1 万可以放下「当前 + 上一位置」，
     * 同时避免旧变体无限堆积。
     */
    private static final int MAX_REGION_MESHES = 10000;

    private final Map<Key, LodVoxelMesher.Mesh> ready = Collections.synchronizedMap(
        new LinkedHashMap<Key, LodVoxelMesher.Mesh>(1024, 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<Key, LodVoxelMesher.Mesh> eldest) {
                return size() > MAX_MESHES;
            }
        });

    private final Map<RegionKey, LodVoxelMesher.Mesh> readyRegions =
        Collections.synchronizedMap(
            new LinkedHashMap<RegionKey, LodVoxelMesher.Mesh>(256, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<RegionKey, LodVoxelMesher.Mesh> eldest) {
                    return size() > MAX_REGION_MESHES;
                }
            });

    private final Set<Key> missing = Collections.synchronizedSet(
        Collections.newSetFromMap(new LinkedHashMap<Key, Boolean>(1024, 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<Key, Boolean> eldest) {
                return size() > MAX_MISSING;
            }
        }));

    private final Set<Key> pending = ConcurrentHashMap.newKeySet();
    private final Set<RegionKey> missingRegions = ConcurrentHashMap.newKeySet();
    private final Set<RegionKey> pendingRegions = ConcurrentHashMap.newKeySet();

    private final ThreadPoolExecutor pool;

    /** 已完成建网的数量，主线程据此判断要不要重拼顶点缓冲。 */
    private final AtomicInteger completed = new AtomicInteger();

    /**
     * 缓存代次：换锚点 / 换世界时递增。后台线程建完网后核对代次，避免把旧坐标
     * （旧锚点）或旧世界的网格塞进刚清空的缓存。
     */
    private final AtomicInteger generation = new AtomicInteger();

    /**
     * 顶点坐标的参考锚点（方块）。顶点写成「世界坐标 − 锚点」，这样即使世界坐标很大，
     * float32 也仍然精确到毫米级。锚点只在玩家走远时才换一次，缓存长期有效。
     */
    private volatile int anchorX = Integer.MIN_VALUE;
    private volatile int anchorZ = Integer.MIN_VALUE;

    private LodVoxelCache() {
        // 队列满时直接抛 RejectedExecutionException，由 request() 把 key 从 pending
        // 里摘掉；否则 key 会永远卡在 pending 里，那一块地形再也建不出来。
        this.pool = new ThreadPoolExecutor(WORKERS, WORKERS, 30L, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(QUEUE_LIMIT), task -> {
                Thread thread = new Thread(task, "dx12-lod-voxel");
                thread.setDaemon(true);
                thread.setPriority(Thread.MIN_PRIORITY);
                return thread;
            });
        this.pool.allowCoreThreadTimeOut(true);
    }

    private static final LodVoxelCache INSTANCE = new LodVoxelCache();

    public static LodVoxelCache getInstance() {
        return INSTANCE;
    }

    /** 已完成建网的数量；渲染端据此判断要不要重拼顶点缓冲。 */
    public int completedCount() {
        return this.completed.get();
    }

    /** 已缓存网格的区块数（含空气块）；诊断用。 */
    public int readyCount() {
        return this.ready.size() + this.readyRegions.size();
    }

    /** 已确认读不到数据的区块数；诊断用。 */
    public int missingCount() {
        return this.missing.size() + this.missingRegions.size();
    }

    /** 正在排队/建网的区块数；诊断用。 */
    public int pendingCount() {
        return this.pending.size() + this.pendingRegions.size();
    }

    /** 缓存代次：换世界/维度或锚点漂移时递增，渲染端据此丢弃旧顶点。 */
    public int generation() {
        return this.generation.get();
    }

    public int anchorX() {
        return this.anchorX;
    }

    public int anchorZ() {
        return this.anchorZ;
    }

    /**
     * 保证锚点在相机附近；只有离当前锚点超过 {@link #ANCHOR_LIMIT} 才换锚点并清空缓存。
     *
     * <p>锚点不再吸附到全局 16384 网格（世界原点就是格子边界，相机在 z=0
     * 附近走一步就会 0 ↔ -16384 来回跳、整份缓存反复重载），而是以相机
     * 所在的 64 方块格为新锚点。换完距离立即回到 0，之后只要不飞出去
     * 8192 格，缓存就一直有效。
     */
    public void ensureAnchor(int cameraBlockX, int cameraBlockZ) {
        int curX = this.anchorX;
        int curZ = this.anchorZ;
        if (curX != Integer.MIN_VALUE
            && Math.abs(cameraBlockX - curX) <= ANCHOR_LIMIT
            && Math.abs(cameraBlockZ - curZ) <= ANCHOR_LIMIT) {
            return;
        }
        int snapX = Math.floorDiv(cameraBlockX, ANCHOR_ALIGN) * ANCHOR_ALIGN;
        int snapZ = Math.floorDiv(cameraBlockZ, ANCHOR_ALIGN) * ANCHOR_ALIGN;
        if (this.anchorX == snapX && this.anchorZ == snapZ) {
            return;
        }
        synchronized (this) {
            if (this.anchorX == snapX && this.anchorZ == snapZ) {
                return;
            }
            int oldX = this.anchorX;
            int oldZ = this.anchorZ;
            this.anchorX = snapX;
            this.anchorZ = snapZ;
            this.ready.clear();
            this.readyRegions.clear();
            this.missing.clear();
            this.missingRegions.clear();
            this.pending.clear();
            this.pendingRegions.clear();
            this.generation.incrementAndGet();
            this.completed.incrementAndGet();
            if (oldX != Integer.MIN_VALUE) {
                LOGGER.info("[lod] 体素锚点切换 ({}, {}) -> ({}, {})，清空网格缓存重新建网",
                    oldX, oldZ, snapX, snapZ);
            }
        }
    }

    /**
     * 取一个远景超级块的网格。还没建好返回 {@code null}，并在后台排入建网任务。
     */
    public LodVoxelMesher.Mesh getRegion(int superChunkX, int superChunkZ, int size, int shift) {
        RegionKey key = new RegionKey(superChunkX, superChunkZ, shift, size);
        LodVoxelMesher.Mesh mesh = this.readyRegions.get(key);
        if (mesh != null) {
            return mesh;
        }
        if (this.missingRegions.contains(key)) {
            return LodVoxelMesher.Mesh.UNAVAILABLE;
        }
        if (!LodRegionCache.getInstance().isSpriteUvReady()) {
            return null;
        }
        requestRegion(key);
        return null;
    }

    private void requestRegion(RegionKey key) {
        if (!this.pendingRegions.add(key)) {
            return;
        }
        try {
            this.pool.execute(() -> buildRegion(key));
        } catch (Throwable t) {
            this.pendingRegions.remove(key);
        }
    }

    private void buildRegion(RegionKey key) {
        try {
            int gen = this.generation.get();
            int ax = this.anchorX;
            int az = this.anchorZ;
            LodRegionCache regionCache = LodRegionCache.getInstance();
            if (!regionCache.isSpriteUvReady()) {
                return;
            }
            LodRegionCache.VoxelRegion region = regionCache.readVoxelRegion(
                key.x(), key.z(), key.size());
            if (region == null) {
                // 超块里至少有一块缺数据：不要缓存一个缺块的空网格，否则那一块
                // 会永久显示成大洞。标记 missing，等 retryMissing 再重试；这期间
                // 这一环不完整，由高度场兜底。
                if (gen == this.generation.get()) {
                    this.missingRegions.add(key);
                }
                this.completed.incrementAndGet();
                return;
            }
            int width = key.size() * 16;
            LodVoxelMesher.VoxelSource source = withBorder(region, regionCache,
                key.x() * width, key.z() * width, width);
            LodVoxelMesher.Mesh mesh = LodVoxelMesher.mesh(source, width,
                key.x() * key.size(), key.z() * key.size(), ax, az, key.shift(), regionCache, true);
            if (gen == this.generation.get() && ax == this.anchorX && az == this.anchorZ) {
                this.readyRegions.put(key, mesh);
            }
            this.completed.incrementAndGet();
        } catch (Throwable ignored) {
            this.missingRegions.add(key);
        } finally {
            this.pendingRegions.remove(key);
        }
    }

    /**
     * 取一块区块的网格。还没建好返回 {@code null}，并在后台排入建网任务。
     */
    public LodVoxelMesher.Mesh get(int chunkX, int chunkZ, int shift) {
        Key key = new Key(chunkX, chunkZ, shift);
        LodVoxelMesher.Mesh mesh = this.ready.get(key);
        if (mesh != null) {
            return mesh;
        }
        if (this.missing.contains(key)) {
            return LodVoxelMesher.Mesh.UNAVAILABLE;
        }
        // 图集 UV 未就绪时不排队：此时建出来的网格 UV 全是回退值，会被缓存复用，
        // 映射补齐后整片外圈会先闪一下再跳变。更糟的是每个未命中区块每帧都会重新
        // 入队一次，把建网线程和 completed 计数一起刷爆。等映射就绪后自然重新请求。
        if (!LodRegionCache.getInstance().isSpriteUvReady()) {
            return null;
        }
        request(key);
        return null;
    }

    private void request(Key key) {
        if (!this.pending.add(key)) {
            return;
        }
        try {
            this.pool.execute(() -> build(key));
        } catch (Throwable t) {
            this.pending.remove(key);
        }
    }

    private void build(Key key) {
        try {
            // 锚点/世界可能在建网期间被换掉，那样这批顶点坐标就作废了。
            // 先记下当前代次与锚点，建完再核对；不一致就丢弃，下一帧按新值重新排队。
            int gen = this.generation.get();
            int ax = this.anchorX;
            int az = this.anchorZ;
            LodRegionCache regionCache = LodRegionCache.getInstance();
            // 图集 UV 映射未就绪时不建网：UV 会烘进顶点并被缓存复用，启动早期
            // spriteUvMap 还是空的，此时建网整块会落到未命中回退位置，之后映射补齐
            // 相机往里走就「外圈先闪一片再跳变」。等就绪再建一次即可。
            // 不递增 completed：否则渲染端会以为「有新网格」而反复重拼空几何。
            if (!regionCache.isSpriteUvReady()) {
                return;
            }
            LodRegionCache.VoxelChunk chunk = regionCache.readVoxelOrLive(key.x(), key.z());
            LodVoxelMesher.Mesh mesh;
            if (chunk == null) {
                // 区块不存在或读盘失败：先记成空，避免反复重读同一个未生成的区块
                mesh = LodVoxelMesher.Mesh.EMPTY;
                if (gen == this.generation.get()) {
                    this.missing.add(key);
                }
            } else {
                // 顶点写成「世界坐标 − 锚点」：着色器里再用 CameraPos 做相机相对变换。
                // 传入 regionCache 让 mesher 查图集 UV 矩形；withBorder 再把四邻区块
                // 的真实方块数据读进来，区块边界上的面才能按邻居实际内容剔除。
                LodVoxelMesher.VoxelSource source = withBorder(chunk, regionCache,
                    key.x() * 16, key.z() * 16, 16);
                boolean live = regionCache.liveVoxel(key.x(), key.z()) != null;
                // 近圈同档位区块之间不需要强制边界墙（边界数据是真实邻居，
                // 正常剔除即可）；只有 shift>0 的档位切换处保留，避免竖缝。
                mesh = LodVoxelMesher.mesh(source, 16, key.x(), key.z(), ax, az,
                    key.shift(), regionCache, !live, key.shift() != 0);
                if (gen == this.generation.get() && ax == this.anchorX && az == this.anchorZ) {
                    this.ready.put(key, mesh);
                }
            }
            this.completed.incrementAndGet();
        } catch (Throwable ignored) {
            this.missing.add(key);
        } finally {
            this.pending.remove(key);
        }
    }

    /**
     * 给一个区块/超块源包上「邻居边界采样」。
     *
     * <p>Voxy 的 mesher 在 <b>边界 32³ section 的外侧</b>会 acquire 相邻 section 的
     * 原始数据（{@code RenderDataFactory.acquireNeighborData}），只在邻居确实被实心
     * 方块遮住时才剔除边界面。这里做同样的事：把四条边的相邻区块读进来，交给
     * mesher 的 {@code borderColor/borderName}。读不到时返回 UNKNOWN，mesher 会
     * 保守当实心（不刷墙），真正露出的洞由高度场兜底。
     */
    private static LodVoxelMesher.VoxelSource withBorder(LodVoxelMesher.VoxelSource inner,
                                                         LodRegionCache cache,
                                                         int baseWorldX, int baseWorldZ,
                                                         int widthBlocks) {
        int minChunkX = baseWorldX >> 4;
        int maxChunkX = (baseWorldX + widthBlocks - 1) >> 4;
        int minChunkZ = baseWorldZ >> 4;
        int maxChunkZ = (baseWorldZ + widthBlocks - 1) >> 4;
        Map<Long, LodRegionCache.VoxelChunk> border = new HashMap<>();
        for (int cz = minChunkZ; cz <= maxChunkZ; cz++) {
            loadBorder(border, cache, minChunkX - 1, cz);
            loadBorder(border, cache, maxChunkX + 1, cz);
        }
        for (int cx = minChunkX; cx <= maxChunkX; cx++) {
            loadBorder(border, cache, cx, minChunkZ - 1);
            loadBorder(border, cache, cx, maxChunkZ + 1);
        }
        return new BorderedSource(inner, baseWorldX, baseWorldZ, border);
    }

    private static void loadBorder(Map<Long, LodRegionCache.VoxelChunk> map,
                                   LodRegionCache cache, int chunkX, int chunkZ) {
        long key = chunkKey(chunkX, chunkZ);
        if (map.containsKey(key)) {
            return;
        }
        map.put(key, cache.readVoxelOrLive(chunkX, chunkZ));
    }

    private static long chunkKey(int chunkX, int chunkZ) {
        return ((long) chunkX << 32) ^ (chunkZ & 0xFFFFFFFFL);
    }

    /** 委托本区块的 {@link LodVoxelMesher.VoxelSource}，越界 x/z 查相邻区块。 */
    private static final class BorderedSource implements LodVoxelMesher.VoxelSource {
        private final LodVoxelMesher.VoxelSource inner;
        private final int baseX;
        private final int baseZ;
        private final Map<Long, LodRegionCache.VoxelChunk> border;

        BorderedSource(LodVoxelMesher.VoxelSource inner, int baseX, int baseZ,
                       Map<Long, LodRegionCache.VoxelChunk> border) {
            this.inner = inner;
            this.baseX = baseX;
            this.baseZ = baseZ;
            this.border = border;
        }

        @Override
        public int minY() {
            return this.inner.minY();
        }

        @Override
        public int height() {
            return this.inner.height();
        }

        @Override
        public int topY() {
            return this.inner.topY();
        }

        @Override
        public int color(int x, int y, int z) {
            return this.inner.color(x, y, z);
        }

        @Override
        public String blockName(int x, int y, int z) {
            return this.inner.blockName(x, y, z);
        }

        @Override
        public int borderColor(int x, int y, int z) {
            int wx = this.baseX + x;
            int wz = this.baseZ + z;
            LodRegionCache.VoxelChunk chunk = this.border.get(chunkKey(wx >> 4, wz >> 4));
            if (chunk == null) {
                return LodVoxelMesher.UNKNOWN_COLOR;
            }
            return chunk.color(wx & 15, y, wz & 15);
        }

        @Override
        public String borderName(int x, int y, int z) {
            int wx = this.baseX + x;
            int wz = this.baseZ + z;
            LodRegionCache.VoxelChunk chunk = this.border.get(chunkKey(wx >> 4, wz >> 4));
            if (chunk == null) {
                return null;
            }
            return chunk.blockName(wx & 15, y, wz & 15);
        }
    }

    /**
     * 区块保存时定点失效：只丢掉这个区块的网格（含包含它的远景超级块），
     * 其它区块继续命中缓存，不触发整片重读。
     */
    public void invalidate(int chunkX, int chunkZ) {
        int superX = chunkX >> 2;
        int superZ = chunkZ >> 2;
        synchronized (this.ready) {
            this.ready.keySet().removeIf(k -> k.x() == chunkX && k.z() == chunkZ);
        }
        synchronized (this.readyRegions) {
            this.readyRegions.keySet().removeIf(k -> k.x() == superX && k.z() == superZ);
        }
        synchronized (this.missing) {
            this.missing.removeIf(k -> k.x() == chunkX && k.z() == chunkZ);
        }
        this.missingRegions.removeIf(k -> k.x() == superX && k.z() == superZ);
        this.completed.incrementAndGet();
    }

    /**
     * 只丢这一个区块的所有体素网格（所有 shift），不碰存档/远景超块。
     * 内圈实时方块更新时用，避免把整片远景也失效。
     */
    public void invalidateMesh(int chunkX, int chunkZ) {
        synchronized (this.ready) {
            this.ready.keySet().removeIf(k -> k.x() == chunkX && k.z() == chunkZ);
        }
        synchronized (this.missing) {
            this.missing.removeIf(k -> k.x() == chunkX && k.z() == chunkZ);
        }
        this.completed.incrementAndGet();
    }

    /** 世界切换时清空。 */
    public void clear() {
        synchronized (this) {
            this.ready.clear();
            this.readyRegions.clear();
            this.missing.clear();
            this.missingRegions.clear();
            this.pending.clear();
            this.pendingRegions.clear();
            this.generation.incrementAndGet();
            // 不要归零：渲染端拿它当「有变化」的信号，归零后可能刚好等于旧值而漏掉重建
            this.completed.incrementAndGet();
        }
    }

    /**
     * 重新尝试之前判定「读不到」的区块。玩家走动时新生成的区块会陆续写进 region
     * 文件，不清掉 missing 的话体素边界永远停在第一次读取时的位置。
     */
    public void retryMissing() {
        synchronized (this) {
            if (this.missing.isEmpty() && this.missingRegions.isEmpty()) {
                return;
            }
            this.missing.clear();
            this.missingRegions.clear();
            this.completed.incrementAndGet();
        }
    }
}
