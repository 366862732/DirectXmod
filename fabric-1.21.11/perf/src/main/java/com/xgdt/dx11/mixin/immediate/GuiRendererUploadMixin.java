package com.xgdt.dx11.mixin.immediate;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.mojang.blaze3d.buffers.GpuBuffer;
import com.mojang.blaze3d.buffers.GpuBufferSlice;
import com.mojang.blaze3d.systems.CommandEncoder;
import com.xgdt.dx11.perf.immediate.GuiUploadCoalescer;
import net.fabricmc.api.EnvType;
import net.fabricmc.api.Environment;
import net.minecraft.client.gui.render.GuiRenderer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Coalesces {@code GuiRenderer.recordDraws} vertex uploads into one write per
 * contiguous run of a backing buffer when {@code guiOptimization} is enabled.
 *
 * <p>Vanilla maps the ring buffer once per GUI mesh, copies the mesh bytes and
 * closes the view immediately.  On D3D11 each close flushes the mapped staging
 * range to the GPU, so a frame with hundreds of small HUD meshes issues
 * hundreds of mapped writes.  With {@code guiOptimization} on, write-only
 * mappings inside {@code recordDraws} are answered by
 * {@link GuiUploadCoalescer} with a staging-backed no-op view; at RETURN the
 * adjacent staged ranges of each backing {@link GpuBuffer} are packed into one
 * {@code writeToBuffer} call per contiguous run.</p>
 *
 * <p>Only write mappings made inside {@code recordDraws} while the flag is on
 * are intercepted; every other mapping delegates to the original call.  The
 * capture is scoped per render thread and cleared on normal return and if
 * {@code recordDraws} throws.</p>
 */
@Environment(EnvType.CLIENT)
@Mixin(GuiRenderer.class)
public abstract class GuiRendererUploadMixin {
    /** Opens a fresh capture scope for one {@code recordDraws} call. */
    @Inject(method = "recordDraws", at = @At("HEAD"))
    private void dx11$beginGuiUploadCapture(CallbackInfo ci) {
        GuiUploadCoalescer.begin();
    }

    /** Flushes staged uploads and clears the capture before returning. */
    @Inject(method = "recordDraws", at = @At("RETURN"))
    private void dx11$flushGuiUploadCapture(CallbackInfo ci) {
        GuiUploadCoalescer.flush();
    }

    /**
     * {@code recordDraws} is called once from {@code prepare}.  The RETURN
     * injection handles normal completion; this wrapper clears the capture if
     * {@code recordDraws} throws before reaching RETURN.
     */
    @WrapOperation(
        method = "prepare",
        at = @At(
            value = "INVOKE",
            target = "Lnet/minecraft/client/gui/render/GuiRenderer;recordDraws()V"))
    private void dx11$resetGuiUploadCaptureOnThrow(
        GuiRenderer instance, Operation<Void> original) {
        try {
            original.call(instance);
        } finally {
            GuiUploadCoalescer.resetIfActive();
        }
    }

    @WrapOperation(
        method = "recordDraws",
        at = @At(
            value = "INVOKE",
            target = "Lcom/mojang/blaze3d/systems/CommandEncoder;mapBuffer(Lcom/mojang/blaze3d/buffers/GpuBufferSlice;ZZ)Lcom/mojang/blaze3d/buffers/GpuBuffer$MappedView;"))
    private GpuBuffer.MappedView dx11$coalesceGuiUpload(
        CommandEncoder encoder,
        GpuBufferSlice slice,
        boolean read,
        boolean write,
        Operation<GpuBuffer.MappedView> original) {
        GpuBuffer.MappedView staged =
            GuiUploadCoalescer.intercept(encoder, slice, read, write);
        return staged != null ? staged : original.call(encoder, slice, read, write);
    }
}
