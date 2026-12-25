package com.xgdt.dx12.mixin;

import com.xgdt.dx12.dx12.Dx12CommandEncoderBackend;
import com.xgdt.dx12.dx12.Dx12Device;
import com.xgdt.dx12.dx12.Dx12Native;
import net.minecraft.client.Minecraft;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Injected at Minecraft.runTick() HEAD to log level / gameLoadFinished state
 * each frame, so we can see when (or if) they ever become non-null/true.
 *
 * P50：默认关闭。此前每帧无条件执行 5 次反射 getDeclaredField + stderr println/flush，
 * 单会话产生 ~1.7 万行日志，是渲染线程最大的 CPU 开销之一。改为仅 DX12_LOG_VERBOSE=1 时启用。
 */
@Mixin(Minecraft.class)
public class MinecraftRunTickDebugMixin {

    @Inject(method = "runTick", at = @At("HEAD"), remap = false)
    private void dx12_runTickDebug(boolean advanceGameTime, CallbackInfo ci) {
        // 截图/读回回调：上一帧已经提交，且 GPU fence 完成后才执行。
        // 必须放在 F2 处理（handleKeybinds）之前，否则同一帧刚入队的拷贝会被提前读。
        Dx12CommandEncoderBackend encoder = Dx12Device.sharedEncoder();
        if (encoder != null) {
            encoder.flushDeferredCallbacks();
        }
        if (!Dx12Native.LOG_VERBOSE) {
            return;
        }
        Minecraft mc = (Minecraft) (Object) this;
        java.lang.reflect.Field levelField, tickCountField, loadField, pendingField, serverField;
        Object level = null;
        long tickCount = 0L;
        boolean gameLoadFinished = false;
        Object pendingConnection = null;
        Object singleplayerServer = null;
        try {
            levelField = Minecraft.class.getDeclaredField("level");
            levelField.setAccessible(true);
            level = levelField.get(mc);
        } catch (Exception ignored) {}
        try {
            tickCountField = Minecraft.class.getDeclaredField("clientTickCount");
            tickCountField.setAccessible(true);
            tickCount = tickCountField.getLong(mc);
        } catch (Exception ignored) {}
        try {
            loadField = Minecraft.class.getDeclaredField("gameLoadFinished");
            loadField.setAccessible(true);
            gameLoadFinished = loadField.getBoolean(mc);
        } catch (Exception ignored) {}
        try {
            pendingField = Minecraft.class.getDeclaredField("pendingConnection");
            pendingField.setAccessible(true);
            pendingConnection = pendingField.get(mc);
        } catch (Exception ignored) {}
        try {
            serverField = Minecraft.class.getDeclaredField("singleplayerServer");
            serverField.setAccessible(true);
            singleplayerServer = serverField.get(mc);
        } catch (Exception ignored) {}
        String levelStr = (level != null) ? "non-null" : "NULL";
        System.err.println("[dx12-debug] runTick tick=" + tickCount
            + " gameLoadFinished=" + gameLoadFinished
            + " level=" + levelStr
            + " pause=" + mc.isPaused()
            + " pendingConn=" + (pendingConnection != null ? "present" : "null")
            + " singleplayerServer=" + (singleplayerServer != null ? "present" : "null"));
        System.err.flush();
    }
}

