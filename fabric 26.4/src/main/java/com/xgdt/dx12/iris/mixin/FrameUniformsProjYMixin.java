package com.xgdt.dx12.iris.mixin;

import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import com.mojang.renderpearl.api.commands.CommandEncoder;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import net.irisshaders.iris.pipeline.transform.ShaderResourceLayout;
import net.irisshaders.iris.uniforms.buffer.FrameUniforms;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

/**
 * Iris shader packs (and Iris itself) assume OpenGL's bottom-left screen-space
 * conventions: projected NDC y is up and UV = ndc * 0.5 + 0.5 has v=0 at the
 * bottom. D3D12 render targets and gl_FragCoord are top-left oriented, so
 * projection matrices used by shader math/sampling must map view space to the
 * D3D screen convention (projection y negated), and their inverses must undo
 * that negation before mapping back to view space.
 *
 * <p>The matrices used for rasterisation live in the vanilla Projection UBO
 * and are untouched; only Iris' frame uniform block is patched here.
 */
@Mixin(value = FrameUniforms.class, remap = false)
public abstract class FrameUniformsProjYMixin {
    private static final String[] PROJECTIONS = {
        "gbufferProjection",
        "gbufferPreviousProjection",
        "dhProjection",
        "dhPreviousProjection",
        "shadowProjection"
    };
    private static final String[] PROJECTION_INVERSES = {
        "gbufferProjectionInverse",
        "dhProjectionInverse",
        "shadowProjectionInverse",
        "iris_DefaultProjectionMatrixInverse",
        "iris_ShadowProjectionMatrixInverse"
    };

    @Shadow
    @Final
    private ShaderResourceLayout layout;

    @Redirect(
        method = "snapshot",
        at = @At(
            value = "INVOKE",
            target = "Lcom/mojang/renderpearl/api/commands/CommandEncoder;writeToBuffer(Lcom/mojang/renderpearl/api/buffers/GpuBufferSlice;Ljava/nio/ByteBuffer;)V",
            remap = false
        ),
        remap = false
    )
    private void dx12$writeProjectionYPatched(CommandEncoder encoder, GpuBufferSlice slice,
        ByteBuffer data) {
        ByteBuffer source = data.duplicate();
        byte[] bytes = new byte[source.remaining()];
        source.get(bytes);
        ByteBuffer patched = ByteBuffer.wrap(bytes).order(ByteOrder.nativeOrder());
        this.dx12$negateProjectionY(patched);
        encoder.writeToBuffer(slice, patched);
    }

    private void dx12$negateProjectionY(ByteBuffer data) {
        if (this.layout == null) {
            return;
        }
        for (String name : PROJECTIONS) {
            int base = this.dx12$offset(name);
            if (base < 0) {
                continue;
            }
            // Negate row 1 of the column-major projection matrix: S * P.
            for (int col = 0; col < 4; col++) {
                int offset = base + col * 16 + 4;
                data.putFloat(offset, -data.getFloat(offset));
            }
        }
        for (String name : PROJECTION_INVERSES) {
            int base = this.dx12$offset(name);
            if (base < 0) {
                continue;
            }
            // Negate column 1 of the inverse: (S * P)^-1 = P^-1 * S.
            for (int row = 0; row < 4; row++) {
                int offset = base + 16 + row * 4;
                data.putFloat(offset, -data.getFloat(offset));
            }
        }
    }

    private int dx12$offset(String name) {
        ShaderResourceLayout.Uniform uniform = this.layout.uniforms().get(name);
        if (uniform == null) {
            uniform = this.layout.uniforms().get("iris_frameData_" + name);
        }
        return uniform == null ? -1 : uniform.offset();
    }
}
