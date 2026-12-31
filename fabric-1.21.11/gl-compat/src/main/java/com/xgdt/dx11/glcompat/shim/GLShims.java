package com.xgdt.dx11.glcompat.shim;

import com.mojang.blaze3d.textures.TextureFormat;
import com.xgdt.dx11.glcompat.backend.CompatBuffer;
import com.xgdt.dx11.glcompat.backend.CompatFramebuffer;
import com.xgdt.dx11.glcompat.backend.CompatProgram;
import com.xgdt.dx11.glcompat.backend.CompatRenderbuffer;
import com.xgdt.dx11.glcompat.backend.CompatTexture;
import com.xgdt.dx11.glcompat.backend.CompatVertexArray;
import com.xgdt.dx11.glcompat.backend.GLFormatMap;
import com.xgdt.dx11.dx11.GlCompatService;
import com.xgdt.dx11.glcompat.GlCompatLog;
import com.xgdt.dx11.glcompat.backend.GlEmulation;
import com.xgdt.dx11.glcompat.state.GLError;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.DoubleBuffer;
import java.nio.FloatBuffer;
import java.nio.IntBuffer;
import java.nio.LongBuffer;
import java.nio.ShortBuffer;
import java.nio.charset.StandardCharsets;
import org.jspecify.annotations.Nullable;
import org.lwjgl.PointerBuffer;
import org.lwjgl.opengl.GLCapabilities;
import org.lwjgl.opengl.GLDebugMessageCallback;
import org.lwjgl.opengl.GLDebugMessageCallbackI;
import org.lwjgl.system.FunctionProvider;
import org.lwjgl.system.MemoryUtil;

/**
 * Typed GL shims with real D3D11 emulation. The call-site rewriter targets
 * this class only for methods that exist here with an identical descriptor
 * (checked at install time by reflection); every other GL call lands in the
 * generated fallback shims.
 *
 * <p>Each method mirrors the LWJGL signature exactly. Queries that do not map
 * onto the emulated state pop the GL error queue so callers probing optional
 * features degrade instead of crashing.</p>
 */
public final class GLShims {
    private GLShims() {
    }

    // ---- GL class ---------------------------------------------------------

    public static GLCapabilities getCapabilities() {
        return GLCapabilitiesProvider.capabilities();
    }

    public static GLCapabilities createCapabilities() {
        return GLCapabilitiesProvider.capabilities();
    }

    /**
     * Synthesis provider for callers that resolve extension entry points
     * manually ({@code GL.getFunctionProvider().getFunctionAddress(name)}).
     * There is no OpenGL driver, so GL entry points resolve to NULL:
     * consumers see the extension as unavailable (or, when a typed version is
     * advertised, use the rewritten core path) instead of dereferencing a
     * null provider. WGL names resolve from the system opengl32 library on
     * Windows so LWJGL's WGL helper can initialize without a GL context.
     */
    public static FunctionProvider getFunctionProvider() {
        return GLCapabilitiesProvider.functionProvider();
    }

    public static void setCapabilities(GLCapabilities capabilities) {
        GLCapabilitiesProvider.setCapabilities(capabilities);
    }

    /**
     * LWJGL's debug-callback helper needs a live GL context and native
     * function pointers; the D3D11 path has neither and advertises no debug
     * output extensions, so the helper's baseline answer is null.
     */
    public static org.lwjgl.system.Callback setupDebugMessageCallback() {
        return null;
    }

    public static org.lwjgl.system.Callback setupDebugMessageCallback(java.io.PrintStream stream) {
        return null;
    }

    public static void destroy() {
        GlEmulation.get().closePass();
    }

    // ---- WGL ---------------------------------------------------------------

    /**
     * WGL is the platform context API, not a rendering entry point: the D3D11
     * backend owns no WGL context, so context queries report none and context
     * selection is accepted as a no-op (matching the GLFW shim).
     */
    public static long wglGetCurrentContext() {
        return 0L;
    }

    public static long wglGetCurrentDC() {
        return 0L;
    }

    public static boolean wglMakeCurrent(long hdc, long hglrc) {
        return true;
    }

    public static long wglGetProcAddress(CharSequence name) {
        return 0L;
    }

    public static long wglGetProcAddress(ByteBuffer name) {
        return 0L;
    }

    // ---- errors and strings -----------------------------------------------

    public static int glGetError() {
        return GlEmulation.get().glError();
    }

    public static String glGetString(int pname) {
        return GlEmulation.get().glString(pname);
    }

    public static String glGetStringi(int pname, int index) {
        return GlEmulation.get().glStringi(index);
    }

    public static void glFlush() {
        GlEmulation.get().closePass();
    }

    public static void glFinish() {
        // All compat operations already execute synchronously on the
        // immediate context; nothing to wait for.
        GlEmulation.get().closePass();
    }

    // ---- fixed function ---------------------------------------------------

    public static void glEnable(int cap) {
        GlEmulation.get().enable(cap);
    }

    public static void glDisable(int cap) {
        GlEmulation.get().disable(cap);
    }

    public static void glBlendColor(float red, float green, float blue, float alpha) {
        GlEmulation.get().blendColor(red, green, blue, alpha);
    }

    public static void glBlendFunc(int sfactor, int dfactor) {
        GlEmulation.get().blendFuncSeparate(sfactor, dfactor, sfactor, dfactor);
    }

    public static void glBlendFuncSeparate(int srcColor, int dstColor, int srcAlpha, int dstAlpha) {
        GlEmulation.get().blendFuncSeparate(srcColor, dstColor, srcAlpha, dstAlpha);
    }

    public static void glBlendEquation(int mode) {
        GlEmulation.get().blendEquation(mode);
    }

    public static void glDepthFunc(int func) {
        GlEmulation.get().depthFunc(func);
    }

    public static void glDepthMask(boolean flag) {
        GlEmulation.get().depthMask(flag);
    }

    public static void glDepthRange(double nearVal, double farVal) {
        // The device has no per-pass viewport; the near/far split is implicit.
    }

    public static void glColorMask(boolean red, boolean green, boolean blue, boolean alpha) {
        GlEmulation.get().colorMask(red, green, blue, alpha);
    }

    public static void glColorMaski(int buf, boolean red, boolean green, boolean blue, boolean alpha) {
        GlEmulation.get().colorMaski(buf, red, green, blue, alpha);
    }

    public static void glEnablei(int target, int index) {
        GlEmulation.get().enableIndexed(target, index);
    }

    public static void glDisablei(int target, int index) {
        GlEmulation.get().disableIndexed(target, index);
    }

    public static boolean glIsEnabledi(int target, int index) {
        return GlEmulation.get().isEnabledIndexed(target, index);
    }

    public static void glBlendFunci(int buf, int src, int dst) {
        GlEmulation.get().blendFunci(buf, src, dst);
    }

    public static void glBlendFunciARB(int buf, int src, int dst) {
        GlEmulation.get().blendFunci(buf, src, dst);
    }

    public static void glBlendFuncSeparatei(
        int buf, int srcColor, int dstColor, int srcAlpha, int dstAlpha) {
        GlEmulation.get().blendFuncSeparatei(buf, srcColor, dstColor, srcAlpha, dstAlpha);
    }

    public static void glBlendFuncSeparateiARB(
        int buf, int srcColor, int dstColor, int srcAlpha, int dstAlpha) {
        GlEmulation.get().blendFuncSeparatei(buf, srcColor, dstColor, srcAlpha, dstAlpha);
    }

    public static void glBlendEquationi(int buf, int mode) {
        GlEmulation.get().blendEquationi(buf, mode);
    }

    public static void glBlendEquationiARB(int buf, int mode) {
        GlEmulation.get().blendEquationi(buf, mode);
    }

    public static void glBlendEquationSeparatei(int buf, int modeRGB, int modeAlpha) {
        GlEmulation.get().blendEquationSeparatei(buf, modeRGB, modeAlpha);
    }

    public static void glBlendEquationSeparateiARB(int buf, int modeRGB, int modeAlpha) {
        GlEmulation.get().blendEquationSeparatei(buf, modeRGB, modeAlpha);
    }

    public static void glCullFace(int mode) {
        GlEmulation.get().cullFace(mode);
    }

    public static void glFrontFace(int mode) {
        GlEmulation.get().frontFace(mode);
    }

    public static void glPolygonMode(int face, int mode) {
        GlEmulation.get().polygonMode(face, mode);
    }

    public static void glPolygonOffset(float factor, float units) {
        GlEmulation.get().polygonOffset(factor, units);
    }

    public static void glLogicOp(int opcode) {
        GlEmulation.get().logicOp(opcode);
    }

    public static void glLineWidth(float width) {
        // D3D11 lines are always 1px.
    }

    public static void glViewport(int x, int y, int width, int height) {
        GlEmulation.get().setViewportFromGl(x, y, width, height);
    }

    public static void glScissor(int x, int y, int width, int height) {
        GlEmulation emulation = GlEmulation.get();
        emulation.scissor[0] = x;
        emulation.scissor[1] = y;
        emulation.scissor[2] = width;
        emulation.scissor[3] = height;
    }

    public static void glClearColor(float red, float green, float blue, float alpha) {
        GlEmulation emulation = GlEmulation.get();
        emulation.clearColor[0] = red;
        emulation.clearColor[1] = green;
        emulation.clearColor[2] = blue;
        emulation.clearColor[3] = alpha;
    }

    public static void glClearDepth(double depth) {
        GlEmulation.get().clearDepth = depth;
    }

    public static void glClearDepthf(float depth) {
        GlEmulation.get().clearDepth = depth;
    }

    public static void glClearStencil(int stencil) {
        GlEmulation.get().clearStencil(stencil);
    }

    public static void glClear(int mask) {
        GlEmulation.get().clear(mask);
    }

    public static void glPixelStorei(int pname, int param) {
        GlEmulation emulation = GlEmulation.get();
        switch (pname) {
            case GlEmulation.GL_UNPACK_ALIGNMENT -> emulation.unpackAlignment = param;
            case GlEmulation.GL_UNPACK_ROW_LENGTH -> emulation.unpackRowLength = param;
            case GlEmulation.GL_UNPACK_SKIP_PIXELS -> emulation.unpackSkipPixels = param;
            case GlEmulation.GL_UNPACK_SKIP_ROWS -> emulation.unpackSkipRows = param;
            case GlEmulation.GL_UNPACK_SKIP_IMAGES -> emulation.unpackSkipImages = param;
            case GlEmulation.GL_UNPACK_IMAGE_HEIGHT -> emulation.unpackImageHeight = param;
            case GlEmulation.GL_PACK_ALIGNMENT -> emulation.packAlignment = param;
            default -> {
            }
        }
    }

    public static void glPixelStoref(int pname, float param) {
        glPixelStorei(pname, Math.round(param));
    }

    public static void glStencilFunc(int func, int ref, int mask) {
        GlEmulation.get().stencilFunc(func, ref, mask);
    }

    public static void glStencilFuncSeparate(int face, int func, int ref, int mask) {
        GlEmulation.get().stencilFuncSeparate(face, func, ref, mask);
    }

    public static void glStencilOp(int sfail, int dpfail, int dppass) {
        GlEmulation.get().stencilOp(sfail, dpfail, dppass);
    }

    public static void glStencilOpSeparate(int face, int sfail, int dpfail, int dppass) {
        GlEmulation.get().stencilOpSeparate(face, sfail, dpfail, dppass);
    }

    public static void glStencilMask(int mask) {
        GlEmulation.get().stencilMask(mask);
    }

    public static void glStencilMaskSeparate(int face, int mask) {
        GlEmulation.get().stencilMaskSeparate(face, mask);
    }

    // ---- queries ----------------------------------------------------------

    // GL 1.5 query objects.  The emulation keeps the GL name table and drives
    // real D3D11 occlusion queries, so visibility tests report the sample count
    // the GPU actually produced instead of a constant zero.

    public static void glGenQueries(IntBuffer queries) {
        if (queries == null || !queries.hasRemaining()) {
            return;
        }
        int count = queries.remaining();
        int[] ids = new int[count];
        GlEmulation.get().genQueries(count, ids, 0);
        queries.duplicate().put(ids);
    }

    public static int glGenQueries() {
        int[] id = new int[1];
        GlEmulation.get().genQueries(1, id, 0);
        return id[0];
    }

    public static void glGenQueries(int[] queries) {
        if (queries != null && queries.length > 0) {
            GlEmulation.get().genQueries(queries.length, queries, 0);
        }
    }

    public static void glDeleteQueries(IntBuffer queries) {
        if (queries == null || !queries.hasRemaining()) {
            return;
        }
        int count = queries.remaining();
        int[] ids = new int[count];
        queries.duplicate().get(ids);
        GlEmulation.get().deleteQueries(ids, count, 0);
    }

    public static void glDeleteQueries(int id) {
        GlEmulation.get().deleteQuery(id);
    }

    public static void glDeleteQueries(int[] queries) {
        if (queries != null && queries.length > 0) {
            GlEmulation.get().deleteQueries(queries, queries.length, 0);
        }
    }

    public static boolean glIsQuery(int id) {
        return GlEmulation.get().isQuery(id);
    }

    public static void glBeginQuery(int target, int id) {
        GlEmulation.get().beginQuery(target, id);
    }

    public static void glEndQuery(int target) {
        GlEmulation.get().endQuery(target);
    }

    public static int glGetQueryi(int target, int pname) {
        return GlEmulation.get().getQueryiv(target, pname);
    }

    public static void glGetQueryiv(int target, int pname, IntBuffer params) {
        if (params != null && params.hasRemaining()) {
            params.duplicate().put(GlEmulation.get().getQueryiv(target, pname));
        }
    }

    public static void glGetQueryiv(int target, int pname, int[] params) {
        if (params != null && params.length > 0) {
            params[0] = GlEmulation.get().getQueryiv(target, pname);
        }
    }

    public static int glGetQueryObjecti(int id, int pname) {
        return GlEmulation.get().getQueryObjecti(id, pname);
    }

    public static int glGetQueryObjectui(int id, int pname) {
        return GlEmulation.get().getQueryObjecti(id, pname);
    }

    public static void glGetQueryObjectiv(int id, int pname, IntBuffer params) {
        if (params != null && params.hasRemaining()) {
            params.duplicate().put(GlEmulation.get().getQueryObjecti(id, pname));
        }
    }

    public static void glGetQueryObjectiv(int id, int pname, int[] params) {
        if (params != null && params.length > 0) {
            params[0] = GlEmulation.get().getQueryObjecti(id, pname);
        }
    }

    public static void glGetQueryObjectuiv(int id, int pname, IntBuffer params) {
        glGetQueryObjectiv(id, pname, params);
    }

    public static void glGetQueryObjectuiv(int id, int pname, int[] params) {
        glGetQueryObjectiv(id, pname, params);
    }

    public static long glGetQueryObjecti64(int id, int pname) {
        return GlEmulation.get().getQueryObjecti64(id, pname);
    }

    public static long glGetQueryObjectui64(int id, int pname) {
        return GlEmulation.get().getQueryObjecti64(id, pname);
    }

    public static void glGetQueryObjecti64v(int id, int pname, LongBuffer params) {
        if (params != null && params.hasRemaining()) {
            params.duplicate().put(GlEmulation.get().getQueryObjecti64(id, pname));
        }
    }

    public static void glGetQueryObjecti64v(int id, int pname, long[] params) {
        if (params != null && params.length > 0) {
            params[0] = GlEmulation.get().getQueryObjecti64(id, pname);
        }
    }

    public static void glGetQueryObjectui64v(int id, int pname, LongBuffer params) {
        glGetQueryObjecti64v(id, pname, params);
    }

    public static void glGetQueryObjectui64v(int id, int pname, long[] params) {
        glGetQueryObjecti64v(id, pname, params);
    }

    public static void glQueryCounter(int id, int target) {
        // GL_TIMESTAMP counters need a native timestamp query per name; no
        // shipped mod depends on them, and reporting a constant is honest
        // enough for profiling UIs that only display the value.
        GlCompatLog.warnOnce(
            "query-counter", "glQueryCounter is not emulated; timestamps report 0");
    }

    public static void glGetIntegerv(int pname, IntBuffer params) {
        if (params == null || params.remaining() < 1) {
            return;
        }
        int[] out = new int[params.remaining()];
        GlEmulation.get().getIntegerVector(pname, out, 0);
        params.duplicate().put(out);
        // duplicate() shares content; put wrote through. Position untouched.
    }

    public static void glGetIntegerv(int pname, int[] params) {
        if (params != null && params.length > 0) {
            GlEmulation.get().getIntegerVector(pname, params, 0);
        }
    }

    public static int glGetInteger(int pname) {
        return GlEmulation.get().getInteger(pname);
    }

    public static void glGetFloatv(int pname, FloatBuffer params) {
        if (params == null || !params.hasRemaining()) {
            return;
        }
        int count = params.remaining();
        float[] out = new float[count];
        GlEmulation.get().getFloatVector(pname, out, 0);
        FloatBuffer target = params.duplicate();
        for (int i = 0; i < count && target.hasRemaining(); ++i) {
            target.put(out[i]);
        }
    }

    public static void glGetFloatv(int pname, float[] params) {
        if (params != null && params.length > 0) {
            GlEmulation.get().getFloatVector(pname, params, 0);
        }
    }

    public static float glGetFloat(int pname) {
        return GlEmulation.get().getFloat(pname);
    }

    public static void glGetBooleanv(int pname, ByteBuffer params) {
        if (params == null || !params.hasRemaining()) {
            return;
        }
        int count = params.remaining();
        byte[] out = new byte[count];
        GlEmulation.get().getBooleanVector(pname, out, 0);
        ByteBuffer target = params.duplicate();
        target.put(out, 0, Math.min(count, target.remaining()));
    }

    public static boolean glGetBoolean(int pname) {
        return GlEmulation.get().getBoolean(pname);
    }

    public static void glGetDoublev(int pname, DoubleBuffer params) {
        if (params == null || !params.hasRemaining()) {
            return;
        }
        int count = params.remaining();
        double[] out = new double[count];
        GlEmulation.get().getDoubleVector(pname, out, 0);
        DoubleBuffer target = params.duplicate();
        for (int i = 0; i < count && target.hasRemaining(); ++i) {
            target.put(out[i]);
        }
    }

    public static void glGetDoublev(int pname, double[] params) {
        if (params != null && params.length > 0) {
            GlEmulation.get().getDoubleVector(pname, params, 0);
        }
    }

    public static long glGetPointer(int pname) {
        return GlEmulation.get().getPointer(pname);
    }

    public static void glGetPointerv(int pname, PointerBuffer params) {
        if (params == null || !params.hasRemaining()) {
            return;
        }
        params.duplicate().put(GlEmulation.get().getPointer(pname));
    }

    public static int glGetIntegeri(int target, int index) {
        return GlEmulation.get().getIntegeri(target, index);
    }

    public static void glGetIntegeri_v(int target, int index, IntBuffer data) {
        if (data != null && data.hasRemaining()) {
            data.duplicate().put(GlEmulation.get().getIntegeri(target, index));
        }
    }

    public static void glGetIntegeri_v(int target, int index, int[] data) {
        if (data != null && data.length > 0) {
            data[0] = GlEmulation.get().getIntegeri(target, index);
        }
    }

    public static long glGetInteger64i(int target, int index) {
        return GlEmulation.get().getInteger64i(target, index);
    }

    public static void glGetInteger64i_v(int target, int index, LongBuffer data) {
        if (data != null && data.hasRemaining()) {
            data.duplicate().put(GlEmulation.get().getInteger64i(target, index));
        }
    }

    public static void glGetInteger64i_v(int target, int index, long[] data) {
        if (data != null && data.length > 0) {
            data[0] = GlEmulation.get().getInteger64i(target, index);
        }
    }

    public static long glGetInteger64(int pname) {
        return GlEmulation.get().getInteger(pname) & 0xFFFFFFFFL;
    }

    public static void glGetInteger64v(int pname, LongBuffer data) {
        if (data != null && data.hasRemaining()) {
            data.duplicate().put(glGetInteger64(pname));
        }
    }

    public static void glGetInteger64v(int pname, long[] data) {
        if (data != null && data.length > 0) {
            data[0] = glGetInteger64(pname);
        }
    }

    public static int glGetVertexAttribi(int index, int pname) {
        return GlEmulation.get().getVertexAttribi(index, pname);
    }

    public static void glGetVertexAttribiv(int index, int pname, IntBuffer params) {
        if (params != null && params.hasRemaining()) {
            params.duplicate().put(GlEmulation.get().getVertexAttribi(index, pname));
        }
    }

    public static void glGetVertexAttribiv(int index, int pname, int[] params) {
        if (params != null && params.length > 0) {
            params[0] = GlEmulation.get().getVertexAttribi(index, pname);
        }
    }

    public static long glGetVertexAttribLi64(int index, int pname) {
        return GlEmulation.get().getVertexAttribInteger64(index, pname);
    }

    public static void glGetVertexAttribLi64v(int index, int pname, LongBuffer params) {
        if (params != null && params.hasRemaining()) {
            params.duplicate().put(GlEmulation.get().getVertexAttribInteger64(index, pname));
        }
    }

    public static void glGetVertexAttribLi64v(int index, int pname, long[] params) {
        if (params != null && params.length > 0) {
            params[0] = GlEmulation.get().getVertexAttribInteger64(index, pname);
        }
    }

    public static long glGetVertexAttribLui64(int index, int pname) {
        return GlEmulation.get().getVertexAttribInteger64(index, pname);
    }

    public static void glGetVertexAttribLui64v(int index, int pname, LongBuffer params) {
        glGetVertexAttribLi64v(index, pname, params);
    }

    public static void glGetVertexAttribLui64v(int index, int pname, long[] params) {
        glGetVertexAttribLi64v(index, pname, params);
    }

    public static void glGetVertexAttribIiv(int index, int pname, IntBuffer params) {
        glGetVertexAttribiv(index, pname, params);
    }

    public static void glGetVertexAttribIiv(int index, int pname, int[] params) {
        glGetVertexAttribiv(index, pname, params);
    }

    public static void glGetVertexAttribIuiv(int index, int pname, IntBuffer params) {
        glGetVertexAttribiv(index, pname, params);
    }

    public static void glGetVertexAttribIuiv(int index, int pname, int[] params) {
        glGetVertexAttribiv(index, pname, params);
    }

    public static float glGetFloati(int target, int index) {
        return GlEmulation.get().getFloati(target, index);
    }

    public static void glGetFloati_v(int target, int index, float[] data) {
        if (data != null && data.length > 0) {
            GlEmulation.get().getFloatiVector(target, index, data, 0);
        }
    }

    public static void glGetFloati_v(int target, int index, FloatBuffer data) {
        if (data == null || !data.hasRemaining()) {
            return;
        }
        int count = data.remaining();
        float[] values = new float[count];
        GlEmulation.get().getFloatiVector(target, index, values, 0);
        FloatBuffer destination = data.duplicate();
        for (int i = 0; i < count && destination.hasRemaining(); ++i) {
            destination.put(values[i]);
        }
    }

    public static void glViewportIndexedf(int index, float x, float y, float width, float height) {
        GlEmulation.get().viewportIndexed(index, x, y, width, height);
    }

    public static void glViewportIndexedfv(int index, float[] v) {
        if (v != null && v.length >= 4) {
            glViewportIndexedf(index, v[0], v[1], v[2], v[3]);
        }
    }

    public static void glViewportIndexedfv(int index, FloatBuffer v) {
        if (v != null && v.remaining() >= 4) {
            FloatBuffer source = v.duplicate();
            glViewportIndexedf(index, source.get(), source.get(), source.get(), source.get());
        }
    }

    public static void glBlendEquationSeparate(int modeRGB, int modeAlpha) {
        GlEmulation.get().blendEquationSeparate(modeRGB, modeAlpha);
    }

    public static boolean glIsEnabled(int cap) {
        GlEmulation emulation = GlEmulation.get();
        return switch (cap) {
            case GlEmulation.GL_BLEND_CAP -> emulation.blendEnabled;
            case GlEmulation.GL_DEPTH_TEST_CAP -> emulation.depthEnabled;
            case GlEmulation.GL_CULL_FACE_CAP -> emulation.cullEnabled;
            case GlEmulation.GL_SCISSOR_TEST_CAP -> emulation.scissorEnabled;
            case GlEmulation.GL_STENCIL_TEST_CAP -> emulation.stencilEnabled;
            default -> false;
        };
    }

    // ---- textures ---------------------------------------------------------

    public static int glGenTextures() {
        return GlEmulation.get().genTexture();
    }

    public static void glGenTextures(IntBuffer textures) {
        if (textures == null) {
            return;
        }
        IntBuffer target = textures.duplicate();
        while (target.hasRemaining()) {
            target.put(GlEmulation.get().genTexture());
        }
    }

    public static void glGenTextures(int[] textures) {
        if (textures != null && textures.length > 0) {
            GlEmulation.get().genTextures(textures.length, textures, 0);
        }
    }

    public static void glDeleteTextures(int texture) {
        GlEmulation.get().deleteTexture(texture);
    }

    public static void glDeleteTextures(IntBuffer textures) {
        if (textures == null) {
            return;
        }
        IntBuffer target = textures.duplicate();
        while (target.hasRemaining()) {
            GlEmulation.get().deleteTexture(target.get());
        }
    }

    public static void glDeleteTextures(int[] textures) {
        if (textures != null) {
            for (int texture : textures) {
                GlEmulation.get().deleteTexture(texture);
            }
        }
    }

    public static boolean glIsTexture(int texture) {
        return GlEmulation.get().isTexture(texture);
    }

    public static void glActiveTexture(int texture) {
        GlEmulation.get().activeTexture(texture);
    }

    public static void glBindTexture(int target, int texture) {
        GlEmulation.get().bindTexture(target, texture);
    }

    public static void glBindTextureUnit(int unit, int texture) {
        GlEmulation.get().bindTextureUnitDSA(unit, texture);
    }

    public static void glTexBuffer(int target, int internalformat, int buffer) {
        GlEmulation.get().texBuffer(target, internalformat, buffer);
    }

    public static void glTexBufferRange(
        int target, int internalformat, int buffer, long offset, long size) {
        GlEmulation.get().texBufferRange(target, internalformat, buffer, offset, size);
    }

    public static void glTextureBuffer(int texture, int internalformat, int buffer) {
        GlEmulation.get().textureBuffer(texture, internalformat, buffer);
    }

    public static void glTextureBufferRange(
        int texture, int internalformat, int buffer, long offset, long size) {
        GlEmulation.get().textureBufferRange(texture, internalformat, buffer, offset, size);
    }

    public static void glTexParameteri(int target, int pname, int param) {
        GlEmulation.get().texParameter(target, pname, param);
    }

    public static void glTexParameterf(int target, int pname, float param) {
        GlEmulation.get().texParameter(target, pname, param);
    }

    private static boolean isSwizzlePname(int pname) {
        return pname >= GlEmulation.GL_TEXTURE_SWIZZLE_R
            && pname <= GlEmulation.GL_TEXTURE_SWIZZLE_RGBA;
    }

    public static void glTexParameteriv(int target, int pname, IntBuffer params) {
        if (params == null || !params.hasRemaining()) {
            return;
        }
        if (pname == GlEmulation.GL_TEXTURE_BORDER_COLOR) {
            int count = Math.min(4, params.remaining());
            int[] values = new int[count];
            IntBuffer source = params.duplicate();
            for (int i = 0; i < count; ++i) {
                values[i] = source.get();
            }
            GlEmulation.get().texParameterIntArray(target, pname, values, 0, count);
            return;
        }
        if (isSwizzlePname(pname)) {
            int need = pname == GlEmulation.GL_TEXTURE_SWIZZLE_RGBA ? 4 : 1;
            int count = Math.min(need, params.remaining());
            int[] values = new int[count];
            IntBuffer source = params.duplicate();
            for (int i = 0; i < count; ++i) {
                values[i] = source.get();
            }
            GlEmulation.get().texParameterSwizzle(target, pname, values, 0, count);
            return;
        }
        GlEmulation.get().texParameter(target, pname, params.get(params.position()));
    }

    public static void glTexParameteriv(int target, int pname, int[] params) {
        if (params == null || params.length == 0) {
            return;
        }
        if (pname == GlEmulation.GL_TEXTURE_BORDER_COLOR) {
            GlEmulation.get().texParameterIntArray(
                target, pname, params, 0, Math.min(4, params.length));
            return;
        }
        if (isSwizzlePname(pname)) {
            GlEmulation.get().texParameterSwizzle(target, pname, params, 0, params.length);
            return;
        }
        GlEmulation.get().texParameter(target, pname, params[0]);
    }

    public static void glGetTexParameteriv(int target, int pname, IntBuffer params) {
        if (params == null || !params.hasRemaining()) {
            return;
        }
        int need = pname == GlEmulation.GL_TEXTURE_SWIZZLE_RGBA
            || pname == GlEmulation.GL_TEXTURE_BORDER_COLOR ? 4 : 1;
        int[] values = new int[4];
        GlEmulation.get().getTexParameteriv(target, pname, values, 0);
        IntBuffer destination = params.duplicate();
        for (int i = 0; i < need && destination.hasRemaining(); ++i) {
            destination.put(values[i]);
        }
    }

    public static void glGetTexParameteriv(int target, int pname, int[] params) {
        if (params == null) {
            return;
        }
        int need = pname == GlEmulation.GL_TEXTURE_SWIZZLE_RGBA
            || pname == GlEmulation.GL_TEXTURE_BORDER_COLOR ? 4 : 1;
        if (params.length < need) {
            return;
        }
        int[] values = new int[4];
        GlEmulation.get().getTexParameteriv(target, pname, values, 0);
        System.arraycopy(values, 0, params, 0, need);
    }

    public static void glTexParameterfv(int target, int pname, FloatBuffer params) {
        if (params == null || !params.hasRemaining()) {
            return;
        }
        if (pname == GlEmulation.GL_TEXTURE_BORDER_COLOR) {
            int count = Math.min(4, params.remaining());
            float[] values = new float[count];
            FloatBuffer source = params.duplicate();
            for (int i = 0; i < count; ++i) {
                values[i] = source.get();
            }
            GlEmulation.get().texParameterFloatArray(target, pname, values, 0, count);
            return;
        }
        GlEmulation.get().texParameter(target, pname, params.get(params.position()));
    }

    public static void glTexParameterfv(int target, int pname, float[] params) {
        if (params == null || params.length == 0) {
            return;
        }
        if (pname == GlEmulation.GL_TEXTURE_BORDER_COLOR) {
            GlEmulation.get().texParameterFloatArray(
                target, pname, params, 0, Math.min(4, params.length));
            return;
        }
        GlEmulation.get().texParameter(target, pname, params[0]);
    }

    public static void glTexImage2D(
        int target, int level, int internalformat, int width, int height,
        int border, int format, int type, ByteBuffer pixels) {
        GlEmulation.get().texImage2D(
            target, level, internalformat, width, height, border, format, type, pixels);
    }

    public static void glTexImage2D(
        int target, int level, int internalformat, int width, int height,
        int border, int format, int type, long pixels) {
        ByteBuffer data = pointerBuffer(pixels, textureUploadSize(width, height, format, type));
        GlEmulation.get().texImage2D(
            target, level, internalformat, width, height, border, format, type, data);
    }

    public static void glTexImage2D(
        int target, int level, int internalformat, int width, int height,
        int border, int format, int type, FloatBuffer pixels) {
        GlEmulation.get().texImage2D(
            target, level, internalformat, width, height, border, format, type,
            floatBytes(pixels));
    }

    public static void glTexImage2D(
        int target, int level, int internalformat, int width, int height,
        int border, int format, int type, int[] pixels) {
        GlEmulation.get().texImage2D(
            target, level, internalformat, width, height, border, format, type,
            intBytes(pixels));
    }

    public static void glTexImage2D(
        int target, int level, int internalformat, int width, int height,
        int border, int format, int type, java.nio.ShortBuffer pixels) {
        GlEmulation.get().texImage2D(
            target, level, internalformat, width, height, border, format, type,
            shortBytes(pixels));
    }

    public static void glTexSubImage2D(
        int target, int level, int xoffset, int yoffset, int width, int height,
        int format, int type, ByteBuffer pixels) {
        GlEmulation.get().texSubImage2D(
            target, level, xoffset, yoffset, width, height, format, type, pixels);
    }

    public static void glTexSubImage2D(
        int target, int level, int xoffset, int yoffset, int width, int height,
        int format, int type, long pixels) {
        ByteBuffer data = pointerBuffer(pixels, textureUploadSize(width, height, format, type));
        GlEmulation.get().texSubImage2D(
            target, level, xoffset, yoffset, width, height, format, type, data);
    }

    public static void glTexSubImage2D(
        int target, int level, int xoffset, int yoffset, int width, int height,
        int format, int type, FloatBuffer pixels) {
        GlEmulation.get().texSubImage2D(
            target, level, xoffset, yoffset, width, height, format, type, floatBytes(pixels));
    }

    public static void glTexSubImage2D(
        int target, int level, int xoffset, int yoffset, int width, int height,
        int format, int type, int[] pixels) {
        GlEmulation.get().texSubImage2D(
            target, level, xoffset, yoffset, width, height, format, type, intBytes(pixels));
    }

    public static void glTexSubImage2D(
        int target, int level, int xoffset, int yoffset, int width, int height,
        int format, int type, java.nio.ShortBuffer pixels) {
        GlEmulation.get().texSubImage2D(
            target, level, xoffset, yoffset, width, height, format, type, shortBytes(pixels));
    }

    public static void glTexImage3D(
        int target, int level, int internalformat, int width, int height, int depth,
        int border, int format, int type, ByteBuffer pixels) {
        GlEmulation.get().texImage3D(
            target, level, internalformat, width, height, depth, border, format, type, pixels);
    }

    public static void glTexImage3D(
        int target, int level, int internalformat, int width, int height, int depth,
        int border, int format, int type, long pixels) {
        ByteBuffer data = pointerBuffer(
            pixels, textureUploadSize3D(width, height, depth, format, type));
        GlEmulation.get().texImage3D(
            target, level, internalformat, width, height, depth, border, format, type, data);
    }

    public static void glTexImage3D(
        int target, int level, int internalformat, int width, int height, int depth,
        int border, int format, int type, FloatBuffer pixels) {
        GlEmulation.get().texImage3D(
            target, level, internalformat, width, height, depth, border, format, type,
            floatBytes(pixels));
    }

    public static void glTexImage3D(
        int target, int level, int internalformat, int width, int height, int depth,
        int border, int format, int type, int[] pixels) {
        GlEmulation.get().texImage3D(
            target, level, internalformat, width, height, depth, border, format, type,
            intBytes(pixels));
    }

    public static void glTexImage3D(
        int target, int level, int internalformat, int width, int height, int depth,
        int border, int format, int type, java.nio.ShortBuffer pixels) {
        GlEmulation.get().texImage3D(
            target, level, internalformat, width, height, depth, border, format, type,
            shortBytes(pixels));
    }

    public static void glTexSubImage3D(
        int target, int level, int xoffset, int yoffset, int zoffset,
        int width, int height, int depth, int format, int type, ByteBuffer pixels) {
        GlEmulation.get().texSubImage3D(
            target, level, xoffset, yoffset, zoffset, width, height, depth,
            format, type, pixels);
    }

    public static void glTexSubImage3D(
        int target, int level, int xoffset, int yoffset, int zoffset,
        int width, int height, int depth, int format, int type, long pixels) {
        ByteBuffer data = pointerBuffer(
            pixels, textureUploadSize3D(width, height, depth, format, type));
        GlEmulation.get().texSubImage3D(
            target, level, xoffset, yoffset, zoffset, width, height, depth,
            format, type, data);
    }

    public static void glTexSubImage3D(
        int target, int level, int xoffset, int yoffset, int zoffset,
        int width, int height, int depth, int format, int type, FloatBuffer pixels) {
        GlEmulation.get().texSubImage3D(
            target, level, xoffset, yoffset, zoffset, width, height, depth,
            format, type, floatBytes(pixels));
    }

    public static void glTexSubImage3D(
        int target, int level, int xoffset, int yoffset, int zoffset,
        int width, int height, int depth, int format, int type, int[] pixels) {
        GlEmulation.get().texSubImage3D(
            target, level, xoffset, yoffset, zoffset, width, height, depth,
            format, type, intBytes(pixels));
    }

    public static void glTexSubImage3D(
        int target, int level, int xoffset, int yoffset, int zoffset,
        int width, int height, int depth, int format, int type,
        java.nio.ShortBuffer pixels) {
        GlEmulation.get().texSubImage3D(
            target, level, xoffset, yoffset, zoffset, width, height, depth,
            format, type, shortBytes(pixels));
    }

    public static void glGetTexImage(
        int target, int level, int format, int type, ByteBuffer pixels) {
        GlEmulation.get().getTextureImage(
            GlEmulation.get().boundTextureIdFor(target), level, format, type, pixels);
    }

    public static void glGetTexImage(
        int target, int level, int format, int type, long pixels) {
        if (pixels == 0L) {
            GLError.raise(GLError.INVALID_VALUE);
            return;
        }
        int[] dims = textureReadDimensions(GlEmulation.get().boundTextureIdFor(target), level);
        if (dims == null) {
            return;
        }
        long size = GlEmulation.get().packedImageSize(dims[0], dims[1], dims[2], format, type);
        if (size <= 0 || size > Integer.MAX_VALUE) {
            GLError.raise(GLError.INVALID_VALUE);
            return;
        }
        glGetTexImage(target, level, format, type, MemoryUtil.memByteBuffer(pixels, (int) size));
    }

    public static void glGetTexImage(
        int target, int level, int format, int type, ShortBuffer pixels) {
        readTextureImageTyped(target, level, format, type, pixels, null, null, null, null);
    }

    public static void glGetTexImage(
        int target, int level, int format, int type, IntBuffer pixels) {
        readTextureImageTyped(target, level, format, type, null, pixels, null, null, null);
    }

    public static void glGetTexImage(
        int target, int level, int format, int type, FloatBuffer pixels) {
        readTextureImageTyped(target, level, format, type, null, null, pixels, null, null);
    }

    public static void glGetTexImage(
        int target, int level, int format, int type, DoubleBuffer pixels) {
        readTextureImageTyped(target, level, format, type, null, null, null, pixels, null);
    }

    public static void glGetTexImage(
        int target, int level, int format, int type, short[] pixels) {
        readTextureImageTyped(target, level, format, type, null, null, null, null, pixels);
    }

    public static void glGetTexImage(
        int target, int level, int format, int type, int[] pixels) {
        readTextureImageTypedArray(target, level, format, type, pixels);
    }

    public static void glGetTexImage(
        int target, int level, int format, int type, float[] pixels) {
        readTextureImageTypedFloatArray(target, level, format, type, pixels);
    }

    public static void glGetTexImage(
        int target, int level, int format, int type, double[] pixels) {
        readTextureImageTypedDoubleArray(target, level, format, type, pixels);
    }

    /**
     * glGetTexLevelParameteri for the state the emulation owns. Mods use it to
     * size mip chains and framebuffer attachments; returning the tracked
     * storage instead of the fallback zero keeps those decisions valid.
     */
    public static int glGetTexLevelParameteri(int target, int level, int pname) {
        return GlEmulation.get().getTextureLevelParameteri(
            GlEmulation.get().boundTextureIdFor(target), level, pname);
    }

    public static void glGetTexLevelParameteriv(
        int target, int level, int pname, IntBuffer params) {
        if (params != null && params.hasRemaining()) {
            params.duplicate().put(glGetTexLevelParameteri(target, level, pname));
        }
    }

    public static void glGetTexLevelParameteriv(
        int target, int level, int pname, int[] params) {
        if (params != null && params.length > 0) {
            params[0] = glGetTexLevelParameteri(target, level, pname);
        }
    }

    public static float glGetTexLevelParameterf(int target, int level, int pname) {
        return glGetTexLevelParameteri(target, level, pname);
    }

    public static void glGetTexLevelParameterfv(
        int target, int level, int pname, FloatBuffer params) {
        if (params != null && params.hasRemaining()) {
            params.duplicate().put(glGetTexLevelParameterf(target, level, pname));
        }
    }

    public static void glGetTexLevelParameterfv(
        int target, int level, int pname, float[] params) {
        if (params != null && params.length > 0) {
            params[0] = glGetTexLevelParameterf(target, level, pname);
        }
    }

    public static int glGetTexParameteri(int target, int pname) {
        return GlEmulation.get().getTexParameteri(target, pname);
    }

    public static int glGetTexParameterIi(int target, int pname) {
        return glGetTexParameteri(target, pname);
    }

    public static int glGetTexParameterIui(int target, int pname) {
        return glGetTexParameteri(target, pname);
    }

    public static float glGetTexParameterf(int target, int pname) {
        return GlEmulation.get().getTexParameterf(target, pname);
    }

    public static void glGetTexParameterfv(int target, int pname, FloatBuffer params) {
        if (params == null || !params.hasRemaining()) {
            return;
        }
        int need = pname == GlEmulation.GL_TEXTURE_BORDER_COLOR
            ? Math.min(4, params.remaining()) : 1;
        float[] values = new float[need];
        getTextureFloatParameter(GlEmulation.get().boundTextureIdFor(target), pname, values);
        FloatBuffer destination = params.duplicate();
        for (int i = 0; i < need && destination.hasRemaining(); ++i) {
            destination.put(values[i]);
        }
    }

    public static void glGetTexParameterfv(int target, int pname, float[] params) {
        if (params == null || params.length == 0) {
            return;
        }
        int need = pname == GlEmulation.GL_TEXTURE_BORDER_COLOR
            ? Math.min(4, params.length) : 1;
        float[] values = new float[need];
        getTextureFloatParameter(GlEmulation.get().boundTextureIdFor(target), pname, values);
        System.arraycopy(values, 0, params, 0, need);
    }

    public static void glGetTexParameterIiv(int target, int pname, IntBuffer params) {
        glGetTexParameteriv(target, pname, params);
    }

    public static void glGetTexParameterIiv(int target, int pname, int[] params) {
        glGetTexParameteriv(target, pname, params);
    }

    public static void glGetTexParameterIuiv(int target, int pname, IntBuffer params) {
        glGetTexParameteriv(target, pname, params);
    }

    public static void glGetTexParameterIuiv(int target, int pname, int[] params) {
        glGetTexParameteriv(target, pname, params);
    }

    public static void glGenerateMipmap(int target) {
        GlEmulation emulation = GlEmulation.get();
        CompatTexture texture = emulation.texture(emulation.boundTextureIdFor(target));
        if (texture != null) {
            emulation.generateMipmap(texture.id);
        }
    }

    // ---- direct-state-access and typed texture API ------------------------

    public static int glCreateTextures(int target) {
        if (!isSupportedTextureTarget(target)) {
            GLError.raise(GLError.INVALID_ENUM);
            return 0;
        }
        return createTextureForTarget(target);
    }

    public static void glCreateTextures(int target, IntBuffer textures) {
        if (!isSupportedTextureTarget(target)) {
            GLError.raise(GLError.INVALID_ENUM);
            return;
        }
        if (textures == null) {
            return;
        }
        IntBuffer out = textures.duplicate();
        while (out.hasRemaining()) {
            out.put(createTextureForTarget(target));
        }
    }

    public static void glCreateTextures(int target, int[] textures) {
        if (!isSupportedTextureTarget(target)) {
            GLError.raise(GLError.INVALID_ENUM);
            return;
        }
        if (textures != null) {
            for (int i = 0; i < textures.length; ++i) {
                textures[i] = createTextureForTarget(target);
            }
        }
    }

    public static void glTexStorage1D(
        int target, int levels, int internalFormat, int width) {
        GlEmulation.get().texStorage1D(target, levels, internalFormat, width);
    }

    public static void glTexStorage2D(
        int target, int levels, int internalFormat, int width, int height) {
        GlEmulation.get().texStorage2D(target, levels, internalFormat, width, height);
    }

    public static void glTexStorage3D(
        int target, int levels, int internalFormat, int width, int height, int depth) {
        GlEmulation.get().texStorage3D(
            target, levels, internalFormat, width, height, depth);
    }

    public static void glTexStorage2DMultisample(
        int target, int samples, int internalFormat, int width, int height,
        boolean fixedSampleLocations) {
        GlEmulation.get().texStorage2DMultisample(
            target, samples, internalFormat, width, height, fixedSampleLocations);
    }

    public static void glTexStorage3DMultisample(
        int target, int samples, int internalFormat, int width, int height, int depth,
        boolean fixedSampleLocations) {
        GlEmulation.get().texStorage3DMultisample(
            target, samples, internalFormat, width, height, depth, fixedSampleLocations);
    }

    public static void glTextureStorage1D(
        int texture, int levels, int internalFormat, int width) {
        int target = dsaTextureStorageTarget(texture, 1);
        GlEmulation.get().textureStorageNamed(
            texture, target, levels, internalFormat, width, 1, 1, 1, true);
    }

    public static void glTextureStorage2D(
        int texture, int levels, int internalFormat, int width, int height) {
        int target = dsaTextureStorageTarget(texture, 2);
        GlEmulation.get().textureStorageNamed(
            texture, target, levels, internalFormat, width, height, 1, 1, true);
    }

    public static void glTextureStorage3D(
        int texture, int levels, int internalFormat, int width, int height, int depth) {
        int target = dsaTextureStorageTarget(texture, 3);
        GlEmulation.get().textureStorageNamed(
            texture, target, levels, internalFormat, width, height, depth, 1, true);
    }

    public static void glTextureStorage2DMultisample(
        int texture, int samples, int internalFormat, int width, int height,
        boolean fixedSampleLocations) {
        GlEmulation.get().textureStorageNamed(
            texture, GlEmulation.GL_TEXTURE_2D_MULTISAMPLE, 1,
            internalFormat, width, height, 1, samples, true);
    }

    public static void glTextureStorage3DMultisample(
        int texture, int samples, int internalFormat, int width, int height, int depth,
        boolean fixedSampleLocations) {
        GlEmulation.get().textureStorageNamed(
            texture, GlEmulation.GL_TEXTURE_2D_MULTISAMPLE_ARRAY, 1,
            internalFormat, width, height, depth, samples, true);
    }

    public static void glTexImage1D(
        int target, int level, int internalformat, int width, int border,
        int format, int type, ByteBuffer pixels) {
        GlEmulation.get().texImage1D(
            target, level, internalformat, width, border, format, type, pixels);
    }

    public static void glTexImage1D(
        int target, int level, int internalformat, int width, int border,
        int format, int type, long pixels) {
        ByteBuffer data = pointerBuffer(pixels, textureUploadSize(width, 1, format, type));
        GlEmulation.get().texImage1D(
            target, level, internalformat, width, border, format, type, data);
    }

    public static void glTexImage1D(
        int target, int level, int internalformat, int width, int border,
        int format, int type, FloatBuffer pixels) {
        glTexImage1D(target, level, internalformat, width, border, format, type,
            floatBytes(pixels));
    }

    public static void glTexImage1D(
        int target, int level, int internalformat, int width, int border,
        int format, int type, DoubleBuffer pixels) {
        glTexImage1D(target, level, internalformat, width, border, format, type,
            doubleBytes(pixels));
    }

    public static void glTexImage1D(
        int target, int level, int internalformat, int width, int border,
        int format, int type, IntBuffer pixels) {
        glTexImage1D(target, level, internalformat, width, border, format, type,
            intBytes(pixels));
    }

    public static void glTexImage1D(
        int target, int level, int internalformat, int width, int border,
        int format, int type, ShortBuffer pixels) {
        glTexImage1D(target, level, internalformat, width, border, format, type,
            shortBytes(pixels));
    }

    public static void glTexImage1D(
        int target, int level, int internalformat, int width, int border,
        int format, int type, float[] pixels) {
        glTexImage1D(target, level, internalformat, width, border, format, type,
            floatBytes(pixels));
    }

    public static void glTexImage1D(
        int target, int level, int internalformat, int width, int border,
        int format, int type, double[] pixels) {
        glTexImage1D(target, level, internalformat, width, border, format, type,
            doubleBytes(pixels));
    }

    public static void glTexImage1D(
        int target, int level, int internalformat, int width, int border,
        int format, int type, int[] pixels) {
        glTexImage1D(target, level, internalformat, width, border, format, type,
            intBytes(pixels));
    }

    public static void glTexImage1D(
        int target, int level, int internalformat, int width, int border,
        int format, int type, short[] pixels) {
        glTexImage1D(target, level, internalformat, width, border, format, type,
            shortBytes(pixels));
    }

    public static void glTexSubImage1D(
        int target, int level, int xoffset, int width,
        int format, int type, ByteBuffer pixels) {
        GlEmulation.get().texSubImage1D(target, level, xoffset, width, format, type, pixels);
    }

    public static void glTexSubImage1D(
        int target, int level, int xoffset, int width,
        int format, int type, long pixels) {
        ByteBuffer data = pointerBuffer(pixels, textureUploadSize(width, 1, format, type));
        GlEmulation.get().texSubImage1D(
            target, level, xoffset, width, format, type, data);
    }

    public static void glTexSubImage1D(
        int target, int level, int xoffset, int width,
        int format, int type, FloatBuffer pixels) {
        glTexSubImage1D(target, level, xoffset, width, format, type, floatBytes(pixels));
    }

    public static void glTexSubImage1D(
        int target, int level, int xoffset, int width,
        int format, int type, DoubleBuffer pixels) {
        glTexSubImage1D(target, level, xoffset, width, format, type, doubleBytes(pixels));
    }

    public static void glTexSubImage1D(
        int target, int level, int xoffset, int width,
        int format, int type, IntBuffer pixels) {
        glTexSubImage1D(target, level, xoffset, width, format, type, intBytes(pixels));
    }

    public static void glTexSubImage1D(
        int target, int level, int xoffset, int width,
        int format, int type, ShortBuffer pixels) {
        glTexSubImage1D(target, level, xoffset, width, format, type, shortBytes(pixels));
    }

    public static void glTexSubImage1D(
        int target, int level, int xoffset, int width,
        int format, int type, float[] pixels) {
        glTexSubImage1D(target, level, xoffset, width, format, type, floatBytes(pixels));
    }

    public static void glTexSubImage1D(
        int target, int level, int xoffset, int width,
        int format, int type, double[] pixels) {
        glTexSubImage1D(target, level, xoffset, width, format, type, doubleBytes(pixels));
    }

    public static void glTexSubImage1D(
        int target, int level, int xoffset, int width,
        int format, int type, int[] pixels) {
        glTexSubImage1D(target, level, xoffset, width, format, type, intBytes(pixels));
    }

    public static void glTexSubImage1D(
        int target, int level, int xoffset, int width,
        int format, int type, short[] pixels) {
        glTexSubImage1D(target, level, xoffset, width, format, type, shortBytes(pixels));
    }

    public static void glTexImage2DMultisample(
        int target, int samples, int internalformat, int width, int height,
        boolean fixedsamplelocations) {
        GlEmulation.get().texImage2DMultisample(
            target, samples, internalformat, width, height, fixedsamplelocations);
    }

    public static void glTexImage3DMultisample(
        int target, int samples, int internalformat, int width, int height, int depth,
        boolean fixedsamplelocations) {
        GlEmulation.get().texImage3DMultisample(
            target, samples, internalformat, width, height, depth, fixedsamplelocations);
    }

    public static void glTextureSubImage1D(
        int texture, int level, int xoffset, int width,
        int format, int type, ByteBuffer pixels) {
        GlEmulation.get().textureSubImageNamed(
            texture, GlEmulation.GL_TEXTURE_1D, level, xoffset, 0, 0,
            width, 1, 1, format, type, pixels);
    }

    public static void glTextureSubImage1D(
        int texture, int level, int xoffset, int width,
        int format, int type, long pixels) {
        ByteBuffer data = pointerBuffer(pixels, textureUploadSize(width, 1, format, type));
        glTextureSubImage1D(texture, level, xoffset, width, format, type, data);
    }

    public static void glTextureSubImage1D(
        int texture, int level, int xoffset, int width,
        int format, int type, FloatBuffer pixels) {
        glTextureSubImage1D(texture, level, xoffset, width, format, type, floatBytes(pixels));
    }

    public static void glTextureSubImage1D(
        int texture, int level, int xoffset, int width,
        int format, int type, DoubleBuffer pixels) {
        glTextureSubImage1D(texture, level, xoffset, width, format, type, doubleBytes(pixels));
    }

    public static void glTextureSubImage1D(
        int texture, int level, int xoffset, int width,
        int format, int type, IntBuffer pixels) {
        glTextureSubImage1D(texture, level, xoffset, width, format, type, intBytes(pixels));
    }

    public static void glTextureSubImage1D(
        int texture, int level, int xoffset, int width,
        int format, int type, ShortBuffer pixels) {
        glTextureSubImage1D(texture, level, xoffset, width, format, type, shortBytes(pixels));
    }

    public static void glTextureSubImage1D(
        int texture, int level, int xoffset, int width,
        int format, int type, float[] pixels) {
        glTextureSubImage1D(texture, level, xoffset, width, format, type, floatBytes(pixels));
    }

    public static void glTextureSubImage1D(
        int texture, int level, int xoffset, int width,
        int format, int type, double[] pixels) {
        glTextureSubImage1D(texture, level, xoffset, width, format, type, doubleBytes(pixels));
    }

    public static void glTextureSubImage1D(
        int texture, int level, int xoffset, int width,
        int format, int type, int[] pixels) {
        glTextureSubImage1D(texture, level, xoffset, width, format, type, intBytes(pixels));
    }

    public static void glTextureSubImage1D(
        int texture, int level, int xoffset, int width,
        int format, int type, short[] pixels) {
        glTextureSubImage1D(texture, level, xoffset, width, format, type, shortBytes(pixels));
    }

    public static void glTextureSubImage2D(
        int texture, int level, int xoffset, int yoffset, int width, int height,
        int format, int type, ByteBuffer pixels) {
        GlEmulation.get().textureSubImageNamed(
            texture, GlEmulation.GL_TEXTURE_2D, level, xoffset, yoffset, 0,
            width, height, 1, format, type, pixels);
    }

    public static void glTextureSubImage2D(
        int texture, int level, int xoffset, int yoffset, int width, int height,
        int format, int type, long pixels) {
        ByteBuffer data = pointerBuffer(pixels, textureUploadSize(width, height, format, type));
        glTextureSubImage2D(
            texture, level, xoffset, yoffset, width, height, format, type, data);
    }

    public static void glTextureSubImage2D(
        int texture, int level, int xoffset, int yoffset, int width, int height,
        int format, int type, FloatBuffer pixels) {
        glTextureSubImage2D(texture, level, xoffset, yoffset, width, height,
            format, type, floatBytes(pixels));
    }

    public static void glTextureSubImage2D(
        int texture, int level, int xoffset, int yoffset, int width, int height,
        int format, int type, DoubleBuffer pixels) {
        glTextureSubImage2D(texture, level, xoffset, yoffset, width, height,
            format, type, doubleBytes(pixels));
    }

    public static void glTextureSubImage2D(
        int texture, int level, int xoffset, int yoffset, int width, int height,
        int format, int type, IntBuffer pixels) {
        glTextureSubImage2D(texture, level, xoffset, yoffset, width, height,
            format, type, intBytes(pixels));
    }

    public static void glTextureSubImage2D(
        int texture, int level, int xoffset, int yoffset, int width, int height,
        int format, int type, ShortBuffer pixels) {
        glTextureSubImage2D(texture, level, xoffset, yoffset, width, height,
            format, type, shortBytes(pixels));
    }

    public static void glTextureSubImage2D(
        int texture, int level, int xoffset, int yoffset, int width, int height,
        int format, int type, float[] pixels) {
        glTextureSubImage2D(texture, level, xoffset, yoffset, width, height,
            format, type, floatBytes(pixels));
    }

    public static void glTextureSubImage2D(
        int texture, int level, int xoffset, int yoffset, int width, int height,
        int format, int type, double[] pixels) {
        glTextureSubImage2D(texture, level, xoffset, yoffset, width, height,
            format, type, doubleBytes(pixels));
    }

    public static void glTextureSubImage2D(
        int texture, int level, int xoffset, int yoffset, int width, int height,
        int format, int type, int[] pixels) {
        glTextureSubImage2D(texture, level, xoffset, yoffset, width, height,
            format, type, intBytes(pixels));
    }

    public static void glTextureSubImage2D(
        int texture, int level, int xoffset, int yoffset, int width, int height,
        int format, int type, short[] pixels) {
        glTextureSubImage2D(texture, level, xoffset, yoffset, width, height,
            format, type, shortBytes(pixels));
    }

    public static void glTextureSubImage3D(
        int texture, int level, int xoffset, int yoffset, int zoffset,
        int width, int height, int depth, int format, int type, ByteBuffer pixels) {
        GlEmulation.get().textureSubImageNamed(
            texture, GlEmulation.GL_TEXTURE_3D, level, xoffset, yoffset, zoffset,
            width, height, depth, format, type, pixels);
    }

    public static void glTextureSubImage3D(
        int texture, int level, int xoffset, int yoffset, int zoffset,
        int width, int height, int depth, int format, int type, long pixels) {
        ByteBuffer data = pointerBuffer(
            pixels, textureUploadSize3D(width, height, depth, format, type));
        glTextureSubImage3D(texture, level, xoffset, yoffset, zoffset,
            width, height, depth, format, type, data);
    }

    public static void glTextureSubImage3D(
        int texture, int level, int xoffset, int yoffset, int zoffset,
        int width, int height, int depth, int format, int type, FloatBuffer pixels) {
        glTextureSubImage3D(texture, level, xoffset, yoffset, zoffset,
            width, height, depth, format, type, floatBytes(pixels));
    }

    public static void glTextureSubImage3D(
        int texture, int level, int xoffset, int yoffset, int zoffset,
        int width, int height, int depth, int format, int type, DoubleBuffer pixels) {
        glTextureSubImage3D(texture, level, xoffset, yoffset, zoffset,
            width, height, depth, format, type, doubleBytes(pixels));
    }

    public static void glTextureSubImage3D(
        int texture, int level, int xoffset, int yoffset, int zoffset,
        int width, int height, int depth, int format, int type, IntBuffer pixels) {
        glTextureSubImage3D(texture, level, xoffset, yoffset, zoffset,
            width, height, depth, format, type, intBytes(pixels));
    }

    public static void glTextureSubImage3D(
        int texture, int level, int xoffset, int yoffset, int zoffset,
        int width, int height, int depth, int format, int type, ShortBuffer pixels) {
        glTextureSubImage3D(texture, level, xoffset, yoffset, zoffset,
            width, height, depth, format, type, shortBytes(pixels));
    }

    public static void glTextureSubImage3D(
        int texture, int level, int xoffset, int yoffset, int zoffset,
        int width, int height, int depth, int format, int type, float[] pixels) {
        glTextureSubImage3D(texture, level, xoffset, yoffset, zoffset,
            width, height, depth, format, type, floatBytes(pixels));
    }

    public static void glTextureSubImage3D(
        int texture, int level, int xoffset, int yoffset, int zoffset,
        int width, int height, int depth, int format, int type, double[] pixels) {
        glTextureSubImage3D(texture, level, xoffset, yoffset, zoffset,
            width, height, depth, format, type, doubleBytes(pixels));
    }

    public static void glTextureSubImage3D(
        int texture, int level, int xoffset, int yoffset, int zoffset,
        int width, int height, int depth, int format, int type, int[] pixels) {
        glTextureSubImage3D(texture, level, xoffset, yoffset, zoffset,
            width, height, depth, format, type, intBytes(pixels));
    }

    public static void glTextureSubImage3D(
        int texture, int level, int xoffset, int yoffset, int zoffset,
        int width, int height, int depth, int format, int type, short[] pixels) {
        glTextureSubImage3D(texture, level, xoffset, yoffset, zoffset,
            width, height, depth, format, type, shortBytes(pixels));
    }

    public static void glGenerateTextureMipmap(int texture) {
        GlEmulation.get().generateMipmap(texture);
    }

    public static void glTextureView(
        int texture, int target, int origtexture, int internalformat,
        int minlevel, int numlevels, int minlayer, int numlayers) {
        GlEmulation.get().textureView(
            texture, target, origtexture, internalformat,
            minlevel, numlevels, minlayer, numlayers);
    }

    public static void glTextureParameteri(int texture, int pname, int param) {
        GlEmulation.get().textureParameteri(texture, pname, param);
    }

    public static void glTextureParameterIi(int texture, int pname, int param) {
        GlEmulation.get().textureParameteri(texture, pname, param);
    }

    public static void glTextureParameterIui(int texture, int pname, int param) {
        GlEmulation.get().textureParameteri(texture, pname, param);
    }

    public static void glTextureParameterf(int texture, int pname, float param) {
        GlEmulation.get().textureParameterf(texture, pname, param);
    }

    public static void glTextureParameteriv(int texture, int pname, IntBuffer params) {
        if (params == null || !params.hasRemaining()) {
            return;
        }
        IntBuffer source = params.duplicate();
        int[] values = new int[source.remaining()];
        for (int i = 0; i < values.length; ++i) {
            values[i] = source.get();
        }
        GlEmulation.get().textureParameteriv(texture, pname, values, 0, values.length);
    }

    public static void glTextureParameteriv(int texture, int pname, int[] params) {
        if (params == null || params.length == 0) {
            return;
        }
        GlEmulation.get().textureParameteriv(texture, pname, params, 0, params.length);
    }

    public static void glTextureParameterIiv(int texture, int pname, IntBuffer params) {
        glTextureParameteriv(texture, pname, params);
    }

    public static void glTextureParameterIiv(int texture, int pname, int[] params) {
        glTextureParameteriv(texture, pname, params);
    }

    public static void glTextureParameterIuiv(int texture, int pname, IntBuffer params) {
        glTextureParameteriv(texture, pname, params);
    }

    public static void glTextureParameterIuiv(int texture, int pname, int[] params) {
        glTextureParameteriv(texture, pname, params);
    }

    public static void glTextureParameterfv(int texture, int pname, FloatBuffer params) {
        if (params == null || !params.hasRemaining()) {
            return;
        }
        FloatBuffer source = params.duplicate();
        float[] values = new float[source.remaining()];
        for (int i = 0; i < values.length; ++i) {
            values[i] = source.get();
        }
        textureParameterFloatValues(texture, pname, values, values.length);
    }

    public static void glTextureParameterfv(int texture, int pname, float[] params) {
        if (params == null || params.length == 0) {
            return;
        }
        textureParameterFloatValues(texture, pname, params, params.length);
    }

    public static int glGetTextureLevelParameteri(int texture, int level, int pname) {
        return GlEmulation.get().getTextureLevelParameteri(texture, level, pname);
    }

    public static void glGetTextureLevelParameteriv(
        int texture, int level, int pname, IntBuffer params) {
        writeIntResult(params, glGetTextureLevelParameteri(texture, level, pname));
    }

    public static void glGetTextureLevelParameteriv(
        int texture, int level, int pname, int[] params) {
        writeIntResult(params, glGetTextureLevelParameteri(texture, level, pname));
    }

    public static float glGetTextureLevelParameterf(int texture, int level, int pname) {
        return glGetTextureLevelParameteri(texture, level, pname);
    }

    public static void glGetTextureLevelParameterfv(
        int texture, int level, int pname, FloatBuffer params) {
        writeFloatResult(params, glGetTextureLevelParameterf(texture, level, pname));
    }

    public static void glGetTextureLevelParameterfv(
        int texture, int level, int pname, float[] params) {
        writeFloatResult(params, glGetTextureLevelParameterf(texture, level, pname));
    }

    public static int glGetTextureParameteri(int texture, int pname) {
        return GlEmulation.get().getTextureParameteri(texture, pname);
    }

    public static int glGetTextureParameterIi(int texture, int pname) {
        return GlEmulation.get().getTextureParameteri(texture, pname);
    }

    public static int glGetTextureParameterIui(int texture, int pname) {
        return GlEmulation.get().getTextureParameteri(texture, pname);
    }

    public static float glGetTextureParameterf(int texture, int pname) {
        return GlEmulation.get().getTextureParameterf(texture, pname);
    }

    public static void glGetTextureParameteriv(
        int texture, int pname, IntBuffer params) {
        if (params == null || !params.hasRemaining()) {
            return;
        }
        int needed = pname == GlEmulation.GL_TEXTURE_BORDER_COLOR
            || pname == GlEmulation.GL_TEXTURE_SWIZZLE_RGBA ? 4 : 1;
        int[] values = new int[4];
        GlEmulation.get().getTextureParameteriv(texture, pname, values, 0, 4);
        IntBuffer out = params.duplicate();
        for (int i = 0; i < needed && out.hasRemaining(); ++i) {
            out.put(values[i]);
        }
    }

    public static void glGetTextureParameteriv(
        int texture, int pname, int[] params) {
        if (params == null || params.length == 0) {
            return;
        }
        int needed = pname == GlEmulation.GL_TEXTURE_BORDER_COLOR
            || pname == GlEmulation.GL_TEXTURE_SWIZZLE_RGBA ? 4 : 1;
        int[] values = new int[4];
        GlEmulation.get().getTextureParameteriv(texture, pname, values, 0, 4);
        for (int i = 0; i < needed && i < params.length; ++i) {
            params[i] = values[i];
        }
    }

    public static void glGetTextureParameterIiv(
        int texture, int pname, IntBuffer params) {
        glGetTextureParameteriv(texture, pname, params);
    }

    public static void glGetTextureParameterIiv(
        int texture, int pname, int[] params) {
        glGetTextureParameteriv(texture, pname, params);
    }

    public static void glGetTextureParameterIuiv(
        int texture, int pname, IntBuffer params) {
        glGetTextureParameteriv(texture, pname, params);
    }

    public static void glGetTextureParameterIuiv(
        int texture, int pname, int[] params) {
        glGetTextureParameteriv(texture, pname, params);
    }

    public static void glGetTextureParameterfv(
        int texture, int pname, FloatBuffer params) {
        if (params == null || !params.hasRemaining()) {
            return;
        }
        int needed = pname == GlEmulation.GL_TEXTURE_BORDER_COLOR
            ? Math.min(4, params.remaining()) : 1;
        float[] values = new float[4];
        getTextureFloatParameter(texture, pname, values);
        FloatBuffer out = params.duplicate();
        for (int i = 0; i < needed && out.hasRemaining(); ++i) {
            out.put(values[i]);
        }
    }

    public static void glGetTextureParameterfv(
        int texture, int pname, float[] params) {
        if (params == null || params.length == 0) {
            return;
        }
        int needed = pname == GlEmulation.GL_TEXTURE_BORDER_COLOR
            ? Math.min(4, params.length) : 1;
        float[] values = new float[4];
        getTextureFloatParameter(texture, pname, values);
        System.arraycopy(values, 0, params, 0, needed);
    }

    public static void glGetTextureImage(
        int texture, int level, int format, int type, ByteBuffer pixels) {
        GlEmulation.get().getTextureImage(texture, level, format, type, pixels);
    }

    public static void glGetTextureImage(
        int texture, int level, int format, int type, int bufSize, long pixels) {
        readTextureImagePointer(texture, level, format, type, bufSize, pixels);
    }

    public static void glGetTextureImage(
        int texture, int level, int format, int type, ShortBuffer pixels) {
        if (pixels == null) {
            return;
        }
        ByteBuffer bytes = readTextureImageBytes(texture, level, format, type);
        if (bytes != null) {
            decodeShorts(bytes, pixels);
        }
    }

    public static void glGetTextureImage(
        int texture, int level, int format, int type, IntBuffer pixels) {
        if (pixels == null) {
            return;
        }
        ByteBuffer bytes = readTextureImageBytes(texture, level, format, type);
        if (bytes != null) {
            decodeInts(bytes, pixels);
        }
    }

    public static void glGetTextureImage(
        int texture, int level, int format, int type, FloatBuffer pixels) {
        if (pixels == null) {
            return;
        }
        ByteBuffer bytes = readTextureImageBytes(texture, level, format, type);
        if (bytes != null) {
            decodeFloats(bytes, pixels);
        }
    }

    public static void glGetTextureImage(
        int texture, int level, int format, int type, DoubleBuffer pixels) {
        if (pixels == null) {
            return;
        }
        ByteBuffer bytes = readTextureImageBytes(texture, level, format, type);
        if (bytes != null) {
            decodeDoubles(bytes, pixels);
        }
    }

    public static void glGetTextureImage(
        int texture, int level, int format, int type, short[] pixels) {
        if (pixels == null) {
            return;
        }
        ByteBuffer bytes = readTextureImageBytes(texture, level, format, type);
        if (bytes != null) {
            decodeShorts(bytes, pixels);
        }
    }

    public static void glGetTextureImage(
        int texture, int level, int format, int type, int[] pixels) {
        if (pixels == null) {
            return;
        }
        ByteBuffer bytes = readTextureImageBytes(texture, level, format, type);
        if (bytes != null) {
            decodeInts(bytes, pixels);
        }
    }

    public static void glGetTextureImage(
        int texture, int level, int format, int type, float[] pixels) {
        if (pixels == null) {
            return;
        }
        ByteBuffer bytes = readTextureImageBytes(texture, level, format, type);
        if (bytes != null) {
            decodeFloats(bytes, pixels);
        }
    }

    public static void glGetTextureImage(
        int texture, int level, int format, int type, double[] pixels) {
        if (pixels == null) {
            return;
        }
        ByteBuffer bytes = readTextureImageBytes(texture, level, format, type);
        if (bytes != null) {
            decodeDoubles(bytes, pixels);
        }
    }

    public static void glGetTextureSubImage(
        int texture, int level, int xoffset, int yoffset, int zoffset,
        int width, int height, int depth, int format, int type, ByteBuffer pixels) {
        GlEmulation.get().getTextureSubImage(
            texture, level, xoffset, yoffset, zoffset,
            width, height, depth, format, type, pixels);
    }

    public static void glGetTextureSubImage(
        int texture, int level, int xoffset, int yoffset, int zoffset,
        int width, int height, int depth, int format, int type,
        int bufSize, long pixels) {
        readTextureSubImagePointer(
            texture, level, xoffset, yoffset, zoffset,
            width, height, depth, format, type, bufSize, pixels);
    }

    public static void glGetTextureSubImage(
        int texture, int level, int xoffset, int yoffset, int zoffset,
        int width, int height, int depth, int format, int type, ShortBuffer pixels) {
        if (pixels == null) {
            return;
        }
        ByteBuffer bytes = readTextureSubImageBytes(
            texture, level, xoffset, yoffset, zoffset,
            width, height, depth, format, type);
        if (bytes != null) {
            decodeShorts(bytes, pixels);
        }
    }

    public static void glGetTextureSubImage(
        int texture, int level, int xoffset, int yoffset, int zoffset,
        int width, int height, int depth, int format, int type, IntBuffer pixels) {
        if (pixels == null) {
            return;
        }
        ByteBuffer bytes = readTextureSubImageBytes(
            texture, level, xoffset, yoffset, zoffset,
            width, height, depth, format, type);
        if (bytes != null) {
            decodeInts(bytes, pixels);
        }
    }

    public static void glGetTextureSubImage(
        int texture, int level, int xoffset, int yoffset, int zoffset,
        int width, int height, int depth, int format, int type, FloatBuffer pixels) {
        if (pixels == null) {
            return;
        }
        ByteBuffer bytes = readTextureSubImageBytes(
            texture, level, xoffset, yoffset, zoffset,
            width, height, depth, format, type);
        if (bytes != null) {
            decodeFloats(bytes, pixels);
        }
    }

    public static void glGetTextureSubImage(
        int texture, int level, int xoffset, int yoffset, int zoffset,
        int width, int height, int depth, int format, int type, DoubleBuffer pixels) {
        if (pixels == null) {
            return;
        }
        ByteBuffer bytes = readTextureSubImageBytes(
            texture, level, xoffset, yoffset, zoffset,
            width, height, depth, format, type);
        if (bytes != null) {
            decodeDoubles(bytes, pixels);
        }
    }

    public static void glGetTextureSubImage(
        int texture, int level, int xoffset, int yoffset, int zoffset,
        int width, int height, int depth, int format, int type, short[] pixels) {
        if (pixels == null) {
            return;
        }
        ByteBuffer bytes = readTextureSubImageBytes(
            texture, level, xoffset, yoffset, zoffset,
            width, height, depth, format, type);
        if (bytes != null) {
            decodeShorts(bytes, pixels);
        }
    }

    public static void glGetTextureSubImage(
        int texture, int level, int xoffset, int yoffset, int zoffset,
        int width, int height, int depth, int format, int type, int[] pixels) {
        if (pixels == null) {
            return;
        }
        ByteBuffer bytes = readTextureSubImageBytes(
            texture, level, xoffset, yoffset, zoffset,
            width, height, depth, format, type);
        if (bytes != null) {
            decodeInts(bytes, pixels);
        }
    }

    public static void glGetTextureSubImage(
        int texture, int level, int xoffset, int yoffset, int zoffset,
        int width, int height, int depth, int format, int type, float[] pixels) {
        if (pixels == null) {
            return;
        }
        ByteBuffer bytes = readTextureSubImageBytes(
            texture, level, xoffset, yoffset, zoffset,
            width, height, depth, format, type);
        if (bytes != null) {
            decodeFloats(bytes, pixels);
        }
    }

    public static void glGetTextureSubImage(
        int texture, int level, int xoffset, int yoffset, int zoffset,
        int width, int height, int depth, int format, int type, double[] pixels) {
        if (pixels == null) {
            return;
        }
        ByteBuffer bytes = readTextureSubImageBytes(
            texture, level, xoffset, yoffset, zoffset,
            width, height, depth, format, type);
        if (bytes != null) {
            decodeDoubles(bytes, pixels);
        }
    }

    public static void glClearTexImage(
        int texture, int level, int format, int type, ByteBuffer data) {
        GlEmulation.get().clearTexImage(texture, level, format, type, data);
    }

    public static void glClearTexImage(
        int texture, int level, int format, int type, ShortBuffer data) {
        GlEmulation.get().clearTexImage(texture, level, format, type, shortBytes(data));
    }

    public static void glClearTexImage(
        int texture, int level, int format, int type, IntBuffer data) {
        GlEmulation.get().clearTexImage(texture, level, format, type, intBytes(data));
    }

    public static void glClearTexImage(
        int texture, int level, int format, int type, FloatBuffer data) {
        GlEmulation.get().clearTexImage(texture, level, format, type, floatBytes(data));
    }

    public static void glClearTexImage(
        int texture, int level, int format, int type, DoubleBuffer data) {
        GlEmulation.get().clearTexImage(texture, level, format, type, doubleBytes(data));
    }

    public static void glClearTexImage(
        int texture, int level, int format, int type, short[] data) {
        GlEmulation.get().clearTexImage(texture, level, format, type, shortBytes(data));
    }

    public static void glClearTexImage(
        int texture, int level, int format, int type, int[] data) {
        GlEmulation.get().clearTexImage(texture, level, format, type, intBytes(data));
    }

    public static void glClearTexImage(
        int texture, int level, int format, int type, float[] data) {
        GlEmulation.get().clearTexImage(texture, level, format, type, floatBytes(data));
    }

    public static void glClearTexImage(
        int texture, int level, int format, int type, double[] data) {
        GlEmulation.get().clearTexImage(texture, level, format, type, doubleBytes(data));
    }

    public static void glClearTexSubImage(
        int texture, int level, int xoffset, int yoffset, int zoffset,
        int width, int height, int depth, int format, int type, ByteBuffer data) {
        GlEmulation.get().clearTexSubImage(
            texture, level, xoffset, yoffset, zoffset,
            width, height, depth, format, type, data);
    }

    public static void glClearTexSubImage(
        int texture, int level, int xoffset, int yoffset, int zoffset,
        int width, int height, int depth, int format, int type, ShortBuffer data) {
        GlEmulation.get().clearTexSubImage(
            texture, level, xoffset, yoffset, zoffset,
            width, height, depth, format, type, shortBytes(data));
    }

    public static void glClearTexSubImage(
        int texture, int level, int xoffset, int yoffset, int zoffset,
        int width, int height, int depth, int format, int type, IntBuffer data) {
        GlEmulation.get().clearTexSubImage(
            texture, level, xoffset, yoffset, zoffset,
            width, height, depth, format, type, intBytes(data));
    }

    public static void glClearTexSubImage(
        int texture, int level, int xoffset, int yoffset, int zoffset,
        int width, int height, int depth, int format, int type, FloatBuffer data) {
        GlEmulation.get().clearTexSubImage(
            texture, level, xoffset, yoffset, zoffset,
            width, height, depth, format, type, floatBytes(data));
    }

    public static void glClearTexSubImage(
        int texture, int level, int xoffset, int yoffset, int zoffset,
        int width, int height, int depth, int format, int type, DoubleBuffer data) {
        GlEmulation.get().clearTexSubImage(
            texture, level, xoffset, yoffset, zoffset,
            width, height, depth, format, type, doubleBytes(data));
    }

    public static void glClearTexSubImage(
        int texture, int level, int xoffset, int yoffset, int zoffset,
        int width, int height, int depth, int format, int type, short[] data) {
        GlEmulation.get().clearTexSubImage(
            texture, level, xoffset, yoffset, zoffset,
            width, height, depth, format, type, shortBytes(data));
    }

    public static void glClearTexSubImage(
        int texture, int level, int xoffset, int yoffset, int zoffset,
        int width, int height, int depth, int format, int type, int[] data) {
        GlEmulation.get().clearTexSubImage(
            texture, level, xoffset, yoffset, zoffset,
            width, height, depth, format, type, intBytes(data));
    }

    public static void glClearTexSubImage(
        int texture, int level, int xoffset, int yoffset, int zoffset,
        int width, int height, int depth, int format, int type, float[] data) {
        GlEmulation.get().clearTexSubImage(
            texture, level, xoffset, yoffset, zoffset,
            width, height, depth, format, type, floatBytes(data));
    }

    public static void glClearTexSubImage(
        int texture, int level, int xoffset, int yoffset, int zoffset,
        int width, int height, int depth, int format, int type, double[] data) {
        GlEmulation.get().clearTexSubImage(
            texture, level, xoffset, yoffset, zoffset,
            width, height, depth, format, type, doubleBytes(data));
    }

    public static void glCopyImageSubData(
        int srcName, int srcTarget, int srcLevel, int srcX, int srcY, int srcZ,
        int dstName, int dstTarget, int dstLevel, int dstX, int dstY, int dstZ,
        int srcWidth, int srcHeight, int srcDepth) {
        GlEmulation.get().copyImageSubData(
            srcName, srcTarget, srcLevel, srcX, srcY, srcZ,
            dstName, dstTarget, dstLevel, dstX, dstY, dstZ,
            srcWidth, srcHeight, srcDepth);
    }

    // ---- buffers ----------------------------------------------------------

    public static int glGenBuffers() {
        return GlEmulation.get().genBuffer();
    }

    public static void glGenBuffers(IntBuffer buffers) {
        if (buffers == null) {
            return;
        }
        IntBuffer target = buffers.duplicate();
        while (target.hasRemaining()) {
            target.put(GlEmulation.get().genBuffer());
        }
    }

    public static void glGenBuffers(int[] buffers) {
        if (buffers != null) {
            for (int i = 0; i < buffers.length; ++i) {
                buffers[i] = GlEmulation.get().genBuffer();
            }
        }
    }

    public static void glBindBuffer(int target, int buffer) {
        GlEmulation.get().bindBuffer(target, buffer);
    }

    public static void glDeleteBuffers(int buffer) {
        GlEmulation.get().deleteBuffer(buffer);
    }

    public static void glDeleteBuffers(IntBuffer buffers) {
        if (buffers == null) {
            return;
        }
        IntBuffer target = buffers.duplicate();
        while (target.hasRemaining()) {
            GlEmulation.get().deleteBuffer(target.get());
        }
    }

    public static void glDeleteBuffers(int[] buffers) {
        if (buffers != null) {
            for (int buffer : buffers) {
                GlEmulation.get().deleteBuffer(buffer);
            }
        }
    }

    public static boolean glIsBuffer(int buffer) {
        return GlEmulation.get().isBuffer(buffer);
    }

    public static void glBufferData(int target, long size, int usage) {
        CompatBuffer compat = boundBuffer(target);
        GlEmulation.get().bufferData(target, compat, size, null, usage);
    }

    public static void glBufferData(int target, ByteBuffer data, int usage) {
        CompatBuffer compat = boundBuffer(target);
        GlEmulation.get().bufferData(target, compat, data == null ? 0 : data.remaining(), data, usage);
    }

    public static void glBufferData(int target, FloatBuffer data, int usage) {
        glBufferData(target, floatBytes(data), usage);
    }

    public static void glBufferData(int target, IntBuffer data, int usage) {
        glBufferData(target, intBytes(data), usage);
    }

    public static void glBufferData(int target, java.nio.ShortBuffer data, int usage) {
        glBufferData(target, shortBytes(data), usage);
    }

    public static void glBufferData(int target, double[] data, int usage) {
        glBufferData(target, doubleBytes(data), usage);
    }

    public static void glBufferData(int target, float[] data, int usage) {
        glBufferData(target, floatBytes(data), usage);
    }

    public static void glBufferData(int target, int[] data, int usage) {
        glBufferData(target, intBytes(data), usage);
    }

    public static void glBufferSubData(int target, long offset, ByteBuffer data) {
        CompatBuffer compat = boundBuffer(target);
        GlEmulation.get().bufferSubData(target, compat, offset, data);
    }

    public static void glBufferSubData(int target, long offset, FloatBuffer data) {
        glBufferSubData(target, offset, floatBytes(data));
    }

    public static void glBufferSubData(int target, long offset, IntBuffer data) {
        glBufferSubData(target, offset, intBytes(data));
    }

    /** Native-pointer variant; renderers upload geometry through this. */
    public static void nglBufferSubData(int target, long offset, long size, long data) {
        if (data == 0L || size <= 0L) {
            return;
        }
        if (size > Integer.MAX_VALUE) {
            com.xgdt.dx11.glcompat.GlCompatLog.warnOnce(
                "bufsubbig", "nglBufferSubData size {} exceeds the addressable range; skipped", size);
            return;
        }
        ByteBuffer bytes = org.lwjgl.system.MemoryUtil.memByteBuffer(data, (int) size);
        GlEmulation.get().bufferSubData(target, boundBuffer(target), offset, bytes);
    }

    public static void glBufferStorage(int target, long size, int flags) {
        GlEmulation.get().bufferStorage(target, boundBuffer(target), size, flags);
    }

    /**
     * Initial-data overloads of {@code glBufferStorage}. Advertising
     * {@code GL_ARB_buffer_storage} makes these reachable from mods, and
     * LWJGL's real entry points have no function pointer on the D3D11 path.
     * Allocate through the shim, then fill the prefix exactly like
     * {@code glBufferData}.
     */
    public static void glBufferStorage(int target, ByteBuffer data, int flags) {
        storeInitialData(target, data, flags);
    }

    public static void glBufferStorage(int target, FloatBuffer data, int flags) {
        storeInitialData(target, floatBytes(data), flags);
    }

    public static void glBufferStorage(int target, IntBuffer data, int flags) {
        storeInitialData(target, intBytes(data), flags);
    }

    public static void glBufferStorage(int target, java.nio.ShortBuffer data, int flags) {
        storeInitialData(target, shortBytes(data), flags);
    }

    public static void glBufferStorage(int target, java.nio.DoubleBuffer data, int flags) {
        storeInitialData(target, doubleBytes(data), flags);
    }

    public static void glBufferStorage(int target, float[] data, int flags) {
        storeInitialData(target, floatBytes(data), flags);
    }

    public static void glBufferStorage(int target, int[] data, int flags) {
        storeInitialData(target, intBytes(data), flags);
    }

    public static void glBufferStorage(int target, double[] data, int flags) {
        storeInitialData(target, doubleBytes(data), flags);
    }

    private static void storeInitialData(int target, ByteBuffer data, int flags) {
        long size = data == null ? 0L : data.remaining();
        glBufferStorage(target, size, flags);
        if (data != null && data.remaining() > 0) {
            glBufferSubData(target, 0L, data);
        }
    }

    public static int glCreateBuffers() {
        return GlEmulation.get().genBuffer();
    }

    public static void glCreateBuffers(IntBuffer buffers) {
        if (buffers == null) {
            return;
        }
        IntBuffer target = buffers.duplicate();
        while (target.hasRemaining()) {
            target.put(GlEmulation.get().genBuffer());
        }
    }

    public static void glCreateBuffers(int[] buffers) {
        if (buffers != null) {
            for (int i = 0; i < buffers.length; ++i) {
                buffers[i] = GlEmulation.get().genBuffer();
            }
        }
    }

    public static void glNamedBufferData(int buffer, long size, int usage) {
        GlEmulation.get().namedBufferData(buffer, size, null, usage);
    }

    public static void glNamedBufferData(int buffer, ByteBuffer data, int usage) {
        long size = data == null ? 0L : data.remaining();
        GlEmulation.get().namedBufferData(buffer, size, data, usage);
    }

    public static void glNamedBufferData(int buffer, ShortBuffer data, int usage) {
        ByteBuffer bytes = shortBytes(data);
        GlEmulation.get().namedBufferData(
            buffer, bytes == null ? 0L : bytes.remaining(), bytes, usage);
    }

    public static void glNamedBufferData(int buffer, IntBuffer data, int usage) {
        ByteBuffer bytes = intBytes(data);
        GlEmulation.get().namedBufferData(
            buffer, bytes == null ? 0L : bytes.remaining(), bytes, usage);
    }

    public static void glNamedBufferData(int buffer, FloatBuffer data, int usage) {
        ByteBuffer bytes = floatBytes(data);
        GlEmulation.get().namedBufferData(
            buffer, bytes == null ? 0L : bytes.remaining(), bytes, usage);
    }

    public static void glNamedBufferData(int buffer, DoubleBuffer data, int usage) {
        ByteBuffer bytes = doubleBytes(data);
        GlEmulation.get().namedBufferData(
            buffer, bytes == null ? 0L : bytes.remaining(), bytes, usage);
    }

    public static void glNamedBufferData(int buffer, LongBuffer data, int usage) {
        ByteBuffer bytes = longBytes(data);
        GlEmulation.get().namedBufferData(
            buffer, bytes == null ? 0L : bytes.remaining(), bytes, usage);
    }

    public static void glNamedBufferData(int buffer, short[] data, int usage) {
        ByteBuffer bytes = shortBytes(data);
        GlEmulation.get().namedBufferData(
            buffer, bytes == null ? 0L : bytes.remaining(), bytes, usage);
    }

    public static void glNamedBufferData(int buffer, int[] data, int usage) {
        ByteBuffer bytes = intBytes(data);
        GlEmulation.get().namedBufferData(
            buffer, bytes == null ? 0L : bytes.remaining(), bytes, usage);
    }

    public static void glNamedBufferData(int buffer, float[] data, int usage) {
        ByteBuffer bytes = floatBytes(data);
        GlEmulation.get().namedBufferData(
            buffer, bytes == null ? 0L : bytes.remaining(), bytes, usage);
    }

    public static void glNamedBufferData(int buffer, double[] data, int usage) {
        ByteBuffer bytes = doubleBytes(data);
        GlEmulation.get().namedBufferData(
            buffer, bytes == null ? 0L : bytes.remaining(), bytes, usage);
    }

    public static void glNamedBufferData(int buffer, long[] data, int usage) {
        ByteBuffer bytes = longBytes(data);
        GlEmulation.get().namedBufferData(
            buffer, bytes == null ? 0L : bytes.remaining(), bytes, usage);
    }

    public static void glNamedBufferStorage(int buffer, long size, int flags) {
        GlEmulation.get().namedBufferStorage(buffer, size, null, flags);
    }

    public static void glNamedBufferStorage(int buffer, ByteBuffer data, int flags) {
        long size = data == null ? 0L : data.remaining();
        GlEmulation.get().namedBufferStorage(buffer, size, data, flags);
    }

    public static void glNamedBufferStorage(int buffer, ShortBuffer data, int flags) {
        ByteBuffer bytes = shortBytes(data);
        GlEmulation.get().namedBufferStorage(
            buffer, bytes == null ? 0L : bytes.remaining(), bytes, flags);
    }

    public static void glNamedBufferStorage(int buffer, IntBuffer data, int flags) {
        ByteBuffer bytes = intBytes(data);
        GlEmulation.get().namedBufferStorage(
            buffer, bytes == null ? 0L : bytes.remaining(), bytes, flags);
    }

    public static void glNamedBufferStorage(int buffer, FloatBuffer data, int flags) {
        ByteBuffer bytes = floatBytes(data);
        GlEmulation.get().namedBufferStorage(
            buffer, bytes == null ? 0L : bytes.remaining(), bytes, flags);
    }

    public static void glNamedBufferStorage(int buffer, DoubleBuffer data, int flags) {
        ByteBuffer bytes = doubleBytes(data);
        GlEmulation.get().namedBufferStorage(
            buffer, bytes == null ? 0L : bytes.remaining(), bytes, flags);
    }

    public static void glNamedBufferStorage(int buffer, short[] data, int flags) {
        ByteBuffer bytes = shortBytes(data);
        GlEmulation.get().namedBufferStorage(
            buffer, bytes == null ? 0L : bytes.remaining(), bytes, flags);
    }

    public static void glNamedBufferStorage(int buffer, int[] data, int flags) {
        ByteBuffer bytes = intBytes(data);
        GlEmulation.get().namedBufferStorage(
            buffer, bytes == null ? 0L : bytes.remaining(), bytes, flags);
    }

    public static void glNamedBufferStorage(int buffer, float[] data, int flags) {
        ByteBuffer bytes = floatBytes(data);
        GlEmulation.get().namedBufferStorage(
            buffer, bytes == null ? 0L : bytes.remaining(), bytes, flags);
    }

    public static void glNamedBufferStorage(int buffer, double[] data, int flags) {
        ByteBuffer bytes = doubleBytes(data);
        GlEmulation.get().namedBufferStorage(
            buffer, bytes == null ? 0L : bytes.remaining(), bytes, flags);
    }

    public static void glNamedBufferSubData(int buffer, long offset, ByteBuffer data) {
        GlEmulation.get().namedBufferSubData(buffer, offset, data);
    }

    public static void glNamedBufferSubData(int buffer, long offset, ShortBuffer data) {
        GlEmulation.get().namedBufferSubData(buffer, offset, shortBytes(data));
    }

    public static void glNamedBufferSubData(int buffer, long offset, IntBuffer data) {
        GlEmulation.get().namedBufferSubData(buffer, offset, intBytes(data));
    }

    public static void glNamedBufferSubData(int buffer, long offset, FloatBuffer data) {
        GlEmulation.get().namedBufferSubData(buffer, offset, floatBytes(data));
    }

    public static void glNamedBufferSubData(int buffer, long offset, DoubleBuffer data) {
        GlEmulation.get().namedBufferSubData(buffer, offset, doubleBytes(data));
    }

    public static void glNamedBufferSubData(int buffer, long offset, LongBuffer data) {
        GlEmulation.get().namedBufferSubData(buffer, offset, longBytes(data));
    }

    public static void glNamedBufferSubData(int buffer, long offset, short[] data) {
        GlEmulation.get().namedBufferSubData(buffer, offset, shortBytes(data));
    }

    public static void glNamedBufferSubData(int buffer, long offset, int[] data) {
        GlEmulation.get().namedBufferSubData(buffer, offset, intBytes(data));
    }

    public static void glNamedBufferSubData(int buffer, long offset, float[] data) {
        GlEmulation.get().namedBufferSubData(buffer, offset, floatBytes(data));
    }

    public static void glNamedBufferSubData(int buffer, long offset, double[] data) {
        GlEmulation.get().namedBufferSubData(buffer, offset, doubleBytes(data));
    }

    public static void glNamedBufferSubData(int buffer, long offset, long[] data) {
        GlEmulation.get().namedBufferSubData(buffer, offset, longBytes(data));
    }

    public static void nglNamedBufferSubData(
        int buffer, long offset, long size, long data) {
        if (size <= 0L) {
            return;
        }
        if (size > Integer.MAX_VALUE || data == 0L) {
            GLError.raise(GLError.INVALID_VALUE);
            return;
        }
        GlEmulation.get().namedBufferSubData(
            buffer, offset, MemoryUtil.memByteBuffer(data, (int) size));
    }

    public static void nglGetNamedBufferSubData(
        int buffer, long offset, long size, long data) {
        if (size < 0L || size > Integer.MAX_VALUE || (size > 0L && data == 0L)) {
            GLError.raise(GLError.INVALID_VALUE);
            return;
        }
        GlEmulation.get().getNamedBufferSubData(
            buffer, offset,
            size == 0L ? ByteBuffer.allocate(0) : MemoryUtil.memByteBuffer(data, (int) size));
    }

    public static void glCopyNamedBufferSubData(
        int readBuffer, int writeBuffer, long readOffset, long writeOffset, long size) {
        GlEmulation.get().namedCopyBufferSubData(
            readBuffer, writeBuffer, readOffset, writeOffset, size);
    }

    public static void glGetNamedBufferSubData(int buffer, long offset, ByteBuffer data) {
        GlEmulation.get().getNamedBufferSubData(buffer, offset, data);
    }

    public static void glGetNamedBufferSubData(int buffer, long offset, ShortBuffer data) {
        if (data == null) {
            return;
        }
        ShortBuffer out = data.duplicate();
        ByteBuffer bytes = readNamedBufferBytes(buffer, offset, (long) out.remaining() * 2L);
        if (bytes == null) {
            return;
        }
        while (out.hasRemaining() && bytes.remaining() >= 2) {
            out.put(bytes.getShort());
        }
    }

    public static void glGetNamedBufferSubData(int buffer, long offset, IntBuffer data) {
        if (data == null) {
            return;
        }
        IntBuffer out = data.duplicate();
        ByteBuffer bytes = readNamedBufferBytes(buffer, offset, (long) out.remaining() * 4L);
        if (bytes == null) {
            return;
        }
        while (out.hasRemaining() && bytes.remaining() >= 4) {
            out.put(bytes.getInt());
        }
    }

    public static void glGetNamedBufferSubData(int buffer, long offset, FloatBuffer data) {
        if (data == null) {
            return;
        }
        FloatBuffer out = data.duplicate();
        ByteBuffer bytes = readNamedBufferBytes(buffer, offset, (long) out.remaining() * 4L);
        if (bytes == null) {
            return;
        }
        while (out.hasRemaining() && bytes.remaining() >= 4) {
            out.put(bytes.getFloat());
        }
    }

    public static void glGetNamedBufferSubData(int buffer, long offset, DoubleBuffer data) {
        if (data == null) {
            return;
        }
        DoubleBuffer out = data.duplicate();
        ByteBuffer bytes = readNamedBufferBytes(buffer, offset, (long) out.remaining() * 8L);
        if (bytes == null) {
            return;
        }
        while (out.hasRemaining() && bytes.remaining() >= 8) {
            out.put(bytes.getDouble());
        }
    }

    public static void glGetNamedBufferSubData(int buffer, long offset, LongBuffer data) {
        if (data == null) {
            return;
        }
        LongBuffer out = data.duplicate();
        ByteBuffer bytes = readNamedBufferBytes(buffer, offset, (long) out.remaining() * 8L);
        if (bytes == null) {
            return;
        }
        while (out.hasRemaining() && bytes.remaining() >= 8) {
            out.put(bytes.getLong());
        }
    }

    public static void glGetNamedBufferSubData(int buffer, long offset, short[] data) {
        if (data == null) {
            return;
        }
        ByteBuffer bytes = readNamedBufferBytes(buffer, offset, (long) data.length * 2L);
        if (bytes == null) {
            return;
        }
        for (int i = 0; i < data.length && bytes.remaining() >= 2; ++i) {
            data[i] = bytes.getShort();
        }
    }

    public static void glGetNamedBufferSubData(int buffer, long offset, int[] data) {
        if (data == null) {
            return;
        }
        ByteBuffer bytes = readNamedBufferBytes(buffer, offset, (long) data.length * 4L);
        if (bytes == null) {
            return;
        }
        for (int i = 0; i < data.length && bytes.remaining() >= 4; ++i) {
            data[i] = bytes.getInt();
        }
    }

    public static void glGetNamedBufferSubData(int buffer, long offset, float[] data) {
        if (data == null) {
            return;
        }
        ByteBuffer bytes = readNamedBufferBytes(buffer, offset, (long) data.length * 4L);
        if (bytes == null) {
            return;
        }
        for (int i = 0; i < data.length && bytes.remaining() >= 4; ++i) {
            data[i] = bytes.getFloat();
        }
    }

    public static void glGetNamedBufferSubData(int buffer, long offset, double[] data) {
        if (data == null) {
            return;
        }
        ByteBuffer bytes = readNamedBufferBytes(buffer, offset, (long) data.length * 8L);
        if (bytes == null) {
            return;
        }
        for (int i = 0; i < data.length && bytes.remaining() >= 8; ++i) {
            data[i] = bytes.getDouble();
        }
    }

    public static void glGetNamedBufferSubData(int buffer, long offset, long[] data) {
        if (data == null) {
            return;
        }
        ByteBuffer bytes = readNamedBufferBytes(buffer, offset, (long) data.length * 8L);
        if (bytes == null) {
            return;
        }
        for (int i = 0; i < data.length && bytes.remaining() >= 8; ++i) {
            data[i] = bytes.getLong();
        }
    }

    public static int glGetBufferParameteri(int target, int pname) {
        return GlEmulation.get().getBufferParameteri(target, boundBuffer(target), pname);
    }

    public static void glGetBufferParameteriv(int target, int pname, IntBuffer params) {
        writeIntResult(params, glGetBufferParameteri(target, pname));
    }

    public static void glGetBufferParameteriv(int target, int pname, int[] params) {
        writeIntResult(params, glGetBufferParameteri(target, pname));
    }

    public static void glGetBufferParameteri64v(int target, int pname, LongBuffer params) {
        writeLongResult(params,
            GlEmulation.get().getBufferParameteri64(target, boundBuffer(target), pname));
    }

    public static void glGetBufferParameteri64v(int target, int pname, long[] params) {
        writeLongResult(params,
            GlEmulation.get().getBufferParameteri64(target, boundBuffer(target), pname));
    }

    public static int glGetNamedBufferParameteri(int buffer, int pname) {
        return GlEmulation.get().getNamedBufferParameteri(buffer, pname);
    }

    public static void glGetNamedBufferParameteriv(int buffer, int pname, IntBuffer params) {
        writeIntResult(params, glGetNamedBufferParameteri(buffer, pname));
    }

    public static void glGetNamedBufferParameteriv(int buffer, int pname, int[] params) {
        writeIntResult(params, glGetNamedBufferParameteri(buffer, pname));
    }

    public static void glGetNamedBufferParameteri64v(
        int buffer, int pname, LongBuffer params) {
        writeLongResult(params, GlEmulation.get().getNamedBufferParameteri64(buffer, pname));
    }

    public static void glGetNamedBufferParameteri64v(
        int buffer, int pname, long[] params) {
        writeLongResult(params, GlEmulation.get().getNamedBufferParameteri64(buffer, pname));
    }

    public static void glClearBufferData(
        int target, int internalFormat, int format, int type, ByteBuffer data) {
        GlEmulation.get().clearBufferData(
            target, internalFormat, boundBuffer(target), format, type, data);
    }

    public static void glClearBufferData(
        int target, int internalFormat, int format, int type, ShortBuffer data) {
        glClearBufferData(target, internalFormat, format, type, shortBytes(data));
    }

    public static void glClearBufferData(
        int target, int internalFormat, int format, int type, IntBuffer data) {
        glClearBufferData(target, internalFormat, format, type, intBytes(data));
    }

    public static void glClearBufferData(
        int target, int internalFormat, int format, int type, FloatBuffer data) {
        glClearBufferData(target, internalFormat, format, type, floatBytes(data));
    }

    public static void glClearBufferData(
        int target, int internalFormat, int format, int type, short[] data) {
        glClearBufferData(target, internalFormat, format, type, shortBytes(data));
    }

    public static void glClearBufferData(
        int target, int internalFormat, int format, int type, int[] data) {
        glClearBufferData(target, internalFormat, format, type, intBytes(data));
    }

    public static void glClearBufferData(
        int target, int internalFormat, int format, int type, float[] data) {
        glClearBufferData(target, internalFormat, format, type, floatBytes(data));
    }

    public static void glClearBufferSubData(
        int target, int internalFormat, long offset, long size,
        int format, int type, ByteBuffer data) {
        GlEmulation.get().clearBufferSubData(
            boundBuffer(target), internalFormat, offset, size, format, type, data);
    }

    public static void glClearBufferSubData(
        int target, int internalFormat, long offset, long size,
        int format, int type, ShortBuffer data) {
        glClearBufferSubData(
            target, internalFormat, offset, size, format, type, shortBytes(data));
    }

    public static void glClearBufferSubData(
        int target, int internalFormat, long offset, long size,
        int format, int type, IntBuffer data) {
        glClearBufferSubData(
            target, internalFormat, offset, size, format, type, intBytes(data));
    }

    public static void glClearBufferSubData(
        int target, int internalFormat, long offset, long size,
        int format, int type, FloatBuffer data) {
        glClearBufferSubData(
            target, internalFormat, offset, size, format, type, floatBytes(data));
    }

    public static void glClearBufferSubData(
        int target, int internalFormat, long offset, long size,
        int format, int type, short[] data) {
        glClearBufferSubData(
            target, internalFormat, offset, size, format, type, shortBytes(data));
    }

    public static void glClearBufferSubData(
        int target, int internalFormat, long offset, long size,
        int format, int type, int[] data) {
        glClearBufferSubData(
            target, internalFormat, offset, size, format, type, intBytes(data));
    }

    public static void glClearBufferSubData(
        int target, int internalFormat, long offset, long size,
        int format, int type, float[] data) {
        glClearBufferSubData(
            target, internalFormat, offset, size, format, type, floatBytes(data));
    }

    public static void glClearNamedBufferData(
        int buffer, int internalFormat, int format, int type, ByteBuffer data) {
        GlEmulation.get().clearNamedBufferData(buffer, internalFormat, format, type, data);
    }

    public static void glClearNamedBufferData(
        int buffer, int internalFormat, int format, int type, ShortBuffer data) {
        glClearNamedBufferData(buffer, internalFormat, format, type, shortBytes(data));
    }

    public static void glClearNamedBufferData(
        int buffer, int internalFormat, int format, int type, IntBuffer data) {
        glClearNamedBufferData(buffer, internalFormat, format, type, intBytes(data));
    }

    public static void glClearNamedBufferData(
        int buffer, int internalFormat, int format, int type, FloatBuffer data) {
        glClearNamedBufferData(buffer, internalFormat, format, type, floatBytes(data));
    }

    public static void glClearNamedBufferData(
        int buffer, int internalFormat, int format, int type, short[] data) {
        glClearNamedBufferData(buffer, internalFormat, format, type, shortBytes(data));
    }

    public static void glClearNamedBufferData(
        int buffer, int internalFormat, int format, int type, int[] data) {
        glClearNamedBufferData(buffer, internalFormat, format, type, intBytes(data));
    }

    public static void glClearNamedBufferData(
        int buffer, int internalFormat, int format, int type, float[] data) {
        glClearNamedBufferData(buffer, internalFormat, format, type, floatBytes(data));
    }

    public static void glClearNamedBufferSubData(
        int buffer, int internalFormat, long offset, long size,
        int format, int type, ByteBuffer data) {
        GlEmulation.get().clearNamedBufferSubData(
            buffer, internalFormat, offset, size, format, type, data);
    }

    public static void glClearNamedBufferSubData(
        int buffer, int internalFormat, long offset, long size,
        int format, int type, ShortBuffer data) {
        glClearNamedBufferSubData(
            buffer, internalFormat, offset, size, format, type, shortBytes(data));
    }

    public static void glClearNamedBufferSubData(
        int buffer, int internalFormat, long offset, long size,
        int format, int type, IntBuffer data) {
        glClearNamedBufferSubData(
            buffer, internalFormat, offset, size, format, type, intBytes(data));
    }

    public static void glClearNamedBufferSubData(
        int buffer, int internalFormat, long offset, long size,
        int format, int type, FloatBuffer data) {
        glClearNamedBufferSubData(
            buffer, internalFormat, offset, size, format, type, floatBytes(data));
    }

    public static void glClearNamedBufferSubData(
        int buffer, int internalFormat, long offset, long size,
        int format, int type, short[] data) {
        glClearNamedBufferSubData(
            buffer, internalFormat, offset, size, format, type, shortBytes(data));
    }

    public static void glClearNamedBufferSubData(
        int buffer, int internalFormat, long offset, long size,
        int format, int type, int[] data) {
        glClearNamedBufferSubData(
            buffer, internalFormat, offset, size, format, type, intBytes(data));
    }

    public static void glClearNamedBufferSubData(
        int buffer, int internalFormat, long offset, long size,
        int format, int type, float[] data) {
        glClearNamedBufferSubData(
            buffer, internalFormat, offset, size, format, type, floatBytes(data));
    }

    public static ByteBuffer glMapBufferRange(
        int target, long offset, long size, int access, ByteBuffer oldBuffer) {
        return glMapBufferRange(target, offset, size, access);
    }

    public static long nglMapBufferRange(
        int target, long offset, long size, int access) {
        ByteBuffer mapped = GlEmulation.get().mapBufferRange(
            boundBuffer(target), offset, size, access);
        return mapped == null ? 0L : MemoryUtil.memAddress(mapped);
    }

    public static ByteBuffer glMapNamedBuffer(int buffer, int access) {
        return GlEmulation.get().mapNamedBuffer(buffer, access);
    }

    public static ByteBuffer glMapNamedBuffer(
        int buffer, int access, ByteBuffer oldBuffer) {
        return glMapNamedBuffer(buffer, access);
    }

    public static ByteBuffer glMapNamedBuffer(
        int buffer, int access, long length, ByteBuffer oldBuffer) {
        ByteBuffer mapped = GlEmulation.get().mapNamedBuffer(buffer, access);
        if (mapped == null || length <= 0L) {
            return mapped;
        }
        ByteBuffer bounded = mapped.duplicate();
        bounded.limit(bounded.position()
            + (int) Math.min(length, (long) bounded.remaining()));
        return bounded;
    }

    public static ByteBuffer glMapNamedBufferRange(
        int buffer, long offset, long size, int access) {
        return GlEmulation.get().mapNamedBufferRange(buffer, offset, size, access);
    }

    public static ByteBuffer glMapNamedBufferRange(
        int buffer, long offset, long size, int access, ByteBuffer oldBuffer) {
        return glMapNamedBufferRange(buffer, offset, size, access);
    }

    public static long nglMapNamedBufferRange(
        int buffer, long offset, long size, int access) {
        ByteBuffer mapped = GlEmulation.get().mapNamedBufferRange(buffer, offset, size, access);
        return mapped == null ? 0L : MemoryUtil.memAddress(mapped);
    }

    public static void glFlushMappedNamedBufferRange(
        int buffer, long offset, long size) {
        GlEmulation.get().flushMappedNamedBufferRange(buffer, offset, size);
    }

    public static boolean glUnmapNamedBuffer(int buffer) {
        return GlEmulation.get().unmapNamedBuffer(buffer);
    }

    public static void glCopyBufferSubData(
        int readTarget, int writeTarget, long readOffset, long writeOffset, long size) {
        GlEmulation emulation = GlEmulation.get();
        emulation.copyBufferSubData(
            emulation.boundBuffer(readTarget),
            emulation.boundBuffer(writeTarget),
            readOffset,
            writeOffset,
            size);
    }

    public static ByteBuffer glMapBufferRange(int target, long offset, long size, int access) {
        return GlEmulation.get().mapBufferRange(boundBuffer(target), offset, size, access);
    }

    public static void glFlushMappedBufferRange(int target, long offset, long size) {
        GlEmulation.get().flushMappedBufferRange(boundBuffer(target), offset, size);
    }

    public static void glMemoryBarrier(int barriers) {
        GlEmulation.get().memoryBarrier(barriers);
    }

    public static void glDispatchCompute(int numGroupsX, int numGroupsY, int numGroupsZ) {
        GlEmulation.get().dispatchCompute(numGroupsX, numGroupsY, numGroupsZ);
    }

    public static void glDispatchComputeIndirect(long indirect) {
        // Phase 1 supports direct dispatch only; indirect would require a
        // D3D11 argument buffer and ExecuteIndirect. Refuse it explicitly so a
        // pack sees an error instead of a silent no-op.
        com.xgdt.dx11.glcompat.GlCompatLog.warnOnce(
            "compute-indirect",
            "glDispatchComputeIndirect is not supported by the D3D11 compatibility layer");
        GLError.raise(GLError.INVALID_OPERATION);
    }

    public static void glBindImageTexture(
        int unit, int texture, int level, boolean layered, int layer, int access, int format) {
        GlEmulation.get().bindImageTexture(unit, texture, level, layered, layer, access, format);
    }

    public static ByteBuffer glMapBuffer(int target, int access) {
        CompatBuffer compat = boundBuffer(target);
        if (compat == null || compat.buffer == null) {
            return null;
        }
        return GlEmulation.get().mapBuffer(compat, access, 0, compat.byteSize);
    }

    public static ByteBuffer glMapBuffer(int target, int access, ByteBuffer oldBuffer) {
        return glMapBuffer(target, access);
    }

    public static ByteBuffer glMapBuffer(int target, int access, long length, ByteBuffer oldBuffer) {
        CompatBuffer compat = boundBuffer(target);
        if (compat == null || compat.buffer == null) {
            return null;
        }
        return GlEmulation.get().mapBuffer(compat, access, 0, length);
    }

    public static boolean glUnmapBuffer(int target) {
        CompatBuffer compat = boundBuffer(target);
        return compat != null && GlEmulation.get().unmapBuffer(compat);
    }

    // ---- shaders and programs ----------------------------------------------

    public static int glCreateShader(int type) {
        return GlEmulation.get().createShader(type);
    }

    public static int glCreateProgram() {
        return GlEmulation.get().createProgram();
    }

    /** Native-pointer variant used by GlStateManager and raw GL clients. */
    public static void nglShaderSource(int shader, int count, long strings, long lengths) {
        if (strings == 0L || count <= 0) {
            GlEmulation.get().shaderSource(shader, "");
            return;
        }
        StringBuilder joined = new StringBuilder();
        for (int i = 0; i < count; ++i) {
            long pointer = org.lwjgl.system.MemoryUtil.memGetAddress(
                strings + (long) i * org.lwjgl.system.Pointer.POINTER_SIZE);
            if (pointer == 0L) {
                continue;
            }
            int length = lengths == 0L
                ? -1
                : org.lwjgl.system.MemoryUtil.memGetInt(
                    lengths + (long) i * Integer.BYTES);
            joined.append(length < 0
                ? org.lwjgl.system.MemoryUtil.memUTF8(pointer)
                : org.lwjgl.system.MemoryUtil.memUTF8(pointer, length));
        }
        GlEmulation.get().shaderSource(shader, joined.toString());
    }

    public static void glBindAttribLocation(int program, int index, CharSequence name) {
        if (name != null) {
            GlEmulation.get().bindAttribLocation(program, index, name.toString());
        }
    }

    public static void glBindAttribLocation(int program, int index, ByteBuffer name) {
        if (name != null) {
            glBindAttribLocation(program, index, byteBufferString(name));
        }
    }

    public static void nglBindAttribLocation(int program, int index, long name) {
        if (name != 0L) {
            glBindAttribLocation(program, index, org.lwjgl.system.MemoryUtil.memUTF8(name));
        }
    }

    public static void glBindFragDataLocation(int program, int index, CharSequence name) {
        if (name != null) {
            GlEmulation.get().bindFragDataLocation(program, index, name.toString());
        }
    }

    public static void glBindFragDataLocation(int program, int index, ByteBuffer name) {
        if (name != null) {
            glBindFragDataLocation(program, index, byteBufferString(name));
        }
    }

    public static void nglBindFragDataLocation(int program, int index, long name) {
        if (name != 0L) {
            glBindFragDataLocation(program, index, org.lwjgl.system.MemoryUtil.memUTF8(name));
        }
    }

    public static int glGetFragDataLocation(int program, CharSequence name) {
        return name == null ? -1 : GlEmulation.get().fragDataLocation(program, name.toString());
    }

    public static int glGetFragDataLocation(int program, ByteBuffer name) {
        return name == null ? -1 : glGetFragDataLocation(program, byteBufferString(name));
    }

    public static int nglGetFragDataLocation(int program, long name) {
        return name == 0L ? -1 : glGetFragDataLocation(
            program, org.lwjgl.system.MemoryUtil.memUTF8(name));
    }

    public static String glGetShaderSource(int shader) {
        return GlEmulation.get().shaderSourceFor(shader);
    }

    public static String glGetShaderSource(int shader, int maxLength) {
        String source = glGetShaderSource(shader);
        return source.length() > maxLength && maxLength >= 0
            ? source.substring(0, maxLength)
            : source;
    }

    public static void glGetShaderSource(int shader, IntBuffer length, ByteBuffer source) {
        String text = glGetShaderSource(shader);
        if (length != null && length.hasRemaining()) {
            length.duplicate().put(text.length());
        }
        if (source != null) {
            byte[] bytes = text.getBytes(java.nio.charset.StandardCharsets.UTF_8);
            ByteBuffer target = source.duplicate();
            int copy = Math.min(bytes.length, Math.max(0, target.remaining() - 1));
            target.put(bytes, 0, copy);
            if (target.hasRemaining()) {
                target.put((byte) 0);
            }
        }
    }

    public static void glDetachShader(int program, int shader) {
        GlEmulation.get().detachShader(program, shader);
    }

    public static void glShaderSource(int shader, CharSequence source) {
        GlEmulation.get().shaderSource(shader, source == null ? "" : source.toString());
    }

    public static void glShaderSource(int shader, CharSequence... lines) {
        if (lines == null) {
            return;
        }
        StringBuilder joined = new StringBuilder();
        for (CharSequence line : lines) {
            joined.append(line).append('\n');
        }
        GlEmulation.get().shaderSource(shader, joined.toString());
    }

    public static void glShaderSource(int shader, org.lwjgl.PointerBuffer lines, IntBuffer lengths) {
        if (lines == null) {
            return;
        }
        StringBuilder joined = new StringBuilder();
        for (int i = 0; i < lines.remaining(); ++i) {
            long pointer = lines.get(lines.position() + i);
            int length = -1;
            if (lengths != null && lengths.remaining() > i) {
                length = lengths.get(lengths.position() + i);
            }
            joined.append(length < 0
                ? org.lwjgl.system.MemoryUtil.memUTF8(pointer)
                : org.lwjgl.system.MemoryUtil.memUTF8(pointer, length));
        }
        GlEmulation.get().shaderSource(shader, joined.toString());
    }

    public static void glCompileShader(int shader) {
        // Whole-program compilation happens at link time on the D3D11 path.
    }

    public static void glAttachShader(int program, int shader) {
        GlEmulation.get().attachShader(program, shader);
    }

    public static void glLinkProgram(int program) {
        GlEmulation.get().linkProgram(program);
    }

    public static void glUseProgram(int program) {
        GlEmulation.get().useProgram(program);
    }

    public static void glValidateProgram(int program) {
    }

    public static void glDeleteShader(int shader) {
        GlEmulation.get().deleteShader(shader);
    }

    public static void glDeleteProgram(int program) {
        GlEmulation.get().deleteProgram(program);
    }

    public static boolean glIsShader(int shader) {
        return GlEmulation.get().isShader(shader);
    }

    public static boolean glIsProgram(int program) {
        return GlEmulation.get().isProgram(program);
    }

    public static void glGetShaderiv(int shader, int pname, IntBuffer params) {
        if (params == null || !params.hasRemaining()) {
            return;
        }
        int value;
        if (pname == 0x8B81) {  // GL_COMPILE_STATUS
            value = GlEmulation.get().isShader(shader) ? 1 : 0;
        } else if (pname == 0x8B84) {  // GL_INFO_LOG_LENGTH
            value = 0;
        } else {
            value = 0;
        }
        params.duplicate().put(value);
    }

    public static void glGetShaderiv(int shader, int pname, int[] params) {
        if (params != null && params.length > 0) {
            params[0] = glGetShaderi(shader, pname);
        }
    }

    public static int glGetShaderi(int shader, int pname) {
        return pname == 0x8B81 && GlEmulation.get().isShader(shader) ? 1 : 0;
    }

    public static String glGetShaderInfoLog(int shader) {
        return "";
    }

    public static String glGetShaderInfoLog(int shader, int maxLength) {
        return "";
    }

    public static void glGetProgramiv(int program, int pname, IntBuffer params) {
        if (params == null || !params.hasRemaining()) {
            return;
        }
        if (pname == 0x8267) {  // GL_COMPUTE_WORK_GROUP_SIZE
            CompatProgram compat = GlEmulation.get().program(program);
            if (compat == null) {
                return;
            }
            int[] size = GlEmulation.get().computeWorkGroupSize(compat);
            IntBuffer target = params.duplicate();
            for (int i = 0; i < size.length && target.hasRemaining(); ++i) {
                target.put(size[i]);
            }
            return;
        }
        params.duplicate().put(glGetProgrami(program, pname));
    }

    public static void glGetProgramiv(int program, int pname, int[] params) {
        if (params == null || params.length == 0) {
            return;
        }
        if (pname == 0x8267) {  // GL_COMPUTE_WORK_GROUP_SIZE
            CompatProgram compat = GlEmulation.get().program(program);
            if (compat == null) {
                return;
            }
            int[] size = GlEmulation.get().computeWorkGroupSize(compat);
            System.arraycopy(size, 0, params, 0, Math.min(size.length, params.length));
            return;
        }
        params[0] = glGetProgrami(program, pname);
    }

    public static int glGetProgrami(int program, int pname) {
        GlEmulation emulation = GlEmulation.get();
        if (!emulation.isProgram(program)) {
            return 0;
        }
        CompatProgram compat = emulation.program(program);
        if (compat == null) {
            return 0;
        }
        return switch (pname) {
            case 0x8B82 -> compat.linked ? 1 : 0;  // GL_LINK_STATUS
            case 0x8B84 -> compat.infoLog.isEmpty() ? 0 : compat.infoLog.length() + 1;
            case 0x8B86 -> emulation.activeUniformCount(program);              // ACTIVE_UNIFORMS
            case 0x8B87 -> emulation.activeUniformMaxNameLength(program);      // ACTIVE_UNIFORM_MAX_LENGTH
            case 0x8B8A -> emulation.activeAttributeCount(program);            // ACTIVE_ATTRIBUTES
            case 0x8B8B -> emulation.activeAttributeMaxNameLength(program);    // ACTIVE_ATTRIBUTE_MAX_LENGTH
            case 0x8A36 -> emulation.activeUniformBlockCount(program);         // ACTIVE_UNIFORM_BLOCKS
            case 0x8A35 -> emulation.activeUniformBlockMaxNameLength(program); // ACTIVE_UNIFORM_BLOCK_MAX_NAME_LENGTH
            case 0x8B83 -> compat.linked ? 1 : 0;                              // VALIDATE_STATUS
            case 0x8B80 -> 0;                                                  // DELETE_STATUS
            default -> 0;
        };
    }

    public static String glGetProgramInfoLog(int program) {
        CompatProgram compat = GlEmulation.get().program(program);
        return compat == null ? "" : compat.infoLog;
    }

    public static String glGetProgramInfoLog(int program, int maxLength) {
        String log = glGetProgramInfoLog(program);
        return log.length() > maxLength && maxLength >= 0 ? log.substring(0, maxLength) : log;
    }

    public static int glGetUniformLocation(int program, CharSequence name) {
        CompatProgram compat = GlEmulation.get().program(program);
        return compat == null ? -1 : GlEmulation.get().getUniformLocation(compat, name.toString());
    }

    public static int glGetUniformLocation(int program, ByteBuffer name) {
        return glGetUniformLocation(program, byteBufferString(name));
    }

    public static int glGetAttribLocation(int program, CharSequence name) {
        CompatProgram compat = GlEmulation.get().program(program);
        return compat == null ? -1 : GlEmulation.get().getAttribLocation(compat, name.toString());
    }

    public static int glGetAttribLocation(int program, ByteBuffer name) {
        return glGetAttribLocation(program, byteBufferString(name));
    }

    /** Writes a GL object name (UTF-8 + NUL) and returns the number of characters. */
    private static int writeGlString(String text, ByteBuffer name) {
        String resolved = text == null ? "" : text;
        byte[] utf8 = resolved.getBytes(StandardCharsets.UTF_8);
        int copy = 0;
        if (name != null && name.hasRemaining()) {
            ByteBuffer target = name.duplicate();
            int room = target.remaining();
            copy = Math.min(utf8.length, Math.max(0, room - 1));
            target.put(utf8, 0, copy);
            if (target.hasRemaining()) {
                target.put((byte) 0);
            }
        }
        return copy;
    }

    private static String glStringForWrite(String text, int maxLength) {
        if (text == null) {
            return "";
        }
        if (maxLength >= 0 && text.length() > maxLength) {
            return text.substring(0, maxLength);
        }
        return text;
    }

    public static String glGetActiveUniform(int program, int index, IntBuffer size, IntBuffer type) {
        GlCompatService.ActiveUniformInfo info =
            GlEmulation.get().activeUniformInfo(program, index);
        if (info == null) {
            return "";
        }
        if (size != null && size.hasRemaining()) {
            size.duplicate().put(info.size());
        }
        if (type != null && type.hasRemaining()) {
            type.duplicate().put(info.type());
        }
        return info.name();
    }

    public static String glGetActiveUniform(
        int program, int index, int maxLength, IntBuffer size, IntBuffer type) {
        return glStringForWrite(
            glGetActiveUniform(program, index, size, type), maxLength);
    }

    public static void glGetActiveUniform(
        int program, int index, IntBuffer length, IntBuffer size, IntBuffer type, ByteBuffer name) {
        GlCompatService.ActiveUniformInfo info =
            GlEmulation.get().activeUniformInfo(program, index);
        String resolved = info == null ? "" : info.name();
        int written = writeGlString(resolved, name);
        if (length != null && length.hasRemaining()) {
            length.duplicate().put(written);
        }
        if (size != null && size.hasRemaining()) {
            size.duplicate().put(info == null ? 0 : info.size());
        }
        if (type != null && type.hasRemaining()) {
            type.duplicate().put(info == null ? 0 : info.type());
        }
    }

    public static void glGetActiveUniform(
        int program, int index, int[] length, int[] size, int[] type, ByteBuffer name) {
        GlCompatService.ActiveUniformInfo info =
            GlEmulation.get().activeUniformInfo(program, index);
        String resolved = info == null ? "" : info.name();
        int written = writeGlString(resolved, name);
        if (length != null && length.length > 0) {
            length[0] = written;
        }
        if (size != null && size.length > 0) {
            size[0] = info == null ? 0 : info.size();
        }
        if (type != null && type.length > 0) {
            type[0] = info == null ? 0 : info.type();
        }
    }

    public static String glGetActiveUniformName(int program, int uniformIndex) {
        GlCompatService.ActiveUniformInfo info =
            GlEmulation.get().activeUniformInfo(program, uniformIndex);
        return info == null ? "" : info.name();
    }

    public static String glGetActiveUniformName(int program, int uniformIndex, int maxLength) {
        return glStringForWrite(glGetActiveUniformName(program, uniformIndex), maxLength);
    }

    public static void glGetActiveUniformName(
        int program, int uniformIndex, IntBuffer length, ByteBuffer uniformName) {
        String name = glGetActiveUniformName(program, uniformIndex);
        int written = writeGlString(name, uniformName);
        if (length != null && length.hasRemaining()) {
            length.duplicate().put(written);
        }
    }

    public static void glGetActiveUniformName(
        int program, int uniformIndex, int[] length, ByteBuffer uniformName) {
        String name = glGetActiveUniformName(program, uniformIndex);
        int written = writeGlString(name, uniformName);
        if (length != null && length.length > 0) {
            length[0] = written;
        }
    }

    public static String glGetActiveAttrib(int program, int index, IntBuffer size, IntBuffer type) {
        GlCompatService.ActiveAttributeInfo info =
            GlEmulation.get().activeAttributeInfo(program, index);
        if (info == null) {
            return "";
        }
        if (size != null && size.hasRemaining()) {
            size.duplicate().put(info.size());
        }
        if (type != null && type.hasRemaining()) {
            type.duplicate().put(info.type());
        }
        return info.name();
    }

    public static String glGetActiveAttrib(
        int program, int index, int maxLength, IntBuffer size, IntBuffer type) {
        return glStringForWrite(
            glGetActiveAttrib(program, index, size, type), maxLength);
    }

    public static void glGetActiveAttrib(
        int program, int index, IntBuffer length, IntBuffer size, IntBuffer type, ByteBuffer name) {
        GlCompatService.ActiveAttributeInfo info =
            GlEmulation.get().activeAttributeInfo(program, index);
        String resolved = info == null ? "" : info.name();
        int written = writeGlString(resolved, name);
        if (length != null && length.hasRemaining()) {
            length.duplicate().put(written);
        }
        if (size != null && size.hasRemaining()) {
            size.duplicate().put(info == null ? 0 : info.size());
        }
        if (type != null && type.hasRemaining()) {
            type.duplicate().put(info == null ? 0 : info.type());
        }
    }

    public static void glGetActiveAttrib(
        int program, int index, int[] length, int[] size, int[] type, ByteBuffer name) {
        GlCompatService.ActiveAttributeInfo info =
            GlEmulation.get().activeAttributeInfo(program, index);
        String resolved = info == null ? "" : info.name();
        int written = writeGlString(resolved, name);
        if (length != null && length.length > 0) {
            length[0] = written;
        }
        if (size != null && size.length > 0) {
            size[0] = info == null ? 0 : info.size();
        }
        if (type != null && type.length > 0) {
            type[0] = info == null ? 0 : info.type();
        }
    }

    public static String glGetActiveUniformBlockName(int program, int uniformBlockIndex) {
        GlCompatService.UniformBlockInfo info =
            GlEmulation.get().activeUniformBlockInfo(program, uniformBlockIndex);
        return info == null ? "" : info.name();
    }

    public static String glGetActiveUniformBlockName(
        int program, int uniformBlockIndex, int maxLength) {
        return glStringForWrite(
            glGetActiveUniformBlockName(program, uniformBlockIndex), maxLength);
    }

    public static void glGetActiveUniformBlockName(
        int program, int uniformBlockIndex, IntBuffer length, ByteBuffer uniformBlockName) {
        String name = glGetActiveUniformBlockName(program, uniformBlockIndex);
        int written = writeGlString(name, uniformBlockName);
        if (length != null && length.hasRemaining()) {
            length.duplicate().put(written);
        }
    }

    public static void glGetActiveUniformBlockName(
        int program, int uniformBlockIndex, int[] length, ByteBuffer uniformBlockName) {
        String name = glGetActiveUniformBlockName(program, uniformBlockIndex);
        int written = writeGlString(name, uniformBlockName);
        if (length != null && length.length > 0) {
            length[0] = written;
        }
    }

    public static int glGetActiveUniformBlocki(int program, int uniformBlockIndex, int pname) {
        return GlEmulation.get().getActiveUniformBlocki(program, uniformBlockIndex, pname);
    }

    public static void glGetActiveUniformBlockiv(
        int program, int uniformBlockIndex, int pname, IntBuffer params) {
        if (params == null || !params.hasRemaining()) {
            return;
        }
        int capacity = params.remaining();
        int outCount = pname == 0x8A43                          // ACTIVE_UNIFORM_INDICES
            ? Math.min(capacity,
                Math.max(0, GlEmulation.get().getActiveUniformBlocki(
                    program, uniformBlockIndex, 0x8A42)))
            : 1;
        if (outCount == 0) {
            return;
        }
        int[] values = new int[outCount];
        GlEmulation.get().getActiveUniformBlockiv(
            program, uniformBlockIndex, pname, values, 0);
        IntBuffer target = params.duplicate();
        for (int i = 0; i < outCount && target.hasRemaining(); ++i) {
            target.put(values[i]);
        }
    }

    public static void glGetActiveUniformBlockiv(
        int program, int uniformBlockIndex, int pname, int[] params) {
        if (params == null || params.length == 0) {
            return;
        }
        GlEmulation.get().getActiveUniformBlockiv(
            program, uniformBlockIndex, pname, params, 0);
    }

    public static int glGetActiveUniformsi(int program, int uniformIndex, int pname) {
        return GlEmulation.get().getActiveUniformsi(program, uniformIndex, pname);
    }

    public static void glGetActiveUniformsiv(
        int program, int[] uniformIndices, int pname, int[] params) {
        if (uniformIndices == null || params == null) {
            return;
        }
        GlEmulation.get().getActiveUniformsiv(
            program, uniformIndices, uniformIndices.length, pname, params, 0);
    }

    public static void glGetActiveUniformsiv(
        int program, IntBuffer uniformIndices, int pname, IntBuffer params) {
        if (uniformIndices == null || params == null || !uniformIndices.hasRemaining()) {
            return;
        }
        int count = uniformIndices.remaining();
        int[] indices = new int[count];
        IntBuffer source = uniformIndices.duplicate();
        for (int i = 0; i < count; ++i) {
            indices[i] = source.get();
        }
        int[] values = new int[count];
        GlEmulation.get().getActiveUniformsiv(program, indices, count, pname, values, 0);
        IntBuffer target = params.duplicate();
        for (int i = 0; i < count; ++i) {
            if (target.hasRemaining()) {
                target.put(values[i]);
            }
        }
    }

    public static int glGetUniformIndices(int program, CharSequence uniformName) {
        return uniformName == null
            ? -1 : GlEmulation.get().getUniformIndex(program, uniformName.toString());
    }

    public static void glGetUniformIndices(
        int program, CharSequence[] uniformNames, IntBuffer uniformIndices) {
        if (uniformNames == null || uniformIndices == null || !uniformIndices.hasRemaining()) {
            return;
        }
        IntBuffer target = uniformIndices.duplicate();
        for (int i = 0; i < uniformNames.length && target.hasRemaining(); ++i) {
            CharSequence name = uniformNames[i];
            target.put(name == null
                ? -1 : GlEmulation.get().getUniformIndex(program, name.toString()));
        }
    }

    public static void glGetUniformIndices(
        int program, PointerBuffer uniformNames, int[] uniformIndices) {
        if (uniformNames == null || uniformIndices == null) {
            return;
        }
        int count = Math.min(uniformNames.remaining(), uniformIndices.length);
        for (int i = 0; i < count; ++i) {
            uniformIndices[i] = GlEmulation.get().getUniformIndex(
                program, pointerCString(uniformNames.get(uniformNames.position() + i)));
        }
    }

    public static void glGetUniformIndices(
        int program, PointerBuffer uniformNames, IntBuffer uniformIndices) {
        if (uniformNames == null || uniformIndices == null || !uniformIndices.hasRemaining()) {
            return;
        }
        int count = Math.min(uniformNames.remaining(), uniformIndices.remaining());
        IntBuffer target = uniformIndices.duplicate();
        for (int i = 0; i < count; ++i) {
            target.put(GlEmulation.get().getUniformIndex(
                program, pointerCString(uniformNames.get(uniformNames.position() + i))));
        }
    }

    public static int glGetUniformBlockIndex(int program, ByteBuffer uniformBlockName) {
        return uniformBlockName == null
            ? -1 : glGetUniformBlockIndex(program, byteBufferString(uniformBlockName));
    }

    public static int glGetUniformi(int program, int location) {
        return GlEmulation.get().getUniformi(program, location);
    }

    public static float glGetUniformf(int program, int location) {
        return GlEmulation.get().getUniformf(program, location);
    }

    // ---- uniforms ----------------------------------------------------------

    public static void glUniform1i(int location, int value) {
        uniform1i(currentProgram(), location, value);
    }

    private static void uniform1i(CompatProgram program, int location, int value) {
        if (program == null) {
            return;
        }
        if (location >= 1_000_000) {
            GlEmulation.get().uniformSamplerUnit(program, location, value);
        } else {
            byte[] bytes = new byte[4];
            bytes[0] = (byte) value;
            bytes[1] = (byte) (value >> 8);
            bytes[2] = (byte) (value >> 16);
            bytes[3] = (byte) (value >> 24);
            GlEmulation.get().uniformBytes(program, location, bytes, 4);
        }
    }

    public static void glUniform1f(int location, float value) {
        uniformFloats(location, value);
    }

    public static void glUniform2f(int location, float x, float y) {
        uniformFloats(location, x, y);
    }

    public static void glUniform3f(int location, float x, float y, float z) {
        uniformFloats(location, x, y, z);
    }

    public static void glUniform4f(int location, float x, float y, float z, float w) {
        uniformFloats(location, x, y, z, w);
    }

    public static void glUniform1fv(int location, FloatBuffer value) {
        uniformFloatBuffer(location, value);
    }

    public static void glUniform2fv(int location, FloatBuffer value) {
        uniformFloatBuffer(location, value);
    }

    public static void glUniform3fv(int location, FloatBuffer value) {
        uniformFloatBuffer(location, value);
    }

    public static void glUniform4fv(int location, FloatBuffer value) {
        uniformFloatBuffer(location, value);
    }

    public static void glUniform1fv(int location, float[] value) {
        uniformFloatBuffer(location, value == null ? null : java.nio.ByteBuffer.allocateDirect(
            value.length * 4).asFloatBuffer().put(value).flip());
    }

    public static void glUniform2fv(int location, float[] value) {
        glUniform1fv(location, toDirect(value));
    }

    public static void glUniform3fv(int location, float[] value) {
        glUniform1fv(location, toDirect(value));
    }

    public static void glUniform4fv(int location, float[] value) {
        glUniform1fv(location, toDirect(value));
    }

    public static void glUniform1iv(int location, IntBuffer value) {
        uniformIntBuffer(location, value);
    }

    public static void glUniform1iv(int location, int[] value) {
        uniformIntBuffer(location, value == null ? null : java.nio.ByteBuffer.allocateDirect(
            value.length * 4).asIntBuffer().put(value).flip());
    }

    public static void glUniform1ui(int location, int value) {
        glUniform1i(location, value);
    }

    public static void glUniform2i(int location, int x, int y) {
        uniformInts(location, x, y);
    }

    public static void glUniform3i(int location, int x, int y, int z) {
        uniformInts(location, x, y, z);
    }

    public static void glUniform4i(int location, int x, int y, int z, int w) {
        uniformInts(location, x, y, z, w);
    }

    public static void glUniform2ui(int location, int x, int y) {
        uniformInts(location, x, y);
    }

    public static void glUniform3ui(int location, int x, int y, int z) {
        uniformInts(location, x, y, z);
    }

    public static void glUniform4ui(int location, int x, int y, int z, int w) {
        uniformInts(location, x, y, z, w);
    }

    public static void glUniform2iv(int location, IntBuffer value) {
        uniformIntBuffer(location, value);
    }

    public static void glUniform3iv(int location, IntBuffer value) {
        uniformIntBuffer(location, value);
    }

    public static void glUniform4iv(int location, IntBuffer value) {
        uniformIntBuffer(location, value);
    }

    public static void glUniform2uiv(int location, IntBuffer value) {
        uniformIntBuffer(location, value);
    }

    public static void glUniform3uiv(int location, IntBuffer value) {
        uniformIntBuffer(location, value);
    }

    public static void glUniform4uiv(int location, IntBuffer value) {
        uniformIntBuffer(location, value);
    }

    public static void glUniform2iv(int location, int[] value) {
        uniformIntBuffer(location, value == null ? null : java.nio.ByteBuffer.allocateDirect(
            value.length * 4).asIntBuffer().put(value).flip());
    }

    public static void glUniform3iv(int location, int[] value) {
        uniformIntBuffer(location, value == null ? null : java.nio.ByteBuffer.allocateDirect(
            value.length * 4).asIntBuffer().put(value).flip());
    }

    public static void glUniform4iv(int location, int[] value) {
        uniformIntBuffer(location, value == null ? null : java.nio.ByteBuffer.allocateDirect(
            value.length * 4).asIntBuffer().put(value).flip());
    }

    public static void glUniform2uiv(int location, int[] value) {
        uniformIntBuffer(location, value == null ? null : java.nio.ByteBuffer.allocateDirect(
            value.length * 4).asIntBuffer().put(value).flip());
    }

    public static void glUniform3uiv(int location, int[] value) {
        uniformIntBuffer(location, value == null ? null : java.nio.ByteBuffer.allocateDirect(
            value.length * 4).asIntBuffer().put(value).flip());
    }

    public static void glUniform4uiv(int location, int[] value) {
        uniformIntBuffer(location, value == null ? null : java.nio.ByteBuffer.allocateDirect(
            value.length * 4).asIntBuffer().put(value).flip());
    }

    public static void glUniformMatrix2fv(int location, boolean transpose, FloatBuffer value) {
        uniformMatrix(location, transpose, value, 2);
    }

    public static void glUniformMatrix3fv(int location, boolean transpose, FloatBuffer value) {
        uniformMatrix(location, transpose, value, 3);
    }

    public static void glUniformMatrix4fv(int location, boolean transpose, FloatBuffer value) {
        uniformMatrix(location, transpose, value, 4);
    }

    public static void glUniformMatrix2fv(int location, boolean transpose, float[] value) {
        uniformMatrix(location, transpose, toDirect(value), 2);
    }

    public static void glUniformMatrix3fv(int location, boolean transpose, float[] value) {
        uniformMatrix(location, transpose, toDirect(value), 3);
    }

    public static void glUniformMatrix4fv(int location, boolean transpose, float[] value) {
        uniformMatrix(location, transpose, toDirect(value), 4);
    }


    // ---- direct-state-access uniforms (GL 4.1 core) -------------------------

    public static void glProgramUniform1i(int program, int location, int v0) {
        CompatProgram target = dsaProgram(program);
        if (target == null) {
            return;
        }
        uniform1i(target, location, v0);
    }
    public static void glProgramUniform2i(int program, int location, int v0, int v1) {
        CompatProgram target = dsaProgram(program);
        if (target == null) {
            return;
        }
        uniformInts(target, location, v0, v1);
    }
    public static void glProgramUniform3i(int program, int location, int v0, int v1, int v2) {
        CompatProgram target = dsaProgram(program);
        if (target == null) {
            return;
        }
        uniformInts(target, location, v0, v1, v2);
    }
    public static void glProgramUniform4i(int program, int location, int v0, int v1, int v2, int v3) {
        CompatProgram target = dsaProgram(program);
        if (target == null) {
            return;
        }
        uniformInts(target, location, v0, v1, v2, v3);
    }
    public static void glProgramUniform1ui(int program, int location, int v0) {
        CompatProgram target = dsaProgram(program);
        if (target == null) {
            return;
        }
        uniform1i(target, location, v0);
    }
    public static void glProgramUniform2ui(int program, int location, int v0, int v1) {
        CompatProgram target = dsaProgram(program);
        if (target == null) {
            return;
        }
        uniformInts(target, location, v0, v1);
    }
    public static void glProgramUniform3ui(int program, int location, int v0, int v1, int v2) {
        CompatProgram target = dsaProgram(program);
        if (target == null) {
            return;
        }
        uniformInts(target, location, v0, v1, v2);
    }
    public static void glProgramUniform4ui(int program, int location, int v0, int v1, int v2, int v3) {
        CompatProgram target = dsaProgram(program);
        if (target == null) {
            return;
        }
        uniformInts(target, location, v0, v1, v2, v3);
    }
    public static void glProgramUniform1f(int program, int location, float v0) {
        CompatProgram target = dsaProgram(program);
        if (target == null) {
            return;
        }
        uniformFloats(target, location, v0);
    }
    public static void glProgramUniform2f(int program, int location, float v0, float v1) {
        CompatProgram target = dsaProgram(program);
        if (target == null) {
            return;
        }
        uniformFloats(target, location, v0, v1);
    }
    public static void glProgramUniform3f(int program, int location, float v0, float v1, float v2) {
        CompatProgram target = dsaProgram(program);
        if (target == null) {
            return;
        }
        uniformFloats(target, location, v0, v1, v2);
    }
    public static void glProgramUniform4f(int program, int location, float v0, float v1, float v2, float v3) {
        CompatProgram target = dsaProgram(program);
        if (target == null) {
            return;
        }
        uniformFloats(target, location, v0, v1, v2, v3);
    }
    public static void glProgramUniform1d(int program, int location, double v0) {
        CompatProgram target = dsaProgram(program);
        if (target == null) {
            return;
        }
        uniformFloats(target, location, (float) v0);
    }
    public static void glProgramUniform2d(int program, int location, double v0, double v1) {
        CompatProgram target = dsaProgram(program);
        if (target == null) {
            return;
        }
        uniformFloats(target, location, (float) v0, (float) v1);
    }
    public static void glProgramUniform3d(int program, int location, double v0, double v1, double v2) {
        CompatProgram target = dsaProgram(program);
        if (target == null) {
            return;
        }
        uniformFloats(target, location, (float) v0, (float) v1, (float) v2);
    }
    public static void glProgramUniform4d(int program, int location, double v0, double v1, double v2, double v3) {
        CompatProgram target = dsaProgram(program);
        if (target == null) {
            return;
        }
        uniformFloats(target, location, (float) v0, (float) v1, (float) v2, (float) v3);
    }
    public static void glProgramUniform1iv(int program, int location, IntBuffer value) {
        CompatProgram target = dsaProgram(program);
        if (target == null) {
            return;
        }
        uniformIntBuffer(target, location, value);
    }
    public static void glProgramUniform2iv(int program, int location, IntBuffer value) {
        CompatProgram target = dsaProgram(program);
        if (target == null) {
            return;
        }
        uniformIntBuffer(target, location, value);
    }
    public static void glProgramUniform3iv(int program, int location, IntBuffer value) {
        CompatProgram target = dsaProgram(program);
        if (target == null) {
            return;
        }
        uniformIntBuffer(target, location, value);
    }
    public static void glProgramUniform4iv(int program, int location, IntBuffer value) {
        CompatProgram target = dsaProgram(program);
        if (target == null) {
            return;
        }
        uniformIntBuffer(target, location, value);
    }
    public static void glProgramUniform1uiv(int program, int location, IntBuffer value) {
        CompatProgram target = dsaProgram(program);
        if (target == null) {
            return;
        }
        uniformIntBuffer(target, location, value);
    }
    public static void glProgramUniform2uiv(int program, int location, IntBuffer value) {
        CompatProgram target = dsaProgram(program);
        if (target == null) {
            return;
        }
        uniformIntBuffer(target, location, value);
    }
    public static void glProgramUniform3uiv(int program, int location, IntBuffer value) {
        CompatProgram target = dsaProgram(program);
        if (target == null) {
            return;
        }
        uniformIntBuffer(target, location, value);
    }
    public static void glProgramUniform4uiv(int program, int location, IntBuffer value) {
        CompatProgram target = dsaProgram(program);
        if (target == null) {
            return;
        }
        uniformIntBuffer(target, location, value);
    }
    public static void glProgramUniform1fv(int program, int location, FloatBuffer value) {
        CompatProgram target = dsaProgram(program);
        if (target == null) {
            return;
        }
        uniformFloatBuffer(target, location, value);
    }
    public static void glProgramUniform2fv(int program, int location, FloatBuffer value) {
        CompatProgram target = dsaProgram(program);
        if (target == null) {
            return;
        }
        uniformFloatBuffer(target, location, value);
    }
    public static void glProgramUniform3fv(int program, int location, FloatBuffer value) {
        CompatProgram target = dsaProgram(program);
        if (target == null) {
            return;
        }
        uniformFloatBuffer(target, location, value);
    }
    public static void glProgramUniform4fv(int program, int location, FloatBuffer value) {
        CompatProgram target = dsaProgram(program);
        if (target == null) {
            return;
        }
        uniformFloatBuffer(target, location, value);
    }
    public static void glProgramUniform1dv(int program, int location, DoubleBuffer value) {
        CompatProgram target = dsaProgram(program);
        if (target == null) {
            return;
        }
        uniformFloatBuffer(target, location, doubleBufferToFloat(value));
    }
    public static void glProgramUniform2dv(int program, int location, DoubleBuffer value) {
        CompatProgram target = dsaProgram(program);
        if (target == null) {
            return;
        }
        uniformFloatBuffer(target, location, doubleBufferToFloat(value));
    }
    public static void glProgramUniform3dv(int program, int location, DoubleBuffer value) {
        CompatProgram target = dsaProgram(program);
        if (target == null) {
            return;
        }
        uniformFloatBuffer(target, location, doubleBufferToFloat(value));
    }
    public static void glProgramUniform4dv(int program, int location, DoubleBuffer value) {
        CompatProgram target = dsaProgram(program);
        if (target == null) {
            return;
        }
        uniformFloatBuffer(target, location, doubleBufferToFloat(value));
    }
    public static void glProgramUniform1iv(int program, int location, int[] value) {
        CompatProgram target = dsaProgram(program);
        if (target == null) {
            return;
        }
        uniformIntBuffer(target, location, toDirect(value));
    }
    public static void glProgramUniform2iv(int program, int location, int[] value) {
        CompatProgram target = dsaProgram(program);
        if (target == null) {
            return;
        }
        uniformIntBuffer(target, location, toDirect(value));
    }
    public static void glProgramUniform3iv(int program, int location, int[] value) {
        CompatProgram target = dsaProgram(program);
        if (target == null) {
            return;
        }
        uniformIntBuffer(target, location, toDirect(value));
    }
    public static void glProgramUniform4iv(int program, int location, int[] value) {
        CompatProgram target = dsaProgram(program);
        if (target == null) {
            return;
        }
        uniformIntBuffer(target, location, toDirect(value));
    }
    public static void glProgramUniform1uiv(int program, int location, int[] value) {
        CompatProgram target = dsaProgram(program);
        if (target == null) {
            return;
        }
        uniformIntBuffer(target, location, toDirect(value));
    }
    public static void glProgramUniform2uiv(int program, int location, int[] value) {
        CompatProgram target = dsaProgram(program);
        if (target == null) {
            return;
        }
        uniformIntBuffer(target, location, toDirect(value));
    }
    public static void glProgramUniform3uiv(int program, int location, int[] value) {
        CompatProgram target = dsaProgram(program);
        if (target == null) {
            return;
        }
        uniformIntBuffer(target, location, toDirect(value));
    }
    public static void glProgramUniform4uiv(int program, int location, int[] value) {
        CompatProgram target = dsaProgram(program);
        if (target == null) {
            return;
        }
        uniformIntBuffer(target, location, toDirect(value));
    }
    public static void glProgramUniform1fv(int program, int location, float[] value) {
        CompatProgram target = dsaProgram(program);
        if (target == null) {
            return;
        }
        uniformFloatBuffer(target, location, toDirect(value));
    }
    public static void glProgramUniform2fv(int program, int location, float[] value) {
        CompatProgram target = dsaProgram(program);
        if (target == null) {
            return;
        }
        uniformFloatBuffer(target, location, toDirect(value));
    }
    public static void glProgramUniform3fv(int program, int location, float[] value) {
        CompatProgram target = dsaProgram(program);
        if (target == null) {
            return;
        }
        uniformFloatBuffer(target, location, toDirect(value));
    }
    public static void glProgramUniform4fv(int program, int location, float[] value) {
        CompatProgram target = dsaProgram(program);
        if (target == null) {
            return;
        }
        uniformFloatBuffer(target, location, toDirect(value));
    }
    public static void glProgramUniform1dv(int program, int location, double[] value) {
        CompatProgram target = dsaProgram(program);
        if (target == null) {
            return;
        }
        uniformFloatBuffer(target, location, doubleArrayToFloat(value));
    }
    public static void glProgramUniform2dv(int program, int location, double[] value) {
        CompatProgram target = dsaProgram(program);
        if (target == null) {
            return;
        }
        uniformFloatBuffer(target, location, doubleArrayToFloat(value));
    }
    public static void glProgramUniform3dv(int program, int location, double[] value) {
        CompatProgram target = dsaProgram(program);
        if (target == null) {
            return;
        }
        uniformFloatBuffer(target, location, doubleArrayToFloat(value));
    }
    public static void glProgramUniform4dv(int program, int location, double[] value) {
        CompatProgram target = dsaProgram(program);
        if (target == null) {
            return;
        }
        uniformFloatBuffer(target, location, doubleArrayToFloat(value));
    }
    public static void glProgramUniformMatrix2fv(int program, int location, boolean transpose, FloatBuffer value) {
        CompatProgram target = dsaProgram(program);
        if (target == null) {
            return;
        }
        uniformMatrix(target, location, transpose, value, 2, 2);
    }
    public static void glProgramUniformMatrix2dv(int program, int location, boolean transpose, DoubleBuffer value) {
        CompatProgram target = dsaProgram(program);
        if (target == null) {
            return;
        }
        uniformMatrix(target, location, transpose, doubleBufferToFloat(value), 2, 2);
    }
    public static void glProgramUniformMatrix3fv(int program, int location, boolean transpose, FloatBuffer value) {
        CompatProgram target = dsaProgram(program);
        if (target == null) {
            return;
        }
        uniformMatrix(target, location, transpose, value, 3, 3);
    }
    public static void glProgramUniformMatrix3dv(int program, int location, boolean transpose, DoubleBuffer value) {
        CompatProgram target = dsaProgram(program);
        if (target == null) {
            return;
        }
        uniformMatrix(target, location, transpose, doubleBufferToFloat(value), 3, 3);
    }
    public static void glProgramUniformMatrix4fv(int program, int location, boolean transpose, FloatBuffer value) {
        CompatProgram target = dsaProgram(program);
        if (target == null) {
            return;
        }
        uniformMatrix(target, location, transpose, value, 4, 4);
    }
    public static void glProgramUniformMatrix4dv(int program, int location, boolean transpose, DoubleBuffer value) {
        CompatProgram target = dsaProgram(program);
        if (target == null) {
            return;
        }
        uniformMatrix(target, location, transpose, doubleBufferToFloat(value), 4, 4);
    }
    public static void glProgramUniformMatrix2x3fv(int program, int location, boolean transpose, FloatBuffer value) {
        CompatProgram target = dsaProgram(program);
        if (target == null) {
            return;
        }
        uniformMatrix(target, location, transpose, value, 2, 3);
    }
    public static void glProgramUniformMatrix2x3dv(int program, int location, boolean transpose, DoubleBuffer value) {
        CompatProgram target = dsaProgram(program);
        if (target == null) {
            return;
        }
        uniformMatrix(target, location, transpose, doubleBufferToFloat(value), 2, 3);
    }
    public static void glProgramUniformMatrix3x2fv(int program, int location, boolean transpose, FloatBuffer value) {
        CompatProgram target = dsaProgram(program);
        if (target == null) {
            return;
        }
        uniformMatrix(target, location, transpose, value, 3, 2);
    }
    public static void glProgramUniformMatrix3x2dv(int program, int location, boolean transpose, DoubleBuffer value) {
        CompatProgram target = dsaProgram(program);
        if (target == null) {
            return;
        }
        uniformMatrix(target, location, transpose, doubleBufferToFloat(value), 3, 2);
    }
    public static void glProgramUniformMatrix2x4fv(int program, int location, boolean transpose, FloatBuffer value) {
        CompatProgram target = dsaProgram(program);
        if (target == null) {
            return;
        }
        uniformMatrix(target, location, transpose, value, 2, 4);
    }
    public static void glProgramUniformMatrix2x4dv(int program, int location, boolean transpose, DoubleBuffer value) {
        CompatProgram target = dsaProgram(program);
        if (target == null) {
            return;
        }
        uniformMatrix(target, location, transpose, doubleBufferToFloat(value), 2, 4);
    }
    public static void glProgramUniformMatrix4x2fv(int program, int location, boolean transpose, FloatBuffer value) {
        CompatProgram target = dsaProgram(program);
        if (target == null) {
            return;
        }
        uniformMatrix(target, location, transpose, value, 4, 2);
    }
    public static void glProgramUniformMatrix4x2dv(int program, int location, boolean transpose, DoubleBuffer value) {
        CompatProgram target = dsaProgram(program);
        if (target == null) {
            return;
        }
        uniformMatrix(target, location, transpose, doubleBufferToFloat(value), 4, 2);
    }
    public static void glProgramUniformMatrix3x4fv(int program, int location, boolean transpose, FloatBuffer value) {
        CompatProgram target = dsaProgram(program);
        if (target == null) {
            return;
        }
        uniformMatrix(target, location, transpose, value, 3, 4);
    }
    public static void glProgramUniformMatrix3x4dv(int program, int location, boolean transpose, DoubleBuffer value) {
        CompatProgram target = dsaProgram(program);
        if (target == null) {
            return;
        }
        uniformMatrix(target, location, transpose, doubleBufferToFloat(value), 3, 4);
    }
    public static void glProgramUniformMatrix4x3fv(int program, int location, boolean transpose, FloatBuffer value) {
        CompatProgram target = dsaProgram(program);
        if (target == null) {
            return;
        }
        uniformMatrix(target, location, transpose, value, 4, 3);
    }
    public static void glProgramUniformMatrix4x3dv(int program, int location, boolean transpose, DoubleBuffer value) {
        CompatProgram target = dsaProgram(program);
        if (target == null) {
            return;
        }
        uniformMatrix(target, location, transpose, doubleBufferToFloat(value), 4, 3);
    }
    public static void glProgramUniformMatrix2fv(int program, int location, boolean transpose, float[] value) {
        CompatProgram target = dsaProgram(program);
        if (target == null) {
            return;
        }
        uniformMatrix(target, location, transpose, toDirect(value), 2, 2);
    }
    public static void glProgramUniformMatrix3fv(int program, int location, boolean transpose, float[] value) {
        CompatProgram target = dsaProgram(program);
        if (target == null) {
            return;
        }
        uniformMatrix(target, location, transpose, toDirect(value), 3, 3);
    }
    public static void glProgramUniformMatrix4fv(int program, int location, boolean transpose, float[] value) {
        CompatProgram target = dsaProgram(program);
        if (target == null) {
            return;
        }
        uniformMatrix(target, location, transpose, toDirect(value), 4, 4);
    }
    public static void glProgramUniformMatrix2x3fv(int program, int location, boolean transpose, float[] value) {
        CompatProgram target = dsaProgram(program);
        if (target == null) {
            return;
        }
        uniformMatrix(target, location, transpose, toDirect(value), 2, 3);
    }
    public static void glProgramUniformMatrix3x2fv(int program, int location, boolean transpose, float[] value) {
        CompatProgram target = dsaProgram(program);
        if (target == null) {
            return;
        }
        uniformMatrix(target, location, transpose, toDirect(value), 3, 2);
    }
    public static void glProgramUniformMatrix2x4fv(int program, int location, boolean transpose, float[] value) {
        CompatProgram target = dsaProgram(program);
        if (target == null) {
            return;
        }
        uniformMatrix(target, location, transpose, toDirect(value), 2, 4);
    }
    public static void glProgramUniformMatrix4x2fv(int program, int location, boolean transpose, float[] value) {
        CompatProgram target = dsaProgram(program);
        if (target == null) {
            return;
        }
        uniformMatrix(target, location, transpose, toDirect(value), 4, 2);
    }
    public static void glProgramUniformMatrix3x4fv(int program, int location, boolean transpose, float[] value) {
        CompatProgram target = dsaProgram(program);
        if (target == null) {
            return;
        }
        uniformMatrix(target, location, transpose, toDirect(value), 3, 4);
    }
    public static void glProgramUniformMatrix4x3fv(int program, int location, boolean transpose, float[] value) {
        CompatProgram target = dsaProgram(program);
        if (target == null) {
            return;
        }
        uniformMatrix(target, location, transpose, toDirect(value), 4, 3);
    }
    public static void glProgramUniformMatrix2dv(int program, int location, boolean transpose, double[] value) {
        CompatProgram target = dsaProgram(program);
        if (target == null) {
            return;
        }
        uniformMatrix(target, location, transpose, doubleArrayToFloat(value), 2, 2);
    }
    public static void glProgramUniformMatrix3dv(int program, int location, boolean transpose, double[] value) {
        CompatProgram target = dsaProgram(program);
        if (target == null) {
            return;
        }
        uniformMatrix(target, location, transpose, doubleArrayToFloat(value), 3, 3);
    }
    public static void glProgramUniformMatrix4dv(int program, int location, boolean transpose, double[] value) {
        CompatProgram target = dsaProgram(program);
        if (target == null) {
            return;
        }
        uniformMatrix(target, location, transpose, doubleArrayToFloat(value), 4, 4);
    }
    public static void glProgramUniformMatrix2x3dv(int program, int location, boolean transpose, double[] value) {
        CompatProgram target = dsaProgram(program);
        if (target == null) {
            return;
        }
        uniformMatrix(target, location, transpose, doubleArrayToFloat(value), 2, 3);
    }
    public static void glProgramUniformMatrix3x2dv(int program, int location, boolean transpose, double[] value) {
        CompatProgram target = dsaProgram(program);
        if (target == null) {
            return;
        }
        uniformMatrix(target, location, transpose, doubleArrayToFloat(value), 3, 2);
    }
    public static void glProgramUniformMatrix2x4dv(int program, int location, boolean transpose, double[] value) {
        CompatProgram target = dsaProgram(program);
        if (target == null) {
            return;
        }
        uniformMatrix(target, location, transpose, doubleArrayToFloat(value), 2, 4);
    }
    public static void glProgramUniformMatrix4x2dv(int program, int location, boolean transpose, double[] value) {
        CompatProgram target = dsaProgram(program);
        if (target == null) {
            return;
        }
        uniformMatrix(target, location, transpose, doubleArrayToFloat(value), 4, 2);
    }
    public static void glProgramUniformMatrix3x4dv(int program, int location, boolean transpose, double[] value) {
        CompatProgram target = dsaProgram(program);
        if (target == null) {
            return;
        }
        uniformMatrix(target, location, transpose, doubleArrayToFloat(value), 3, 4);
    }
    public static void glProgramUniformMatrix4x3dv(int program, int location, boolean transpose, double[] value) {
        CompatProgram target = dsaProgram(program);
        if (target == null) {
            return;
        }
        uniformMatrix(target, location, transpose, doubleArrayToFloat(value), 4, 3);
    }

    // ---- attributes and draws ----------------------------------------------

    public static void glEnableVertexAttribArray(int index) {
        GlEmulation.get().setVertexAttribArray(currentVertexArray(), index, true);
    }

    public static void glDisableVertexAttribArray(int index) {
        GlEmulation.get().setVertexAttribArray(currentVertexArray(), index, false);
    }

    public static void glVertexAttribPointer(
        int index, int size, int type, boolean normalized, int stride, ByteBuffer pointer) {
        recordPointer(index, size, type, normalized, false, stride, pointer.position());
    }

    public static void glVertexAttribPointer(
        int index, int size, int type, boolean normalized, int stride, long pointer) {
        recordPointer(index, size, type, normalized, false, stride, pointer);
    }

    public static void glVertexAttribPointer(
        int index, int size, int type, boolean normalized, int stride, FloatBuffer pointer) {
        recordPointer(index, size, type, normalized, false, stride, 0);
    }

    public static void glVertexAttribPointer(
        int index, int size, int type, boolean normalized, int stride, IntBuffer pointer) {
        recordPointer(index, size, type, normalized, false, stride, 0);
    }

    public static void glVertexAttribPointer(
        int index, int size, int type, boolean normalized, int stride, java.nio.ShortBuffer pointer) {
        recordPointer(index, size, type, normalized, false, stride, 0);
    }

    public static void glVertexAttribIPointer(
        int index, int size, int type, int stride, ByteBuffer pointer) {
        recordPointer(index, size, type, false, true, stride, pointer.position());
    }

    public static void glVertexAttribIPointer(
        int index, int size, int type, int stride, long pointer) {
        recordPointer(index, size, type, false, true, stride, pointer);
    }

    public static void glBindVertexArray(int array) {
        GlEmulation.get().bindVertexArrayForDraw(array);
    }

    public static int glGenVertexArrays() {
        return GlEmulation.get().genVertexArray();
    }

    public static void glGenVertexArrays(IntBuffer arrays) {
        if (arrays == null) {
            return;
        }
        IntBuffer target = arrays.duplicate();
        while (target.hasRemaining()) {
            target.put(GlEmulation.get().genVertexArray());
        }
    }

    public static void glGenVertexArrays(int[] arrays) {
        if (arrays != null) {
            for (int i = 0; i < arrays.length; ++i) {
                arrays[i] = GlEmulation.get().genVertexArray();
            }
        }
    }

    public static void glDeleteVertexArrays(int array) {
        GlEmulation.get().deleteVertexArray(array);
    }

    public static void glDeleteVertexArrays(IntBuffer arrays) {
        if (arrays == null) {
            return;
        }
        IntBuffer target = arrays.duplicate();
        while (target.hasRemaining()) {
            GlEmulation.get().deleteVertexArray(target.get());
        }
    }

    public static void glDeleteVertexArrays(int[] arrays) {
        if (arrays != null) {
            for (int array : arrays) {
                GlEmulation.get().deleteVertexArray(array);
            }
        }
    }

    public static boolean glIsVertexArray(int array) {
        return GlEmulation.get().isVertexArray(array);
    }

    public static void glDrawArrays(int mode, int first, int count) {
        GlEmulation.get().drawArrays(mode, first, count);
    }

    public static void glDrawElements(int mode, int count, int type, long indices) {
        GlEmulation.get().drawElements(mode, count, type, indices, 0, 1);
    }

    public static void glDrawElements(int mode, ByteBuffer indices) {
        int count = indices == null ? 0 : indices.remaining();
        GlEmulation.get().drawElementsClient(
            mode, count, GLFormatMap.GL_UNSIGNED_BYTE, indices, 0, 1);
    }

    public static void glDrawElements(int mode, int count, int type, ByteBuffer indices) {
        GlEmulation.get().drawElementsClient(mode, count, type, indices, 0, 1);
    }

    public static void glDrawElements(int mode, java.nio.ShortBuffer indices) {
        int count = indices == null ? 0 : indices.remaining();
        GlEmulation.get().drawElementsClient(
            mode, count, GLFormatMap.GL_UNSIGNED_SHORT,
            count == 0 ? null : shortBytes(indices), 0, 1);
    }

    public static void glDrawElements(int mode, IntBuffer indices) {
        int count = indices == null ? 0 : indices.remaining();
        GlEmulation.get().drawElementsClient(
            mode, count, GLFormatMap.GL_UNSIGNED_INT,
            count == 0 ? null : intBytes(indices), 0, 1);
    }

    public static void glDrawElementsInstanced(
        int mode, int count, int type, long indices, int instances) {
        GlEmulation.get().drawElements(mode, count, type, indices, 0, instances);
    }

    public static void glDrawElementsInstanced(
        int mode, int type, ByteBuffer indices, int instances) {
        int count = elementCount(indices, type);
        GlEmulation.get().drawElementsClient(mode, count, type, indices, 0, instances);
    }

    public static void glDrawElementsInstanced(
        int mode, ByteBuffer indices, int instances) {
        int count = indices == null ? 0 : indices.remaining();
        GlEmulation.get().drawElementsClient(
            mode, count, GLFormatMap.GL_UNSIGNED_BYTE, indices, 0, instances);
    }

    public static void glDrawElementsInstanced(
        int mode, java.nio.ShortBuffer indices, int instances) {
        int count = indices == null ? 0 : indices.remaining();
        GlEmulation.get().drawElementsClient(
            mode, count, GLFormatMap.GL_UNSIGNED_SHORT,
            count == 0 ? null : shortBytes(indices), 0, instances);
    }

    public static void glDrawElementsInstanced(
        int mode, IntBuffer indices, int instances) {
        int count = indices == null ? 0 : indices.remaining();
        GlEmulation.get().drawElementsClient(
            mode, count, GLFormatMap.GL_UNSIGNED_INT,
            count == 0 ? null : intBytes(indices), 0, instances);
    }

    public static void glDrawArraysInstanced(int mode, int first, int count, int instances) {
        GlEmulation.get().drawArraysInstanced(mode, first, count, instances);
    }

    public static void glDrawElementsBaseVertex(
        int mode, int count, int type, long indices, int baseVertex) {
        GlEmulation.get().drawElements(mode, count, type, indices, baseVertex, 1);
    }

    public static void glDrawElementsBaseVertex(
        int mode, int type, ByteBuffer indices, int baseVertex) {
        int count = elementCount(indices, type);
        GlEmulation.get().drawElementsClient(mode, count, type, indices, baseVertex, 1);
    }

    public static void glDrawElementsBaseVertex(
        int mode, ByteBuffer indices, int baseVertex) {
        int count = indices == null ? 0 : indices.remaining();
        GlEmulation.get().drawElementsClient(
            mode, count, GLFormatMap.GL_UNSIGNED_BYTE, indices, baseVertex, 1);
    }

    public static void glDrawElementsBaseVertex(
        int mode, java.nio.ShortBuffer indices, int baseVertex) {
        int count = indices == null ? 0 : indices.remaining();
        GlEmulation.get().drawElementsClient(
            mode, count, GLFormatMap.GL_UNSIGNED_SHORT,
            count == 0 ? null : shortBytes(indices), baseVertex, 1);
    }

    public static void glDrawElementsBaseVertex(
        int mode, IntBuffer indices, int baseVertex) {
        int count = indices == null ? 0 : indices.remaining();
        GlEmulation.get().drawElementsClient(
            mode, count, GLFormatMap.GL_UNSIGNED_INT,
            count == 0 ? null : intBytes(indices), baseVertex, 1);
    }

    public static void nglDrawElementsBaseVertex(
        int mode, int count, int type, long indices, int baseVertex) {
        GlEmulation.get().drawElements(mode, count, type, indices, baseVertex, 1);
    }

    public static void glDrawElementsInstancedBaseVertex(
        int mode, int count, int type, long indices, int baseVertex, int instances) {
        GlEmulation.get().drawElements(mode, count, type, indices, baseVertex, instances);
    }

    public static void glDrawElementsInstancedBaseVertex(
        int mode, int type, ByteBuffer indices, int baseVertex, int instances) {
        int count = elementCount(indices, type);
        GlEmulation.get().drawElementsClient(
            mode, count, type, indices, baseVertex, instances);
    }

    public static void glDrawElementsInstancedBaseVertex(
        int mode, ByteBuffer indices, int baseVertex, int instances) {
        int count = indices == null ? 0 : indices.remaining();
        GlEmulation.get().drawElementsClient(
            mode, count, GLFormatMap.GL_UNSIGNED_BYTE, indices, baseVertex, instances);
    }

    public static void glDrawElementsInstancedBaseVertex(
        int mode, java.nio.ShortBuffer indices, int baseVertex, int instances) {
        int count = indices == null ? 0 : indices.remaining();
        GlEmulation.get().drawElementsClient(
            mode, count, GLFormatMap.GL_UNSIGNED_SHORT,
            count == 0 ? null : shortBytes(indices), baseVertex, instances);
    }

    public static void glDrawElementsInstancedBaseVertex(
        int mode, IntBuffer indices, int baseVertex, int instances) {
        int count = indices == null ? 0 : indices.remaining();
        GlEmulation.get().drawElementsClient(
            mode, count, GLFormatMap.GL_UNSIGNED_INT,
            count == 0 ? null : intBytes(indices), baseVertex, instances);
    }

    public static void nglDrawArraysIndirect(int mode, long indirect) {
        GlEmulation.get().drawArraysIndirect(mode, indirect);
    }

    public static void glDrawArraysIndirect(int mode, long indirect) {
        GlEmulation.get().drawArraysIndirect(mode, indirect);
    }

    public static void glDrawArraysIndirect(int mode, ByteBuffer indirect) {
        ByteBuffer direct = directCopy(indirect);
        drawArraysIndirectClient(mode, direct);
    }

    public static void glDrawArraysIndirect(int mode, IntBuffer indirect) {
        ByteBuffer direct = directCopy(intBytes(indirect));
        drawArraysIndirectClient(mode, direct);
    }

    public static void glDrawArraysIndirect(int mode, int[] indirect) {
        ByteBuffer direct = directCopy(intBytes(indirect));
        drawArraysIndirectClient(mode, direct);
    }

    private static void drawArraysIndirectClient(int mode, ByteBuffer direct) {
        long address = direct == null ? 0L : MemoryUtil.memAddress(direct);
        withClientIndirectBuffer(() -> GlEmulation.get().drawArraysIndirect(mode, address));
    }

    public static void nglDrawElementsIndirect(
        int mode, int type, long indirect) {
        GlEmulation.get().drawElementsIndirect(mode, type, indirect);
    }

    public static void glDrawElementsIndirect(
        int mode, int type, long indirect) {
        GlEmulation.get().drawElementsIndirect(mode, type, indirect);
    }

    public static void glDrawElementsIndirect(
        int mode, int type, ByteBuffer indirect) {
        ByteBuffer direct = directCopy(indirect);
        drawElementsIndirectClient(mode, type, direct);
    }

    public static void glDrawElementsIndirect(
        int mode, int type, IntBuffer indirect) {
        ByteBuffer direct = directCopy(intBytes(indirect));
        drawElementsIndirectClient(mode, type, direct);
    }

    public static void glDrawElementsIndirect(
        int mode, int type, int[] indirect) {
        ByteBuffer direct = directCopy(intBytes(indirect));
        drawElementsIndirectClient(mode, type, direct);
    }

    private static void drawElementsIndirectClient(
        int mode, int type, ByteBuffer direct) {
        long address = direct == null ? 0L : MemoryUtil.memAddress(direct);
        withClientIndirectBuffer(() ->
            GlEmulation.get().drawElementsIndirect(mode, type, address));
    }

    public static void nglMultiDrawArraysIndirect(
        int mode, long indirect, int drawCount, int stride) {
        GlEmulation.get().multiDrawArraysIndirect(mode, indirect, drawCount, stride);
    }

    public static void glMultiDrawArraysIndirect(
        int mode, long indirect, int drawCount, int stride) {
        GlEmulation.get().multiDrawArraysIndirect(mode, indirect, drawCount, stride);
    }

    public static void glMultiDrawArraysIndirect(
        int mode, ByteBuffer indirect, int drawCount, int stride) {
        ByteBuffer direct = directCopy(indirect);
        multiDrawArraysIndirectClient(mode, direct, drawCount, stride);
    }

    public static void glMultiDrawArraysIndirect(
        int mode, IntBuffer indirect, int drawCount, int stride) {
        ByteBuffer direct = directCopy(intBytes(indirect));
        multiDrawArraysIndirectClient(mode, direct, drawCount, stride);
    }

    public static void glMultiDrawArraysIndirect(
        int mode, int[] indirect, int drawCount, int stride) {
        ByteBuffer direct = directCopy(intBytes(indirect));
        multiDrawArraysIndirectClient(mode, direct, drawCount, stride);
    }

    private static void multiDrawArraysIndirectClient(
        int mode, ByteBuffer direct, int drawCount, int stride) {
        long address = direct == null ? 0L : MemoryUtil.memAddress(direct);
        withClientIndirectBuffer(() -> GlEmulation.get().multiDrawArraysIndirect(
            mode, address, drawCount, stride));
    }

    public static void nglMultiDrawElementsIndirect(
        int mode, int type, long indirect, int drawCount, int stride) {
        GlEmulation.get().multiDrawElementsIndirect(mode, type, indirect, drawCount, stride);
    }

    public static void glMultiDrawElementsIndirect(
        int mode, int type, long indirect, int drawCount, int stride) {
        GlEmulation.get().multiDrawElementsIndirect(mode, type, indirect, drawCount, stride);
    }

    public static void glMultiDrawElementsIndirect(
        int mode, int type, ByteBuffer indices, int drawCount, int stride) {
        ByteBuffer direct = directCopy(indices);
        multiDrawElementsIndirectClient(mode, type, direct, drawCount, stride);
    }

    public static void glMultiDrawElementsIndirect(
        int mode, int type, IntBuffer indices, int drawCount, int stride) {
        ByteBuffer direct = directCopy(intBytes(indices));
        multiDrawElementsIndirectClient(mode, type, direct, drawCount, stride);
    }

    public static void glMultiDrawElementsIndirect(
        int mode, int type, int[] indices, int drawCount, int stride) {
        ByteBuffer direct = directCopy(intBytes(indices));
        multiDrawElementsIndirectClient(mode, type, direct, drawCount, stride);
    }

    private static int indexTypeShift(int type) {
        return type == GLFormatMap.GL_UNSIGNED_INT ? 2
            : type == GLFormatMap.GL_UNSIGNED_SHORT ? 1 : 0;
    }

    private static int elementCount(ByteBuffer indices, int type) {
        if (indices == null) {
            return 0;
        }
        return indices.remaining() >> indexTypeShift(type);
    }

    private static void multiDrawElementsIndirectClient(
        int mode, int type, ByteBuffer direct, int drawCount, int stride) {
        long address = direct == null ? 0L : MemoryUtil.memAddress(direct);
        withClientIndirectBuffer(() -> GlEmulation.get().multiDrawElementsIndirect(
            mode, type, address, drawCount, stride));
    }

    /**
     * Runs a client-memory indirect draw with the bound
     * GL_DRAW_INDIRECT_BUFFER temporarily detached, then restores it. The
     * backend treats the pointer argument as a buffer byte offset whenever
     * that target has a binding.
     */
    private static void withClientIndirectBuffer(Runnable draw) {
        GlEmulation emulation = GlEmulation.get();
        CompatBuffer saved = emulation.boundBuffer(0x8F3F);
        if (saved != null) {
            emulation.bindBuffer(0x8F3F, 0);
        }
        try {
            draw.run();
        } finally {
            if (saved != null) {
                emulation.bindBuffer(0x8F3F, saved.id);
            }
        }
    }

    /** Native multi-draw: batched geometry submission. */
    public static void nglMultiDrawElementsBaseVertex(
        int mode, long pCount, int type, long pIndices, int drawCount, long pBaseVertex) {
        GlEmulation.get().drawElementsMulti(mode, type, pCount, pIndices, drawCount, pBaseVertex);
    }

    public static void glMultiDrawElementsBaseVertex(
        int mode, IntBuffer count, int type, org.lwjgl.PointerBuffer indices, IntBuffer baseVertex) {
        GlEmulation.get().drawElementsMultiBaseVertex(mode, count, type, indices, baseVertex);
    }

    public static void glDrawBuffers(IntBuffer bufs) {
        if (bufs == null) {
            return;
        }
        int[] buffers = new int[bufs.remaining()];
        IntBuffer source = bufs.duplicate();
        for (int i = 0; i < buffers.length; ++i) {
            buffers[i] = source.get();
        }
        GlEmulation.get().drawBuffers(buffers);
    }

    public static void glDrawBuffers(int buf) {
        GlEmulation.get().drawBuffers(new int[] {buf});
    }

    /**
     * {@code GL32C.glDrawBuffers(int[])} as shader layers call it. LWJGL
     * declares the array overload on {@code GL20C}, but the rewrite table is
     * keyed by the exact owner the caller compiled against. Without this
     * overload the MRT setup silently took the generated no-op fallback, so
     * packed shaders only ever wrote their first target.
     */
    public static void glDrawBuffers(int[] bufs) {
        if (bufs != null) {
            GlEmulation.get().drawBuffers(bufs);
        }
    }

    // ---- framebuffers --------------------------------------------------------

    public static int glGenFramebuffers() {
        return GlEmulation.get().genFramebuffer();
    }

    public static void glGenFramebuffers(IntBuffer framebuffers) {
        if (framebuffers == null) {
            return;
        }
        IntBuffer target = framebuffers.duplicate();
        while (target.hasRemaining()) {
            target.put(GlEmulation.get().genFramebuffer());
        }
    }

    public static void glGenFramebuffers(int[] framebuffers) {
        if (framebuffers != null) {
            for (int i = 0; i < framebuffers.length; ++i) {
                framebuffers[i] = GlEmulation.get().genFramebuffer();
            }
        }
    }

    public static void glDeleteFramebuffers(int framebuffer) {
        GlEmulation.get().deleteFramebuffer(framebuffer);
    }

    public static void glDeleteFramebuffers(IntBuffer framebuffers) {
        if (framebuffers == null) {
            return;
        }
        IntBuffer target = framebuffers.duplicate();
        while (target.hasRemaining()) {
            GlEmulation.get().deleteFramebuffer(target.get());
        }
    }

    public static void glDeleteFramebuffers(int[] framebuffers) {
        if (framebuffers != null) {
            for (int framebuffer : framebuffers) {
                GlEmulation.get().deleteFramebuffer(framebuffer);
            }
        }
    }

    public static void glBindFramebuffer(int target, int framebuffer) {
        GlEmulation.get().bindFramebuffer(target, framebuffer);
    }

    public static int glCheckFramebufferStatus(int target) {
        return GlEmulation.get().checkFramebufferStatus(target);
    }

    public static boolean glIsFramebuffer(int framebuffer) {
        return GlEmulation.get().isFramebuffer(framebuffer);
    }

    public static void glFramebufferTexture2D(
        int target, int attachment, int textarget, int texture, int level) {
        GlEmulation.get().framebufferTexture2D(target, attachment, texture, level);
    }

    public static void glFramebufferTexture1D(
        int target, int attachment, int textarget, int texture, int level) {
        glFramebufferTexture2D(target, attachment, textarget, texture, level);
    }

    public static void glFramebufferTexture3D(
        int target, int attachment, int textarget, int texture, int level, int layer) {
        glFramebufferTexture2D(target, attachment, textarget, texture, level);
    }

    public static void glFramebufferTextureLayer(
        int target, int attachment, int texture, int level, int layer) {
        if (layer != 0) {
            com.xgdt.dx11.glcompat.GlCompatLog.warnOnce(
                "fblayer",
                "glFramebufferTextureLayer layer {} approximated as layer 0",
                layer);
        }
        GlEmulation.get().framebufferTexture2D(target, attachment, texture, level);
    }

    public static void glFramebufferTexture(
        int target, int attachment, int texture, int level) {
        GlEmulation.get().framebufferTexture2D(target, attachment, texture, level);
    }

    public static void glFramebufferRenderbuffer(
        int target, int attachment, int renderbuffertarget, int renderbuffer) {
        GlEmulation.get().framebufferRenderbuffer(
            target, attachment, renderbuffertarget, renderbuffer);
    }

    public static int glCreateFramebuffers() {
        return GlEmulation.get().genFramebuffer();
    }

    public static void glCreateFramebuffers(IntBuffer framebuffers) {
        if (framebuffers == null) {
            return;
        }
        IntBuffer target = framebuffers.duplicate();
        while (target.hasRemaining()) {
            target.put(GlEmulation.get().genFramebuffer());
        }
    }

    public static void glCreateFramebuffers(int[] framebuffers) {
        if (framebuffers != null) {
            for (int i = 0; i < framebuffers.length; ++i) {
                framebuffers[i] = GlEmulation.get().genFramebuffer();
            }
        }
    }

    public static void glNamedFramebufferTexture(
        int framebuffer, int attachment, int texture, int level) {
        GlEmulation.get().framebufferTextureNamed(
            framebuffer, attachment, texture, level);
    }

    public static void glNamedFramebufferTextureLayer(
        int framebuffer, int attachment, int texture, int level, int layer) {
        if (layer != 0) {
            com.xgdt.dx11.glcompat.GlCompatLog.warnOnce(
                "fblayerdsa",
                "glNamedFramebufferTextureLayer layer {} approximated as layer 0",
                layer);
        }
        GlEmulation.get().framebufferTextureNamed(
            framebuffer, attachment, texture, level);
    }

    public static void glNamedFramebufferRenderbuffer(
        int framebuffer, int attachment, int renderbuffertarget, int renderbuffer) {
        GlEmulation.get().framebufferRenderbufferNamed(
            framebuffer, attachment, renderbuffertarget, renderbuffer);
    }

    public static void glNamedFramebufferDrawBuffer(int framebuffer, int mode) {
        GlEmulation.get().namedFramebufferDrawBuffer(framebuffer, mode);
    }

    public static void glNamedFramebufferDrawBuffers(int framebuffer, int buffer) {
        GlEmulation.get().namedFramebufferDrawBuffers(framebuffer, new int[] {buffer});
    }

    public static void glNamedFramebufferDrawBuffers(int framebuffer, IntBuffer buffers) {
        if (buffers == null) {
            return;
        }
        IntBuffer source = buffers.duplicate();
        int[] values = new int[source.remaining()];
        for (int i = 0; i < values.length; ++i) {
            values[i] = source.get();
        }
        GlEmulation.get().namedFramebufferDrawBuffers(framebuffer, values);
    }

    public static void glNamedFramebufferDrawBuffers(int framebuffer, int[] buffers) {
        GlEmulation.get().namedFramebufferDrawBuffers(
            framebuffer, buffers == null ? new int[0] : buffers);
    }

    public static void glNamedFramebufferReadBuffer(int framebuffer, int mode) {
        GlEmulation.get().namedFramebufferReadBuffer(framebuffer, mode);
    }

    public static int glCheckNamedFramebufferStatus(int framebuffer, int target) {
        if (target != GlEmulation.GL_FRAMEBUFFER
            && target != GlEmulation.GL_READ_FRAMEBUFFER
            && target != GlEmulation.GL_DRAW_FRAMEBUFFER) {
            GLError.raise(GLError.INVALID_ENUM);
            return 0;
        }
        return GlEmulation.get().checkNamedFramebufferStatus(framebuffer);
    }

    public static void glBlitNamedFramebuffer(
        int readFramebuffer, int drawFramebuffer,
        int srcX0, int srcY0, int srcX1, int srcY1,
        int dstX0, int dstY0, int dstX1, int dstY1, int mask, int filter) {
        GlEmulation.get().blitFramebufferBetween(
            readFramebuffer, drawFramebuffer,
            srcX0, srcY0, srcX1, srcY1, dstX0, dstY0, dstX1, dstY1, mask);
    }

    public static int glGetFramebufferAttachmentParameteri(
        int target, int attachment, int pname) {
        return GlEmulation.get().getFramebufferAttachmentParameteri(target, attachment, pname);
    }

    public static void glGetFramebufferAttachmentParameteriv(
        int target, int attachment, int pname, IntBuffer params) {
        writeIntResult(params, glGetFramebufferAttachmentParameteri(target, attachment, pname));
    }

    public static void glGetFramebufferAttachmentParameteriv(
        int target, int attachment, int pname, int[] params) {
        writeIntResult(params, glGetFramebufferAttachmentParameteri(target, attachment, pname));
    }

    public static int glGetNamedFramebufferAttachmentParameteri(
        int framebuffer, int attachment, int pname) {
        return GlEmulation.get().getNamedFramebufferAttachmentParameteri(
            framebuffer, attachment, pname);
    }

    public static void glGetNamedFramebufferAttachmentParameteriv(
        int framebuffer, int attachment, int pname, IntBuffer params) {
        writeIntResult(params,
            glGetNamedFramebufferAttachmentParameteri(framebuffer, attachment, pname));
    }

    public static void glGetNamedFramebufferAttachmentParameteriv(
        int framebuffer, int attachment, int pname, int[] params) {
        writeIntResult(params,
            glGetNamedFramebufferAttachmentParameteri(framebuffer, attachment, pname));
    }

    public static void glRenderbufferStorage(int target, int internalformat, int width, int height) {
        GlEmulation.get().renderbufferStorage(target, 1, internalformat, width, height);
    }

    public static void glRenderbufferStorageMultisample(
        int target, int samples, int internalformat, int width, int height) {
        GlEmulation.get().renderbufferStorage(target, samples, internalformat, width, height);
    }

    public static void glNamedRenderbufferStorage(
        int renderbuffer, int internalformat, int width, int height) {
        GlEmulation.get().namedRenderbufferStorage(
            renderbuffer, 1, internalformat, width, height);
    }

    public static void glNamedRenderbufferStorageMultisample(
        int renderbuffer, int samples, int internalformat, int width, int height) {
        GlEmulation.get().namedRenderbufferStorage(
            renderbuffer, samples, internalformat, width, height);
    }

    public static int glGenRenderbuffers() {
        return GlEmulation.get().genRenderbuffer();
    }

    public static void glGenRenderbuffers(IntBuffer renderbuffers) {
        if (renderbuffers == null) {
            return;
        }
        IntBuffer target = renderbuffers.duplicate();
        while (target.hasRemaining()) {
            target.put(GlEmulation.get().genRenderbuffer());
        }
    }

    public static void glGenRenderbuffers(int[] renderbuffers) {
        if (renderbuffers != null) {
            for (int i = 0; i < renderbuffers.length; ++i) {
                renderbuffers[i] = GlEmulation.get().genRenderbuffer();
            }
        }
    }

    public static int glCreateRenderbuffers() {
        return GlEmulation.get().genRenderbuffer();
    }

    public static void glCreateRenderbuffers(IntBuffer renderbuffers) {
        if (renderbuffers == null) {
            return;
        }
        IntBuffer target = renderbuffers.duplicate();
        while (target.hasRemaining()) {
            target.put(GlEmulation.get().genRenderbuffer());
        }
    }

    public static void glCreateRenderbuffers(int[] renderbuffers) {
        if (renderbuffers != null) {
            for (int i = 0; i < renderbuffers.length; ++i) {
                renderbuffers[i] = GlEmulation.get().genRenderbuffer();
            }
        }
    }

    public static void glDeleteRenderbuffers(int renderbuffer) {
        GlEmulation.get().deleteRenderbuffer(renderbuffer);
    }

    public static void glDeleteRenderbuffers(IntBuffer renderbuffers) {
        if (renderbuffers == null) {
            return;
        }
        IntBuffer target = renderbuffers.duplicate();
        while (target.hasRemaining()) {
            GlEmulation.get().deleteRenderbuffer(target.get());
        }
    }

    public static void glDeleteRenderbuffers(int[] renderbuffers) {
        if (renderbuffers != null) {
            for (int renderbuffer : renderbuffers) {
                GlEmulation.get().deleteRenderbuffer(renderbuffer);
            }
        }
    }

    public static void glBindRenderbuffer(int target, int renderbuffer) {
        GlEmulation.get().bindRenderbuffer(target, renderbuffer);
    }

    public static boolean glIsRenderbuffer(int renderbuffer) {
        return GlEmulation.get().isRenderbuffer(renderbuffer);
    }

    public static int glGetRenderbufferParameteri(int target, int pname) {
        return GlEmulation.get().getRenderbufferParameteri(target, pname);
    }

    public static void glGetRenderbufferParameteriv(
        int target, int pname, IntBuffer params) {
        writeIntResult(params, glGetRenderbufferParameteri(target, pname));
    }

    public static void glGetRenderbufferParameteriv(
        int target, int pname, int[] params) {
        writeIntResult(params, glGetRenderbufferParameteri(target, pname));
    }

    public static int glGetNamedRenderbufferParameteri(int renderbuffer, int pname) {
        return GlEmulation.get().getNamedRenderbufferParameteri(renderbuffer, pname);
    }

    public static void glGetNamedRenderbufferParameteriv(
        int renderbuffer, int pname, IntBuffer params) {
        writeIntResult(params, glGetNamedRenderbufferParameteri(renderbuffer, pname));
    }

    public static void glGetNamedRenderbufferParameteriv(
        int renderbuffer, int pname, int[] params) {
        writeIntResult(params, glGetNamedRenderbufferParameteri(renderbuffer, pname));
    }

    // ---- readback and blits ---------------------------------------------------

    public static void glReadPixels(
        int x, int y, int width, int height, int format, int type, ByteBuffer pixels) {
        GlEmulation.get().readPixels(x, y, width, height, format, type, pixels);
    }

    public static void glReadPixels(
        int x, int y, int width, int height, int format, int type, long pixels) {
        GlEmulation emulation = GlEmulation.get();
        CompatBuffer pbo = emulation.boundBuffer(GlEmulation.GL_PIXEL_PACK_BUFFER);
        if (pbo != null) {
            long size = emulation.packedImageSize(width, height, 1, format, type);
            if (size <= 0 || size > Integer.MAX_VALUE) {
                GLError.raise(GLError.INVALID_VALUE);
                return;
            }
            if (pbo.buffer == null || pixels < 0 || pixels > pbo.byteSize
                || size > pbo.byteSize - pixels) {
                GLError.raise(GLError.INVALID_VALUE);
                return;
            }
            ByteBuffer scratch = ByteBuffer.allocateDirect((int) size)
                .order(ByteOrder.nativeOrder());
            if (emulation.readPixels(x, y, width, height, format, type, scratch)) {
                scratch.position(0);
                emulation.bufferSubData(
                    GlEmulation.GL_PIXEL_PACK_BUFFER, pbo, pixels, scratch);
            }
            return;
        }
        if (pixels == 0L) {
            return;
        }
        int bytesPerPixel = rowBytes(width, format, type);
        ByteBuffer data = pointerBuffer(pixels, (long) height * bytesPerPixel);
        emulation.readPixels(x, y, width, height, format, type, data);
    }

    public static void glReadPixels(
        int x, int y, int width, int height, int format, int type, FloatBuffer pixels) {
        if (pixels == null || !pixels.hasRemaining()) {
            return;
        }
        // A heap FloatBuffer has no native address; read into direct scratch
        // and copy the result back through Java.
        ByteBuffer scratch = ByteBuffer.allocateDirect(pixels.remaining() * Float.BYTES)
            .order(pixels.order());
        glReadPixels(x, y, width, height, format, type, scratch);
        FloatBuffer source = scratch.asFloatBuffer();
        FloatBuffer target = pixels.duplicate();
        while (source.hasRemaining() && target.hasRemaining()) {
            target.put(source.get());
        }
    }

    public static void glReadPixels(
        int x, int y, int width, int height, int format, int type, IntBuffer pixels) {
        if (pixels == null || !pixels.hasRemaining()) {
            return;
        }
        ByteBuffer scratch = ByteBuffer.allocateDirect(pixels.remaining() * Integer.BYTES)
            .order(pixels.order());
        glReadPixels(x, y, width, height, format, type, scratch);
        IntBuffer source = scratch.asIntBuffer();
        IntBuffer target = pixels.duplicate();
        while (source.hasRemaining() && target.hasRemaining()) {
            target.put(source.get());
        }
    }

    public static void glDrawBuffer(int buf) {
        GlEmulation.get().drawBuffer(buf);
    }

    public static void glReadBuffer(int mode) {
        GlEmulation.get().readBuffer(mode);
    }

    public static void glClearBufferfv(int buffer, int drawbuffer, FloatBuffer value) {
        if (value == null || value.remaining() < 1) {
            return;
        }
        FloatBuffer source = value.duplicate();
        float r = source.get();
        float g = source.hasRemaining() ? source.get() : 0.0f;
        float b = source.hasRemaining() ? source.get() : 0.0f;
        float a = source.hasRemaining() ? source.get() : 1.0f;
        GlEmulation.get().clearBuffer(buffer, drawbuffer, r, g, b, a);
    }

    public static void glClearBufferfv(int buffer, int drawbuffer, float[] value) {
        if (value == null || value.length < 1) {
            return;
        }
        GlEmulation.get().clearBuffer(
            buffer,
            drawbuffer,
            value[0],
            value.length > 1 ? value[1] : 0.0f,
            value.length > 2 ? value[2] : 0.0f,
            value.length > 3 ? value[3] : 1.0f);
    }

    public static void glClearBufferiv(int buffer, int drawbuffer, IntBuffer value) {
        if (value == null || value.remaining() < 1) {
            return;
        }
        IntBuffer source = value.duplicate();
        int first = source.get();
        if (buffer == GlEmulation.GL_STENCIL) {
            GlEmulation.get().clearBufferStencil(first);
            return;
        }
        int r = first;
        int g = source.hasRemaining() ? source.get() : 0;
        int b = source.hasRemaining() ? source.get() : 0;
        int a = source.hasRemaining() ? source.get() : 1;
        GlEmulation.get().clearBuffer(buffer, drawbuffer, r, g, b, a);
    }

    public static void glClearBufferuiv(int buffer, int drawbuffer, IntBuffer value) {
        if (value == null || !value.hasRemaining()) {
            return;
        }
        IntBuffer source = value.duplicate();
        int r = source.get();
        int g = source.hasRemaining() ? source.get() : 0;
        int b = source.hasRemaining() ? source.get() : 0;
        int a = source.hasRemaining() ? source.get() : 1;
        GlEmulation.get().clearBuffer(
            buffer, drawbuffer,
            (float) Integer.toUnsignedLong(r),
            (float) Integer.toUnsignedLong(g),
            (float) Integer.toUnsignedLong(b),
            (float) Integer.toUnsignedLong(a));
    }

    public static void glClearBufferiv(int buffer, int drawbuffer, int[] value) {
        if (value == null || value.length < 1) {
            return;
        }
        if (buffer == GlEmulation.GL_STENCIL) {
            GlEmulation.get().clearBufferStencil(value[0]);
            return;
        }
        GlEmulation.get().clearBuffer(
            buffer,
            drawbuffer,
            value[0],
            value.length > 1 ? value[1] : 0,
            value.length > 2 ? value[2] : 0,
            value.length > 3 ? value[3] : 1);
    }

    public static void glClearBufferuiv(int buffer, int drawbuffer, int[] value) {
        if (value == null || value.length < 1) {
            return;
        }
        GlEmulation.get().clearBuffer(
            buffer,
            drawbuffer,
            (float) Integer.toUnsignedLong(value[0]),
            value.length > 1 ? (float) Integer.toUnsignedLong(value[1]) : 0.0f,
            value.length > 2 ? (float) Integer.toUnsignedLong(value[2]) : 0.0f,
            value.length > 3 ? (float) Integer.toUnsignedLong(value[3]) : 1.0f);
    }

    public static void glClearBufferfi(int buffer, int drawbuffer, float depth, int stencil) {
        if (buffer == GlEmulation.GL_DEPTH_STENCIL) {
            GlEmulation.get().clearBufferDepthStencil(depth, stencil);
            return;
        }
        GlEmulation.get().clearBuffer(buffer, drawbuffer, depth, 0.0f, 0.0f, 0.0f);
    }

    public static void glBlitFramebuffer(
        int srcX0, int srcY0, int srcX1, int srcY1,
        int dstX0, int dstY0, int dstX1, int dstY1, int mask, int filter) {
        GlEmulation.get().blitFramebuffer(
            srcX0, srcY0, srcX1, srcY1, dstX0, dstY0, dstX1, dstY1, mask);
    }

    public static void glCopyTexSubImage2D(
        int target, int level, int xoffset, int yoffset,
        int x, int y, int width, int height) {
        GlEmulation.get().copyTexSubImage2D(
            target, level, xoffset, yoffset, x, y, width, height);
    }

    public static void glCopyTexImage2D(
        int target, int level, int internalformat,
        int x, int y, int width, int height, int border) {
        GlEmulation.get().copyTexImage2D(
            target, level, internalformat, x, y, width, height, border);
    }

    // ---- sync ---------------------------------------------------------------

    // Query names and values from the GL 3.2 sync object API.
    private static final int GL_OBJECT_TYPE = 0x9112;
    private static final int GL_SYNC_CONDITION = 0x9111;
    private static final int GL_SYNC_STATUS = 0x9114;
    private static final int GL_SYNC_FLAGS = 0x9115;
    private static final int GL_SYNC_FENCE = 0x9116;
    private static final int GL_SYNC_GPU_COMMANDS_COMPLETE = 0x9117;
    private static final int GL_UNSIGNALED = 0x9118;
    private static final int GL_SIGNALED = 0x9119;

    public static long glFenceSync(int condition, int flags) {
        return GlEmulation.get().addSync();
    }

    public static int glClientWaitSync(long sync, int flags, long timeout) {
        return GlEmulation.get().clientWaitSync((int) sync, timeout);
    }

    public static void glWaitSync(long sync, int flags, long timeout) {
    }

    public static void glDeleteSync(long sync) {
        GlEmulation.get().removeSync((int) sync);
    }

    public static boolean glIsSync(long sync) {
        return GlEmulation.get().hasSync((int) sync);
    }

    public static int glGetSynci(long sync, int pname, IntBuffer params) {
        int id = (int) sync;
        if (!GlEmulation.get().hasSync(id)) {
            GLError.raise(GLError.INVALID_VALUE);
            writeSyncCount(params, 0);
            return 0;
        }
        writeSyncCount(params, 1);
        return syncProperty(id, pname);
    }

    public static void glGetSynciv(
        long sync, int pname, IntBuffer bufSize, IntBuffer params) {
        int id = (int) sync;
        if (!GlEmulation.get().hasSync(id)) {
            GLError.raise(GLError.INVALID_VALUE);
            writeSyncCount(bufSize, 0);
            return;
        }
        if (params == null || !params.hasRemaining()) {
            writeSyncCount(bufSize, 0);
            return;
        }
        params.duplicate().put(syncProperty(id, pname));
        writeSyncCount(bufSize, 1);
    }

    /**
     * GL writes the number of returned values into the {@code length}
     * out-parameter. LWJGL's convenience overload passes that buffer as the
     * last argument of {@code glGetSynci}; leaving it untouched makes callers
     * see zero returned values.
     */
    private static void writeSyncCount(@Nullable IntBuffer length, int count) {
        if (length != null && length.hasRemaining()) {
            length.duplicate().put(count);
        }
    }

    private static int syncProperty(int id, int pname) {
        return switch (pname) {
            case GL_OBJECT_TYPE -> GL_SYNC_FENCE;
            case GL_SYNC_CONDITION -> GL_SYNC_GPU_COMMANDS_COMPLETE;
            case GL_SYNC_STATUS ->
                GlEmulation.get().isSyncComplete(id) ? GL_SIGNALED : GL_UNSIGNALED;
            case GL_SYNC_FLAGS -> 0;
            default -> {
                GLError.raise(GLError.INVALID_ENUM);
                yield 0;
            }
        };
    }

    // ---- samplers (GL33) --------------------------------------------------------

    public static int glGenSamplers() {
        return GlEmulation.get().genSampler();
    }

    public static void glGenSamplers(int count, IntBuffer samplers) {
        if (samplers == null) {
            return;
        }
        IntBuffer target = samplers.duplicate();
        while (target.hasRemaining()) {
            target.put(GlEmulation.get().genSampler());
        }
    }

    public static void glGenSamplers(IntBuffer samplers) {
        glGenSamplers(0, samplers);
    }

    public static void glGenSamplers(int[] samplers) {
        if (samplers != null) {
            for (int i = 0; i < samplers.length; ++i) {
                samplers[i] = GlEmulation.get().genSampler();
            }
        }
    }

    public static int glCreateSamplers() {
        return GlEmulation.get().genSampler();
    }

    public static void glCreateSamplers(IntBuffer samplers) {
        if (samplers == null) {
            return;
        }
        IntBuffer target = samplers.duplicate();
        while (target.hasRemaining()) {
            target.put(GlEmulation.get().genSampler());
        }
    }

    public static void glCreateSamplers(int[] samplers) {
        if (samplers != null) {
            for (int i = 0; i < samplers.length; ++i) {
                samplers[i] = GlEmulation.get().genSampler();
            }
        }
    }

    public static void glDeleteSamplers(int sampler) {
        GlEmulation.get().deleteSampler(sampler);
    }

    public static void glDeleteSamplers(IntBuffer samplers) {
        if (samplers == null) {
            return;
        }
        IntBuffer target = samplers.duplicate();
        while (target.hasRemaining()) {
            GlEmulation.get().deleteSampler(target.get());
        }
    }

    public static void glDeleteSamplers(int[] samplers) {
        if (samplers != null) {
            for (int sampler : samplers) {
                GlEmulation.get().deleteSampler(sampler);
            }
        }
    }

    public static void glBindSampler(int unit, int sampler) {
        GlEmulation.get().bindSampler(unit, sampler);
    }

    public static void glSamplerParameteri(int sampler, int pname, int param) {
        GlEmulation.get().samplerParameter(sampler, pname, param);
    }

    public static void glSamplerParameterf(int sampler, int pname, float param) {
        GlEmulation.get().samplerParameterFloat(sampler, pname, param);
    }

    public static void glSamplerParameterfv(int sampler, int pname, FloatBuffer params) {
        if (params == null || !params.hasRemaining()) {
            return;
        }
        int count = Math.min(4, params.remaining());
        float[] values = new float[count];
        FloatBuffer source = params.duplicate();
        for (int i = 0; i < count; ++i) {
            values[i] = source.get();
        }
        GlEmulation.get().samplerParameterFloatArray(sampler, pname, values, 0, count);
    }

    public static void glSamplerParameterfv(int sampler, int pname, float[] params) {
        if (params == null || params.length == 0) {
            return;
        }
        GlEmulation.get().samplerParameterFloatArray(
            sampler, pname, params, 0, Math.min(4, params.length));
    }

    public static void glSamplerParameteriv(int sampler, int pname, IntBuffer params) {
        if (params == null || !params.hasRemaining()) {
            return;
        }
        int count = Math.min(4, params.remaining());
        int[] values = new int[count];
        IntBuffer source = params.duplicate();
        for (int i = 0; i < count; ++i) {
            values[i] = source.get();
        }
        GlEmulation.get().samplerParameterIntArray(sampler, pname, values, 0, count);
    }

    public static void glSamplerParameteriv(int sampler, int pname, int[] params) {
        if (params == null || params.length == 0) {
            return;
        }
        GlEmulation.get().samplerParameterIntArray(
            sampler, pname, params, 0, Math.min(4, params.length));
    }

    public static void glSamplerParameterIiv(int sampler, int pname, IntBuffer params) {
        glSamplerParameteriv(sampler, pname, params);
    }

    public static void glSamplerParameterIiv(int sampler, int pname, int[] params) {
        glSamplerParameteriv(sampler, pname, params);
    }

    public static void glSamplerParameterIuiv(int sampler, int pname, IntBuffer params) {
        glSamplerParameteriv(sampler, pname, params);
    }

    public static void glSamplerParameterIuiv(int sampler, int pname, int[] params) {
        glSamplerParameteriv(sampler, pname, params);
    }

    public static int glGetSamplerParameteri(int sampler, int pname) {
        return GlEmulation.get().getSamplerParameteri(sampler, pname);
    }

    public static float glGetSamplerParameterf(int sampler, int pname) {
        return GlEmulation.get().getSamplerParameterf(sampler, pname);
    }

    public static int glGetSamplerParameterIi(int sampler, int pname) {
        return glGetSamplerParameteri(sampler, pname);
    }

    public static int glGetSamplerParameterIui(int sampler, int pname) {
        return glGetSamplerParameteri(sampler, pname);
    }

    public static void glGetSamplerParameteriv(int sampler, int pname, IntBuffer params) {
        if (params == null || !params.hasRemaining()) {
            return;
        }
        int need = pname == GlEmulation.GL_TEXTURE_BORDER_COLOR
            ? Math.min(4, params.remaining())
            : 1;
        int[] values = new int[need];
        GlEmulation.get().getSamplerParameteriv(sampler, pname, values, 0);
        IntBuffer target = params.duplicate();
        for (int i = 0; i < need && target.hasRemaining(); ++i) {
            target.put(values[i]);
        }
    }

    public static void glGetSamplerParameteriv(int sampler, int pname, int[] params) {
        if (params == null || params.length == 0) {
            return;
        }
        GlEmulation.get().getSamplerParameteriv(sampler, pname, params, 0);
    }

    public static void glGetSamplerParameterIiv(int sampler, int pname, IntBuffer params) {
        glGetSamplerParameteriv(sampler, pname, params);
    }

    public static void glGetSamplerParameterIiv(int sampler, int pname, int[] params) {
        glGetSamplerParameteriv(sampler, pname, params);
    }

    public static void glGetSamplerParameterIuiv(int sampler, int pname, IntBuffer params) {
        glGetSamplerParameteriv(sampler, pname, params);
    }

    public static void glGetSamplerParameterIuiv(int sampler, int pname, int[] params) {
        glGetSamplerParameteriv(sampler, pname, params);
    }

    public static void glGetSamplerParameterfv(int sampler, int pname, FloatBuffer params) {
        if (params == null || !params.hasRemaining()) {
            return;
        }
        int need = pname == GlEmulation.GL_TEXTURE_BORDER_COLOR
            ? Math.min(4, params.remaining())
            : 1;
        float[] values = new float[need];
        GlEmulation.get().getSamplerParameterfv(sampler, pname, values, 0);
        FloatBuffer target = params.duplicate();
        for (int i = 0; i < need && target.hasRemaining(); ++i) {
            target.put(values[i]);
        }
    }

    public static void glGetSamplerParameterfv(int sampler, int pname, float[] params) {
        if (params == null || params.length == 0) {
            return;
        }
        GlEmulation.get().getSamplerParameterfv(sampler, pname, params, 0);
    }

    public static boolean glIsSampler(int sampler) {
        return GlEmulation.get().isSampler(sampler);
    }

    public static void glBindBufferBase(int target, int index, int buffer) {
        GlEmulation.get().bindBufferBase(target, index, buffer);
    }

    public static void glBindBufferRange(int target, int index, int buffer, long offset, long size) {
        GlEmulation.get().bindBufferRange(target, index, buffer, offset, size);
    }

    public static int glGetUniformBlockIndex(int program, CharSequence uniformBlockName) {
        return uniformBlockName == null
            ? -1
            : GlEmulation.get().uniformBlockIndex(program, uniformBlockName.toString());
    }

    public static void glUniformBlockBinding(int program, int uniformBlockIndex, int uniformBlockBinding) {
        GlEmulation.get().uniformBlockBinding(program, uniformBlockIndex, uniformBlockBinding);
    }

    // ---- vertex array objects (DSA and classic binding state) -------------

    public static int glCreateVertexArrays() {
        return GlEmulation.get().createVertexArray();
    }

    public static void glCreateVertexArrays(IntBuffer arrays) {
        if (arrays == null) {
            return;
        }
        IntBuffer target = arrays.duplicate();
        while (target.hasRemaining()) {
            target.put(GlEmulation.get().createVertexArray());
        }
    }

    public static void glCreateVertexArrays(int[] arrays) {
        if (arrays == null) {
            return;
        }
        for (int i = 0; i < arrays.length; ++i) {
            arrays[i] = GlEmulation.get().createVertexArray();
        }
    }

    public static void glEnableVertexArrayAttrib(int vaobj, int index) {
        GlEmulation.get().enableVertexArrayAttrib(vaobj, index, true);
    }

    public static void glDisableVertexArrayAttrib(int vaobj, int index) {
        GlEmulation.get().enableVertexArrayAttrib(vaobj, index, false);
    }

    public static void glVertexArrayAttribFormat(
        int vaobj, int attribindex, int size, int type, boolean normalized,
        int relativeoffset) {
        GlEmulation emulation = GlEmulation.get();
        CompatVertexArray vao = emulation.vertexArrayForUpdate(vaobj);
        if (vao != null) {
            emulation.vertexAttribFormat(
                vao, attribindex, size, type, normalized, relativeoffset, false);
        }
    }

    public static void glVertexArrayAttribIFormat(
        int vaobj, int attribindex, int size, int type, int relativeoffset) {
        GlEmulation emulation = GlEmulation.get();
        CompatVertexArray vao = emulation.vertexArrayForUpdate(vaobj);
        if (vao != null) {
            emulation.vertexAttribFormat(
                vao, attribindex, size, type, false, relativeoffset, true);
        }
    }

    public static void glVertexArrayAttribBinding(
        int vaobj, int attribindex, int bindingindex) {
        GlEmulation emulation = GlEmulation.get();
        CompatVertexArray vao = emulation.vertexArrayForUpdate(vaobj);
        if (vao != null) {
            emulation.vertexAttribBinding(vao, attribindex, bindingindex);
        }
    }

    public static void glVertexArrayBindingDivisor(
        int vaobj, int bindingindex, int divisor) {
        GlEmulation emulation = GlEmulation.get();
        CompatVertexArray vao = emulation.vertexArrayForUpdate(vaobj);
        if (vao != null) {
            emulation.vertexBindingDivisor(vao, bindingindex, divisor);
        }
    }

    public static void glVertexArrayVertexBuffer(
        int vaobj, int bindingindex, int buffer, long offset, int stride) {
        GlEmulation emulation = GlEmulation.get();
        CompatVertexArray vao = emulation.vertexArrayForUpdate(vaobj);
        if (vao != null) {
            emulation.bindVertexBuffer(vao, bindingindex, buffer, offset, stride);
        }
    }

    public static void glVertexArrayElementBuffer(int vaobj, int buffer) {
        GlEmulation.get().vertexArrayElementBuffer(vaobj, buffer);
    }

    public static void glBindVertexBuffer(
        int bindingindex, int buffer, long offset, int stride) {
        GlEmulation.get().bindVertexBufferClassic(bindingindex, buffer, offset, stride);
    }

    public static void glVertexAttribFormat(
        int attribindex, int size, int type, boolean normalized, int relativeoffset) {
        GlEmulation.get().vertexAttribFormatClassic(
            attribindex, size, type, normalized, relativeoffset, false);
    }

    public static void glVertexAttribIFormat(
        int attribindex, int size, int type, int relativeoffset) {
        GlEmulation.get().vertexAttribFormatClassic(
            attribindex, size, type, false, relativeoffset, true);
    }

    public static void glVertexAttribBinding(int attribindex, int bindingindex) {
        GlEmulation.get().vertexAttribBindingClassic(attribindex, bindingindex);
    }

    public static void glVertexBindingDivisor(int bindingindex, int divisor) {
        GlEmulation.get().vertexBindingDivisorClassic(bindingindex, divisor);
    }

    public static void glVertexAttribDivisor(int index, int divisor) {
        GlEmulation.get().vertexAttribDivisor(index, divisor);
    }

    public static void glVertexAttribDivisorARB(int index, int divisor) {
        GlEmulation.get().vertexAttribDivisor(index, divisor);
    }

    // ---- debug output, labels, groups and markers -------------------------

    private static final int GL_DEBUG_SOURCE_APPLICATION = 0x824A;
    private static final int GL_DEBUG_TYPE_MARKER = 0x8268;
    private static final int GL_DEBUG_SEVERITY_NOTIFICATION = 0x826B;
    private static final int GL_MAX_LABEL_LENGTH = 0x82FC;

    private static GLDebugMessageCallback debugCallbackRef;

    public static void glDebugMessageCallback(
        GLDebugMessageCallbackI callback, long userParam) {
        if (debugCallbackRef != null) {
            debugCallbackRef.free();
            debugCallbackRef = null;
        }
        if (callback == null) {
            GlEmulation.get().setDebugCallback(0L, userParam);
            return;
        }
        GLDebugMessageCallback registered = GLDebugMessageCallback.create(callback);
        debugCallbackRef = registered;
        GlEmulation.get().setDebugCallback(registered.address(), userParam);
    }

    public static void glDebugMessageControl(
        int source, int type, int severity, int id, boolean enabled) {
        GlEmulation.get().debugMessageControl(
            source, type, severity, new int[] {id}, enabled);
    }

    public static void glDebugMessageControl(
        int source, int type, int severity, int[] ids, boolean enabled) {
        GlEmulation.get().debugMessageControl(source, type, severity, ids, enabled);
    }

    public static void glDebugMessageControl(
        int source, int type, int severity, IntBuffer ids, boolean enabled) {
        if (ids == null || !ids.hasRemaining()) {
            GlEmulation.get().debugMessageControl(
                source, type, severity, new int[0], enabled);
            return;
        }
        IntBuffer sourceIds = ids.duplicate();
        int[] values = new int[sourceIds.remaining()];
        for (int i = 0; i < values.length; ++i) {
            values[i] = sourceIds.get();
        }
        GlEmulation.get().debugMessageControl(source, type, severity, values, enabled);
    }

    public static void glDebugMessageInsert(
        int source, int type, int id, int severity, CharSequence buf) {
        GlEmulation.get().debugMessageInsert(
            source, type, id, severity, buf == null ? "" : buf.toString());
    }

    public static void glDebugMessageInsert(
        int source, int type, int id, int severity, ByteBuffer buf) {
        GlEmulation.get().debugMessageInsert(
            source, type, id, severity, buf == null ? "" : byteBufferString(buf));
    }

    public static void glDebugMessageInsertARB(
        int source, int type, int id, int severity, CharSequence buf) {
        glDebugMessageInsert(source, type, id, severity, buf);
    }

    public static void glDebugMessageInsertARB(
        int source, int type, int id, int severity, ByteBuffer buf) {
        glDebugMessageInsert(source, type, id, severity, buf);
    }

    public static void glObjectLabel(int identifier, int name, CharSequence label) {
        GlEmulation.get().labelObject(
            identifier, name, label == null ? "" : label.toString());
    }

    public static void glObjectLabel(int identifier, int name, ByteBuffer label) {
        GlEmulation.get().labelObject(
            identifier, name, label == null ? "" : byteBufferString(label));
    }

    public static void glLabelObjectEXT(int identifier, int name, CharSequence label) {
        glObjectLabel(identifier, name, label);
    }

    public static void glLabelObjectEXT(int identifier, int name, ByteBuffer label) {
        glObjectLabel(identifier, name, label);
    }

    public static String glGetObjectLabel(int identifier, int name) {
        return glGetObjectLabel(identifier, name, glGetInteger(GL_MAX_LABEL_LENGTH));
    }

    public static String glGetObjectLabel(int identifier, int name, int bufSize) {
        return glStringForWrite(
            GlEmulation.get().getObjectLabel(identifier, name), bufSize);
    }

    public static void glGetObjectLabel(
        int identifier, int name, IntBuffer length, ByteBuffer label) {
        String text = GlEmulation.get().getObjectLabel(identifier, name);
        int written = writeGlString(text, label);
        if (length != null && length.hasRemaining()) {
            length.duplicate().put(written);
        }
    }

    public static void glGetObjectLabel(
        int identifier, int name, int[] length, ByteBuffer label) {
        String text = GlEmulation.get().getObjectLabel(identifier, name);
        int written = writeGlString(text, label);
        if (length != null && length.length > 0) {
            length[0] = written;
        }
    }

    public static String glGetObjectLabelEXT(int identifier, int name, int bufSize) {
        return glGetObjectLabel(identifier, name, bufSize);
    }

    public static void glGetObjectLabelEXT(
        int identifier, int name, IntBuffer length, ByteBuffer label) {
        glGetObjectLabel(identifier, name, length, label);
    }

    public static void glGetObjectLabelEXT(
        int identifier, int name, int[] length, ByteBuffer label) {
        glGetObjectLabel(identifier, name, length, label);
    }

    public static void glPushDebugGroup(int source, int id, CharSequence message) {
        GlEmulation.get().pushDebugGroup(
            source, id, message == null ? "" : message.toString());
    }

    public static void glPushDebugGroup(int source, int id, ByteBuffer message) {
        GlEmulation.get().pushDebugGroup(
            source, id, message == null ? "" : byteBufferString(message));
    }

    public static void glPopDebugGroup() {
        GlEmulation.get().popDebugGroup();
    }

    public static void glPushGroupMarkerEXT(CharSequence message) {
        GlEmulation.get().pushDebugGroup(
            GL_DEBUG_SOURCE_APPLICATION, 0, message == null ? "" : message.toString());
    }

    public static void glPushGroupMarkerEXT(ByteBuffer message) {
        GlEmulation.get().pushDebugGroup(
            GL_DEBUG_SOURCE_APPLICATION, 0,
            message == null ? "" : byteBufferString(message));
    }

    public static void glPopGroupMarkerEXT() {
        GlEmulation.get().popDebugGroup();
    }

    public static void glInsertEventMarkerEXT(CharSequence message) {
        GlEmulation.get().debugMessageInsert(
            GL_DEBUG_SOURCE_APPLICATION, GL_DEBUG_TYPE_MARKER,
            0, GL_DEBUG_SEVERITY_NOTIFICATION,
            message == null ? "" : message.toString());
    }

    public static void glInsertEventMarkerEXT(ByteBuffer message) {
        GlEmulation.get().debugMessageInsert(
            GL_DEBUG_SOURCE_APPLICATION, GL_DEBUG_TYPE_MARKER,
            0, GL_DEBUG_SEVERITY_NOTIFICATION,
            message == null ? "" : byteBufferString(message));
    }

    // ---- helpers ---------------------------------------------------------------

    private static CompatProgram currentProgram() {
        return GlEmulation.get().program(GlEmulation.get().currentProgramId());
    }

    private static CompatVertexArray currentVertexArray() {
        return GlEmulation.get().currentVertexArray();
    }

    private static CompatBuffer boundBuffer(int target) {
        return GlEmulation.get().boundBuffer(target);
    }

    private static void recordPointer(
        int index, int size, int type, boolean normalized, boolean intType, int stride, long offset) {
        CompatVertexArray vao = currentVertexArray();
        int bufferId = GlEmulation.get().arrayBufferIdFor();
        GlEmulation.get().setVertexAttribPointer(
            vao, index, size, type, normalized, intType, stride, offset, bufferId);
    }

    private static void drawElementsBuffer(int mode, int count, int type) {
        GlEmulation.get().drawElements(mode, count, type, 0, 1);
    }

    private static int typeOfByteBuffer(ByteBuffer indices) {
        if (indices == null) {
            return GLFormatMap.GL_UNSIGNED_SHORT;
        }
        return switch (indices.remaining()) {
            case 4 -> GLFormatMap.GL_UNSIGNED_INT;
            case 2 -> GLFormatMap.GL_UNSIGNED_SHORT;
            case 1 -> GLFormatMap.GL_UNSIGNED_BYTE;
            default -> indices.remaining() % 4 == 0 ? GLFormatMap.GL_UNSIGNED_INT : GLFormatMap.GL_UNSIGNED_SHORT;
        };
    }

    private static @Nullable CompatProgram dsaProgram(int program) {
        return GlEmulation.get().program(program);
    }

    private static void uniformFloats(int location, float... values) {
        uniformFloats(currentProgram(), location, values);
    }

    private static void uniformFloats(CompatProgram program, int location, float... values) {
        if (program == null) {
            return;
        }
        byte[] bytes = new byte[values.length * 4];
        for (int i = 0; i < values.length; ++i) {
            int bits = Float.floatToRawIntBits(values[i]);
            bytes[i * 4] = (byte) bits;
            bytes[i * 4 + 1] = (byte) (bits >> 8);
            bytes[i * 4 + 2] = (byte) (bits >> 16);
            bytes[i * 4 + 3] = (byte) (bits >> 24);
        }
        GlEmulation.get().uniformBytes(program, location, bytes, bytes.length);
    }

    private static void uniformInts(int location, int... values) {
        uniformInts(currentProgram(), location, values);
    }

    private static void uniformInts(CompatProgram program, int location, int... values) {
        if (program == null) {
            return;
        }
        byte[] bytes = new byte[values.length * 4];
        for (int i = 0; i < values.length; ++i) {
            int bits = values[i];
            bytes[i * 4] = (byte) bits;
            bytes[i * 4 + 1] = (byte) (bits >> 8);
            bytes[i * 4 + 2] = (byte) (bits >> 16);
            bytes[i * 4 + 3] = (byte) (bits >> 24);
        }
        GlEmulation.get().uniformBytes(program, location, bytes, bytes.length);
    }

    private static void uniformFloatBuffer(int location, FloatBuffer value) {
        uniformFloatBuffer(currentProgram(), location, value);
    }

    private static void uniformFloatBuffer(CompatProgram program, int location, FloatBuffer value) {
        if (program == null || value == null) {
            return;
        }
        FloatBuffer source = value.duplicate();
        byte[] bytes = new byte[source.remaining() * 4];
        for (int i = 0; i < bytes.length; i += 4) {
            int bits = Float.floatToRawIntBits(source.get());
            bytes[i] = (byte) bits;
            bytes[i + 1] = (byte) (bits >> 8);
            bytes[i + 2] = (byte) (bits >> 16);
            bytes[i + 3] = (byte) (bits >> 24);
        }
        GlEmulation.get().uniformBytes(program, location, bytes, bytes.length);
    }

    private static void uniformIntBuffer(int location, IntBuffer value) {
        uniformIntBuffer(currentProgram(), location, value);
    }

    private static void uniformIntBuffer(CompatProgram program, int location, IntBuffer value) {
        if (program == null || value == null) {
            return;
        }
        IntBuffer source = value.duplicate();
        byte[] bytes = new byte[source.remaining() * 4];
        for (int i = 0; i < bytes.length; i += 4) {
            int bits = source.get();
            bytes[i] = (byte) bits;
            bytes[i + 1] = (byte) (bits >> 8);
            bytes[i + 2] = (byte) (bits >> 16);
            bytes[i + 3] = (byte) (bits >> 24);
        }
        GlEmulation.get().uniformBytes(program, location, bytes, bytes.length);
    }

    private static FloatBuffer doubleBufferToFloat(DoubleBuffer value) {
        if (value == null) {
            return null;
        }
        DoubleBuffer source = value.duplicate();
        float[] floats = new float[source.remaining()];
        for (int i = 0; i < floats.length; ++i) {
            floats[i] = (float) source.get();
        }
        return toDirect(floats);
    }

    private static FloatBuffer doubleArrayToFloat(double[] value) {
        if (value == null) {
            return null;
        }
        float[] floats = new float[value.length];
        for (int i = 0; i < floats.length; ++i) {
            floats[i] = (float) value[i];
        }
        return toDirect(floats);
    }

    private static void uniformMatrix(int location, boolean transpose, FloatBuffer value, int dimension) {
        uniformMatrix(currentProgram(), location, transpose, value, dimension, dimension);
    }

    private static void uniformMatrix(
        CompatProgram program, int location, boolean transpose, FloatBuffer value,
        int columns, int rows) {
        if (program == null || value == null) {
            return;
        }
        FloatBuffer source = value.duplicate();
        int floats = columns * rows;
        float[] matrix = new float[floats];
        source.get(matrix);
        if (transpose) {
            float[] transposed = new float[floats];
            for (int row = 0; row < rows; ++row) {
                for (int column = 0; column < columns; ++column) {
                    transposed[column * rows + row] = matrix[row * columns + column];
                }
            }
            matrix = transposed;
        }
        uniformFloats(program, location, matrix);
    }

    private static FloatBuffer toDirect(float[] values) {
        if (values == null) {
            return null;
        }
        return java.nio.ByteBuffer.allocateDirect(values.length * 4)
            .order(java.nio.ByteOrder.nativeOrder())
            .asFloatBuffer()
            .put(values)
            .flip();
    }

    private static IntBuffer toDirect(int[] values) {
        if (values == null) {
            return null;
        }
        return java.nio.ByteBuffer.allocateDirect(values.length * 4)
            .order(java.nio.ByteOrder.nativeOrder())
            .asIntBuffer()
            .put(values)
            .flip();
    }

    /** Copies a LWJGL array into a fresh direct ByteBuffer (upload path). */
    private static ByteBuffer floatBytes(FloatBuffer value) {
        if (value == null) {
            return null;
        }
        FloatBuffer source = value.duplicate();
        ByteBuffer bytes = ByteBuffer.allocate(source.remaining() * 4);
        while (source.hasRemaining()) {
            int bits = Float.floatToRawIntBits(source.get());
            bytes.put((byte) bits).put((byte) (bits >> 8)).put((byte) (bits >> 16)).put((byte) (bits >> 24));
        }
        return bytes.position(0);
    }

    private static ByteBuffer floatBytes(float[] value) {
        if (value == null) {
            return null;
        }
        ByteBuffer bytes = ByteBuffer.allocate(value.length * 4);
        for (float item : value) {
            int bits = Float.floatToRawIntBits(item);
            bytes.put((byte) bits).put((byte) (bits >> 8)).put((byte) (bits >> 16)).put((byte) (bits >> 24));
        }
        return bytes.position(0);
    }

    private static ByteBuffer doubleBytes(java.nio.DoubleBuffer value) {
        if (value == null) {
            return null;
        }
        java.nio.DoubleBuffer source = value.duplicate();
        ByteBuffer bytes = ByteBuffer.allocate(source.remaining() * 8);
        while (source.hasRemaining()) {
            long bits = Double.doubleToRawLongBits(source.get());
            bytes.put((byte) bits).put((byte) (bits >> 8)).put((byte) (bits >> 16))
                .put((byte) (bits >> 24)).put((byte) (bits >> 32)).put((byte) (bits >> 40))
                .put((byte) (bits >> 48)).put((byte) (bits >> 56));
        }
        return bytes.position(0);
    }

    private static ByteBuffer doubleBytes(double[] value) {
        if (value == null) {
            return null;
        }
        ByteBuffer bytes = ByteBuffer.allocate(value.length * 8);
        for (double item : value) {
            long bits = Double.doubleToRawLongBits(item);
            bytes.put((byte) bits).put((byte) (bits >> 8)).put((byte) (bits >> 16))
                .put((byte) (bits >> 24)).put((byte) (bits >> 32)).put((byte) (bits >> 40))
                .put((byte) (bits >> 48)).put((byte) (bits >> 56));
        }
        return bytes.position(0);
    }

    private static ByteBuffer shortBytes(java.nio.ShortBuffer value) {
        if (value == null) {
            return null;
        }
        java.nio.ShortBuffer source = value.duplicate();
        ByteBuffer bytes = ByteBuffer.allocate(source.remaining() * 2);
        while (source.hasRemaining()) {
            short bits = source.get();
            bytes.put((byte) bits).put((byte) (bits >> 8));
        }
        return bytes.position(0);
    }

    private static ByteBuffer intBytes(IntBuffer value) {
        if (value == null) {
            return null;
        }
        IntBuffer source = value.duplicate();
        ByteBuffer bytes = ByteBuffer.allocate(source.remaining() * 4);
        while (source.hasRemaining()) {
            int bits = source.get();
            bytes.put((byte) bits).put((byte) (bits >> 8)).put((byte) (bits >> 16)).put((byte) (bits >> 24));
        }
        return bytes.position(0);
    }

    private static ByteBuffer intBytes(int[] value) {
        if (value == null) {
            return null;
        }
        ByteBuffer bytes = ByteBuffer.allocate(value.length * 4);
        for (int bits : value) {
            bytes.put((byte) bits).put((byte) (bits >> 8)).put((byte) (bits >> 16)).put((byte) (bits >> 24));
        }
        return bytes.position(0);
    }

    /** Wraps a native pointer as a read-only ByteBuffer of the given size. */
    private static ByteBuffer pointerBuffer(long pointer, long size) {
        if (pointer == 0L || size <= 0) {
            return null;
        }
        return org.lwjgl.system.MemoryUtil.memByteBuffer(pointer, (int) Math.min(size, Integer.MAX_VALUE));
    }

    /**
     * Decodes a GL name from a client ByteBuffer. GL names are NUL-terminated
     * ASCII/UTF-8, and the buffer may be heap-backed, so decoding must not
     * go through MemoryUtil.memAddress.
     */
    static String byteBufferString(ByteBuffer name) {
        ByteBuffer source = name.duplicate();
        int start = source.position();
        int limit = source.limit();
        int length = 0;
        while (start + length < limit && source.get(start + length) != 0) {
            ++length;
        }
        byte[] bytes = new byte[length];
        source.get(bytes);
        return new String(bytes, StandardCharsets.UTF_8);
    }

    private static long textureUploadSize(int width, int height, int format, int type) {
        int kind = GLFormatMap.uploadKind(format);
        int bytesPerPixel = GLFormatMap.clientBytesPerPixel(type, kind);
        GlEmulation emulation = GlEmulation.get();
        int rowLength = emulation.unpackRowLength > 0 ? emulation.unpackRowLength : width;
        long stride = (long) rowLength * bytesPerPixel;
        int alignment = Math.max(1, emulation.unpackAlignment);
        long aligned = (stride + alignment - 1) / alignment * alignment;
        return (long) (height - 1) * aligned + (long) width * bytesPerPixel
            + (long) emulation.unpackSkipRows * aligned
            + (long) emulation.unpackSkipPixels * bytesPerPixel;
    }

    private static long textureUploadSize3D(
        int width, int height, int depth, int format, int type) {
        int kind = GLFormatMap.uploadKind(format);
        int bytesPerPixel = GLFormatMap.clientBytesPerPixel(type, kind);
        GlEmulation emulation = GlEmulation.get();
        int rowLength = emulation.unpackRowLength > 0 ? emulation.unpackRowLength : width;
        long stride = (long) rowLength * bytesPerPixel;
        int alignment = Math.max(1, emulation.unpackAlignment);
        long aligned = (stride + alignment - 1) / alignment * alignment;
        int imageHeight = emulation.unpackImageHeight > 0 ? emulation.unpackImageHeight : height;
        long imagePitch = (long) imageHeight * aligned;
        return (long) (depth - 1) * imagePitch + (long) (height - 1) * aligned
            + (long) width * bytesPerPixel
            + (long) emulation.unpackSkipImages * imagePitch
            + (long) emulation.unpackSkipRows * aligned
            + (long) emulation.unpackSkipPixels * bytesPerPixel;
    }

    private static int rowBytes(int width, int format, int type) {
        int kind = GLFormatMap.uploadKind(format);
        return width * GLFormatMap.clientBytesPerPixel(type, kind);
    }

    private static void readTexturePixels(
        com.mojang.blaze3d.textures.GpuTexture texture, int level, int format, int type, ByteBuffer pixels) {
        if (pixels == null || level != 0) {
            return;
        }
        int kind = GLFormatMap.uploadKind(format);
        int bytesPerPixel = GLFormatMap.clientBytesPerPixel(type, kind);
        int width = texture.getWidth(0);
        int height = texture.getHeight(0);
        ByteBuffer direct = pixels.duplicate();
        GlEmulation.get().readTexture(texture, 0, 0, width, height, format, type, direct);
    }

    /** Width, height and layer/depth count for a readable texture level. */
    private static int[] textureReadDimensions(int textureId, int level) {
        GlEmulation emulation = GlEmulation.get();
        CompatTexture texture = emulation.resolveTexture(textureId);
        if (texture == null) {
            GLError.raise(GLError.INVALID_VALUE);
            return null;
        }
        if (texture.gpuTexture() == null || !texture.defined) {
            GLError.raise(GLError.INVALID_OPERATION);
            return null;
        }
        if (level < 0 || level >= Math.max(1, texture.mipLevels)) {
            GLError.raise(GLError.INVALID_VALUE);
            return null;
        }
        int absolute = Math.max(0, texture.viewBaseMip) + level;
        int width = mipDimension(texture.width, absolute);
        int height = mipDimension(texture.height, absolute);
        int depth = texture.is3D
            ? mipDimension(texture.depth, absolute)
            : Math.max(1, texture.cube ? 6 : texture.depth);
        return new int[] {width, height, depth};
    }

    /** Saturating mip dimension matching the backend's absolute-level math. */
    private static int mipDimension(int base, int level) {
        if (base <= 0) {
            return 1;
        }
        return level >= 31 ? 1 : Math.max(1, base >> Math.max(0, level));
    }

    private static ByteBuffer readTextureToDirect(
        int textureId, int level, int format, int type) {
        int[] dims = textureReadDimensions(textureId, level);
        if (dims == null) {
            return null;
        }
        GlEmulation emulation = GlEmulation.get();
        long size = emulation.packedImageSize(dims[0], dims[1], dims[2], format, type);
        if (size <= 0 || size > Integer.MAX_VALUE) {
            GLError.raise(GLError.INVALID_VALUE);
            return null;
        }
        ByteBuffer direct = ByteBuffer.allocateDirect((int) size).order(ByteOrder.nativeOrder());
        if (!emulation.getTextureImage(textureId, level, format, type, direct)) {
            return null;
        }
        direct.position(0);
        direct.limit((int) size);
        return direct;
    }

    private static void readTextureImageTyped(
        int target, int level, int format, int type,
        ShortBuffer shorts, IntBuffer ints, FloatBuffer floats, DoubleBuffer doubles,
        short[] shortArray) {
        ByteBuffer bytes = readTextureToDirect(
            GlEmulation.get().boundTextureIdFor(target), level, format, type);
        if (bytes == null) {
            return;
        }
        bytes.order(ByteOrder.nativeOrder());
        if (shorts != null) {
            ShortBuffer out = shorts.duplicate();
            while (out.hasRemaining() && bytes.remaining() >= 2) {
                out.put(bytes.getShort());
            }
        } else if (ints != null) {
            IntBuffer out = ints.duplicate();
            while (out.hasRemaining() && bytes.remaining() >= 4) {
                out.put(bytes.getInt());
            }
        } else if (floats != null) {
            FloatBuffer out = floats.duplicate();
            while (out.hasRemaining() && bytes.remaining() >= 4) {
                out.put(bytes.getFloat());
            }
        } else if (doubles != null) {
            DoubleBuffer out = doubles.duplicate();
            while (out.hasRemaining() && bytes.remaining() >= 8) {
                out.put(bytes.getDouble());
            }
        } else if (shortArray != null) {
            for (int i = 0; i < shortArray.length && bytes.remaining() >= 2; ++i) {
                shortArray[i] = bytes.getShort();
            }
        }
    }

    private static void readTextureImageTypedArray(
        int target, int level, int format, int type, int[] pixels) {
        if (pixels == null) {
            return;
        }
        ByteBuffer bytes = readTextureToDirect(
            GlEmulation.get().boundTextureIdFor(target), level, format, type);
        if (bytes == null) {
            return;
        }
        bytes.order(ByteOrder.nativeOrder());
        for (int i = 0; i < pixels.length && bytes.remaining() >= 4; ++i) {
            pixels[i] = bytes.getInt();
        }
    }

    private static void readTextureImageTypedFloatArray(
        int target, int level, int format, int type, float[] pixels) {
        if (pixels == null) {
            return;
        }
        ByteBuffer bytes = readTextureToDirect(
            GlEmulation.get().boundTextureIdFor(target), level, format, type);
        if (bytes == null) {
            return;
        }
        bytes.order(ByteOrder.nativeOrder());
        for (int i = 0; i < pixels.length && bytes.remaining() >= 4; ++i) {
            pixels[i] = bytes.getFloat();
        }
    }

    private static void readTextureImageTypedDoubleArray(
        int target, int level, int format, int type, double[] pixels) {
        if (pixels == null) {
            return;
        }
        ByteBuffer bytes = readTextureToDirect(
            GlEmulation.get().boundTextureIdFor(target), level, format, type);
        if (bytes == null) {
            return;
        }
        bytes.order(ByteOrder.nativeOrder());
        for (int i = 0; i < pixels.length && bytes.remaining() >= 8; ++i) {
            pixels[i] = bytes.getDouble();
        }
    }

    private static void getTextureFloatParameter(int textureId, int pname, float[] values) {
        if (values == null || values.length == 0) {
            return;
        }
        GlEmulation emulation = GlEmulation.get();
        CompatTexture texture = emulation.resolveTexture(textureId);
        if (texture == null) {
            GLError.raise(GLError.INVALID_VALUE);
            return;
        }
        if (pname == 0x1004) {  // GL_TEXTURE_BORDER_COLOR
            int count = Math.min(4, values.length);
            for (int i = 0; i < count; ++i) {
                values[i] = texture.borderColor[i];
            }
            return;
        }
        if (pname == 0x8E46) {  // GL_TEXTURE_SWIZZLE_RGBA
            int[] swizzle = {
                texture.swizzleR, texture.swizzleG, texture.swizzleB, texture.swizzleA};
            int count = Math.min(4, values.length);
            for (int i = 0; i < count; ++i) {
                values[i] = swizzle[i];
            }
            return;
        }
        values[0] = emulation.getTextureParameterf(textureId, pname);
    }

    private static ByteBuffer shortBytes(short[] value) {
        if (value == null) {
            return null;
        }
        ByteBuffer bytes = ByteBuffer.allocate(value.length * 2);
        for (short bits : value) {
            bytes.put((byte) bits).put((byte) (bits >> 8));
        }
        return bytes.position(0);
    }

    private static ByteBuffer longBytes(LongBuffer value) {
        if (value == null) {
            return null;
        }
        LongBuffer source = value.duplicate();
        ByteBuffer bytes = ByteBuffer.allocate(source.remaining() * 8);
        while (source.hasRemaining()) {
            long bits = source.get();
            bytes.put((byte) bits).put((byte) (bits >> 8)).put((byte) (bits >> 16))
                .put((byte) (bits >> 24)).put((byte) (bits >> 32)).put((byte) (bits >> 40))
                .put((byte) (bits >> 48)).put((byte) (bits >> 56));
        }
        return bytes.position(0);
    }

    private static ByteBuffer longBytes(long[] value) {
        if (value == null) {
            return null;
        }
        ByteBuffer bytes = ByteBuffer.allocate(value.length * 8);
        for (long bits : value) {
            bytes.put((byte) bits).put((byte) (bits >> 8)).put((byte) (bits >> 16))
                .put((byte) (bits >> 24)).put((byte) (bits >> 32)).put((byte) (bits >> 40))
                .put((byte) (bits >> 48)).put((byte) (bits >> 56));
        }
        return bytes.position(0);
    }

    /** Copies the remaining bytes of a client buffer into a direct buffer. */
    private static ByteBuffer directCopy(ByteBuffer value) {
        if (value == null) {
            return null;
        }
        ByteBuffer source = value.duplicate();
        ByteBuffer direct = ByteBuffer.allocateDirect(source.remaining());
        direct.put(source);
        direct.flip();
        return direct;
    }

    private static void writeIntResult(IntBuffer params, int value) {
        if (params != null && params.hasRemaining()) {
            params.duplicate().put(value);
        }
    }

    private static void writeIntResult(int[] params, int value) {
        if (params != null && params.length > 0) {
            params[0] = value;
        }
    }

    private static void writeFloatResult(FloatBuffer params, float value) {
        if (params != null && params.hasRemaining()) {
            params.duplicate().put(value);
        }
    }

    private static void writeFloatResult(float[] params, float value) {
        if (params != null && params.length > 0) {
            params[0] = value;
        }
    }

    private static void writeLongResult(LongBuffer params, long value) {
        if (params != null && params.hasRemaining()) {
            params.duplicate().put(value);
        }
    }

    private static void writeLongResult(long[] params, long value) {
        if (params != null && params.length > 0) {
            params[0] = value;
        }
    }

    private static byte[] readNamedBufferBytesChecked(
        int bufferId, long offset, long length) {
        GlEmulation emulation = GlEmulation.get();
        if (!emulation.isBuffer(bufferId)) {
            GLError.raise(GLError.INVALID_VALUE);
            return null;
        }
        CompatBuffer buffer = emulation.buffer(bufferId);
        if (offset < 0 || length < 0 || offset > buffer.byteSize
            || length > buffer.byteSize - offset) {
            GLError.raise(GLError.INVALID_VALUE);
            return null;
        }
        if (length == 0) {
            return new byte[0];
        }
        if (length > Integer.MAX_VALUE) {
            GLError.raise(GLError.INVALID_VALUE);
            return null;
        }
        if (buffer.buffer == null) {
            GLError.raise(GLError.INVALID_OPERATION);
            return null;
        }
        return new byte[(int) length];
    }

    private static ByteBuffer readNamedBufferBytes(
        int bufferId, long offset, long length) {
        byte[] lengthCheck = readNamedBufferBytesChecked(bufferId, offset, length);
        if (lengthCheck == null) {
            return null;
        }
        if (length == 0) {
            return ByteBuffer.allocate(0);
        }
        ByteBuffer scratch = ByteBuffer.allocateDirect((int) length)
            .order(ByteOrder.LITTLE_ENDIAN);
        GlEmulation.get().getNamedBufferSubData(bufferId, offset, scratch);
        scratch.position(0).limit((int) length);
        return scratch;
    }

    private static boolean isSupportedTextureTarget(int target) {
        return target == GlEmulation.GL_TEXTURE_1D
            || target == GlEmulation.GL_TEXTURE_1D_ARRAY
            || target == GlEmulation.GL_TEXTURE_2D
            || target == GlEmulation.GL_TEXTURE_2D_ARRAY
            || target == GlEmulation.GL_TEXTURE_3D
            || target == GlEmulation.GL_TEXTURE_RECTANGLE
            || target == GlEmulation.GL_TEXTURE_CUBE_MAP
            || target == GlEmulation.GL_TEXTURE_CUBE_MAP_ARRAY
            || target == GlEmulation.GL_TEXTURE_2D_MULTISAMPLE
            || target == GlEmulation.GL_TEXTURE_2D_MULTISAMPLE_ARRAY
            || target == GlEmulation.GL_TEXTURE_BUFFER;
    }

    private static int createTextureForTarget(int target) {
        GlEmulation emulation = GlEmulation.get();
        int id = emulation.genTexture();
        CompatTexture texture = emulation.resolveTexture(id);
        if (texture != null) {
            texture.textureTarget = target;
        }
        return id;
    }

    private static int dsaTextureStorageTarget(int textureId, int dimension) {
        CompatTexture texture = GlEmulation.get().resolveTexture(textureId);
        int recorded = texture == null ? 0 : texture.textureTarget;
        if (recorded != 0) {
            if (dimension == 1 && (recorded == GlEmulation.GL_TEXTURE_1D
                || recorded == GlEmulation.GL_TEXTURE_1D_ARRAY)) {
                return recorded;
            }
            if (dimension == 2 && (recorded == GlEmulation.GL_TEXTURE_2D
                || recorded == GlEmulation.GL_TEXTURE_2D_ARRAY
                || recorded == GlEmulation.GL_TEXTURE_RECTANGLE
                || recorded == GlEmulation.GL_TEXTURE_CUBE_MAP
                || recorded == GlEmulation.GL_TEXTURE_CUBE_MAP_ARRAY
                || recorded == GlEmulation.GL_TEXTURE_2D_MULTISAMPLE)) {
                return recorded;
            }
            if (dimension == 3 && (recorded == GlEmulation.GL_TEXTURE_3D
                || recorded == GlEmulation.GL_TEXTURE_2D_MULTISAMPLE_ARRAY)) {
                return recorded;
            }
        }
        return switch (dimension) {
            case 1 -> GlEmulation.GL_TEXTURE_1D;
            case 2 -> GlEmulation.GL_TEXTURE_2D;
            default -> GlEmulation.GL_TEXTURE_3D;
        };
    }

    private static ByteBuffer readTextureImageBytes(
        int textureId, int level, int format, int type) {
        int[] dims = textureReadDimensions(textureId, level);
        if (dims == null) {
            return null;
        }
        GlEmulation emulation = GlEmulation.get();
        long size = emulation.packedImageSize(dims[0], dims[1], dims[2], format, type);
        if (size < 0 || size > Integer.MAX_VALUE) {
            GLError.raise(GLError.INVALID_VALUE);
            return null;
        }
        if (size == 0) {
            return ByteBuffer.allocate(0);
        }
        ByteBuffer scratch = ByteBuffer.allocateDirect((int) size)
            .order(ByteOrder.LITTLE_ENDIAN);
        if (!emulation.getTextureImage(textureId, level, format, type, scratch)) {
            return null;
        }
        scratch.position(0).limit((int) size);
        return scratch;
    }

    private static void readTextureImagePointer(
        int textureId, int level, int format, int type, int bufSize, long pixels) {
        if (bufSize < 0 || pixels == 0L) {
            GLError.raise(GLError.INVALID_VALUE);
            return;
        }
        int[] dims = textureReadDimensions(textureId, level);
        if (dims == null) {
            return;
        }
        GlEmulation emulation = GlEmulation.get();
        long size = emulation.packedImageSize(dims[0], dims[1], dims[2], format, type);
        if (size < 0 || size > Integer.MAX_VALUE) {
            GLError.raise(GLError.INVALID_VALUE);
            return;
        }
        if (bufSize < size) {
            GLError.raise(GLError.INVALID_OPERATION);
            return;
        }
        if (size == 0) {
            return;
        }
        emulation.getTextureImage(textureId, level, format, type,
            MemoryUtil.memByteBuffer(pixels, (int) size));
    }

    private static int[] textureSubImageRegion(
        int textureId, int level, int xoffset, int yoffset, int zoffset,
        int width, int height, int depth) {
        int[] dims = textureReadDimensions(textureId, level);
        if (dims == null) {
            return null;
        }
        if (xoffset < 0 || yoffset < 0 || zoffset < 0
            || width < 0 || height < 0 || depth < 0
            || xoffset > dims[0] || yoffset > dims[1] || zoffset > dims[2]
            || width > dims[0] - xoffset || height > dims[1] - yoffset
            || depth > dims[2] - zoffset) {
            GLError.raise(GLError.INVALID_VALUE);
            return null;
        }
        return new int[] {width, height, depth};
    }

    private static ByteBuffer readTextureSubImageBytes(
        int textureId, int level, int xoffset, int yoffset, int zoffset,
        int width, int height, int depth, int format, int type) {
        int[] region = textureSubImageRegion(
            textureId, level, xoffset, yoffset, zoffset, width, height, depth);
        if (region == null) {
            return null;
        }
        GlEmulation emulation = GlEmulation.get();
        long size = emulation.packedImageSize(
            region[0], region[1], region[2], format, type);
        if (size < 0 || size > Integer.MAX_VALUE) {
            GLError.raise(GLError.INVALID_VALUE);
            return null;
        }
        if (size == 0) {
            return ByteBuffer.allocate(0);
        }
        ByteBuffer scratch = ByteBuffer.allocateDirect((int) size)
            .order(ByteOrder.LITTLE_ENDIAN);
        if (!emulation.getTextureSubImage(
            textureId, level, xoffset, yoffset, zoffset,
            width, height, depth, format, type, scratch)) {
            return null;
        }
        scratch.position(0).limit((int) size);
        return scratch;
    }

    private static void readTextureSubImagePointer(
        int textureId, int level, int xoffset, int yoffset, int zoffset,
        int width, int height, int depth, int format, int type,
        int bufSize, long pixels) {
        if (bufSize < 0 || pixels == 0L) {
            GLError.raise(GLError.INVALID_VALUE);
            return;
        }
        int[] region = textureSubImageRegion(
            textureId, level, xoffset, yoffset, zoffset, width, height, depth);
        if (region == null) {
            return;
        }
        GlEmulation emulation = GlEmulation.get();
        long size = emulation.packedImageSize(
            region[0], region[1], region[2], format, type);
        if (size < 0 || size > Integer.MAX_VALUE) {
            GLError.raise(GLError.INVALID_VALUE);
            return;
        }
        if (bufSize < size) {
            GLError.raise(GLError.INVALID_OPERATION);
            return;
        }
        if (size == 0) {
            return;
        }
        emulation.getTextureSubImage(
            textureId, level, xoffset, yoffset, zoffset,
            width, height, depth, format, type,
            MemoryUtil.memByteBuffer(pixels, (int) size));
    }

    private static void textureParameterFloatValues(
        int textureId, int pname, float[] values, int count) {
        if (values == null || count <= 0) {
            return;
        }
        if (pname == GlEmulation.GL_TEXTURE_BORDER_COLOR) {
            CompatTexture texture = GlEmulation.get().resolveTexture(textureId);
            if (texture == null) {
                GLError.raise(GLError.INVALID_VALUE);
                return;
            }
            if (count < 4) {
                GLError.raise(GLError.INVALID_VALUE);
                return;
            }
            for (int i = 0; i < 4; ++i) {
                texture.borderColor[i] =
                    Math.max(0.0f, Math.min(1.0f, values[i]));
            }
            return;
        }
        GlEmulation.get().textureParameterf(textureId, pname, values[0]);
    }

    private static void decodeShorts(ByteBuffer source, ShortBuffer out) {
        if (source == null || out == null) {
            return;
        }
        ShortBuffer destination = out.duplicate();
        while (destination.hasRemaining() && source.remaining() >= 2) {
            destination.put(source.getShort());
        }
    }

    private static void decodeShorts(ByteBuffer source, short[] out) {
        if (source == null || out == null) {
            return;
        }
        for (int i = 0; i < out.length && source.remaining() >= 2; ++i) {
            out[i] = source.getShort();
        }
    }

    private static void decodeInts(ByteBuffer source, IntBuffer out) {
        if (source == null || out == null) {
            return;
        }
        IntBuffer destination = out.duplicate();
        while (destination.hasRemaining() && source.remaining() >= 4) {
            destination.put(source.getInt());
        }
    }

    private static void decodeInts(ByteBuffer source, int[] out) {
        if (source == null || out == null) {
            return;
        }
        for (int i = 0; i < out.length && source.remaining() >= 4; ++i) {
            out[i] = source.getInt();
        }
    }

    private static void decodeFloats(ByteBuffer source, FloatBuffer out) {
        if (source == null || out == null) {
            return;
        }
        FloatBuffer destination = out.duplicate();
        while (destination.hasRemaining() && source.remaining() >= 4) {
            destination.put(source.getFloat());
        }
    }

    private static void decodeFloats(ByteBuffer source, float[] out) {
        if (source == null || out == null) {
            return;
        }
        for (int i = 0; i < out.length && source.remaining() >= 4; ++i) {
            out[i] = source.getFloat();
        }
    }

    private static void decodeDoubles(ByteBuffer source, DoubleBuffer out) {
        if (source == null || out == null) {
            return;
        }
        DoubleBuffer destination = out.duplicate();
        while (destination.hasRemaining() && source.remaining() >= 8) {
            destination.put(source.getDouble());
        }
    }

    private static void decodeDoubles(ByteBuffer source, double[] out) {
        if (source == null || out == null) {
            return;
        }
        for (int i = 0; i < out.length && source.remaining() >= 8; ++i) {
            out[i] = source.getDouble();
        }
    }

    private static String pointerCString(long address) {
        return address == 0L ? "" : MemoryUtil.memUTF8(address);
    }
}
