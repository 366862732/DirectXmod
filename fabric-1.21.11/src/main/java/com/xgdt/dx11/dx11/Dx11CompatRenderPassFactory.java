package com.xgdt.dx11.dx11;

import com.mojang.blaze3d.systems.RenderPass;
import com.mojang.blaze3d.textures.GpuTextureView;
import java.util.function.Supplier;
import org.jspecify.annotations.Nullable;

/**
 * Optional extension implemented by a {@code CommandEncoder} that can open a
 * render pass with more than one color attachment.
 *
 * <p>The vanilla {@code CommandEncoder.createRenderPass} API takes exactly one
 * color view, but a GL framebuffer may select several draw buffers (and
 * shader packs write several G-buffer targets in a single draw). The optional
 * GL compatibility jar detects this interface on the encoder and uses it for
 * such draws; plain D3D11 pipelines keep using the vanilla single-target
 * entry point and never see it.</p>
 */
public interface Dx11CompatRenderPassFactory {
    /**
     * Opens a pass over {@code colorViews}; {@code null} entries are holes in
     * the render-target array (GL_NONE draw buffers). No attachment is
     * cleared; GL clears are separate commands.
     */
    RenderPass createCompatRenderPass(
        Supplier<String> label,
        GpuTextureView[] colorViews,
        @Nullable GpuTextureView depthView);
}
