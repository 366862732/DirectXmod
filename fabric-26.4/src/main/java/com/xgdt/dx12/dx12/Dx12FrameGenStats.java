package com.xgdt.dx12.dx12;

import net.fabricmc.api.EnvType;
import net.fabricmc.api.Environment;

/**
 * 把 native 侧实际上屏的帧（真实帧 + 帧生成插值帧）换算成 F3 与 Sodium
 * 使用的有效帧率和有效帧间隔。
 *
 * <p>frame generation 在 native 渲染线程里额外 Present 生成帧，Java 主线程
 * 的 {@code Minecraft.renderFrame} 每帧仍然只执行一次，因此自带的 F3 FPS
 * 与 Sodium 的 {@code FrameTimeStatistics} 都只统计真实帧。这里累计
 * native Present 计数差值，将该真实帧区间内的上屏帧数计入统计。
 */
@Environment(EnvType.CLIENT)
public final class Dx12FrameGenStats {
    private static final long[] NATIVE_STATS = new long[2];
    private static final long WINDOW_NS = 1_000_000_000L;

    private static boolean initialized;
    private static long lastTotal;
    private static long lastGenerated;
    private static long windowPresented;
    private static long windowGenerated;
    private static long windowNanos;
    private static volatile int effectiveFps = -1;

    private Dx12FrameGenStats() {
    }

    /**
     * 在 {@code Minecraft.renderFrame} 记录帧时间前调用：
     * 返回把真实帧间隔按“该区间实际上屏帧数”均分后的有效帧间隔，
     * 同时维护一秒窗口的有效 FPS（供 F3 的 {@code Minecraft.getFps()} 使用）。
     */
    public static synchronized long adjustFrameDuration(long realFrameNs) {
        if (realFrameNs <= 0L) {
            return realFrameNs;
        }
        if (!Dx12Device.isInitialized() || !Dx12Native.isLoaded()) {
            resetState();
            return realFrameNs;
        }

        final long total;
        final long generated;
        try {
            Dx12Native.dx12GetFrameGenStats(NATIVE_STATS);
            total = NATIVE_STATS[0];
            generated = NATIVE_STATS[1];
        } catch (Throwable t) {
            resetState();
            return realFrameNs;
        }

        if (!initialized || total < lastTotal || generated < lastGenerated) {
            initialized = true;
            lastTotal = total;
            lastGenerated = generated;
            windowPresented = 0L;
            windowGenerated = 0L;
            windowNanos = 0L;
            return realFrameNs;
        }

        final long deltaTotal = total - lastTotal;
        final long deltaGenerated = generated - lastGenerated;
        lastTotal = total;
        lastGenerated = generated;

        // 这一真实帧区间内实际 Present 的帧数（含生成帧）；加载/暂停区间
        // 没有上屏帧，保持真实帧间隔即可。
        final long framesForSample = Math.max(1L, Math.min(deltaTotal, 64L));
        final long effectiveNs = Math.max(1L, realFrameNs / framesForSample);

        windowPresented += Math.max(0L, deltaTotal);
        windowGenerated += Math.max(0L, deltaGenerated);
        windowNanos += realFrameNs;
        if (windowNanos >= WINDOW_NS) {
            if (windowPresented > 0L && windowGenerated > 0L) {
                effectiveFps = (int) Math.max(1L,
                    Math.round((double) windowPresented * 1_000_000_000.0 / (double) windowNanos));
            } else {
                // 没有生成帧时交还给 vanilla 的 FPS 计数，保持原有精度/行为。
                effectiveFps = -1;
            }
            windowPresented = 0L;
            windowGenerated = 0L;
            windowNanos = 0L;
        }
        return effectiveNs;
    }

    /** F3 FPS 覆盖值；帧生成未生效时返回 vanilla 自己的 FPS。 */
    public static int effectiveFps(int vanillaFps) {
        int fps = effectiveFps;
        return fps > 0 ? fps : vanillaFps;
    }

    private static void resetState() {
        initialized = false;
        lastTotal = 0L;
        lastGenerated = 0L;
        windowPresented = 0L;
        windowGenerated = 0L;
        windowNanos = 0L;
        effectiveFps = -1;
    }
}
