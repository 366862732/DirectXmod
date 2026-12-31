package com.xgdt.dx12.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import java.lang.reflect.Field;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Coerce;

/**
 * Keeps Distant Horizons 3.5.0's rendered LOD sections at detail 14 or finer
 * (16,384 blocks / 256-block LOD columns at the coarsest).
 *
 * <p>With Iris's old 16-bit terrain format DH caps renderable detail at data
 * detail 8 (absolute section detail 14), but when the LOD radius grows past
 * 1024 chunks the quad tree root becomes detail 16+. The root is skipped as
 * too coarse, yet its detail-15 children are still treated as loadable parents:
 * their render-data build returns null (detail 9 is not renderable with the old
 * format), so they can never {@code canRender()}. Every detail-14 child then
 * waits forever for that parent and no LOD section is ever enabled (the whole
 * horizon disappears).
 *
 * <p>Without Iris shaders DH uses its Blaze3D indexed format, which has no
 * such limit. At large radii it then renders detail 15+/16+ parent sections:
 * those huge 32-64 km sections have kilometre-wide LOD columns and look like
 * broken giant sheets when viewed from high altitude (and are much coarser than
 * the Iris path for the same distance/quality). Capping both render paths to
 * detail 14 keeps geometry sane and consistent regardless of whether a shader
 * pack is enabled.
 *
 * <p>For sections above detail 14 we make the parent-ready check pass and skip
 * their GPU uploads, so the tree descends directly to detail 14 and renders
 * normally.
 */
@Pseudo
@Mixin(targets = "com.seibel.distanthorizons.core.render.QuadTree.LodQuadTree")
public abstract class DhQuadTreeFixMixin {
    /** SECTION_MINIMUM_DETAIL_LEVEL(6) + MAX_BLOCK_POSITION_SHORT_DETAIL_LEVEL(8). */
    private static final int DX12_MAX_RENDERABLE_ABS_DETAIL = 14;

    private static volatile Field dx12$posField;

    @WrapOperation(
        method = "recursivelyUpdateRenderSectionNode",
        at = @At(value = "INVOKE",
            target = "Lcom/seibel/distanthorizons/core/render/QuadTree/LodRenderSection;canRender()Z"),
        remap = false)
    private boolean dx12$unblockChildrenOfUnrenderableParent(@Coerce Object section,
        Operation<Boolean> original) {
        if (dx12$isTooCoarse(section)) {
            return true;
        }
        return original.call(section);
    }

    @WrapOperation(
        method = "recursivelyUpdateRenderSectionNode",
        at = @At(value = "INVOKE",
            target = "Lcom/seibel/distanthorizons/core/render/QuadTree/LodRenderSection;gpuUploadComplete()Z"),
        remap = false)
    private boolean dx12$skipCoarseSectionUpload(@Coerce Object section,
        Operation<Boolean> original) {
        if (dx12$isTooCoarse(section)) {
            return true;
        }
        return original.call(section);
    }

    private static boolean dx12$isTooCoarse(Object section) {
        if (section == null) {
            return false;
        }
        try {
            Field field = dx12$posField;
            if (field == null) {
                field = section.getClass().getField("pos");
                dx12$posField = field;
            }
            long pos = field.getLong(section);
            int detailLevel = (int) (pos & 0x7FL);
            return detailLevel > DX12_MAX_RENDERABLE_ABS_DETAIL;
        } catch (Throwable ignored) {
            return false;
        }
    }
}
