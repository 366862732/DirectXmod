package com.xgdt.dx11.mixin.immediate;

import com.mojang.blaze3d.font.GlyphBitmap;
import com.mojang.blaze3d.font.GlyphInfo;
import com.mojang.blaze3d.textures.GpuTexture;
import com.xgdt.dx11.perf.immediate.ImmediateFlags;
import net.fabricmc.api.EnvType;
import net.fabricmc.api.Environment;
import net.minecraft.client.gui.font.FontTexture;
import net.minecraft.client.gui.font.glyphs.BakedSheetGlyph;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.ModifyArgs;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import org.spongepowered.asm.mixin.injection.invoke.arg.Args;

/**
 * Font atlas resizing: replaces the hard-coded 256x256 sheet with a larger
 * power of two.
 *
 * <p>High-resolution resource packs can fill a 256x256 sheet with only a
 * handful of glyphs, so a line of text starts dozens of render-type buffers
 * that each hold just a few quads.  A bigger sheet keeps a whole line in one
 * buffer.</p>
 *
 * <p>The size is applied at the two allocation calls in the constructor and
 * the glyph UVs are rescaled to the sheet the texture actually got.  That
 * keeps this mixin out of {@code @ModifyConstant}, which ImmediatelyFast's
 * font-atlas mixin already redirects for the same 256 constants: two constant
 * modifiers on one instruction make Mixin skip one injector, and a skipped
 * handler with the default {@code require = 1} aborts class transformation.
 * When our flag is off the arguments are left exactly as they arrived, so
 * ImmediatelyFast's modified values pass through untouched.</p>
 */
@Environment(EnvType.CLIENT)
@Mixin(FontTexture.class)
public abstract class FontTextureMixin {
    private static final ThreadLocal<GlyphBitmap> DX11$BITMAP = new ThreadLocal<>();

    @Inject(method = "add", at = @At("HEAD"))
    private void dx11$rememberBitmap(
        GlyphInfo info, GlyphBitmap bitmap, CallbackInfoReturnable<BakedSheetGlyph> cir) {
        DX11$BITMAP.set(bitmap);
    }

    @ModifyArgs(
        method = "<init>",
        at = @At(
            value = "INVOKE",
            target = "Lnet/minecraft/client/gui/font/FontTexture$Node;<init>(IIII)V"))
    private void dx11$resizeRootNode(Args args) {
        if (!ImmediateFlags.fontAtlasResizing()) {
            return;
        }
        int size = ImmediateFlags.fontAtlasSize();
        args.set(2, size);
        args.set(3, size);
    }

    @ModifyArgs(
        method = "<init>",
        at = @At(
            value = "INVOKE",
            target = "Lcom/mojang/blaze3d/systems/GpuDevice;createTexture("
                + "Ljava/util/function/Supplier;ILcom/mojang/blaze3d/textures/TextureFormat;"
                + "IIII)Lcom/mojang/blaze3d/textures/GpuTexture;"))
    private void dx11$resizeSheet(Args args) {
        if (!ImmediateFlags.fontAtlasResizing()) {
            return;
        }
        int size = ImmediateFlags.fontAtlasSize();
        args.set(3, size);
        args.set(4, size);
    }

    @ModifyArgs(
        method = "add",
        at = @At(
            value = "INVOKE",
            target = "Lnet/minecraft/client/gui/font/glyphs/BakedSheetGlyph;<init>("
                + "Lcom/mojang/blaze3d/font/GlyphInfo;"
                + "Lnet/minecraft/client/gui/font/GlyphRenderTypes;"
                + "Lcom/mojang/blaze3d/textures/GpuTextureView;"
                + "FFFFFFFF)V"))
    private void dx11$rescaleGlyphUvs(Args args) {
        GlyphBitmap bitmap = DX11$BITMAP.get();
        DX11$BITMAP.remove();
        if (bitmap == null) {
            return;
        }
        GpuTexture texture = ((FontTexture) (Object) this).getTexture();
        if (texture == null) {
            return;
        }
        float u0 = args.get(3);
        float u1 = args.get(4);
        float v0 = args.get(5);
        float v1 = args.get(6);
        float du = u1 - u0;
        float dv = v1 - v0;
        int width = texture.getWidth(0);
        int height = texture.getHeight(0);
        if (du <= 0.0F || dv <= 0.0F || width <= 0 || height <= 0) {
            return;
        }
        // Vanilla, or ImmediatelyFast's constant modifier, divided the pixel
        // coordinates by the sheet size it expected.  The pixel span the glyph
        // occupies recovers that divisor; rescaling to the sheet this texture
        // actually has is a no-op when the two agree.
        float divisorU = (bitmap.getPixelWidth() - 0.02F) / du;
        float divisorV = (bitmap.getPixelHeight() - 0.02F) / dv;
        if (divisorU <= 0.0F || divisorV <= 0.0F) {
            return;
        }
        args.set(3, u0 * divisorU / width);
        args.set(4, u1 * divisorU / width);
        args.set(5, v0 * divisorV / height);
        args.set(6, v1 * divisorV / height);
    }
}
