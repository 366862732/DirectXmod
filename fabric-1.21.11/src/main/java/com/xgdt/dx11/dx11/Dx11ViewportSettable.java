package com.xgdt.dx11.dx11;

/**
 * Optional extension implemented by a D3D11 render pass that can move the
 * native viewport.
 *
 * <p>The GL render path sets the viewport to the full target whenever a render
 * pass is opened, and shader packs then call {@code glViewport} with a scaled
 * or offset rectangle to fill only part of a render target. The optional GL compatibility layer detects this interface
 * and forwards the GL viewport in D3D11's top-left coordinate space.</p>
 */
public interface Dx11ViewportSettable {
    /**
     * Sets the viewport of the underlying native pass.
     *
     * @param x      left edge in D3D11 top-left coordinates
     * @param y      top edge in D3D11 top-left coordinates
     * @param width  viewport width in pixels
     * @param height viewport height in pixels
     */
    void setViewport(int x, int y, int width, int height);
}
