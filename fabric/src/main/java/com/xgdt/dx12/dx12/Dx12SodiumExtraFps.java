package com.xgdt.dx12.dx12;

import net.fabricmc.api.EnvType;
import net.fabricmc.api.Environment;

/**
 * 给 Sodium Extra 的 {@code FrameCounter} 提供虚拟时间戳：每真实帧推进
 * “真实帧间隔 / 本区间上屏帧数”，使 Sodium Extra 显示的 FPS、1% low 等
 * 统计也包含帧生成插值帧，同时保持其内部滑动窗口逻辑不变。
 */
@Environment(EnvType.CLIENT)
public final class Dx12SodiumExtraFps {
    private static final long[] NATIVE_STATS = new long[2];
    private static boolean initialized;
    private static long lastRealNs;
    private static long lastTotal;
    private static long virtualNs;

    private Dx12SodiumExtraFps() {
    }

    public static synchronized long virtualNow() {
        long now = System.nanoTime();
        if (!Dx12Device.isInitialized() || !Dx12Native.isLoaded()) {
            initialized = false;
            return now;
        }
        long total = 0L;
        try {
            Dx12Native.dx12GetFrameGenStats(NATIVE_STATS);
            total = NATIVE_STATS[0];
        } catch (Throwable t) {
            initialized = false;
            return now;
        }
        if (!initialized) {
            initialized = true;
            lastRealNs = now;
            lastTotal = total;
            virtualNs = now;
            return virtualNs;
        }
        long realDt = now - lastRealNs;
        if (realDt <= 0L) {
            return virtualNs;
        }
        lastRealNs = now;
        long delta = total - lastTotal;
        lastTotal = total;
        if (delta < 0L) delta = 0L;
        if (delta > 64L) delta = 64L;
        // 加载/暂停/切场景的大间隔不按生成帧放大，保持真实时间。
        long frames = (delta > 0L && realDt < 200_000_000L) ? delta : 1L;
        virtualNs += Math.max(1L, realDt / frames);
        return virtualNs;
    }
}
