package com.xgdt.dx11.glcompat.backend;

import org.jspecify.annotations.Nullable;

/**
 * A GL framebuffer object backed by up to eight D3D11 render-target views.
 *
 * <p>GL identifies color attachments as {@code GL_COLOR_ATTACHMENT0 + i}; the
 * attachment index is independent of the draw-buffer slot selected by
 * {@code glDrawBuffers}. A draw-buffer slot i maps to whichever attachment it
 * names, which is exactly the RTV-slot layout D3D11 uses. Keeping the two
 * concepts apart is what makes MRT shader packs (and any other mod that writes
 * several color outputs) work: {@code drawBuffers[1] = COLOR_ATTACHMENT2}
 * binds the second RTV slot to attachment 2, not to attachment 1.</p>
 *
 * <p>Framebuffer 0 is not represented here; it maps to the game's main target.
 * Texture/renderbuffer deletions detach attachments so a stale GL name can
 * never be resolved to a closed device texture.</p>
 */
public final class CompatFramebuffer {
    public static final int MAX_COLOR_ATTACHMENTS = 8;
    public static final int GL_NONE = 0;
    public static final int GL_COLOR_ATTACHMENT0 = 0x8CE0;
    public static final int GL_TEXTURE = 0x1702;
    public static final int GL_RENDERBUFFER = 0x8D41;

    public final int id;
    /** Attachment index -> backing texture, or null when empty. */
    public final CompatTexture[] colors = new CompatTexture[MAX_COLOR_ATTACHMENTS];
    /** Attachment index -> GL_TEXTURE / GL_RENDERBUFFER / GL_NONE. */
    public final int[] colorAttachmentTypes = new int[MAX_COLOR_ATTACHMENTS];
    /** Attachment index -> renderbuffer name (0 unless a renderbuffer is attached). */
    public final int[] colorRenderbuffers = new int[MAX_COLOR_ATTACHMENTS];
    public final int[] colorLevels = new int[MAX_COLOR_ATTACHMENTS];
    /**
     * Draw-buffer slot -> GL attachment enum ({@code GL_NONE} or
     * {@code GL_COLOR_ATTACHMENT0 + i}). The GL default for a framebuffer
     * object is attachment 0 in slot 0 and nothing in the remaining slots.
     */
    public final int[] drawBuffers = new int[MAX_COLOR_ATTACHMENTS];
    /** GL_READ_BUFFER selection ({@code GL_COLOR_ATTACHMENT0 + i} or GL_NONE). */
    public int readBuffer = GL_COLOR_ATTACHMENT0;

    public @Nullable CompatTexture depth;
    public int depthAttachmentType = GL_NONE;
    public int depthRenderbuffer;
    public int depthLevel;
    public int width;
    public int height;

    public CompatFramebuffer(int id) {
        this.id = id;
        this.drawBuffers[0] = GL_COLOR_ATTACHMENT0;
    }

    /** Attachment index encoded in a GL color-attachment enum, or -1. */
    public static int attachmentIndex(int attachment) {
        int index = attachment - GL_COLOR_ATTACHMENT0;
        return index >= 0 && index < MAX_COLOR_ATTACHMENTS ? index : -1;
    }

    /** The texture attached at {@code index}, or null. */
    public @Nullable CompatTexture color(int index) {
        return index >= 0 && index < MAX_COLOR_ATTACHMENTS ? this.colors[index] : null;
    }

    /** Detaches one color attachment. */
    public void clearColorAttachment(int index) {
        if (index < 0 || index >= MAX_COLOR_ATTACHMENTS) {
            return;
        }
        this.colors[index] = null;
        this.colorAttachmentTypes[index] = GL_NONE;
        this.colorRenderbuffers[index] = 0;
        this.colorLevels[index] = 0;
    }

    /** Detaches the depth (or depth-stencil) attachment. */
    public void clearDepthAttachment() {
        this.depth = null;
        this.depthAttachmentType = GL_NONE;
        this.depthRenderbuffer = 0;
        this.depthLevel = 0;
    }

    /** Attachment index selected by draw-buffer slot {@code slot}, or -1. */
    public int drawBufferAttachment(int slot) {
        if (slot < 0 || slot >= MAX_COLOR_ATTACHMENTS) {
            return -1;
        }
        return attachmentIndex(this.drawBuffers[slot]);
    }

    /**
     * Highest draw-buffer slot that names a color attachment plus one, i.e.
     * the number of RTV slots the next pass must bind (holes included).
     */
    public int activeDrawBufferCount() {
        int count = 0;
        for (int slot = 0; slot < MAX_COLOR_ATTACHMENTS; ++slot) {
            if (drawBufferAttachment(slot) >= 0) {
                count = slot + 1;
            }
        }
        return count;
    }

    /** The attachment index glReadPixels/glBlitFramebuffer read, or -1. */
    public int readAttachment() {
        return attachmentIndex(this.readBuffer);
    }

    public boolean hasColor() {
        for (CompatTexture texture : this.colors) {
            if (texture != null && texture.hasColor()) {
                return true;
            }
        }
        return false;
    }

    public boolean hasDepth() {
        return this.depth != null && this.depth.hasDepth();
    }

    /** True when the attached depth texture also carries a stencil plane. */
    public boolean hasStencil() {
        return this.depth != null && this.depth.hasDepth() && this.depth.hasStencil();
    }

    /** Detaches every color/depth attachment that refers to {@code texture}. */
    public void detachColor(CompatTexture texture) {
        for (int i = 0; i < MAX_COLOR_ATTACHMENTS; ++i) {
            if (this.colors[i] == texture) {
                clearColorAttachment(i);
            }
        }
        if (this.depth == texture) {
            clearDepthAttachment();
        }
    }

    /** Detaches every attachment that refers to renderbuffer {@code rbId}. */
    public void detachRenderbuffer(int rbId) {
        if (rbId == 0) {
            return;
        }
        for (int i = 0; i < MAX_COLOR_ATTACHMENTS; ++i) {
            if (this.colorRenderbuffers[i] == rbId) {
                clearColorAttachment(i);
            }
        }
        if (this.depthRenderbuffer == rbId) {
            clearDepthAttachment();
        }
    }
}
