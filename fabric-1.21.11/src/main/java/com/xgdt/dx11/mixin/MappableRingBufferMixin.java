package com.xgdt.dx11.mixin;

import com.xgdt.dx11.config.RingBufferDepth;
import net.fabricmc.api.EnvType;
import net.fabricmc.api.Environment;
import net.minecraft.client.renderer.MappableRingBuffer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.Constant;
import org.spongepowered.asm.mixin.injection.ModifyConstant;

/**
 * Widens vanilla's three-slot {@code MappableRingBuffer} so the render thread
 * can queue one more frame before it has to wait for the oldest slot's fence.
 *
 * <p>The slot count is a hardcoded constant in the constructor (array sizes
 * and the initialisation loop), in {@code rotate} (the modulo) and in
 * {@code close} (the cleanup loop). Replacing those constants keeps every
 * array access in bounds while the ring depth stays configurable through
 * {@link RingBufferDepth}. It changes no visibility or ordering semantics: an
 * older slot is still fenced before reuse, just one frame later.</p>
 */
@Environment(EnvType.CLIENT)
@Mixin(MappableRingBuffer.class)
public class MappableRingBufferMixin {
    @ModifyConstant(method = "<init>", constant = @Constant(intValue = 3))
    private int dx11RingDepthInit(int original) {
        return RingBufferDepth.depth();
    }

    @ModifyConstant(method = "rotate", constant = @Constant(intValue = 3))
    private int dx11RingDepthRotate(int original) {
        return RingBufferDepth.depth();
    }

    @ModifyConstant(method = "close", constant = @Constant(intValue = 3))
    private int dx11RingDepthClose(int original) {
        return RingBufferDepth.depth();
    }
}
