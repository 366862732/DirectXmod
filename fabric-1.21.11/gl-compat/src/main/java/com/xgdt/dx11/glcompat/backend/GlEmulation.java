package com.xgdt.dx11.glcompat.backend;

import com.mojang.blaze3d.buffers.GpuBuffer;
import com.mojang.blaze3d.buffers.GpuBufferSlice;
import com.mojang.blaze3d.buffers.GpuFence;
import com.mojang.blaze3d.opengl.GlCompatCommandEncoder;
import com.mojang.blaze3d.opengl.GlCompatDevice;
import com.mojang.blaze3d.opengl.GlConst;
import com.mojang.blaze3d.opengl.GlRenderPass;
import com.mojang.blaze3d.opengl.GlStateManager;
import com.mojang.blaze3d.pipeline.BlendFunction;
import com.mojang.blaze3d.systems.RenderPass;
import com.mojang.blaze3d.pipeline.RenderPipeline;
import com.mojang.blaze3d.platform.DepthTestFunction;
import com.mojang.blaze3d.platform.DestFactor;
import com.mojang.blaze3d.platform.NativeImage;
import com.mojang.blaze3d.platform.SourceFactor;
import com.mojang.blaze3d.systems.CommandEncoder;
import com.mojang.blaze3d.systems.GpuDevice;
import com.mojang.blaze3d.textures.GpuSampler;
import com.mojang.blaze3d.textures.GpuTexture;
import com.mojang.blaze3d.textures.GpuTextureView;
import com.mojang.blaze3d.textures.TextureFormat;
import com.mojang.blaze3d.vertex.VertexFormat;
import com.mojang.blaze3d.vertex.VertexFormatElement;
import com.xgdt.dx11.dx11.Dx11CompatRenderPassFactory;
import com.xgdt.dx11.dx11.Dx11Fence;
import com.xgdt.dx11.dx11.Dx11InstancedRenderPass;
import com.xgdt.dx11.dx11.Dx11Native;
import com.xgdt.dx11.dx11.Dx11ViewportSettable;
import com.xgdt.dx11.dx11.GlCompatService;
import com.xgdt.dx11.dx11.GlCompatService.GlProgramHandle;
import com.xgdt.dx11.dx11.GlSamplerNames;
import com.xgdt.dx11.dx11.GlTextureNames;
import com.xgdt.dx11.glcompat.GlCompatConfig;
import com.xgdt.dx11.glcompat.GlCompatLog;
import com.xgdt.dx11.glcompat.install.GlCompatTransformer;
import com.xgdt.dx11.glcompat.state.GLError;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.OptionalDouble;
import java.util.OptionalInt;
import java.util.concurrent.ConcurrentHashMap;
import org.jspecify.annotations.Nullable;

/**
 * The OpenGL server-state emulation backed by the D3D11 device.
 *
 * <p>Everything the typed shims call lives here: resource registries (GL
 * names to device objects), the fixed-function state machine (blend, depth,
 * cull, masks, texture units, pixel store), and the draw/clear/readback
 * translation onto the vanilla {@link RenderPass} API. All operations execute
 * synchronously on the device's immediate context through public vanilla APIs;
 * there is no second command stream and no GL state to synchronize.</p>
 */
public final class GlEmulation {
    // GL enums the emulation needs
    public static final int GL_TEXTURE_1D = 0x0DE0;
    public static final int GL_TEXTURE_2D = 0x0DE1;
    public static final int GL_TEXTURE_3D = 0x806F;
    public static final int GL_TEXTURE_1D_ARRAY = 0x8C18;
    public static final int GL_TEXTURE_2D_ARRAY = 0x8C1A;
    public static final int GL_TEXTURE_RECTANGLE = 0x84F5;
    public static final int GL_TEXTURE_CUBE_MAP = 0x8513;
    public static final int GL_TEXTURE_CUBE_MAP_ARRAY = 0x9009;
    public static final int GL_TEXTURE_2D_MULTISAMPLE = 0x9100;
    public static final int GL_TEXTURE_2D_MULTISAMPLE_ARRAY = 0x9102;
    public static final int GL_TEXTURE_BUFFER = 0x8C2A;
    public static final int GL_TEXTURE_CUBE_MAP_POSITIVE_X = 0x8515;
    public static final int GL_TEXTURE_CUBE_MAP_NEGATIVE_Z = 0x851A;
    public static final int GL_DRAW_INDIRECT_BUFFER = 0x8F3F;
    public static final int GL_RENDERBUFFER = 0x8D41;
    public static final int GL_RENDERBUFFER_BINDING = 0x8CA7;
    public static final int GL_VERTEX_ARRAY_BINDING = 0x85B5;
    public static final int GL_ACTIVE_TEXTURE = 0x84E0;
    public static final int GL_ARRAY_BUFFER_BINDING = 0x8894;
    public static final int GL_ELEMENT_ARRAY_BUFFER_BINDING = 0x8895;
    public static final int GL_UNIFORM_BUFFER_BINDING = 0x8A28;
    public static final int GL_PIXEL_PACK_BUFFER = 0x88EB;
    public static final int GL_PIXEL_UNPACK_BUFFER = 0x88EC;
    public static final int GL_PIXEL_PACK_BUFFER_BINDING = 0x88ED;
    public static final int GL_PIXEL_UNPACK_BUFFER_BINDING = 0x88EF;
    public static final int GL_COPY_READ_BUFFER_BINDING = 0x8F36;
    public static final int GL_COPY_WRITE_BUFFER_BINDING = 0x8F37;
    public static final int GL_DRAW_INDIRECT_BUFFER_BINDING = 0x8F43;
    public static final int GL_SAMPLER_BINDING = 0x8919;
    public static final int GL_TEXTURE_BINDING_1D = 0x8068;
    public static final int GL_TEXTURE_BINDING_2D = 0x8069;
    public static final int GL_TEXTURE_BINDING_3D = 0x806A;
    public static final int GL_TEXTURE_BINDING_1D_ARRAY = 0x8C1C;
    public static final int GL_TEXTURE_BINDING_2D_ARRAY = 0x8C1D;
    public static final int GL_TEXTURE_BINDING_RECTANGLE = 0x84F6;
    public static final int GL_TEXTURE_BINDING_CUBE_MAP = 0x8514;
    public static final int GL_TEXTURE_BINDING_CUBE_MAP_ARRAY = 0x900A;
    public static final int GL_TEXTURE_BINDING_2D_MULTISAMPLE = 0x9104;
    public static final int GL_TEXTURE_BINDING_2D_MULTISAMPLE_ARRAY = 0x9105;
    public static final int GL_TEXTURE_BINDING_BUFFER = 0x8C2C;
    public static final int GL_DEPTH_RANGE = 0x0B70;
    public static final int GL_LINE_WIDTH = 0x0B21;
    public static final int GL_SAMPLES = 0x80A9;
    public static final int GL_SAMPLE_BUFFERS = 0x80A8;
    public static final int GL_MAX_SAMPLES = 0x8D57;
    public static final int GL_SAMPLE_COVERAGE_VALUE = 0x80AA;
    public static final int GL_SAMPLE_COVERAGE_INVERT = 0x80AB;
    public static final int GL_MULTISAMPLE_CAP = 0x809D;
    public static final int GL_SAMPLE_ALPHA_TO_COVERAGE_CAP = 0x809E;
    public static final int GL_SAMPLE_ALPHA_TO_ONE_CAP = 0x809F;
    public static final int GL_SAMPLE_COVERAGE_CAP = 0x80A0;
    /** GL_SAMPLE_MASK and GL_SAMPLE_MASK_VALUE (GL 3.2 / ARB_texture_multisample). */
    public static final int GL_SAMPLE_MASK_CAP = 0x8E51;
    public static final int GL_SAMPLE_MASK_VALUE = 0x8E52;
    public static final int GL_TEXTURE_CUBE_MAP_SEAMLESS_CAP = 0x884F;
    public static final int GL_PROGRAM_POINT_SIZE_CAP = 0x8642;
    public static final int GL_PRIMITIVE_RESTART_CAP = 0x8F9D;
    public static final int GL_PRIMITIVE_RESTART_INDEX = 0x8F9E;
    public static final int GL_RASTERIZER_DISCARD_CAP = 0x8C89;
    public static final int GL_DEPTH_CLAMP_CAP = 0x864F;
    public static final int GL_LINE_SMOOTH_CAP = 0x0B20;
    public static final int GL_POLYGON_SMOOTH_CAP = 0x0B41;
    public static final int GL_POLYGON_OFFSET_LINE_CAP = 0x2A02;
    public static final int GL_POLYGON_OFFSET_POINT_CAP = 0x2A01;
    public static final int GL_SAMPLE_SHADING_CAP = 0x8C36;
    public static final int GL_MIN_SAMPLE_SHADING_VALUE = 0x8C37;
    public static final int GL_DEBUG_OUTPUT_CAP = 0x92E0;
    public static final int GL_DEBUG_OUTPUT_SYNCHRONOUS_CAP = 0x8242;
    public static final int GL_BLEND = 0x0BE2;
    public static final int GL_BLEND_SRC = 0x0BE1;
    public static final int GL_BLEND_DST = 0x0BE0;
    public static final int GL_BLEND_EQUATION_RGB = 0x8009;
    public static final int GL_BLEND_EQUATION_ALPHA = 0x883D;
    public static final int GL_BLEND_COLOR = 0x8005;
    public static final int GL_COLOR_CLEAR_VALUE = 0x0C22;
    public static final int GL_DEPTH_CLEAR_VALUE = 0x0B73;
    public static final int GL_LINE_WIDTH_RANGE = 0x0B22;
    public static final int GL_ALIASED_LINE_WIDTH_RANGE = 0x846E;
    public static final int GL_POINT_SIZE_RANGE = 0x0B12;
    public static final int GL_POINT_SIZE = 0x0B11;
    public static final int GL_PACK_SWAP_BYTES = 0x0D00;
    public static final int GL_PACK_LSB_FIRST = 0x0D01;
    public static final int GL_PACK_SKIP_PIXELS = 0x0D04;
    public static final int GL_PACK_SKIP_ROWS = 0x0D03;
    public static final int GL_PACK_SKIP_IMAGES = 0x806B;
    public static final int GL_PACK_IMAGE_HEIGHT = 0x806C;
    public static final int GL_UNPACK_LSB_FIRST = 0x0CF1;
    public static final int GL_UNPACK_SWAP_BYTES = 0x0CF0;
    public static final int GL_MAX_3D_TEXTURE_SIZE = 0x8073;
    public static final int GL_MAX_ARRAY_TEXTURE_LAYERS = 0x88FF;
    public static final int GL_MAX_CUBE_MAP_TEXTURE_SIZE = 0x851C;
    public static final int GL_MAX_RENDERBUFFER_SIZE = 0x84E8;
    public static final int GL_MAX_VERTEX_ATTRIB_BINDINGS = 0x82DA;
    public static final int GL_MAX_VERTEX_ATTRIB_RELATIVE_OFFSET = 0x82D9;
    public static final int GL_MAX_UNIFORM_BLOCK_SIZE = 0x8A30;
    public static final int GL_MAX_UNIFORM_BUFFER_BINDINGS = 0x8A2F;
    public static final int GL_UNIFORM_BUFFER_OFFSET_ALIGNMENT = 0x8A34;
    public static final int GL_MAX_TEXTURE_LOD_BIAS = 0x84FD;
    public static final int GL_RENDERBUFFER_WIDTH = 0x8D42;
    public static final int GL_RENDERBUFFER_HEIGHT = 0x8D43;
    public static final int GL_RENDERBUFFER_INTERNAL_FORMAT = 0x8D44;
    public static final int GL_RENDERBUFFER_SAMPLES = 0x8CAB;
    public static final int GL_RENDERBUFFER_RED_SIZE = 0x8D50;
    public static final int GL_RENDERBUFFER_DEPTH_SIZE = 0x8D54;
    public static final int GL_RENDERBUFFER_STENCIL_SIZE = 0x8D55;
    public static final int GL_FRAMEBUFFER_ATTACHMENT_OBJECT_TYPE = 0x8CD0;
    public static final int GL_FRAMEBUFFER_ATTACHMENT_OBJECT_NAME = 0x8CD1;
    public static final int GL_FRAMEBUFFER_ATTACHMENT_TEXTURE_LEVEL = 0x8CD2;
    public static final int GL_FRAMEBUFFER_ATTACHMENT_TEXTURE_CUBE_MAP_FACE = 0x8CD3;
    public static final int GL_FRAMEBUFFER_ATTACHMENT_TEXTURE_LAYER = 0x8CD4;
    public static final int GL_FRAMEBUFFER_ATTACHMENT_COLOR_ENCODING = 0x8210;
    public static final int GL_FRAMEBUFFER_ATTACHMENT_COMPONENT_TYPE = 0x8211;
    public static final int GL_FRAMEBUFFER_ATTACHMENT_RED_SIZE = 0x8212;
    public static final int GL_FRAMEBUFFER_ATTACHMENT_GREEN_SIZE = 0x8213;
    public static final int GL_FRAMEBUFFER_ATTACHMENT_BLUE_SIZE = 0x8214;
    public static final int GL_FRAMEBUFFER_ATTACHMENT_ALPHA_SIZE = 0x8215;
    public static final int GL_FRAMEBUFFER_ATTACHMENT_DEPTH_SIZE = 0x8216;
    public static final int GL_FRAMEBUFFER_ATTACHMENT_STENCIL_SIZE = 0x8217;
    public static final int GL_FRAMEBUFFER_ATTACHMENT_SAMPLES = 0x8CD9;
    public static final int GL_FRAMEBUFFER_BINDING = 0x8CA6;
    public static final int GL_READ_FRAMEBUFFER_BINDING = 0x8CAA;
    public static final int GL_DRAW_FRAMEBUFFER_BINDING = 0x8CA9;
    public static final int GL_FRAMEBUFFER = 0x8D40;
    public static final int GL_READ_FRAMEBUFFER = 0x8CA8;
    public static final int GL_DRAW_FRAMEBUFFER = 0x8CA9;
    public static final int GL_COLOR_ATTACHMENT0 = 0x8CE0;
    public static final int GL_DEPTH_ATTACHMENT = 0x8D00;
    public static final int GL_STENCIL_ATTACHMENT = 0x8D20;
    public static final int GL_DEPTH_STENCIL_ATTACHMENT = 0x821A;
    public static final int GL_STENCIL = 0x1802;
    public static final int GL_DEPTH_STENCIL = 0x84F9;
    public static final int GL_COLOR_BUFFER_BIT = 0x4000;
    public static final int GL_DEPTH_BUFFER_BIT = 0x0100;
    public static final int GL_STENCIL_BUFFER_BIT = 0x0400;
    public static final int GL_FRAMEBUFFER_COMPLETE = 0x8CD5;
    public static final int GL_FRAMEBUFFER_INCOMPLETE_ATTACHMENT = 0x8CD6;
    public static final int GL_FRAMEBUFFER_INCOMPLETE_MISSING_ATTACHMENT = 0x8CD7;
    public static final int GL_FRAMEBUFFER_INCOMPLETE_DRAW_BUFFER = 0x8CDB;
    public static final int GL_FRAMEBUFFER_INCOMPLETE_READ_BUFFER = 0x8CDC;
    public static final int GL_MAX_DRAW_BUFFERS = 0x8824;
    public static final int GL_MAX_COLOR_ATTACHMENTS = 0x8CDF;
    public static final int GL_DRAW_BUFFER0 = 0x8825;
    public static final int GL_READ_BUFFER = 0x0C02;
    public static final int GL_NONE = 0;
    public static final int GL_FUNC_SUBTRACT = 0x800A;
    public static final int GL_FUNC_REVERSE_SUBTRACT = 0x800B;
    public static final int GL_MIN = 0x8007;
    public static final int GL_MAX = 0x8008;
    public static final int GL_COLOR = 0x1800;
    public static final int GL_DEPTH = 0x1801;
    public static final int GL_ARRAY_BUFFER = 0x8892;
    public static final int GL_ELEMENT_ARRAY_BUFFER = 0x8893;
    public static final int GL_UNIFORM_BUFFER = 0x8A11;
    /** Largest block the native uniform path can bind (D3D11's 64 KiB limit). */
    private static final int MAX_UNIFORM_BUFFER_BYTES = 64 * 1024;
    public static final int GL_STREAM_DRAW = 0x88E0;
    public static final int GL_STREAM_READ = 0x88E1;
    public static final int GL_STREAM_COPY = 0x88E2;
    public static final int GL_STATIC_DRAW = 0x88E4;
    public static final int GL_STATIC_READ = 0x88E5;
    public static final int GL_STATIC_COPY = 0x88E6;
    public static final int GL_DYNAMIC_DRAW = 0x88E8;
    public static final int GL_DYNAMIC_READ = 0x88E9;
    public static final int GL_DYNAMIC_COPY = 0x88EA;
    public static final int GL_READ_WRITE = 0x88BA;
    public static final int GL_WRITE_ONLY = 0x88B9;
    public static final int GL_READ_ONLY = 0x88B8;
    public static final int GL_UNPACK_ALIGNMENT = 0x0CF5;
    public static final int GL_UNPACK_ROW_LENGTH = 0x0CF2;
    public static final int GL_UNPACK_SKIP_PIXELS = 0x0CF4;
    public static final int GL_UNPACK_SKIP_ROWS = 0x0CF3;
    public static final int GL_UNPACK_SKIP_IMAGES = 0x806D;
    public static final int GL_UNPACK_IMAGE_HEIGHT = 0x806E;
    public static final int GL_PACK_ALIGNMENT = 0x0D05;
    public static final int GL_PACK_ROW_LENGTH = 0x0D02;
    public static final int GL_NEAREST = 0x2600;
    public static final int GL_LINEAR = 0x2601;
    public static final int GL_NEAREST_MIPMAP_NEAREST = 0x2700;
    public static final int GL_LINEAR_MIPMAP_NEAREST = 0x2701;
    public static final int GL_NEAREST_MIPMAP_LINEAR = 0x2702;
    public static final int GL_LINEAR_MIPMAP_LINEAR = 0x2703;
    public static final int GL_REPEAT = 0x2901;
    public static final int GL_CLAMP = 0x2900;
    public static final int GL_CLAMP_TO_EDGE = 0x812F;
    public static final int GL_CLAMP_TO_BORDER = 0x812D;
    public static final int GL_MIRRORED_REPEAT = 0x8370;
    public static final int GL_MIRROR_CLAMP_TO_EDGE = 0x8743;
    public static final int GL_TEXTURE_BORDER_COLOR = 0x1004;
    public static final int GL_TEXTURE_MAG_FILTER = 0x2800;
    public static final int GL_TEXTURE_MIN_FILTER = 0x2801;
    public static final int GL_TEXTURE_WRAP_S = 0x2802;
    public static final int GL_TEXTURE_WRAP_T = 0x2803;
    public static final int GL_TEXTURE_WRAP_R = 0x8072;
    public static final int GL_TEXTURE_MIN_LOD = 0x813A;
    public static final int GL_TEXTURE_MAX_LOD = 0x813B;
    public static final int GL_TEXTURE_BASE_LEVEL = 0x813C;
    public static final int GL_TEXTURE_MAX_LEVEL = 0x813D;
    public static final int GL_TEXTURE_LOD_BIAS = 0x8501;
    public static final int GL_TEXTURE_SWIZZLE_R = 0x8E42;
    public static final int GL_TEXTURE_SWIZZLE_G = 0x8E43;
    public static final int GL_TEXTURE_SWIZZLE_B = 0x8E44;
    public static final int GL_TEXTURE_SWIZZLE_A = 0x8E45;
    public static final int GL_TEXTURE_SWIZZLE_RGBA = 0x8E46;
    public static final int GL_RED = 0x1903;
    public static final int GL_GREEN = 0x1904;
    public static final int GL_BLUE = 0x1905;
    public static final int GL_ALPHA = 0x1906;
    public static final int GL_ZERO = 0;
    public static final int GL_ONE = 1;
    public static final int GL_TEXTURE_MAX_ANISOTROPY_EXT = 0x84FE;
    public static final int GL_TEXTURE_COMPARE_MODE = 0x884C;
    public static final int GL_TEXTURE_COMPARE_FUNC = 0x884D;
    public static final int GL_COMPARE_REF_TO_TEXTURE = 0x884E;
    // GL 1.5 query objects. Mods gate rendering on occlusion queries, so these
    // must report real GPU sample counts instead of falling into the no-op
    // fallback shims.
    public static final int GL_SAMPLES_PASSED = 0x8914;
    public static final int GL_ANY_SAMPLES_PASSED = 0x8C2F;
    public static final int GL_ANY_SAMPLES_PASSED_CONSERVATIVE = 0x8D6A;
    public static final int GL_TIME_ELAPSED = 0x88BF;
    public static final int GL_CURRENT_QUERY = 0x8865;
    public static final int GL_QUERY_RESULT = 0x8866;
    public static final int GL_QUERY_RESULT_AVAILABLE = 0x8867;
    public static final int GL_QUERY_COUNTER_BITS = 0x8864;
    public static final int GL_QUERY_TARGET = 0x82EA;
    public static final int GL_NEVER = 0x0200;
    public static final int GL_LESS = 0x0201;
    public static final int GL_EQUAL = 0x0202;
    public static final int GL_LEQUAL = 0x0203;
    public static final int GL_GREATER = 0x0204;
    public static final int GL_NOTEQUAL = 0x0205;
    public static final int GL_GEQUAL = 0x0206;
    public static final int GL_ALWAYS = 0x0207;
    public static final int GL_KEEP = 0x1E00;
    public static final int GL_REPLACE = 0x1E01;
    public static final int GL_INCR = 0x1E02;
    public static final int GL_DECR = 0x1E03;
    public static final int GL_INVERT = 0x150A;
    public static final int GL_INCR_WRAP = 0x8507;
    public static final int GL_DECR_WRAP = 0x8508;
    public static final int GL_FRONT = 0x0404;
    public static final int GL_BACK = 0x0405;
    public static final int GL_FRONT_AND_BACK = 0x0408;
    public static final int GL_CW = 0x0900;
    public static final int GL_CCW = 0x0901;
    public static final int GL_FILL = 0x1B02;
    public static final int GL_LINE = 0x1B01;
    public static final int GL_VENDOR = 0x1F00;
    public static final int GL_RENDERER = 0x1F01;
    public static final int GL_VERSION = 0x1F02;
    public static final int GL_EXTENSIONS = 0x1F03;
    public static final int GL_SHADING_LANGUAGE_VERSION = 0x8B8C;
    public static final int GL_VIEWPORT = 0x0BA2;
    public static final int GL_SCISSOR_BOX = 0x0C10;
    public static final int GL_MAX_TEXTURE_SIZE = 0x0D33;
    public static final int GL_MAX_VERTEX_ATTRIBS = 0x8869;
    public static final int GL_MAX_TEXTURE_IMAGE_UNITS = 0x8872;
    public static final int GL_MAX_VERTEX_TEXTURE_IMAGE_UNITS = 0x8B4C;
    public static final int GL_MAX_COMBINED_TEXTURE_IMAGE_UNITS = 0x8B4D;
    public static final int GL_CURRENT_PROGRAM = 0x8B8D;
    public static final int GL_MAJOR_VERSION = 0x821B;
    public static final int GL_MINOR_VERSION = 0x821C;
    public static final int GL_NUM_EXTENSIONS = 0x821D;
    public static final int GL_BLEND_SRC_RGB = 0x80C9;
    public static final int GL_BLEND_DST_RGB = 0x80C8;
    public static final int GL_BLEND_SRC_ALPHA = 0x80CB;
    public static final int GL_BLEND_DST_ALPHA = 0x80CA;
    public static final int GL_BLEND_EQUATION = 0x8009;
    public static final int GL_FUNC_ADD = 0x8006;
    public static final int GL_DEPTH_FUNC = 0x0B74;
    public static final int GL_CULL_FACE_CAP = 0x0B44;
    public static final int GL_BLEND_CAP = 0x0BE2;
    public static final int GL_DEPTH_TEST_CAP = 0x0B71;
    public static final int GL_SCISSOR_TEST_CAP = 0x0C11;
    /** GL_FRAMEBUFFER_SRGB: convert linear output to sRGB on capable targets. */
    public static final int GL_FRAMEBUFFER_SRGB_CAP = 0x8DB9;
    public static final int GL_DITHER_CAP = 0x0BD0;
    public static final int GL_STENCIL_TEST_CAP = 0x0B90;
    public static final int GL_POLYGON_OFFSET_FILL_CAP = 0x8037;
    public static final int GL_COLOR_LOGIC_OP_CAP = 0x0BF2;
    public static final int GL_TEXTURE_COMPRESSION_HINT = 0x84EF;
    public static final int GL_ALREADY_SIGNALED = 0x911A;
    public static final int GL_TIMEOUT_EXPIRED = 0x911B;
    public static final int GL_CONDITION_SATISFIED = 0x911C;
    public static final int GL_WAIT_FAILED = 0x911D;

    /** Extension strings reported through glGetString/glGetStringi. */
    private static final List<String> EXTENSIONS = List.of(
        "GL_ARB_texture_non_power_of_two",
        "GL_ARB_framebuffer_object",
        "GL_EXT_framebuffer_object",
        "GL_ARB_vertex_buffer_object",
        "GL_ARB_shader_objects",
        "GL_ARB_vertex_shader",
        "GL_ARB_fragment_shader",
        "GL_ARB_get_program_binary",
        "GL_EXT_texture_filter_anisotropic",
        "GL_ARB_texture_float",
        "GL_EXT_packed_depth_stencil",
        "GL_ARB_draw_buffers",
        "GL_ARB_draw_buffers_blend",
        "GL_ARB_buffer_storage");

    /** Baseline extensions plus compute when the adapter exposes FL11.0. */
    private static List<String> extensionList() {
        if (!GlCompatService.supportsCompute()) {
            return EXTENSIONS;
        }
        List<String> extensions = new ArrayList<>(EXTENSIONS.size() + 2);
        extensions.addAll(EXTENSIONS);
        extensions.add("GL_ARB_compute_shader");
        extensions.add("GL_ARB_shader_image_load_store");
        return extensions;
    }

    // ---- registries -------------------------------------------------------
    private final Map<Integer, CompatTexture> textures = new ConcurrentHashMap<>();
    /**
     * Synthetic engine names (see {@link GlTextureNames}) to lazily created
     * aliases. Engine textures are owned by the game, so aliases only borrow
     * them; the aliases are reaped once the engine closes the texture.
     */
    private final Map<Integer, CompatTexture> engineTextures = new ConcurrentHashMap<>();
    private int textureAccesses;
    private final Map<Integer, CompatBuffer> buffers = new ConcurrentHashMap<>();
    private final Map<Integer, CompatProgram> programs = new ConcurrentHashMap<>();
    /**
     * Engine-compiled pipeline -> synthetic GL program id whose sampler names
     * and sampler-unit assignments are tracked by this emulation.
     */
    private final Map<RenderPipeline, Integer> enginePipelinePrograms =
        new java.util.IdentityHashMap<>();
    /** Synthetic engine program id -> engine pipeline, for draw-chain routing. */
    private final Map<Integer, RenderPipeline> engineProgramPipelines =
        new ConcurrentHashMap<>();
    private final Map<Integer, ShaderRecord> shaders = new ConcurrentHashMap<>();
    private final Map<Integer, CompatFramebuffer> framebuffers = new ConcurrentHashMap<>();
    private final Map<Integer, CompatRenderbuffer> renderbuffers = new ConcurrentHashMap<>();
    private final Map<Integer, CompatVertexArray> vertexArrays = new ConcurrentHashMap<>();
    private final Map<Integer, CompatSamplerState> samplers = new ConcurrentHashMap<>();
    private final Map<Integer, GpuFence> syncs = new ConcurrentHashMap<>();
    /** GL query names (GL 1.5) and the currently active query per target. */
    private final Map<Integer, GlQuery> queries = new ConcurrentHashMap<>();
    private final Map<Integer, Integer> activeQueries = new HashMap<>();
    private int nextQueryId;
    private int nextTextureId;
    private int nextBufferId;
    private int nextProgramId;
    private int nextShaderId;
    private int nextFramebufferId;
    private int nextRenderbufferId;
    private int boundRenderbufferId;
    private int nextVertexArrayId;
    private int nextSamplerId;
    private int nextSyncId;

    private record ShaderRecord(
        int id, int type, String source, @Nullable Integer referencedBy, boolean deletePending) {
    }

    private static final class CompatSamplerState {
        /** GpuSampler exposes no isClosed(); track it ourselves. */
        boolean closed;
        int minFilter = 0x2702;  // GL_NEAREST_MIPMAP_LINEAR (GL sampler default)
        int magFilter = GL_NEAREST;
        int wrapS = GL_REPEAT;
        int wrapT = GL_REPEAT;
        int wrapR = GL_REPEAT;
        /** GL sampler-object LOD clamp; independent of the texture's state. */
        float minLod = -1000.0f;
        float maxLod = 1000.0f;
        float lodBias;
        float maxAnisotropy = 1.0f;
        final float[] borderColor = {0.0f, 0.0f, 0.0f, 0.0f};
        /** GL_TEXTURE_COMPARE_MODE; GL_COMPARE_REF_TO_TEXTURE for shadows. */
        int compareMode = GL_NONE;
        int compareFunc = GL_LEQUAL;
        @Nullable GpuSampler sampler;
        /** Effective LOD range the cached sampler was built with. */
        float appliedMinLod;
        float appliedMaxLod;

        /** Drops the cached native sampler so the next bind picks up new state. */
        void invalidateSampler() {
            if (this.sampler != null && !this.closed) {
                this.sampler.close();
            }
            this.sampler = null;
            this.closed = false;
        }
    }

    // ---- server state -----------------------------------------------------
    public boolean blendEnabled;
    public int blendSrcColor = 1;   // GL_ONE
    public int blendDstColor = 0;   // GL_ZERO
    public int blendSrcAlpha = 1;
    public int blendDstAlpha = 0;
    public int blendEquationColor = GL_FUNC_ADD;
    public int blendEquationAlpha = GL_FUNC_ADD;
    /** GL constant blend colour (GL default transparent black). */
    public float blendColorR;
    public float blendColorG;
    public float blendColorB;
    public float blendColorA;
    /**
     * Indexed blend/color-mask overrides (GL 4.0 draw-buffers-blend). A null /
     * unset entry means the buffer uses the non-indexed GL state, exactly as
     * the GL spec defines. Clients may set these for every render target they
     * write.
     */
    private final Boolean[] indexedBlendEnabled = new Boolean[CompatFramebuffer.MAX_COLOR_ATTACHMENTS];
    private final boolean[] indexedBlendFuncSet = new boolean[CompatFramebuffer.MAX_COLOR_ATTACHMENTS];
    private final int[] indexedBlendSrcColor = new int[CompatFramebuffer.MAX_COLOR_ATTACHMENTS];
    private final int[] indexedBlendDstColor = new int[CompatFramebuffer.MAX_COLOR_ATTACHMENTS];
    private final int[] indexedBlendSrcAlpha = new int[CompatFramebuffer.MAX_COLOR_ATTACHMENTS];
    private final int[] indexedBlendDstAlpha = new int[CompatFramebuffer.MAX_COLOR_ATTACHMENTS];
    private final boolean[] indexedBlendEquationSet = new boolean[CompatFramebuffer.MAX_COLOR_ATTACHMENTS];
    private final int[] indexedBlendEquationColor = new int[CompatFramebuffer.MAX_COLOR_ATTACHMENTS];
    private final int[] indexedBlendEquationAlpha = new int[CompatFramebuffer.MAX_COLOR_ATTACHMENTS];
    private final boolean[] indexedColorMaskSet = new boolean[CompatFramebuffer.MAX_COLOR_ATTACHMENTS];
    private final boolean[] indexedColorMask = new boolean[CompatFramebuffer.MAX_COLOR_ATTACHMENTS * 4];
    public boolean depthEnabled = true;
    public int depthFuncGL = 0x0201;  // GL_LESS (compat profile default)
    public boolean depthWriteMask = true;
    // GL stencil test state shared across faces (D3D11 keeps a single
    // combined depth-stencil state per draw; see pushStencilState).
    public boolean stencilEnabled;
    public int stencilFuncGL = GL_ALWAYS;
    public int stencilRefGL;
    public int stencilReadMaskGL = 0xFF;
    public int stencilWriteMaskGL = 0xFF;
    public int stencilFailGL = GL_KEEP;
    public int stencilZFailGL = GL_KEEP;
    public int stencilPassGL = GL_KEEP;
    public int clearStencil = 0;
    public boolean cullEnabled;
    public int cullFaceGL = GL_BACK;
    public int frontFaceGL = GL_CCW;
    public boolean colorMaskR = true;
    public boolean colorMaskG = true;
    public boolean colorMaskB = true;
    public boolean colorMaskA = true;
    public int polygonModeGL = GL_FILL;
    public float polygonOffsetFactor;
    public float polygonOffsetUnits;
    public boolean polygonOffsetEnabled;
    public boolean polygonOffsetLineEnabled;
    public boolean polygonOffsetPointEnabled;
    public boolean lineSmoothEnabled;
    public boolean polygonSmoothEnabled;
    public boolean multisampleEnabled = true;
    public boolean sampleAlphaToCoverage;
    public boolean sampleAlphaToOne;
    public boolean sampleCoverageEnabled;
    public float sampleCoverageValue = 1.0f;
    public boolean sampleCoverageInvert;
    public boolean sampleMaskEnabled;
    public int sampleMaskValue = -1;
    public boolean sampleShadingEnabled;
    public float minSampleShadingValue;
    public boolean ditherEnabled = true;
    public boolean seamlessCubeMapEnabled;
    public boolean programPointSizeEnabled;
    public boolean primitiveRestartEnabled;
    public int primitiveRestartIndex = -1;
    public boolean rasterizerDiscardEnabled;
    public boolean depthClampEnabled;
    public boolean debugOutputEnabled;
    public boolean debugOutputSynchronous;
    public long debugCallbackFunction;
    public long debugCallbackUserParam;
    public final List<String> debugGroupStack = new ArrayList<>();
    public final Map<Long, String> objectLabels = new ConcurrentHashMap<>();
    public float lineWidth = 1.0f;
    public double depthRangeNear;
    public double depthRangeFar = 1.0;
    /** GL logic op; only GL_OR_REVERSE has a vanilla pipeline equivalent. */
    public int logicOpGL = 0x1503;  // GL_COPY
    public boolean colorLogicOpEnabled;
    public int activeUnit;
    /** texture unit -> (exact GL target -> texture id). */
    private final Map<Integer, Map<Integer, Integer>> unitTextureBindings = new HashMap<>();
    /** texture unit -> sampler object id (GL33), overrides texture params. */
    private final Map<Integer, Integer> unitSampler = new HashMap<>();
    /** GL image unit -> storage-image binding (from glBindImageTexture). */
    private final Map<Integer, ImageBinding> imageBindings = new HashMap<>();

    private record ImageBinding(
        int textureId, int level, boolean layered, int layer, int access, int format) {
    }
    /** GL uniform-block binding point -> buffer slice (glBindBufferBase/Range). */
    private final Map<Integer, UniformBinding> uniformBindings = new ConcurrentHashMap<>();
    public int unpackAlignment = 4;
    public int unpackRowLength;
    public int unpackSkipPixels;
    public int unpackSkipRows;
    public int unpackSkipImages;
    public int unpackImageHeight;
    public boolean unpackSwapBytes;
    public boolean unpackLsbFirst;
    public int packAlignment = 4;
    public int packRowLength;
    public int packSkipPixels;
    public int packSkipRows;
    public int packSkipImages;
    public int packImageHeight;
    public boolean packSwapBytes;
    public boolean packLsbFirst;
    public final int[] viewport = new int[4];
    public final int[] scissor = new int[4];
    public boolean scissorEnabled;
    /** GL_FRAMEBUFFER_SRGB; disabled by default, applies to draws and clears. */
    public boolean framebufferSrgbEnabled;
    public final float[] clearColor = new float[4];
    public double clearDepth = 1.0;
    public int currentProgram;
    public int drawFboId;
    public int readFboId;
    public CompatVertexArray defaultVertexArray = new CompatVertexArray(0);
    public CompatVertexArray currentVertexArray = this.defaultVertexArray;
    public int arrayBufferId;
    /** Private streaming buffer used by client-memory index draws. */
    private int clientIndexStagingId;
    /**
     * Scratch vertex-slot stride array for custom-pass pipeline lookups.
     * Only slot 0 carries the format stride; the remaining entries stay zero.
     * {@link #pipelineFor} reads it into the pipeline key and the built
     * pipeline clones it, so one array can be reused across draws.
     */
    private final int[] customPassSlotStrides =
        new int[CompatVertexArray.MAX_BINDING_POINTS];
    /**
     * Reusable staging copy for client-memory indexed draws.  The staged
     * bytes are uploaded synchronously by bufferData() before the next call
     * reuses this buffer, so a single grown-as-needed copy replaces one heap
     * allocation per GL draw.
     */
    private @Nullable ByteBuffer clientIndexStagingBytes;
    /**
     * GL buffer target -> GL buffer name for targets that are not tracked by
     * the current VAO (uniform, copy, pixel pack/unpack, shader storage).
     */
    private final Map<Integer, Integer> bufferBindings = new ConcurrentHashMap<>();

    // ---- device plumbing --------------------------------------------------
    /** Render pass currently open, with the exact views it was created for. */
    private @Nullable RenderPass openPass;
    private GpuTextureView @Nullable [] openPassColors;
    private @Nullable GpuTextureView openPassDepth;
    /**
     * Snapshot views bound for the current open pass when a sampled texture
     * aliases one of that pass's render targets.  Cleared with the pass; the
     * underlying copies stay cached on the texture object.
     */
    private final IdentityHashMap<GpuTexture, GpuTextureView> passSnapshots =
        new IdentityHashMap<>();
    private final Map<PipelineKey, RenderPipeline> pipelineCache = new ConcurrentHashMap<>();
    /**
     * Reusable per-draw resolution scratch. GL state is render-thread bound and
     * a draw never recurses into another draw, so the layout tables can live
     * for the emulation lifetime instead of being allocated per call.
     */
    private final List<Attribute> drawAttributes = new ArrayList<>();
    private final CompatBuffer[] drawSlotBuffers =
        new CompatBuffer[CompatVertexArray.MAX_BINDING_POINTS];
    private final int[] drawSlotStrides = new int[CompatVertexArray.MAX_BINDING_POINTS];
    private final int[] drawSlotNaturalStrides = new int[CompatVertexArray.MAX_BINDING_POINTS];
    private final int[] drawSlotDeclaredStrides = new int[CompatVertexArray.MAX_BINDING_POINTS];
    /**
     * Reusable packed command storage for batched engine-sink multi-draws.
     * Indexed batches use four ints per command (firstIndex, count,
     * baseVertex, instances); array batches use three.
     */
    private int[] sinkBatchScratch = new int[64];
    private long frameDraws;
    /**
     * Compat draws per program since the previous present. A world frame with
     * zero terrain-program draws is sky-only, which is the decisive difference
     * between a broken gbuffer and a camera that cannot see terrain.
     */
    private final Map<Integer, Integer> frameDrawsByProgram = new HashMap<>();
    /** Last depth attachment each program drew into this frame. */
    private final Map<Integer, GpuTexture> programDepthTargets = new HashMap<>();
    private long frameCount;
    /** Programs whose one-time terrain state dump has already been logged. */
    private final java.util.Set<Integer> chunkDiagnosticsLogged = new java.util.HashSet<>();
    /** Programs whose one-time multi-draw batch dump has already been logged. */
    private final java.util.Set<Integer> multiDrawDiagnosticsLogged = new java.util.HashSet<>();
    /** Pipeline keys already written to the diagnostic log (bounded). */
    private final java.util.Set<String> pipelineKeysLogged = new java.util.HashSet<>();
    /** Custom-pass probe keys already written (bounded). */
    private final java.util.Set<String> customPassProbes = new java.util.HashSet<>();
    /** Custom-pass draw count per program, used to delay the second probe. */
    private final Map<Integer, Integer> customPassDrawCounts = new HashMap<>();
    /** Present numbers whose frame probe has already been logged. */
    private final java.util.Set<Long> presentProbes = new java.util.HashSet<>();
    /** Number of full-frame probe screenshots already written (bounded). */
    private int probeScreenshots;
    /** Custom-pass draws in the current frame; proves a pack is producing frames. */
    private int frameCustomPassDraws;
    /** Number of final-pass texture PNGs already written (bounded). */
    private int finalPassDumps;
    /** Framebuffer/clear-color combinations already logged (bounded). */
    private final java.util.Set<String> clearDiagnosticsLogged = new java.util.HashSet<>();

    private boolean closed;
    /** Incremented by glBindFramebuffer; lets a custom pass detect an explicit bind. */
    private long framebufferBindSerial;
    /**
     * Whether bounded rendering diagnostics are enabled. The full-target
     * readbacks dominated the render thread when probes ran unconditionally,
     * so both the probes and their per-draw bookkeeping are opt-in.
     */
    private final boolean probes = GlCompatConfig.probes();

    private GlEmulation() {
        GlCompatService.installCustomPassDrawer(this::drawCustomPass);
        GlCompatService.installRenderPassListener(this::onRenderPassOpened);
        GlCompatService.installEngineSamplerResolver(this::resolveEngineSampler);
        GlCompatService.installEnginePipelineResolver(GlCompatDevice::resolveEnginePipeline);
        GlCompatService.installChainModeQuery(GlCompatTransformer::chainHooks);
        GlCompatService.installChainDrawExecutor(this::executeChainDraw);
        GlCompatService.installEngineBufferBridge(new GlCompatService.EngineBufferBridge() {
            @Override
            public int allocateBufferId(long size) {
                return GlEmulation.this.allocateBorrowedBufferId(size);
            }

            @Override
            public boolean registerBuffer(int id, GpuBuffer buffer, long size) {
                return GlEmulation.this.registerBorrowedBuffer(id, buffer, size);
            }

            @Override
            public void unregisterBuffer(int id) {
                GlEmulation.this.unregisterBorrowedBuffer(id);
            }
        });
        if (this.probes) {
            GlCompatService.installPresentListener(this::probePresentedTarget);
        }
    }

    /**
     * Snapshot of the GL server state a chain draw can change while it runs
     * through the inherited GL encoder path. The encoder applies its pipeline
     * state, binds its engine vertex array and binds an element buffer; those
     * changes belong to the engine's own draw and must not leak into the raw
     * GL state mods keep across draws.
     */
    private static final class ChainState {
        int currentProgram;
        int drawFboId;
        int readFboId;
        int activeUnit;
        int arrayBufferId;
        CompatVertexArray vertexArray;
        @Nullable Integer vertexArrayElementBuffer;
        @Nullable Integer vertexArrayBindingBuffer0;
        long vertexArrayBindingOffset0;
        int vertexArrayBindingStride0;
        int vertexArrayBindingDivisor0;

        boolean blendEnabled;
        int blendSrcColor;
        int blendDstColor;
        int blendSrcAlpha;
        int blendDstAlpha;
        int blendEquationColor;
        int blendEquationAlpha;
        float blendColorR;
        float blendColorG;
        float blendColorB;
        float blendColorA;
        final Boolean[] indexedBlendEnabled =
            new Boolean[CompatFramebuffer.MAX_COLOR_ATTACHMENTS];
        final boolean[] indexedBlendFuncSet =
            new boolean[CompatFramebuffer.MAX_COLOR_ATTACHMENTS];
        final int[] indexedBlendSrcColor =
            new int[CompatFramebuffer.MAX_COLOR_ATTACHMENTS];
        final int[] indexedBlendDstColor =
            new int[CompatFramebuffer.MAX_COLOR_ATTACHMENTS];
        final int[] indexedBlendSrcAlpha =
            new int[CompatFramebuffer.MAX_COLOR_ATTACHMENTS];
        final int[] indexedBlendDstAlpha =
            new int[CompatFramebuffer.MAX_COLOR_ATTACHMENTS];
        final boolean[] indexedBlendEquationSet =
            new boolean[CompatFramebuffer.MAX_COLOR_ATTACHMENTS];
        final int[] indexedBlendEquationColor =
            new int[CompatFramebuffer.MAX_COLOR_ATTACHMENTS];
        final int[] indexedBlendEquationAlpha =
            new int[CompatFramebuffer.MAX_COLOR_ATTACHMENTS];
        final boolean[] indexedColorMaskSet =
            new boolean[CompatFramebuffer.MAX_COLOR_ATTACHMENTS];
        final boolean[] indexedColorMask =
            new boolean[CompatFramebuffer.MAX_COLOR_ATTACHMENTS * 4];

        boolean depthEnabled;
        int depthFuncGL;
        boolean depthWriteMask;
        boolean stencilEnabled;
        int stencilFuncGL;
        int stencilRefGL;
        int stencilReadMaskGL;
        int stencilWriteMaskGL;
        int stencilFailGL;
        int stencilZFailGL;
        int stencilPassGL;
        int clearStencil;
        boolean cullEnabled;
        int cullFaceGL;
        int frontFaceGL;
        boolean colorMaskR;
        boolean colorMaskG;
        boolean colorMaskB;
        boolean colorMaskA;
        int polygonModeGL;
        float polygonOffsetFactor;
        float polygonOffsetUnits;
        boolean polygonOffsetEnabled;
        boolean polygonOffsetLineEnabled;
        boolean polygonOffsetPointEnabled;
        boolean lineSmoothEnabled;
        boolean polygonSmoothEnabled;
        boolean multisampleEnabled;
        boolean sampleAlphaToCoverage;
        boolean sampleAlphaToOne;
        boolean sampleCoverageEnabled;
        float sampleCoverageValue;
        boolean sampleCoverageInvert;
        boolean sampleMaskEnabled;
        int sampleMaskValue;
        boolean sampleShadingEnabled;
        float minSampleShadingValue;
        boolean ditherEnabled;
        boolean seamlessCubeMapEnabled;
        boolean programPointSizeEnabled;
        boolean primitiveRestartEnabled;
        int primitiveRestartIndex;
        boolean rasterizerDiscardEnabled;
        boolean depthClampEnabled;
        float lineWidth;
        double depthRangeNear;
        double depthRangeFar;
        boolean colorLogicOpEnabled;
        int logicOpGL;
        boolean scissorEnabled;
        boolean framebufferSrgbEnabled;
        final int[] viewport = new int[4];
        final int[] scissor = new int[4];

        final Map<Integer, Integer> bufferBindings = new HashMap<>();
        final Map<Integer, UniformBinding> uniformBindings = new HashMap<>();
        final Map<Integer, Integer> unitSampler = new HashMap<>();
        final Map<Integer, Map<Integer, Integer>> unitTextureBindings = new HashMap<>();
        final Map<Integer, ImageBinding> imageBindings = new HashMap<>();
    }

    private final List<ChainState> chainStates = new ArrayList<>();
    private int chainDepth;

    private ChainState enterChainState() {
        ChainState state;
        if (this.chainDepth < this.chainStates.size()) {
            state = this.chainStates.get(this.chainDepth);
        } else {
            state = new ChainState();
            this.chainStates.add(state);
        }
        this.chainDepth++;
        this.captureChainState(state);
        return state;
    }

    private void exitChainState() {
        if (this.chainDepth > 0) {
            --this.chainDepth;
        }
    }

    private void captureChainState(ChainState state) {
        state.currentProgram = this.currentProgram;
        state.drawFboId = this.drawFboId;
        state.readFboId = this.readFboId;
        state.activeUnit = this.activeUnit;
        state.arrayBufferId = this.arrayBufferId;
        CompatVertexArray vao = this.currentVertexArray;
        state.vertexArray = vao;
        state.vertexArrayElementBuffer = vao.elementBuffer;
        state.vertexArrayBindingBuffer0 = vao.bindingBuffer[0];
        state.vertexArrayBindingOffset0 = vao.bindingOffset[0];
        state.vertexArrayBindingStride0 = vao.bindingStride[0];
        state.vertexArrayBindingDivisor0 = vao.bindingDivisor[0];

        state.blendEnabled = this.blendEnabled;
        state.blendSrcColor = this.blendSrcColor;
        state.blendDstColor = this.blendDstColor;
        state.blendSrcAlpha = this.blendSrcAlpha;
        state.blendDstAlpha = this.blendDstAlpha;
        state.blendEquationColor = this.blendEquationColor;
        state.blendEquationAlpha = this.blendEquationAlpha;
        state.blendColorR = this.blendColorR;
        state.blendColorG = this.blendColorG;
        state.blendColorB = this.blendColorB;
        state.blendColorA = this.blendColorA;
        System.arraycopy(this.indexedBlendEnabled, 0, state.indexedBlendEnabled, 0,
            state.indexedBlendEnabled.length);
        System.arraycopy(this.indexedBlendFuncSet, 0, state.indexedBlendFuncSet, 0,
            state.indexedBlendFuncSet.length);
        System.arraycopy(this.indexedBlendSrcColor, 0, state.indexedBlendSrcColor, 0,
            state.indexedBlendSrcColor.length);
        System.arraycopy(this.indexedBlendDstColor, 0, state.indexedBlendDstColor, 0,
            state.indexedBlendDstColor.length);
        System.arraycopy(this.indexedBlendSrcAlpha, 0, state.indexedBlendSrcAlpha, 0,
            state.indexedBlendSrcAlpha.length);
        System.arraycopy(this.indexedBlendDstAlpha, 0, state.indexedBlendDstAlpha, 0,
            state.indexedBlendDstAlpha.length);
        System.arraycopy(this.indexedBlendEquationSet, 0, state.indexedBlendEquationSet, 0,
            state.indexedBlendEquationSet.length);
        System.arraycopy(this.indexedBlendEquationColor, 0, state.indexedBlendEquationColor, 0,
            state.indexedBlendEquationColor.length);
        System.arraycopy(this.indexedBlendEquationAlpha, 0, state.indexedBlendEquationAlpha, 0,
            state.indexedBlendEquationAlpha.length);
        System.arraycopy(this.indexedColorMaskSet, 0, state.indexedColorMaskSet, 0,
            state.indexedColorMaskSet.length);
        System.arraycopy(this.indexedColorMask, 0, state.indexedColorMask, 0,
            state.indexedColorMask.length);

        state.depthEnabled = this.depthEnabled;
        state.depthFuncGL = this.depthFuncGL;
        state.depthWriteMask = this.depthWriteMask;
        state.stencilEnabled = this.stencilEnabled;
        state.stencilFuncGL = this.stencilFuncGL;
        state.stencilRefGL = this.stencilRefGL;
        state.stencilReadMaskGL = this.stencilReadMaskGL;
        state.stencilWriteMaskGL = this.stencilWriteMaskGL;
        state.stencilFailGL = this.stencilFailGL;
        state.stencilZFailGL = this.stencilZFailGL;
        state.stencilPassGL = this.stencilPassGL;
        state.clearStencil = this.clearStencil;
        state.cullEnabled = this.cullEnabled;
        state.cullFaceGL = this.cullFaceGL;
        state.frontFaceGL = this.frontFaceGL;
        state.colorMaskR = this.colorMaskR;
        state.colorMaskG = this.colorMaskG;
        state.colorMaskB = this.colorMaskB;
        state.colorMaskA = this.colorMaskA;
        state.polygonModeGL = this.polygonModeGL;
        state.polygonOffsetFactor = this.polygonOffsetFactor;
        state.polygonOffsetUnits = this.polygonOffsetUnits;
        state.polygonOffsetEnabled = this.polygonOffsetEnabled;
        state.polygonOffsetLineEnabled = this.polygonOffsetLineEnabled;
        state.polygonOffsetPointEnabled = this.polygonOffsetPointEnabled;
        state.lineSmoothEnabled = this.lineSmoothEnabled;
        state.polygonSmoothEnabled = this.polygonSmoothEnabled;
        state.multisampleEnabled = this.multisampleEnabled;
        state.sampleAlphaToCoverage = this.sampleAlphaToCoverage;
        state.sampleAlphaToOne = this.sampleAlphaToOne;
        state.sampleCoverageEnabled = this.sampleCoverageEnabled;
        state.sampleCoverageValue = this.sampleCoverageValue;
        state.sampleCoverageInvert = this.sampleCoverageInvert;
        state.sampleMaskEnabled = this.sampleMaskEnabled;
        state.sampleMaskValue = this.sampleMaskValue;
        state.sampleShadingEnabled = this.sampleShadingEnabled;
        state.minSampleShadingValue = this.minSampleShadingValue;
        state.ditherEnabled = this.ditherEnabled;
        state.seamlessCubeMapEnabled = this.seamlessCubeMapEnabled;
        state.programPointSizeEnabled = this.programPointSizeEnabled;
        state.primitiveRestartEnabled = this.primitiveRestartEnabled;
        state.primitiveRestartIndex = this.primitiveRestartIndex;
        state.rasterizerDiscardEnabled = this.rasterizerDiscardEnabled;
        state.depthClampEnabled = this.depthClampEnabled;
        state.lineWidth = this.lineWidth;
        state.depthRangeNear = this.depthRangeNear;
        state.depthRangeFar = this.depthRangeFar;
        state.colorLogicOpEnabled = this.colorLogicOpEnabled;
        state.logicOpGL = this.logicOpGL;
        state.scissorEnabled = this.scissorEnabled;
        state.framebufferSrgbEnabled = this.framebufferSrgbEnabled;
        System.arraycopy(this.viewport, 0, state.viewport, 0, state.viewport.length);
        System.arraycopy(this.scissor, 0, state.scissor, 0, state.scissor.length);

        state.bufferBindings.clear();
        state.bufferBindings.putAll(this.bufferBindings);
        state.uniformBindings.clear();
        state.uniformBindings.putAll(this.uniformBindings);
        state.unitSampler.clear();
        state.unitSampler.putAll(this.unitSampler);
        state.imageBindings.clear();
        state.imageBindings.putAll(this.imageBindings);
        Iterator<Map.Entry<Integer, Map<Integer, Integer>>> staleUnits =
            state.unitTextureBindings.entrySet().iterator();
        while (staleUnits.hasNext()) {
            if (!this.unitTextureBindings.containsKey(staleUnits.next().getKey())) {
                staleUnits.remove();
            }
        }
        for (Map.Entry<Integer, Map<Integer, Integer>> entry :
            this.unitTextureBindings.entrySet()) {
            Map<Integer, Integer> copy = state.unitTextureBindings.get(entry.getKey());
            if (copy == null) {
                copy = new HashMap<>();
                state.unitTextureBindings.put(entry.getKey(), copy);
            } else {
                copy.clear();
            }
            copy.putAll(entry.getValue());
        }
    }

    private void restoreChainState(ChainState state) {
        this.currentProgram = state.currentProgram;
        this.drawFboId = state.drawFboId;
        this.readFboId = state.readFboId;
        this.activeUnit = state.activeUnit;
        this.arrayBufferId = state.arrayBufferId;
        CompatVertexArray vao = state.vertexArray;
        this.currentVertexArray = vao;
        vao.elementBuffer = state.vertexArrayElementBuffer;
        vao.bindingBuffer[0] = state.vertexArrayBindingBuffer0;
        vao.bindingOffset[0] = state.vertexArrayBindingOffset0;
        vao.bindingStride[0] = state.vertexArrayBindingStride0;
        vao.bindingDivisor[0] = state.vertexArrayBindingDivisor0;

        this.blendEnabled = state.blendEnabled;
        this.blendSrcColor = state.blendSrcColor;
        this.blendDstColor = state.blendDstColor;
        this.blendSrcAlpha = state.blendSrcAlpha;
        this.blendDstAlpha = state.blendDstAlpha;
        this.blendEquationColor = state.blendEquationColor;
        this.blendEquationAlpha = state.blendEquationAlpha;
        this.blendColorR = state.blendColorR;
        this.blendColorG = state.blendColorG;
        this.blendColorB = state.blendColorB;
        this.blendColorA = state.blendColorA;
        System.arraycopy(state.indexedBlendEnabled, 0, this.indexedBlendEnabled, 0,
            state.indexedBlendEnabled.length);
        System.arraycopy(state.indexedBlendFuncSet, 0, this.indexedBlendFuncSet, 0,
            state.indexedBlendFuncSet.length);
        System.arraycopy(state.indexedBlendSrcColor, 0, this.indexedBlendSrcColor, 0,
            state.indexedBlendSrcColor.length);
        System.arraycopy(state.indexedBlendDstColor, 0, this.indexedBlendDstColor, 0,
            state.indexedBlendDstColor.length);
        System.arraycopy(state.indexedBlendSrcAlpha, 0, this.indexedBlendSrcAlpha, 0,
            state.indexedBlendSrcAlpha.length);
        System.arraycopy(state.indexedBlendDstAlpha, 0, this.indexedBlendDstAlpha, 0,
            state.indexedBlendDstAlpha.length);
        System.arraycopy(state.indexedBlendEquationSet, 0, this.indexedBlendEquationSet, 0,
            state.indexedBlendEquationSet.length);
        System.arraycopy(state.indexedBlendEquationColor, 0, this.indexedBlendEquationColor, 0,
            state.indexedBlendEquationColor.length);
        System.arraycopy(state.indexedBlendEquationAlpha, 0, this.indexedBlendEquationAlpha, 0,
            state.indexedBlendEquationAlpha.length);
        System.arraycopy(state.indexedColorMaskSet, 0, this.indexedColorMaskSet, 0,
            state.indexedColorMaskSet.length);
        System.arraycopy(state.indexedColorMask, 0, this.indexedColorMask, 0,
            state.indexedColorMask.length);

        this.depthEnabled = state.depthEnabled;
        this.depthFuncGL = state.depthFuncGL;
        this.depthWriteMask = state.depthWriteMask;
        this.stencilEnabled = state.stencilEnabled;
        this.stencilFuncGL = state.stencilFuncGL;
        this.stencilRefGL = state.stencilRefGL;
        this.stencilReadMaskGL = state.stencilReadMaskGL;
        this.stencilWriteMaskGL = state.stencilWriteMaskGL;
        this.stencilFailGL = state.stencilFailGL;
        this.stencilZFailGL = state.stencilZFailGL;
        this.stencilPassGL = state.stencilPassGL;
        this.clearStencil = state.clearStencil;
        this.cullEnabled = state.cullEnabled;
        this.cullFaceGL = state.cullFaceGL;
        this.frontFaceGL = state.frontFaceGL;
        this.colorMaskR = state.colorMaskR;
        this.colorMaskG = state.colorMaskG;
        this.colorMaskB = state.colorMaskB;
        this.colorMaskA = state.colorMaskA;
        this.polygonModeGL = state.polygonModeGL;
        this.polygonOffsetFactor = state.polygonOffsetFactor;
        this.polygonOffsetUnits = state.polygonOffsetUnits;
        this.polygonOffsetEnabled = state.polygonOffsetEnabled;
        this.polygonOffsetLineEnabled = state.polygonOffsetLineEnabled;
        this.polygonOffsetPointEnabled = state.polygonOffsetPointEnabled;
        this.lineSmoothEnabled = state.lineSmoothEnabled;
        this.polygonSmoothEnabled = state.polygonSmoothEnabled;
        this.multisampleEnabled = state.multisampleEnabled;
        this.sampleAlphaToCoverage = state.sampleAlphaToCoverage;
        this.sampleAlphaToOne = state.sampleAlphaToOne;
        this.sampleCoverageEnabled = state.sampleCoverageEnabled;
        this.sampleCoverageValue = state.sampleCoverageValue;
        this.sampleCoverageInvert = state.sampleCoverageInvert;
        this.sampleMaskEnabled = state.sampleMaskEnabled;
        this.sampleMaskValue = state.sampleMaskValue;
        this.sampleShadingEnabled = state.sampleShadingEnabled;
        this.minSampleShadingValue = state.minSampleShadingValue;
        this.ditherEnabled = state.ditherEnabled;
        this.seamlessCubeMapEnabled = state.seamlessCubeMapEnabled;
        this.programPointSizeEnabled = state.programPointSizeEnabled;
        this.primitiveRestartEnabled = state.primitiveRestartEnabled;
        this.primitiveRestartIndex = state.primitiveRestartIndex;
        this.rasterizerDiscardEnabled = state.rasterizerDiscardEnabled;
        this.depthClampEnabled = state.depthClampEnabled;
        this.lineWidth = state.lineWidth;
        this.depthRangeNear = state.depthRangeNear;
        this.depthRangeFar = state.depthRangeFar;
        this.colorLogicOpEnabled = state.colorLogicOpEnabled;
        this.logicOpGL = state.logicOpGL;
        this.scissorEnabled = state.scissorEnabled;
        this.framebufferSrgbEnabled = state.framebufferSrgbEnabled;
        System.arraycopy(state.viewport, 0, this.viewport, 0, state.viewport.length);
        System.arraycopy(state.scissor, 0, this.scissor, 0, state.scissor.length);

        this.bufferBindings.clear();
        this.bufferBindings.putAll(state.bufferBindings);
        this.uniformBindings.clear();
        this.uniformBindings.putAll(state.uniformBindings);
        this.unitSampler.clear();
        this.unitSampler.putAll(state.unitSampler);
        this.imageBindings.clear();
        this.imageBindings.putAll(state.imageBindings);
        for (Map.Entry<Integer, Map<Integer, Integer>> entry :
            state.unitTextureBindings.entrySet()) {
            Map<Integer, Integer> live = this.unitTextureBindings.get(entry.getKey());
            if (live == null) {
                this.unitTextureBindings.put(entry.getKey(), new HashMap<>(entry.getValue()));
            } else {
                live.clear();
                live.putAll(entry.getValue());
            }
        }
        this.unitTextureBindings.keySet().removeIf(
            unit -> !state.unitTextureBindings.containsKey(unit));

        mirrorState();
        mirrorActiveTexture(this.activeUnit);
        mirrorFramebufferBinding();
        try {
            for (int unit = 0; unit < GlStateManager.TEXTURES.length; ++unit) {
                mirrorTextureBinding(
                    unit, GL_TEXTURE_2D, boundTextureId(unit, GL_TEXTURE_2D));
            }
        } catch (LinkageError | RuntimeException error) {
            failGlStateManagerMirror(error);
        }
    }

    private boolean executeChainDraw(
        GlRenderPass pass,
        boolean indexed,
        int first,
        int count,
        int baseVertex,
        int instanceCount,
        VertexFormat.IndexType indexType) {
        GlCompatCommandEncoder encoder = GlCompatDevice.commandEncoder();
        if (encoder == null) {
            return false;
        }
        ChainState state = this.enterChainState();
        // The inherited encoder path binds a program and a vertex array
        // through the GL shims, and those shims close the open compatibility
        // pass.  Detach the pass that owns this draw so the chain cannot close
        // it mid-draw; the pass is put back once the chain returns.
        RenderPass inFlightPass = this.openPass;
        GpuTextureView[] inFlightColors = this.openPassColors;
        GpuTextureView inFlightDepth = this.openPassDepth;
        this.openPass = null;
        this.openPassColors = null;
        this.openPassDepth = null;
        try {
            encoder.glcompat$executeDraw(
                pass, indexed, first, count, baseVertex, instanceCount, indexType);
            return true;
        } finally {
            try {
                RenderPass chainPass = this.openPass;
                this.openPass = inFlightPass;
                this.openPassColors = inFlightColors;
                this.openPassDepth = inFlightDepth;
                if (chainPass != null && chainPass != inFlightPass) {
                    chainPass.close();
                }
                this.restoreChainState(state);
            } finally {
                this.exitChainState();
            }
        }
    }

    private int allocateBorrowedBufferId(long size) {
        return ++this.nextBufferId;
    }

    private boolean registerBorrowedBuffer(int id, GpuBuffer buffer, long size) {
        if (id <= 0 || buffer == null || size <= 0L) {
            return false;
        }
        CompatBuffer borrowed = new CompatBuffer(id);
        borrowed.buffer = buffer;
        borrowed.byteSize = size;
        borrowed.borrowed = true;
        this.buffers.put(id, borrowed);
        return true;
    }

    private void unregisterBorrowedBuffer(int id) {
        CompatBuffer borrowed = this.buffers.remove(id);
        if (borrowed == null) {
            return;
        }
        discardMapping(borrowed);
        if (this.arrayBufferId == id) {
            this.arrayBufferId = 0;
        }
        detachBufferTextures(id);
        borrowed.buffer = null;
        borrowed.byteSize = 0;
        borrowed.mirror = null;
        borrowed.stagedCopySource = null;
    }

    /**
     * Registers a GL program handle for an engine-compiled pipeline. The
     * handle exposes the pipeline's reflected sampler names so raw GL calls
     * such as glProgramUniform1i(program, glGetUniformLocation(program,
     * "LodId"), unit) record per-pipeline sampler units that the D3D11 render
     * pass can resolve for shader texture slots the pass never bound.
     */
    public synchronized int registerEnginePipelineProgram(
        RenderPipeline pipeline, String label, List<String> samplerNames) {
        Integer existing = this.enginePipelinePrograms.get(pipeline);
        if (existing != null) {
            return existing;
        }
        int id = ++this.nextProgramId;
        CompatProgram program = new CompatProgram(id);
        program.handle = GlCompatService.engineProgramHandle(id, label, samplerNames);
        program.chunkDiagnosticState = 0;
        program.linked = true;
        this.programs.put(id, program);
        this.enginePipelinePrograms.put(pipeline, id);
        this.engineProgramPipelines.put(id, pipeline);
        return id;
    }

    /** Drops the pipeline -> program mapping after the engine clears its pipeline cache. */
    public synchronized void clearEnginePipelinePrograms() {
        this.enginePipelinePrograms.clear();
        this.engineProgramPipelines.clear();
    }

    /**
     * Resolves a shader sampler that the engine render pass never supplied:
     * the pipeline's GL program names a texture unit (default 0, as in GL),
     * and the GL texture and sampler objects bound on that unit supply the
     * view and sampler D3D11 binds. Returns null when nothing usable is bound.
     */
    private GlCompatService.@Nullable EngineSamplerBinding resolveEngineSampler(
        RenderPipeline pipeline, String samplerName) {
        if (pipeline == null) {
            return null;
        }
        Integer programId = this.enginePipelinePrograms.get(pipeline);
        if (programId == null) {
            return null;
        }
        CompatProgram program = this.programs.get(programId);
        if (program == null) {
            return null;
        }
        // Only resolve samplers whose texture unit was explicitly assigned
        // through the GL program (glUniform1i/glProgramUniform1i on the
        // sampler location). Defaulting an unassigned sampler to unit 0 would
        // attach whatever stale texture happens to sit on the shared GL state
        // to engine pipelines that intentionally leave a slot unused.
        Integer assigned = program.samplerUnits.get(samplerName);
        if (assigned == null || assigned < 0) {
            return null;
        }
        int unit = assigned;
        CompatTexture texture = boundTextureForUnit(unit, true);
        if (texture == null || texture.gpuTexture() == null) {
            return null;
        }
        GpuDevice device = device();
        if (device == null) {
            return null;
        }
        GpuTextureView view = texture.samplingView(device);
        if (view == null) {
            return null;
        }
        GpuSampler sampler = null;
        Integer samplerObjectId = this.unitSampler.get(unit);
        if (samplerObjectId != null) {
            sampler = samplerForBinding(device, samplerObjectId, texture);
        }
        if (sampler == null) {
            sampler = texture.sampler(device);
        }
        if (sampler == null) {
            return null;
        }
        return new GlCompatService.EngineSamplerBinding(view, sampler);
    }

    /**
     * Mirrors {@code GlCommandEncoder.createRenderPass}: opening a pass resets
     * the GL viewport to the full target. The D3D11 encoder has no GL context,
     * so the compatibility layer is told about the new target explicitly.
     * Compat passes created by this class are not reported: they are opened
     * after GL code may already have set the viewport for them.
     */
    private void onRenderPassOpened(int width, int height) {
        if (width <= 0 || height <= 0) {
            return;
        }
        this.setViewport(0, 0, width, height);
    }

    /** Records that GL code explicitly bound a framebuffer. */
    public void onFramebufferBind() {
        ++this.framebufferBindSerial;
    }

    private static final GlEmulation INSTANCE = new GlEmulation();

    public static GlEmulation get() {
        return INSTANCE;
    }

    /** Test hook: clears every registry, counter and bound state. */
    void resetForTest() {
        for (BufferMapping mapping : this.openMappings.values()) {
            if (mapping.view != null) {
                mapping.view.close();
            }
        }
        this.openMappings.clear();
        this.chunkDiagnosticsLogged.clear();
        this.multiDrawDiagnosticsLogged.clear();
        this.pipelineKeysLogged.clear();
        this.frameCustomPassDraws = 0;
        this.stagedCopies = 0;
        this.stagedCopyBytes = 0;
        this.deviceCopies = 0;
        this.textures.clear();
        this.engineTextures.clear();
        this.buffers.clear();
        this.programs.clear();
        this.shaders.clear();
        this.framebuffers.clear();
        this.vertexArrays.clear();
        this.renderbuffers.clear();
        this.samplers.clear();
        for (GpuFence fence : this.syncs.values()) {
            fence.close();
        }
        this.syncs.clear();
        this.unitTextureBindings.clear();
        this.unitSampler.clear();
        this.imageBindings.clear();
        this.bufferBindings.clear();
        this.uniformBindings.clear();
        this.openPass = null;
        this.openPassColors = null;
        this.openPassDepth = null;
        this.textureAccesses = 0;
        this.nextTextureId = 0;
        this.nextBufferId = 0;
        this.nextProgramId = 0;
        this.nextShaderId = 0;
        this.nextFramebufferId = 0;
        this.nextRenderbufferId = 0;
        this.boundRenderbufferId = 0;
        this.nextVertexArrayId = 0;
        this.nextSamplerId = 0;
        this.nextSyncId = 0;
        this.defaultVertexArray = new CompatVertexArray(0);
        this.currentVertexArray = this.defaultVertexArray;
        this.arrayBufferId = 0;
        this.clientIndexStagingId = 0;
        this.clientIndexStagingBytes = null;
        this.vaoAttribBuffers.clear();
        this.drawFboId = 0;
        this.readFboId = 0;
        this.currentProgram = 0;
        this.activeUnit = 0;
        this.blendEnabled = false;
        this.blendSrcColor = 1;
        this.blendDstColor = 0;
        this.blendSrcAlpha = 1;
        this.blendDstAlpha = 0;
        this.blendEquationColor = GL_FUNC_ADD;
        this.blendEquationAlpha = GL_FUNC_ADD;
        this.blendColorR = 0.0f;
        this.blendColorG = 0.0f;
        this.blendColorB = 0.0f;
        this.blendColorA = 0.0f;
        this.depthEnabled = true;
        this.depthFuncGL = 0x0201;  // GL_LESS
        this.depthWriteMask = true;
        this.stencilEnabled = false;
        this.stencilFuncGL = GL_ALWAYS;
        this.stencilRefGL = 0;
        this.stencilReadMaskGL = 0xFF;
        this.stencilWriteMaskGL = 0xFF;
        this.stencilFailGL = GL_KEEP;
        this.stencilZFailGL = GL_KEEP;
        this.stencilPassGL = GL_KEEP;
        this.clearStencil = 0;
        this.cullEnabled = false;
        this.cullFaceGL = GL_BACK;
        this.frontFaceGL = GL_CCW;
        this.colorMaskR = true;
        this.colorMaskG = true;
        this.colorMaskB = true;
        this.colorMaskA = true;
        this.polygonModeGL = GL_FILL;
        this.polygonOffsetFactor = 0.0f;
        this.polygonOffsetUnits = 0.0f;
        this.polygonOffsetEnabled = false;
        this.polygonOffsetLineEnabled = false;
        this.polygonOffsetPointEnabled = false;
        this.logicOpGL = 0x1503;  // GL_COPY
        this.colorLogicOpEnabled = false;
        this.scissorEnabled = false;
        java.util.Arrays.fill(this.viewport, 0);
        this.framebufferSrgbEnabled = false;
        this.debugGroupStack.clear();
        this.objectLabels.clear();
        synchronized (this.debugControls) {
            this.debugControls.clear();
        }
        synchronized (this.debugMessages) {
            this.debugMessages.clear();
        }
        this.debugCallbackFunction = 0L;
        this.debugCallbackUserParam = 0L;
        this.debugOutputEnabled = false;
        this.debugOutputSynchronous = false;
        java.util.Arrays.fill(this.indexedBlendEnabled, null);
        java.util.Arrays.fill(this.indexedBlendFuncSet, false);
        java.util.Arrays.fill(this.indexedBlendEquationSet, false);
        java.util.Arrays.fill(this.indexedColorMaskSet, false);
        resetGlStateManagerCache();
        mirrorState();
    }

    public @Nullable GpuDevice device() {
        try {
            return GlCompatService.device();
        } catch (LinkageError error) {
            // A partially installed core (or a test runtime whose Minecraft
            // mapping does not match the core jar) must degrade to no-op GL
            // calls instead of crashing the game on the first GL call.
            GlCompatLog.warnOnce(
                "device-linkage",
                "GPU device unavailable ({}); GL calls become no-ops",
                error.toString());
            return null;
        }
    }

    private @Nullable CommandEncoder encoder() {
        GpuDevice device = device();
        return device == null ? null : device.createCommandEncoder();
    }

    // ---- resource registries ---------------------------------------------

    public int genTexture() {
        int id = ++this.nextTextureId;
        this.textures.put(id, new CompatTexture(id));
        return id;
    }

    public void genTextures(int n, int[] out, int offset) {
        for (int i = 0; i < n; ++i) {
            out[offset + i] = genTexture();
        }
    }

    public @Nullable CompatTexture texture(int id) {
        CompatTexture texture = this.textures.get(id);
        if (texture != null) {
            return texture;
        }
        CompatTexture engine = engineTexture(id);
        if (engine != null) {
            return engine;
        }
        GLError.raise(GLError.INVALID_VALUE);
        return null;
    }

    /**
     * Resolves an engine-owned texture name to the alias the GL state machine
     * uses. The alias is created on first use so engine textures that never
     * meet GL code cost nothing.
     */
    /**
     * Resolves a name that may refer to either a mod-created GL texture or an
     * engine texture, without raising a GL error when it is unknown. Draw-time
     * binding uses this because a missing texture is a normal skip there.
     */
    public @Nullable CompatTexture resolveTexture(int id) {
        CompatTexture texture = this.textures.get(id);
        return texture != null ? texture : engineTexture(id);
    }

    private @Nullable CompatTexture engineTexture(int id) {
        GpuTexture source = GlTextureNames.get(id);
        if (source == null) {
            return null;
        }
        if (source.isClosed()) {
            dropEngineTexture(id);
            return null;
        }
        if ((++this.textureAccesses & 0xFF) == 0) {
            reapEngineTextures();
        }
        return this.engineTextures.computeIfAbsent(id, key -> CompatTexture.forEngine(key, source));
    }

    private void dropEngineTexture(int id) {
        unbindTextureFromUnits(id);
        CompatTexture alias = this.engineTextures.remove(id);
        if (alias != null) {
            detachFramebuffers(alias);
            alias.release();
        }
    }

    private void detachFramebuffers(CompatTexture texture) {
        for (CompatFramebuffer framebuffer : this.framebuffers.values()) {
            framebuffer.detachColor(texture);
            if (framebuffer.depth == texture) {
                framebuffer.depth = null;
            }
        }
    }

    /** Drops aliases whose engine texture has been closed. */
    private void reapEngineTextures() {
        if (this.engineTextures.isEmpty()) {
            return;
        }
        for (Integer id : List.copyOf(this.engineTextures.keySet())) {
            GpuTexture source = GlTextureNames.get(id);
            if (source == null || source.isClosed()) {
                dropEngineTexture(id);
            }
        }
    }

    public void deleteTexture(int id) {
        unbindTextureFromUnits(id);
        CompatTexture texture = this.textures.remove(id);
        if (texture != null) {
            detachFramebuffers(texture);
            texture.release();
            return;
        }
        // Deleting an engine-owned name does not destroy the engine texture;
        // it only drops the GL-side alias. The name is not a glGenTextures
        // name, so GL semantics ignore the deletion as well.
        if (this.engineTextures.containsKey(id)) {
            dropEngineTexture(id);
        }
    }

    public boolean isTexture(int id) {
        if (this.textures.containsKey(id)) {
            return true;
        }
        GpuTexture engine = GlTextureNames.get(id);
        return engine != null && !engine.isClosed();
    }

    public int genBuffer() {
        int id = ++this.nextBufferId;
        this.buffers.put(id, new CompatBuffer(id));
        return id;
    }

    public CompatBuffer buffer(int id) {
        CompatBuffer buffer = this.buffers.get(id);
        if (buffer == null) {
            GLError.raise(GLError.INVALID_VALUE);
        }
        return buffer;
    }

    public void deleteBuffer(int id) {
        CompatBuffer buffer = this.buffers.remove(id);
        if (buffer != null) {
            // A GL buffer name can be deleted while a pass still has it
            // bound; drop the pass so no later draw uses a freed resource.
            closePass();
            discardMapping(buffer);
            if (this.arrayBufferId == id) {
                this.arrayBufferId = 0;
            }
            detachBufferTextures(id);
            buffer.release();
        }
    }

    /** Marks every buffer texture attached to {@code bufferId} incomplete. */
    private void detachBufferTextures(int bufferId) {
        for (CompatTexture texture : this.textures.values()) {
            if (texture.bufferId == bufferId) {
                texture.bufferId = 0;
                texture.bufferOffset = 0;
                texture.bufferSize = 0;
                texture.width = 0;
                texture.height = 0;
                texture.defined = false;
            }
        }
    }

    /**
     * Attaches a buffer range to a texture object (glTexBuffer /
     * glTexBufferRange / glTextureBuffer*).  GL_RGBA8UI and the other
     * formats the native texel-buffer path understands map through
     * {@link GLFormatMap}.
     */
    private void attachBufferTexture(
        CompatTexture texture, int internalFormat, int bufferId, long offset, long size) {
        if (texture == null) {
            return;
        }
        if (texture.engineOwned) {
            GlCompatLog.warnOnce(
                "buftexengine" + texture.id,
                "buffer texture attachment on engine texture {} ignored", texture.id);
            GLError.raise(GLError.INVALID_OPERATION);
            return;
        }
        if (bufferId == 0) {
            texture.bufferId = 0;
            texture.bufferOffset = 0;
            texture.bufferSize = 0;
            texture.width = 0;
            texture.height = 0;
            texture.defined = false;
            return;
        }
        CompatBuffer buffer = this.buffers.get(bufferId);
        if (buffer == null || buffer.buffer == null || buffer.buffer.isClosed()
            || buffer.byteSize <= 0) {
            GLError.raise(GLError.INVALID_OPERATION);
            return;
        }
        int bytesPerPixel = GLFormatMap.deviceBytesPerPixel(internalFormat);
        int nativeFormat = GLFormatMap.nativeFormatOrdinal(internalFormat);
        TextureFormat metadata = GLFormatMap.deviceFormat(internalFormat);
        if (bytesPerPixel <= 0 || nativeFormat < 0 || metadata == null) {
            GlCompatLog.warnOnce(
                "buftexfmt" + internalFormat,
                "buffer texture format 0x{} unsupported; attachment ignored",
                Integer.toHexString(internalFormat));
            GLError.raise(GLError.INVALID_ENUM);
            return;
        }
        if (offset < 0 || size <= 0 || offset > buffer.byteSize
            || size > buffer.byteSize - offset) {
            GLError.raise(GLError.INVALID_VALUE);
            return;
        }
        texture.resetDeviceObjects();
        texture.textureTarget = GL_TEXTURE_BUFFER;
        texture.glInternalFormat = internalFormat;
        texture.nativeFormat = nativeFormat;
        texture.format = metadata;
        texture.deviceBytesPerPixel = bytesPerPixel;
        texture.bufferId = bufferId;
        texture.bufferOffset = offset;
        texture.bufferSize = size;
        texture.width = (int) Math.max(1L, size / bytesPerPixel);
        texture.height = 1;
        texture.depth = 1;
        texture.mipLevels = 1;
        texture.highestDefinedLevel = 0;
        texture.defined = true;
        texture.immutable = false;
        texture.cube = false;
        texture.is3D = false;
        texture.is1D = false;
    }

    /** glTexBuffer / glTexBufferRange. */
    public void texBufferRange(
        int target, int internalFormat, int bufferId, long offset, long size) {
        if (normalizeTextureTarget(target) != GL_TEXTURE_BUFFER) {
            GLError.raise(GLError.INVALID_ENUM);
            return;
        }
        int textureId = boundTextureId(target);
        if (textureId == 0) {
            GLError.raise(GLError.INVALID_OPERATION);
            return;
        }
        CompatTexture texture = resolveTexture(textureId);
        if (texture == null) {
            GLError.raise(GLError.INVALID_VALUE);
            return;
        }
        long resolvedSize = size;
        if (resolvedSize == 0 && bufferId != 0) {
            CompatBuffer buffer = this.buffers.get(bufferId);
            if (buffer != null && offset <= buffer.byteSize) {
                resolvedSize = buffer.byteSize - offset;
            }
        }
        attachBufferTexture(texture, internalFormat, bufferId, offset, resolvedSize);
    }

    public void texBuffer(int target, int internalFormat, int bufferId) {
        texBufferRange(target, internalFormat, bufferId, 0L, 0L);
    }

    /** glTextureBuffer / glTextureBufferRange (direct state access). */
    public void textureBufferRange(
        int textureId, int internalFormat, int bufferId, long offset, long size) {
        CompatTexture texture = resolveTexture(textureId);
        if (texture == null) {
            GLError.raise(GLError.INVALID_VALUE);
            return;
        }
        long resolvedSize = size;
        if (resolvedSize == 0 && bufferId != 0) {
            CompatBuffer buffer = this.buffers.get(bufferId);
            if (buffer != null && offset <= buffer.byteSize) {
                resolvedSize = buffer.byteSize - offset;
            }
        }
        attachBufferTexture(texture, internalFormat, bufferId, offset, resolvedSize);
    }

    public void textureBuffer(int textureId, int internalFormat, int bufferId) {
        textureBufferRange(textureId, internalFormat, bufferId, 0L, 0L);
    }

    public boolean isBuffer(int id) {
        return this.buffers.containsKey(id);
    }

    public int createShader(int type) {
        int id = ++this.nextShaderId;
        this.shaders.put(id, new ShaderRecord(id, type, "", null, false));
        return id;
    }

    public void shaderSource(int id, String source) {
        ShaderRecord existing = this.shaders.get(id);
        if (existing == null) {
            GLError.raise(GLError.INVALID_VALUE);
            return;
        }
        this.shaders.put(id, new ShaderRecord(
            id, existing.type(), source, existing.referencedBy(), existing.deletePending()));
    }

    /** Source most recently supplied to a shader object, or empty. */
    public String shaderSourceFor(int id) {
        ShaderRecord record = this.shaders.get(id);
        return record == null ? "" : record.source();
    }

    public void deleteShader(int id) {
        ShaderRecord record = this.shaders.get(id);
        if (record == null) {
            return;
        }
        // GL semantics: a shader still attached to a program is only flagged
        // for deletion; it stays alive until it is detached or the program is
        // deleted. Shader loaders commonly attach both stages, delete the
        // shader objects, and link the program afterwards, so dropping the
        // source here would fail the link.
        if (record.referencedBy() != null) {
            this.shaders.put(id, new ShaderRecord(
                id, record.type(), record.source(), record.referencedBy(), true));
        } else {
            this.shaders.remove(id);
        }
    }

    public boolean isShader(int id) {
        return this.shaders.containsKey(id);
    }

    public int createProgram() {
        int id = ++this.nextProgramId;
        this.programs.put(id, new CompatProgram(id));
        return id;
    }

    public CompatProgram program(int id) {
        CompatProgram program = this.programs.get(id);
        if (program == null) {
            GLError.raise(GLError.INVALID_VALUE);
        }
        return program;
    }

    /** Records glBindAttribLocation; applied when the program is linked. */
    public void bindAttribLocation(int programId, int index, String name) {
        CompatProgram program = program(programId);
        if (program == null) {
            return;
        }
        if (index < 0) {
            GLError.raise(GLError.INVALID_VALUE);
            return;
        }
        program.requestedAttributeLocations.put(name, index);
    }

    /** Records glBindFragDataLocation; the D3D11 path has one color output. */
    public void bindFragDataLocation(int programId, int index, String name) {
        CompatProgram program = program(programId);
        if (program == null) {
            return;
        }
        if (index < 0) {
            GLError.raise(GLError.INVALID_VALUE);
            return;
        }
        program.fragDataLocations.put(name, index);
    }

    public int fragDataLocation(int programId, String name) {
        CompatProgram program = this.programs.get(programId);
        return program == null ? -1 : program.fragDataLocations.getOrDefault(name, -1);
    }

    /** Detaches a shader from a program, as glDetachShader does. */
    public void detachShader(int programId, int shaderId) {
        ShaderRecord record = this.shaders.get(shaderId);
        if (record == null || record.referencedBy() == null || record.referencedBy() != programId) {
            GLError.raise(GLError.INVALID_OPERATION);
            return;
        }
        if (record.deletePending()) {
            this.shaders.remove(shaderId);
        } else {
            this.shaders.put(shaderId, new ShaderRecord(
                shaderId, record.type(), record.source(), null, false));
        }
    }

    public void deleteProgram(int id) {
        CompatProgram program = this.programs.remove(id);
        if (program != null) {
            if (this.currentProgram == id) {
                this.currentProgram = 0;
            }
            program.release();
            // A program's attached shaders lose their attachment; shaders
            // that were flagged for deletion are released with it.
            for (Map.Entry<Integer, ShaderRecord> entry : this.shaders.entrySet()) {
                ShaderRecord record = entry.getValue();
                if (record.referencedBy() == null || record.referencedBy() != id) {
                    continue;
                }
                if (record.deletePending()) {
                    this.shaders.remove(record.id());
                } else {
                    this.shaders.put(record.id(), new ShaderRecord(
                        record.id(), record.type(), record.source(), null, false));
                }
            }
        }
    }

    public boolean isProgram(int id) {
        return this.programs.containsKey(id);
    }

    public int genFramebuffer() {
        int id = ++this.nextFramebufferId;
        this.framebuffers.put(id, new CompatFramebuffer(id));
        return id;
    }

    public CompatFramebuffer framebuffer(int id) {
        CompatFramebuffer framebuffer = this.framebuffers.get(id);
        if (framebuffer == null) {
            GLError.raise(GLError.INVALID_VALUE);
        }
        return framebuffer;
    }

    public void deleteFramebuffer(int id) {
        if (id == 0) {
            return;
        }
        this.framebuffers.remove(id);
        boolean drawChanged = false;
        if (this.drawFboId == id) {
            this.drawFboId = 0;
            drawChanged = true;
        }
        if (this.readFboId == id) {
            this.readFboId = 0;
        }
        if (drawChanged) {
            closePass();
        }
        mirrorFramebufferBinding();
    }

    /**
     * glBindFramebuffer. The read and draw bindings are independent GL state,
     * and GlStateManager caches them separately, so both sides are updated
     * together here.
     */
    public void bindFramebuffer(int target, int framebuffer) {
        onFramebufferBind();
        boolean touchesDraw = target == GL_FRAMEBUFFER || target == GL_DRAW_FRAMEBUFFER;
        boolean touchesRead = target == GL_FRAMEBUFFER || target == GL_READ_FRAMEBUFFER;
        // Rebinding the current draw framebuffer is a no-op: keep the open
        // pass alive so repeated state-manager binds do not split batches.
        // Read-only changes never affect the draw target, and a draw target
        // change must close the pass before its attachments change.
        if (touchesDraw && this.drawFboId != framebuffer) {
            closePass();
        }
        if (touchesDraw) {
            this.drawFboId = framebuffer;
        }
        if (touchesRead) {
            this.readFboId = framebuffer;
        }
        mirrorFramebufferBinding();
    }

    public boolean isFramebuffer(int id) {
        return this.framebuffers.containsKey(id);
    }

    // ---- renderbuffers ----------------------------------------------------

    public int genRenderbuffer() {
        int id = ++this.nextRenderbufferId;
        this.renderbuffers.put(id, new CompatRenderbuffer(id));
        return id;
    }

    public void genRenderbuffers(int n, int[] out, int offset) {
        for (int i = 0; i < n; ++i) {
            out[offset + i] = genRenderbuffer();
        }
    }

    public @Nullable CompatRenderbuffer resolveRenderbuffer(int id) {
        return id == 0 ? null : this.renderbuffers.get(id);
    }

    public CompatRenderbuffer renderbuffer(int id) {
        CompatRenderbuffer rb = this.renderbuffers.get(id);
        if (rb == null) {
            GLError.raise(GLError.INVALID_VALUE);
        }
        return rb;
    }

    public void bindRenderbuffer(int target, int id) {
        if (target != GL_RENDERBUFFER) {
            GLError.raise(GLError.INVALID_ENUM);
            return;
        }
        if (id != 0 && !this.renderbuffers.containsKey(id)) {
            GLError.raise(GLError.INVALID_VALUE);
            return;
        }
        this.boundRenderbufferId = id;
    }

    public int genRenderbufferId() {
        return this.boundRenderbufferId;
    }

    public boolean isRenderbuffer(int id) {
        return this.renderbuffers.containsKey(id);
    }

    public void deleteRenderbuffer(int id) {
        CompatRenderbuffer rb = this.renderbuffers.remove(id);
        if (rb == null) {
            return;
        }
        closePass();
        for (CompatFramebuffer framebuffer : this.framebuffers.values()) {
            framebuffer.detachRenderbuffer(id);
        }
        if (this.boundRenderbufferId == id) {
            this.boundRenderbufferId = 0;
        }
        rb.release();
    }

    /**
     * Allocates a renderbuffer's single-sample backing texture. Multisample
     * requests are stored on the renderbuffer but the device storage is
     * single-sample; the driver reports GL_MAX_SAMPLES = 1 honestly.
     */
    private boolean allocateRenderbufferStorage(
        CompatRenderbuffer rb, int samples, int internalFormat, int width, int height) {
        if (rb == null) {
            return false;
        }
        if (width < 0 || height < 0 || width > 16384 || height > 16384) {
            GLError.raise(GLError.INVALID_VALUE);
            return false;
        }
        TextureFormat deviceFormat = GLFormatMap.deviceFormat(internalFormat);
        int nativeFormat = GLFormatMap.nativeFormatOrdinal(internalFormat);
        int bytesPerPixel = GLFormatMap.deviceBytesPerPixel(internalFormat);
        if (deviceFormat == null || nativeFormat < 0 || bytesPerPixel <= 0) {
            GlCompatLog.warnOnce(
                "rbofmt" + internalFormat,
                "renderbuffer format 0x{} unsupported; storage left undefined",
                Integer.toHexString(internalFormat));
            GLError.raise(GLError.INVALID_ENUM);
            return false;
        }
        GpuDevice device = device();
        if (device == null) {
            return false;
        }
        if (samples < 0 || samples > 1) {
            GlCompatLog.warnOnce(
                "rboms" + samples,
                "renderbuffer sample count {} requested; compatibility storage is single-sample",
                samples);
        }
        closePass();
        rb.clearStorage();
        int actualSamples = Math.max(1, Math.min(samples <= 0 ? 1 : samples, 1));
        CompatTexture backing = new CompatTexture(-rb.id);
        backing.texture = GlCompatService.createCompatTexture(
            device,
            (java.util.function.Supplier<String>) () -> "glcompat-rbo-" + rb.id,
            GpuTexture.USAGE_RENDER_ATTACHMENT | GpuTexture.USAGE_TEXTURE_BINDING
                | GpuTexture.USAGE_COPY_SRC | GpuTexture.USAGE_COPY_DST,
            deviceFormat,
            nativeFormat,
            bytesPerPixel,
            Math.max(1, width),
            Math.max(1, height),
            1,
            1);
        if (backing.texture == null) {
            GlCompatLog.warnOnce(
                "rbodev" + internalFormat,
                "renderbuffer allocation failed for format 0x{}",
                Integer.toHexString(internalFormat));
            return false;
        }
        backing.format = deviceFormat;
        backing.glInternalFormat = internalFormat;
        backing.nativeFormat = nativeFormat;
        backing.deviceBytesPerPixel = bytesPerPixel;
        backing.width = width;
        backing.height = height;
        backing.mipLevels = 1;
        backing.defined = true;
        backing.markLevelDefined(0);
        rb.backing = backing;
        rb.width = width;
        rb.height = height;
        rb.requestedSamples = samples <= 0 ? 1 : samples;
        rb.glInternalFormat = internalFormat;
        rb.defined = true;
        // Re-point any framebuffer that already references this renderbuffer
        // name at the new backing storage.
        for (CompatFramebuffer framebuffer : this.framebuffers.values()) {
            for (int i = 0; i < CompatFramebuffer.MAX_COLOR_ATTACHMENTS; ++i) {
                if (framebuffer.colorRenderbuffers[i] == rb.id) {
                    framebuffer.colors[i] = backing;
                }
            }
            if (framebuffer.depthRenderbuffer == rb.id) {
                framebuffer.depth = backing;
            }
        }
        return true;
    }

    public void renderbufferStorage(
        int target, int samples, int internalFormat, int width, int height) {
        if (target != GL_RENDERBUFFER) {
            GLError.raise(GLError.INVALID_ENUM);
            return;
        }
        allocateRenderbufferStorage(
            this.renderbuffers.get(this.boundRenderbufferId),
            samples,
            internalFormat,
            width,
            height);
    }

    public int getRenderbufferParameteri(int target, int pname) {
        if (target != GL_RENDERBUFFER) {
            GLError.raise(GLError.INVALID_ENUM);
            return 0;
        }
        CompatRenderbuffer rb = this.renderbuffers.get(this.boundRenderbufferId);
        if (rb == null) {
            GLError.raise(GLError.INVALID_OPERATION);
            return 0;
        }
        int[] sizes = attachmentSizes(rb.glInternalFormat, rb.backing != null && rb.backing.hasDepth());
        return switch (pname) {
            case GL_RENDERBUFFER_WIDTH -> rb.width;
            case GL_RENDERBUFFER_HEIGHT -> rb.height;
            case GL_RENDERBUFFER_INTERNAL_FORMAT ->
                rb.glInternalFormat == 0 ? GLFormatMap.GL_RGBA : rb.glInternalFormat;
            case GL_RENDERBUFFER_SAMPLES -> rb.defined ? 1 : 0;
            case GL_RENDERBUFFER_RED_SIZE -> sizes[0];
            case 0x8D51 -> sizes[1];                               // GREEN_SIZE
            case 0x8D52 -> sizes[2];                               // BLUE_SIZE
            case 0x8D53 -> sizes[3];                               // ALPHA_SIZE
            case GL_RENDERBUFFER_DEPTH_SIZE -> sizes[4];
            case GL_RENDERBUFFER_STENCIL_SIZE -> sizes[5];
            default -> {
                GLError.raise(GLError.INVALID_ENUM);
                yield 0;
            }
        };
    }

    private static int[] attachmentSizes(int internalFormat, boolean depthBacking) {
        return switch (internalFormat) {
            case GLFormatMap.GL_RGBA, GLFormatMap.GL_RGBA8 -> new int[] {8, 8, 8, 8, 0, 0};
            case GLFormatMap.GL_RGB, GLFormatMap.GL_RGB8 -> new int[] {8, 8, 8, 0, 0, 0};
            case GLFormatMap.GL_RG, GLFormatMap.GL_RG8 -> new int[] {8, 8, 0, 0, 0, 0};
            case GLFormatMap.GL_R8 -> new int[] {8, 0, 0, 0, 0, 0};
            case GLFormatMap.GL_R16 -> new int[] {16, 0, 0, 0, 0, 0};
            default -> attachmentSizesFallback(internalFormat, depthBacking);
        };
    }

    private static int[] attachmentSizesFallback(int internalFormat, boolean depthBacking) {
        if (depthBacking) {
            return new int[] {0, 0, 0, 0, 24, 8};
        }
        return switch (internalFormat) {
            case GLFormatMap.GL_R16F -> new int[] {16, 0, 0, 0, 0, 0};
            case GLFormatMap.GL_R32F -> new int[] {32, 0, 0, 0, 0, 0};
            case GLFormatMap.GL_RG16 -> new int[] {16, 16, 0, 0, 0, 0};
            case GLFormatMap.GL_RG16F -> new int[] {16, 16, 0, 0, 0, 0};
            case GLFormatMap.GL_RG32F -> new int[] {32, 32, 0, 0, 0, 0};
            case GLFormatMap.GL_RGB10_A2 -> new int[] {10, 10, 10, 2, 0, 0};
            case GLFormatMap.GL_R11F_G11F_B10F -> new int[] {11, 11, 10, 0, 0, 0};
            case GLFormatMap.GL_RGB16, GLFormatMap.GL_RGBA16 -> new int[] {16, 16, 16, 16, 0, 0};
            case GLFormatMap.GL_RGB16F, GLFormatMap.GL_RGBA16F -> new int[] {16, 16, 16, 16, 0, 0};
            case GLFormatMap.GL_RGB32F, GLFormatMap.GL_RGBA32F -> new int[] {32, 32, 32, 32, 0, 0};
            case GLFormatMap.GL_DEPTH24_STENCIL8, GLFormatMap.GL_DEPTH_STENCIL ->
                new int[] {0, 0, 0, 0, 24, 8};
            case GLFormatMap.GL_DEPTH_COMPONENT16 -> new int[] {0, 0, 0, 0, 16, 0};
            case GLFormatMap.GL_DEPTH_COMPONENT24 -> new int[] {0, 0, 0, 0, 24, 0};
            case GLFormatMap.GL_DEPTH_COMPONENT32, GLFormatMap.GL_DEPTH_COMPONENT32F ->
                new int[] {0, 0, 0, 0, 32, 0};
            case GLFormatMap.GL_DEPTH_COMPONENT -> new int[] {0, 0, 0, 0, 24, 0};
            default -> new int[] {0, 0, 0, 0, 0, 0};
        };
    }

    private static int attachmentComponentType(int internalFormat) {
        return switch (internalFormat) {
            case GLFormatMap.GL_RGBA32F, GLFormatMap.GL_RGB32F, GLFormatMap.GL_RG32F,
                GLFormatMap.GL_R32F, GLFormatMap.GL_DEPTH_COMPONENT32F -> 0x1406; // GL_FLOAT
            case GLFormatMap.GL_RGBA16F, GLFormatMap.GL_RGB16F, GLFormatMap.GL_RG16F,
                GLFormatMap.GL_R16F -> 0x140B;                              // GL_HALF_FLOAT
            case GLFormatMap.GL_R8I -> 0x1404;                              // GL_INT
            case GLFormatMap.GL_R8UI -> 0x1405;                             // GL_UNSIGNED_INT
            case GLFormatMap.GL_RGB10_A2, GLFormatMap.GL_R11F_G11F_B10F -> 0x1401; // UNSIGNED_BYTE-ish
            default -> 0x1401;                                              // GL_UNSIGNED_BYTE / NORMALIZED
        };
    }

    public void framebufferRenderbuffer(
        int target, int attachment, int renderbuffertarget, int renderbufferId) {
        int framebufferId = target == GL_READ_FRAMEBUFFER ? this.readFboId
            : target == GL_DRAW_FRAMEBUFFER ? this.drawFboId : this.drawFboId;
        framebufferRenderbufferNamed(framebufferId, attachment, renderbuffertarget, renderbufferId);
    }

    public void framebufferRenderbufferNamed(
        int framebufferId, int attachment, int renderbuffertarget, int renderbufferId) {
        if (renderbuffertarget != GL_RENDERBUFFER && renderbufferId != 0) {
            GLError.raise(GLError.INVALID_ENUM);
            return;
        }
        CompatFramebuffer framebuffer = this.framebuffers.get(framebufferId);
        if (framebuffer == null) {
            if (framebufferId != 0) {
                GLError.raise(GLError.INVALID_OPERATION);
            }
            return;
        }
        CompatRenderbuffer rb = renderbufferId == 0 ? null : this.renderbuffers.get(renderbufferId);
        if (renderbufferId != 0 && rb == null) {
            GLError.raise(GLError.INVALID_OPERATION);
            return;
        }
        closePass();
        int colorIndex = CompatFramebuffer.attachmentIndex(attachment);
        if (colorIndex >= 0) {
            framebuffer.colors[colorIndex] = rb == null ? null : rb.backing;
            framebuffer.colorAttachmentTypes[colorIndex] =
                rb == null ? CompatFramebuffer.GL_NONE : CompatFramebuffer.GL_RENDERBUFFER;
            framebuffer.colorRenderbuffers[colorIndex] = rb == null ? 0 : rb.id;
            if (colorIndex == 0 && rb != null) {
                framebuffer.width = rb.width;
                framebuffer.height = rb.height;
            }
            return;
        }
        if (attachment == GL_DEPTH_ATTACHMENT || attachment == GL_DEPTH_STENCIL_ATTACHMENT
            || attachment == GL_STENCIL_ATTACHMENT) {
            framebuffer.depth = rb == null ? null : rb.backing;
            framebuffer.depthAttachmentType =
                rb == null ? CompatFramebuffer.GL_NONE : CompatFramebuffer.GL_RENDERBUFFER;
            framebuffer.depthRenderbuffer = rb == null ? 0 : rb.id;
            framebuffer.depthLevel = 0;
            return;
        }
        GlCompatLog.warnOnce(
            "fbrboattach" + attachment,
            "glFramebufferRenderbuffer attachment 0x{} unsupported; ignored",
            Integer.toHexString(attachment));
    }

    public int getFramebufferAttachmentParameteri(
        int target, int attachment, int pname) {
        int framebufferId = target == GL_READ_FRAMEBUFFER ? this.readFboId : this.drawFboId;
        return getFramebufferAttachmentParameteriNamed(framebufferId, attachment, pname);
    }

    public int getFramebufferAttachmentParameteriNamed(
        int framebufferId, int attachment, int pname) {
        CompatFramebuffer framebuffer = this.framebuffers.get(framebufferId);
        if (framebuffer == null) {
            if (framebufferId != 0) {
                GLError.raise(GLError.INVALID_OPERATION);
            }
            return 0;
        }
        CompatTexture texture = null;
        int type = CompatFramebuffer.GL_NONE;
        int objectName = 0;
        int level = 0;
        int colorIndex = CompatFramebuffer.attachmentIndex(attachment);
        if (colorIndex >= 0) {
            texture = framebuffer.colors[colorIndex];
            type = framebuffer.colorAttachmentTypes[colorIndex];
            objectName = type == CompatFramebuffer.GL_RENDERBUFFER
                ? framebuffer.colorRenderbuffers[colorIndex]
                : (texture == null ? 0 : texture.id);
            level = framebuffer.colorLevels[colorIndex];
            if (type == CompatFramebuffer.GL_NONE && texture != null) {
                type = CompatFramebuffer.GL_TEXTURE;
                objectName = texture.id;
            }
        } else if (attachment == GL_DEPTH_ATTACHMENT || attachment == GL_STENCIL_ATTACHMENT
            || attachment == GL_DEPTH_STENCIL_ATTACHMENT) {
            texture = framebuffer.depth;
            type = framebuffer.depthAttachmentType;
            objectName = type == CompatFramebuffer.GL_RENDERBUFFER
                ? framebuffer.depthRenderbuffer
                : (texture == null ? 0 : texture.id);
            level = framebuffer.depthLevel;
            if (type == CompatFramebuffer.GL_NONE && texture != null) {
                type = CompatFramebuffer.GL_TEXTURE;
                objectName = texture.id;
            }
        } else {
            GLError.raise(GLError.INVALID_ENUM);
            return 0;
        }
        if (pname == GL_FRAMEBUFFER_ATTACHMENT_OBJECT_TYPE) {
            return type;
        }
        if (type == CompatFramebuffer.GL_NONE || texture == null) {
            GLError.raise(GLError.INVALID_OPERATION);
            return 0;
        }
        int format = texture.glInternalFormat;
        int[] sizes = attachmentSizes(format, texture.hasDepth());
        return switch (pname) {
            case GL_FRAMEBUFFER_ATTACHMENT_OBJECT_NAME -> objectName;
            case GL_FRAMEBUFFER_ATTACHMENT_TEXTURE_LEVEL -> level;
            case GL_FRAMEBUFFER_ATTACHMENT_TEXTURE_CUBE_MAP_FACE ->
                texture.cube ? 0x8515 : 0;                             // +X face default
            case GL_FRAMEBUFFER_ATTACHMENT_TEXTURE_LAYER -> 0;
            case GL_FRAMEBUFFER_ATTACHMENT_COLOR_ENCODING ->
                (format == GLFormatMap.GL_SRGB8 || format == GLFormatMap.GL_SRGB8_ALPHA8)
                    ? 0x8C40 : 0x2601;                                 // SRGB / LINEAR
            case GL_FRAMEBUFFER_ATTACHMENT_COMPONENT_TYPE ->
                attachmentComponentType(format);
            case GL_FRAMEBUFFER_ATTACHMENT_RED_SIZE -> sizes[0];
            case GL_FRAMEBUFFER_ATTACHMENT_GREEN_SIZE -> sizes[1];
            case GL_FRAMEBUFFER_ATTACHMENT_BLUE_SIZE -> sizes[2];
            case GL_FRAMEBUFFER_ATTACHMENT_ALPHA_SIZE -> sizes[3];
            case GL_FRAMEBUFFER_ATTACHMENT_DEPTH_SIZE -> sizes[4];
            case GL_FRAMEBUFFER_ATTACHMENT_STENCIL_SIZE -> sizes[5];
            case GL_FRAMEBUFFER_ATTACHMENT_SAMPLES -> 1;
            default -> {
                GLError.raise(GLError.INVALID_ENUM);
                yield 0;
            }
        };
    }

    public int getNamedFramebufferAttachmentParameteri(
        int framebufferId, int attachment, int pname) {
        return getFramebufferAttachmentParameteriNamed(framebufferId, attachment, pname);
    }

    /**
     * Direct-state-access framebuffer setup used by engine code
     * ({@code GlTexture.getFbo}). Mirror image of glFramebufferTexture2D, but
     * both attachments arrive in one call and no bind is required.
     */
    public void bindFramebufferTextures(
        int framebufferId,
        int colorTextureId,
        int depthTextureId,
        int colorLevel,
        int depthLevel) {
        CompatFramebuffer framebuffer = this.framebuffers.get(framebufferId);
        if (framebuffer == null) {
            framebuffer = new CompatFramebuffer(framebufferId);
            this.framebuffers.put(framebufferId, framebuffer);
        }
        CompatTexture color = colorTextureId == 0 ? null : texture(colorTextureId);
        CompatTexture depth = depthTextureId == 0 ? null : texture(depthTextureId);
        // Retargeting must not leave a pass open against the old views.
        closePass();
        java.util.Arrays.fill(framebuffer.colors, null);
        java.util.Arrays.fill(framebuffer.colorLevels, 0);
        java.util.Arrays.fill(framebuffer.colorAttachmentTypes, CompatFramebuffer.GL_NONE);
        java.util.Arrays.fill(framebuffer.colorRenderbuffers, 0);
        framebuffer.colors[0] = color;
        framebuffer.colorLevels[0] = Math.max(0, colorLevel);
        framebuffer.colorAttachmentTypes[0] =
            color == null ? CompatFramebuffer.GL_NONE : CompatFramebuffer.GL_TEXTURE;
        framebuffer.depth = depth;
        framebuffer.depthLevel = Math.max(0, depthLevel);
        framebuffer.depthAttachmentType =
            depth == null ? CompatFramebuffer.GL_NONE : CompatFramebuffer.GL_TEXTURE;
        framebuffer.depthRenderbuffer = 0;
        framebuffer.width = color == null ? 0 : color.width;
        framebuffer.height = color == null ? 0 : color.height;
        // Engine framebuffers are single-target; restore the GL defaults so a
        // previously used MRT configuration cannot leak into them.
        java.util.Arrays.fill(framebuffer.drawBuffers, CompatFramebuffer.GL_NONE);
        framebuffer.drawBuffers[0] = GL_COLOR_ATTACHMENT0;
        framebuffer.readBuffer = GL_COLOR_ATTACHMENT0;
    }

    /**
     * glFramebufferTexture2D. Attachments are independent of draw buffers:
     * {@code GL_COLOR_ATTACHMENT0 + i} stores into color attachment i.
     */
    public void framebufferTexture2D(int target, int attachment, int textureId, int level) {
        int framebufferId = target == GL_READ_FRAMEBUFFER ? this.readFboId : this.drawFboId;
        framebufferTextureNamed(framebufferId, attachment, textureId, level);
    }

    public void framebufferTextureNamed(
        int framebufferId, int attachment, int textureId, int level) {
        CompatFramebuffer framebuffer = framebufferId == 0 ? null : this.framebuffers.get(framebufferId);
        if (framebuffer == null) {
            if (framebufferId != 0) {
                GLError.raise(GLError.INVALID_OPERATION);
            }
            return;
        }
        CompatTexture tex = textureId == 0 ? null : texture(textureId);
        if (textureId != 0 && tex == null) {
            return;
        }
        if (attachment == GL_STENCIL_ATTACHMENT) {
            // GL lets the stencil aspect live on its own attachment name; the
            // D3D11 layer stores the stencil plane inside the D24S8 depth
            // texture, so a nonzero stencil-capable texture attaches as the
            // depth/stencil attachment when no different depth is present.
            if (textureId == 0) {
                return;
            }
            if (!tex.hasStencil()) {
                GlCompatLog.warnOnce(
                    "fbstencilfmt",
                    "stencil attachment texture {} has no stencil plane; ignored",
                    textureId);
                GLError.raise(GLError.INVALID_OPERATION);
                return;
            }
            if (framebuffer.depth != null && framebuffer.depth != tex) {
                GlCompatLog.warnOnce(
                    "fbstencilsep",
                    "separate stencil attachment {} ignored; depth attachment already set",
                    textureId);
                return;
            }
            closePass();
            framebuffer.depth = tex;
            framebuffer.depthLevel = Math.max(0, level);
            framebuffer.depthAttachmentType =
                tex == null ? CompatFramebuffer.GL_NONE : CompatFramebuffer.GL_TEXTURE;
            framebuffer.depthRenderbuffer = 0;
            return;
        }
        closePass();
        int colorIndex = CompatFramebuffer.attachmentIndex(attachment);
        if (colorIndex >= 0) {
            framebuffer.colors[colorIndex] = tex;
            framebuffer.colorLevels[colorIndex] = Math.max(0, level);
            framebuffer.colorAttachmentTypes[colorIndex] =
                tex == null ? CompatFramebuffer.GL_NONE : CompatFramebuffer.GL_TEXTURE;
            framebuffer.colorRenderbuffers[colorIndex] = 0;
            if (colorIndex == 0) {
                framebuffer.width = tex == null ? 0 : tex.width;
                framebuffer.height = tex == null ? 0 : tex.height;
            }
        } else if (attachment == GL_DEPTH_ATTACHMENT
            || attachment == GL_DEPTH_STENCIL_ATTACHMENT) {
            framebuffer.depth = tex;
            framebuffer.depthLevel = Math.max(0, level);
            framebuffer.depthAttachmentType =
                tex == null ? CompatFramebuffer.GL_NONE : CompatFramebuffer.GL_TEXTURE;
            framebuffer.depthRenderbuffer = 0;
        } else {
            GlCompatLog.warnOnce(
                "fbattach" + attachment,
                "framebuffer attachment 0x{} unsupported; ignored",
                Integer.toHexString(attachment));
        }
    }

    public void namedFramebufferDrawBuffer(int framebufferId, int mode) {
        CompatFramebuffer framebuffer = this.framebuffers.get(framebufferId);
        if (framebuffer == null) {
            GLError.raise(framebufferId == 0 ? GLError.INVALID_OPERATION : GLError.INVALID_VALUE);
            return;
        }
        if (mode != GL_NONE && CompatFramebuffer.attachmentIndex(mode) < 0) {
            GLError.raise(GLError.INVALID_ENUM);
            return;
        }
        closePass();
        java.util.Arrays.fill(framebuffer.drawBuffers, CompatFramebuffer.GL_NONE);
        framebuffer.drawBuffers[0] = mode;
    }

    public void namedFramebufferDrawBuffers(int framebufferId, int[] buffers) {
        CompatFramebuffer framebuffer = this.framebuffers.get(framebufferId);
        if (framebuffer == null) {
            GLError.raise(framebufferId == 0 ? GLError.INVALID_OPERATION : GLError.INVALID_VALUE);
            return;
        }
        int count = Math.min(buffers == null ? 0 : buffers.length,
            CompatFramebuffer.MAX_COLOR_ATTACHMENTS);
        for (int slot = 0; slot < count; ++slot) {
            int attachment = buffers[slot];
            if (attachment != GL_NONE && CompatFramebuffer.attachmentIndex(attachment) < 0) {
                GLError.raise(GLError.INVALID_ENUM);
                return;
            }
        }
        closePass();
        java.util.Arrays.fill(framebuffer.drawBuffers, CompatFramebuffer.GL_NONE);
        for (int slot = 0; slot < count; ++slot) {
            int attachment = buffers[slot];
            if (attachment != GL_NONE) {
                framebuffer.drawBuffers[slot] = attachment;
            }
        }
    }

    public void namedFramebufferReadBuffer(int framebufferId, int mode) {
        CompatFramebuffer framebuffer = this.framebuffers.get(framebufferId);
        if (framebuffer == null) {
            GLError.raise(framebufferId == 0 ? GLError.INVALID_OPERATION : GLError.INVALID_VALUE);
            return;
        }
        if (mode != GL_NONE && CompatFramebuffer.attachmentIndex(mode) < 0) {
            GLError.raise(GLError.INVALID_ENUM);
            return;
        }
        framebuffer.readBuffer = mode;
    }

    public void namedRenderbufferStorage(
        int renderbufferId, int samples, int internalFormat, int width, int height) {
        CompatRenderbuffer rb = this.renderbuffers.get(renderbufferId);
        if (rb == null) {
            GLError.raise(GLError.INVALID_OPERATION);
            return;
        }
        allocateRenderbufferStorage(rb, samples, internalFormat, width, height);
    }

    public int getNamedRenderbufferParameteri(int renderbufferId, int pname) {
        CompatRenderbuffer rb = this.renderbuffers.get(renderbufferId);
        if (rb == null) {
            GLError.raise(GLError.INVALID_OPERATION);
            return 0;
        }
        int oldBound = this.boundRenderbufferId;
        this.boundRenderbufferId = renderbufferId;
        int value = getRenderbufferParameteri(GL_RENDERBUFFER, pname);
        this.boundRenderbufferId = oldBound;
        return value;
    }

    /** glDrawBuffers: maps GL draw-buffer slots to color attachments. */
    public void drawBuffers(int[] buffers) {
        CompatFramebuffer framebuffer = this.drawFboId == 0
            ? null
            : this.framebuffers.get(this.drawFboId);
        if (framebuffer == null) {
            return;
        }
        int count = Math.min(buffers.length, CompatFramebuffer.MAX_COLOR_ATTACHMENTS);
        for (int slot = 0; slot < count; ++slot) {
            int attachment = buffers[slot];
            if (attachment != GL_NONE && CompatFramebuffer.attachmentIndex(attachment) < 0) {
                GLError.raise(GLError.INVALID_ENUM);
                return;
            }
        }
        closePass();
        java.util.Arrays.fill(framebuffer.drawBuffers, CompatFramebuffer.GL_NONE);
        for (int slot = 0; slot < count; ++slot) {
            int attachment = buffers[slot];
            if (attachment != GL_NONE) {
                framebuffer.drawBuffers[slot] = attachment;
            }
        }
        if (buffers.length > CompatFramebuffer.MAX_COLOR_ATTACHMENTS) {
            GlCompatLog.warnOnce(
                "drawbuffers-max",
                "glDrawBuffers requested {} targets; the device supports {}",
                buffers.length, CompatFramebuffer.MAX_COLOR_ATTACHMENTS);
        }
    }

    /**
     * glDrawBuffer: sets draw-buffer slot 0 to {@code GL_NONE} or a color
     * attachment and clears every later slot. Depth-only framebuffers call
     * {@code glDrawBuffer(GL_NONE)} so their status is complete without a
     * color attachment; a missing shim left the default attachment 0 in slot
     * 0 and produced {@code GL_FRAMEBUFFER_INCOMPLETE_DRAW_BUFFER}.
     */
    public void drawBuffer(int mode) {
        CompatFramebuffer framebuffer = this.drawFboId == 0
            ? null
            : this.framebuffers.get(this.drawFboId);
        if (framebuffer == null) {
            return;
        }
        if (mode != GL_NONE && CompatFramebuffer.attachmentIndex(mode) < 0) {
            GLError.raise(GLError.INVALID_ENUM);
            return;
        }
        closePass();
        java.util.Arrays.fill(framebuffer.drawBuffers, CompatFramebuffer.GL_NONE);
        framebuffer.drawBuffers[0] = mode;
    }

    /** glReadBuffer: selects the attachment glReadPixels reads. */
    public void readBuffer(int mode) {
        CompatFramebuffer framebuffer = this.readFboId == 0
            ? null
            : this.framebuffers.get(this.readFboId);
        if (framebuffer == null) {
            return;
        }
        if (mode != GL_NONE && CompatFramebuffer.attachmentIndex(mode) < 0) {
            GLError.raise(GLError.INVALID_ENUM);
            return;
        }
        framebuffer.readBuffer = mode;
    }

    /** glCheckFramebufferStatus for the selected framebuffer binding. */
    public int checkFramebufferStatus(int target) {
        int framebufferId = target == GL_READ_FRAMEBUFFER ? this.readFboId : this.drawFboId;
        return checkNamedFramebufferStatus(framebufferId);
    }

    public int checkNamedFramebufferStatus(int framebufferId) {
        CompatFramebuffer framebuffer = framebufferId == 0
            ? null
            : this.framebuffers.get(framebufferId);
        if (framebuffer == null) {
            return GL_FRAMEBUFFER_COMPLETE;
        }
        boolean anyAttachment = framebuffer.depth != null;
        for (CompatTexture texture : framebuffer.colors) {
            if (texture != null) {
                anyAttachment = true;
                GpuTexture storage = texture.gpuTexture();
                if (!texture.defined || storage == null || storage.isClosed()
                    || texture.width <= 0 || texture.height <= 0) {
                    return GL_FRAMEBUFFER_INCOMPLETE_ATTACHMENT;
                }
            }
        }
        if (!anyAttachment) {
            return GL_FRAMEBUFFER_INCOMPLETE_MISSING_ATTACHMENT;
        }
        int drawCount = framebuffer.activeDrawBufferCount();
        for (int slot = 0; slot < drawCount; ++slot) {
            int attachment = framebuffer.drawBufferAttachment(slot);
            if (attachment >= 0) {
                CompatTexture texture = framebuffer.colors[attachment];
                if (texture == null || !texture.defined || texture.gpuTexture() == null) {
                    return GL_FRAMEBUFFER_INCOMPLETE_DRAW_BUFFER;
                }
            }
        }
        int read = framebuffer.readAttachment();
        if (framebuffer.readBuffer != GL_NONE
            && (read < 0 || framebuffer.colors[read] == null
                || !framebuffer.colors[read].defined
                || framebuffer.colors[read].gpuTexture() == null)) {
            return GL_FRAMEBUFFER_INCOMPLETE_READ_BUFFER;
        }
        return GL_FRAMEBUFFER_COMPLETE;
    }

    private int readBufferMode() {
        CompatFramebuffer framebuffer = this.readFboId == 0
            ? null
            : this.framebuffers.get(this.readFboId);
        return framebuffer == null ? GL_COLOR_ATTACHMENT0 : framebuffer.readBuffer;
    }

    /** Current program id (GL_CURRENT_PROGRAM). */
    public int currentProgramId() {
        return this.currentProgram;
    }

    /** The vertex array currently bound. */
    public CompatVertexArray currentVertexArray() {
        return this.currentVertexArray;
    }

    /** The buffer bound to GL_ARRAY_BUFFER, or null. */
    public @Nullable CompatBuffer arrayBufferFor() {
        return this.arrayBufferId == 0 ? null : this.buffers.get(this.arrayBufferId);
    }

    /** The raw GL_ARRAY_BUFFER binding (a GL name, possibly 0). */
    public int arrayBufferIdFor() {
        return this.arrayBufferId;
    }

    /**
     * Records a buffer binding. VAO-scoped targets keep their existing
     * per-vertex-array storage; every other target is tracked here so
     * glCopyBufferSubData/glBufferStorage/glMapBufferRange can resolve it.
     */
    public void bindBuffer(int target, int id) {
        if (id != 0 && !this.buffers.containsKey(id)) {
            GLError.raise(GLError.INVALID_VALUE);
            return;
        }
        if (target == GL_ELEMENT_ARRAY_BUFFER) {
            this.recordIndexBuffer(this.currentVertexArray, id);
        } else if (target == GL_ARRAY_BUFFER) {
            this.arrayBufferId = id;
        }
        if (id != 0) {
            CompatBuffer bound = this.buffers.get(id);
            if (bound != null) {
                bound.lastTarget = target;
            }
        }
        this.bufferBindings.put(target, id);
    }

    /** The buffer bound to a GL target, or null when the binding is zero. */
    public @Nullable CompatBuffer boundBuffer(int target) {
        if (target == GL_ELEMENT_ARRAY_BUFFER) {
            return indexBufferForCurrentArray();
        }
        int id = target == GL_ARRAY_BUFFER
            ? this.arrayBufferId
            : this.bufferBindings.getOrDefault(target, 0);
        return id == 0 ? null : this.buffers.get(id);
    }

    // ---- uniform blocks ----------------------------------------------------

    /** One glBindBufferBase/Range attachment. */
    record UniformBinding(int bufferId, long offset, long size) {
    }

    /**
     * glBindBufferBase for a uniform block. GL target usage is not tied to
     * buffer creation, so the backing device buffer is allocated with the
     * constant-buffer bind flag when it is small enough to ever be a UBO (see
     * {@link #bufferData}); this records the binding point only.
     */
    public void bindBufferBase(int target, int index, int bufferId) {
        if (target != GL_UNIFORM_BUFFER) {
            GlCompatLog.warnOnce(
                "bufbase" + target,
                "glBindBufferBase target 0x{} is not supported; ignored",
                Integer.toHexString(target));
            return;
        }
        if (bufferId == 0) {
            this.uniformBindings.remove(index);
            return;
        }
        if (!this.buffers.containsKey(bufferId)) {
            GLError.raise(GLError.INVALID_VALUE);
            return;
        }
        CompatBuffer buffer = this.buffers.get(bufferId);
        this.uniformBindings.put(index,
            new UniformBinding(bufferId, 0L, buffer == null ? 0L : buffer.byteSize));
    }

    /**
     * glBindBufferRange. Per the GL spec an invalid range raises
     * {@code GL_INVALID_VALUE} and leaves the binding point untouched; zero
     * detaches it. Only whole-buffer ranges are meaningful for a D3D11
     * constant buffer, so a sub-range keeps the buffer attached (the shader
     * still reads from offset 0, exactly like the pipeline expects).
     */
    public void bindBufferRange(int target, int index, int bufferId, long offset, long size) {
        if (target != GL_UNIFORM_BUFFER) {
            bindBufferBase(target, index, bufferId);
            return;
        }
        if (bufferId == 0) {
            this.uniformBindings.remove(index);
            return;
        }
        CompatBuffer buffer = this.buffers.get(bufferId);
        if (buffer == null || offset < 0 || size <= 0 || offset + size > buffer.byteSize) {
            GLError.raise(GLError.INVALID_VALUE);
            return;
        }
        this.uniformBindings.put(index, new UniformBinding(bufferId, offset, size));
    }

    /** Buffer currently attached to a uniform-block binding point, or null. */
    public @Nullable CompatBuffer uniformBuffer(int index) {
        UniformBinding binding = this.uniformBindings.get(index);
        return binding == null ? null : this.buffers.get(binding.bufferId());
    }

    /** glGetUniformBlockIndex; index into the program's explicit block list. */
    public int uniformBlockIndex(int programId, String name) {
        CompatProgram program = this.programs.get(programId);
        if (program == null) {
            GLError.raise(GLError.INVALID_VALUE);
            return -1;
        }
        return program.uniformBlockNames.indexOf(name);
    }

    /** glUniformBlockBinding: make block {@code index} read binding point {@code binding}. */
    public void uniformBlockBinding(int programId, int blockIndex, int binding) {
        CompatProgram program = this.programs.get(programId);
        if (program == null) {
            GLError.raise(GLError.INVALID_VALUE);
            return;
        }
        if (blockIndex < 0 || blockIndex >= program.uniformBlockNames.size()) {
            GLError.raise(GLError.INVALID_VALUE);
            return;
        }
        program.uniformBlockBindings.put(program.uniformBlockNames.get(blockIndex), binding);
    }

    // ---- active uniform / attribute / uniform block reflection ------------

    private List<GlCompatService.ActiveUniformInfo> activeUniforms(CompatProgram program) {
        GlProgramHandle handle = program.handle;
        if (handle != null) {
            if (!handle.activeUniforms().isEmpty()) {
                return handle.activeUniforms();
            }
            List<GlCompatService.ActiveUniformInfo> fallback = new ArrayList<>();
            for (String name : handle.uniformNames()) {
                int offset = handle.uniformOffset(name);
                fallback.add(new GlCompatService.ActiveUniformInfo(
                    name, 0x1406, 1, -1, -1, 0, 0, false, Math.max(0, offset)));
            }
            for (int i = 0; i < handle.samplerNames().size(); ++i) {
                fallback.add(new GlCompatService.ActiveUniformInfo(
                    handle.samplerNames().get(i), 0x8B5E, 1, -1, -1, 0, 0, false,
                    1_000_000 + i));
            }
            return fallback;
        }
        GlCompatService.GlComputeHandle compute = program.computeHandle;
        if (compute != null) {
            if (!compute.activeUniforms().isEmpty()) {
                return compute.activeUniforms();
            }
            List<GlCompatService.ActiveUniformInfo> fallback = new ArrayList<>();
            for (String name : compute.uniformNames()) {
                int offset = compute.uniformOffset(name);
                fallback.add(new GlCompatService.ActiveUniformInfo(
                    name, 0x1406, 1, -1, -1, 0, 0, false, Math.max(0, offset)));
            }
            for (int i = 0; i < compute.samplerNames().size(); ++i) {
                fallback.add(new GlCompatService.ActiveUniformInfo(
                    compute.samplerNames().get(i), 0x8B5E, 1, -1, -1, 0, 0, false,
                    1_000_000 + i));
            }
            for (int i = 0; i < compute.imageNames().size(); ++i) {
                fallback.add(new GlCompatService.ActiveUniformInfo(
                    compute.imageNames().get(i), 0x9050, 1, -1, -1, 0, 0, false,
                    2_000_000 + i));
            }
            return fallback;
        }
        return List.of();
    }

    private List<GlCompatService.ActiveAttributeInfo> activeAttributes(CompatProgram program) {
        GlProgramHandle handle = program.handle;
        if (handle == null) {
            return List.of();
        }
        if (!handle.activeAttributes().isEmpty()) {
            return handle.activeAttributes();
        }
        List<GlCompatService.ActiveAttributeInfo> fallback = new ArrayList<>();
        for (String name : handle.attributes()) {
            fallback.add(new GlCompatService.ActiveAttributeInfo(name, 0x1406, 1));
        }
        return fallback;
    }

    private List<GlCompatService.UniformBlockInfo> activeUniformBlocks(CompatProgram program) {
        GlProgramHandle handle = program.handle;
        if (handle == null) {
            return program.computeHandle != null ? program.computeHandle.uniformBlocks() : List.of();
        }
        return handle.uniformBlocks();
    }

    public int activeUniformCount(int programId) {
        CompatProgram program = this.programs.get(programId);
        if (program == null) {
            GLError.raise(GLError.INVALID_VALUE);
            return 0;
        }
        return activeUniforms(program).size();
    }

    public int activeAttributeCount(int programId) {
        CompatProgram program = this.programs.get(programId);
        if (program == null) {
            GLError.raise(GLError.INVALID_VALUE);
            return 0;
        }
        return activeAttributes(program).size();
    }

    public int activeUniformBlockCount(int programId) {
        CompatProgram program = this.programs.get(programId);
        if (program == null) {
            GLError.raise(GLError.INVALID_VALUE);
            return 0;
        }
        return activeUniformBlocks(program).size();
    }

    public int activeUniformMaxNameLength(int programId) {
        CompatProgram program = this.programs.get(programId);
        if (program == null) {
            GLError.raise(GLError.INVALID_VALUE);
            return 0;
        }
        int max = 0;
        for (GlCompatService.ActiveUniformInfo info : activeUniforms(program)) {
            max = Math.max(max, info.name().length() + 1);
        }
        return max;
    }

    public int activeAttributeMaxNameLength(int programId) {
        CompatProgram program = this.programs.get(programId);
        if (program == null) {
            GLError.raise(GLError.INVALID_VALUE);
            return 0;
        }
        int max = 0;
        for (GlCompatService.ActiveAttributeInfo info : activeAttributes(program)) {
            max = Math.max(max, info.name().length() + 1);
        }
        return max;
    }

    public int activeUniformBlockMaxNameLength(int programId) {
        CompatProgram program = this.programs.get(programId);
        if (program == null) {
            GLError.raise(GLError.INVALID_VALUE);
            return 0;
        }
        int max = 0;
        for (String name : program.uniformBlockNames) {
            max = Math.max(max, name.length() + 1);
        }
        return max;
    }

    public GlCompatService.@Nullable ActiveUniformInfo activeUniformInfo(
        int programId, int index) {
        CompatProgram program = this.programs.get(programId);
        if (program == null) {
            GLError.raise(GLError.INVALID_VALUE);
            return null;
        }
        List<GlCompatService.ActiveUniformInfo> uniforms = activeUniforms(program);
        if (index < 0 || index >= uniforms.size()) {
            GLError.raise(GLError.INVALID_VALUE);
            return null;
        }
        return uniforms.get(index);
    }

    public GlCompatService.@Nullable ActiveAttributeInfo activeAttributeInfo(
        int programId, int index) {
        CompatProgram program = this.programs.get(programId);
        if (program == null) {
            GLError.raise(GLError.INVALID_VALUE);
            return null;
        }
        List<GlCompatService.ActiveAttributeInfo> attributes = activeAttributes(program);
        if (index < 0 || index >= attributes.size()) {
            GLError.raise(GLError.INVALID_VALUE);
            return null;
        }
        return attributes.get(index);
    }

    public int activeAttributeLocation(int programId, int index) {
        CompatProgram program = this.programs.get(programId);
        if (program == null) {
            GLError.raise(GLError.INVALID_VALUE);
            return -1;
        }
        List<GlCompatService.ActiveAttributeInfo> attributes = activeAttributes(program);
        if (index < 0 || index >= attributes.size()) {
            GLError.raise(GLError.INVALID_VALUE);
            return -1;
        }
        String name = attributes.get(index).name();
        Integer location = program.attributeLocations.get(name);
        return location != null ? location : index;
    }

    public GlCompatService.@Nullable UniformBlockInfo activeUniformBlockInfo(
        int programId, int blockIndex) {
        CompatProgram program = this.programs.get(programId);
        if (program == null) {
            GLError.raise(GLError.INVALID_VALUE);
            return null;
        }
        List<GlCompatService.UniformBlockInfo> blocks = activeUniformBlocks(program);
        if (blockIndex < 0 || blockIndex >= blocks.size()) {
            GLError.raise(GLError.INVALID_VALUE);
            return null;
        }
        return blocks.get(blockIndex);
    }

    /** glGetActiveUniformBlockiv scalar query. */
    public int getActiveUniformBlocki(int programId, int blockIndex, int pname) {
        CompatProgram program = this.programs.get(programId);
        if (program == null) {
            GLError.raise(GLError.INVALID_VALUE);
            return 0;
        }
        GlCompatService.UniformBlockInfo block = activeUniformBlockInfo(programId, blockIndex);
        if (block == null) {
            return 0;
        }
        return switch (pname) {
            case 0x8A3F -> program.uniformBlockBindings.getOrDefault(block.name(), 0);
            case 0x8A40 -> block.dataSize();
            case 0x8A41 -> block.name().length() + 1;
            case 0x8A42 -> activeUniformBlockMemberIndices(program, blockIndex).size();
            case 0x8A44 -> block.vertexReferenced() ? 1 : 0;
            case 0x8A45 -> 0;                              // geometry shader
            case 0x8A46 -> block.fragmentReferenced() ? 1 : 0;
            case 0x90EC -> block.computeReferenced() ? 1 : 0;
            case 0x8A43 -> 0;
            default -> {
                GLError.raise(GLError.INVALID_ENUM);
                yield 0;
            }
        };
    }

    private List<Integer> activeUniformBlockMemberIndices(CompatProgram program, int blockIndex) {
        List<Integer> indices = new ArrayList<>();
        List<GlCompatService.ActiveUniformInfo> uniforms = activeUniforms(program);
        for (int i = 0; i < uniforms.size(); ++i) {
            if (uniforms.get(i).blockIndex() == blockIndex) {
                indices.add(i);
            }
        }
        return indices;
    }

    /** glGetActiveUniformBlockiv vector query, including active uniform indices. */
    public void getActiveUniformBlockiv(
        int programId, int blockIndex, int pname, int[] out, int offset) {
        if (out == null || offset < 0 || offset >= out.length) {
            GLError.raise(GLError.INVALID_VALUE);
            return;
        }
        CompatProgram program = this.programs.get(programId);
        if (program == null) {
            GLError.raise(GLError.INVALID_VALUE);
            return;
        }
        if (pname == 0x8A43) {                             // ACTIVE_UNIFORM_INDICES
            if (activeUniformBlockInfo(programId, blockIndex) == null) {
                return;
            }
            List<Integer> indices = activeUniformBlockMemberIndices(program, blockIndex);
            for (int i = 0; i < indices.size() && offset + i < out.length; ++i) {
                out[offset + i] = indices.get(i);
            }
            return;
        }
        out[offset] = getActiveUniformBlocki(programId, blockIndex, pname);
    }

    /** glGetActiveUniformsiv scalar query for one active uniform. */
    public int getActiveUniformsi(int programId, int uniformIndex, int pname) {
        GlCompatService.ActiveUniformInfo info = activeUniformInfo(programId, uniformIndex);
        if (info == null) {
            return 0;
        }
        return switch (pname) {
            case 0x8A37 -> info.type();                    // GL_UNIFORM_TYPE
            case 0x8A38 -> info.size();                    // GL_UNIFORM_SIZE
            case 0x8A39 -> info.name().length() + 1;       // GL_UNIFORM_NAME_LENGTH
            case 0x8A3A -> info.blockIndex();              // GL_UNIFORM_BLOCK_INDEX
            case 0x8A3B -> info.blockIndex() >= 0 ? info.offset() : -1;
            case 0x8A3C -> info.blockIndex() >= 0 ? info.arrayStride() : -1;
            case 0x8A3D -> info.blockIndex() >= 0 ? info.matrixStride() : -1;
            case 0x8A3E -> info.blockIndex() >= 0 && info.rowMajor() ? 1 : 0;
            case 0x92DA -> -1;                             // ATOMIC_COUNTER_BUFFER_INDEX
            case 0x930E -> info.location();                // GL_LOCATION (extension)
            default -> {
                GLError.raise(GLError.INVALID_ENUM);
                yield 0;
            }
        };
    }

    /** glGetActiveUniformsiv for an index array. */
    public void getActiveUniformsiv(
        int programId, int[] indices, int count, int pname, int[] out, int offset) {
        if (indices == null || out == null || count < 0 || offset < 0
            || count > indices.length || offset + count > out.length) {
            GLError.raise(GLError.INVALID_VALUE);
            return;
        }
        for (int i = 0; i < count; ++i) {
            out[offset + i] = getActiveUniformsi(programId, indices[i], pname);
        }
    }

    /** glGetUniformIndices for one name; -1 when not active. */
    public int getUniformIndex(int programId, String name) {
        CompatProgram program = this.programs.get(programId);
        if (program == null) {
            GLError.raise(GLError.INVALID_VALUE);
            return -1;
        }
        if (name == null) {
            return -1;
        }
        List<GlCompatService.ActiveUniformInfo> uniforms = activeUniforms(program);
        for (int i = 0; i < uniforms.size(); ++i) {
            if (uniforms.get(i).name().equals(name)) {
                return i;
            }
        }
        String arrayName = name + "[0]";
        for (int i = 0; i < uniforms.size(); ++i) {
            if (uniforms.get(i).name().equals(arrayName)) {
                return i;
            }
        }
        return -1;
    }

    /** The element-array buffer bound in the current vertex array, or null. */
    public @Nullable CompatBuffer indexBufferForCurrentArray() {
        Integer id = indexBufferId(this.currentVertexArray);
        return id == null || id == 0 ? null : this.buffers.get(id);
    }

    /** Texture bound to a unit for the given target, or 0. */
    public int boundTextureIdFor(int target) {
        return boundTextureId(target);
    }

    // ---- syncs -------------------------------------------------------------

    /**
     * A fence created when no encoder exists has no commands to wait for.
     * It reports completion immediately instead of allocating a query.
     */
    private static final GpuFence COMPLETED_SYNC = new GpuFence() {
        @Override
        public void close() {
        }

        @Override
        public boolean awaitCompletion(long timeoutNanos) {
            return true;
        }
    };

    public int addSync() {
        int id = ++this.nextSyncId;
        GpuFence fence = COMPLETED_SYNC;
        try {
            CommandEncoder encoder = encoder();
            if (encoder != null) {
                fence = encoder.createFence();
            }
        } catch (RuntimeException | LinkageError e) {
            GlCompatLog.warnOnce(
                "sync-create",
                "could not create a GPU fence; upload fences complete immediately: {}",
                e.toString());
        }
        this.syncs.put(id, fence);
        return id;
    }

    /**
     * glGetSynciv(GL_SYNC_STATUS) is a non-blocking poll. The native event
     * query is the only real marker of when queued copies have consumed the
     * staging ring; treating every fence as signalled could let a renderer
     * reuse bytes that a queued copy is still reading.
     */
    public boolean isSyncComplete(int id) {
        GpuFence fence = this.syncs.get(id);
        if (fence == null) {
            return true;
        }
        try {
            if (fence instanceof Dx11Fence nativeFence) {
                return nativeFence.isCompleted();
            }
            return fence.awaitCompletion(0);
        } catch (RuntimeException e) {
            GlCompatLog.warnOnce(
                "sync-poll", "GPU fence poll failed: {}", e.toString());
            return true;
        }
    }

    /**
     * glClientWaitSync. {@code timeoutNanos} uses the GL convention:
     * {@link Long#MAX_VALUE} waits indefinitely.
     */
    public int clientWaitSync(int id, long timeoutNanos) {
        GpuFence fence = this.syncs.get(id);
        if (fence == null) {
            GLError.raise(GLError.INVALID_VALUE);
            return GL_WAIT_FAILED;
        }
        if (timeoutNanos < 0) {
            GLError.raise(GLError.INVALID_VALUE);
            return GL_WAIT_FAILED;
        }
        boolean completed;
        try {
            completed = fence.awaitCompletion(timeoutNanos);
        } catch (RuntimeException e) {
            GlCompatLog.warnOnce(
                "sync-wait", "GPU fence wait failed: {}", e.toString());
            return GL_WAIT_FAILED;
        }
        if (!completed) {
            return GL_TIMEOUT_EXPIRED;
        }
        return timeoutNanos == 0 ? GL_ALREADY_SIGNALED : GL_CONDITION_SATISFIED;
    }

    public void removeSync(int id) {
        GpuFence fence = this.syncs.remove(id);
        if (fence != null) {
            fence.close();
        }
    }

    public boolean hasSync(int id) {
        return this.syncs.containsKey(id);
    }

    // ---- query objects (GL 1.5) -------------------------------------------

    /**
     * One GL query name.  D3D11 needs the query type at creation time while GL
     * binds the target at {@code glBeginQuery}, so the native object is created
     * lazily and recreated if the same name is reused with another target.
     */
    private static final class GlQuery {
        int target;
        boolean predicate;
        boolean timer;
        long nativeQuery;
        boolean active;
        boolean ended;
        boolean resultKnown;
        long result;
        boolean closed;
    }

    private static boolean isQueryTarget(int target) {
        return target == GL_SAMPLES_PASSED
            || target == GL_ANY_SAMPLES_PASSED
            || target == GL_ANY_SAMPLES_PASSED_CONSERVATIVE
            || target == GL_TIME_ELAPSED;
    }

    public void genQueries(int count, int[] out, int offset) {
        if (count < 0) {
            GLError.raise(GLError.INVALID_VALUE);
            return;
        }
        if (out == null || offset < 0 || offset + count > out.length) {
            GLError.raise(GLError.INVALID_VALUE);
            return;
        }
        for (int i = 0; i < count; ++i) {
            int id = ++this.nextQueryId;
            this.queries.put(id, new GlQuery());
            out[offset + i] = id;
        }
    }

    public void deleteQueries(int[] ids, int count, int offset) {
        if (ids == null || count < 0 || offset < 0 || offset + count > ids.length) {
            GLError.raise(GLError.INVALID_VALUE);
            return;
        }
        for (int i = 0; i < count; ++i) {
            deleteQuery(ids[offset + i]);
        }
    }

    public void deleteQuery(int id) {
        if (id == 0) {
            return;
        }
        GlQuery query = this.queries.remove(id);
        if (query == null) {
            return;
        }
        query.closed = true;
        if (query.active) {
            this.activeQueries.remove(query.target);
            if (query.nativeQuery != 0L) {
                if (query.timer) {
                    Dx11Native.nativeTimerQueryEnd(query.nativeQuery);
                } else {
                    Dx11Native.nativeOcclusionQueryEnd(query.nativeQuery);
                }
            }
        }
        releaseQuery(query);
    }

    public boolean isQuery(int id) {
        GlQuery query = this.queries.get(id);
        return query != null && !query.closed;
    }

    public void beginQuery(int target, int id) {
        if (!isQueryTarget(target)) {
            GLError.raise(GLError.INVALID_ENUM);
            return;
        }
        GlQuery query = this.queries.get(id);
        if (query == null || query.closed) {
            GLError.raise(GLError.INVALID_VALUE);
            return;
        }
        if (query.active || this.activeQueries.containsKey(target)) {
            GLError.raise(GLError.INVALID_OPERATION);
            return;
        }
        // A query brackets draw calls: flush the open pass so every draw
        // issued before Begin is ordered before the native Begin, and the
        // draws inside the bracket are submitted before End.
        closePass();
        boolean timer = target == GL_TIME_ELAPSED;
        boolean predicate = target == GL_ANY_SAMPLES_PASSED
            || target == GL_ANY_SAMPLES_PASSED_CONSERVATIVE;
        if (query.nativeQuery == 0L || query.timer != timer
            || (!timer && query.predicate != predicate)) {
            releaseQuery(query);
            long device = GlCompatService.nativeDeviceHandle();
            if (device != 0L) {
                try {
                    query.nativeQuery = timer
                        ? Dx11Native.nativeCreateTimerQuery(device)
                        : Dx11Native.nativeCreateOcclusionQuery(device, predicate);
                } catch (RuntimeException | LinkageError e) {
                    GlCompatLog.warnOnce(
                        "query-create",
                        "could not create a native query: {}",
                        e.toString());
                }
            }
            query.timer = timer;
            query.predicate = predicate;
        }
        query.target = target;
        query.active = true;
        query.ended = false;
        query.resultKnown = false;
        query.result = 0L;
        this.activeQueries.put(target, id);
        // Timer queries start their span at native creation (just after
        // closePass); occlusion queries start at Begin.
        if (query.nativeQuery != 0L && !timer) {
            Dx11Native.nativeOcclusionQueryBegin(query.nativeQuery);
        }
    }

    public void endQuery(int target) {
        Integer id = this.activeQueries.remove(target);
        if (id == null) {
            GLError.raise(GLError.INVALID_OPERATION);
            return;
        }
        GlQuery query = this.queries.get(id);
        if (query == null) {
            return;
        }
        query.active = false;
        query.ended = true;
        closePass();
        if (query.nativeQuery != 0L) {
            if (query.timer) {
                Dx11Native.nativeTimerQueryEnd(query.nativeQuery);
            } else {
                Dx11Native.nativeOcclusionQueryEnd(query.nativeQuery);
            }
        }
    }

    /**
     * GL_QUERY_RESULT (blocking) / GL_QUERY_RESULT_AVAILABLE (poll).  Returns
     * -1 when a non-blocking poll finds the result not ready yet.
     */
    private long queryResult(GlQuery query, boolean wait) {
        if (!query.ended) {
            GLError.raise(GLError.INVALID_OPERATION);
            return 0L;
        }
        if (query.resultKnown) {
            return query.result;
        }
        if (query.nativeQuery == 0L) {
            query.resultKnown = true;
            query.result = 0L;
            return 0L;
        }
        long value;
        try {
            if (query.timer) {
                value = wait
                    ? Dx11Native.nativeQueryGetValue(query.nativeQuery)
                    : Dx11Native.nativeQueryGetValueAsync(query.nativeQuery);
                if (value == Long.MIN_VALUE) {
                    return -1L;
                }
                value = Math.max(0L, value);
            } else {
                value = Dx11Native.nativeOcclusionQueryResult(query.nativeQuery, wait);
            }
        } catch (RuntimeException | LinkageError e) {
            GlCompatLog.warnOnce(
                "query-result", "query read failed: {}", e.toString());
            value = 0L;
        }
        if (value < 0L) {
            return -1L;
        }
        query.resultKnown = true;
        query.result = value;
        return value;
    }

    public int getQueryObjecti(int id, int pname) {
        GlQuery query = this.queries.get(id);
        if (query == null || query.closed) {
            GLError.raise(GLError.INVALID_VALUE);
            return 0;
        }
        switch (pname) {
            case GL_QUERY_RESULT:
                return (int) queryResult(query, true);
            case GL_QUERY_RESULT_AVAILABLE:
                return queryResult(query, false) >= 0L ? 1 : 0;
            case GL_QUERY_TARGET:
                return query.target;
            default:
                GLError.raise(GLError.INVALID_ENUM);
                return 0;
        }
    }

    public long getQueryObjecti64(int id, int pname) {
        GlQuery query = this.queries.get(id);
        if (query == null || query.closed) {
            GLError.raise(GLError.INVALID_VALUE);
            return 0L;
        }
        switch (pname) {
            case GL_QUERY_RESULT:
                return Math.max(0L, queryResult(query, true));
            case GL_QUERY_RESULT_AVAILABLE:
                return queryResult(query, false) >= 0L ? 1L : 0L;
            case GL_QUERY_TARGET:
                return query.target;
            default:
                GLError.raise(GLError.INVALID_ENUM);
                return 0L;
        }
    }

    public int getQueryiv(int target, int pname) {
        if (!isQueryTarget(target)) {
            GLError.raise(GLError.INVALID_ENUM);
            return 0;
        }
        switch (pname) {
            case GL_CURRENT_QUERY:
                return this.activeQueries.getOrDefault(target, 0);
            case GL_QUERY_COUNTER_BITS:
                return 64;
            default:
                GLError.raise(GLError.INVALID_ENUM);
                return 0;
        }
    }

    private static void releaseQuery(GlQuery query) {
        if (query.nativeQuery != 0L) {
            try {
                Dx11Native.nativeDestroyQuery(query.nativeQuery);
            } catch (RuntimeException | LinkageError e) {
                GlCompatLog.warnOnce(
                    "query-destroy", "occlusion query destroy failed: {}", e.toString());
            }
            query.nativeQuery = 0L;
        }
    }

    // ---- sampler objects ---------------------------------------------------

    public boolean isSampler(int id) {
        return GlSamplerNames.contains(id) || this.samplers.containsKey(id);
    }

    public void samplerParameter(int samplerId, int pname, int value) {
        if (GlSamplerNames.contains(samplerId)) {
            // Engine samplers derive their state from the immutable sampler
            // parameters captured at creation; GL sampler mutations cannot
            // change the native D3D11 object. Ignoring them keeps the engine
            // object consistent with the state the mod already sees.
            return;
        }
        CompatSamplerState state = this.samplers.get(samplerId);
        if (state == null) {
            GLError.raise(GLError.INVALID_VALUE);
            return;
        }
        switch (pname) {
            case GL_TEXTURE_MIN_FILTER -> state.minFilter = value;
            case GL_TEXTURE_MAG_FILTER -> state.magFilter = value;
            case GL_TEXTURE_WRAP_S -> state.wrapS = value;
            case GL_TEXTURE_WRAP_T -> state.wrapT = value;
            case GL_TEXTURE_WRAP_R -> state.wrapR = value;
            case GL_TEXTURE_MIN_LOD -> state.minLod = value;
            case GL_TEXTURE_MAX_LOD -> state.maxLod = value;
            case GL_TEXTURE_LOD_BIAS -> state.lodBias = value;
            case GL_TEXTURE_MAX_ANISOTROPY_EXT -> state.maxAnisotropy = value;
            case GL_TEXTURE_COMPARE_MODE -> state.compareMode = value;
            case GL_TEXTURE_COMPARE_FUNC -> state.compareFunc = value;
            default -> {
                // Unknown sampler parameters keep GL's silent no-op shape.
                return;
            }
        }
        // The native sampler snapshots its state at creation, so a mutation
        // must discard the cached object.
        state.invalidateSampler();
    }

    /** glSamplerParameterf: floating-point LOD/anisotropy state. */
    public void samplerParameterFloat(int samplerId, int pname, float value) {
        if (GlSamplerNames.contains(samplerId)) {
            return;
        }
        CompatSamplerState state = this.samplers.get(samplerId);
        if (state == null) {
            GLError.raise(GLError.INVALID_VALUE);
            return;
        }
        switch (pname) {
            case GL_TEXTURE_MIN_LOD -> state.minLod = value;
            case GL_TEXTURE_MAX_LOD -> state.maxLod = value;
            case GL_TEXTURE_LOD_BIAS -> state.lodBias = value;
            case GL_TEXTURE_MAX_ANISOTROPY_EXT -> state.maxAnisotropy = value;
            default -> {
                return;
            }
        }
        state.invalidateSampler();
    }

    /** glSamplerParameterfv: GL_TEXTURE_BORDER_COLOR. */
    public void samplerParameterFloatArray(
        int samplerId, int pname, float[] values, int offset, int count) {
        if (GlSamplerNames.contains(samplerId)) {
            return;
        }
        CompatSamplerState state = this.samplers.get(samplerId);
        if (state == null) {
            GLError.raise(GLError.INVALID_VALUE);
            return;
        }
        if (pname != GL_TEXTURE_BORDER_COLOR) {
            if (count >= 1 && (pname == GL_TEXTURE_MIN_LOD || pname == GL_TEXTURE_MAX_LOD
                || pname == GL_TEXTURE_LOD_BIAS)) {
                samplerParameterFloat(samplerId, pname, values[offset]);
            }
            return;
        }
        if (values == null || offset < 0 || count < 4 || offset + 4 > values.length) {
            GLError.raise(GLError.INVALID_VALUE);
            return;
        }
        System.arraycopy(values, offset, state.borderColor, 0, 4);
        state.invalidateSampler();
    }

    /** glSamplerParameteriv: integer form of GL_TEXTURE_BORDER_COLOR. */
    public void samplerParameterIntArray(
        int samplerId, int pname, int[] values, int offset, int count) {
        if (GlSamplerNames.contains(samplerId)) {
            return;
        }
        CompatSamplerState state = this.samplers.get(samplerId);
        if (state == null) {
            GLError.raise(GLError.INVALID_VALUE);
            return;
        }
        if (pname != GL_TEXTURE_BORDER_COLOR) {
            if (count >= 1) {
                samplerParameter(samplerId, pname, values[offset]);
            }
            return;
        }
        if (values == null || offset < 0 || count < 4 || offset + 4 > values.length) {
            GLError.raise(GLError.INVALID_VALUE);
            return;
        }
        for (int i = 0; i < 4; ++i) {
            state.borderColor[i] = borderIntToFloat(values[offset + i]);
        }
        state.invalidateSampler();
    }

    /** Reads the sampler state for an emulated sampler object, or null. */
    private @Nullable CompatSamplerState samplerState(int samplerId) {
        if (GlSamplerNames.contains(samplerId)) {
            return null;
        }
        return this.samplers.get(samplerId);
    }

    /** glGetSamplerParameteri / Ii / Iui: integer sampler state. */
    public int getSamplerParameteri(int samplerId, int pname) {
        CompatSamplerState state = samplerState(samplerId);
        if (state == null) {
            return 0;
        }
        return switch (pname) {
            case GL_TEXTURE_MIN_FILTER -> state.minFilter;
            case GL_TEXTURE_MAG_FILTER -> state.magFilter;
            case GL_TEXTURE_WRAP_S -> state.wrapS;
            case GL_TEXTURE_WRAP_T -> state.wrapT;
            case GL_TEXTURE_WRAP_R -> state.wrapR;
            case GL_TEXTURE_COMPARE_MODE -> state.compareMode;
            case GL_TEXTURE_COMPARE_FUNC -> state.compareFunc;
            case GL_TEXTURE_BORDER_COLOR -> borderFloatToInt(state.borderColor[0]);
            default -> 0;
        };
    }

    /** glGetSamplerParameterf: floating-point sampler state. */
    public float getSamplerParameterf(int samplerId, int pname) {
        CompatSamplerState state = samplerState(samplerId);
        if (state == null) {
            return 0.0f;
        }
        return switch (pname) {
            case GL_TEXTURE_MIN_LOD -> state.minLod;
            case GL_TEXTURE_MAX_LOD -> state.maxLod;
            case GL_TEXTURE_LOD_BIAS -> state.lodBias;
            case GL_TEXTURE_MAX_ANISOTROPY_EXT -> state.maxAnisotropy;
            case GL_TEXTURE_BORDER_COLOR -> state.borderColor[0];
            default -> getSamplerParameteri(samplerId, pname);
        };
    }

    /** glGetSamplerParameteriv / Iiv / Iuiv: writes one or four integers. */
    public void getSamplerParameteriv(int samplerId, int pname, int[] out, int offset) {
        CompatSamplerState state = samplerState(samplerId);
        if (state == null || out == null || offset < 0) {
            return;
        }
        if (pname == GL_TEXTURE_BORDER_COLOR) {
            if (offset + 4 > out.length) {
                GLError.raise(GLError.INVALID_VALUE);
                return;
            }
            for (int i = 0; i < 4; ++i) {
                out[offset + i] = borderFloatToInt(state.borderColor[i]);
            }
            return;
        }
        if (offset < out.length) {
            out[offset] = getSamplerParameteri(samplerId, pname);
        }
    }

    /** glGetSamplerParameterfv: writes one or four floats. */
    public void getSamplerParameterfv(int samplerId, int pname, float[] out, int offset) {
        CompatSamplerState state = samplerState(samplerId);
        if (state == null || out == null || offset < 0) {
            return;
        }
        if (pname == GL_TEXTURE_BORDER_COLOR) {
            if (offset + 4 > out.length) {
                GLError.raise(GLError.INVALID_VALUE);
                return;
            }
            System.arraycopy(state.borderColor, 0, out, offset, 4);
            return;
        }
        if (offset < out.length) {
            out[offset] = getSamplerParameterf(samplerId, pname);
        }
    }

    public int genVertexArray() {
        int id = ++this.nextVertexArrayId;
        CompatVertexArray array = new CompatVertexArray(id);
        this.vertexArrays.put(id, array);
        return id;
    }

    public void bindVertexArray(int id) {
        if (id == 0) {
            this.currentVertexArray = this.defaultVertexArray;
        } else {
            CompatVertexArray array = this.vertexArrays.get(id);
            if (array == null) {
                GLError.raise(GLError.INVALID_OPERATION);
                return;
            }
            this.currentVertexArray = array;
        }
    }

    /**
     * GL glBindVertexArray from the shim.  Rebinding the array that is already
     * current changes nothing a pass depends on, so the open pass stays alive;
     * each draw re-reads the VAO's buffers anyway.  Mods that bind the same
     * array around every draw used to tear down and recreate a native pass per
     * draw.
     */
    public void bindVertexArrayForDraw(int id) {
        CompatVertexArray next;
        if (id == 0) {
            next = this.defaultVertexArray;
        } else {
            next = this.vertexArrays.get(id);
            if (next == null) {
                GLError.raise(GLError.INVALID_OPERATION);
                return;
            }
        }
        if (next != this.currentVertexArray) {
            closePass();
            this.currentVertexArray = next;
        }
    }

    /**
     * GL glUseProgram from the shim.  A program switch only selects the
     * pipeline the next draw resolves; it does not invalidate the open pass
     * targets.  Skipping the close when the program already matches keeps
     * mods that call glUseProgram per draw from churning native passes.
     */
    public void useProgram(int program) {
        if (program != this.currentProgram) {
            closePass();
            this.currentProgram = program;
        }
    }

    /** VAO state for each engine {@link VertexFormat} bound through the device facade. */
    private final java.util.Map<VertexFormat, CompatVertexArray> engineVertexArrays =
        new java.util.IdentityHashMap<>();

    /**
     * Installs VAO state for an engine {@link VertexFormat} and its vertex
     * buffer, as vanilla's GL vertex-array cache would. Attribute locations
     * follow the pipeline's declared element order; slot 0 carries the vertex
     * buffer, offset and stride.
     */
    public void bindEngineVertexArray(VertexFormat format, int bufferId) {
        if (format == null) {
            return;
        }
        CompatVertexArray vao;
        synchronized (this.engineVertexArrays) {
            vao = this.engineVertexArrays.get(format);
            if (vao == null) {
                int id = this.genVertexArray();
                vao = this.vertexArrays.get(id);
                if (vao == null) {
                    return;
                }
                configureEngineVertexArray(vao, format);
                this.engineVertexArrays.put(format, vao);
            }
        }
        if (bufferId != 0 && !this.buffers.containsKey(bufferId)) {
            GLError.raise(GLError.INVALID_VALUE);
            return;
        }
        vao.bindingBuffer[0] = bufferId == 0 ? null : bufferId;
        vao.bindingOffset[0] = 0L;
        vao.bindingStride[0] = Math.max(0, format.getVertexSize());
        vao.bindingDivisor[0] = 0;
        this.currentVertexArray = vao;
    }

    private static void configureEngineVertexArray(CompatVertexArray vao, VertexFormat format) {
        java.util.List<VertexFormatElement> elements = format.getElements();
        int count = Math.min(elements.size(), CompatVertexArray.MAX_ATTRIBS);
        for (int i = 0; i < count; ++i) {
            VertexFormatElement element = elements.get(i);
            vao.enabled[i] = true;
            vao.glType[i] = glTypeForVertexElement(element);
            vao.count[i] = element.count();
            boolean colorOrNormal = element.usage() == VertexFormatElement.Usage.NORMAL
                || element.usage() == VertexFormatElement.Usage.COLOR;
            boolean integer = !colorOrNormal && element.type() != VertexFormatElement.Type.FLOAT;
            vao.intType[i] = integer;
            vao.normalized[i] = colorOrNormal;
            vao.stride[i] = format.getVertexSize();
            vao.offset[i] = format.getOffset(element);
            vao.attribBinding[i] = 0;
        }
    }

    private static int glTypeForVertexElement(VertexFormatElement element) {
        return switch (element.type()) {
            case FLOAT -> GLFormatMap.GL_FLOAT;
            case UBYTE -> GLFormatMap.GL_UNSIGNED_BYTE;
            case BYTE -> GLFormatMap.GL_BYTE;
            case USHORT -> GLFormatMap.GL_UNSIGNED_SHORT;
            case SHORT -> GLFormatMap.GL_SHORT;
            case UINT -> GLFormatMap.GL_UNSIGNED_INT;
            case INT -> GLFormatMap.GL_INT;
        };
    }

    public void deleteVertexArray(int id) {
        CompatVertexArray removed = this.vertexArrays.remove(id);
        if (removed != null && removed == this.currentVertexArray) {
            this.currentVertexArray = this.defaultVertexArray;
        }
    }

    public boolean isVertexArray(int id) {
        return id == 0 || this.vertexArrays.containsKey(id);
    }

    public int genSampler() {
        int id = ++this.nextSamplerId;
        this.samplers.put(id, new CompatSamplerState());
        return id;
    }

    public void deleteSampler(int id) {
        if (GlSamplerNames.contains(id)) {
            // The owning engine sampler closes itself; GL deletion of a name
            // owned by the device must not invalidate the device object.
            return;
        }
        CompatSamplerState sampler = this.samplers.remove(id);
        if (sampler != null && sampler.sampler != null && !sampler.closed) {
            sampler.sampler.close();
            sampler.closed = true;
        }
    }

    // ---- shader programs --------------------------------------------------

    /** Attaches a shader to a program (GL allows lists; we keep first of each). */
    public void attachShader(int programId, int shaderId) {
        CompatProgram program = program(programId);
        if (program == null) {
            return;
        }
        if (this.shaders.containsKey(shaderId)) {
            ShaderRecord record = this.shaders.get(shaderId);
            if (record != null) {
                this.shaders.put(shaderId, new ShaderRecord(
                    shaderId, record.type(), record.source(), programId, record.deletePending()));
            }
        } else {
            GLError.raise(GLError.INVALID_VALUE);
        }
    }

    /** GL_COMPUTE_SHADER; Minecraft's {@code ShaderType} has no such value. */
    public static final int GL_COMPUTE_SHADER = 0x91B9;
    /** Pseudo-location base for storage-image uniforms, above samplers. */
    private static final int IMAGE_LOCATION_BASE = 2_000_000;

    /**
     * Links the attached stages. Compilation runs here (not at glCompileShader)
     * because the D3D11 path compiles whole programs.
     */
    public void linkProgram(int programId) {
        CompatProgram program = program(programId);
        if (program == null) {
            return;
        }
        String vertexSource = null;
        String fragmentSource = null;
        String computeSource = null;
        for (Map.Entry<Integer, ShaderRecord> entry : this.shaders.entrySet()) {
            Integer owner = entry.getValue().referencedBy();
            if (owner == null || owner != programId) {
                continue;
            }
            String source = entry.getValue().source();
            if (entry.getValue().type() == GL_COMPUTE_SHADER) {
                computeSource = source;
                continue;
            }
            // A shader writing gl_Position is the vertex stage; anything else
            // attached is treated as the fragment stage.
            if (vertexSource == null && source.contains("gl_Position")) {
                vertexSource = source;
            } else if (fragmentSource == null) {
                fragmentSource = source;
            }
        }
        if (program.computeHandle != null) {
            program.computeHandle.close();
            program.computeHandle = null;
        }
        if (computeSource != null) {
            linkComputeProgram(program, computeSource);
            return;
        }
        if (vertexSource == null || fragmentSource == null) {
            program.linked = false;
            program.infoLog = "link failed: need one vertex and one fragment shader";
            GLError.raise(GLError.INVALID_OPERATION);
            return;
        }
        try {
            GlProgramHandle handle;
            try {
                handle = GlCompatService.registerProgram(vertexSource, fragmentSource);
            } catch (LinkageError e) {
                // The sharp edge: gl-compat is usable without the D3D11 backend
                // classes on the path. Report that as a failed link, not a
                // hard crash from deep inside the draw path.
                program.linked = false;
                program.infoLog = "link failed: D3D11 backend unavailable";
                GlCompatLog.warnOnce(
                    "nolink", "program link needs the D3D11 backend: {}", e.toString());
                return;
            }
            if (handle == null) {
                program.linked = false;
                program.infoLog = "link failed: D3D11 device not active";
            } else {
                program.handle = handle;
                program.chunkDiagnosticState = 0;
                program.linked = true;
                program.infoLog = "";
                program.uniformBlockNames.clear();
                program.uniformBlockNames.addAll(handle.uniformBlockNames());
                program.uniformBlockBindings.keySet().retainAll(program.uniformBlockNames);
                program.layoutAttributeLocations.clear();
                program.layoutAttributeLocations.putAll(handle.attributeLayoutLocations());
                resolveAttributeLocations(program, handle.attributes());
                // A successful link resets uniforms to their declared initial
                // values. The GLSL initializer was moved out of the block when
                // the source was wrapped, so put its bytes back into the fresh
                // shadow here; later glUniform* calls overwrite them.
                java.util.Arrays.fill(program.uniformScratch, (byte) 0);
                program.uniformBytes = 0;
                for (Map.Entry<Integer, byte[]> entry : handle.uniformDefaults().entrySet()) {
                    int offset = entry.getKey();
                    byte[] bytes = entry.getValue();
                    program.ensureScratch(offset + bytes.length);
                    System.arraycopy(bytes, 0, program.uniformScratch, offset, bytes.length);
                    program.uniformBytes = Math.max(program.uniformBytes, offset + bytes.length);
                }
                program.uniformDirty = program.uniformBytes > 0;
            }
        } catch (GlCompatService.GlCompatException e) {
            program.linked = false;
            program.infoLog = rootMessage(e);
            GlCompatLog.warn("program #{} link failed: {}", programId, program.infoLog);
        }
    }

    private void linkComputeProgram(CompatProgram program, String computeSource) {
        try {
            GlCompatService.GlComputeHandle handle;
            try {
                handle = GlCompatService.registerComputeProgram(computeSource);
            } catch (LinkageError e) {
                program.linked = false;
                program.infoLog = "link failed: D3D11 backend unavailable";
                GlCompatLog.warnOnce(
                    "nolink-compute", "compute link needs the D3D11 backend: {}", e.toString());
                return;
            }
            if (handle == null) {
                program.linked = false;
                program.infoLog = "link failed: D3D11 device not active";
                return;
            }
            program.computeHandle = handle;
            program.linked = true;
            program.infoLog = "";
            program.uniformBlockNames.clear();
            program.uniformBlockBindings.clear();
            java.util.Arrays.fill(program.uniformScratch, (byte) 0);
            program.uniformBytes = 0;
            for (Map.Entry<Integer, byte[]> entry : handle.uniformDefaults().entrySet()) {
                int offset = entry.getKey();
                byte[] bytes = entry.getValue();
                program.ensureScratch(offset + bytes.length);
                System.arraycopy(bytes, 0, program.uniformScratch, offset, bytes.length);
                program.uniformBytes = Math.max(program.uniformBytes, offset + bytes.length);
            }
            program.uniformDirty = program.uniformBytes > 0;
        } catch (GlCompatService.GlCompatException e) {
            program.linked = false;
            program.infoLog = rootMessage(e);
            GlCompatLog.warn("compute program #{} link failed: {}", program.id, program.infoLog);
            GLError.raise(GLError.INVALID_OPERATION);
        }
    }

    private static String rootMessage(Throwable t) {
        Throwable cause = t;
        while (cause.getCause() != null) {
            cause = cause.getCause();
        }
        return cause.getMessage() == null ? cause.toString() : cause.getMessage();
    }

    /**
     * Resolves active attribute locations the way a GL linker does: explicit
     * shader {@code layout(location = N)} qualifiers win, then explicit
     * {@code glBindAttribLocation} bindings for remaining attributes, then the
     * lowest unused location in declaration order. This is the contract every
     * raw-GL shader loader relies on, independently of which mod owns it.
     */
    static void resolveAttributeLocations(CompatProgram program, List<String> activeAttributes) {
        program.attributeLocations.clear();
        program.attributeNamesByLocation.clear();
        java.util.Set<Integer> used = new java.util.HashSet<>();
        for (Map.Entry<String, Integer> entry : program.layoutAttributeLocations.entrySet()) {
            if (entry.getValue() < 0 || !activeAttributes.contains(entry.getKey())
                || used.contains(entry.getValue())) {
                continue;
            }
            program.attributeLocations.put(entry.getKey(), entry.getValue());
            used.add(entry.getValue());
        }
        for (Map.Entry<String, Integer> entry : program.requestedAttributeLocations.entrySet()) {
            if (entry.getValue() < 0 || program.attributeLocations.containsKey(entry.getKey())
                || !activeAttributes.contains(entry.getKey()) || used.contains(entry.getValue())) {
                continue;
            }
            program.attributeLocations.put(entry.getKey(), entry.getValue());
            used.add(entry.getValue());
        }
        int next = 0;
        for (String name : activeAttributes) {
            if (program.attributeLocations.containsKey(name)) {
                continue;
            }
            while (used.contains(next)) {
                ++next;
            }
            program.attributeLocations.put(name, next);
            used.add(next);
            ++next;
        }
        for (Map.Entry<String, Integer> entry : program.attributeLocations.entrySet()) {
            program.attributeNamesByLocation.put(entry.getValue(), entry.getKey());
        }
    }

    // ---- GlStateManager cache coherence --------------------------------

    /**
     * GlStateManager caches the state it has applied and only issues a GL call
     * when the requested value differs from its cache. Raw GL calls from
     * renderers and shader layers go straight through the GL shims to this
     * state machine and never touch that cache, so a raw unbind left the cache
     * claiming the block atlas was still bound and the next engine bind
     * skipped the GL call. Every state change here is mirrored back into
     * GlStateManager; the emulation stays authoritative and the cache's skip
     * check remains valid for raw and engine callers alike.
     */
    private static boolean glStateManagerMirrorFailed;

    private static void failGlStateManagerMirror(Throwable error) {
        glStateManagerMirrorFailed = true;
        GlCompatLog.warnOnce(
            "glstatemanager-mirror",
            "GlStateManager cache mirror unavailable ({}); using emulation state only",
            error.toString());
    }

    private static void mirrorActiveTexture(int unit) {
        if (glStateManagerMirrorFailed) {
            return;
        }
        try {
            GlStateManager.activeTexture =
                unit >= 0 && unit < GlStateManager.TEXTURES.length ? unit : -1;
        } catch (LinkageError | RuntimeException error) {
            failGlStateManagerMirror(error);
        }
    }

    private static void mirrorTextureBinding(int unit, int normalizedTarget, int id) {
        if (glStateManagerMirrorFailed || normalizedTarget != GL_TEXTURE_2D) {
            return;
        }
        try {
            GlStateManager.TextureState[] textures = GlStateManager.TEXTURES;
            if (unit >= 0 && unit < textures.length) {
                textures[unit].binding = id;
            }
        } catch (LinkageError | RuntimeException error) {
            failGlStateManagerMirror(error);
        }
    }

    private void mirrorState() {
        if (glStateManagerMirrorFailed) {
            return;
        }
        try {
            GlStateManager.BLEND.mode.enabled = this.blendEnabled;
            GlStateManager.BLEND.srcRgb = this.blendSrcColor;
            GlStateManager.BLEND.dstRgb = this.blendDstColor;
            GlStateManager.BLEND.srcAlpha = this.blendSrcAlpha;
            GlStateManager.BLEND.dstAlpha = this.blendDstAlpha;
            GlStateManager.DEPTH.mode.enabled = this.depthEnabled;
            GlStateManager.DEPTH.func = this.depthFuncGL;
            GlStateManager.DEPTH.mask = this.depthWriteMask;
            GlStateManager.CULL.enable.enabled = this.cullEnabled;
            GlStateManager.SCISSOR.mode.enabled = this.scissorEnabled;
            GlStateManager.POLY_OFFSET.fill.enabled = this.polygonOffsetEnabled;
            GlStateManager.POLY_OFFSET.factor = this.polygonOffsetFactor;
            GlStateManager.POLY_OFFSET.units = this.polygonOffsetUnits;
            GlStateManager.COLOR_LOGIC.enable.enabled = this.colorLogicOpEnabled;
            GlStateManager.COLOR_LOGIC.op = this.logicOpGL;
            GlStateManager.COLOR_MASK.red = this.colorMaskR;
            GlStateManager.COLOR_MASK.green = this.colorMaskG;
            GlStateManager.COLOR_MASK.blue = this.colorMaskB;
            GlStateManager.COLOR_MASK.alpha = this.colorMaskA;
        } catch (LinkageError | RuntimeException error) {
            failGlStateManagerMirror(error);
        }
    }

    private void mirrorFramebufferBinding() {
        if (glStateManagerMirrorFailed) {
            return;
        }
        try {
            GlStateManager.readFbo = this.readFboId;
            GlStateManager.writeFbo = this.drawFboId;
        } catch (LinkageError | RuntimeException error) {
            failGlStateManagerMirror(error);
        }
    }

    private void resetGlStateManagerCache() {
        if (glStateManagerMirrorFailed) {
            return;
        }
        try {
            GlStateManager.activeTexture = 0;
            for (GlStateManager.TextureState state : GlStateManager.TEXTURES) {
                if (state != null) {
                    state.binding = 0;
                }
            }
            GlStateManager.readFbo = 0;
            GlStateManager.writeFbo = 0;
        } catch (LinkageError | RuntimeException error) {
            failGlStateManagerMirror(error);
        }
    }

    // ---- fixed-function state --------------------------------------------

    public void enable(int cap) {
        switch (cap) {
            case GL_BLEND_CAP -> {
                // GL: glEnable(GL_BLEND) enables blending for *all* draw
                // buffers, discarding per-buffer glEnablei overrides. A client
                // relies on this when it restores global blend state after a
                // gbuffers program that carried buffer-blend overrides; keeping
                // the overrides would leak them into later composite passes.
                this.blendEnabled = true;
                java.util.Arrays.fill(this.indexedBlendEnabled, null);
            }
            case GL_DEPTH_TEST_CAP -> this.depthEnabled = true;
            case GL_CULL_FACE_CAP -> this.cullEnabled = true;
            case GL_SCISSOR_TEST_CAP -> this.scissorEnabled = true;
            case GL_FRAMEBUFFER_SRGB_CAP -> this.framebufferSrgbEnabled = true;
            case GL_POLYGON_OFFSET_FILL_CAP -> this.polygonOffsetEnabled = true;
            case GL_POLYGON_OFFSET_LINE_CAP -> this.polygonOffsetLineEnabled = true;
            case GL_POLYGON_OFFSET_POINT_CAP -> this.polygonOffsetPointEnabled = true;
            case GL_COLOR_LOGIC_OP_CAP -> this.colorLogicOpEnabled = true;
            case GL_DITHER_CAP -> this.ditherEnabled = true;
            case GL_MULTISAMPLE_CAP -> this.multisampleEnabled = true;
            case GL_SAMPLE_ALPHA_TO_COVERAGE_CAP -> this.sampleAlphaToCoverage = true;
            case GL_SAMPLE_ALPHA_TO_ONE_CAP -> this.sampleAlphaToOne = true;
            case GL_SAMPLE_COVERAGE_CAP -> this.sampleCoverageEnabled = true;
            case GL_SAMPLE_MASK_CAP -> this.sampleMaskEnabled = true;
            case GL_SAMPLE_SHADING_CAP -> this.sampleShadingEnabled = true;
            case GL_TEXTURE_CUBE_MAP_SEAMLESS_CAP -> this.seamlessCubeMapEnabled = true;
            case GL_PROGRAM_POINT_SIZE_CAP -> this.programPointSizeEnabled = true;
            case GL_PRIMITIVE_RESTART_CAP -> this.primitiveRestartEnabled = true;
            case GL_RASTERIZER_DISCARD_CAP -> this.rasterizerDiscardEnabled = true;

            case GL_DEPTH_CLAMP_CAP -> this.depthClampEnabled = true;
            case GL_LINE_SMOOTH_CAP -> this.lineSmoothEnabled = true;
            case GL_POLYGON_SMOOTH_CAP -> this.polygonSmoothEnabled = true;
            case GL_DEBUG_OUTPUT_CAP -> this.debugOutputEnabled = true;
            case GL_DEBUG_OUTPUT_SYNCHRONOUS_CAP -> this.debugOutputSynchronous = true;
            case GL_STENCIL_TEST_CAP -> {
                this.stencilEnabled = true;
                pushStencilState();
            }
            default -> GlCompatLog.warnOnce("cap" + cap, "glEnable on unhandled capability 0x{}",
                Integer.toHexString(cap));
        }
        mirrorState();
    }

    /** glEnablei: per-draw-buffer capability state. */
    public void enableIndexed(int cap, int index) {
        if (index < 0 || index >= CompatFramebuffer.MAX_COLOR_ATTACHMENTS) {
            GLError.raise(GLError.INVALID_VALUE);
            return;
        }
        if (cap == GL_BLEND_CAP) {
            this.indexedBlendEnabled[index] = Boolean.TRUE;
        } else {
            // Only blending is indexed by the device; all other capabilities
            // have a single state in D3D11, so the global switch is correct.
            enable(cap);
        }
    }

    public void disable(int cap) {
        switch (cap) {
            case GL_BLEND_CAP -> {
                // glDisable(GL_BLEND) disables blending for every draw buffer,
                // including buffers with a pending glEnablei override.
                this.blendEnabled = false;
                java.util.Arrays.fill(this.indexedBlendEnabled, null);
            }
            case GL_DEPTH_TEST_CAP -> this.depthEnabled = false;
            case GL_CULL_FACE_CAP -> this.cullEnabled = false;
            case GL_SCISSOR_TEST_CAP -> this.scissorEnabled = false;
            case GL_FRAMEBUFFER_SRGB_CAP -> this.framebufferSrgbEnabled = false;
            case GL_POLYGON_OFFSET_FILL_CAP -> this.polygonOffsetEnabled = false;
            case GL_POLYGON_OFFSET_LINE_CAP -> this.polygonOffsetLineEnabled = false;
            case GL_POLYGON_OFFSET_POINT_CAP -> this.polygonOffsetPointEnabled = false;
            case GL_COLOR_LOGIC_OP_CAP -> this.colorLogicOpEnabled = false;
            case GL_DITHER_CAP -> this.ditherEnabled = false;
            case GL_MULTISAMPLE_CAP -> this.multisampleEnabled = false;
            case GL_SAMPLE_ALPHA_TO_COVERAGE_CAP -> this.sampleAlphaToCoverage = false;
            case GL_SAMPLE_ALPHA_TO_ONE_CAP -> this.sampleAlphaToOne = false;
            case GL_SAMPLE_COVERAGE_CAP -> this.sampleCoverageEnabled = false;
            case GL_SAMPLE_MASK_CAP -> this.sampleMaskEnabled = false;
            case GL_SAMPLE_SHADING_CAP -> this.sampleShadingEnabled = false;
            case GL_TEXTURE_CUBE_MAP_SEAMLESS_CAP -> this.seamlessCubeMapEnabled = false;
            case GL_PROGRAM_POINT_SIZE_CAP -> this.programPointSizeEnabled = false;
            case GL_PRIMITIVE_RESTART_CAP -> this.primitiveRestartEnabled = false;
            case GL_RASTERIZER_DISCARD_CAP -> this.rasterizerDiscardEnabled = false;
            case GL_DEPTH_CLAMP_CAP -> this.depthClampEnabled = false;
            case GL_LINE_SMOOTH_CAP -> this.lineSmoothEnabled = false;
            case GL_POLYGON_SMOOTH_CAP -> this.polygonSmoothEnabled = false;
            case GL_DEBUG_OUTPUT_CAP -> this.debugOutputEnabled = false;
            case GL_DEBUG_OUTPUT_SYNCHRONOUS_CAP -> this.debugOutputSynchronous = false;
            case GL_STENCIL_TEST_CAP -> {
                this.stencilEnabled = false;
                pushStencilState();
            }
            default -> {
            }
        }
        mirrorState();
    }

    /** glDisablei: per-draw-buffer capability state. */
    public void disableIndexed(int cap, int index) {
        if (index < 0 || index >= CompatFramebuffer.MAX_COLOR_ATTACHMENTS) {
            GLError.raise(GLError.INVALID_VALUE);
            return;
        }
        if (cap == GL_BLEND_CAP) {
            this.indexedBlendEnabled[index] = Boolean.FALSE;
        } else {
            disable(cap);
        }
    }

    public boolean isEnabledIndexed(int cap, int index) {
        if (cap != GL_BLEND_CAP) {
            return isEnabled(cap);
        }
        Boolean value = index >= 0 && index < CompatFramebuffer.MAX_COLOR_ATTACHMENTS
            ? this.indexedBlendEnabled[index]
            : null;
        return value == null ? this.blendEnabled : value;
    }

    public boolean isEnabled(int cap) {
        return switch (cap) {
            case GL_BLEND_CAP -> this.blendEnabled;
            case GL_DEPTH_TEST_CAP -> this.depthEnabled;
            case GL_CULL_FACE_CAP -> this.cullEnabled;
            case GL_SCISSOR_TEST_CAP -> this.scissorEnabled;
            case GL_FRAMEBUFFER_SRGB_CAP -> this.framebufferSrgbEnabled;
            case GL_POLYGON_OFFSET_FILL_CAP -> this.polygonOffsetEnabled;
            case GL_POLYGON_OFFSET_LINE_CAP -> this.polygonOffsetLineEnabled;
            case GL_POLYGON_OFFSET_POINT_CAP -> this.polygonOffsetPointEnabled;
            case GL_COLOR_LOGIC_OP_CAP -> this.colorLogicOpEnabled;
            case GL_STENCIL_TEST_CAP -> this.stencilEnabled;
            case GL_DITHER_CAP -> this.ditherEnabled;
            case GL_MULTISAMPLE_CAP -> this.multisampleEnabled;
            case GL_SAMPLE_ALPHA_TO_COVERAGE_CAP -> this.sampleAlphaToCoverage;
            case GL_SAMPLE_ALPHA_TO_ONE_CAP -> this.sampleAlphaToOne;
            case GL_SAMPLE_COVERAGE_CAP -> this.sampleCoverageEnabled;
            case GL_SAMPLE_MASK_CAP -> this.sampleMaskEnabled;
            case GL_SAMPLE_SHADING_CAP -> this.sampleShadingEnabled;
            case GL_TEXTURE_CUBE_MAP_SEAMLESS_CAP -> this.seamlessCubeMapEnabled;
            case GL_PROGRAM_POINT_SIZE_CAP -> this.programPointSizeEnabled;
            case GL_PRIMITIVE_RESTART_CAP -> this.primitiveRestartEnabled;
            case GL_RASTERIZER_DISCARD_CAP -> this.rasterizerDiscardEnabled;
            case GL_DEPTH_CLAMP_CAP -> this.depthClampEnabled;
            case GL_LINE_SMOOTH_CAP -> this.lineSmoothEnabled;
            case GL_POLYGON_SMOOTH_CAP -> this.polygonSmoothEnabled;
            case GL_DEBUG_OUTPUT_CAP -> this.debugOutputEnabled;
            case GL_DEBUG_OUTPUT_SYNCHRONOUS_CAP -> this.debugOutputSynchronous;
            default -> false;
        };
    }

    public void blendFuncSeparate(int srcColor, int dstColor, int srcAlpha, int dstAlpha) {
        // Non-indexed GL calls set the functions for all draw buffers and
        // override any earlier glBlendFuncSeparatei values.
        this.blendSrcColor = srcColor;
        this.blendDstColor = dstColor;
        this.blendSrcAlpha = srcAlpha;
        this.blendDstAlpha = dstAlpha;
        java.util.Arrays.fill(this.indexedBlendFuncSet, false);
        mirrorState();
    }

    /** glBlendFuncSeparateiARB / glBlendFuncSeparatei. */
    public void blendFuncSeparatei(
        int buf, int srcColor, int dstColor, int srcAlpha, int dstAlpha) {
        if (buf < 0 || buf >= CompatFramebuffer.MAX_COLOR_ATTACHMENTS) {
            GLError.raise(GLError.INVALID_VALUE);
            return;
        }
        this.indexedBlendFuncSet[buf] = true;
        this.indexedBlendSrcColor[buf] = srcColor;
        this.indexedBlendDstColor[buf] = dstColor;
        this.indexedBlendSrcAlpha[buf] = srcAlpha;
        this.indexedBlendDstAlpha[buf] = dstAlpha;
    }

    /** glBlendFunciARB / glBlendFunci. */
    public void blendFunci(int buf, int src, int dst) {
        blendFuncSeparatei(buf, src, dst, src, dst);
    }

    public void blendEquation(int equation) {
        this.blendEquationColor = equation;
        this.blendEquationAlpha = equation;
        java.util.Arrays.fill(this.indexedBlendEquationSet, false);
    }

    public void blendEquationSeparate(int color, int alpha) {
        this.blendEquationColor = color;
        this.blendEquationAlpha = alpha;
        java.util.Arrays.fill(this.indexedBlendEquationSet, false);
    }

    /** glBlendColor: constant colour for CONSTANT_* blend factors. */
    public void blendColor(float r, float g, float b, float a) {
        this.blendColorR = r;
        this.blendColorG = g;
        this.blendColorB = b;
        this.blendColorA = a;
    }

    /** Effective constant blend factor for a draw over {@code targetCount} draw buffers. */
    private void applyBlendColor(RenderPass pass, int targetCount) {
        final float r;
        final float g;
        final float b;
        final float a = this.blendColorA;
        if (usesConstantAlphaFactorOnly(targetCount)) {
            // GL_CONSTANT_ALPHA replicates the alpha component into RGB while
            // D3D11 has one blend factor vector for both; alpha-channel blend
            // factors read the A component either way, so (a,a,a,a) serves
            // the whole draw.
            r = a;
            g = a;
            b = a;
        } else {
            r = this.blendColorR;
            g = this.blendColorG;
            b = this.blendColorB;
        }
        GlCompatService.setPassBlendFactor(pass, r, g, b, a);
    }

    /**
     * True when enabled RGB blend channels use GL_CONSTANT_ALPHA /
     * GL_ONE_MINUS_CONSTANT_ALPHA and none use GL_CONSTANT_COLOR /
     * GL_ONE_MINUS_CONSTANT_COLOR. D3D11's single blend factor cannot mirror
     * both when a draw mixes them, so mixed usage falls back to the raw
     * glBlendColor vector and warns once.
     */
    private boolean usesConstantAlphaFactorOnly(int targetCount) {
        int count = Math.max(1, targetCount);
        boolean constantColor = false;
        boolean constantAlpha = false;
        for (int i = 0; i < count && i < CompatFramebuffer.MAX_COLOR_ATTACHMENTS; ++i) {
            if (!targetBlendEnabled(i) || (targetColorMask(i) & 0x7) == 0) {
                continue;
            }
            int srcColor = targetBlendSrcColor(i);
            int dstColor = targetBlendDstColor(i);
            if (isConstantColorFactor(srcColor) || isConstantColorFactor(dstColor)) {
                constantColor = true;
            }
            if (isConstantAlphaFactor(srcColor) || isConstantAlphaFactor(dstColor)) {
                constantAlpha = true;
            }
        }
        if (constantAlpha && constantColor) {
            GlCompatLog.warnOnce(
                "blendconstantmixed",
                "blend uses both GL_CONSTANT_COLOR and GL_CONSTANT_ALPHA on enabled color "
                    + "channels; D3D11 has a single constant blend factor, passing glBlendColor "
                    + "unchanged");
        }
        return constantAlpha && !constantColor;
    }

    private static boolean isConstantColorFactor(int gl) {
        return gl == 0x8001 || gl == 0x8002;
    }

    private static boolean isConstantAlphaFactor(int gl) {
        return gl == 0x8003 || gl == 0x8004;
    }

    /** Effective constant blend factor, for regression tests. */
    float[] effectiveBlendFactor(int targetCount) {
        float a = this.blendColorA;
        if (usesConstantAlphaFactorOnly(targetCount)) {
            return new float[] {a, a, a, a};
        }
        return new float[] {
            this.blendColorR, this.blendColorG, this.blendColorB, this.blendColorA
        };
    }

    /** glBlendEquationiARB / glBlendEquationi. */
    public void blendEquationi(int buf, int equation) {
        blendEquationSeparatei(buf, equation, equation);
    }

    /** glBlendEquationSeparateiARB / glBlendEquationSeparatei. */
    public void blendEquationSeparatei(int buf, int color, int alpha) {
        if (buf < 0 || buf >= CompatFramebuffer.MAX_COLOR_ATTACHMENTS) {
            GLError.raise(GLError.INVALID_VALUE);
            return;
        }
        this.indexedBlendEquationSet[buf] = true;
        this.indexedBlendEquationColor[buf] = color;
        this.indexedBlendEquationAlpha[buf] = alpha;
    }

    public void depthFunc(int func) {
        this.depthFuncGL = func;
        mirrorState();
    }

    public void depthMask(boolean mask) {
        this.depthWriteMask = mask;
        mirrorState();
    }

    // ---- stencil state ---------------------------------------------------

    public void clearStencil(int stencil) {
        this.clearStencil = stencil & 0xFF;
    }

    public void stencilFunc(int func, int ref, int mask) {
        this.stencilFuncGL = func;
        this.stencilRefGL = ref & 0xFF;
        this.stencilReadMaskGL = mask & 0xFF;
        pushStencilState();
    }

    public void stencilOp(int sfail, int zfail, int pass) {
        this.stencilFailGL = sfail;
        this.stencilZFailGL = zfail;
        this.stencilPassGL = pass;
        pushStencilState();
    }

    public void stencilMask(int mask) {
        this.stencilWriteMaskGL = mask & 0xFF;
        pushStencilState();
    }

    /** Separate-face stencil entry points share one D3D11 state; back-only calls approximate. */
    public void stencilFuncSeparate(int face, int func, int ref, int mask) {
        if (face == GL_BACK) {
            GlCompatLog.warnOnce(
                "stencil-back",
                "back-face stencil state approximated by the shared front/back state");
        }
        stencilFunc(func, ref, mask);
    }

    public void stencilOpSeparate(int face, int sfail, int zfail, int pass) {
        if (face == GL_BACK) {
            GlCompatLog.warnOnce(
                "stencil-back",
                "back-face stencil state approximated by the shared front/back state");
        }
        stencilOp(sfail, zfail, pass);
    }

    public void stencilMaskSeparate(int face, int mask) {
        if (face == GL_BACK) {
            GlCompatLog.warnOnce(
                "stencil-back",
                "back-face stencil state approximated by the shared front/back state");
        }
        stencilMask(mask);
    }

    private void pushStencilState() {
        long deviceHandle = GlCompatService.nativeDeviceHandle();
        if (deviceHandle == 0L) {
            return;
        }
        Dx11Native.nativeSetStencilState(
            deviceHandle,
            this.stencilEnabled,
            d3dCompareFunc(this.stencilFuncGL),
            this.stencilRefGL,
            this.stencilReadMaskGL,
            this.stencilWriteMaskGL,
            d3dStencilOp(this.stencilFailGL),
            d3dStencilOp(this.stencilZFailGL),
            d3dStencilOp(this.stencilPassGL));
    }

    private static int d3dCompareFunc(int func) {
        return switch (func) {
            case GL_NEVER -> 1;
            case GL_LESS -> 2;
            case GL_EQUAL -> 3;
            case GL_LEQUAL -> 4;
            case GL_GREATER -> 5;
            case GL_NOTEQUAL -> 6;
            case GL_GEQUAL -> 7;
            case GL_ALWAYS -> 8;
            default -> {
                GlCompatLog.warnOnce(
                    "stencilfunc" + func,
                    "GL stencil func 0x{} has no D3D11 equivalent; using ALWAYS",
                    Integer.toHexString(func));
                yield 8;
            }
        };
    }

    private static int d3dStencilOp(int op) {
        return switch (op) {
            case GL_KEEP -> 1;
            case GL_ZERO -> 2;
            case GL_REPLACE -> 3;
            case GL_INCR -> 4;        // INCR_SAT
            case GL_DECR -> 5;        // DECR_SAT
            case GL_INVERT -> 6;
            case GL_INCR_WRAP -> 7;   // INCR
            case GL_DECR_WRAP -> 8;   // DECR
            default -> {
                GlCompatLog.warnOnce(
                    "stencilop" + op,
                    "GL stencil op 0x{} has no D3D11 equivalent; using KEEP",
                    Integer.toHexString(op));
                yield 1;
            }
        };
    }

    public void colorMask(boolean r, boolean g, boolean b, boolean a) {
        this.colorMaskR = r;
        this.colorMaskG = g;
        this.colorMaskB = b;
        this.colorMaskA = a;
        // glColorMask writes the mask of every draw buffer, replacing any
        // per-buffer glColorMaski overrides.
        java.util.Arrays.fill(this.indexedColorMaskSet, false);
        mirrorState();
    }

    /** glColorMaski: per-draw-buffer color write mask. */
    public void colorMaski(int index, boolean r, boolean g, boolean b, boolean a) {
        if (index < 0 || index >= CompatFramebuffer.MAX_COLOR_ATTACHMENTS) {
            GLError.raise(GLError.INVALID_VALUE);
            return;
        }
        this.indexedColorMaskSet[index] = true;
        this.indexedColorMask[index * 4] = r;
        this.indexedColorMask[index * 4 + 1] = g;
        this.indexedColorMask[index * 4 + 2] = b;
        this.indexedColorMask[index * 4 + 3] = a;
    }

    public void cullFace(int mode) {
        this.cullFaceGL = mode;
    }

    public void frontFace(int mode) {
        this.frontFaceGL = mode;
    }

    public void polygonMode(int face, int mode) {
        this.polygonModeGL = mode;
    }

    /** glPolygonOffset; applied to the next pipeline as D3D11 depth bias. */
    public void polygonOffset(float factor, float units) {
        this.polygonOffsetFactor = factor;
        this.polygonOffsetUnits = units;
        mirrorState();
    }

    /**
     * glLogicOp. Vanilla's pipeline only models OR_REVERSE (the XOR-like op
     * used for selection outlines); every other GL logic op degrades to copy.
     */
    public void logicOp(int opcode) {
        this.logicOpGL = opcode;
        if (opcode != 0x1503 && opcode != 0x150B) {  // GL_COPY / GL_OR_REVERSE
            GlCompatLog.warnOnce(
                "logicop" + opcode,
                "GL logic op 0x{} has no vanilla pipeline equivalent; using copy",
                Integer.toHexString(opcode));
        }
        mirrorState();
    }

    public void activeTexture(int unit) {
        this.activeUnit = unit - 0x84C0;  // GL_TEXTURE0
        if (this.activeUnit < 0) {
            this.activeUnit = 0;
        }
        mirrorActiveTexture(this.activeUnit);
    }

    public void bindTexture(int target, int id) {
        int normalized = normalizeTextureTarget(target);
        if (id != 0 && !isTexture(id)) {
            GLError.raise(GLError.INVALID_VALUE);
            mirrorTextureBinding(
                this.activeUnit, normalized, boundTextureId(this.activeUnit, normalized));
            return;
        }
        bindTextureUnit(this.activeUnit, target, id);
    }

    public void bindSampler(int unit, int samplerId) {
        if (samplerId == 0) {
            this.unitSampler.remove(unit);
        } else {
            this.unitSampler.put(unit, samplerId);
        }
    }

    // ---- textures ---------------------------------------------------------

    /**
     * Defines a texture level. Returns false when the format is unsupported
     * (an error is raised; the caller should no-op the upload).
     */
    public boolean texImage2D(
        int target, int level, int internalFormat, int width, int height,
        int border, int format, int type, @Nullable ByteBuffer data) {
        CompatTexture texture = this.texture(boundTextureId(target));
        if (texture == null) {
            return false;
        }
        if (texture.engineOwned) {
            // The engine owns the storage. GL code may still redefine the
            // same-size storage with a different internal format (for
            // example an engine RGBA8 texture attached as an RGBA32UI
            // integer target). Rebuild the native resource in place so the
            // engine texture object, its views and every GL alias/attachment
            // keep observing one storage.
            TextureFormat engineFormat = GLFormatMap.deviceFormat(internalFormat);
            int engineNative = GLFormatMap.nativeFormatOrdinal(internalFormat);
            int engineBytesPerPixel = GLFormatMap.deviceBytesPerPixel(internalFormat);
            boolean sameSize = level == 0 && width == texture.width && height == texture.height;
            boolean formatChanged = engineFormat != null && engineNative >= 0
                && engineBytesPerPixel > 0
                && (engineNative != texture.nativeFormat || engineFormat != texture.format);
            if (sameSize && formatChanged) {
                try {
                    // Replacing the native storage rebuilds every view; close
                    // any open GL pass first so no native pass keeps stale
                    // attachment or binding pointers.
                    closePass();
                    if (GlCompatService.redefineEngineTexture(
                            texture.texture, engineNative, engineBytesPerPixel,
                            width, height, texture.mipLevels)) {
                        texture.format = engineFormat;
                        texture.glInternalFormat = internalFormat;
                        texture.nativeFormat = engineNative;
                        texture.deviceBytesPerPixel = engineBytesPerPixel;
                        texture.defined = true;
                        texture.refreshViews();
                        GlCompatLog.info(
                            "engine texture {} redefined to GL format 0x{} (native {})",
                            texture.id, Integer.toHexString(internalFormat), engineNative);
                        if (data != null) {
                            return texSubImage2D(
                                target, level, 0, 0, width, height, format, type, data);
                        }
                        texture.markLevelDefined(level);
                        return true;
                    }
                } catch (RuntimeException e) {
                    GlCompatLog.warnOnce(
                        "engineredefine" + texture.id,
                        "could not redefine engine texture {} as GL format 0x{}: {}",
                        texture.id, Integer.toHexString(internalFormat), e.toString());
                }
            }
            // A same-format, same-size upload is a content update (GL permits
            // it after a matching glTexImage2D); anything that would resize or
            // destroy the texture is ignored.
            if (data == null) {
                texture.markLevelDefined(level);
                return true;
            }
            if (sameSize) {
                return texSubImage2D(target, level, 0, 0, width, height, format, type, data);
            }
            GlCompatLog.warnOnce(
                "enginetex" + texture.id,
                "glTexImage2D resize of engine texture {} to {}x{} ignored",
                texture.id,
                width,
                height);
            return true;
        }
        TextureFormat deviceFormat = GLFormatMap.deviceFormat(internalFormat);
        int nativeFormat = GLFormatMap.nativeFormatOrdinal(internalFormat);
        int deviceBytesPerPixel = GLFormatMap.deviceBytesPerPixel(internalFormat);
        if (deviceFormat == null || nativeFormat < 0 || deviceBytesPerPixel <= 0) {
            GlCompatLog.warnOnce(
                "texfmt" + internalFormat,
                "texture format 0x{} unsupported; texture left undefined",
                Integer.toHexString(internalFormat));
            GLError.raise(GLError.INVALID_ENUM);
            return false;
        }
        if (GLFormatMap.isPrecisionLoss(internalFormat)) {
            GlCompatLog.warnOnce(
                "texprec" + internalFormat,
                "texture format 0x{} approximated as 8-bit RGBA",
                Integer.toHexString(internalFormat));
        }
        GpuDevice device = device();
        if (device == null) {
            return false;
        }
        int mipLevels = mipChainLevels(Math.max(width, height));
        texture.resetDeviceObjects();
        // GL textures are mutable; the device texture is not, so every
        // redefinition replaces the device object. Full mip chain is always
        // allocated so glGenerateMipmap and mipmapped sampling work.
        texture.texture = GlCompatService.createCompatTexture(
            device,
            (java.util.function.Supplier<String>) () -> "glcompat-tex-" + texture.id,
            GpuTexture.USAGE_TEXTURE_BINDING | GpuTexture.USAGE_RENDER_ATTACHMENT
                | GpuTexture.USAGE_COPY_SRC | GpuTexture.USAGE_COPY_DST,
            deviceFormat,
            nativeFormat,
            deviceBytesPerPixel,
            width,
            height,
            target == GL_TEXTURE_CUBE_MAP || normalizeTextureTarget(target) == GL_TEXTURE_CUBE_MAP
                ? 6 : 1,
            mipLevels);
        texture.format = deviceFormat;
        texture.glInternalFormat = internalFormat;
        texture.nativeFormat = nativeFormat;
        texture.deviceBytesPerPixel = deviceBytesPerPixel;
        texture.width = width;
        texture.height = height;
        texture.mipLevels = mipLevels;
        texture.defined = true;
        texture.cube = normalizeTextureTarget(target) == GL_TEXTURE_CUBE_MAP;
        // GL texture objects are target-agnostic: a name redefined through
        // glTexImage2D after glTexImage3D becomes a 2D texture again.
        texture.is3D = false;
        texture.is1D = false;
        texture.textureTarget = normalizeTextureTarget(target);
        texture.requestedSamples = 1;
        texture.immutable = false;
        texture.depth = 1;
        texture.refreshViews();
        if (data != null) {
            return texSubImage2D(target, level, 0, 0, width, height, format, type, data);
        }
        texture.markLevelDefined(level);
        return true;
    }

    public boolean texSubImage2D(
        int target, int level, int xOffset, int yOffset, int width, int height,
        int format, int type, @Nullable ByteBuffer data) {
        CompatTexture texture = this.texture(boundTextureId(target));
        CommandEncoder encoder = encoder();
        GpuTexture storage = texture == null ? null : texture.gpuTexture();
        if (texture == null || encoder == null || storage == null) {
            return false;
        }
        if (data == null) {
            return true;
        }
        int kind = GLFormatMap.uploadKind(format);
        int bytesPerPixel = GLFormatMap.clientBytesPerPixel(type, kind);
        // GL row layout: row length override, skip pixels, skip rows, alignment.
        int rowLength = this.unpackRowLength > 0 ? this.unpackRowLength : width;
        long srcStride = (long) rowLength * bytesPerPixel;
        int alignment = Math.max(1, this.unpackAlignment);
        long alignedStride = (srcStride + alignment - 1) / alignment * alignment;
        long dataStart = (long) this.unpackSkipRows * alignedStride
            + (long) this.unpackSkipPixels * bytesPerPixel;
        int deviceBpp = texture.deviceBytesPerPixel;
        if (deviceBpp <= 0) {
            deviceBpp = GLFormatMap.deviceBytesPerPixel(texture.format);
        }
        int nativeFormat = texture.nativeFormat >= 0
            ? texture.nativeFormat
            : texture.format.ordinal();
        long deviceStride = (long) width * deviceBpp;
        ByteBuffer deviceBytes = ByteBuffer.allocate((int) (deviceStride * height))
            .order(java.nio.ByteOrder.LITTLE_ENDIAN);
        ByteBuffer source = data.duplicate().order(data.order());
        int sourceLimit = source.limit();
        for (int row = 0; row < height; ++row) {
            int rowStart = (int) Math.min(dataStart + row * alignedStride, sourceLimit);
            source.position(rowStart).limit(Math.min(rowStart + width * bytesPerPixel, sourceLimit));
            GLFormatMap.convertRow(
                source, deviceBytes, width, type, kind, texture.format, nativeFormat);
        }
        deviceBytes.position(0).limit(deviceBytes.capacity());
        // Every device format has its own bytes-per-pixel (1, 2, 4, 8 or 16),
        // so the source row stride must be passed explicitly; deriving it from
        // an RGBA/LUMINANCE component count would shear 16-bit and RG uploads.
        if (!com.xgdt.dx11.dx11.GlCompatService.writeToTextureStrided(
            device(),
            storage,
            deviceBytes,
            (int) deviceStride,
            texture.viewBaseMip + level,
            0,
            xOffset,
            yOffset,
            width,
            height)) {
            return true;
        }
        texture.markLevelDefined(level);
        return true;
    }

    /** Defines (or redefines) a {@code GL_TEXTURE_3D} level as a real volume. */
    public boolean texImage3D(
        int target, int level, int internalFormat, int width, int height, int depth,
        int border, int format, int type, @Nullable ByteBuffer data) {
        CompatTexture texture = this.texture(boundTextureId(target));
        if (texture == null) {
            return false;
        }
        if (texture.engineOwned) {
            if (data == null) {
                return true;
            }
            if (level == 0 && width == texture.width && height == texture.height
                && depth == texture.depth) {
                return texSubImage3D(
                    target, level, 0, 0, 0, width, height, depth, format, type, data);
            }
            GlCompatLog.warnOnce(
                "enginetex3d" + texture.id,
                "glTexImage3D resize of engine texture {} to {}x{}x{} ignored",
                texture.id, width, height, depth);
            return true;
        }
        TextureFormat deviceFormat = GLFormatMap.deviceFormat(internalFormat);
        int nativeFormat = GLFormatMap.nativeFormatOrdinal(internalFormat);
        int deviceBytesPerPixel = GLFormatMap.deviceBytesPerPixel(internalFormat);
        if (deviceFormat == null || nativeFormat < 0 || deviceBytesPerPixel <= 0) {
            GlCompatLog.warnOnce(
                "texfmt" + internalFormat,
                "texture format 0x{} unsupported; texture left undefined",
                Integer.toHexString(internalFormat));
            GLError.raise(GLError.INVALID_ENUM);
            return false;
        }
        GpuDevice device = device();
        if (device == null) {
            return false;
        }
        int normalized = normalizeTextureTarget(target);
        if (normalized != GL_TEXTURE_3D) {
            // glTexImage3D also defines 2D array / cube-map array storage.
            // Those are layer textures, not volumes.
            if (normalized == GL_TEXTURE_CUBE_MAP_ARRAY) {
                GlCompatLog.warnOnce(
                    "cubearraytex",
                    "GL_TEXTURE_CUBE_MAP_ARRAY texImage3D storage approximated as a 2D layer array");
            }
            int mipLevels = mipChainLevels(Math.max(width, Math.max(height, depth)));
            if (!allocateTextureStorage(texture, normalized, mipLevels, internalFormat,
                    width, height, depth, 1, false)) {
                return false;
            }
            if (data != null) {
                return texSubImage3D(
                    target, level, 0, 0, 0, width, height, depth, format, type, data);
            }
            texture.markLevelDefined(level);
            return true;
        }
        int mipLevels = mipChainLevels(Math.max(width, Math.max(height, depth)));
        texture.resetDeviceObjects();
        texture.texture = GlCompatService.createCompatTexture3D(
            device,
            (java.util.function.Supplier<String>) () -> "glcompat-tex3d-" + texture.id,
            GpuTexture.USAGE_TEXTURE_BINDING | GpuTexture.USAGE_COPY_SRC
                | GpuTexture.USAGE_COPY_DST,
            deviceFormat,
            nativeFormat,
            deviceBytesPerPixel,
            width,
            height,
            depth,
            mipLevels);
        texture.format = deviceFormat;
        texture.glInternalFormat = internalFormat;
        texture.nativeFormat = nativeFormat;
        texture.deviceBytesPerPixel = deviceBytesPerPixel;
        texture.width = width;
        texture.height = height;
        texture.depth = depth;
        texture.mipLevels = mipLevels;
        texture.defined = true;
        texture.cube = false;
        texture.is3D = true;
        texture.is1D = false;
        texture.textureTarget = normalized;
        texture.requestedSamples = 1;
        texture.immutable = false;
        texture.refreshViews();
        if (data != null) {
            return texSubImage3D(
                target, level, 0, 0, 0, width, height, depth, format, type, data);
        }
        texture.markLevelDefined(level);
        return true;
    }

    /**
     * Uploads a box of a volume texture. GL lays the client data out as rows,
     * then rows per image ({@code GL_UNPACK_IMAGE_HEIGHT}), then images; the
     * conversion writes a tightly packed device volume.
     */
    public boolean texSubImage3D(
        int target, int level, int xOffset, int yOffset, int zOffset,
        int width, int height, int depth, int format, int type,
        @Nullable ByteBuffer data) {
        CompatTexture texture = this.texture(boundTextureId(target));
        CommandEncoder encoder = encoder();
        GpuTexture storage = texture == null ? null : texture.gpuTexture();
        if (texture == null || encoder == null || storage == null) {
            return false;
        }
        if (data == null) {
            return true;
        }
        if (!texture.is3D) {
            // GL_TEXTURE_2D_ARRAY / 1D array / cube array level uploads use
            // the same layer-addressed 2D write path as DSA uploads.
            return uploadToTexture(texture, level, xOffset, yOffset, zOffset,
                width, height, depth, format, type, data);
        }
        int kind = GLFormatMap.uploadKind(format);
        int bytesPerPixel = GLFormatMap.clientBytesPerPixel(type, kind);
        int rowLength = this.unpackRowLength > 0 ? this.unpackRowLength : width;
        long srcStride = (long) rowLength * bytesPerPixel;
        int alignment = Math.max(1, this.unpackAlignment);
        long alignedStride = (srcStride + alignment - 1) / alignment * alignment;
        int imageHeight = this.unpackImageHeight > 0 ? this.unpackImageHeight : height;
        long imagePitch = (long) imageHeight * alignedStride;
        long dataStart = (long) this.unpackSkipImages * imagePitch
            + (long) this.unpackSkipRows * alignedStride
            + (long) this.unpackSkipPixels * bytesPerPixel;
        int deviceBpp = texture.deviceBytesPerPixel;
        if (deviceBpp <= 0) {
            deviceBpp = GLFormatMap.deviceBytesPerPixel(texture.format);
        }
        int nativeFormat = texture.nativeFormat >= 0
            ? texture.nativeFormat
            : texture.format.ordinal();
        long deviceStride = (long) width * deviceBpp;
        long deviceDepthPitch = deviceStride * height;
        long deviceSize = deviceDepthPitch * depth;
        if (deviceSize <= 0 || deviceSize > Integer.MAX_VALUE) {
            GLError.raise(GLError.INVALID_VALUE);
            return false;
        }
        ByteBuffer deviceBytes = ByteBuffer.allocate((int) deviceSize)
            .order(java.nio.ByteOrder.LITTLE_ENDIAN);
        ByteBuffer source = data.duplicate().order(data.order());
        int sourceLimit = source.limit();
        for (int slice = 0; slice < depth; ++slice) {
            long sliceStart = dataStart + slice * imagePitch;
            for (int row = 0; row < height; ++row) {
                int rowStart = (int) Math.min(
                    sliceStart + (long) row * alignedStride, sourceLimit);
                source.position(rowStart)
                    .limit(Math.min(rowStart + width * bytesPerPixel, sourceLimit));
                GLFormatMap.convertRow(
                    source, deviceBytes, width, type, kind, texture.format, nativeFormat);
            }
        }
        deviceBytes.position(0).limit(deviceBytes.capacity());
        if (!com.xgdt.dx11.dx11.GlCompatService.writeToTexture3DStrided(
            device(),
            storage,
            deviceBytes,
            (int) deviceStride,
            (int) deviceDepthPitch,
            texture.viewBaseMip + level,
            xOffset,
            yOffset,
            zOffset,
            width,
            height,
            depth)) {
            return true;
        }
        texture.markLevelDefined(level);
        return true;
    }

    // ---- generalized texture storage / DSA --------------------------------

    /** Allocates device storage for a texture name and records GL metadata. */
    private boolean allocateTextureStorage(
        CompatTexture texture, int target, int levels, int internalFormat,
        int width, int height, int depth, int samples, boolean immutable) {
        if (texture == null) {
            return false;
        }
        if (texture.engineOwned) {
            GlCompatLog.warnOnce(
                "enginetexstore" + texture.id,
                "storage redefinition of engine texture {} ignored", texture.id);
            return true;
        }
        int normalized = normalizeTextureTarget(target);
        boolean cube = normalized == GL_TEXTURE_CUBE_MAP;
        boolean oneD = normalized == GL_TEXTURE_1D;
        boolean is3D = normalized == GL_TEXTURE_3D;
        boolean multisample = normalized == GL_TEXTURE_2D_MULTISAMPLE
            || normalized == GL_TEXTURE_2D_MULTISAMPLE_ARRAY;
        int w = Math.max(0, width);
        int h = Math.max(1, height);
        int d = targetUsesDepth(normalized) ? Math.max(1, depth) : 1;
        int mipLevels = Math.max(1, levels);
        if (w <= 0 || height < 0 || depth < 0
            || (targetUsesDepth(normalized) && depth <= 0)) {
            GLError.raise(GLError.INVALID_VALUE);
            return false;
        }
        TextureFormat deviceFormat = GLFormatMap.deviceFormat(internalFormat);
        int nativeFormat = GLFormatMap.nativeFormatOrdinal(internalFormat);
        int bytesPerPixel = GLFormatMap.deviceBytesPerPixel(internalFormat);
        if (deviceFormat == null || nativeFormat < 0 || bytesPerPixel <= 0) {
            GlCompatLog.warnOnce(
                "texfmt" + internalFormat,
                "texture format 0x{} unsupported; texture left undefined",
                Integer.toHexString(internalFormat));
            GLError.raise(GLError.INVALID_ENUM);
            return false;
        }
        if (samples > 1) {
            GlCompatLog.warnOnce(
                "texms" + samples,
                "multisample texture with {} samples requested; storing one sample",
                samples);
        }
        GpuDevice device = device();
        if (device == null) {
            return false;
        }
        texture.resetDeviceObjects();
        GpuTexture created;
        if (is3D) {
            created = GlCompatService.createCompatTexture3D(
                device,
                (java.util.function.Supplier<String>) () -> "glcompat-tex3d-" + texture.id,
                GpuTexture.USAGE_TEXTURE_BINDING | GpuTexture.USAGE_COPY_SRC
                    | GpuTexture.USAGE_COPY_DST,
                deviceFormat,
                nativeFormat,
                bytesPerPixel,
                w, h, d, mipLevels);
        } else {
            created = GlCompatService.createCompatTexture(
                device,
                (java.util.function.Supplier<String>) () -> "glcompat-tex-" + texture.id,
                GpuTexture.USAGE_TEXTURE_BINDING | GpuTexture.USAGE_RENDER_ATTACHMENT
                    | GpuTexture.USAGE_COPY_SRC | GpuTexture.USAGE_COPY_DST,
                deviceFormat,
                nativeFormat,
                bytesPerPixel,
                w, h, cube ? 6 : d, mipLevels);
        }
        if (created == null) {
            GLError.raise(GLError.OUT_OF_MEMORY);
            return false;
        }
        texture.texture = created;
        texture.format = deviceFormat;
        texture.glInternalFormat = internalFormat;
        texture.nativeFormat = nativeFormat;
        texture.deviceBytesPerPixel = bytesPerPixel;
        texture.width = w;
        texture.height = h;
        texture.depth = d;
        texture.mipLevels = mipLevels;
        texture.defined = true;
        texture.cube = cube;
        texture.is3D = is3D;
        texture.is1D = oneD;
        texture.textureTarget = normalized;
        texture.requestedSamples = Math.max(1, samples);
        texture.immutable = immutable;
        texture.highestDefinedLevel = -1;
        texture.refreshViews();
        return true;
    }

    public boolean texImage1D(
        int target, int level, int internalFormat, int width, int border,
        int format, int type, @Nullable ByteBuffer data) {
        CompatTexture texture = this.texture(boundTextureId(target));
        if (texture == null) {
            return false;
        }
        if (level == 0 || !texture.defined || !texture.is1D) {
            if (!allocateTextureStorage(texture, GL_TEXTURE_1D,
                    mipChainLevels(Math.max(1, width)), internalFormat,
                    width, 1, 1, 1, false)) {
                return false;
            }
        }
        if (data != null) {
            texSubImage2D(target, level, 0, 0, width, 1, format, type, data);
        } else {
            texture.markLevelDefined(level);
        }
        return true;
    }

    public boolean texSubImage1D(
        int target, int level, int xOffset, int width,
        int format, int type, @Nullable ByteBuffer data) {
        return texSubImage2D(target, level, xOffset, 0, width, 1, format, type, data);
    }

    public boolean texImage2DMultisample(
        int target, int samples, int internalFormat, int width, int height,
        boolean fixedSampleLocations) {
        if (normalizeTextureTarget(target) != GL_TEXTURE_2D_MULTISAMPLE) {
            GLError.raise(GLError.INVALID_ENUM);
            return false;
        }
        CompatTexture texture = this.texture(boundTextureId(target));
        if (texture == null) {
            return false;
        }
        return allocateTextureStorage(texture, GL_TEXTURE_2D_MULTISAMPLE, 1,
            internalFormat, width, height, 1, samples, false);
    }

    public boolean texImage3DMultisample(
        int target, int samples, int internalFormat, int width, int height, int depth,
        boolean fixedSampleLocations) {
        if (normalizeTextureTarget(target) != GL_TEXTURE_2D_MULTISAMPLE_ARRAY) {
            GLError.raise(GLError.INVALID_ENUM);
            return false;
        }
        CompatTexture texture = this.texture(boundTextureId(target));
        if (texture == null) {
            return false;
        }
        return allocateTextureStorage(texture, GL_TEXTURE_2D_MULTISAMPLE_ARRAY, 1,
            internalFormat, width, height, depth, samples, false);
    }

    public boolean texStorage(
        int target, int levels, int internalFormat, int width, int height, int depth,
        int samples, boolean fixedSampleLocations) {
        CompatTexture texture = this.texture(boundTextureId(target));
        if (texture == null) {
            return false;
        }
        if (texture.defined) {
            GLError.raise(GLError.INVALID_OPERATION);
            return false;
        }
        int normalized = normalizeTextureTarget(target);
        return allocateTextureStorage(texture, normalized, levels, internalFormat,
            width, height, depth, samples, true);
    }

    public boolean texStorage1D(int target, int levels, int internalFormat, int width) {
        return texStorage(target, levels, internalFormat, width, 1, 1, 1, false);
    }

    public boolean texStorage2D(int target, int levels, int internalFormat, int width, int height) {
        return texStorage(target, levels, internalFormat, width, height, 1, 1, false);
    }

    public boolean texStorage3D(
        int target, int levels, int internalFormat, int width, int height, int depth) {
        return texStorage(target, levels, internalFormat, width, height, depth, 1, false);
    }

    public boolean texStorage2DMultisample(
        int target, int samples, int internalFormat, int width, int height,
        boolean fixedSampleLocations) {
        if (normalizeTextureTarget(target) != GL_TEXTURE_2D_MULTISAMPLE) {
            GLError.raise(GLError.INVALID_ENUM);
            return false;
        }
        return texStorage(target, 1, internalFormat, width, height, 1, samples,
            fixedSampleLocations);
    }

    public boolean texStorage3DMultisample(
        int target, int samples, int internalFormat, int width, int height, int depth,
        boolean fixedSampleLocations) {
        if (normalizeTextureTarget(target) != GL_TEXTURE_2D_MULTISAMPLE_ARRAY) {
            GLError.raise(GLError.INVALID_ENUM);
            return false;
        }
        return texStorage(target, 1, internalFormat, width, height, depth, samples,
            fixedSampleLocations);
    }

    /** Direct-state-access texture storage operations, independent of bindings. */
    public boolean textureStorageNamed(
        int textureId, int target, int levels, int internalFormat,
        int width, int height, int depth, int samples, boolean immutable) {
        CompatTexture texture = resolveTexture(textureId);
        if (texture == null) {
            GLError.raise(GLError.INVALID_VALUE);
            return false;
        }
        if (immutable && texture.defined) {
            GLError.raise(GLError.INVALID_OPERATION);
            return false;
        }
        int normalized = normalizeTextureTarget(target);
        return allocateTextureStorage(texture, normalized, levels, internalFormat,
            width, height, depth, samples, immutable);
    }

    public boolean textureSubImageNamed(
        int textureId, int target, int level, int xOffset, int yOffset, int zOffset,
        int width, int height, int depth, int format, int type,
        @Nullable ByteBuffer data) {
        CompatTexture texture = resolveTexture(textureId);
        if (texture == null) {
            GLError.raise(GLError.INVALID_VALUE);
            return false;
        }
        int previous = boundTextureId(target);
        if (!texture.isView() && texture.viewRoot == null) {
            // Direct upload paths read the storage from the texture record, so
            // route through temporary unit bindings for compatibility.
            Map<Integer, Integer> bindings = this.unitTextureBindings
                .computeIfAbsent(this.activeUnit, key -> new HashMap<>());
            bindings.put(normalizeTextureTarget(target), textureId);
            try {
                if (depth > 1 || target == GL_TEXTURE_3D) {
                    return texSubImage3D(target, level, xOffset, yOffset, zOffset,
                        width, height, depth, format, type, data);
                }
                if (target == GL_TEXTURE_1D) {
                    return texSubImage1D(target, level, xOffset, width, format, type, data);
                }
                return texSubImage2D(target, level, xOffset, yOffset,
                    width, height, format, type, data);
            } finally {
                if (previous == 0) {
                    bindings.remove(normalizeTextureTarget(target));
                } else {
                    bindings.put(normalizeTextureTarget(target), previous);
                }
            }
        }
        return uploadToTexture(texture, level, xOffset, yOffset, zOffset,
            width, height, depth, format, type, data);
    }

    /** Direct upload into an explicit texture record (used for DSA/views). */
    private boolean uploadToTexture(
        CompatTexture texture, int level, int xOffset, int yOffset, int zOffset,
        int width, int height, int depth, int format, int type,
        @Nullable ByteBuffer data) {
        GpuTexture storage = texture.gpuTexture();
        CommandEncoder encoder = encoder();
        if (storage == null || encoder == null) {
            return false;
        }
        if (data == null) {
            return true;
        }
        int kind = GLFormatMap.uploadKind(format);
        int bytesPerPixel = GLFormatMap.clientBytesPerPixel(type, kind);
        int deviceBpp = texture.deviceBytesPerPixel > 0
            ? texture.deviceBytesPerPixel : GLFormatMap.deviceBytesPerPixel(texture.format);
        int nativeFormat = texture.nativeFormat >= 0
            ? texture.nativeFormat : texture.format.ordinal();
        int rowLength = this.unpackRowLength > 0 ? this.unpackRowLength : width;
        long srcStride = (long) rowLength * bytesPerPixel;
        int alignment = Math.max(1, this.unpackAlignment);
        long alignedStride = (srcStride + alignment - 1) / alignment * alignment;
        int imageHeight = depth > 1
            ? (this.unpackImageHeight > 0 ? this.unpackImageHeight : height) : height;
        long imagePitch = (long) imageHeight * alignedStride;
        long dataStart = depth > 1
            ? (long) this.unpackSkipImages * imagePitch
                + (long) this.unpackSkipRows * alignedStride
                + (long) this.unpackSkipPixels * bytesPerPixel
            : (long) this.unpackSkipRows * alignedStride
                + (long) this.unpackSkipPixels * bytesPerPixel;
        long deviceStride = (long) width * deviceBpp;
        long sliceBytes = deviceStride * height;
        long total = sliceBytes * Math.max(1, depth);
        if (total <= 0 || total > Integer.MAX_VALUE) {
            GLError.raise(GLError.INVALID_VALUE);
            return false;
        }
        ByteBuffer deviceBytes = ByteBuffer.allocate((int) total)
            .order(java.nio.ByteOrder.LITTLE_ENDIAN);
        ByteBuffer source = data.duplicate().order(data.order());
        int sourceLimit = source.limit();
        for (int slice = 0; slice < Math.max(1, depth); ++slice) {
            long sliceStart = dataStart + slice * imagePitch;
            for (int row = 0; row < height; ++row) {
                int rowStart = (int) Math.min(
                    sliceStart + (long) row * alignedStride, sourceLimit);
                source.position(rowStart)
                    .limit(Math.min(rowStart + width * bytesPerPixel, sourceLimit));
                GLFormatMap.convertRow(
                    source, deviceBytes, width, type, kind, texture.format, nativeFormat);
            }
        }
        deviceBytes.position(0).limit(deviceBytes.capacity());
        int absoluteLevel = texture.viewBaseMip + level;
        int storageLayerCount = texture.cube ? 6 : Math.max(1, texture.depth);
        if (texture.is3D) {
            if (!GlCompatService.writeToTexture3DStrided(device(), storage, deviceBytes,
                    (int) deviceStride, (int) sliceBytes, absoluteLevel,
                    xOffset, yOffset, zOffset, width, height, depth)) {
                return false;
            }
        } else if (storageLayerCount > 1) {
            for (int slice = 0; slice < Math.max(1, depth); ++slice) {
                int sliceOffset = (int) (slice * sliceBytes);
                ByteBuffer sliceData = deviceBytes.duplicate();
                sliceData.position(sliceOffset);
                sliceData.limit(sliceOffset + (int) sliceBytes);
                if (!GlCompatService.writeToTextureStrided(device(), storage, sliceData,
                        (int) deviceStride, absoluteLevel, zOffset + slice,
                        xOffset, yOffset, width, height)) {
                    return false;
                }
            }
        } else if (!GlCompatService.writeToTextureStrided(device(), storage, deviceBytes,
                (int) deviceStride, absoluteLevel, 0, xOffset, yOffset, width, height)) {
            return false;
        }
        texture.markLevelDefined(level);
        return true;
    }

    public void textureSubImage2DNamed(
        int textureId, int level, int xOffset, int yOffset, int width, int height,
        int format, int type, @Nullable ByteBuffer data) {
        textureSubImageNamed(textureId, GL_TEXTURE_2D, level, xOffset, yOffset, 0,
            width, height, 1, format, type, data);
    }

    /**
     * glTextureView: creates a shared-storage view of an existing texture.
     * Layer ranges are not expressible in the compat view path and are
     * reported honestly when requested.
     */
    public void textureView(
        int textureId, int target, int origTextureId, int internalFormat,
        int minLevel, int numLevels, int minLayer, int numLayers) {
        if (textureId == 0 || textureId == origTextureId) {
            GLError.raise(GLError.INVALID_VALUE);
            return;
        }
        CompatTexture root = resolveTexture(origTextureId);
        if (root == null) {
            GLError.raise(GLError.INVALID_VALUE);
            return;
        }
        if (root.isView()) {
            minLevel += root.viewBaseMip;
            root = root.viewRoot;
        }
        if (root == null) {
            GLError.raise(GLError.INVALID_VALUE);
            return;
        }
        int normalizedTarget = normalizeTextureTarget(target);
        if (!isTextureTarget(normalizedTarget)) {
            GLError.raise(GLError.INVALID_ENUM);
            return;
        }
        GpuTexture storage = root.gpuTexture();
        if (!root.defined || storage == null) {
            GLError.raise(GLError.INVALID_OPERATION);
            return;
        }
        int rootLevels = Math.max(1, Math.min(root.mipLevels, storage.getMipLevels()));
        if (minLevel < 0 || minLevel >= rootLevels || numLevels < 0
            || (numLevels > 0 && minLevel + numLevels > rootLevels)) {
            GLError.raise(GLError.INVALID_VALUE);
            return;
        }
        int rootTarget = storageTarget(root);
        if (normalizedTarget != rootTarget) {
            GlCompatLog.warnOnce(
                "texviewtarget" + normalizedTarget + ':' + rootTarget,
                "glTextureView target 0x{} differs from source target 0x{}; metadata kept",
                Integer.toHexString(normalizedTarget), Integer.toHexString(rootTarget));
        }
        int fullLayers = storageLayers(root, rootTarget);
        if (minLayer < 0 || numLayers < 0 || minLayer >= fullLayers
            || (numLayers > 0 && minLayer + numLayers > fullLayers)) {
            GLError.raise(GLError.INVALID_VALUE);
            return;
        }
        int rootInternal = textureInternalFormat(root);
        if (!GLFormatMap.viewCompatible(rootInternal, internalFormat)) {
            GlCompatLog.warnOnce(
                "texviewfmt" + rootInternal + ':' + internalFormat,
                "glTextureView format 0x{} is not view-compatible with source 0x{}",
                Integer.toHexString(internalFormat), Integer.toHexString(rootInternal));
            GLError.raise(GLError.INVALID_OPERATION);
            return;
        }
        TextureFormat viewFormat = GLFormatMap.deviceFormat(internalFormat);
        int viewNative = GLFormatMap.nativeFormatOrdinal(internalFormat);
        if (viewFormat == null || viewNative < 0) {
            GLError.raise(GLError.INVALID_OPERATION);
            return;
        }
        int requestedLayers = numLayers > 0 ? numLayers : fullLayers - minLayer;
        if (minLayer != 0 || requestedLayers != fullLayers) {
            GlCompatLog.warnOnce(
                "texviewlayer" + minLayer + ':' + requestedLayers,
                "glTextureView layer range [{}, {}) approximated as full texture",
                minLayer, minLayer + requestedLayers);
        }
        // Every validation that can fail has run; from here on the existing
        // name may be replaced without leaking or corrupting the source.
        CompatTexture old = this.textures.remove(textureId);
        if (old != null) {
            detachFramebuffers(old);
            old.release();
        }
        CompatTexture view = new CompatTexture(textureId);
        int levels = numLevels > 0 ? numLevels : Math.max(1, rootLevels - minLevel);
        view.viewRoot = root;
        view.viewBaseMip = minLevel;
        view.texture = root.texture;
        view.defined = true;
        view.format = viewFormat;
        view.glInternalFormat = internalFormat;
        view.nativeFormat = viewNative;
        view.deviceBytesPerPixel = GLFormatMap.deviceBytesPerPixel(internalFormat);
        view.width = root.width;
        view.height = root.height;
        view.depth = root.depth;
        view.mipLevels = levels;
        view.cube = root.cube;
        view.is3D = root.is3D;
        view.is1D = root.is1D;
        view.textureTarget = rootTarget;
        view.requestedSamples = root.requestedSamples;
        view.immutable = root.immutable;
        view.highestDefinedLevel = root.highestDefinedLevel >= 0
            ? Math.max(-1, root.highestDefinedLevel - minLevel) : -1;
        root.attachView(view);
        this.textures.put(textureId, view);
    }

    /** True for GL targets that name texture storage accepted by glBindTexture. */
    private static boolean isTextureTarget(int normalized) {
        return switch (normalized) {
            case GL_TEXTURE_1D, GL_TEXTURE_2D, GL_TEXTURE_3D, GL_TEXTURE_1D_ARRAY,
                GL_TEXTURE_2D_ARRAY, GL_TEXTURE_RECTANGLE, GL_TEXTURE_CUBE_MAP,
                GL_TEXTURE_CUBE_MAP_ARRAY, GL_TEXTURE_2D_MULTISAMPLE,
                GL_TEXTURE_2D_MULTISAMPLE_ARRAY, GL_TEXTURE_BUFFER -> true;
            default -> false;
        };
    }

    /** Storage target inferred from explicit metadata, or legacy flags. */
    private static int storageTarget(CompatTexture texture) {
        if (texture.textureTarget != 0) {
            return normalizeTextureTarget(texture.textureTarget);
        }
        if (texture.is3D) {
            return GL_TEXTURE_3D;
        }
        if (texture.cube) {
            return GL_TEXTURE_CUBE_MAP;
        }
        if (texture.is1D) {
            return GL_TEXTURE_1D;
        }
        return GL_TEXTURE_2D;
    }

    /** Number of depth slices or array layers in the base level. */
    private static int storageLayers(CompatTexture texture, int normalizedTarget) {
        if (normalizedTarget == GL_TEXTURE_CUBE_MAP || texture.cube) {
            return 6;
        }
        if (normalizedTarget == GL_TEXTURE_3D
            || normalizedTarget == GL_TEXTURE_1D_ARRAY
            || normalizedTarget == GL_TEXTURE_2D_ARRAY
            || normalizedTarget == GL_TEXTURE_CUBE_MAP_ARRAY
            || normalizedTarget == GL_TEXTURE_2D_MULTISAMPLE_ARRAY) {
            return Math.max(1, texture.depth);
        }
        return 1;
    }

    /** Internal format reported for a texture, with an honest inferred fallback. */
    private static int textureInternalFormat(CompatTexture texture) {
        if (texture.glInternalFormat != 0) {
            return texture.glInternalFormat;
        }
        int nativeFormat = texture.nativeFormat >= 0
            ? texture.nativeFormat
            : texture.format.ordinal();
        int inferred = GLFormatMap.glInternalFormat(nativeFormat);
        return inferred != 0 ? inferred : texture.format.ordinal();
    }

    public void clearTexImage(
        int textureId, int level, int format, int type, @Nullable ByteBuffer data) {
        CompatTexture texture = resolveTexture(textureId);
        if (texture == null) {
            GLError.raise(GLError.INVALID_VALUE);
            return;
        }
        if (level < 0 || level >= Math.max(1, texture.mipLevels)) {
            GLError.raise(GLError.INVALID_VALUE);
            return;
        }
        int absolute = absoluteMipLevel(texture, level);
        int w = Math.max(1, mipDimension(texture.width, absolute));
        int h = Math.max(1, mipDimension(texture.height, absolute));
        int layers;
        if (texture.is3D) {
            layers = Math.max(1, mipDimension(texture.depth, absolute));
        } else {
            layers = storageLayers(texture, normalizeTextureTarget(storageTarget(texture)));
        }
        clearTexSubImage(textureId, level, 0, 0, 0, w, h, layers, format, type, data);
    }

    /** glClearTexImage / glClearTexSubImage. */
    public void clearTexSubImage(
        int textureId, int level, int xOffset, int yOffset, int zOffset,
        int width, int height, int depth, int format, int type,
        @Nullable ByteBuffer data) {
        CompatTexture texture = resolveTexture(textureId);
        if (texture == null) {
            GLError.raise(GLError.INVALID_VALUE);
            return;
        }
        GpuTexture storage = texture.gpuTexture();
        if (!texture.defined || storage == null || storage.isClosed()) {
            GLError.raise(GLError.INVALID_OPERATION);
            return;
        }
        if (level < 0 || level >= Math.max(1, texture.mipLevels)) {
            GLError.raise(GLError.INVALID_VALUE);
            return;
        }
        if (xOffset < 0 || yOffset < 0 || zOffset < 0
            || width < 0 || height < 0 || depth < 0) {
            GLError.raise(GLError.INVALID_VALUE);
            return;
        }
        int absolute = absoluteMipLevel(texture, level);
        int mipWidth = Math.max(1, mipDimension(texture.width, absolute));
        int mipHeight = Math.max(1, mipDimension(texture.height, absolute));
        int layers = texture.is3D
            ? Math.max(1, mipDimension(texture.depth, absolute))
            : storageLayers(texture, normalizeTextureTarget(storageTarget(texture)));
        if (xOffset > mipWidth || yOffset > mipHeight || zOffset > layers
            || width > mipWidth - xOffset || height > mipHeight - yOffset
            || depth > layers - zOffset) {
            GLError.raise(GLError.INVALID_VALUE);
            return;
        }
        if (width == 0 || height == 0 || depth == 0) {
            return;
        }
        int kind = GLFormatMap.uploadKind(format);
        int bpp = GLFormatMap.clientBytesPerPixel(type, kind);
        if (bpp <= 0) {
            GLError.raise(GLError.INVALID_VALUE);
            return;
        }
        long pixelCount = (long) width * height * depth;
        long total = pixelCount * bpp;
        if (total <= 0 || total > Integer.MAX_VALUE) {
            GLError.raise(GLError.INVALID_VALUE);
            return;
        }
        byte[] pixel = null;
        if (data != null) {
            if (data.remaining() < bpp) {
                GLError.raise(GLError.INVALID_VALUE);
                return;
            }
            pixel = new byte[bpp];
            ByteBuffer value = data.duplicate();
            value.get(pixel);
        }
        ByteBuffer source = ByteBuffer.allocate((int) total);
        if (pixel != null) {
            for (long i = 0; i < pixelCount; ++i) {
                source.put(pixel);
            }
        }
        source.position(0).limit((int) total);
        uploadToTexture(texture, level, xOffset, yOffset, zOffset,
            width, height, depth, format, type, source);
    }

    public void copyImageSubData(
        int srcName, int srcTarget, int srcLevel, int srcX, int srcY, int srcZ,
        int dstName, int dstTarget, int dstLevel, int dstX, int dstY, int dstZ,
        int width, int height, int depth) {
        CompatTexture src = resolveTexture(srcName);
        CompatTexture dst = resolveTexture(dstName);
        if (src == null || dst == null) {
            GLError.raise(GLError.INVALID_VALUE);
            return;
        }
        GpuTexture srcStorage = src.gpuTexture();
        GpuTexture dstStorage = dst.gpuTexture();
        if (!src.defined || !dst.defined || srcStorage == null || dstStorage == null
            || srcStorage.isClosed() || dstStorage.isClosed()) {
            GLError.raise(GLError.INVALID_OPERATION);
            return;
        }
        if (srcLevel < 0 || srcLevel >= Math.max(1, src.mipLevels)
            || dstLevel < 0 || dstLevel >= Math.max(1, dst.mipLevels)) {
            GLError.raise(GLError.INVALID_VALUE);
            return;
        }
        if (srcX < 0 || srcY < 0 || srcZ < 0
            || dstX < 0 || dstY < 0 || dstZ < 0
            || width < 0 || height < 0 || depth < 0) {
            GLError.raise(GLError.INVALID_VALUE);
            return;
        }
        int srcAbsoluteMip = absoluteMipLevel(src, srcLevel);
        int dstAbsoluteMip = absoluteMipLevel(dst, dstLevel);
        int srcMipW = Math.max(1, mipDimension(src.width, srcAbsoluteMip));
        int srcMipH = Math.max(1, mipDimension(src.height, srcAbsoluteMip));
        int dstMipW = Math.max(1, mipDimension(dst.width, dstAbsoluteMip));
        int dstMipH = Math.max(1, mipDimension(dst.height, dstAbsoluteMip));
        int srcLayers = src.is3D
            ? Math.max(1, mipDimension(src.depth, srcAbsoluteMip))
            : storageLayers(src, normalizeTextureTarget(storageTarget(src)));
        int dstLayers = dst.is3D
            ? Math.max(1, mipDimension(dst.depth, dstAbsoluteMip))
            : storageLayers(dst, normalizeTextureTarget(storageTarget(dst)));
        if (srcX > srcMipW || srcY > srcMipH || srcZ > srcLayers
            || width > srcMipW - srcX || height > srcMipH - srcY
            || depth > srcLayers - srcZ
            || dstX > dstMipW || dstY > dstMipH || dstZ > dstLayers
            || width > dstMipW - dstX || height > dstMipH - dstY
            || depth > dstLayers - dstZ) {
            GLError.raise(GLError.INVALID_VALUE);
            return;
        }
        if (width == 0 || height == 0 || depth == 0) {
            return;
        }
        int srcNative = GLFormatMap.nativeFormatOrdinal(srcStorage);
        int dstNative = GLFormatMap.nativeFormatOrdinal(dstStorage);
        boolean srcDepth = src.hasDepth() || srcStorage.getFormat() == TextureFormat.DEPTH32;
        boolean dstDepth = dst.hasDepth() || dstStorage.getFormat() == TextureFormat.DEPTH32;
        if (srcNative != dstNative || srcDepth != dstDepth) {
            GlCompatLog.warnOnce(
                "copyimagefmt" + srcNative + ':' + dstNative + ':' + srcDepth + ':' + dstDepth,
                "glCopyImageSubData native format mismatch ({} vs {}); skipped",
                srcNative, dstNative);
            GLError.raise(GLError.INVALID_OPERATION);
            return;
        }
        if (src.is3D || dst.is3D || depth > 1 || srcZ != 0 || dstZ != 0
            || srcAbsoluteMip != dstAbsoluteMip) {
            GlCompatLog.warnOnce(
                "copyimagevariant" + (src.is3D || dst.is3D) + ':' + (depth > 1)
                    + ':' + (srcZ != 0 || dstZ != 0) + ':' + (srcAbsoluteMip != dstAbsoluteMip),
                "glCopyImageSubData 3D/layered/mip-mapped layout is not supported by the native copy path; skipped");
            return;
        }
        CommandEncoder encoder = encoder();
        if (encoder == null) {
            return;
        }
        closePass();
        encoder.copyTextureToTexture(srcStorage, dstStorage, srcAbsoluteMip,
            srcX, srcY, dstX, dstY, width, height);
    }

    /** glGetTexLevelParameteri / glGetTextureLevelParameteri. */
    public int getTextureLevelParameteri(int textureId, int level, int pname) {
        CompatTexture texture = resolveTexture(textureId);
        if (texture == null) {
            GLError.raise(GLError.INVALID_VALUE);
            return 0;
        }
        if (level < 0 || level >= Math.max(1, texture.mipLevels)) {
            GLError.raise(GLError.INVALID_VALUE);
            return 0;
        }
        int absolute = absoluteMipLevel(texture, level);
        int width = texture.width <= 0 ? 0 : Math.max(1, mipDimension(texture.width, absolute));
        int height = texture.height <= 0 ? 0 : Math.max(1, mipDimension(texture.height, absolute));
        int depth;
        if (texture.is3D) {
            depth = texture.depth <= 0 ? 0 : Math.max(1, mipDimension(texture.depth, absolute));
        } else {
            depth = Math.max(1, texture.depth);
        }
        int internal = textureInternalFormat(texture);
        int[] sizes = textureLevelSizes(texture);
        return switch (pname) {
            case 0x1000 -> width;                                  // GL_TEXTURE_WIDTH
            case 0x1001 -> height;                                 // GL_TEXTURE_HEIGHT
            case 0x8071 -> depth;                                  // GL_TEXTURE_DEPTH
            case 0x1003 -> internal;                               // TEXTURE_INTERNAL_FORMAT
            case 0x9106 -> texture.requestedSamples;               // TEXTURE_SAMPLES
            case 0x9107 -> 1;                                      // TEXTURE_FIXED_SAMPLE_LOCATIONS
            case 0x86A0 -> 0;                                      // TEXTURE_COMPRESSED_IMAGE_SIZE
            case 0x86A1 -> 0;                                      // TEXTURE_COMPRESSED
            case 0x8C3F -> 0;                                      // TEXTURE_SHARED_SIZE
            case 0x912F -> texture.immutable ? 1 : 0;              // TEXTURE_IMMUTABLE_FORMAT
            case 0x82DF -> texture.immutable ? texture.mipLevels : 0; // IMMUTABLE_LEVELS
            case 0x82DB -> texture.viewBaseMip;                    // VIEW_MIN_LEVEL
            case 0x82DC -> texture.isView() ? texture.mipLevels : 0; // VIEW_NUM_LEVELS
            case 0x82DD -> 0;                                      // VIEW_MIN_LAYER
            case 0x82DE -> storageLayers(texture, storageTarget(texture)); // VIEW_NUM_LAYERS
            case 0x805C -> sizes[0];                               // RED_SIZE
            case 0x805D -> sizes[1];                               // GREEN_SIZE
            case 0x805E -> sizes[2];                               // BLUE_SIZE
            case 0x805F -> sizes[3];                               // ALPHA_SIZE
            case 0x8060, 0x8061 -> sizes[0];                       // LUMINANCE/INTENSITY_SIZE
            case 0x884A -> sizes[4];                               // DEPTH_SIZE
            case 0x88F1, 0x8D57 -> sizes[5];                       // STENCIL_SIZE
            case 0x8C13, 0x8C16 -> 0x1401;                         // ALPHA_TYPE / DEPTH_TYPE
            case 0x8D50 -> sizes[0];
            case 0x8D51 -> sizes[1];
            case 0x8D52 -> sizes[2];
            case 0x8D53 -> sizes[3];
            case 0x8D54 -> sizes[4];
            case 0x8D55 -> sizes[5];
            case 0x80E4 -> internal;                               // legacy TEXTURE_IMAGE_FORMAT
            case 0x80E5 -> 0x1401;                                 // legacy TEXTURE_IMAGE_TYPE
            default -> {
                GLError.raise(GLError.INVALID_ENUM);
                yield 0;
            }
        };
    }

    /** Per-channel and depth/stencil sizes for glGetTexLevelParameteri. */
    private static int[] textureLevelSizes(CompatTexture texture) {
        int internal = textureInternalFormat(texture);
        int nativeFormat = texture.nativeFormat >= 0
            ? texture.nativeFormat
            : texture.format.ordinal();
        if (internal == GLFormatMap.GL_DEPTH24_STENCIL8
            || internal == GLFormatMap.GL_DEPTH_STENCIL
            || nativeFormat == GLFormatMap.NATIVE_DEPTH24S8) {
            return new int[] {0, 0, 0, 0, 24, 8};
        }
        if (internal == GLFormatMap.GL_DEPTH_COMPONENT16) {
            return new int[] {0, 0, 0, 0, 16, 0};
        }
        if (internal == GLFormatMap.GL_DEPTH_COMPONENT24) {
            return new int[] {0, 0, 0, 0, 24, 0};
        }
        if (internal == GLFormatMap.GL_DEPTH_COMPONENT32
            || internal == GLFormatMap.GL_DEPTH_COMPONENT32F
            || nativeFormat == GLFormatMap.NATIVE_DEPTH32) {
            return new int[] {0, 0, 0, 0, 32, 0};
        }
        if (internal == GLFormatMap.GL_DEPTH_COMPONENT) {
            return new int[] {0, 0, 0, 0, 24, 0};
        }
        int r = GLFormatMap.channelBits(nativeFormat, 0);
        int g = GLFormatMap.channelBits(nativeFormat, 1);
        int b = GLFormatMap.channelBits(nativeFormat, 2);
        int a = GLFormatMap.channelBits(nativeFormat, 3);
        if (r == 0 && g == 0 && b == 0 && a == 0) {
            int[] fallback = attachmentSizes(internal, texture.hasDepth());
            return new int[] {fallback[0], fallback[1], fallback[2], fallback[3],
                fallback[4], fallback[5]};
        }
        return switch (GLFormatMap.uploadKind(internal)) {
            case GLFormatMap.KIND_RGB, GLFormatMap.KIND_BGR -> new int[] {r, g, b, 0, 0, 0};
            case GLFormatMap.KIND_RG, GLFormatMap.KIND_LUMINANCE_ALPHA ->
                new int[] {r, g, 0, 0, 0, 0};
            case GLFormatMap.KIND_RED, GLFormatMap.KIND_LUMINANCE ->
                new int[] {r, 0, 0, 0, 0, 0};
            default -> new int[] {r, g, b, a, 0, 0};
        };
    }

    public int getTexImageFormat(int textureId, int level) {
        CompatTexture texture = resolveTexture(textureId);
        return texture == null ? 0 : textureInternalFormat(texture);
    }

    /**
     * Bytes a packed texture readback writes for the current GL pack state,
     * including skip and stride padding. Mirrors the layout validated by
     * {@link #readTextureRegion}.
     */
    public long packedImageSize(int width, int height, int depth, int format, int type) {
        if (width <= 0 || height <= 0 || depth <= 0) {
            return 0L;
        }
        int kind = GLFormatMap.uploadKind(format);
        int bpp = GLFormatMap.clientBytesPerPixel(type, kind);
        int rowLength = this.packRowLength > 0 ? this.packRowLength : width;
        int alignment = Math.max(1, this.packAlignment);
        long rowStride = ((long) rowLength * bpp + alignment - 1) / alignment * alignment;
        int imageHeight = this.packImageHeight > 0 ? this.packImageHeight : height;
        long sliceStride = (long) imageHeight * rowStride;
        return (long) this.packSkipImages * sliceStride
            + (long) this.packSkipRows * rowStride
            + (long) this.packSkipPixels * bpp
            + (long) (height - 1) * rowStride
            + (long) width * bpp
            + (long) (depth - 1) * sliceStride;
    }

    /**
     * Reads a texture level into a client ByteBuffer (glGetTextureImage /
     * glGetTexImage) using the current GL pack state.
     */
    public boolean getTextureImage(
        int textureId, int level, int format, int type, ByteBuffer destination) {
        CompatTexture texture = resolveTexture(textureId);
        if (texture == null) {
            GLError.raise(GLError.INVALID_VALUE);
            return false;
        }
        GpuTexture storage = texture.gpuTexture();
        if (storage == null || !texture.defined) {
            GLError.raise(GLError.INVALID_OPERATION);
            return false;
        }
        if (level < 0 || level >= Math.max(1, texture.mipLevels)) {
            GLError.raise(GLError.INVALID_VALUE);
            return false;
        }
        int absolute = absoluteMipLevel(texture, level);
        int w = Math.max(1, mipDimension(texture.width, absolute));
        int h = Math.max(1, mipDimension(texture.height, absolute));
        int layers = texture.is3D
            ? Math.max(1, mipDimension(texture.depth, absolute))
            : Math.max(1, texture.cube ? 6 : texture.depth);
        return readTexturePacked(storage, absolute, 0, layers,
            0, 0, w, h, format, type, destination);
    }

    /**
     * glGetTextureSubImage: reads a sub-region of a texture level, including
     * array layers or volume z-slices, with the current pack state.
     */
    public boolean getTextureSubImage(
        int textureId, int level, int xoffset, int yoffset, int zoffset,
        int width, int height, int depth, int format, int type,
        ByteBuffer destination) {
        CompatTexture texture = resolveTexture(textureId);
        if (texture == null) {
            GLError.raise(GLError.INVALID_VALUE);
            return false;
        }
        GpuTexture storage = texture.gpuTexture();
        if (storage == null || !texture.defined) {
            GLError.raise(GLError.INVALID_OPERATION);
            return false;
        }
        if (level < 0 || level >= Math.max(1, texture.mipLevels)) {
            GLError.raise(GLError.INVALID_VALUE);
            return false;
        }
        if (xoffset < 0 || yoffset < 0 || zoffset < 0
            || width < 0 || height < 0 || depth < 0) {
            GLError.raise(GLError.INVALID_VALUE);
            return false;
        }
        int absolute = absoluteMipLevel(texture, level);
        int mipWidth = Math.max(1, mipDimension(texture.width, absolute));
        int mipHeight = Math.max(1, mipDimension(texture.height, absolute));
        int layers = texture.is3D
            ? Math.max(1, mipDimension(texture.depth, absolute))
            : Math.max(1, texture.cube ? 6 : texture.depth);
        if (xoffset > mipWidth || yoffset > mipHeight || zoffset > layers
            || width > mipWidth - xoffset || height > mipHeight - yoffset
            || depth > layers - zoffset) {
            GLError.raise(GLError.INVALID_VALUE);
            return false;
        }
        if (width == 0 || height == 0 || depth == 0) {
            return true;
        }
        return readTexturePacked(storage, absolute,
            zoffset, depth, xoffset, yoffset, width, height, format, type, destination);
    }

    /** Direct texture parameter queries (glGetTextureParameteri/f, glGetTexParameteri/f). */
    public int getTextureParameteri(int textureId, int pname) {
        CompatTexture texture = resolveTexture(textureId);
        if (texture == null) {
            GLError.raise(GLError.INVALID_VALUE);
            return 0;
        }
        return switch (pname) {
            case GL_TEXTURE_MIN_FILTER -> texture.minFilter;
            case GL_TEXTURE_MAG_FILTER -> texture.magFilter;
            case GL_TEXTURE_WRAP_S -> texture.wrapS;
            case GL_TEXTURE_WRAP_T -> texture.wrapT;
            case GL_TEXTURE_WRAP_R -> texture.wrapR;
            case GL_TEXTURE_BASE_LEVEL -> texture.baseLevel;
            case GL_TEXTURE_MAX_LEVEL -> texture.maxLevel;
            case GL_TEXTURE_MIN_LOD -> Math.round(texture.minLod);
            case GL_TEXTURE_MAX_LOD -> Math.round(texture.maxLod);
            case GL_TEXTURE_LOD_BIAS -> Math.round(texture.lodBias);
            case GL_TEXTURE_MAX_ANISOTROPY_EXT -> Math.round(texture.maxAnisotropy);
            case GL_TEXTURE_COMPARE_MODE -> texture.compareMode;
            case GL_TEXTURE_COMPARE_FUNC -> texture.compareFunc;
            case GL_TEXTURE_SWIZZLE_R -> texture.swizzleR;
            case GL_TEXTURE_SWIZZLE_G -> texture.swizzleG;
            case GL_TEXTURE_SWIZZLE_B -> texture.swizzleB;
            case GL_TEXTURE_SWIZZLE_A -> texture.swizzleA;
            case 0x8E46 -> texture.swizzleR;                       // SWIZZLE_RGBA (first)
            case 0x1004 -> borderFloatToInt(texture.borderColor[0]); // BORDER_COLOR
            case 0x82DB -> texture.viewBaseMip;                    // VIEW_MIN_LEVEL
            case 0x82DC -> texture.isView() ? texture.mipLevels : 0;
            case 0x82DD -> 0;                                      // VIEW_MIN_LAYER
            case 0x82DE -> storageLayers(texture, normalizeTextureTarget(storageTarget(texture))); // VIEW_NUM_LAYERS
            case 0x82DF -> texture.immutable ? texture.mipLevels : 0;
            case 0x912F -> texture.immutable ? 1 : 0;              // IMMUTABLE_FORMAT
            default -> {
                GLError.raise(GLError.INVALID_ENUM);
                yield 0;
            }
        };
    }

    public float getTextureParameterf(int textureId, int pname) {
        CompatTexture texture = resolveTexture(textureId);
        if (texture == null) {
            GLError.raise(GLError.INVALID_VALUE);
            return 0.0f;
        }
        return switch (pname) {
            case GL_TEXTURE_MIN_LOD -> texture.minLod;
            case GL_TEXTURE_MAX_LOD -> texture.maxLod;
            case GL_TEXTURE_LOD_BIAS -> texture.lodBias;
            case GL_TEXTURE_MAX_ANISOTROPY_EXT -> texture.maxAnisotropy;
            case GL_TEXTURE_BORDER_COLOR -> texture.borderColor[0];
            default -> getTextureParameteri(textureId, pname);
        };
    }

    /** Vector form of glGetTextureParameteriv used by DSA queries. */
    public void getTextureParameteriv(
        int textureId, int pname, int[] out, int offset, int count) {
        int need = pname == GL_TEXTURE_SWIZZLE_RGBA
            || pname == GL_TEXTURE_BORDER_COLOR ? 4 : 1;
        if (out == null || offset < 0 || count < need || offset + need > out.length) {
            GLError.raise(GLError.INVALID_VALUE);
            return;
        }
        CompatTexture texture = resolveTexture(textureId);
        if (texture == null) {
            java.util.Arrays.fill(out, offset, offset + need, 0);
            GLError.raise(GLError.INVALID_VALUE);
            return;
        }
        switch (pname) {
            case GL_TEXTURE_SWIZZLE_RGBA -> {
                out[offset] = texture.swizzleR;
                out[offset + 1] = texture.swizzleG;
                out[offset + 2] = texture.swizzleB;
                out[offset + 3] = texture.swizzleA;
            }
            case GL_TEXTURE_BORDER_COLOR -> {
                for (int i = 0; i < 4; ++i) {
                    out[offset + i] = borderFloatToInt(texture.borderColor[i]);
                }
            }
            default -> out[offset] = getTextureParameteri(textureId, pname);
        }
    }

    public void textureParameteri(int textureId, int pname, int value) {
        CompatTexture texture = resolveTexture(textureId);
        if (texture == null) {
            GLError.raise(GLError.INVALID_VALUE);
            return;
        }
        applyTextureParameter(texture, pname, value);
    }

    public void textureParameterf(int textureId, int pname, float value) {
        CompatTexture texture = resolveTexture(textureId);
        if (texture == null) {
            GLError.raise(GLError.INVALID_VALUE);
            return;
        }
        applyTextureParameterFloat(texture, pname, value);
    }

    public void textureParameteriv(int textureId, int pname, int[] values, int offset, int count) {
        CompatTexture texture = resolveTexture(textureId);
        if (texture == null) {
            GLError.raise(GLError.INVALID_VALUE);
            return;
        }
        if (pname == GL_TEXTURE_SWIZZLE_RGBA) {
            if (values == null || offset < 0 || count < 4 || offset + 4 > values.length) {
                GLError.raise(GLError.INVALID_VALUE);
                return;
            }
            for (int i = 0; i < 4; ++i) {
                if (!validSwizzle(values[offset + i])) {
                    GLError.raise(GLError.INVALID_ENUM);
                    return;
                }
            }
            texture.swizzleR = values[offset];
            texture.swizzleG = values[offset + 1];
            texture.swizzleB = values[offset + 2];
            texture.swizzleA = values[offset + 3];
            return;
        }
        if (pname == GL_TEXTURE_BORDER_COLOR) {
            if (values == null || offset < 0 || count < 4 || offset + 4 > values.length) {
                GLError.raise(GLError.INVALID_VALUE);
                return;
            }
            for (int i = 0; i < 4; ++i) {
                texture.borderColor[i] = borderIntToFloat(values[offset + i]);
            }
            return;
        }
        if (values != null && count >= 1 && offset >= 0 && offset < values.length) {
            applyTextureParameter(texture, pname, values[offset]);
        }
    }

    private static void applyTextureParameter(CompatTexture texture, int pname, int value) {
        switch (pname) {
            case GL_TEXTURE_MIN_FILTER -> texture.minFilter = value;
            case GL_TEXTURE_MAG_FILTER -> texture.magFilter = value;
            case GL_TEXTURE_WRAP_S -> texture.wrapS = value;
            case GL_TEXTURE_WRAP_T -> texture.wrapT = value;
            case GL_TEXTURE_WRAP_R -> texture.wrapR = value;
            case GL_TEXTURE_MIN_LOD -> texture.minLod = value;
            case GL_TEXTURE_MAX_LOD -> texture.maxLod = value;
            case GL_TEXTURE_BASE_LEVEL -> texture.baseLevel = Math.max(0, value);
            case GL_TEXTURE_MAX_LEVEL -> texture.maxLevel = Math.max(0, value);
            case GL_TEXTURE_LOD_BIAS -> texture.lodBias = value;
            case GL_TEXTURE_MAX_ANISOTROPY_EXT -> texture.maxAnisotropy = value;
            case GL_TEXTURE_COMPARE_MODE -> texture.compareMode = value;
            case GL_TEXTURE_COMPARE_FUNC -> texture.compareFunc = value;
            case GL_TEXTURE_BORDER_COLOR -> texture.borderColor[0] = borderIntToFloat(value);
            case GL_TEXTURE_SWIZZLE_R -> setSwizzleComponent(texture, 0, value);
            case GL_TEXTURE_SWIZZLE_G -> setSwizzleComponent(texture, 1, value);
            case GL_TEXTURE_SWIZZLE_B -> setSwizzleComponent(texture, 2, value);
            case GL_TEXTURE_SWIZZLE_A -> setSwizzleComponent(texture, 3, value);
            case GL_TEXTURE_SWIZZLE_RGBA -> GlCompatLog.warnOnce(
                "texp-rgba", "GL_TEXTURE_SWIZZLE_RGBA needs glTexParameteriv; ignored");
            default -> GlCompatLog.warnOnce(
                "texp" + pname, "glTexParameteri pname 0x{} ignored",
                Integer.toHexString(pname));
        }
    }

    private static void applyTextureParameterFloat(CompatTexture texture, int pname, float value) {
        switch (pname) {
            case GL_TEXTURE_MAX_ANISOTROPY_EXT -> texture.maxAnisotropy = value;
            case GL_TEXTURE_MIN_LOD -> texture.minLod = value;
            case GL_TEXTURE_MAX_LOD -> texture.maxLod = value;
            case GL_TEXTURE_LOD_BIAS -> texture.lodBias = value;
            case GL_TEXTURE_BASE_LEVEL -> texture.baseLevel = Math.max(0, Math.round(value));
            case GL_TEXTURE_MAX_LEVEL -> texture.maxLevel = Math.max(0, Math.round(value));
            case GL_TEXTURE_BORDER_COLOR -> texture.borderColor[0] =
                Math.max(0.0f, Math.min(1.0f, value));
            default -> GlCompatLog.warnOnce(
                "texpf" + pname, "glTexParameterf pname 0x{} ignored",
                Integer.toHexString(pname));
        }
    }

    private static boolean validSwizzle(int value) {
        return value == GL_RED || value == GL_GREEN || value == GL_BLUE || value == GL_ALPHA
            || value == GL_ZERO || value == GL_ONE;
    }

    private static void setSwizzleComponent(CompatTexture texture, int component, int value) {
        if (!validSwizzle(value)) {
            GLError.raise(GLError.INVALID_ENUM);
            return;
        }
        switch (component) {
            case 0 -> texture.swizzleR = value;
            case 1 -> texture.swizzleG = value;
            case 2 -> texture.swizzleB = value;
            default -> texture.swizzleA = value;
        }
    }

    /**
     * glTexParameteriv for GL_TEXTURE_SWIZZLE_RGBA (four components) and the
     * individual GL_TEXTURE_SWIZZLE_R/G/B/A pnames.
     */
    public void texParameterSwizzle(int target, int pname, int[] values, int offset, int count) {
        CompatTexture texture = this.texture(boundTextureId(target));
        if (texture == null) {
            return;
        }
        if (pname == GL_TEXTURE_SWIZZLE_RGBA) {
            if (values == null || offset < 0 || count < 4 || offset + 4 > values.length) {
                GLError.raise(GLError.INVALID_VALUE);
                return;
            }
            for (int i = 0; i < 4; ++i) {
                if (!validSwizzle(values[offset + i])) {
                    GLError.raise(GLError.INVALID_ENUM);
                    return;
                }
            }
            texture.swizzleR = values[offset];
            texture.swizzleG = values[offset + 1];
            texture.swizzleB = values[offset + 2];
            texture.swizzleA = values[offset + 3];
            return;
        }
        int component = pname - GL_TEXTURE_SWIZZLE_R;
        if (component < 0 || component > 3) {
            GlCompatLog.warnOnce(
                "texpiv" + pname,
                "glTexParameteriv pname 0x{} ignored",
                Integer.toHexString(pname));
            return;
        }
        if (values == null || offset < 0 || count < 1 || offset >= values.length) {
            GLError.raise(GLError.INVALID_VALUE);
            return;
        }
        setSwizzleComponent(texture, component, values[offset]);
    }

    /** glGetTexParameteriv for swizzle state and the tracked sampler parameters. */
    public void getTexParameteriv(int target, int pname, int[] out, int offset) {
        int need = pname == GL_TEXTURE_SWIZZLE_RGBA
            || pname == GL_TEXTURE_BORDER_COLOR ? 4 : 1;
        if (out == null || offset < 0 || offset + need > out.length) {
            GLError.raise(GLError.INVALID_VALUE);
            return;
        }
        CompatTexture texture = this.texture(boundTextureId(target));
        if (texture == null) {
            java.util.Arrays.fill(out, offset, offset + need, 0);
            return;
        }
        switch (pname) {
            case GL_TEXTURE_SWIZZLE_RGBA -> {
                out[offset] = texture.swizzleR;
                out[offset + 1] = texture.swizzleG;
                out[offset + 2] = texture.swizzleB;
                out[offset + 3] = texture.swizzleA;
            }
            case GL_TEXTURE_SWIZZLE_R -> out[offset] = texture.swizzleR;
            case GL_TEXTURE_SWIZZLE_G -> out[offset] = texture.swizzleG;
            case GL_TEXTURE_SWIZZLE_B -> out[offset] = texture.swizzleB;
            case GL_TEXTURE_SWIZZLE_A -> out[offset] = texture.swizzleA;
            case GL_TEXTURE_MIN_FILTER -> out[offset] = texture.minFilter;
            case GL_TEXTURE_MAG_FILTER -> out[offset] = texture.magFilter;
            case GL_TEXTURE_WRAP_S -> out[offset] = texture.wrapS;
            case GL_TEXTURE_WRAP_T -> out[offset] = texture.wrapT;
            case GL_TEXTURE_WRAP_R -> out[offset] = texture.wrapR;
            case GL_TEXTURE_BASE_LEVEL -> out[offset] = texture.baseLevel;
            case GL_TEXTURE_MAX_LEVEL -> out[offset] = texture.maxLevel;
            case GL_TEXTURE_MIN_LOD -> out[offset] = Math.round(texture.minLod);
            case GL_TEXTURE_MAX_LOD -> out[offset] = Math.round(texture.maxLod);
            case GL_TEXTURE_LOD_BIAS -> out[offset] = Math.round(texture.lodBias);
            case GL_TEXTURE_MAX_ANISOTROPY_EXT -> out[offset] = Math.round(texture.maxAnisotropy);
            case GL_TEXTURE_COMPARE_MODE -> out[offset] = texture.compareMode;
            case GL_TEXTURE_COMPARE_FUNC -> out[offset] = texture.compareFunc;
            case GL_TEXTURE_BORDER_COLOR -> {
                for (int i = 0; i < 4; ++i) {
                    out[offset + i] = borderFloatToInt(texture.borderColor[i]);
                }
            }
            default -> {
                GlCompatLog.warnOnce(
                    "gettexp" + pname,
                    "glGetTexParameteriv pname 0x{} unknown; returning 0",
                    Integer.toHexString(pname));
                out[offset] = 0;
            }
        }
    }

    public void texParameter(int target, int pname, int value) {
        CompatTexture texture = this.texture(boundTextureId(target));
        if (texture == null) {
            return;
        }
        switch (pname) {
            case GL_TEXTURE_MIN_FILTER -> texture.minFilter = value;
            case GL_TEXTURE_MAG_FILTER -> texture.magFilter = value;
            case GL_TEXTURE_WRAP_S -> texture.wrapS = value;
            case GL_TEXTURE_WRAP_T -> texture.wrapT = value;
            case GL_TEXTURE_WRAP_R -> texture.wrapR = value;
            case GL_TEXTURE_MIN_LOD -> texture.minLod = value;
            case GL_TEXTURE_MAX_LOD -> texture.maxLod = value;
            case GL_TEXTURE_BASE_LEVEL -> texture.baseLevel = Math.max(0, value);
            case GL_TEXTURE_MAX_LEVEL -> texture.maxLevel = Math.max(0, value);
            case GL_TEXTURE_LOD_BIAS -> texture.lodBias = value;
            case GL_TEXTURE_MAX_ANISOTROPY_EXT -> texture.maxAnisotropy = value;
            case GL_TEXTURE_COMPARE_MODE -> texture.compareMode = value;
            case GL_TEXTURE_COMPARE_FUNC -> texture.compareFunc = value;
            case GL_TEXTURE_BORDER_COLOR -> texture.borderColor[0] = borderIntToFloat(value);
            case GL_TEXTURE_SWIZZLE_R -> setSwizzleComponent(texture, 0, value);
            case GL_TEXTURE_SWIZZLE_G -> setSwizzleComponent(texture, 1, value);
            case GL_TEXTURE_SWIZZLE_B -> setSwizzleComponent(texture, 2, value);
            case GL_TEXTURE_SWIZZLE_A -> setSwizzleComponent(texture, 3, value);
            case GL_TEXTURE_SWIZZLE_RGBA -> GlCompatLog.warnOnce(
                "texp-rgba", "GL_TEXTURE_SWIZZLE_RGBA needs glTexParameteriv; ignored");
            default -> GlCompatLog.warnOnce(
                "texp" + pname, "glTexParameteri pname 0x{} ignored", Integer.toHexString(pname));
        }
    }

    /** glTexParameterfv: four-component border colour or one scalar value. */
    public void texParameterFloatArray(
        int target, int pname, float[] values, int offset, int count) {
        CompatTexture texture = this.texture(boundTextureId(target));
        if (texture == null) {
            return;
        }
        if (pname == GL_TEXTURE_BORDER_COLOR) {
            if (values == null || offset < 0 || count < 4 || offset + 4 > values.length) {
                GLError.raise(GLError.INVALID_VALUE);
                return;
            }
            for (int i = 0; i < 4; ++i) {
                texture.borderColor[i] = Math.max(0.0f, Math.min(1.0f, values[offset + i]));
            }
            return;
        }
        if (count >= 1) {
            texParameter(target, pname, values[offset]);
        }
    }

    /** glTexParameteriv: integer four-component border colour. */
    public void texParameterIntArray(
        int target, int pname, int[] values, int offset, int count) {
        CompatTexture texture = this.texture(boundTextureId(target));
        if (texture == null) {
            return;
        }
        if (pname == GL_TEXTURE_BORDER_COLOR) {
            if (values == null || offset < 0 || count < 4 || offset + 4 > values.length) {
                GLError.raise(GLError.INVALID_VALUE);
                return;
            }
            for (int i = 0; i < 4; ++i) {
                texture.borderColor[i] = borderIntToFloat(values[offset + i]);
            }
            return;
        }
        if (count >= 1) {
            texParameter(target, pname, values[offset]);
        }
    }

    public void texParameter(int target, int pname, float value) {
        CompatTexture texture = this.texture(boundTextureId(target));
        if (texture == null) {
            return;
        }
        if (pname == GL_TEXTURE_MAX_ANISOTROPY_EXT) {
            texture.maxAnisotropy = value;
        } else if (pname == GL_TEXTURE_MIN_LOD) {
            texture.minLod = value;
        } else if (pname == GL_TEXTURE_MAX_LOD) {
            texture.maxLod = value;
        } else if (pname == GL_TEXTURE_LOD_BIAS) {
            texture.lodBias = value;
        } else if (pname == GL_TEXTURE_BASE_LEVEL) {
            texture.baseLevel = Math.max(0, Math.round(value));
        } else if (pname == GL_TEXTURE_MAX_LEVEL) {
            texture.maxLevel = Math.max(0, Math.round(value));
        } else {
            GlCompatLog.warnOnce(
                "texpf" + pname,
                "glTexParameterf pname 0x{} ignored",
                Integer.toHexString(pname));
        }
    }

    /** Targets whose third dimension is a real depth or array-layer extent. */
    private static boolean targetUsesDepth(int normalized) {
        return normalized == GL_TEXTURE_3D
            || normalized == GL_TEXTURE_2D_ARRAY
            || normalized == GL_TEXTURE_1D_ARRAY
            || normalized == GL_TEXTURE_CUBE_MAP_ARRAY
            || normalized == GL_TEXTURE_2D_MULTISAMPLE_ARRAY;
    }

    /** Converts a cube-map face target to its owning GL target. */
    private static int normalizeTextureTarget(int target) {
        if (target >= GL_TEXTURE_CUBE_MAP_POSITIVE_X && target <= GL_TEXTURE_CUBE_MAP_NEGATIVE_Z) {
            return GL_TEXTURE_CUBE_MAP;
        }
        return target;
    }

    /** Texture name bound to a unit for one GL target, or 0. */
    public int boundTextureId(int unit, int target) {
        Map<Integer, Integer> bindings = this.unitTextureBindings.get(unit);
        if (bindings == null) {
            return 0;
        }
        Integer id = bindings.get(normalizeTextureTarget(target));
        return id == null ? 0 : id;
    }

    /** Texture name bound to the active unit for one GL target, or 0. */
    public int boundTextureId(int target) {
        return boundTextureId(this.activeUnit, target);
    }

    /**
     * glBindTextureUnit (OpenGL 4.5 direct state access). The target comes
     * from the texture object; a zero texture breaks every target binding on
     * the unit. The active unit and texture-unit cache are left untouched.
     */
    public void bindTextureUnitDSA(int unit, int textureId) {
        if (unit < 0 || unit >= GlCompatService.MAX_TEXTURE_UNITS) {
            GLError.raise(GLError.INVALID_VALUE);
            return;
        }
        if (textureId == 0) {
            this.unitTextureBindings.remove(unit);
            mirrorTextureBinding(unit, GL_TEXTURE_2D, 0);
            return;
        }
        CompatTexture texture = resolveTexture(textureId);
        if (texture == null) {
            GLError.raise(GLError.INVALID_VALUE);
            return;
        }
        int target = texture.textureTarget != 0
            ? normalizeTextureTarget(texture.textureTarget)
            : GL_TEXTURE_2D;
        bindTextureUnit(unit, target, textureId);
    }

    /** Records a target/unit binding; cube faces collapse onto GL_TEXTURE_CUBE_MAP. */
    public void bindTextureUnit(int unit, int target, int id) {
        int normalized = normalizeTextureTarget(target);
        if (id == 0) {
            Map<Integer, Integer> bindings = this.unitTextureBindings.get(unit);
            if (bindings != null) {
                bindings.remove(normalized);
                if (bindings.isEmpty()) {
                    this.unitTextureBindings.remove(unit);
                }
            }
            mirrorTextureBinding(unit, normalized, 0);
            return;
        }
        this.unitTextureBindings
            .computeIfAbsent(unit, key -> new HashMap<>())
            .put(normalized, id);
        mirrorTextureBinding(unit, normalized, id);
    }

    /** GL deletes every binding that referred to a deleted texture object. */
    private void unbindTextureFromUnits(int id) {
        if (this.unitTextureBindings.isEmpty()) {
            return;
        }
        Iterator<Map.Entry<Integer, Map<Integer, Integer>>> units =
            this.unitTextureBindings.entrySet().iterator();
        while (units.hasNext()) {
            Map.Entry<Integer, Map<Integer, Integer>> entry = units.next();
            Map<Integer, Integer> bindings = entry.getValue();
            Integer bound2d = bindings.get(GL_TEXTURE_2D);
            if (bound2d != null && bound2d.intValue() == id) {
                bindings.remove(GL_TEXTURE_2D);
                mirrorTextureBinding(entry.getKey(), GL_TEXTURE_2D, 0);
            }
            Iterator<Map.Entry<Integer, Integer>> targets =
                bindings.entrySet().iterator();
            while (targets.hasNext()) {
                if (targets.next().getValue().intValue() == id) {
                    targets.remove();
                }
            }
            if (bindings.isEmpty()) {
                units.remove();
            }
        }
    }

    /**
     * The texture bound on a unit, preferring the classic 2D then cube targets
     * used before target-aware bindings existed, then the remaining targets.
     * When {@code requireDefined} is set an undefined binding is skipped in
     * favour of another target that has storage.
     */
    @Nullable CompatTexture boundTextureForUnit(int unit, boolean requireDefined) {
        Map<Integer, Integer> bindings = this.unitTextureBindings.get(unit);
        if (bindings == null || bindings.isEmpty()) {
            return null;
        }
        int[] preferred = {
            GL_TEXTURE_2D, GL_TEXTURE_CUBE_MAP, GL_TEXTURE_3D, GL_TEXTURE_2D_ARRAY,
            GL_TEXTURE_1D, GL_TEXTURE_RECTANGLE, GL_TEXTURE_1D_ARRAY,
            GL_TEXTURE_CUBE_MAP_ARRAY, GL_TEXTURE_2D_MULTISAMPLE,
            GL_TEXTURE_2D_MULTISAMPLE_ARRAY
        };
        CompatTexture fallback = null;
        for (int target : preferred) {
            Integer id = bindings.get(target);
            if (id == null || id == 0) {
                continue;
            }
            CompatTexture texture = resolveTexture(id);
            if (texture == null || texture.textureTarget == GL_TEXTURE_BUFFER) {
                continue;
            }
            if (!requireDefined || (texture.defined && texture.gpuTexture() != null)) {
                return texture;
            }
            if (fallback == null) {
                fallback = texture;
            }
        }
        for (Integer id : bindings.values()) {
            if (id == null || id == 0) {
                continue;
            }
            CompatTexture texture = resolveTexture(id);
            if (texture == null || texture.textureTarget == GL_TEXTURE_BUFFER) {
                continue;
            }
            if (!requireDefined || (texture.defined && texture.gpuTexture() != null)) {
                return texture;
            }
            if (fallback == null) {
                fallback = texture;
            }
        }
        return fallback;
    }

    /**
     * The complete buffer texture bound to {@code unit}'s GL_TEXTURE_BUFFER
     * target, or null.  Buffer textures never resolve through the image
     * sampler path because they have no standalone GpuTexture.
     */
    @Nullable CompatTexture boundBufferTexture(int unit) {
        int id = boundTextureId(unit, GL_TEXTURE_BUFFER);
        if (id == 0) {
            return null;
        }
        CompatTexture texture = resolveTexture(id);
        if (texture == null || !texture.defined || texture.bufferId == 0) {
            return null;
        }
        return texture;
    }

    private static int mipChainLevels(int size) {
        int levels = 0;
        while (size > 0) {
            ++levels;
            size >>= 1;
        }
        return Math.max(1, levels);
    }

    /**
     * {@code glGenerateMipmap}: prefers the D3D11 hardware box filter, which
     * matches GL's filtering for every color format and needs no readback.
     * When the resource cannot use the hardware generator (a format outside
     * D3D11's defined set), a CPU box filter handles plain 2D RGBA8 textures.
     */
    public void generateMipmap(int id) {
        CompatTexture texture = this.texture(id);
        if (texture == null || texture.isView()) {
            if (texture != null && texture.isView()) {
                GLError.raise(GLError.INVALID_OPERATION);
            }
            return;
        }
        GpuTexture storage = texture.gpuTexture();
        if (storage == null || !texture.defined || storage.isClosed()) {
            GlCompatLog.warnOnce("mip" + id, "glGenerateMipmap on an undefined texture; skipped");
            return;
        }
        closePass();
        if (GlCompatService.generateMips(storage)) {
            texture.markLevelDefined(texture.mipLevels - 1);
            return;
        }
        GpuDevice device = device();
        CommandEncoder encoder = encoder();
        if (device == null || encoder == null || texture.is3D || texture.cube
            || texture.nativeFormat != GLFormatMap.NATIVE_RGBA8) {
            GlCompatLog.warnOnce(
                "mip" + id,
                "glGenerateMipmap unsupported for this texture; skipped");
            return;
        }
        int width = texture.width;
        int height = texture.height;
        int mipLevels = Math.min(texture.mipLevels, mipChainLevels(Math.max(width, height)));
        for (int level = 1; level < mipLevels; ++level) {
            int srcWidth = Math.max(1, width >> (level - 1));
            int srcHeight = Math.max(1, height >> (level - 1));
            int dstWidth = Math.max(1, width >> level);
            int dstHeight = Math.max(1, height >> level);
            GpuBuffer staging = device.createBuffer(
                (java.util.function.Supplier<String>) () -> "glcompat-mip-" + id,
                GpuBuffer.USAGE_MAP_READ | GpuBuffer.USAGE_COPY_DST,
                (long) srcWidth * srcHeight * 4);
            encoder.copyTextureToBuffer(storage, staging, 0, () -> {
            }, level - 1, 0, 0, srcWidth, srcHeight);
            try (GpuBuffer.MappedView view = encoder.mapBuffer(staging, true, false)) {
                ByteBuffer source = view.data();
                ByteBuffer downsampled = downsample(source, srcWidth, srcHeight, dstWidth, dstHeight);
                encoder.writeToTexture(
                    storage, downsampled, NativeImage.Format.RGBA,
                    level, 0, 0, 0, dstWidth, dstHeight);
            }
            staging.close();
            texture.markLevelDefined(level);
        }
    }

    /** Box filter: every destination texel is the mean of its 2x2 source block. */
    private static ByteBuffer downsample(ByteBuffer src, int srcWidth, int srcHeight, int dstWidth, int dstHeight) {
        ByteBuffer dst = ByteBuffer.allocate(dstWidth * dstHeight * 4);
        for (int y = 0; y < dstHeight; ++y) {
            int y0 = Math.min(srcHeight - 1, y * 2);
            int y1 = Math.min(srcHeight - 1, y * 2 + 1);
            for (int x = 0; x < dstWidth; ++x) {
                int x0 = Math.min(srcWidth - 1, x * 2);
                int x1 = Math.min(srcWidth - 1, x * 2 + 1);
                int base00 = (y0 * srcWidth + x0) * 4;
                int base10 = (y0 * srcWidth + x1) * 4;
                int base01 = (y1 * srcWidth + x0) * 4;
                int base11 = (y1 * srcWidth + x1) * 4;
                for (int c = 0; c < 4; ++c) {
                    int sum = (src.get(base00 + c) & 0xFF) + (src.get(base10 + c) & 0xFF)
                        + (src.get(base01 + c) & 0xFF) + (src.get(base11 + c) & 0xFF);
                    dst.put((byte) ((sum + 2) >> 2));
                }
            }
        }
        return dst.position(0);
    }

    // ---- buffers ----------------------------------------------------------

    /**
     * Maps a GL buffer target to the usage flags for freshly allocated
     * D3D11-backed storage.
     *
     * <p>GL buffer objects are target-agnostic, but D3D11 bind flags are fixed
     * when the resource is created. {@code glBindBuffer(GL_ARRAY_BUFFER, id)}
     * and {@code glBindBuffer(GL_ELEMENT_ARRAY_BUFFER, id)} are independent
     * bindings of the same storage, so a mod may allocate through one target
     * and draw through the other: a shared quad index buffer can be allocated
     * through {@code GL_ARRAY_BUFFER} and then bound as the element array
     * buffer. A buffer bound to a slot whose bind flag is
     * missing is invalid D3D11 usage, and WARP answers the next draw with
     * {@code DXGI_ERROR_DRIVER_INTERNAL_ERROR} (device removed), so every GL
     * buffer gets both geometry bind flags.</p>
     *
     * <p>A uniform block additionally needs CPU-visible bytes because
     * {@code D3D11_BIND_CONSTANT_BUFFER} is an exclusive binding class whose
     * flag cannot be combined with vertex/index bindings; the native uniform
     * path reads that shadow and copies it into the pipeline's own dynamic
     * constant buffer.</p>
     */
    static int deviceUsageFor(int target, long size, boolean mapRead, int glUsage) {
        int deviceUsage;
        if (target == GL_UNIFORM_BUFFER) {
            deviceUsage = Dx11Native.USAGE_CPU_SHADOW;
        } else {
            deviceUsage = GpuBuffer.USAGE_COPY_DST
                | GpuBuffer.USAGE_VERTEX | GpuBuffer.USAGE_INDEX;
            // GL buffer objects are target-agnostic, so geometry bindings are
            // valid regardless of the target the store was created from.
            //
            // Resource class follows the write pattern the client declared:
            // STREAM/DYNAMIC hints mean the store is rewritten while earlier
            // draws may still read it; a DYNAMIC D3D11 resource plus a CPU
            // shadow (when small enough to keep one) lets the backend rename
            // the backing without draining the pipeline.  STATIC hints and
            // immutable stores are written once and then only copied from or
            // into, so they stay GPU-resident DEFAULT resources where region
            // copies are legal and cheap.  Small stores stay mappable in both
            // cases because their shadow makes every partial update safe.
            final boolean streaming =
                isStreamingHint(glUsage) || size <= MAX_UNIFORM_BUFFER_BYTES;
            if (streaming) {
                deviceUsage |= GpuBuffer.USAGE_MAP_WRITE;
            }
            // Any GL buffer may later be attached to a uniform block.  Keep a
            // shadow for uniform-sized storage; large arenas stay shadow-free
            // so they are not duplicated in CPU memory.
            if (size <= MAX_UNIFORM_BUFFER_BYTES) {
                deviceUsage |= Dx11Native.USAGE_CPU_SHADOW;
            }
        }
        if (mapRead) {
            deviceUsage |= GpuBuffer.USAGE_MAP_READ;
        }
        return deviceUsage;
    }

    /** GL write hints that describe repeated, in-flight updates. */
    static boolean isStreamingHint(int glUsage) {
        return glUsage == GL_STREAM_DRAW || glUsage == GL_STREAM_READ
            || glUsage == GL_STREAM_COPY || glUsage == GL_DYNAMIC_DRAW
            || glUsage == GL_DYNAMIC_READ || glUsage == GL_DYNAMIC_COPY;
    }

    public void bufferData(int target, CompatBuffer buffer, long size, @Nullable ByteBuffer data, int usage) {
        if (buffer == null) {
            return;
        }
        buffer.glUsage = usage;
        // GLsizeiptr is signed: a negative size is a GL error and must not
        // replace the existing data store.
        if (size < 0) {
            GLError.raise(GLError.INVALID_VALUE);
            return;
        }
        // glBufferData(target, 0, ...) is legal GL: it keeps the buffer name
        // but removes the data store. D3D11 cannot create a zero-byte
        // resource, so an empty GL buffer has no backend buffer.
        if (size == 0) {
            buffer.clearStorage();
            return;
        }
        GpuDevice device = device();
        if (device == null) {
            return;
        }
        boolean mapRead =
            usage == GL_STREAM_READ || usage == GL_STATIC_READ || usage == GL_DYNAMIC_READ;
        int deviceUsage = deviceUsageFor(target, size, mapRead, usage);
        // The old store is destroyed below, which drops it from any open
        // native pass's descriptors; every draw re-binds its vertex, index
        // and uniform buffers from the current store.  Closing the pass here
        // would only split batches for mods that reallocate between draws.
        discardMapping(buffer);
        buffer.clearStorage();
        if (data != null) {
            data = data.duplicate().order(data.order());
            if (data.remaining() > size) {
                data.limit((int) Math.min(size, Integer.MAX_VALUE));
            }
            if (data.remaining() > 0) {
                // GL allocates the full declared store and copies only the
                // supplied prefix; the rest is undefined.  The D3D11 resource
                // must have the same length, otherwise later glBufferSubData
                // calls or vertex fetches past the initial bytes are out of
                // range (and a draw that reads them is invalid usage).  Zero
                // padding is deterministic and preserves the prefix.
                buffer.buffer = createStorage(buffer, deviceUsage, size, data);
                buffer.byteSize = size;
                initializeMirror(buffer, deviceUsage, size, data);
                retainCopySource(buffer, usage, data);
                return;
            }
        }
        // No initial bytes (or an empty source view): allocate an uninitialized
        // store of the requested size.
        buffer.buffer = createStorage(buffer, deviceUsage, size, null);
        buffer.byteSize = size;
        initializeMirror(buffer, deviceUsage, size, null);
        retainCopySource(buffer, usage, null);
    }

    /**
     * Largest payload retained as a CPU copy source. A chunk-section geometry
     * upload is well under this; anything larger keeps the device copy so a mod
     * cannot pin a large direct buffer through this path.
     */
    static final int MAX_RETAINED_COPY_SOURCE_BYTES = 4 * 1024 * 1024;

    /**
     * GL hints that describe storage filled once from client memory and then
     * read by copies. Only these retain their payload: a draw-source stream
     * buffer never feeds {@code glCopyBufferSubData}, so keeping its bytes
     * would be pure memory.
     */
    static boolean isCopySourceUsage(int usage) {
        return usage == GL_STREAM_COPY || usage == GL_DYNAMIC_COPY;
    }

    /**
     * Keeps the bytes a streaming copy-source allocation was filled with so an
     * immediately following {@code glCopyBufferSubData} can upload them
     * directly (see {@link CompatBuffer#stagedCopySource}).
     *
     * <p>The allocation is reused across uploads: a renderer re-specifies the
     * same staging buffer once per uploaded section, and allocating a direct
     * buffer per upload would move the cost from the GPU copy to the
     * allocator.</p>
     */
    static void retainCopySource(
        CompatBuffer buffer, int usage, @Nullable ByteBuffer data) {
        if (data == null || !isCopySourceUsage(usage)
            || data.remaining() <= 0
            || data.remaining() > MAX_RETAINED_COPY_SOURCE_BYTES) {
            buffer.stagedCopySource = null;
            return;
        }
        ByteBuffer retained = buffer.stagedCopySource;
        if (retained == null || retained.capacity() < data.remaining()) {
            retained = ByteBuffer.allocateDirect(data.remaining()).order(ByteOrder.nativeOrder());
            buffer.stagedCopySource = retained;
        }
        retained.clear();
        retained.put(data.duplicate());
        retained.flip();
    }

    /**
     * True when the native backend keeps a CPU shadow for this usage. D3D11
     * uniform reads come from that shadow, so mapped writes must go through
     * the Java mirror instead of a native mapping (see {@link CompatBuffer}).
     */
    static boolean hasCpuShadow(int deviceUsage) {
        return (deviceUsage & (Dx11Native.USAGE_CPU_SHADOW | GpuBuffer.USAGE_MAP_READ)) != 0;
    }

    private static void initializeMirror(
        CompatBuffer buffer, int deviceUsage, long size, @Nullable ByteBuffer initial) {
        if (!hasCpuShadow(deviceUsage)) {
            return;
        }
        buffer.allocateMirror(size);
        ByteBuffer mirror = buffer.mirrorView(0, size);
        if (mirror != null && initial != null) {
            ByteBuffer source = initial.duplicate();
            if (source.remaining() > mirror.remaining()) {
                source.limit(source.position() + mirror.remaining());
            }
            mirror.put(source);
        }
    }

    /**
     * Creates GL buffer storage with the declared GL size, which can be larger
     * than the initial data (see {@link #bufferData}).
     */
    private static GpuBuffer createStorage(
        CompatBuffer buffer, int usage, long size,
        @Nullable ByteBuffer initial) {
        return GlCompatService.createCompatBuffer(
            () -> "glcompat-buf-" + buffer.id, usage, size, initial);
    }
    public void bufferSubData(int target, CompatBuffer buffer, long offset, ByteBuffer data) {
        if (buffer == null || data == null) {
            return;
        }
        ByteBuffer slice = data.duplicate().order(data.order());
        if (!slice.hasRemaining()) {
            // GL accepts an empty subdata upload as a no-op.
            return;
        }
        CommandEncoder encoder = encoder();
        if (encoder == null || buffer.buffer == null) {
            return;
        }
        // Keep the mapped-write mirror current; otherwise the next persistent
        // mapping would overwrite this range with stale bytes on flush.
        ByteBuffer mirror = buffer.mirrorView(offset, slice.remaining());
        if (mirror != null) {
            mirror.put(slice.duplicate());
        }
        // This write supersedes any retained glBufferData payload.
        buffer.stagedCopySource = null;
        encoder.writeToBuffer(new GpuBufferSlice(buffer.buffer, offset, slice.remaining()), slice);
    }

    public void bufferStorage(int target, CompatBuffer buffer, long size, int flags) {
        bufferStorage(target, buffer, size, null, flags);
    }

    /**
     * glBufferStorage: allocates immutable storage. The D3D11 layer still
     * allows writes through its command encoder, which is exactly how
     * {@code glBufferSubData}/{@code glMapBufferRange} work after this.
     */
    public void bufferStorage(
        int target, CompatBuffer buffer, long size, @Nullable ByteBuffer data, int flags) {
        if (buffer == null) {
            return;
        }
        if (size <= 0) {
            GLError.raise(GLError.INVALID_VALUE);
            return;
        }
        if (buffer.byteSize > 0 || buffer.immutable) {
            GLError.raise(GLError.INVALID_OPERATION);
            return;
        }
        GpuDevice device = device();
        if (device == null) {
            return;
        }
        boolean mapRead = (flags & 0x0001) != 0;  // GL_MAP_READ_BIT
        boolean mapWrite = (flags & 0x0002) != 0; // GL_MAP_WRITE_BIT
        String label = "glcompat-buf-" + buffer.id;
        // Persistent/mapped immutable storage must stay map-friendly even when
        // it is large.  Storage that is only written through glBufferSubData
        // is static from D3D11's point of view; read-only storage keeps its
        // readback shadow.  Everything else follows the static/stream hint
        // policy.
        final int usageHint =
            mapWrite ? GL_DYNAMIC_DRAW : (mapRead ? GL_STATIC_READ : GL_STATIC_DRAW);
        int deviceUsage = deviceUsageFor(target, size, mapRead, usageHint);
        ByteBuffer initial = null;
        if (data != null) {
            initial = data.duplicate().order(data.order());
            if (initial.remaining() > size) {
                initial.limit(initial.position() + (int) Math.min(size, Integer.MAX_VALUE));
            }
            if (!initial.hasRemaining()) {
                initial = null;
            }
        }
        closePass();
        discardMapping(buffer);
        buffer.clearStorage();
        buffer.buffer = createStorage(buffer, deviceUsage, size, initial);
        buffer.byteSize = size;
        buffer.glUsage = usageHint;
        buffer.immutable = true;
        buffer.storageFlags = flags;
        initializeMirror(buffer, deviceUsage, size, initial);
        if (!this.loggedBufferStorage) {
            this.loggedBufferStorage = true;
            // Persistently mapped upload rings allocate one immutable store
            // and then stream writes through glMapBufferRange instead of
            // using the per-upload glBufferData/glCopyBufferSubData path.
            GlCompatLog.info(
                "immutable buffer storage: {} bytes flags=0x{} (persistent mapping path)",
                size, Integer.toHexString(flags));
        }
    }

    /** DSA storage target used for buffer-device usage decisions. */
    private static int dsaBufferTarget(CompatBuffer buffer) {
        int last = buffer.lastTarget;
        // Bindings that are not array/element/uniform still indicate a buffer
        // that will be read by the GPU; ARRAY_BUFFER is the safe default.
        if (last == 0 || last == GL_ELEMENT_ARRAY_BUFFER || last == GL_UNIFORM_BUFFER
            || last == 0x88EB || last == 0x88EC || last == 0x8F36 || last == 0x8F37
            || last == GL_DRAW_INDIRECT_BUFFER) {
            return last == 0 ? GL_ARRAY_BUFFER : last;
        }
        return last;
    }

    private @Nullable CompatBuffer namedBuffer(int id) {
        if (id == 0) {
            GLError.raise(GLError.INVALID_OPERATION);
            return null;
        }
        CompatBuffer buffer = this.buffers.get(id);
        if (buffer == null) {
            GLError.raise(GLError.INVALID_VALUE);
        }
        return buffer;
    }

    public void namedBufferData(
        int bufferId, long size, @Nullable ByteBuffer data, int usage) {
        CompatBuffer buffer = namedBuffer(bufferId);
        if (buffer == null) {
            return;
        }
        bufferData(dsaBufferTarget(buffer), buffer, size, data, usage);
    }

    public void namedBufferStorage(
        int bufferId, long size, @Nullable ByteBuffer data, int flags) {
        CompatBuffer buffer = namedBuffer(bufferId);
        if (buffer == null) {
            return;
        }
        if (size <= 0) {
            GLError.raise(GLError.INVALID_VALUE);
            return;
        }
        if (data != null && data.remaining() > 0) {
            long actual = data.remaining();
            if (actual > size) {
                ByteBuffer bounded = data.duplicate();
                bounded.limit(bounded.position() + (int) Math.min(size, Integer.MAX_VALUE));
                bufferStorage(dsaBufferTarget(buffer), buffer, size, bounded, flags);
            } else {
                bufferStorage(dsaBufferTarget(buffer), buffer, size, data, flags);
            }
            return;
        }
        bufferStorage(dsaBufferTarget(buffer), buffer, size, null, flags);
    }

    public void namedBufferSubData(int bufferId, long offset, ByteBuffer data) {
        CompatBuffer buffer = namedBuffer(bufferId);
        if (buffer == null) {
            return;
        }
        bufferSubData(dsaBufferTarget(buffer), buffer, offset, data);
    }

    public void namedCopyBufferSubData(
        int readBufferId, int writeBufferId,
        long readOffset, long writeOffset, long size) {
        CompatBuffer source = namedBuffer(readBufferId);
        CompatBuffer destination = namedBuffer(writeBufferId);
        if (source == null || destination == null) {
            return;
        }
        copyBufferSubData(source, destination, readOffset, writeOffset, size);
    }

    /**
     * glClearBufferSubData / glClearNamedBufferSubData: replaces a buffer
     * range with the converted clear value (zero when no value is supplied).
     */
    public void clearBufferSubData(
        CompatBuffer buffer, int internalFormat, long offset, long size,
        int format, int type, @Nullable ByteBuffer data) {
        if (buffer == null || buffer.buffer == null || offset < 0 || size < 0
            || offset > buffer.byteSize || size > buffer.byteSize - offset) {
            GLError.raise(GLError.INVALID_VALUE);
            return;
        }
        if (size == 0) {
            return;
        }
        syncMappedBeforeUse(buffer);
        int bpp = GLFormatMap.deviceBytesPerPixel(internalFormat);
        if (bpp <= 0) {
            bpp = 4;
        }
        byte[] pattern = new byte[bpp];
        if (data != null && data.remaining() > 0) {
            TextureFormat deviceFormat = GLFormatMap.deviceFormat(internalFormat);
            int nativeOrdinal = GLFormatMap.nativeFormatOrdinal(internalFormat);
            if (deviceFormat != null && nativeOrdinal >= 0) {
                try {
                    int kind = GLFormatMap.uploadKind(internalFormat);
                    int need = GLFormatMap.clientBytesPerPixel(type, kind);
                    ByteBuffer source = data.duplicate();
                    int limit = Math.min(source.capacity(), Math.max(need, 16));
                    source.position(0).limit(Math.min(limit, source.capacity()));
                    ByteBuffer converted = ByteBuffer.allocate(bpp)
                        .order(ByteOrder.LITTLE_ENDIAN);
                    GLFormatMap.convertRow(source, converted, 1, type, kind,
                        deviceFormat, nativeOrdinal);
                    byte[] produced = converted.array();
                    System.arraycopy(produced, 0, pattern, 0, Math.min(bpp, produced.length));
                } catch (RuntimeException ignored) {
                    // Fall back to a zero fill when the supplied clear value
                    // cannot be decoded; a zeroed range is still valid GL data.
                }
            }
        }
        CommandEncoder encoder = null;
        try {
            encoder = encoder();
        } catch (RuntimeException ignored) {
        }
        int chunk = (int) Math.min(size, 64 * 1024);
        byte[] bytes = new byte[chunk];
        for (int i = 0; i < chunk; ++i) {
            bytes[i] = pattern[i % bpp];
        }
        ByteBuffer source = ByteBuffer.wrap(bytes);
        long written = 0;
        while (written < size) {
            int length = (int) Math.min(chunk, size - written);
            source.clear().limit(length);
            long at = offset + written;
            ByteBuffer mirror = buffer.mirrorView(at, length);
            if (mirror != null) {
                mirror.put(source.duplicate());
            }
            if (encoder != null) {
                source.clear().limit(length);
                encoder.writeToBuffer(
                    new GpuBufferSlice(buffer.buffer, at, length), source.duplicate());
            }
            written += length;
        }
        buffer.stagedCopySource = null;
    }

    public void clearNamedBufferSubData(
        int bufferId, int internalFormat, long offset, long size,
        int format, int type, @Nullable ByteBuffer data) {
        CompatBuffer buffer = namedBuffer(bufferId);
        if (buffer == null) {
            return;
        }
        clearBufferSubData(buffer, internalFormat, offset, size, format, type, data);
    }

    public void clearNamedBufferData(
        int bufferId, int internalFormat, int format, int type,
        @Nullable ByteBuffer data) {
        CompatBuffer buffer = namedBuffer(bufferId);
        if (buffer == null) {
            return;
        }
        clearBufferSubData(buffer, internalFormat, 0, buffer.byteSize, format, type, data);
    }

    /**
     * glGetBufferSubData / glGetNamedBufferSubData: copies a buffer range to
     * client memory using the CPU mirror when present, otherwise a native
     * readback of the D3D11 resource.
     */
    public void getNamedBufferSubData(int bufferId, long offset, @Nullable ByteBuffer out) {
        CompatBuffer buffer = namedBuffer(bufferId);
        if (buffer == null) {
            return;
        }
        getBufferSubData(buffer, offset, out);
    }

    public void getBufferSubData(
        @Nullable CompatBuffer buffer, long offset, @Nullable ByteBuffer out) {
        if (buffer == null) {
            GLError.raise(GLError.INVALID_OPERATION);
            return;
        }
        int length = out == null ? 0 : out.remaining();
        if (offset < 0 || offset > buffer.byteSize
            || length > buffer.byteSize - offset) {
            GLError.raise(GLError.INVALID_VALUE);
            return;
        }
        if (buffer.buffer == null) {
            GLError.raise(GLError.INVALID_OPERATION);
            return;
        }
        if (length == 0) {
            return;
        }
        syncMappedBeforeUse(buffer);
        ByteBuffer destination = out.duplicate();
        ByteBuffer mirror = buffer.mirrorView(offset, length);
        if (mirror != null) {
            destination.put(mirror.duplicate());
            return;
        }
        ByteBuffer read = GlCompatService.readBufferBytes(buffer.buffer, offset, length);
        if (read != null) {
            read.position(0);
            read.limit(length);
            destination.put(read);
            return;
        }
        GlCompatLog.warnOnce(
            "bufread" + buffer.id,
            "buffer #{} has no CPU-readable shadow; glGetBufferSubData returned zeros",
            buffer.id);
        for (int i = 0; i < length; ++i) {
            destination.put((byte) 0);
        }
    }

    public void clearBufferData(
        int target, int internalFormat, CompatBuffer buffer, int format, int type,
        @Nullable ByteBuffer data) {
        if (buffer == null) {
            GLError.raise(GLError.INVALID_OPERATION);
            return;
        }
        clearBufferSubData(buffer, internalFormat, 0, buffer.byteSize, format, type, data);
    }

    public int getBufferParameteri(int target, CompatBuffer buffer, int pname) {
        if (buffer == null) {
            GLError.raise(GLError.INVALID_OPERATION);
            return 0;
        }
        return queryBufferParameter(buffer, pname);
    }

    public int getNamedBufferParameteri(int bufferId, int pname) {
        CompatBuffer buffer = namedBuffer(bufferId);
        return buffer == null ? 0 : queryBufferParameter(buffer, pname);
    }

    public long getBufferParameteri64(int target, @Nullable CompatBuffer buffer, int pname) {
        if (buffer == null) {
            GLError.raise(GLError.INVALID_OPERATION);
            return 0L;
        }
        return queryBufferParameter64(buffer, pname);
    }

    public long getNamedBufferParameteri64(int bufferId, int pname) {
        CompatBuffer buffer = namedBuffer(bufferId);
        return buffer == null ? 0L : queryBufferParameter64(buffer, pname);
    }

    private long queryBufferParameter64(CompatBuffer buffer, int pname) {
        BufferMapping mapping = this.openMappings.get(buffer);
        return switch (pname) {
            case 0x8764 -> buffer.byteSize;                                   // BUFFER_SIZE
            case 0x8765 -> buffer.glUsage;                                    // BUFFER_USAGE
            case 0x88BB -> mapping != null                                   // BUFFER_ACCESS
                ? mappingAccessEnum(mapping.accessFlags)
                : (buffer.immutable && (buffer.storageFlags & 0x0003) != 0
                    ? mappingAccessEnum(buffer.storageFlags) : GL_READ_WRITE);
            case 0x911F -> mapping != null ? mapping.accessFlags             // ACCESS_FLAGS
                : (buffer.immutable ? (buffer.storageFlags & 0x0003) : 0x0003);
            case 0x88BC -> mapping != null ? 1 : 0;                           // MAPPED
            case 0x9120 -> mapping != null ? mapping.size : 0;                // MAP_LENGTH
            case 0x9121 -> mapping != null ? mapping.offset : 0;              // MAP_OFFSET
            case 0x821F -> buffer.immutable ? 1 : 0;                          // IMMUTABLE_STORAGE
            case 0x8220 -> buffer.immutable ? buffer.storageFlags : 0;        // STORAGE_FLAGS
            default -> {
                GLError.raise(GLError.INVALID_ENUM);
                yield 0L;
            }
        };
    }

    private int queryBufferParameter(CompatBuffer buffer, int pname) {
        BufferMapping mapping = this.openMappings.get(buffer);
        return switch (pname) {
            case 0x8764 -> (int) Math.min(buffer.byteSize, Integer.MAX_VALUE); // BUFFER_SIZE
            case 0x8765 -> buffer.glUsage;                                     // BUFFER_USAGE
            case 0x88BB -> mapping != null                                // BUFFER_ACCESS
                ? mappingAccessEnum(mapping.accessFlags)
                : (buffer.immutable && (buffer.storageFlags & 0x0003) != 0
                    ? mappingAccessEnum(buffer.storageFlags) : GL_READ_WRITE);
            case 0x911F -> mapping != null ? mapping.accessFlags               // ACCESS_FLAGS
                : (buffer.immutable ? (buffer.storageFlags & 0x0003) : 0x0003);
            case 0x88BC -> mapping != null ? 1 : 0;                           // MAPPED
            case 0x9120 -> mapping != null ? (int) Math.min(mapping.size, Integer.MAX_VALUE) : 0; // MAP_LENGTH
            case 0x9121 -> mapping != null ? (int) Math.min(mapping.offset, Integer.MAX_VALUE) : 0; // MAP_OFFSET
            case 0x821F -> buffer.immutable ? 1 : 0;                          // IMMUTABLE_STORAGE
            case 0x8220 -> buffer.immutable ? buffer.storageFlags : 0;        // STORAGE_FLAGS
            default -> {
                GLError.raise(GLError.INVALID_ENUM);
                yield 0;
            }
        };
    }

    private static int mappingAccessEnum(int flags) {
        boolean read = (flags & 0x0001) != 0;
        boolean write = (flags & 0x0002) != 0;
        if (read && write) {
            return GL_READ_WRITE;
        }
        if (read) {
            return GL_READ_ONLY;
        }
        if (write) {
            return GL_WRITE_ONLY;
        }
        return GL_READ_ONLY;
    }

    /** glCopyBufferSubData: device-to-device copy between bound buffers. */
    public void copyBufferSubData(
        CompatBuffer source, CompatBuffer destination,
        long readOffset, long writeOffset, long size) {
        if (source == null || destination == null
            || size < 0 || readOffset < 0 || writeOffset < 0
            || readOffset > source.byteSize || size > source.byteSize - readOffset
            || writeOffset > destination.byteSize || size > destination.byteSize - writeOffset) {
            GLError.raise(GLError.INVALID_VALUE);
            return;
        }
        // A zero-length copy is a valid no-op even when either GL buffer has
        // no data store (a temporary upload store can be resized to zero
        // after its copies have been queued).
        if (size == 0) {
            return;
        }
        // Publish any pending mapped writes on both sides so the copy sees
        // current bytes and the destination mapping snapshot stays coherent.
        syncMappedBeforeUse(source);
        syncMappedBeforeUse(destination);
        CommandEncoder encoder = encoder();
        if (encoder == null || source.buffer == null || destination.buffer == null) {
            GLError.raise(GLError.INVALID_VALUE);
            return;
        }
        // A mirrored destination would otherwise regain the pre-copy bytes on
        // its next mapping refresh. Both sides must be mirrored for this to be
        // observable; a native source is refreshed lazily when it is mapped.
        ByteBuffer sourceMirror = source.mirrorView(readOffset, size);
        ByteBuffer destinationMirror = destination.mirrorView(writeOffset, size);
        if (sourceMirror != null && destinationMirror != null) {
            destinationMirror.put(sourceMirror);
        }
        // The copy overwrites part of the destination, so its retained
        // glBufferData payload no longer describes the buffer.
        destination.stagedCopySource = null;
        // Streaming copy sources still have their client bytes in hand: the
        // payload was uploaded from CPU memory and has not been written since.
        // Uploading it into the destination is one memcpy where
        // CommandEncoder.copyToBuffer is a full device-to-device copy pass, and
        // a temporary upload store makes this the dominant native cost on a
        // software rasterizer. A mapped destination keeps the device copy:
        // its range is owned by the client until glUnmapBuffer.
        ByteBuffer staged = source.stagedCopyView(readOffset, size);
        if (staged != null && !this.openMappings.containsKey(destination)) {
            // CommandEncoder.writeToBuffer(destination, bytes): slice first,
            // then the client bytes that fill it.
            encoder.writeToBuffer(
                new GpuBufferSlice(destination.buffer, writeOffset, size), staged);
            noteStagedCopy(size);
            return;
        }
        // CommandEncoder.copyToBuffer(source, destination): the first slice is
        // the read side. Swapping these silently copies the (usually stale)
        // destination back into the staging source, which can leave freshly
        // uploaded geometry empty.
        encoder.copyToBuffer(
            new GpuBufferSlice(source.buffer, readOffset, size),
            new GpuBufferSlice(destination.buffer, writeOffset, size));
        noteDeviceCopy();
    }

    private long stagedCopies;
    private long stagedCopyBytes;
    private long deviceCopies;
    /** Whether the one-shot immutable-storage notice has been logged. */
    private boolean loggedBufferStorage;

    /**
     * Copy-path counters. Logging one line per 1024 copies reports whether the
     * retained-bytes path is active without affecting the draw path.
     */
    private void noteStagedCopy(long bytes) {
        ++this.stagedCopies;
        this.stagedCopyBytes += bytes;
        if (this.stagedCopies == 1) {
            GlCompatLog.info(
                "buffer copy: serving glCopyBufferSubData from retained client bytes ({} B)",
                bytes);
        }
        logCopyTotals();
    }

    private void noteDeviceCopy() {
        ++this.deviceCopies;
        logCopyTotals();
    }

    private void logCopyTotals() {
        long total = this.stagedCopies + this.deviceCopies;
        if (total <= 0 || total % 1024 != 0) {
            return;
        }
        GlCompatLog.info(
            "buffer copies: {} from client bytes ({} MiB), {} device copies",
            this.stagedCopies, this.stagedCopyBytes / (1024 * 1024), this.deviceCopies);
    }

    // ---- uniforms ---------------------------------------------------------

    public int getUniformLocation(CompatProgram program, String name) {
        GlCompatService.GlComputeHandle compute = program.computeHandle;
        if (compute != null) {
            int offset = compute.uniformOffset(name);
            if (offset >= 0) {
                return offset;
            }
            int imageIndex = compute.imageNames().indexOf(name);
            if (imageIndex >= 0) {
                return IMAGE_LOCATION_BASE + imageIndex;
            }
            int computeSampler = compute.samplerNames().indexOf(name);
            return computeSampler >= 0 ? 1_000_000 + computeSampler : -1;
        }
        GlProgramHandle handle = program.handle;
        if (handle == null) {
            return -1;
        }
        int offset = handle.uniformOffset(name);
        if (offset >= 0) {
            return offset;
        }
        // samplers get pseudo-locations above uniform bytes
        int samplerIndex = handle.samplerNames().indexOf(name);
        return samplerIndex >= 0 ? 1_000_000 + samplerIndex : -1;
    }

    public int getAttribLocation(CompatProgram program, String name) {
        Integer location = program.attributeLocations.get(name);
        return location == null ? -1 : location;
    }

    public void uniformBytes(CompatProgram program, int location, byte[] bytes, int length) {
        if (location < 0 || location >= 1_000_000) {
            return;
        }
        program.ensureScratch(location + length);
        System.arraycopy(bytes, 0, program.uniformScratch, location, length);
        program.uniformBytes = Math.max(program.uniformBytes, location + length);
        program.uniformDirty = true;
    }

    public void uniformSamplerUnit(CompatProgram program, int location, int unit) {
        if (location >= IMAGE_LOCATION_BASE) {
            int imageIndex = location - IMAGE_LOCATION_BASE;
            GlCompatService.GlComputeHandle compute = program.computeHandle;
            if (compute != null && imageIndex >= 0 && imageIndex < compute.imageNames().size()) {
                program.imageUnits.put(compute.imageNames().get(imageIndex), unit);
            }
            return;
        }
        int samplerIndex = location - 1_000_000;
        GlCompatService.GlComputeHandle compute = program.computeHandle;
        if (compute != null) {
            if (samplerIndex >= 0 && samplerIndex < compute.samplerNames().size()) {
                program.samplerUnits.put(compute.samplerNames().get(samplerIndex), unit);
            }
            return;
        }
        GlProgramHandle handle = program.handle;
        if (handle != null && samplerIndex >= 0 && samplerIndex < handle.samplerNames().size()) {
            program.samplerUnits.put(handle.samplerNames().get(samplerIndex), unit);
        }
    }

    // ---- compute ----------------------------------------------------------

    /** glBindImageTexture: records a texture as a storage image for this unit. */
    public void bindImageTexture(
        int unit, int textureId, int level, boolean layered, int layer, int access, int format) {
        if (unit < 0) {
            GLError.raise(GLError.INVALID_VALUE);
            return;
        }
        this.imageBindings.put(
            unit, new ImageBinding(textureId, Math.max(0, level), layered, layer, access, format));
    }

    /** GL memory barriers are implicit on the D3D11 immediate context. */
    public void memoryBarrier(int barriers) {
        // D3D11 serializes commands on one immediate context and unbinds every
        // UAV at the end of a dispatch, so no explicit barrier object exists.
    }

    /** GL_COMPUTE_WORK_GROUP_SIZE, written into a caller int[3]. */
    public int[] computeWorkGroupSize(CompatProgram program) {
        if (program == null || program.computeHandle == null) {
            return new int[] {0, 0, 0};
        }
        return program.computeHandle.broadcastsWorkGroupSize();
    }

    /**
     * glDispatchCompute. Resolves the program's sampler units and storage-image
     * units against the GL texture bindings, snapshots any texture that is
     * sampled and written in the same dispatch, then runs the native CS.
     */
    public void dispatchCompute(int groupsX, int groupsY, int groupsZ) {
        CompatProgram program = this.programs.get(this.currentProgram);
        if (program == null || !program.linked || program.computeHandle == null) {
            GLError.raise(GLError.INVALID_OPERATION);
            return;
        }
        if (groupsX < 0 || groupsY < 0 || groupsZ < 0) {
            GLError.raise(GLError.INVALID_VALUE);
            return;
        }
        if (groupsX == 0 || groupsY == 0 || groupsZ == 0) {
            return;
        }
        GpuDevice device = device();
        if (device == null) {
            return;
        }
        GlCompatService.GlComputeHandle handle = program.computeHandle;
        // A render pass holds render-target/SRV state that conflicts with UAV
        // binding. Close it before the dispatch; the next draw reopens it.
        closePass();

        List<GpuTextureView> views = new ArrayList<>();
        List<Integer> viewSlots = new ArrayList<>();
        List<GpuSampler> samplers = new ArrayList<>();
        List<Integer> samplerSlots = new ArrayList<>();
        for (String name : handle.samplerNames()) {
            int slot = handle.samplerSlot(name);
            if (slot < 0) {
                continue;
            }
            Integer unit = program.samplerUnits.get(name);
            if (unit == null) {
                unit = 0;
            }
            CompatTexture texture = boundTextureForUnit(unit, true);
            if (texture == null || !texture.defined || texture.gpuTexture() == null) {
                GlCompatLog.warnOnce(
                    "compute-sampler" + name,
                    "no texture bound for compute sampler '{}' (unit {}); binding skipped",
                    name, unit);
                continue;
            }
            GpuTextureView view = texture.samplingView(device);
            GpuSampler sampler = null;
            Integer samplerObjectId = this.unitSampler.get(unit);
            if (samplerObjectId != null) {
                sampler = samplerForBinding(device, samplerObjectId, texture);
            }
            if (sampler == null) {
                sampler = texture.sampler(device);
            }
            if (view != null && sampler != null) {
                views.add(view);
                viewSlots.add(slot);
                samplers.add(sampler);
                samplerSlots.add(slot);
            }
        }

        List<GpuTexture> images = new ArrayList<>();
        List<Integer> imageSlots = new ArrayList<>();
        List<Integer> imageMips = new ArrayList<>();
        List<Integer> imageLayers = new ArrayList<>();
        for (String name : handle.imageNames()) {
            int slot = handle.imageSlot(name);
            if (slot < 0) {
                continue;
            }
            Integer unit = program.imageUnits.get(name);
            if (unit == null) {
                GlCompatLog.warnOnce(
                    "compute-image-unit" + name,
                    "compute image '{}' has no image unit assigned; binding skipped", name);
                continue;
            }
            ImageBinding binding = this.imageBindings.get(unit);
            if (binding == null) {
                GlCompatLog.warnOnce(
                    "compute-image-bind" + name,
                    "compute image '{}' (unit {}) has no glBindImageTexture; binding skipped",
                    name, unit);
                continue;
            }
            CompatTexture texture = resolveTexture(binding.textureId());
            GpuTexture imageStorage = texture == null ? null : texture.gpuTexture();
            if (texture == null || !texture.defined || imageStorage == null) {
                GlCompatLog.warnOnce(
                    "compute-image-tex" + name,
                    "compute image '{}' references an undefined texture", name);
                continue;
            }
            images.add(imageStorage);
            imageSlots.add(slot);
            imageMips.add(texture.viewBaseMip + binding.level());
            imageLayers.add(binding.layered() ? -1 : binding.layer());
        }

        if (!images.isEmpty() && !views.isEmpty()) {
            java.util.IdentityHashMap<GpuTexture, GpuTextureView> snapshots =
                new java.util.IdentityHashMap<>();
            for (int i = 0; i < views.size(); ++i) {
                GpuTextureView view = views.get(i);
                if (view.baseMipLevel() != 0 || !images.contains(view.texture())) {
                    continue;
                }
                GpuTextureView snapshot = snapshots.get(view.texture());
                if (snapshot == null) {
                    snapshot = GlCompatService.snapshotTexture(view.texture());
                    if (snapshot != null) {
                        snapshots.put(view.texture(), snapshot);
                    }
                }
                if (snapshot != null) {
                    views.set(i, snapshot);
                }
            }
        }

        int[] viewSlotArray = new int[viewSlots.size()];
        for (int i = 0; i < viewSlotArray.length; ++i) {
            viewSlotArray[i] = viewSlots.get(i);
        }
        int[] samplerSlotArray = new int[samplerSlots.size()];
        for (int i = 0; i < samplerSlotArray.length; ++i) {
            samplerSlotArray[i] = samplerSlots.get(i);
        }
        int[] imageSlotArray = new int[imageSlots.size()];
        int[] imageMipArray = new int[imageMips.size()];
        int[] imageLayerArray = new int[imageLayers.size()];
        for (int i = 0; i < imageSlotArray.length; ++i) {
            imageSlotArray[i] = imageSlots.get(i);
            imageMipArray[i] = imageMips.get(i);
            imageLayerArray[i] = imageLayers.get(i);
        }
        boolean ok = GlCompatService.dispatchCompute(
            handle,
            program.uniformScratch,
            program.uniformBytes,
            views.toArray(new GpuTextureView[0]),
            viewSlotArray,
            samplers.toArray(new GpuSampler[0]),
            samplerSlotArray,
            images.toArray(new GpuTexture[0]),
            imageSlotArray,
            imageMipArray,
            imageLayerArray,
            groupsX, groupsY, groupsZ);
        if (!ok) {
            GlCompatLog.warnOnce(
                "compute-dispatch" + handle.id(),
                "compute dispatch for program #{} failed (groups {}x{}x{})",
                handle.id(), groupsX, groupsY, groupsZ);
        }
    }

    // ---- draws ------------------------------------------------------------

    private static boolean validPrimitiveMode(int mode) {
        return switch (mode) {
            case 0x0000, 0x0001, 0x0002, 0x0003, 0x0004, 0x0005, 0x0006, 0x0007,
                0x0008, 0x0009, 0x000A, 0x000B, 0x000C, 0x000D, 0x000E -> true;
            default -> false;
        };
    }

    /**
     * Returns the active native draw sink when the bound program is the engine
     * program matching the sink's pipeline. Null for ordinary compat draws.
     */
    /** Packed command storage for a batched engine-sink multi-draw. */
    private int[] sinkBatchScratch(int commandCount, int intsPerCommand) {
        int needed = commandCount * intsPerCommand;
        int[] scratch = this.sinkBatchScratch;
        if (scratch.length < needed) {
            scratch = new int[Math.max(needed, 64)];
            this.sinkBatchScratch = scratch;
        }
        return scratch;
    }

    private GlCompatService.@Nullable EngineDrawSink engineDrawSinkForProgram() {
        GlCompatService.EngineDrawSink sink = GlCompatService.engineDrawSink();
        if (sink == null) {
            return null;
        }
        RenderPipeline pipeline = this.engineProgramPipelines.get(this.currentProgram);
        if (pipeline == null || !sink.acceptsPipeline(pipeline)) {
            return null;
        }
        return sink;
    }

    public void drawArrays(int mode, int first, int count) {
        drawArraysInstanced(mode, first, count, 1);
    }

    public void drawArraysInstanced(int mode, int first, int count, int instances) {
        if (!validPrimitiveMode(mode)) {
            GLError.raise(GLError.INVALID_ENUM);
            return;
        }
        if (count < 0 || instances < 0) {
            GLError.raise(GLError.INVALID_VALUE);
            return;
        }
        if (count == 0 || instances == 0) {
            return;
        }
        GlCompatService.EngineDrawSink sink = this.engineDrawSinkForProgram();
        if (sink != null) {
            sink.drawArrays(mode, first, count, instances);
            this.frameDraws++;
            recordProgramDraw(1);
            return;
        }
        RenderPass pass = beginDraw(mode, 0);
        if (pass == null) {
            return;
        }
        emitDraw(pass, first, count, instances);
        this.frameDraws++;
        recordProgramDraw(1);
    }

    private void emitDraw(RenderPass pass, int first, int count, int instances) {
        if (pass instanceof Dx11InstancedRenderPass instanced) {
            instanced.drawInstanced(first, count, instances);
        } else if (instances <= 1) {
            pass.draw(first, count);
        } else {
            GlCompatLog.warnOnce(
                "instanced-fallback",
                "render pass does not support instanced draws; repeating {} instances",
                instances);
            for (int i = 0; i < instances; ++i) {
                pass.draw(first, count);
            }
        }
    }

    public void drawElements(int mode, int count, int type, int baseVertex, int instances) {
        drawElements(mode, count, type, 0L, baseVertex, instances);
    }

    public void drawElements(
        int mode, int count, int type, long firstIndexBytes, int baseVertex, int instances) {
        int firstIndex;
        if (firstIndexBytes < 0 || firstIndexBytes % indexSize(type) != 0) {
            if (firstIndexBytes < 0) {
                GLError.raise(GLError.INVALID_VALUE);
                return;
            }
        }
        firstIndex = (int) (firstIndexBytes / indexSize(type));
        drawElementsCore(mode, count, type, firstIndex, baseVertex, instances);
    }

    /** Draws indexed geometry using an index count (not a byte offset). */
    public void drawElementsCore(
        int mode, int count, int type, int firstIndex, int baseVertex, int instances) {
        if (!validPrimitiveMode(mode)) {
            GLError.raise(GLError.INVALID_ENUM);
            return;
        }
        if (!validIndexType(type)) {
            GLError.raise(GLError.INVALID_ENUM);
            return;
        }
        if (count < 0 || instances < 0) {
            GLError.raise(GLError.INVALID_VALUE);
            return;
        }
        if (count == 0 || instances == 0) {
            return;
        }
        if (type == GLFormatMap.GL_UNSIGNED_BYTE) {
            GlCompatLog.warnOnce(
                "ubyteindices",
                "GL_UNSIGNED_BYTE element indices are not supported by D3D11; draw skipped");
            GLError.raise(GLError.INVALID_OPERATION);
            return;
        }
        GlCompatService.EngineDrawSink sink = this.engineDrawSinkForProgram();
        if (sink != null) {
            sink.drawIndexed(mode, type, count, firstIndex, baseVertex, instances);
            this.frameDraws++;
            recordProgramDraw(1);
            return;
        }
        if (indexBufferId(this.currentVertexArray) == null
            && indexBufferForCurrentArray() == null) {
            GlCompatLog.warnOnce(
                "noindexbuf", "indexed draw without an element-array buffer; skipped");
            GLError.raise(GLError.INVALID_OPERATION);
            return;
        }
        RenderPass pass = beginDraw(mode, type);
        if (pass == null) {
            return;
        }
        pass.drawIndexed(baseVertex, firstIndex, count, instances);
        this.frameDraws++;
        recordProgramDraw(1);
    }

    /**
     * Client-memory indexed draw: stages the index bytes into a private
     * streaming element buffer, draws from it, and restores the VAO's previous
     * element-buffer binding.  D3D11 has no 8-bit index format, so unsigned
     * byte indices are widened to unsigned shorts.
     */
    public void drawElementsClient(
        int mode, int count, int type, @Nullable ByteBuffer indices,
        int baseVertex, int instances) {
        if (!validPrimitiveMode(mode)) {
            GLError.raise(GLError.INVALID_ENUM);
            return;
        }
        if (!validIndexType(type)) {
            GLError.raise(GLError.INVALID_ENUM);
            return;
        }
        if (count < 0 || instances < 0) {
            GLError.raise(GLError.INVALID_VALUE);
            return;
        }
        if (count == 0 || instances == 0) {
            return;
        }
        if (indices == null) {
            GLError.raise(GLError.INVALID_VALUE);
            return;
        }
        int unit = type == GLFormatMap.GL_UNSIGNED_INT ? 4
            : type == GLFormatMap.GL_UNSIGNED_BYTE ? 1 : 2;
        long needed = (long) count * unit;
        ByteBuffer source = indices.duplicate().order(ByteOrder.LITTLE_ENDIAN);
        if (needed > Integer.MAX_VALUE || source.remaining() < needed) {
            GLError.raise(GLError.INVALID_OPERATION);
            return;
        }
        int stagedType = type;
        ByteBuffer payload;
        if (type == GLFormatMap.GL_UNSIGNED_BYTE) {
            stagedType = GLFormatMap.GL_UNSIGNED_SHORT;
            payload = this.clientIndexStagingBuffer(count * 2);
            for (int i = 0; i < count; ++i) {
                payload.putShort((short) (source.get() & 0xFF));
            }
        } else if (type == GLFormatMap.GL_UNSIGNED_SHORT) {
            payload = this.clientIndexStagingBuffer(count * 2);
            source.limit(source.position() + count * 2);
            payload.put(source);
        } else {
            payload = this.clientIndexStagingBuffer(count * 4);
            source.limit(source.position() + count * 4);
            payload.put(source);
        }
        payload.flip();
        int stageId = this.clientIndexStagingId;
        if (stageId == 0 || !this.buffers.containsKey(stageId)) {
            stageId = genBuffer();
            this.clientIndexStagingId = stageId;
        }
        CompatBuffer stage = this.buffers.get(stageId);
        if (stage == null) {
            GLError.raise(GLError.OUT_OF_MEMORY);
            return;
        }
        bufferData(GL_ELEMENT_ARRAY_BUFFER, stage, payload.remaining(),
            payload.duplicate(), GL_STREAM_DRAW);
        CompatVertexArray vao = this.currentVertexArray;
        Integer previous = indexBufferId(vao);
        int previousId = previous == null ? 0 : previous;
        recordIndexBuffer(vao, stageId);
        try {
            drawElementsCore(mode, count, stagedType, 0, baseVertex, instances);
        } finally {
            recordIndexBuffer(vao, previousId);
        }
    }

    /** Cleared, little-endian client-index staging buffer with at least {@code bytes} capacity. */
    private ByteBuffer clientIndexStagingBuffer(int bytes) {
        ByteBuffer buffer = this.clientIndexStagingBytes;
        if (buffer == null || buffer.capacity() < bytes) {
            int capacity = Math.max(bytes, 4096);
            buffer = ByteBuffer.allocate(capacity).order(ByteOrder.LITTLE_ENDIAN);
            this.clientIndexStagingBytes = buffer;
        }
        buffer.clear();
        return buffer;
    }

    private static boolean validIndexType(int type) {
        return type == GLFormatMap.GL_UNSIGNED_BYTE
            || type == GLFormatMap.GL_UNSIGNED_SHORT
            || type == GLFormatMap.GL_UNSIGNED_INT;
    }

    /**
     * Reads a draw command block either from the bound
     * {@code GL_DRAW_INDIRECT_BUFFER} (where the GL argument is a byte offset)
     * or from client memory (where it is a native pointer).  The returned
     * buffer is a little-endian heap copy so it stays valid after any native
     * mapping is released.
     */
    private @Nullable ByteBuffer readIndirectBlock(long offsetOrAddress, long bytes) {
        if (bytes <= 0 || bytes > Integer.MAX_VALUE) {
            GLError.raise(GLError.INVALID_VALUE);
            return null;
        }
        int length = (int) bytes;
        CompatBuffer indirect = boundBuffer(GL_DRAW_INDIRECT_BUFFER);
        if (indirect != null) {
            if (indirect.buffer == null) {
                GLError.raise(GLError.INVALID_OPERATION);
                return null;
            }
            if (offsetOrAddress < 0 || offsetOrAddress > indirect.byteSize
                || bytes > indirect.byteSize - offsetOrAddress) {
                GLError.raise(GLError.INVALID_VALUE);
                return null;
            }
            syncMappedBeforeUse(indirect);
            ByteBuffer copy = GlCompatService.readBufferBytes(
                indirect.buffer, offsetOrAddress, length);
            if (copy == null) {
                ByteBuffer mirror = indirect.mirrorView(offsetOrAddress, length);
                if (mirror != null) {
                    copy = ByteBuffer.allocate(length).order(ByteOrder.LITTLE_ENDIAN);
                    copy.put(mirror.duplicate());
                    copy.flip();
                }
            }
            if (copy == null) {
                GlCompatLog.warnOnce(
                    "indirectread" + indirect.id,
                    "cannot read indirect draw command from buffer #{} (no readable shadow); "
                        + "draw skipped",
                    indirect.id);
                return null;
            }
            return copy.order(ByteOrder.LITTLE_ENDIAN);
        }
        if (offsetOrAddress == 0L) {
            GLError.raise(GLError.INVALID_VALUE);
            return null;
        }
        return org.lwjgl.system.MemoryUtil.memByteBuffer(offsetOrAddress, length)
            .duplicate().order(ByteOrder.LITTLE_ENDIAN);
    }

    private void warnBaseInstance(String call, int baseInstance) {
        if (baseInstance != 0) {
            GlCompatLog.warnOnce(
                "baseinstance-" + call,
                "{} baseInstance={} is not representable in D3D11; drawn as baseInstance 0",
                call, baseInstance);
        }
    }

    public void drawArraysIndirect(int mode, long indirect) {
        if (!validPrimitiveMode(mode)) {
            GLError.raise(GLError.INVALID_ENUM);
            return;
        }
        ByteBuffer command = readIndirectBlock(indirect, 16L);
        if (command == null) {
            return;
        }
        int count = command.getInt(0);
        int primCount = command.getInt(4);
        int first = command.getInt(8);
        int baseInstance = command.getInt(12);
        if (count == 0 || primCount == 0) {
            return;
        }
        warnBaseInstance("glDrawArraysIndirect", baseInstance);
        GlCompatService.EngineDrawSink sink = this.engineDrawSinkForProgram();
        if (sink != null) {
            sink.drawArrays(mode, first, count, primCount);
            this.frameDraws++;
            recordProgramDraw(1);
            return;
        }
        RenderPass pass = beginDraw(mode, 0);
        if (pass == null) {
            return;
        }
        emitDraw(pass, first, count, primCount);
        this.frameDraws++;
        recordProgramDraw(1);
    }

    public void drawElementsIndirect(int mode, int type, long indirect) {
        if (!validPrimitiveMode(mode)) {
            GLError.raise(GLError.INVALID_ENUM);
            return;
        }
        if (!validIndexType(type)) {
            GLError.raise(GLError.INVALID_ENUM);
            return;
        }
        ByteBuffer command = readIndirectBlock(indirect, 20L);
        if (command == null) {
            return;
        }
        int count = command.getInt(0);
        int primCount = command.getInt(4);
        int firstIndex = command.getInt(8);
        int baseVertex = command.getInt(12);
        int baseInstance = command.getInt(16);
        if (count == 0 || primCount == 0) {
            return;
        }
        warnBaseInstance("glDrawElementsIndirect", baseInstance);
        drawElementsCore(mode, count, type, firstIndex, baseVertex, primCount);
    }

    public void multiDrawArraysIndirect(
        int mode, long indirect, int drawCount, int stride) {
        if (!validPrimitiveMode(mode)) {
            GLError.raise(GLError.INVALID_ENUM);
            return;
        }
        if (drawCount < 0 || stride < 0) {
            GLError.raise(GLError.INVALID_VALUE);
            return;
        }
        if (drawCount == 0) {
            return;
        }
        int step = stride == 0 ? 16 : stride;
        long bytes = (long) (drawCount - 1) * step + 16L;
        ByteBuffer block = readIndirectBlock(indirect, bytes);
        if (block == null) {
            return;
        }
        GlCompatService.EngineDrawSink sink = this.engineDrawSinkForProgram();
        if (sink != null) {
            int[] commands = this.sinkBatchScratch(drawCount, 3);
            int drawn = 0;
            for (int i = 0; i < drawCount; ++i) {
                int at = i * step;
                int count = block.getInt(at);
                int primCount = block.getInt(at + 4);
                int first = block.getInt(at + 8);
                int baseInstance = block.getInt(at + 12);
                if (count <= 0 || primCount <= 0) {
                    continue;
                }
                warnBaseInstance("glMultiDrawArraysIndirect", baseInstance);
                int out = drawn * 3;
                commands[out] = first;
                commands[out + 1] = count;
                commands[out + 2] = primCount;
                ++drawn;
            }
            if (drawn > 0) {
                sink.drawArraysBatch(mode, commands, drawn);
                this.frameDraws += drawn;
                recordProgramDraw(drawn);
            }
            return;
        }
        for (int i = 0; i < drawCount; ++i) {
            int at = i * step;
            int count = block.getInt(at);
            int primCount = block.getInt(at + 4);
            int first = block.getInt(at + 8);
            int baseInstance = block.getInt(at + 12);
            if (count == 0 || primCount == 0) {
                continue;
            }
            warnBaseInstance("glMultiDrawArraysIndirect", baseInstance);
            RenderPass pass = beginDraw(mode, 0);
            if (pass == null) {
                return;
            }
            emitDraw(pass, first, count, primCount);
            this.frameDraws++;
            recordProgramDraw(1);
        }
    }

    public void multiDrawElementsIndirect(
        int mode, int type, long indirect, int drawCount, int stride) {
        if (!validPrimitiveMode(mode)) {
            GLError.raise(GLError.INVALID_ENUM);
            return;
        }
        if (!validIndexType(type)) {
            GLError.raise(GLError.INVALID_ENUM);
            return;
        }
        if (drawCount < 0 || stride < 0) {
            GLError.raise(GLError.INVALID_VALUE);
            return;
        }
        if (drawCount == 0) {
            return;
        }
        int step = stride == 0 ? 20 : stride;
        long bytes = (long) (drawCount - 1) * step + 20L;
        ByteBuffer block = readIndirectBlock(indirect, bytes);
        if (block == null) {
            return;
        }
        GlCompatService.EngineDrawSink sink = this.engineDrawSinkForProgram();
        if (sink != null) {
            int[] commands = this.sinkBatchScratch(drawCount, 4);
            int drawn = 0;
            for (int i = 0; i < drawCount; ++i) {
                int at = i * step;
                int count = block.getInt(at);
                int primCount = block.getInt(at + 4);
                int firstIndex = block.getInt(at + 8);
                int baseVertex = block.getInt(at + 12);
                int baseInstance = block.getInt(at + 16);
                if (count <= 0 || primCount <= 0) {
                    continue;
                }
                warnBaseInstance("glMultiDrawElementsIndirect", baseInstance);
                int out = drawn * 4;
                commands[out] = firstIndex;
                commands[out + 1] = count;
                commands[out + 2] = baseVertex;
                commands[out + 3] = primCount;
                ++drawn;
            }
            if (drawn > 0) {
                sink.drawIndexedBatch(mode, type, commands, drawn);
                this.frameDraws += drawn;
                recordProgramDraw(drawn);
            }
            return;
        }
        for (int i = 0; i < drawCount; ++i) {
            int at = i * step;
            int count = block.getInt(at);
            int primCount = block.getInt(at + 4);
            int firstIndex = block.getInt(at + 8);
            int baseVertex = block.getInt(at + 12);
            int baseInstance = block.getInt(at + 16);
            if (count == 0 || primCount == 0) {
                continue;
            }
            warnBaseInstance("glMultiDrawElementsIndirect", baseInstance);
            drawElementsCore(mode, count, type, firstIndex, baseVertex, primCount);
        }
    }

    /**
     * glMultiDrawElementsBaseVertex with LWJGL buffer arguments.  Routes the
     * whole call through the engine draw sink as one native batch when a sink
     * is active, so per-command pass binding and JNI setup happen once instead
     * of once per sub-draw.  Without a sink the loop keeps the regular GL
     * draw path unchanged.
     */
    public void drawElementsMultiBaseVertex(
        int mode, java.nio.IntBuffer count, int type,
        org.lwjgl.PointerBuffer indices, java.nio.IntBuffer baseVertex) {
        if (count == null || indices == null || baseVertex == null) {
            return;
        }
        int draws = Math.min(count.remaining(), Math.min(indices.remaining(), baseVertex.remaining()));
        if (draws <= 0) {
            return;
        }
        int countPosition = count.position();
        int indexPosition = indices.position();
        int basePosition = baseVertex.position();
        GlCompatService.EngineDrawSink sink = this.engineDrawSinkForProgram();
        if (sink == null) {
            for (int i = 0; i < draws; ++i) {
                long firstIndexBytes = indices.get(indexPosition + i);
                drawElements(
                    mode,
                    count.get(countPosition + i),
                    type,
                    firstIndexBytes,
                    baseVertex.get(basePosition + i),
                    1);
            }
            return;
        }
        if (!validPrimitiveMode(mode)) {
            GLError.raise(GLError.INVALID_ENUM);
            return;
        }
        if (!validIndexType(type)) {
            GLError.raise(GLError.INVALID_ENUM);
            return;
        }
        int indexSize = indexSize(type);
        int[] commands = this.sinkBatchScratch(draws, 4);
        int drawn = 0;
        for (int i = 0; i < draws; ++i) {
            int commandCount = count.get(countPosition + i);
            long firstIndexBytes = indices.get(indexPosition + i);
            int commandBase = baseVertex.get(basePosition + i);
            if (commandCount < 0 || firstIndexBytes < 0) {
                GLError.raise(GLError.INVALID_VALUE);
                continue;
            }
            if (commandCount == 0) {
                continue;
            }
            int out = drawn * 4;
            commands[out] = (int) (firstIndexBytes / indexSize);
            commands[out + 1] = commandCount;
            commands[out + 2] = commandBase;
            commands[out + 3] = 1;
            ++drawn;
        }
        if (drawn > 0) {
            sink.drawIndexedBatch(mode, type, commands, drawn);
            this.frameDraws += drawn;
            recordProgramDraw(drawn);
        }
    }

    /**
     * glMultiDrawElementsBaseVertex: one draw call per command in the batch,
     * using the same pipeline/pass. The pointer arrays are client memory in the
     * exact layout GL expects: counts (int[]), index byte offsets
     * (pointer[]), and base vertices (int[]).
     */
    public void drawElementsMulti(
        int mode, int type, long pCount, long pIndices, int drawCount, long pBaseVertex) {
        if (drawCount <= 0 || pCount == 0L || pIndices == 0L || pBaseVertex == 0L) {
            return;
        }
        int indexSize = indexSize(type);
        GlCompatService.EngineDrawSink sink = this.engineDrawSinkForProgram();
        if (sink != null) {
            int[] commands = this.sinkBatchScratch(drawCount, 4);
            int drawn = 0;
            for (int i = 0; i < drawCount; ++i) {
                int count = org.lwjgl.system.MemoryUtil.memGetInt(
                    pCount + (long) i * Integer.BYTES);
                long byteOffset = org.lwjgl.system.MemoryUtil.memGetAddress(
                    pIndices + (long) i * org.lwjgl.system.Pointer.POINTER_SIZE);
                int baseVertex = org.lwjgl.system.MemoryUtil.memGetInt(
                    pBaseVertex + (long) i * Integer.BYTES);
                if (count <= 0) {
                    continue;
                }
                int out = drawn * 4;
                commands[out] = (int) (byteOffset / indexSize);
                commands[out + 1] = count;
                commands[out + 2] = baseVertex;
                commands[out + 3] = 1;
                ++drawn;
            }
            if (drawn > 0) {
                sink.drawIndexedBatch(mode, type, commands, drawn);
                this.frameDraws += drawn;
                recordProgramDraw(drawn);
            }
            return;
        }
        RenderPass pass = beginDraw(mode, type);
        if (pass == null) {
            return;
        }
        boolean diagnose = this.multiDrawDiagnosticsLogged.add(this.currentProgram);
        StringBuilder text = diagnose
            ? new StringBuilder("multi-draw batch (once per program): program=#")
                .append(this.currentProgram)
                .append(" commands=").append(drawCount)
                .append(" type=0x").append(Integer.toHexString(type))
                .append(" indexSize=").append(indexSize)
            : null;
        CompatVertexArray vao = this.currentVertexArray;
        Integer indexBufferId = vao == null ? null : indexBufferId(vao);
        CompatBuffer indexBuffer = indexBufferId == null ? null : this.buffers.get(indexBufferId);
        for (int i = 0; i < drawCount; ++i) {
            int count = org.lwjgl.system.MemoryUtil.memGetInt(
                pCount + (long) i * Integer.BYTES);
            long byteOffset = org.lwjgl.system.MemoryUtil.memGetAddress(
                pIndices + (long) i * org.lwjgl.system.Pointer.POINTER_SIZE);
            int baseVertex = org.lwjgl.system.MemoryUtil.memGetInt(
                pBaseVertex + (long) i * Integer.BYTES);
            if (text != null && i < 8) {
                text.append("\n  cmd[").append(i).append("] firstByte=").append(byteOffset)
                    .append(" firstIndex=").append(byteOffset / indexSize)
                    .append(" count=").append(count)
                    .append(" baseVertex=").append(baseVertex);
            }
            if (indexBuffer != null && byteOffset >= 0
                && byteOffset + (long) count * indexSize > indexBuffer.byteSize) {
                GlCompatLog.warnOnce(
                    "multirange" + this.currentProgram + i,
                    "multi-draw command {} on program #{} reads {} bytes past index buffer #{} ({} bytes)",
                    i, this.currentProgram,
                    byteOffset + (long) count * indexSize - indexBuffer.byteSize,
                    indexBuffer.id, indexBuffer.byteSize);
            }
            pass.drawIndexed(baseVertex, (int) (byteOffset / indexSize), count, 1);
        }
        if (text != null) {
            GlCompatLog.info(text.toString());
        }
        this.frameDraws += drawCount;
        recordProgramDraw(drawCount);
    }

    private static int indexSize(int type) {
        return type == GLFormatMap.GL_UNSIGNED_INT ? Integer.BYTES : Short.BYTES;
    }

    /** Counts compat draws against the currently bound program for the census. */
    private void recordProgramDraw(int count) {
        if (!this.probes || count <= 0 || this.currentProgram == 0) {
            return;
        }
        this.frameDrawsByProgram.merge(this.currentProgram, count, Integer::sum);
    }

    /**
     * Shared draw setup: resolves the program, the vertex layout, the target
     * and state into a cached pipeline, and opens a render pass. Returns null
     * when the draw cannot execute (an error has been raised).
     */
    private @Nullable RenderPass beginDraw(int mode, int indexTypeGL) {
        if (this.engineProgramPipelines.containsKey(this.currentProgram)) {
            // Synthetic engine program ids are register-only handles used while
            // a chain draw is executing inside its native sink. They have no
            // compatibility shader source, so a raw draw reaching this path
            // with one bound cannot be compiled or executed here.
            GlCompatLog.warnOnce(
                "engineprogdraw",
                "draw with synthetic engine program #{} has no compatibility shader source; "
                    + "skipped outside an engine draw chain",
                this.currentProgram);
            return null;
        }
        CompatProgram program = this.programs.get(this.currentProgram);
        if (program == null || program.handle == null || !program.linked) {
            GlCompatLog.warnOnce("noprog", "draw without a linked compat program; skipped");
            return null;
        }
        GpuDevice device = device();
        if (device == null) {
            return null;
        }
        CompatVertexArray vao = this.currentVertexArray;

        // Resolve the vertex layout from the recorded pointers.  Each
        // attribute names a binding point (ARB_vertex_attrib_binding), which
        // maps onto the matching D3D11 input-assembler vertex slot; the slot
        // owns the buffer, base offset, stride and instance divisor, while
        // the attribute supplies its relative offset and format.
        List<Attribute> attributes = this.drawAttributes;
        attributes.clear();
        CompatBuffer firstBuffer = null;
        CompatBuffer[] slotBuffers = this.drawSlotBuffers;
        int[] slotStrides = this.drawSlotStrides;
        int[] slotNaturalStrides = this.drawSlotNaturalStrides;
        int[] slotDeclaredStrides = this.drawSlotDeclaredStrides;
        java.util.Arrays.fill(slotBuffers, null);
        java.util.Arrays.fill(slotStrides, 0);
        java.util.Arrays.fill(slotNaturalStrides, 0);
        java.util.Arrays.fill(slotDeclaredStrides, 0);
        int unusedAttributes = 0;
        for (int i = 0; i < CompatVertexArray.MAX_ATTRIBS; ++i) {
            if (!vao.enabled[i]) {
                continue;
            }
            // GL allows a VAO to enable attributes the current program does
            // not consume (compact terrain formats and several shader packs
            // leave extra elements enabled).  Only attributes the shader
            // actually declares become part of the D3D11 input layout; the
            // rest are ignored, exactly like a GL driver does.
            String name = attribName(program, i);
            if (name == null) {
                ++unusedAttributes;
                continue;
            }
            int binding = vao.attribBinding[i];
            if (binding < 0 || binding >= CompatVertexArray.MAX_BINDING_POINTS) {
                GlCompatLog.warnOnce(
                    "abinding" + binding,
                    "attribute {} uses out-of-range binding point {}; draw skipped",
                    i, binding);
                return null;
            }
            Integer bufferId = vao.bindingBuffer[binding];
            if (bufferId == null) {
                GlCompatLog.warnOnce(
                    "attrib" + i, "enabled attribute {} has no vertex buffer; draw skipped", i);
                return null;
            }
            CompatBuffer buffer = this.buffers.get(bufferId);
            if (buffer == null || buffer.buffer == null) {
                return null;
            }
            if (slotBuffers[binding] == null) {
                slotBuffers[binding] = buffer;
            } else if (slotBuffers[binding] != buffer) {
                GlCompatLog.warnOnce(
                    "multibufslot" + binding,
                    "binding point {} resolves to multiple vertex buffers; using the first",
                    binding);
            }
            if (firstBuffer == null) {
                firstBuffer = buffer;
            }
            Attribute attribute = vertexAttribute(i, vao, name);
            if (attribute == null) {
                return null;
            }
            int naturalSize =
                attribute.element().type().size() * attribute.element().count();
            int natural = attribute.offset() + naturalSize;
            slotNaturalStrides[binding] = Math.max(slotNaturalStrides[binding], natural);
            int declared = Math.max(0, vao.bindingStride[binding]);
            if (declared > 0) {
                slotDeclaredStrides[binding] = declared;
            }
            attributes.add(attribute);
        }
        if (unusedAttributes > 0) {
            GlCompatLog.infoOnce(
                "unusedattribs",
                "ignoring {} enabled attributes with no active shader input",
                unusedAttributes);
        }
        if (firstBuffer == null || attributes.isEmpty()) {
            // A shader can generate every vertex from gl_VertexID or texel
            // buffers instead of vertex attributes.  D3D11 draws that with a
            // null input layout, so allow the empty layout only when the
            // linked program declares no vertex attributes at all; a program
            // that declares inputs still cannot be fed from the generic
            // attribute state this layer does not emulate.
            GlProgramHandle drawHandle = program.handle;
            if (drawHandle == null || !drawHandle.attributes().isEmpty()) {
                GlCompatLog.warnOnce("noattribs", "draw with no enabled attributes; skipped");
                return null;
            }
        }
        int maxStride = 0;
        for (int slot = 0; slot < CompatVertexArray.MAX_BINDING_POINTS; ++slot) {
            if (slotBuffers[slot] == null) {
                continue;
            }
            int declared = slotDeclaredStrides[slot];
            int natural = slotNaturalStrides[slot];
            int effective = declared > 0 ? declared : natural;
            if (effective < natural) {
                GlCompatLog.warnOnce(
                    "stride" + slot + ":" + declared + ":" + natural,
                    "vertex stride {} on binding point {} is smaller than the {} bytes its "
                        + "attributes need; using {}",
                    effective, slot, natural, natural);
                effective = natural;
            }
            slotStrides[slot] = effective;
            maxStride = Math.max(maxStride, effective);
        }
        int stride = slotStrides[0] > 0 ? slotStrides[0] : maxStride;

        // Target and depth availability decide the depth test.  GL draw-buffer
        // slots are independent of attachment indices, so slot i resolves to
        // whichever color attachment glDrawBuffers named.  A GL_NONE slot is a
        // hole in the D3D11 render-target array, which OMSetRenderTargets
        // supports.
        DrawTargets targets = resolveDrawTargets(device);
        if (targets == null) {
            return null;
        }
        GpuTextureView @Nullable [] colorViews = targets.colors();
        GpuTextureView depthView = targets.depth();
        if (this.probes && depthView != null) {
            this.programDepthTargets.put(this.currentProgram, depthView.texture());
        }

        RenderPipeline pipeline = pipelineFor(
            device, program, attributes, stride, slotStrides, mode, depthView != null,
            colorViews.length);
        if (pipeline == null) {
            return null;
        }

        Map<GpuTexture, GpuTextureView> drawSnapshots =
            prepareDrawSnapshots(device, program, colorViews, depthView);
        RenderPass pass = passFor(colorViews, depthView);
        pass.setPipeline(pipeline);
        GlCompatService.setPassSrgbWrite(pass, this.framebufferSrgbEnabled);
        applyViewport(pass);
        uploadUniforms(device, program, pass);
        bindUniformBlocks(program, pass);
        bindSamplers(device, program, pass, drawSnapshots);
        applyBlendColor(pass, colorViews.length);

        // A mapping may still hold unflushed writes; publish the changed spans
        // before the pass reads these buffers as a vertex or index source.
        for (int slot = 0; slot < CompatVertexArray.MAX_BINDING_POINTS; ++slot) {
            if (slotBuffers[slot] != null) {
                syncMappedBeforeUse(slotBuffers[slot]);
                pass.setVertexBuffer(slot, slotBuffers[slot].buffer);
            }
        }
        CompatBuffer indexBuffer = indexBufferId(vao) == null
            ? null
            : this.buffers.get(indexBufferId(vao));
        if (indexTypeGL != 0 && indexBuffer != null && indexBuffer.buffer != null) {
            syncMappedBeforeUse(indexBuffer);
            VertexFormat.IndexType indexType = indexTypeGL == GLFormatMap.GL_UNSIGNED_INT
                ? VertexFormat.IndexType.INT
                : VertexFormat.IndexType.SHORT;
            pass.setIndexBuffer(indexBuffer.buffer, indexType);
        }
        if (this.scissorEnabled) {
            pass.enableScissor(this.scissor[0], this.scissor[1], this.scissor[2], this.scissor[3]);
        } else {
            pass.disableScissor();
        }
        if (program.chunkDiagnosticState == 0) {
            logChunkDrawState(
                program, stride, attributes, firstBuffer, indexBuffer, colorViews, depthView);
        }
        return pass;
    }

    /**
     * One-time per-program dump of the state a terrain shader consumes:
     * reflected uniform bytes, uniform-block contents, vertex layout and
     * draw targets. It is purely diagnostic and keyed on the presence of
     * {@code u_RegionOffset}, which every chunk-based renderer exposes,
     * rather than on a specific mod.
     */
    private void logChunkDrawState(
        CompatProgram program,
        int stride,
        List<Attribute> attributes,
        CompatBuffer vertexBuffer,
        @Nullable CompatBuffer indexBuffer,
        GpuTextureView @Nullable [] colorViews,
        @Nullable GpuTextureView depthView) {
        GlProgramHandle handle = program.handle;
        if (handle == null || vertexBuffer == null
            || handle.uniformOffset("u_RegionOffset") < 0) {
            program.chunkDiagnosticState = 1;
            return;
        }
        program.chunkDiagnosticState = 2;
        if (!this.chunkDiagnosticsLogged.add(program.id)) {
            return;
        }
        StringBuilder text = new StringBuilder();
        text.append("terrain state (once per program): program=#").append(program.id)
            .append(" viewport=").append(java.util.Arrays.toString(this.viewport))
            .append(" fbo=").append(this.drawFboId)
            .append(" targets=").append(colorViews.length)
            .append(" depth=").append(depthView != null)
            .append(" stride=").append(stride)
            .append(" vbo=#").append(vertexBuffer.id).append('/').append(vertexBuffer.byteSize)
            .append(" ibo=")
            .append(indexBuffer == null ? "none" : "#" + indexBuffer.id + "/" + indexBuffer.byteSize);
        for (int i = 0; i < colorViews.length; ++i) {
            appendTarget(text, "color[" + i + "]", colorViews[i]);
        }
        appendTarget(text, "depth", depthView);
        appendBufferPrefix(text, "vbo", vertexBuffer, 64);
        appendBufferPrefix(text, "ibo", indexBuffer, 64);
        appendSamplerDump(text, program);
        for (Attribute attribute : attributes) {
            text.append("\n  attrib ").append(attribute.name())
                .append(" type=").append(attribute.element().type())
                .append('x').append(attribute.element().count())
                .append(" dxgi=").append(attribute.dxgiFormat())
                .append(" offset=").append(attribute.offset());
        }
        appendUniformDump(text, program);
        appendBlockDump(text, program);
        text.append("\n  state: scissor=")
            .append(this.scissorEnabled
                ? java.util.Arrays.toString(this.scissor)
                : "off")
            .append(" cull=").append(this.cullEnabled)
            .append(" cullFace=0x").append(Integer.toHexString(this.cullFaceGL))
            .append(" frontFace=0x").append(Integer.toHexString(this.frontFaceGL))
            .append(" depth=").append(this.depthEnabled)
            .append(" func=0x").append(Integer.toHexString(this.depthFuncGL))
            .append(" write=").append(this.depthWriteMask)
            .append(" colorMask=")
            .append(this.colorMaskR ? 'R' : '-')
            .append(this.colorMaskG ? 'G' : '-')
            .append(this.colorMaskB ? 'B' : '-')
            .append(this.colorMaskA ? 'A' : '-');
        appendAttachmentMapping(text, colorViews, depthView);
        GlCompatLog.info(text.toString());
    }

    /**
     * Prints the compat GL texture name behind each draw target. The target
     * dump above shows the device texture's synthetic name, which is not
     * comparable with the small names a shader layer passes to
     * glFramebufferTexture2D; this line is what proves, for example, that
     * colortex0 {@code #19} is the
     * R11F texture the terrain shader writes.
     */
    private void appendAttachmentMapping(
        StringBuilder text,
        GpuTextureView @Nullable [] colorViews,
        @Nullable GpuTextureView depthView) {
        CompatFramebuffer fbo = this.drawFboId == 0
            ? null
            : this.framebuffers.get(this.drawFboId);
        if (fbo == null) {
            return;
        }
        text.append("\n  attachments (compat -> device):");
        for (int i = 0; i < CompatFramebuffer.MAX_COLOR_ATTACHMENTS; ++i) {
            CompatTexture texture = fbo.colors[i];
            if (texture == null || texture.texture == null) {
                continue;
            }
            text.append("\n    color[").append(i).append("] compat=#").append(texture.id)
                .append(" device=").append(describeTexture(texture.texture));
        }
        if (fbo.depth != null && fbo.depth.texture != null) {
            text.append("\n    depth compat=#").append(fbo.depth.id)
                .append(" device=").append(describeTexture(fbo.depth.texture));
        }
    }

    private void appendUniformDump(StringBuilder text, CompatProgram program) {
        GlProgramHandle handle = program.handle;
        if (handle == null) {
            return;
        }
        List<String> names = handle.uniformNames();
        names.sort(java.util.Comparator.comparingInt(handle::uniformOffset));
        for (String name : names) {
            int offset = handle.uniformOffset(name);
            if (offset < 0 || offset >= program.uniformBytes) {
                continue;
            }
            int length = name.toLowerCase(java.util.Locale.ROOT).contains("matrix") ? 64 : 16;
            length = Math.min(length, program.uniformBytes - offset);
            text.append("\n  uniform ").append(name).append('@').append(offset).append(" = ");
            for (int i = 0; i < length; i += 4) {
                int word = 0;
                for (int b = 0; b < 4 && i + b < length; ++b) {
                    word |= (program.uniformScratch[offset + i + b] & 0xFF) << (8 * b);
                }
                if (i > 0) {
                    text.append(' ');
                }
                text.append(String.format("%08x", word));
            }
        }
    }

    private void appendBlockDump(StringBuilder text, CompatProgram program) {
        for (Map.Entry<String, Integer> entry : program.uniformBlockBindings.entrySet()) {
            CompatBuffer ubo = uniformBuffer(entry.getValue());
            text.append("\n  block ").append(entry.getKey()).append(" -> ");
            if (ubo == null) {
                text.append("unbound");
                continue;
            }
            text.append('#').append(ubo.id).append(" size=").append(ubo.byteSize);
            BufferMapping mapping = this.openMappings.get(ubo);
            if (mapping != null) {
                text.append(" mapped=[").append(mapping.offset).append(',')
                    .append(mapping.size).append(']');
            }
            ByteBuffer mirror = ubo.mirror;
            if (mirror == null) {
                text.append(" (no CPU mirror)");
                continue;
            }
            text.append(" words=");
            int words = Math.min(mirror.capacity() / 4, 256);
            for (int i = 0; i < words; ++i) {
                if (i > 0) {
                    text.append(',');
                }
                text.append(mirror.getInt(i * 4));
            }
        }
    }

    private static void appendTarget(
        StringBuilder text, String label, @Nullable GpuTextureView view) {
        if (view == null) {
            text.append("\n  ").append(label).append(" none");
            return;
        }
        GpuTexture texture = view.texture();
        int nativeFormat = GLFormatMap.nativeFormatOrdinal(texture);
        text.append("\n  ").append(label)
            .append(" texture=");
        if (texture instanceof com.mojang.blaze3d.opengl.GlTexture glTexture) {
            text.append('#').append(Integer.toUnsignedString(glTexture.glId()));
        } else {
            text.append(texture.getLabel());
        }
        text.append(' ').append(view.getWidth(0)).append('x').append(view.getHeight(0))
            .append(" fmt=").append(texture.getFormat())
            .append(" native=").append(nativeFormat)
            .append(" bpp=").append(GLFormatMap.deviceBytesPerPixel(texture));
    }

    /**
     * First bytes of a draw buffer. This is what distinguishes "the renderer
     * uploaded a chunk" from "the draw points at an allocated but empty VBO";
     * the read is a one-time diagnostic, not part of the draw path.
     */
    private void appendBufferPrefix(
        StringBuilder text, String label, @Nullable CompatBuffer buffer, int maxBytes) {
        if (buffer == null || buffer.buffer == null || buffer.buffer.isClosed()) {
            return;
        }
        int length = (int) Math.min(maxBytes, buffer.byteSize);
        if (length <= 0) {
            return;
        }
        byte[] prefix = new byte[length];
        ByteBuffer mirror = buffer.mirrorView(0, length);
        if (mirror != null) {
            mirror.duplicate().get(prefix);
            text.append("\n  ").append(label).append(" prefix[").append(length).append("] = ")
                .append(hex(prefix));
            return;
        }
        CommandEncoder encoder = encoder();
        if (encoder == null) {
            return;
        }
        try (GpuBuffer.MappedView view = encoder.mapBuffer(
            new GpuBufferSlice(buffer.buffer, 0, length), true, false)) {
            ByteBuffer data = view.data().duplicate();
            int available = Math.min(length, data.remaining());
            data.get(prefix, 0, available);
            if (available != length) {
                prefix = java.util.Arrays.copyOf(prefix, available);
            }
            text.append("\n  ").append(label).append(" prefix[").append(prefix.length)
                .append("] = ").append(hex(prefix));
        } catch (RuntimeException e) {
            text.append("\n  ").append(label).append(" prefix unavailable: ")
                .append(e.getMessage());
        }
    }

    private static String hex(byte[] bytes) {
        StringBuilder hex = new StringBuilder(bytes.length * 2);
        for (byte value : bytes) {
            hex.append(Character.forDigit((value >>> 4) & 0xF, 16))
                .append(Character.forDigit(value & 0xF, 16));
        }
        return hex.toString();
    }

    private void appendSamplerDump(StringBuilder text, CompatProgram program) {
        if (program.samplerUnits.isEmpty() && this.unitTextureBindings.isEmpty()) {
            return;
        }
        text.append("\n  samplers:");
        java.util.TreeSet<Integer> units = new java.util.TreeSet<>(this.unitTextureBindings.keySet());
        for (String sampler : program.samplerUnits.keySet()) {
            units.add(program.samplerUnits.get(sampler));
        }
        for (int unit : units) {
            text.append("\n    unit ").append(unit)
                .append(" tex2d=#").append(boundTextureId(unit, GL_TEXTURE_2D))
                .append(" cube=#").append(boundTextureId(unit, GL_TEXTURE_CUBE_MAP))
                .append(" samplerObject=#").append(this.unitSampler.getOrDefault(unit, 0));
        }
        if (!program.samplerUnits.isEmpty()) {
            text.append("\n    names:");
            for (Map.Entry<String, Integer> entry : program.samplerUnits.entrySet()) {
                text.append(' ').append(entry.getKey()).append("->unit")
                    .append(entry.getValue());
            }
        }
    }

    /**
     * Draws a custom pass. The GL code owns the program, the
     * framebuffer binding, uniforms, samplers and blend state; the engine pass
     * owns only the vertex/index buffers and the viewport-sized target. The
     * custom state is applied first so an explicit framebuffer bind is
     * observable, then the draw is translated exactly like a raw GL draw.
     *
     * <p>Some final passes use an empty custom-pass object and rely on the
     * render pass itself as the target. The framebuffer-bind
     * serial distinguishes that case from a pass that bound its own FBO.</p>
     */
    private void drawCustomPass(
        Object customPass,
        RenderPipeline pipeline,
        GpuTextureView @Nullable [] passColors,
        @Nullable GpuTextureView passDepth,
        GpuBuffer vertexBuffer,
        @Nullable GpuBuffer indexBuffer,
        VertexFormat.@Nullable IndexType indexType,
        boolean indexed,
        int first,
        int count,
        int baseVertex,
        int instanceCount) {
        long bindSerial = this.framebufferBindSerial;
        setupCustomPass(customPass);
        applyPipelineState(pipeline);

        GpuDevice device = device();
        if (device == null) {
            return;
        }
        // The custom pass records its pipeline in the GL encoder's
        // lastPipeline field so the next engine pass cannot skip its own state
        // application. The D3D11 pass never runs the GL render-pass path, so
        // the same bookkeeping has to happen here.  Use the game-facing facade
        // device: renderers get their encoder from RenderSystem.getDevice(),
        // while the core Dx11Device hands out a different encoder instance.
        if (CompatDevices.getDevice().createCommandEncoder()
            instanceof GlCompatCommandEncoder compatEncoder) {
            compatEncoder.glcompat$setLastPipeline(pipeline);
        }
        CompatProgram program = this.programs.get(this.currentProgram);
        if (program == null || program.handle == null || !program.linked) {
            GlCompatLog.warnOnce(
                "customnoprog", "custom pass draw without a linked GL program; skipped");
            return;
        }
        VertexFormat format = pipeline.getVertexFormat();
        List<Attribute> attributes = engineAttributes(program, format);
        if (attributes.isEmpty()) {
            GlCompatLog.warnOnce(
                "customattribs",
                "custom pass program uses none of the pass vertex attributes; skipped");
            return;
        }
        DrawTargets targets = this.framebufferBindSerial != bindSerial
            ? resolveDrawTargets(device)
            : new DrawTargets(passColors, passDepth);
        if (targets == null) {
            return;
        }
        if (this.probes && targets.depth() != null) {
            this.programDepthTargets.put(program.id, targets.depth().texture());
        }
        // Probe the first draw and a few settled ones. The probe runs after
        // the draw so the pixels are this pass' output; reading before the
        // draw would only show its inputs.
        int customDraw = 0;
        boolean probe = false;
        if (this.probes) {
            customDraw = this.customPassDrawCounts.merge(program.id, 1, Integer::sum);
            boolean probeNow = customDraw == 1 || customDraw == 20
                || customDraw == 60 || customDraw == 180;
            probe = probeNow && this.customPassProbes.size() < 64
                && this.customPassProbes.add(program.id + ":" + customDraw);
        }

        RenderPipeline built;
        try {
            int[] customSlotStrides = this.customPassSlotStrides;
            customSlotStrides[0] = format.getVertexSize();
            built = pipelineFor(
                device, program, attributes, format.getVertexSize(), customSlotStrides,
                glMode(pipeline.getVertexFormatMode()), targets.depth() != null,
                targets.colors().length);
        } catch (RuntimeException e) {
            // A shader pack may exercise a feature the translator does not
            // support; skip the draw instead of taking the whole game down.
            GlCompatLog.warnOnce(
                "custompipe" + program.id,
                "custom pass pipeline compilation failed: {}", rootMessage(e));
            return;
        }
        if (built == null) {
            return;
        }

        Map<GpuTexture, GpuTextureView> drawSnapshots =
            prepareDrawSnapshots(device, program, targets.colors(), targets.depth());
        RenderPass pass = passFor(targets.colors(), targets.depth());
        pass.setPipeline(built);
        GlCompatService.setPassSrgbWrite(pass, this.framebufferSrgbEnabled);
        applyViewport(pass);
        uploadUniforms(device, program, pass);
        bindUniformBlocks(program, pass);
        bindSamplers(device, program, pass, drawSnapshots);
        applyBlendColor(pass, targets.colors().length);
        pass.setVertexBuffer(0, vertexBuffer);
        if (indexed && indexBuffer != null && indexType != null) {
            pass.setIndexBuffer(indexBuffer, indexType);
        }
        if (this.scissorEnabled) {
            pass.enableScissor(this.scissor[0], this.scissor[1], this.scissor[2], this.scissor[3]);
        } else {
            pass.disableScissor();
        }
        if (indexed) {
            pass.drawIndexed(baseVertex, first, count, Math.max(1, instanceCount));
        } else {
            pass.draw(first, count);
        }
        this.frameDraws++;
        ++this.frameCustomPassDraws;
        recordProgramDraw(1);
        if (probe) {
            // Reading a render target requires no pass to hold it.
            closePass();
            logCustomPassProbe(
                program, targets, customDraw, indexed, count, instanceCount,
                vertexBuffer, indexBuffer, indexType, first, baseVertex,
                attributes, format.getVertexSize());
        }
    }

    /** Cached reflective {@code CustomPass.setupState()}, since the layer is optional. */
    private static final Map<Class<?>, java.util.Optional<java.lang.reflect.Method>> CUSTOM_PASS_SETUP =
        new ConcurrentHashMap<>();

    private static void setupCustomPass(Object customPass) {
        java.util.Optional<java.lang.reflect.Method> method = CUSTOM_PASS_SETUP.computeIfAbsent(
            customPass.getClass(),
            type -> {
                try {
                    java.lang.reflect.Method found = type.getMethod("setupState");
                    // The shader layer keeps its internal custom-pass
                    // implementations in package-private classes. getMethod()
                    // finds the public method, but invoking it still needs the
                    // declaring class to be reachable; opening the member is
                    // exactly what a
                    // same-package caller could do.
                    try {
                        found.setAccessible(true);
                    } catch (RuntimeException ignored) {
                        // A module-protected member still reports the normal
                        // IllegalAccessException below; keep the method.
                    }
                    return java.util.Optional.of(found);
                } catch (NoSuchMethodException e) {
                    return java.util.Optional.empty();
                }
            });
        if (method.isEmpty()) {
            GlCompatLog.warnOnce(
                "customsetup" + customPass.getClass().getName(),
                "custom pass {} has no setupState(); framebuffer state may be stale",
                customPass.getClass().getName());
            return;
        }
        try {
            method.get().invoke(customPass);
        } catch (IllegalAccessException e) {
            GlCompatLog.warnOnce(
                "customsetupaccess", "custom pass setupState() is not accessible: {}", e.toString());
        } catch (java.lang.reflect.InvocationTargetException e) {
            GlCompatLog.warnOnce(
                "customsetupfail",
                "custom pass setupState() failed: {}", rootMessage(e.getCause()));
        }
    }

    /**
     * One-shot probe for custom passes (shader-layer composite/final
     * programs). It
     * records the bound framebuffer layout, the sampler-to-texture mapping and
     * a cross of pixels from each render target. The delayed probe at draw 120
     * lands after the world has rendered for a while, which distinguishes a
     * loading frame from a genuinely black pipeline.
     */
    private void logCustomPassProbe(
        CompatProgram program, DrawTargets targets, int drawCount,
        boolean indexed, int count, int instanceCount,
        GpuBuffer vertexBuffer, @Nullable GpuBuffer indexBuffer,
        VertexFormat.@Nullable IndexType indexType, int first, int baseVertex,
        List<Attribute> attributes, int stride) {
        StringBuilder text = new StringBuilder(320);
        text.append("custom pass probe program=#").append(program.id)
            .append(" draw=").append(drawCount)
            .append(" fbo=").append(this.drawFboId)
            .append(" viewport=").append(java.util.Arrays.toString(this.viewport))
            .append(" viewportSize=").append(this.viewport[2]).append('x').append(this.viewport[3])
            .append(" scissor=").append(this.scissorEnabled
                ? java.util.Arrays.toString(this.scissor)
                : "off")
            .append(" blend=").append(this.blendEnabled)
            .append(" indexed=").append(indexed)
            .append(" first=").append(first)
            .append(" baseVertex=").append(baseVertex)
            .append(" count=").append(count)
            .append(" instances=").append(Math.max(1, instanceCount))
            .append(" stride=").append(stride)
            .append(" attrs=[");
        for (int i = 0; i < attributes.size(); ++i) {
            Attribute attribute = attributes.get(i);
            if (i > 0) {
                text.append(' ');
            }
            text.append(attribute.name()).append(':')
                .append(attribute.element().type()).append('x').append(attribute.element().count())
                .append("/fmt").append(attribute.dxgiFormat())
                .append('@').append(attribute.offset());
        }
        text.append(']');
        appendUniformSummary(text, program);
        CompatFramebuffer fbo = this.drawFboId == 0
            ? null
            : this.framebuffers.get(this.drawFboId);
        if (fbo != null) {
            text.append(" drawBuffers=[");
            for (int slot = 0; slot < CompatFramebuffer.MAX_COLOR_ATTACHMENTS; ++slot) {
                int attachment = fbo.drawBufferAttachment(slot);
                if (attachment >= 0) {
                    text.append(slot).append("->").append(attachment).append(' ');
                }
            }
            text.append(']');
        }
        text.append(" targets=[");
        for (int i = 0; i < targets.colors().length; ++i) {
            GpuTextureView view = targets.colors()[i];
            text.append(i).append(':');
            text.append(view == null ? "null" : describeTexture(view.texture()));
            text.append(' ');
        }
        text.append(']');
        if (targets.depth() != null) {
            text.append(" depth=").append(describeTexture(targets.depth().texture()));
        }
        GlCompatLog.info("{}", text);

        // The attachment index is the colortex index for shader-layer
        // framebuffers, so these lines identify colortexN without depending on
        // the layer's internals.
        if (fbo != null) {
            for (int i = 0; i < CompatFramebuffer.MAX_COLOR_ATTACHMENTS; ++i) {
                CompatTexture texture = fbo.colors[i];
                if (texture == null || texture.texture == null) {
                    continue;
                }
                StringBuilder line = new StringBuilder(160);
                line.append("custom pass probe program=#").append(program.id)
                    .append(" draw=").append(drawCount)
                    .append(" attachment[").append(i).append("]=")
                    .append(describeTexture(texture.texture));
                appendPixelProbe(line, texture.texture);
                GlCompatLog.info("{}", line);
            }
        }

        // The final pass is drawn through a vanilla RenderPass over the main
        // target, so drawFboId is not authoritative there; probe the resolved
        // pass targets that are not already covered above.
        for (int i = 0; i < targets.colors().length; ++i) {
            GpuTextureView view = targets.colors()[i];
            if (view == null || view.texture() == null) {
                continue;
            }
            boolean covered = false;
            if (fbo != null) {
                for (CompatTexture texture : fbo.colors) {
                    if (texture != null && texture.texture == view.texture()) {
                        covered = true;
                        break;
                    }
                }
            }
            if (covered) {
                continue;
            }
            StringBuilder line = new StringBuilder(160);
            line.append("custom pass probe program=#").append(program.id)
                .append(" draw=").append(drawCount)
                .append(" target[").append(i).append("]=")
                .append(describeTexture(view.texture()));
            appendPixelProbe(line, view.texture());
            GlCompatLog.info("{}", line);
        }

        logSamplerBindings(program, drawCount);
        if (drawCount >= 20) {
            logSamplerInputProbes(program, drawCount);
        }
        if (drawCount == 1) {
            logCustomPassGeometry(
                program, vertexBuffer, indexBuffer, indexType, indexed,
                first, count, baseVertex, attributes, stride);
        }

        // A pass that draws into the main target is the pack's final
        // composite. Its output *is* what the player sees, so keep both the
        // inputs and the result as PNGs when the screen looks wrong.
        if (targetsMainTarget(targets)) {
            dumpFinalPassTextures(program, targets, drawCount);
        }
    }

    /**
     * Dumps the first vertices and indices of a custom draw. A fullscreen pass
     * that samples a constant {@code texCoord} either has the wrong vertex
     * data bound or indexes vertices the shader never saw; the raw values
     * distinguish those cases from an interpolation problem.
     */
    private void logCustomPassGeometry(
        CompatProgram program, GpuBuffer vertexBuffer, @Nullable GpuBuffer indexBuffer,
        VertexFormat.@Nullable IndexType indexType, boolean indexed, int first, int count,
        int baseVertex, List<Attribute> attributes, int stride) {
        if (vertexBuffer == null || stride <= 0 || count <= 0) {
            return;
        }
        int indexSize = indexType == null ? 0 : indexType.bytes;
        int indexCount = indexed && indexSize > 0 && indexBuffer != null
            ? Math.min(6, count)
            : 0;
        int[] indices = null;
        if (indexCount > 0) {
            ByteBuffer bytes = GlCompatService.readBufferBytes(
                indexBuffer, (long) first * indexSize, indexCount * indexSize);
            if (bytes != null) {
                indices = new int[indexCount];
                for (int i = 0; i < indexCount; ++i) {
                    indices[i] = indexSize == 4
                        ? bytes.getInt()
                        : Short.toUnsignedInt(bytes.getShort());
                }
            }
        }

        if (indexed && indices == null) {
            GlCompatLog.info(
                "custom pass probe program=#{} draw=1 geometry=unreadable indices",
                program.id);
            return;
        }
        // Indexed draws repeat the first and last corner (0,1,2, 2,3,0), so
        // deduplicate all six indices to recover the four quad corners.
        int[] unique = new int[4];
        int uniqueCount = 0;
        int candidates = indices != null ? indices.length : Math.min(4, count);
        for (int i = 0; i < candidates && uniqueCount < unique.length; ++i) {
            int vertex = indices != null ? baseVertex + indices[i] : first + i;
            boolean seen = false;
            for (int j = 0; j < uniqueCount; ++j) {
                if (unique[j] == vertex) {
                    seen = true;
                    break;
                }
            }
            if (!seen) {
                unique[uniqueCount++] = vertex;
            }
        }

        StringBuilder text = new StringBuilder(256);
        text.append("custom pass probe program=#").append(program.id)
            .append(" draw=").append(1).append(" geometry=");
        int min = unique[0];
        int max = unique[0];
        for (int i = 1; i < uniqueCount; ++i) {
            min = Math.min(min, unique[i]);
            max = Math.max(max, unique[i]);
        }
        long span = (long) (max - min + 1) * stride;
        if (min < 0 || span <= 0 || span > 65536
            || (long) max * stride + stride > vertexBuffer.size()) {
            text.append("out-of-range min=").append(min)
                .append(" max=").append(max)
                .append(" size=").append(vertexBuffer.size());
            GlCompatLog.info("{}", text);
            return;
        }
        ByteBuffer data = GlCompatService.readBufferBytes(
            vertexBuffer, (long) min * stride, (int) span);
        if (data == null) {
            text.append("unreadable");
            GlCompatLog.info("{}", text);
            return;
        }
        Attribute position = attributeNamed(attributes, "Position");
        Attribute uv = attributeNamed(attributes, "UV0");
        text.append('[');
        for (int i = 0; i < uniqueCount; ++i) {
            if (i > 0) {
                text.append(' ');
            }
            int base = (unique[i] - min) * stride;
            text.append('v').append(unique[i]).append('=');
            appendVertexValues(text, data, base, position, 3);
            text.append('|');
            appendVertexValues(text, data, base, uv, 2);
        }
        text.append(']');
        if (indices != null) {
            text.append(" indices=[");
            for (int i = 0; i < indices.length; ++i) {
                if (i > 0) {
                    text.append(',');
                }
                text.append(indices[i]);
            }
            text.append(']');
        } else {
            text.append(" indices=non-indexed");
        }
        GlCompatLog.info("{}", text);
    }

    private static @Nullable Attribute attributeNamed(
        List<Attribute> attributes, String name) {
        for (Attribute attribute : attributes) {
            if (attribute.name().equals(name) || attribute.name().endsWith("_" + name)) {
                return attribute;
            }
        }
        return null;
    }

    private static void appendVertexValues(
        StringBuilder text, ByteBuffer data, int base, @Nullable Attribute attribute,
        int components) {
        if (attribute == null
            || attribute.element().type() != VertexFormatElement.Type.FLOAT) {
            text.append('?');
            return;
        }
        int count = Math.min(components, attribute.element().count());
        int start = base + attribute.offset();
        if (start < 0 || start + count * 4 > data.limit()) {
            text.append('?');
            return;
        }
        text.append('(');
        for (int i = 0; i < count; ++i) {
            if (i > 0) {
                text.append(',');
            }
            text.append(String.format(
                java.util.Locale.ROOT, "%.4g", data.getFloat(start + i * 4)));
        }
        text.append(')');
    }

    private static boolean targetsMainTarget(DrawTargets targets) {
        GpuTexture main = GlCompatService.mainTargetTexture();
        if (main == null) {
            return false;
        }
        for (GpuTextureView view : targets.colors()) {
            if (view != null && view.texture() == main) {
                return true;
            }
        }
        return false;
    }

    /**
     * Writes a bounded set of final-pass inputs and outputs. This separates
     * "the composite inputs are already black" (an earlier pass or a lost
     * gbuffer) from "the final draw never reaches the main target".
     */
    private void dumpFinalPassTextures(
        CompatProgram program, DrawTargets targets, int drawCount) {
        java.nio.file.Path directory = GlCompatService.probeDirectory();
        if (directory == null || this.finalPassDumps >= 48) {
            return;
        }
        String prefix = "final-p" + program.id + "-d" + drawCount + "-";
        int budget = 6;
        for (int i = 0; i < targets.colors().length && budget > 0; ++i) {
            GpuTextureView view = targets.colors()[i];
            if (view == null || view.texture() == null) {
                continue;
            }
            if (writeProbePng(view.texture(), directory.resolve(prefix + "target" + i + ".png"))) {
                --budget;
                ++this.finalPassDumps;
            }
        }
        GlProgramHandle handle = program.handle;
        if (handle == null) {
            return;
        }
        for (String sampler : handle.samplerNames()) {
            if (budget <= 0 || this.finalPassDumps >= 48) {
                break;
            }
            Integer unit = program.samplerUnits.get(sampler);
            CompatTexture texture = unit == null ? null : boundTextureForUnit(unit, false);
            if (texture == null || texture.texture == null
                || texture.texture.getFormat() == TextureFormat.DEPTH32) {
                continue;
            }
            if (writeProbePng(
                texture.texture, directory.resolve(prefix + sampler + ".png"))) {
                --budget;
                ++this.finalPassDumps;
            }
        }
    }

    /**
     * Dumps the uniforms reprojection and depth effects consume. A zero
     * previous-frame matrix makes TAA sample an undefined coordinate, which
     * converges to black and looks exactly like a broken final pass.
     */
    private void appendUniformSummary(StringBuilder text, CompatProgram program) {
        GlProgramHandle handle = program.handle;
        if (handle == null) {
            return;
        }
        String[] names = {
            "gbufferProjection", "gbufferProjectionInverse",
            "gbufferPreviousProjection", "gbufferPreviousModelView",
            "previousCameraPosition", "cameraPosition", "frameCounter"
        };
        text.append(" uniforms={");
        boolean any = false;
        for (String name : names) {
            int offset = handle.uniformOffset(name);
            if (offset < 0 || offset + 4 > program.uniformBytes) {
                continue;
            }
            if (any) {
                text.append(' ');
            }
            any = true;
            text.append(name).append('=');
            int words = name.startsWith("gbuffer") ? 16 : 4;
            int limit = Math.min(words, (program.uniformBytes - offset) / 4);
            for (int i = 0; i < limit; ++i) {
                int at = offset + i * 4;
                int bits = (program.uniformScratch[at] & 0xFF)
                    | ((program.uniformScratch[at + 1] & 0xFF) << 8)
                    | ((program.uniformScratch[at + 2] & 0xFF) << 16)
                    | ((program.uniformScratch[at + 3] & 0xFF) << 24);
                if (i > 0) {
                    text.append(',');
                }
                text.append(String.format(
                    java.util.Locale.ROOT, "%.4g", Float.intBitsToFloat(bits)));
            }
        }
        if (!any) {
            text.append("none");
        }
        text.append('}');
    }

    private void logSamplerBindings(CompatProgram program, int drawCount) {
        GlProgramHandle handle = program.handle;
        if (handle == null || handle.samplerNames().isEmpty()) {
            return;
        }
        StringBuilder text = new StringBuilder(160);
        text.append("custom pass probe program=#").append(program.id)
            .append(" draw=").append(drawCount).append(" samplers=[");
        GpuDevice device = device();
        for (String name : handle.samplerNames()) {
            Integer unit = program.samplerUnits.get(name);
            CompatTexture texture = unit == null ? null : boundTextureForUnit(unit, false);
            text.append(name).append("->unit").append(unit == null ? "?" : unit);
            if (texture == null) {
                text.append(" tex=none");
            } else {
                text.append(" tex=#").append(texture.id).append('/')
                    .append(describeTexture(texture.texture));
                if (name.startsWith("colortex") && device != null) {
                    GpuTextureView view = texture.samplingView(device);
                    GpuSampler sampler = null;
                    Integer samplerObjectId = this.unitSampler.get(unit);
                    if (samplerObjectId != null) {
                        sampler = samplerForBinding(device, samplerObjectId, texture);
                    }
                    if (sampler == null) {
                        sampler = texture.sampler(device);
                    }
                    String viewDescription = GlCompatService.describeTextureView(view);
                    if (viewDescription != null) {
                        text.append(" view[").append(viewDescription).append(']');
                    }
                    String samplerDescription = GlCompatService.describeSampler(sampler);
                    if (samplerDescription != null) {
                        text.append(" sampler[").append(samplerDescription).append(']');
                    }
                }
            }
            text.append(' ');
        }
        text.append(']');
        GlCompatLog.info("{}", text);
    }

    /**
     * Reads the textures a custom pass is about to sample. This separates
     * "the gbuffer never received terrain color" from "this pass samples the
     * wrong texture or coordinate": the output probes alone cannot tell those
     * apart because a pass may vary by lighting while its input is flat.
     *
     * <p>Expensive 2048x2048 inputs (shadow maps) and the block atlas are
     * skipped; the interesting inputs here are the colortex and depth
     * attachments that chain the deferred passes together.</p>
     */
    private void logSamplerInputProbes(CompatProgram program, int drawCount) {
        GlProgramHandle handle = program.handle;
        if (handle == null) {
            return;
        }
        int probes = 0;
        for (String name : handle.samplerNames()) {
            if (probes >= 6) {
                break;
            }
            if (name.contains("shadow") || name.equals("noisetex")) {
                continue;
            }
            Integer unit = program.samplerUnits.get(name);
            CompatTexture texture = unit == null ? null : boundTextureForUnit(unit, false);
            if (texture == null || texture.texture == null || texture.texture.isClosed()) {
                continue;
            }
            StringBuilder line = new StringBuilder(200);
            line.append("custom pass probe program=#").append(program.id)
                .append(" draw=").append(drawCount)
                .append(" input[").append(name).append("]=compat#").append(texture.id)
                .append(' ').append(describeTexture(texture.texture));
            if (texture.format.hasDepthAspect()) {
                appendDepthCross(line, texture.texture);
            } else {
                appendPixelProbe(line, texture.texture);
            }
            GlCompatLog.info("{}", line);
            ++probes;
        }
    }

    /**
     * Reads the presented frame at a few points. This runs after every render
     * pass has closed, so the copy never races a render target binding.
     */
    private void probePresentedTarget(GpuTextureView view, long present) {
        if (!this.probes) {
            return;
        }
        // Snapshot and reset the per-frame counters on every present.  The
        // native frame counter also includes engine draws, so the compat
        // census is the only place that proves whether the terrain program
        // itself drew anything in this frame.
        // Early frames cover menus; world frames begin once a resource pack is
        // loaded and the player has joined. Menu frames can present slowly, so
        // sample every 20th present with a hard cap to cover the transition.
        boolean wanted = present <= 3 || present == 60
            || (present % 20 == 0 && present <= 20000
                && this.presentProbes.size() < 400);
        long draws = this.frameDraws;
        int customDraws = this.frameCustomPassDraws;
        Map<Integer, Integer> census =
            wanted ? new HashMap<>(this.frameDrawsByProgram) : null;
        Map<Integer, GpuTexture> depthTargets =
            wanted ? new HashMap<>(this.programDepthTargets) : null;
        this.frameDraws = 0;
        this.frameCustomPassDraws = 0;
        this.frameDrawsByProgram.clear();
        this.programDepthTargets.clear();
        if (!wanted) {
            return;
        }
        if (!this.presentProbes.add(present)) {
            return;
        }
        GpuTexture texture = view.texture();
        if (texture == null || texture.isClosed()) {
            return;
        }
        StringBuilder text = new StringBuilder(160);
        text.append("present probe #").append(present).append(' ')
            .append(describeTexture(texture));
        appendPixelProbe(text, texture);
        GlCompatLog.info("{}", text);
        GlCompatLog.info("{}", drawCensus(draws, census, 20));
        GlCompatLog.info("{}", programDepthProbe(census, depthTargets));
        GlCompatLog.info("{}", GlCompatService.worldProbeSummary());
        GlCompatLog.info("{}", depthProbe());
        if (GlCompatService.isWorldLoaded() && customDraws > 0
            && present % 20 == 0 && this.probeScreenshots < 80) {
            if (GlCompatService.isScreenOpen()) {
                GlCompatLog.info(
                    "probe screenshot #{} skipped: a screen is open", present);
            } else {
                ++this.probeScreenshots;
                captureProbeScreenshot(texture, present);
            }
        }
    }

    /** Formats the per-program draw census, highest count first. */
    private static String drawCensus(
        long draws, Map<Integer, Integer> counts, int limit) {
        List<Map.Entry<Integer, Integer>> entries = new ArrayList<>(counts.entrySet());
        entries.sort((a, b) -> Integer.compare(b.getValue(), a.getValue()));
        StringBuilder text = new StringBuilder(96);
        text.append("draw census: draws=").append(draws).append(" programs=[");
        int shown = Math.min(limit, entries.size());
        for (int i = 0; i < shown; ++i) {
            if (i > 0) {
                text.append(' ');
            }
            Map.Entry<Integer, Integer> entry = entries.get(i);
            text.append('#').append(entry.getKey()).append('=').append(entry.getValue());
        }
        if (entries.size() > shown) {
            text.append(" +").append(entries.size() - shown).append(" more");
        }
        text.append(']');
        return text.toString();
    }

    /**
     * Reads the depth buffer paired with the presented main target. A depth
     * cross of {@code 1.0} means nothing was rasterised into that pixel, so a
     * uniform sky color plus empty depth is a camera/visibility condition, not
     * a gbuffer color bug.
     */
    private String depthProbe() {
        GpuTexture depth = GlCompatService.mainDepthTexture();
        if (depth == null || depth.isClosed()) {
            return "depth probe: unavailable (presented target has no paired depth)";
        }
        StringBuilder text = new StringBuilder(128);
        text.append("depth probe: ").append(describeTexture(depth));
        appendDepthCross(text, depth);
        return text.toString();
    }

    /**
     * Reads the depth attachment each of the busiest programs drew into.
     * With a shader pack the world depth lives in the pack's
     * {@code depthtex0}, not in the main target, so this is the probe that
     * shows whether the terrain program actually rasterised geometry in the
     * frame.
     */
    private String programDepthProbe(
        Map<Integer, Integer> census, Map<Integer, GpuTexture> depthTargets) {
        List<Map.Entry<Integer, Integer>> entries = new ArrayList<>(census.entrySet());
        entries.sort((a, b) -> Integer.compare(b.getValue(), a.getValue()));
        StringBuilder text = new StringBuilder(128);
        text.append("program depth:");
        int shown = 0;
        for (Map.Entry<Integer, Integer> entry : entries) {
            if (shown >= 4) {
                break;
            }
            GpuTexture depth = depthTargets.get(entry.getKey());
            if (depth == null || depth.isClosed()) {
                continue;
            }
            text.append(" #").append(entry.getKey()).append('=');
            appendDepthCross(text, depth);
            ++shown;
        }
        if (shown == 0) {
            text.append(" unavailable");
        }
        return text.toString();
    }

    private void appendDepthCross(StringBuilder text, GpuTexture depth) {
        int width = depth.getWidth(0);
        int height = depth.getHeight(0);
        if (width <= 0 || height <= 0) {
            text.append(" d=?");
            return;
        }
        int cx = width / 2;
        int cy = height / 2;
        int[] xs = {cx, width / 4, (3 * width) / 4, cx, cx};
        int[] ys = {cy, cy, cy, height / 4, (3 * height) / 4};
        float[] values = readDepthValues(depth, xs, ys);
        text.append(" d=[");
        for (int i = 0; i < xs.length; ++i) {
            if (i > 0) {
                text.append(" | ");
            }
            text.append(xs[i]).append(',').append(ys[i]).append('=');
            float value = values == null ? Float.NaN : values[i];
            text.append(Float.isNaN(value)
                ? "?"
                : String.format(java.util.Locale.ROOT, "%.5f", value));
        }
        text.append(']');
    }

    /**
     * Reads the depth cross with one whole-subresource copy. D3D11 cannot
     * copy a sub-rect of a depth texture, so five separate reads would stage
     * the full texture five times.
     */
    private float @Nullable [] readDepthValues(GpuTexture depth, int[] xs, int[] ys) {
        int width = depth.getWidth(0);
        int height = depth.getHeight(0);
        long pixels = (long) width * height;
        if (pixels <= 0 || pixels > 4_500_000L) {
            return null;
        }
        ByteBuffer data = ByteBuffer.allocateDirect((int) pixels * 4)
            .order(java.nio.ByteOrder.LITTLE_ENDIAN);
        if (!readTexture(
            depth, 0, 0, width, height,
            GLFormatMap.GL_DEPTH_COMPONENT, GLFormatMap.GL_FLOAT, data)) {
            return null;
        }
        data.position(0);
        float[] values = new float[xs.length];
        for (int i = 0; i < xs.length; ++i) {
            values[i] = data.getFloat((ys[i] * width + xs[i]) * 4);
        }
        return values;
    }

    /**
     * Writes the presented frame to {@code glcompat-probes/frame-N.png}.
     * Bounded to the same present numbers as the probes, and skipped when no
     * directory was configured or the readback is unexpectedly large.
     */
    private static void captureProbeScreenshot(GpuTexture texture, long present) {
        java.nio.file.Path directory = GlCompatService.probeDirectory();
        if (directory == null) {
            return;
        }
        java.nio.file.Path file = directory.resolve("frame-" + present + ".png");
        if (writeProbePng(texture, file)) {
            GlCompatLog.info("probe screenshot #{} -> {}", present, file);
        }
    }

    /**
     * Reads a texture back and writes it as a PNG. D3D11 render-target rows
     * run top-to-bottom while GL-derived probe images are bottom-up, so rows
     * are written in reverse order.
     */
    private static boolean writeProbePng(GpuTexture texture, java.nio.file.Path file) {
        if (texture == null || texture.isClosed()) {
            return false;
        }
        int width = texture.getWidth(0);
        int height = texture.getHeight(0);
        long pixels = (long) width * height;
        if (width <= 0 || height <= 0 || pixels > 8_000_000L) {
            return false;
        }
        ByteBuffer data = ByteBuffer.allocateDirect((int) pixels * 4)
            .order(java.nio.ByteOrder.LITTLE_ENDIAN);
        if (!INSTANCE.readTexture(
            texture, 0, 0, width, height,
            GLFormatMap.GL_RGBA, GLFormatMap.GL_UNSIGNED_BYTE, data)) {
            GlCompatLog.warnOnce(
                "probeshotread", "probe screenshot readback failed for {}", file.getFileName());
            return false;
        }
        data.position(0);
        java.awt.image.BufferedImage image = new java.awt.image.BufferedImage(
            width, height, java.awt.image.BufferedImage.TYPE_INT_ARGB);
        int[] row = new int[width];
        for (int y = 0; y < height; ++y) {
            for (int x = 0; x < width; ++x) {
                int r = data.get() & 0xFF;
                int g = data.get() & 0xFF;
                int b = data.get() & 0xFF;
                int a = data.get() & 0xFF;
                row[x] = (a << 24) | (r << 16) | (g << 8) | b;
            }
            image.setRGB(0, height - 1 - y, width, 1, row, 0, width);
        }
        try {
            java.nio.file.Files.createDirectories(file.getParent());
            javax.imageio.ImageIO.write(image, "png", file.toFile());
            return true;
        } catch (java.io.IOException | RuntimeException error) {
            GlCompatLog.warnOnce(
                "probeshotwrite", "probe screenshot write failed: {}", error.toString());
            return false;
        }
    }

    private static String describeTexture(GpuTexture texture) {
        if (texture == null) {
            return "null";
        }
        if (texture.isClosed()) {
            return "closed";
        }
        int nativeFormat = GLFormatMap.nativeFormatOrdinal(texture);
        return "'" + texture.getLabel() + "' " + texture.getWidth(0) + "x" + texture.getHeight(0)
            + " fmt=" + texture.getFormat() + " native=" + nativeFormat
            + " gl=0x" + Integer.toHexString(GLFormatMap.glInternalFormat(nativeFormat));
    }

    /** Reads a cross of pixels so a black sky does not hide a black scene. */
    private void appendPixelProbe(StringBuilder text, GpuTexture texture) {
        int width = texture.getWidth(0);
        int height = texture.getHeight(0);
        if (width <= 0 || height <= 0) {
            text.append(" px=?");
            return;
        }
        int cx = width / 2;
        int cy = height / 2;
        int[] xs = {cx, width / 4, (3 * width) / 4, cx, cx, 0, width - 1};
        int[] ys = {cy, cy, cy, height / 4, (3 * height) / 4, 0, height - 1};
        // One full-subresource copy is much cheaper on WARP than five
        // single-pixel copies, and the sampler-input probes multiply the
        // number of textures read per frame.
        long pixels = (long) width * height;
        ByteBuffer batch = null;
        if (pixels > 0 && pixels <= 8_000_000L) {
            ByteBuffer data = ByteBuffer.allocateDirect((int) pixels * 4)
                .order(java.nio.ByteOrder.LITTLE_ENDIAN);
            if (readTexture(
                texture, 0, 0, width, height,
                GLFormatMap.GL_RGBA, GLFormatMap.GL_UNSIGNED_BYTE, data)) {
                batch = data;
            }
        }
        text.append(" px=[");
        for (int i = 0; i < xs.length; ++i) {
            if (i > 0) {
                text.append(" | ");
            }
            text.append(xs[i]).append(',').append(ys[i]).append('=');
            if (batch != null) {
                int at = (ys[i] * width + xs[i]) * 4;
                text.append(String.format(
                    java.util.Locale.ROOT, "%.4f,%.4f,%.4f,%.4f",
                    (batch.get(at) & 0xFF) / 255.0f,
                    (batch.get(at + 1) & 0xFF) / 255.0f,
                    (batch.get(at + 2) & 0xFF) / 255.0f,
                    (batch.get(at + 3) & 0xFF) / 255.0f));
            } else {
                float[] rgba = readPixel(texture, xs[i], ys[i]);
                if (rgba == null) {
                    text.append('?');
                } else {
                    text.append(String.format(
                        java.util.Locale.ROOT, "%.4f,%.4f,%.4f,%.4f",
                        rgba[0], rgba[1], rgba[2], rgba[3]));
                }
            }
        }
        text.append(']');
    }

    private float @Nullable [] readPixel(GpuTexture texture, int x, int y) {
        if (texture == null || texture.isClosed()) {
            return null;
        }
        ByteBuffer destination = ByteBuffer.allocateDirect(16)
            .order(java.nio.ByteOrder.LITTLE_ENDIAN);
        if (!readTexture(
            texture, x, y, 1, 1, GLFormatMap.GL_RGBA, GLFormatMap.GL_FLOAT, destination)) {
            return null;
        }
        destination.position(0);
        return new float[] {
            destination.getFloat(), destination.getFloat(),
            destination.getFloat(), destination.getFloat()
        };
    }

    /** Logs the first clears so a black target can be traced to its clear color. */
    private void logClearState(
        @Nullable CompatFramebuffer fbo, boolean clearColor, boolean clearDepth,
        boolean clearStencil) {
        if (this.clearDiagnosticsLogged.size() >= 16) {
            return;
        }
        StringBuilder key = new StringBuilder(64);
        key.append(fbo == null ? 0 : fbo.id).append(':');
        if (clearColor) {
            key.append(clearColorArgb());
        }
        key.append(':').append(clearDepth ? this.clearDepth : -1.0)
            .append(':').append(clearStencil);
        if (!this.clearDiagnosticsLogged.add(key.toString())) {
            return;
        }
        StringBuilder text = new StringBuilder(160);
        text.append("clear probe fbo=").append(fbo == null ? 0 : fbo.id)
            .append(" color=").append(clearColor ? "yes" : "no")
            .append(" rgba=").append(String.format(
                java.util.Locale.ROOT, "%.4f,%.4f,%.4f,%.4f",
                this.clearColor[0], this.clearColor[1], this.clearColor[2], this.clearColor[3]))
            .append(" depth=").append(clearDepth ? this.clearDepth : "no")
            .append(" stencil=").append(clearStencil);
        if (fbo != null) {
            text.append(" attachments=[");
            for (int i = 0; i < CompatFramebuffer.MAX_COLOR_ATTACHMENTS; ++i) {
                CompatTexture texture = fbo.colors[i];
                if (texture != null && texture.texture != null) {
                    text.append(i).append(':').append(describeTexture(texture.texture)).append(' ');
                }
            }
            text.append(']');
        }
        GlCompatLog.info("{}", text);
    }

    /**
     * Applies the state a custom-pass pipeline contributes, exactly the way
     * vanilla's {@code GlCommandEncoder.applyPipelineState} does: through
     * {@link GlStateManager}.
     *
     * <p>Renderers can keep their own view of GL state in GlStateManager and
     * only issue a GL call when that cached value changes. Writing our shadow
     * fields directly left that cache untouched: after fullscreen passes
     * disabled depth, the next {@code _enableDepthTest()} was a no-op because
     * the cache still said "enabled", so terrain was built with
     * {@code NO_DEPTH_TEST} and wrote no depth at all. Routing through
     * GlStateManager keeps the cache, the GL shims and this state machine in
     * lockstep.</p>
     *
     * <p>Blend state is left alone: a custom pass owns it through
     * {@code BlendModeStorage}.</p>
     */
    private void applyPipelineState(RenderPipeline pipeline) {
        DepthTestFunction depth = pipeline.getDepthTestFunction();
        if (depth != DepthTestFunction.NO_DEPTH_TEST) {
            GlStateManager._enableDepthTest();
            GlStateManager._depthFunc(GlConst.toGl(depth));
        } else {
            GlStateManager._disableDepthTest();
        }
        if (pipeline.isCull()) {
            GlStateManager._enableCull();
        } else {
            GlStateManager._disableCull();
        }
        GlStateManager._polygonMode(
            GL_FRONT_AND_BACK, GlConst.toGl(pipeline.getPolygonMode()));
        GlStateManager._depthMask(pipeline.isWriteDepth());
        GlStateManager._colorMask(
            pipeline.isWriteColor(),
            pipeline.isWriteColor(),
            pipeline.isWriteColor(),
            pipeline.isWriteAlpha());
        if (pipeline.getDepthBiasConstant() == 0.0f
            && pipeline.getDepthBiasScaleFactor() == 0.0f) {
            GlStateManager._disablePolygonOffset();
        } else {
            GlStateManager._polygonOffset(
                pipeline.getDepthBiasScaleFactor(), pipeline.getDepthBiasConstant());
            GlStateManager._enablePolygonOffset();
        }
        if (pipeline.getColorLogic() == com.mojang.blaze3d.platform.LogicOp.OR_REVERSE) {
            GlStateManager._enableColorLogicOp();
            GlStateManager._logicOp(0x150B);  // GL_OR_REVERSE
        } else {
            GlStateManager._disableColorLogicOp();
        }
    }

    /**
     * The subset of a vanilla {@link VertexFormat} that the active GL program
     * actually consumes. Engine formats use the same Position/UV0/Color names
     * the shader translator emits, so the layout can be matched by name.
     */
    private static List<Attribute> engineAttributes(
        CompatProgram program, VertexFormat format) {
        List<Attribute> attributes = new ArrayList<>();
        GlProgramHandle handle = program.handle;
        if (handle == null) {
            return attributes;
        }
        List<String> active = handle.attributes();
        List<VertexFormatElement> elements = format.getElements();
        List<String> names = format.getElementAttributeNames();
        for (int i = 0; i < elements.size(); ++i) {
            String name = names.get(i);
            String boundName = name;
            if (!active.contains(boundName)) {
                // Some shader transformers declare injected attributes with
                // a fixed prefix (for example iris_Position, iris_UV0, ...),
                // but the vertex format still exposes the engine element
                // names. GL binds them by location, so match the aliased name
                // too. The prefix literal below is part of that shader-side
                // ABI and must stay.
                String alias = "iris_" + name;
                if (!active.contains(alias)) {
                    continue;
                }
                boundName = alias;
            }
            VertexFormatElement element = elements.get(i);
            int offset = format.getOffset(element);
            if (offset < 0) {
                continue;
            }
            int dxgiFormat = GlCompatService.compatDxgiFormat(
                element.type(), element.count(), true, false);
            attributes.add(new Attribute(boundName, element, dxgiFormat, offset, false));
        }
        return attributes;
    }

    private static int glMode(VertexFormat.Mode mode) {
        return switch (mode) {
            case POINTS -> 0;             // GL_POINTS
            case LINES -> 1;              // GL_LINES
            case DEBUG_LINES -> 1;        // GL_LINES (debug-line width not represented)
            case DEBUG_LINE_STRIP -> 3;   // GL_LINE_STRIP
            case TRIANGLES -> 4;          // GL_TRIANGLES
            case TRIANGLE_STRIP -> 5;     // GL_TRIANGLE_STRIP
            case TRIANGLE_FAN -> 6;       // GL_TRIANGLE_FAN
            case QUADS -> 7;              // GL_QUADS
        };
    }

    /** Resolved D3D11 views for the currently bound GL draw framebuffer. */
    private record DrawTargets(
        GpuTextureView @Nullable [] colors, @Nullable GpuTextureView depth) {
    }

    private @Nullable DrawTargets resolveDrawTargets(GpuDevice device) {
        CompatFramebuffer fbo = this.drawFboId == 0 ? null : this.framebuffers.get(this.drawFboId);
        if (fbo == null) {
            GpuTextureView main = GlCompatService.mainTarget();
            if (main == null) {
                GlCompatLog.warnOnce(
                    "nomaintarget", "GL framebuffer 0 draw before the first frame; skipped");
                return null;
            }
            // GL's default framebuffer has a depth buffer too. Without this
            // attachment every raw-GL draw ran with depth testing disabled,
            // which is both incorrect and disastrous for overdraw on software
            // adapters (a WARP frame could trip the GPU watchdog). Pair the
            // main color with the live main depth view.
            return new DrawTargets(
                new GpuTextureView[] {main}, GlCompatService.mainDepthView());
        }
        int drawBufferCount = fbo.activeDrawBufferCount();
        GpuTextureView depthView = fbo.hasDepth() ? fbo.depth.levelView(device, 0) : null;
        if (drawBufferCount == 0) {
            // A depth-only framebuffer (glDrawBuffer(GL_NONE) with a depth
            // attachment) is complete in GL and is how shadow/depth passes
            // render. With no color targets we still open a pass carrying the
            // depth view so the draw actually runs.
            if (depthView != null) {
                return new DrawTargets(new GpuTextureView[0], depthView);
            }
            GlCompatLog.warnOnce("fbo" + fbo.id, "draw into an incomplete framebuffer; skipped");
            GLError.raise(GLError.INVALID_OPERATION);
            return null;
        }
        GpuTextureView[] colorViews = new GpuTextureView[drawBufferCount];
        boolean anyColor = false;
        for (int slot = 0; slot < drawBufferCount; ++slot) {
            int attachment = fbo.drawBufferAttachment(slot);
            if (attachment < 0) {
                continue;
            }
            CompatTexture texture = fbo.colors[attachment];
            if (texture == null) {
                // GL_NONE is a legal hole; a named but unattached draw buffer
                // is incomplete and the draw cannot execute.
                continue;
            }
            GpuTextureView view = texture.levelView(device, fbo.colorLevels[attachment]);
            if (view == null) {
                GlCompatLog.warnOnce(
                    "fboclosed" + fbo.id,
                    "draw into a closed framebuffer attachment {}; skipped", attachment);
                return null;
            }
            colorViews[slot] = view;
            anyColor = true;
        }
        if (!anyColor) {
            GlCompatLog.warnOnce("fbo" + fbo.id, "draw into an incomplete framebuffer; skipped");
            GLError.raise(GLError.INVALID_OPERATION);
            return null;
        }
        return new DrawTargets(colorViews, depthView);
    }

    /**
     * Applies the current GL viewport to a compat pass.
     *
     * <p>No Y conversion is needed: every vertex shader negates
     * {@code gl_Position.y}, which leaves D3D11 row 0 holding the same row as
     * GL row 0 (the bottom row). That is the same convention the scissor path
     * uses, and the present blit flips the image for the screen. A viewport
     * the game never set (width or height zero) leaves the pass's full-target
     * default untouched.</p>
     */
    private void applyViewport(RenderPass pass) {
        int width = this.viewport[2];
        int height = this.viewport[3];
        if (width <= 0 || height <= 0) {
            return;
        }
        if (pass instanceof Dx11ViewportSettable settable) {
            settable.setViewport(this.viewport[0], this.viewport[1], width, height);
        }
    }

    /** Attrib -> captured vertex buffer id, or null when unset. */
    private @Nullable Integer vaoAttribBuffer(CompatVertexArray vao, int index) {
        return vaoAttribBuffers.get(vao).get(index);
    }

    private final Map<CompatVertexArray, Map<Integer, Integer>> vaoAttribBuffers = new ConcurrentHashMap<>();

    public void recordAttribBuffer(CompatVertexArray vao, int index, int bufferId) {
        this.vaoAttribBuffers.computeIfAbsent(vao, key -> new HashMap<>()).put(index, bufferId);
    }

    private @Nullable Integer indexBufferId(CompatVertexArray vao) {
        return vao == null ? null : vao.elementBuffer;
    }

    public void recordIndexBuffer(CompatVertexArray vao, int bufferId) {
        if (vao != null) {
            vao.elementBuffer = bufferId == 0 ? null : bufferId;
        }
    }

    private @Nullable String attribName(CompatProgram program, int index) {
        String bound = program.attributeNamesByLocation.get(index);
        if (bound != null) {
            return bound;
        }
        GlProgramHandle handle = program.handle;
        if (handle == null || index >= handle.attributes().size()) {
            return null;
        }
        return handle.attributes().get(index);
    }

    /** One recorded GL attribute, with the native format it translates to. */
    private record Attribute(
        String name, VertexFormatElement element, int dxgiFormat, int offset,
        boolean integerToFloat, int inputSlot, int inputSlotClass, int stepRate) {
        Attribute(
            String name, VertexFormatElement element, int dxgiFormat, int offset,
            boolean integerToFloat) {
            this(name, element, dxgiFormat, offset, integerToFloat, 0, 0, 0);
        }
    }

    /**
     * Resolves one attribute pointer to its GL element shape and exact DXGI
     * format. {@code glVertexAttribIPointer} keeps integer formats; the
     * normalized flag selects UNORM/SNORM for float shader inputs.
     */
    private @Nullable Attribute vertexAttribute(
        int index, CompatVertexArray vao, String name) {
        int count = vao.count[index];
        int glType = vao.glType[index];
        if (count < 1 || count > 4) {
            GlCompatLog.warnOnce("acount" + count, "attribute count {} unsupported", count);
            return null;
        }
        VertexFormatElement.Type type = switch (glType) {
            case GLFormatMap.GL_FLOAT, GLFormatMap.GL_HALF_FLOAT -> VertexFormatElement.Type.FLOAT;
            case GLFormatMap.GL_UNSIGNED_BYTE -> VertexFormatElement.Type.UBYTE;
            case GLFormatMap.GL_BYTE -> VertexFormatElement.Type.BYTE;
            case GLFormatMap.GL_UNSIGNED_SHORT -> VertexFormatElement.Type.USHORT;
            case GLFormatMap.GL_SHORT -> VertexFormatElement.Type.SHORT;
            case GLFormatMap.GL_UNSIGNED_INT -> VertexFormatElement.Type.UINT;
            case GLFormatMap.GL_INT -> VertexFormatElement.Type.INT;
            default -> {
                GlCompatLog.warnOnce(
                    "atype" + glType, "attribute type 0x{} unsupported", Integer.toHexString(glType));
                yield null;
            }
        };
        if (type == null) {
            return null;
        }
        boolean integer = vao.intType[index];
        boolean normalized = vao.normalized[index];
        // GL converts an un-normalized integer pointer to float.  D3D11 has
        // no input format for that, so deliver the raw integer and let the
        // generated HLSL cast it (see CompatVertexInput.integerToFloat).
        boolean integerToFloat =
            !integer && !normalized && type != VertexFormatElement.Type.FLOAT;
        int binding = vao.attribBinding[index];
        if (binding < 0 || binding >= CompatVertexArray.MAX_BINDING_POINTS) {
            GlCompatLog.warnOnce(
                "abinding" + binding,
                "attribute {} uses out-of-range binding point {}; draw skipped",
                index, binding);
            return null;
        }
        long rawOffset = vao.bindingOffset[binding] + vao.offset[index];
        int offset = (int) (rawOffset & ~3L);
        if (offset != rawOffset) {
            GlCompatLog.warnOnce(
                "aoffset" + (rawOffset & 3L),
                "attribute {} offset {} is not 4-byte aligned; D3D11 reads from {}",
                name, rawOffset, offset);
        }
        int divisor = Math.max(0, vao.bindingDivisor[binding]);
        VertexFormatElement element =
            new VertexFormatElement(0, 0, type, VertexFormatElement.Usage.GENERIC, count);
        int format = GlCompatService.compatDxgiFormat(type, count, normalized, integer);
        return new Attribute(
            name, element, format, offset, integerToFloat, binding,
            divisor > 0 ? 1 : 0, divisor);
    }

    // ---- pipelines --------------------------------------------------------

    private record PipelineKey(
        int programId, String formatKey, int modeGl, boolean depthOn, boolean depthWrite,
        int depthFuncGL, String blendKey, boolean cull, int cullFace, int frontFace,
        boolean writeColor, boolean writeAlpha, int polygonMode,
        float depthBiasFactor, float depthBiasUnits, boolean colorLogicOrReverse,
        String samplerKey, String swizzleKey, String texelKey) {
    }

    /** Resolved texel-buffer format for one buffer sampler of a compat program. */
    private record TexelBufferFormat(TextureFormat format, int nativeFormat) {
    }

    /** Per-sampler non-identity swizzle plan plus the full cache key. */
    private record SwizzlePlan(Map<String, int[]> plan, String key) {
    }

    /**
     * Sampler registers for one program draw.  {@code slots} is null when the
     * program fits in D3D11's 16 registers without grouping; {@code key}
     * distinguishes pipelines whose sampler states differ.
     */
    private record SamplerRegisters(@Nullable Map<String, Integer> slots, String key) {
        static final SamplerRegisters IDENTITY = new SamplerRegisters(null, "");
    }

    private SamplerRegisters samplerRegisters(GpuDevice device, CompatProgram program) {
        GlProgramHandle handle = program.handle;
        if (handle == null) {
            return SamplerRegisters.IDENTITY;
        }
        int samplerCount = 0;
        for (String name : handle.samplerNames()) {
            if (!handle.isBufferSampler(name)) {
                ++samplerCount;
            }
        }
        if (samplerCount <= GlCompatService.MAX_SAMPLER_SLOTS) {
            return SamplerRegisters.IDENTITY;
        }
        List<String> names = new ArrayList<>(samplerCount);
        for (String name : handle.samplerNames()) {
            if (!handle.isBufferSampler(name)) {
                names.add(name);
            }
        }
        List<String> signatures = new ArrayList<>(names.size());
        StringBuilder key = new StringBuilder();
        for (String name : names) {
            SamplerChoice choice = samplerChoice(device, program, name);
            signatures.add(choice.signature());
            key.append(name).append('=').append(choice.signature()).append(';');
        }
        Map<String, Integer> slots = GlCompatService.groupSamplerSlots(names, signatures);
        return new SamplerRegisters(slots, key.toString());
    }

    /** Format choice for one buffer sampler, defaulting when no texture is bound. */
    private TexelBufferFormat texelBufferFormat(CompatProgram program, String name) {
        Integer boundUnit = program.samplerUnits.get(name);
        int unit = boundUnit == null ? 0 : boundUnit;
        CompatTexture texture = boundBufferTexture(unit);
        if (texture == null) {
            return new TexelBufferFormat(TextureFormat.RGBA8, GLFormatMap.NATIVE_RGBA8);
        }
        TextureFormat format = texture.format == null ? TextureFormat.RGBA8 : texture.format;
        int nativeFormat = texture.nativeFormat >= 0
            ? texture.nativeFormat : format.ordinal();
        return new TexelBufferFormat(format, nativeFormat);
    }

    /** The sampler a draw would bind plus the state signature used for grouping. */
    private record SamplerChoice(@Nullable GpuSampler sampler, String signature) {
    }

    /**
     * Resolves the sampler state of one program sampler: the explicit sampler
     * object on the unit, otherwise the texture's own parameters. Mirrors
     * {@link #bindSamplers}, and includes the comparison state in the
     * signature so a shadow sampler never shares a register with a normal one.
     */
    private SamplerChoice samplerChoice(
        GpuDevice device, CompatProgram program, String name) {
        Integer boundUnit = program.samplerUnits.get(name);
        int unit = boundUnit == null ? 0 : boundUnit;
        Integer samplerObjectId = this.unitSampler.get(unit);
        if (samplerObjectId != null) {
            GpuSampler engineSampler = GlSamplerNames.get(samplerObjectId);
            if (engineSampler != null) {
                return new SamplerChoice(engineSampler, samplerSignature(engineSampler));
            }
            CompatTexture boundTexture = samplerTexture(program, name);
            CompatSamplerState state = this.samplers.get(samplerObjectId);
            if (state != null) {
                GpuSampler sampler = samplerFor(device, state, boundTexture);
                String signature = samplerSignature(sampler)
                    + "+state[" + state.wrapS + '/' + state.wrapT + '/' + state.wrapR
                    + "/filter" + Integer.toHexString(state.minFilter) + '/'
                    + Integer.toHexString(state.magFilter)
                    + "/lod" + state.minLod + ".." + state.maxLod
                    + "/bias" + state.lodBias
                    + "/aniso" + state.maxAnisotropy
                    + "/cmp" + state.compareMode + ':' + state.compareFunc
                    + "/border" + state.borderColor[0] + ',' + state.borderColor[1] + ','
                    + state.borderColor[2] + ',' + state.borderColor[3] + ']';
                return new SamplerChoice(sampler, signature);
            }
        }
        CompatTexture texture = boundTextureForUnit(unit, true);
        if (texture == null || !texture.defined || texture.gpuTexture() == null) {
            return new SamplerChoice(null, "none");
        }
        GpuSampler sampler = texture.sampler(device);
        String signature = samplerSignature(sampler) + "+tex[" + texture.compareMode
            + '/' + texture.compareFunc + ']';
        return new SamplerChoice(sampler, signature);
    }

    private @Nullable CompatTexture samplerTexture(CompatProgram program, String name) {
        Integer boundUnit = program.samplerUnits.get(name);
        int unit = boundUnit == null ? 0 : boundUnit;
        CompatTexture texture = boundTextureForUnit(unit, true);
        return texture != null && texture.defined && texture.gpuTexture() != null ? texture : null;
    }

    /**
     * Swizzle applies to every sampler's texture regardless of whether a
     * sampler object overrides its filtering state, so the plan resolves the
     * bound texture unit exactly like bindSamplers.
     */
    private SwizzlePlan swizzlePlan(CompatProgram program) {
        GlProgramHandle handle = program.handle;
        if (handle == null) {
            return new SwizzlePlan(Map.of(), "");
        }
        Map<String, int[]> plan = new java.util.LinkedHashMap<>();
        StringBuilder key = new StringBuilder();
        for (String name : handle.samplerNames()) {
            if (handle.isBufferSampler(name)) {
                continue;
            }
            CompatTexture texture = samplerTexture(program, name);
            int[] swizzle = texture == null
                ? new int[] {GL_RED, GL_GREEN, GL_BLUE, GL_ALPHA}
                : texture.swizzle();
            key.append(name).append('=')
                .append(swizzle[0]).append(',').append(swizzle[1]).append(',')
                .append(swizzle[2]).append(',').append(swizzle[3]).append(';');
            if (!CompatTexture.isIdentitySwizzle(swizzle)) {
                plan.put(name, swizzle);
            }
        }
        return new SwizzlePlan(plan, key.toString());
    }

    private static String samplerSignature(@Nullable GpuSampler sampler) {
        return GlCompatService.samplerSignature(sampler);
    }

    private @Nullable RenderPipeline pipelineFor(
        GpuDevice device, CompatProgram program, List<Attribute> attributes, int stride,
        int[] slotStrides, int modeGl, boolean depthAvailable, int targetCount) {
        GlProgramHandle handle = program.handle;
        if (handle == null) {
            return null;
        }
        StringBuilder formatKeyBuilder = new StringBuilder();
        for (Attribute attribute : attributes) {
            formatKeyBuilder
                .append(attribute.name())
                .append(':').append(attribute.element().type())
                .append('x').append(attribute.element().count())
                .append('/').append(attribute.dxgiFormat())
                .append('@').append(attribute.offset())
                .append('s').append(attribute.inputSlot())
                .append(attribute.inputSlotClass() == 1 ? 'i' : 'v')
                .append(attribute.stepRate())
                .append(';');
        }
        formatKeyBuilder.append("strides=").append(java.util.Arrays.toString(slotStrides));
        boolean wireframe = this.polygonModeGL == GL_LINE;
        List<GlCompatService.CompatBlendTarget> blendTargets = blendTargets(targetCount);
        StringBuilder blendKeyBuilder = new StringBuilder();
        for (GlCompatService.CompatBlendTarget target : blendTargets) {
            blendKeyBuilder.append(target.blend()
                ? target.function().sourceColor() + "," + target.function().destColor()
                    + "," + target.function().sourceAlpha() + "," + target.function().destAlpha()
                    + "/" + target.equationColor() + "/" + target.equationAlpha()
                    + "/" + target.writeMask()
                : "off/" + target.writeMask());
            blendKeyBuilder.append(';');
        }
        String blendKey = blendKeyBuilder.toString();
        SamplerRegisters samplerRegisters = samplerRegisters(device, program);
        SwizzlePlan swizzlePlan = swizzlePlan(program);
        Map<String, TextureFormat> texelBufferFormats = null;
        Map<String, Integer> texelNativeFormats = null;
        StringBuilder texelKeyBuilder = new StringBuilder();
        if (!handle.bufferSamplerNames().isEmpty()) {
            texelBufferFormats = new java.util.LinkedHashMap<>();
            texelNativeFormats = new java.util.LinkedHashMap<>();
            for (String name : handle.bufferSamplerNames()) {
                TexelBufferFormat choice = texelBufferFormat(program, name);
                texelBufferFormats.put(name, choice.format());
                texelNativeFormats.put(name, choice.nativeFormat());
                texelKeyBuilder.append(name).append('=')
                    .append(choice.nativeFormat()).append(';');
            }
        }
        String texelKey = texelKeyBuilder.toString();
        PipelineKey key = new PipelineKey(
            handle.id(),
            formatKeyBuilder + "/" + stride,
            modeGl,
            depthAvailable && this.depthEnabled,
            depthAvailable && this.depthEnabled && this.depthWriteMask,
            this.depthFuncGL,
            blendKey,
            this.cullEnabled && this.cullFaceGL != GL_FRONT_AND_BACK,
            this.cullFaceGL,
            this.frontFaceGL,
            this.colorMaskR && this.colorMaskG && this.colorMaskB,
            this.colorMaskA,
            this.polygonModeGL,
            this.polygonOffsetEnabled ? this.polygonOffsetFactor : 0.0f,
            this.polygonOffsetEnabled ? this.polygonOffsetUnits : 0.0f,
            this.colorLogicOpEnabled && this.logicOpGL == 0x150B,  // GL_OR_REVERSE
            samplerRegisters.key(),
            swizzlePlan.key(),
            texelKey);
        // The PipelineKey record is the cache key: looking it up directly
        // avoids building the diagnostic string on every draw, and the record
        // compares the texel key that keyString() omitted.
        RenderPipeline pipeline = this.pipelineCache.get(key);
        if (pipeline != null) {
            return pipeline;
        }
        String diagnosticKey = keyString(key);
        if (this.pipelineKeysLogged.size() < 48 && this.pipelineKeysLogged.add(diagnosticKey)) {
            GlCompatLog.info("pipeline key: {}", diagnosticKey);
        }

        // Compose the vertex format in attribute order. Padding fills the gap
        // to each pointer's 4-byte aligned offset; the registered explicit
        // layout remains authoritative for the native input layout.
        VertexFormat.Builder builder = VertexFormat.builder();
        List<GlCompatService.CompatVertexInput> inputs = new ArrayList<>(attributes.size());
        int cursor = 0;
        for (Attribute attribute : attributes) {
            if (attribute.offset() > cursor) {
                builder.padding(attribute.offset() - cursor);
                cursor = attribute.offset();
            }
            builder.add(attribute.name(), attribute.element());
            cursor += attribute.element().byteSize();
            inputs.add(new GlCompatService.CompatVertexInput(
                attribute.name(), attribute.dxgiFormat(), attribute.offset(),
                attribute.integerToFloat(), attribute.inputSlot(),
                attribute.inputSlotClass(), attribute.stepRate()));
        }
        VertexFormat format = builder.build();

        DepthTestFunction depthTest = mapDepthFunc(this.depthFuncGL);
        BlendFunction blend = null;
        for (GlCompatService.CompatBlendTarget target : blendTargets) {
            if (target.blend()) {
                blend = target.function();
                break;
            }
        }
        boolean cull = key.cull() && this.cullFaceGL == GL_BACK && this.frontFaceGL == GL_CCW;
        if (key.cull() && !cull) {
            GlCompatLog.warnOnce(
                "cull" + this.cullFaceGL + this.frontFaceGL,
                "cull face mode FRONT/CCW-override approximated as disabled");
        }

        RenderPipeline built = GlCompatService.buildPipeline(
            handle,
            format,
            inputs,
            stride,
            mapMode(modeGl),
            key.depthOn() ? depthTest : DepthTestFunction.NO_DEPTH_TEST,
            key.depthWrite(),
            blend,
            blendTargets,
            cull,
            key.writeColor(),
            key.writeAlpha(),
            wireframe,
            key.depthBiasFactor(),
            key.depthBiasUnits(),
            key.colorLogicOrReverse(),
            samplerRegisters.slots(),
            swizzlePlan.plan(),
            key.depthOn() ? mapDepthCompareD3D(this.depthFuncGL) : 0,
            slotStrides,
            texelBufferFormats,
            texelNativeFormats);
        this.pipelineCache.put(key, built);
        return built;
    }

    private boolean targetBlendEnabled(int i) {
        return this.indexedBlendEnabled[i] != null
            ? this.indexedBlendEnabled[i]
            : this.blendEnabled;
    }

    private int targetBlendSrcColor(int i) {
        return this.indexedBlendFuncSet[i] ? this.indexedBlendSrcColor[i] : this.blendSrcColor;
    }

    private int targetBlendDstColor(int i) {
        return this.indexedBlendFuncSet[i] ? this.indexedBlendDstColor[i] : this.blendDstColor;
    }

    private int targetBlendSrcAlpha(int i) {
        return this.indexedBlendFuncSet[i] ? this.indexedBlendSrcAlpha[i] : this.blendSrcAlpha;
    }

    private int targetBlendDstAlpha(int i) {
        return this.indexedBlendFuncSet[i] ? this.indexedBlendDstAlpha[i] : this.blendDstAlpha;
    }

    private int targetColorMask(int i) {
        int mask = 0;
        if (this.indexedColorMaskSet[i]) {
            if (this.indexedColorMask[i * 4]) {
                mask |= 1;
            }
            if (this.indexedColorMask[i * 4 + 1]) {
                mask |= 2;
            }
            if (this.indexedColorMask[i * 4 + 2]) {
                mask |= 4;
            }
            if (this.indexedColorMask[i * 4 + 3]) {
                mask |= 8;
            }
        } else {
            if (this.colorMaskR) {
                mask |= 1;
            }
            if (this.colorMaskG) {
                mask |= 2;
            }
            if (this.colorMaskB) {
                mask |= 4;
            }
            if (this.colorMaskA) {
                mask |= 8;
            }
        }
        return mask;
    }

    private List<GlCompatService.CompatBlendTarget> blendTargets(int targetCount) {
        int count = Math.max(1, targetCount);
        List<GlCompatService.CompatBlendTarget> targets = new ArrayList<>(count);
        for (int i = 0; i < count; ++i) {
            boolean enabled = targetBlendEnabled(i);
            int srcColor = targetBlendSrcColor(i);
            int dstColor = targetBlendDstColor(i);
            int srcAlpha = targetBlendSrcAlpha(i);
            int dstAlpha = targetBlendDstAlpha(i);
            int equationColor = this.indexedBlendEquationSet[i]
                ? this.indexedBlendEquationColor[i] : this.blendEquationColor;
            int equationAlpha = this.indexedBlendEquationSet[i]
                ? this.indexedBlendEquationAlpha[i] : this.blendEquationAlpha;
            int mask = targetColorMask(i);
            BlendFunction function = enabled
                ? new BlendFunction(
                    sourceFactor(srcColor),
                    destFactor(dstColor),
                    sourceFactor(srcAlpha),
                    destFactor(dstAlpha))
                : null;
            targets.add(new GlCompatService.CompatBlendTarget(
                enabled, function, equationColor, equationAlpha, mask));
        }
        return targets;
    }

    /**
     * Test hook: resolves the blend state a draw with {@code targetCount}
     * outputs would use. Exposes the same result {@code pipelineFor} hands to
     * the device so tests can assert on per-target enables, functions,
     * equations and write masks.
     */
    List<GlCompatService.CompatBlendTarget> effectiveBlendTargets(int targetCount) {
        return blendTargets(targetCount);
    }

    private static String keyString(PipelineKey key) {
        return key.programId + "|" + key.formatKey() + "|" + key.modeGl() + "|" + key.depthOn()
            + key.depthWrite() + key.depthFuncGL() + key.blendKey() + key.cull()
            + key.cullFace() + key.frontFace() + key.writeColor() + key.writeAlpha() + key.polygonMode()
            + "|" + key.depthBiasFactor() + "|" + key.depthBiasUnits() + "|" + key.colorLogicOrReverse()
            + "|" + key.samplerKey() + "|" + key.swizzleKey();
    }

    private static DepthTestFunction mapDepthFunc(int func) {
        // All GL functions enable depth testing in the vanilla pipeline; the
        // exact D3D11 comparison is supplied through GlCompatService's
        // per-pipeline override (GL_ALWAYS/GL_NEVER must still keep depth
        // writes, and GL_EQUAL/GEQUAL/NOTEQUAL are exact there).
        return switch (func) {
            case GL_NEVER -> DepthTestFunction.LESS_DEPTH_TEST;
            case GL_LESS -> DepthTestFunction.LESS_DEPTH_TEST;
            case GL_EQUAL -> DepthTestFunction.EQUAL_DEPTH_TEST;
            case GL_LEQUAL -> DepthTestFunction.LEQUAL_DEPTH_TEST;
            case GL_GREATER -> DepthTestFunction.GREATER_DEPTH_TEST;
            case GL_NOTEQUAL -> DepthTestFunction.EQUAL_DEPTH_TEST;
            case GL_GEQUAL -> DepthTestFunction.GREATER_DEPTH_TEST;
            case GL_ALWAYS -> DepthTestFunction.LEQUAL_DEPTH_TEST;
            default -> DepthTestFunction.LEQUAL_DEPTH_TEST;
        };
    }

    /** D3D11_COMPARISON_FUNC for a GL depth function. */
    private static int mapDepthCompareD3D(int func) {
        return switch (func) {
            case GL_NEVER -> 1;
            case GL_LESS -> 2;
            case GL_EQUAL -> 3;
            case GL_LEQUAL -> 4;
            case GL_GREATER -> 5;
            case GL_NOTEQUAL -> 6;
            case GL_GEQUAL -> 7;
            case GL_ALWAYS -> 8;
            default -> 4;
        };
    }

    private static VertexFormat.Mode mapMode(int modeGl) {
        return switch (modeGl) {
            case 0 -> VertexFormat.Mode.POINTS;
            case 1 -> VertexFormat.Mode.LINES;
            case 2 -> VertexFormat.Mode.LINES;  // LINE_LOOP approximated
            case 3 -> VertexFormat.Mode.DEBUG_LINE_STRIP;
            case 4 -> VertexFormat.Mode.TRIANGLES;
            case 5 -> VertexFormat.Mode.TRIANGLE_STRIP;
            case 6 -> VertexFormat.Mode.TRIANGLE_FAN;  // emulated natively
            case 7 -> VertexFormat.Mode.QUADS;
            default -> VertexFormat.Mode.TRIANGLES;
        };
    }

    private static SourceFactor sourceFactor(int gl) {
        return switch (gl) {
            case 0 -> SourceFactor.ZERO;
            case 1 -> SourceFactor.ONE;
            case 0x0300 -> SourceFactor.SRC_COLOR;
            case 0x0301 -> SourceFactor.ONE_MINUS_SRC_COLOR;
            case 0x0302 -> SourceFactor.SRC_ALPHA;
            case 0x0303 -> SourceFactor.ONE_MINUS_SRC_ALPHA;
            case 0x0304 -> SourceFactor.DST_ALPHA;
            case 0x0305 -> SourceFactor.ONE_MINUS_DST_ALPHA;
            case 0x0306 -> SourceFactor.DST_COLOR;
            case 0x0307 -> SourceFactor.ONE_MINUS_DST_COLOR;
            case 0x8001 -> SourceFactor.CONSTANT_COLOR;
            case 0x8002 -> SourceFactor.ONE_MINUS_CONSTANT_COLOR;
            case 0x8003 -> SourceFactor.CONSTANT_ALPHA;
            case 0x8004 -> SourceFactor.ONE_MINUS_CONSTANT_ALPHA;
            case 0x0308 -> SourceFactor.SRC_ALPHA_SATURATE;
            default -> SourceFactor.ONE;
        };
    }

    private static DestFactor destFactor(int gl) {
        return switch (gl) {
            case 0 -> DestFactor.ZERO;
            case 1 -> DestFactor.ONE;
            case 0x0300 -> DestFactor.DST_COLOR;
            case 0x0301 -> DestFactor.ONE_MINUS_DST_COLOR;
            case 0x0302 -> DestFactor.SRC_ALPHA;
            case 0x0303 -> DestFactor.ONE_MINUS_SRC_ALPHA;
            case 0x0304 -> DestFactor.DST_ALPHA;
            case 0x0305 -> DestFactor.ONE_MINUS_DST_ALPHA;
            case 0x0306 -> DestFactor.SRC_COLOR;
            case 0x0307 -> DestFactor.ONE_MINUS_SRC_COLOR;
            case 0x8001 -> DestFactor.CONSTANT_COLOR;
            case 0x8002 -> DestFactor.ONE_MINUS_CONSTANT_COLOR;
            case 0x8003 -> DestFactor.CONSTANT_ALPHA;
            case 0x8004 -> DestFactor.ONE_MINUS_CONSTANT_ALPHA;
            default -> DestFactor.ZERO;
        };
    }

    // ---- passes -----------------------------------------------------------

    /**
     * Collects sampled textures that alias this draw's render targets.  D3D11
     * forbids binding a resource as RTV/DSV and SRV in the same draw, and GL
     * feedback sampling has undefined results anyway.  Each aliased source is
     * copied once per pass into a cached draw snapshot, after closing any open
     * pass so the copy does not race the render-target binding.  The returned
     * map is passed to {@link #bindSamplers} to substitute the snapshot views.
     */
    private @Nullable Map<GpuTexture, GpuTextureView> prepareDrawSnapshots(
        GpuDevice device,
        CompatProgram program,
        GpuTextureView @Nullable [] colorViews,
        @Nullable GpuTextureView depthView) {
        GlProgramHandle handle = program.handle;
        if (handle == null || colorViews == null) {
            return null;
        }
        ArrayList<GpuTexture> aliasSources = null;
        for (String samplerName : handle.samplerNames()) {
            if (handle.isBufferSampler(samplerName)) {
                continue;
            }
            Integer unit = program.samplerUnits.get(samplerName);
            int resolvedUnit = unit == null ? 0 : unit;
            CompatTexture texture = boundTextureForUnit(resolvedUnit, true);
            if (texture == null || !texture.defined) {
                continue;
            }
            GpuTexture source = texture.gpuTexture();
            if (source == null || source.isClosed()
                || !aliasesAnyTarget(source, colorViews, depthView)) {
                continue;
            }
            // The snapshot holds mip 0 only; a sampler viewing another base
            // level cannot be served from it.
            if (texture.viewBaseMip + texture.effectiveBaseLevel() != 0) {
                continue;
            }
            if (aliasSources == null) {
                aliasSources = new ArrayList<>(4);
            }
            boolean seen = false;
            for (int i = 0; i < aliasSources.size(); ++i) {
                if (aliasSources.get(i) == source) {
                    seen = true;
                    break;
                }
            }
            if (!seen) {
                aliasSources.add(source);
            }
        }
        if (aliasSources == null) {
            return null;
        }
        boolean reuse = this.openPass != null
            && sameViews(this.openPassColors, colorViews)
            && this.openPassDepth == depthView
            && viewsOpen(colorViews)
            && (depthView == null || !depthView.isClosed());
        if (reuse) {
            for (int i = 0; i < aliasSources.size(); ++i) {
                GpuTextureView snapshot = this.passSnapshots.get(aliasSources.get(i));
                if (snapshot == null || snapshot.isClosed()) {
                    reuse = false;
                    break;
                }
            }
        }
        if (!reuse) {
            // The copy runs on the immediate context.  Closing the pass first
            // keeps the aliased target from being bound as an RTV while the
            // copy reads it, and gives the next draw a clean pass.
            closePass();
            this.passSnapshots.clear();
            for (int i = 0; i < aliasSources.size(); ++i) {
                GpuTexture source = aliasSources.get(i);
                GpuTextureView snapshot = GlCompatService.snapshotTextureForDraw(source);
                if (snapshot != null && !snapshot.isClosed()) {
                    this.passSnapshots.put(source, snapshot);
                }
            }
        }
        IdentityHashMap<GpuTexture, GpuTextureView> overrides =
            new IdentityHashMap<>();
        for (int i = 0; i < aliasSources.size(); ++i) {
            GpuTexture source = aliasSources.get(i);
            GpuTextureView snapshot = this.passSnapshots.get(source);
            if (snapshot != null && !snapshot.isClosed()) {
                overrides.put(source, snapshot);
            }
        }
        return overrides.isEmpty() ? null : overrides;
    }

    private static boolean aliasesAnyTarget(
        GpuTexture source,
        GpuTextureView @Nullable [] colorViews,
        @Nullable GpuTextureView depthView) {
        if (depthView != null && depthView.texture() == source) {
            return true;
        }
        for (GpuTextureView view : colorViews) {
            if (view != null && view.texture() == source) {
                return true;
            }
        }
        return false;
    }

    private RenderPass passFor(
        GpuTextureView @Nullable [] colorViews, @Nullable GpuTextureView depthView) {
        // Compare the actual view objects, not identity hash codes: a hash can
        // be reused after the old view is collected, and a stale pass would
        // then still reference a destroyed render target (invalid RTV use that
        // removes a WARP device).  A view that was closed invalidates the pass
        // no matter what the key says.
        if (this.openPass != null
            && sameViews(this.openPassColors, colorViews)
            && this.openPassDepth == depthView
            && viewsOpen(colorViews)
            && (depthView == null || !depthView.isClosed())) {
            return this.openPass;
        }
        closePass();
        CommandEncoder encoder = encoder();
        // The per-pass GPU profiler groups samples by label.  Every compat pass
        // would otherwise share one name; the GL program and draw framebuffer
        // id split the shader pack's programs and targets (colortex
        // ping-pong, shadow, composite) apart without changing any rendering
        // state.
        String passLabel = "glcompat prog=" + this.currentProgram + " fbo="
            + (this.drawFboId == 0 ? "default" : this.drawFboId);
        RenderPass pass;
        if (encoder instanceof Dx11CompatRenderPassFactory factory) {
            pass = factory.createCompatRenderPass(
                (java.util.function.Supplier<String>) () -> passLabel,
                colorViews,
                depthView);
        } else {
            GpuTextureView first = null;
            for (GpuTextureView view : colorViews) {
                if (view != null) {
                    first = view;
                    break;
                }
            }
            if (first == null) {
                throw new IllegalStateException("compat render pass has no color attachment");
            }
            if (colorViews.length > 1) {
                GlCompatLog.warnOnce(
                    "mrt-fallback",
                    "command encoder cannot open multi-target passes; only the first of {} targets is bound",
                    colorViews.length);
            }
            pass = encoder.createRenderPass(
                (java.util.function.Supplier<String>) () -> passLabel,
                first,
                OptionalInt.empty(),
                depthView,
                OptionalDouble.empty());
        }
        this.openPass = pass;
        this.openPassColors = colorViews.clone();
        this.openPassDepth = depthView;
        return pass;
    }

    private static boolean sameViews(
        GpuTextureView @Nullable [] left, GpuTextureView @Nullable [] right) {
        if (left == null || right == null || left.length != right.length) {
            return false;
        }
        for (int i = 0; i < left.length; ++i) {
            if (left[i] != right[i]) {
                return false;
            }
        }
        return true;
    }

    private static boolean viewsOpen(GpuTextureView @Nullable [] views) {
        for (GpuTextureView view : views) {
            if (view != null && view.isClosed()) {
                return false;
            }
        }
        return true;
    }

    public void closePass() {
        if (this.openPass != null) {
            this.openPass.close();
            this.openPass = null;
            this.openPassColors = null;
            this.openPassDepth = null;
            // Snapshots describe the contents seen when this pass opened.
            // Once the pass is gone they no longer match the targets.
            this.passSnapshots.clear();
        }
    }

    private void uploadUniforms(GpuDevice device, CompatProgram program, RenderPass pass) {
        if (program.uniformBytes <= 0) {
            return;
        }
        int size = (program.uniformBytes + 255) & ~255;
        if (program.uniformBuffer == null || program.uniformBuffer.isClosed()
            || program.uniformBuffer.size() < size) {
            if (program.uniformBuffer != null && !program.uniformBuffer.isClosed()) {
                program.uniformBuffer.close();
            }
            // The native uniform path consumes the CPU shadow and copies it
            // into the pipeline's own dynamic constant buffer.  A real
            // constant-buffer resource would add nothing and belongs to an
            // exclusive D3D11 binding class.
            program.uniformBuffer = device.createBuffer(
                (java.util.function.Supplier<String>) () -> "glcompat-uniforms-" + program.id,
                Dx11Native.USAGE_CPU_SHADOW,
                Math.max(256, size));
            program.uniformDirty = true;
        }
        if (program.uniformDirty) {
            ByteBuffer data = ByteBuffer.wrap(program.uniformScratch, 0, program.uniformBytes);
            CommandEncoder encoder = encoder();
            if (encoder != null) {
                encoder.writeToBuffer(
                    new GpuBufferSlice(program.uniformBuffer, 0, program.uniformBytes), data);
            }
            program.uniformDirty = false;
        }
        // Every pass keeps its own uniform table. A newly opened pass must
        // receive the current block even when no glUniform* call happened
        // since the previous draw; otherwise the pipeline's dynamic constant
        // buffer still holds whatever the last pass uploaded.
        if (program.uniformBlockSlice == null
            || program.uniformBlockSliceBuffer != program.uniformBuffer
            || program.uniformBlockSliceBytes != program.uniformBytes) {
            program.uniformBlockSlice =
                new GpuBufferSlice(program.uniformBuffer, 0, program.uniformBytes);
            program.uniformBlockSliceBuffer = program.uniformBuffer;
            program.uniformBlockSliceBytes = program.uniformBytes;
        }
        pass.setUniform(GlCompatService.UNIFORM_BLOCK, program.uniformBlockSlice);
    }

    /**
     * Binds explicit {@code uniform BlockName { ... }} blocks. The mod
     * attached a buffer to a binding point with
     * {@code glBindBufferBase/Range}; the program mapped the block to that
     * point with {@code glUniformBlockBinding}. Binding by block name is
     * exactly how the native pipeline resolves its reflected cbuffers.
     */
    private void bindUniformBlocks(CompatProgram program, RenderPass pass) {
        for (Map.Entry<String, Integer> entry : program.uniformBlockBindings.entrySet()) {
            CompatBuffer buffer = uniformBuffer(entry.getValue());
            if (buffer == null || buffer.buffer == null || buffer.buffer.isClosed()) {
                continue;
            }
            long size = Math.min(buffer.byteSize, buffer.buffer.size());
            if (size <= 0) {
                continue;
            }
            syncMappedBeforeUse(buffer);
            GpuBufferSlice slice = buffer.uniformSlice();
            if (slice != null) {
                pass.setUniform(entry.getKey(), slice);
            }
        }
    }

    private void bindSamplers(
        GpuDevice device,
        CompatProgram program,
        RenderPass pass,
        @Nullable Map<GpuTexture, GpuTextureView> drawSnapshots) {
        GlProgramHandle handle = program.handle;
        if (handle == null) {
            return;
        }
        for (String samplerName : handle.samplerNames()) {
            if (handle.isBufferSampler(samplerName)) {
                bindBufferSampler(program, samplerName, pass);
                continue;
            }
            Integer unit = program.samplerUnits.get(samplerName);
            if (unit == null) {
                unit = 0;
            }
            CompatTexture texture = boundTextureForUnit(unit, true);
            if (texture == null || !texture.defined || texture.gpuTexture() == null) {
                GlCompatLog.warnOnce(
                    "sampler" + samplerName,
                    "no texture bound for sampler '{}' (unit {}); binding skipped",
                    samplerName, unit);
                continue;
            }
            GpuTextureView view = null;
            if (drawSnapshots != null) {
                GpuTextureView snapshot = drawSnapshots.get(texture.gpuTexture());
                if (snapshot != null && !snapshot.isClosed()) {
                    view = snapshot;
                }
            }
            if (view == null) {
                view = texture.samplingView(device);
            }
            GpuSampler sampler = null;
            Integer samplerObjectId = this.unitSampler.get(unit);
            if (samplerObjectId != null) {
                sampler = samplerForBinding(device, samplerObjectId, texture);
            }
            if (sampler == null) {
                sampler = texture.sampler(device);
            }
            if (view != null && sampler != null) {
                pass.bindTexture(samplerName, view, sampler);
            }
        }
    }

    /**
     * Binds one buffer-texture sampler.  The compat pipeline declares the
     * sampler as a TEXEL_BUFFER uniform; the native pass turns the attached
     * buffer shadow into an emulated typed-buffer texture at the binding's
     * SRV slot on the buffered path.
     */
    private void bindBufferSampler(
        CompatProgram program, String samplerName, RenderPass pass) {
        Integer boundUnit = program.samplerUnits.get(samplerName);
        int unit = boundUnit == null ? 0 : boundUnit;
        CompatTexture texture = boundBufferTexture(unit);
        if (texture == null) {
            GlCompatLog.warnOnce(
                "buffertex" + samplerName,
                "no buffer texture bound for sampler '{}' (unit {}); binding skipped",
                samplerName, unit);
            GlCompatService.clearPassUniform(pass, samplerName);
            return;
        }
        CompatBuffer buffer = this.buffers.get(texture.bufferId);
        if (buffer == null || buffer.buffer == null || buffer.buffer.isClosed()
            || texture.bufferSize <= 0 || texture.bufferOffset < 0
            || texture.bufferOffset > buffer.byteSize
            || texture.bufferSize > buffer.byteSize - texture.bufferOffset) {
            GlCompatLog.warnOnce(
                "buffertexbuf" + samplerName,
                "buffer texture for sampler '{}' has no usable buffer store; binding skipped",
                samplerName);
            GlCompatService.clearPassUniform(pass, samplerName);
            return;
        }
        syncMappedBeforeUse(buffer);
        long offset = texture.bufferOffset;
        long available = buffer.buffer.size() - offset;
        long size = Math.min(texture.bufferSize, available);
        if (size <= 0) {
            GlCompatService.clearPassUniform(pass, samplerName);
            return;
        }
        // The D3D11 texel path addresses the slice from element zero, so the
        // buffer-texture offset and length travel with the slice instead of
        // being rounded to the whole store.
        pass.setUniform(samplerName, new GpuBufferSlice(buffer.buffer, offset, size));
    }

    /**
     * Resolves a bound GL sampler name. Names owned by the engine resolve
     * directly to the device sampler (and its native handle); names created
     * through raw GL resolve through the compat sampler state.
     */
    @Nullable GpuSampler samplerForBinding(@Nullable GpuDevice device, int samplerObjectId) {
        return samplerForBinding(device, samplerObjectId, null);
    }

    @Nullable GpuSampler samplerForBinding(
        @Nullable GpuDevice device, int samplerObjectId, @Nullable CompatTexture texture) {
        GpuSampler engineSampler = GlSamplerNames.get(samplerObjectId);
        if (engineSampler != null) {
            return engineSampler;
        }
        CompatSamplerState state = this.samplers.get(samplerObjectId);
        if (state == null || device == null) {
            return null;
        }
        return samplerFor(device, state, texture);
    }

    /** Test/diagnostic accessor: the sampler bound to one texture unit. */
    @Nullable GpuSampler boundSamplerForUnit(int unit) {
        Integer samplerObjectId = this.unitSampler.get(unit);
        return samplerObjectId == null ? null : samplerForBinding(null, samplerObjectId);
    }

    private GpuSampler samplerFor(
        GpuDevice device, CompatSamplerState state, @Nullable CompatTexture texture) {
        // GL sampler-object LOD clamps are relative to the bound texture's
        // BASE_LEVEL, like the D3D11 sampling view rooted at the same level.
        // The texture's BASE/MAX level still bounds the selectable range.
        boolean mip = CompatTexture.isMipmapFilter(state.minFilter);
        float cap = texture != null
            ? Math.max(0, texture.effectiveMaxLevel() - texture.effectiveBaseLevel())
            : 0.0f;
        float maxLod = 0.0f;
        float minLod = 0.0f;
        if (mip) {
            float requested = Float.isNaN(state.maxLod) ? cap : state.maxLod;
            maxLod = Math.max(0.0f, Math.min(requested, cap));
            float requestedMin = Float.isNaN(state.minLod) || state.minLod < 0.0f
                ? 0.0f : state.minLod;
            minLod = Math.max(0.0f, Math.min(requestedMin, maxLod));
        }
        if (state.sampler != null && !state.closed
            && state.appliedMinLod == minLod && state.appliedMaxLod == maxLod) {
            return state.sampler;
        }
        if (state.sampler != null && !state.closed) {
            state.sampler.close();
        }
        state.sampler = null;
        int anisotropy = Math.max(1, Math.round(state.maxAnisotropy));
        boolean compare = state.compareMode == GL_COMPARE_REF_TO_TEXTURE;
        GpuSampler created = GlCompatService.createCompatSampler(
            device,
            GLSamplerMap.addressMode(state.wrapS),
            GLSamplerMap.addressMode(state.wrapT),
            GLSamplerMap.addressMode(state.wrapR),
            GLSamplerMap.filter(state.minFilter, state.magFilter, state.maxAnisotropy),
            anisotropy,
            state.lodBias,
            minLod,
            maxLod,
            compare ? state.compareFunc : 0,
            state.borderColor[0],
            state.borderColor[1],
            state.borderColor[2],
            state.borderColor[3]);
        if (created == null) {
            if (compare) {
                GlCompatLog.warnOnce(
                    "samplerCompare",
                    "comparison samplers are unavailable on this device; shadow lookups "
                        + "fall back to a plain sampler");
            }
            com.mojang.blaze3d.textures.FilterMode minMode =
                GLSamplerMap.isMinLinear(state.minFilter)
                    ? com.mojang.blaze3d.textures.FilterMode.LINEAR
                    : com.mojang.blaze3d.textures.FilterMode.NEAREST;
            com.mojang.blaze3d.textures.FilterMode magMode =
                GLSamplerMap.isMagLinear(state.magFilter)
                    ? com.mojang.blaze3d.textures.FilterMode.LINEAR
                    : com.mojang.blaze3d.textures.FilterMode.NEAREST;
            created = device.createSampler(
                GLSamplerMap.fallbackAddressMode(state.wrapS),
                GLSamplerMap.fallbackAddressMode(state.wrapT),
                minMode,
                magMode,
                anisotropy,
                OptionalDouble.of(maxLod));
        }
        state.sampler = created;
        state.closed = false;
        state.appliedMinLod = minLod;
        state.appliedMaxLod = maxLod;
        return created;
    }

    // ---- buffer mapping (glMapBuffer/glUnmapBuffer) ------------------------

    /** GL_MAP_FLUSH_EXPLICIT_BIT: only glFlushMappedBufferRange publishes writes. */
    private static final int GL_MAP_FLUSH_EXPLICIT_BIT = 0x0010;

    /**
     * One open mapping. Buffers with a native CPU shadow map their Java mirror
     * ({@code view == null}); all other buffers keep the native mapped view and
     * become visible to the GPU when the view closes or a flush diff runs.
     * Mirror mappings keep a snapshot of the mapped bytes at map time so
     * glFlushMappedBufferRange and unmap upload only the spans the client
     * actually changed. Native mappings track the same snapshot natively.
     * Mappings created with GL_MAP_FLUSH_EXPLICIT_BIT are published by
     * glFlushMappedBufferRange; unmap discards them instead of rescanning the
     * whole mapping for spans the client already flushed.
     */
    private static final class BufferMapping {
        final GpuBuffer.@Nullable MappedView view;
        final long offset;
        final long size;
        final boolean write;
        final int accessFlags;
        final boolean explicitFlush;
        final @Nullable ByteBuffer snapshot;

        BufferMapping(
            GpuBuffer.@Nullable MappedView view, long offset, long size,
            boolean write, int accessFlags, @Nullable ByteBuffer snapshot) {
            this.view = view;
            this.offset = offset;
            this.size = size;
            this.write = write;
            this.accessFlags = accessFlags;
            this.explicitFlush = (accessFlags & GL_MAP_FLUSH_EXPLICIT_BIT) != 0;
            this.snapshot = snapshot;
        }
    }

    private final Map<CompatBuffer, BufferMapping> openMappings = new HashMap<>();

    /**
     * glMapBuffer/glMapBufferRange: maps the requested device-buffer range.
     * Buffers with a native CPU shadow are mapped through the Java mirror, so
     * a persistent mapping's writes reach {@code passSetUniform} on flush
     * instead of staying in a native mapping the shadow never observes.
     */
    public ByteBuffer mapBuffer(CompatBuffer buffer, int access, long offset, long size) {
        int flags = switch (access) {
            case GL_READ_ONLY -> 0x0001;                        // GL_MAP_READ_BIT
            case GL_WRITE_ONLY -> 0x0002;                       // GL_MAP_WRITE_BIT
            case GL_READ_WRITE -> 0x0003;
            default -> 0;
        };
        if (flags == 0) {
            GLError.raise(GLError.INVALID_ENUM);
            return null;
        }
        return mapBufferInternal(buffer, flags, offset, size);
    }

    private ByteBuffer mapBufferInternal(
        CompatBuffer buffer, int accessFlags, long offset, long size) {
        if (buffer == null || size <= 0) {
            GLError.raise(GLError.INVALID_VALUE);
            return null;
        }
        if (offset < 0 || offset > buffer.byteSize || size > buffer.byteSize - offset) {
            GLError.raise(GLError.INVALID_VALUE);
            return null;
        }
        boolean read = (accessFlags & 0x0001) != 0;            // GL_MAP_READ_BIT
        boolean write = (accessFlags & 0x0002) != 0;           // GL_MAP_WRITE_BIT
        if (!read && !write) {
            GLError.raise(GLError.INVALID_OPERATION);
            return null;
        }
        if (buffer.immutable) {
            int allowed = buffer.storageFlags & 0x0003;
            if ((read && (allowed & 0x0001) == 0) || (write && (allowed & 0x0002) == 0)) {
                GLError.raise(GLError.INVALID_OPERATION);
                return null;
            }
        }
        if (this.openMappings.containsKey(buffer)) {
            GlCompatLog.warnOnce("doublemap" + buffer.id, "buffer {} already mapped", buffer.id);
            GLError.raise(GLError.INVALID_OPERATION);
            return null;
        }
        CommandEncoder encoder = encoder();
        if (buffer.buffer == null || encoder == null) {
            GLError.raise(GLError.INVALID_VALUE);
            return null;
        }
        // A mapping may write the range before it is unmapped, so the retained
        // glBufferData payload stops describing the buffer here.
        buffer.stagedCopySource = null;
        if (buffer.mirror != null) {
            // Start the mapping from the authoritative CPU shadow. GL only
            // defines the contents the client wrote, but a persistent mapping
            // may cover bytes written before it was created.
            refreshMirror(buffer, offset, size, encoder);
            ByteBuffer view = buffer.mirrorView(offset, size);
            if (view == null) {
                GLError.raise(GLError.INVALID_VALUE);
                return null;
            }
            ByteBuffer snapshot = write ? snapshotBytes(view) : null;
            this.openMappings.put(
                buffer, new BufferMapping(null, offset, size, write, accessFlags, snapshot));
            return view;
        }
        boolean autoFlush = (accessFlags & GL_MAP_FLUSH_EXPLICIT_BIT) == 0;
        GpuBuffer.MappedView view = GlCompatService.mapBuffer(
            buffer.buffer, offset, size, read, write, autoFlush);
        if (view == null) {
            view = encoder.mapBuffer(
                new GpuBufferSlice(buffer.buffer, offset, size), read, write);
        }
        this.openMappings.put(
            buffer, new BufferMapping(view, offset, size, write, accessFlags, null));
        ByteBuffer data = view.data();
        return data.duplicate().order(data.order());
    }

    /** Copies a mapping view so later writes can be diffed against its start state. */
    private static ByteBuffer snapshotBytes(ByteBuffer view) {
        ByteBuffer copy = ByteBuffer.allocateDirect(view.capacity())
            .order(ByteOrder.nativeOrder());
        ByteBuffer source = view.duplicate();
        source.position(0);
        source.limit(view.capacity());
        copy.put(source);
        copy.flip();
        return copy;
    }

    /** Copies the native CPU shadow into the mirror before a new mapping. */
    private void refreshMirror(
        CompatBuffer buffer, long offset, long size, CommandEncoder encoder) {
        ByteBuffer mirror = buffer.mirrorView(offset, size);
        if (mirror == null) {
            return;
        }
        try (GpuBuffer.MappedView view = encoder.mapBuffer(
            new GpuBufferSlice(buffer.buffer, offset, size), true, false)) {
            ByteBuffer source = view.data().duplicate();
            if (source.remaining() > mirror.remaining()) {
                source.limit(source.position() + mirror.remaining());
            }
            mirror.put(source);
        } catch (RuntimeException e) {
            GlCompatLog.warnOnce(
                "mirrorrefresh" + buffer.id,
                "could not read buffer {} shadow into its mapping mirror: {}",
                buffer.id, e.toString());
        }
    }

    /** Exclusive end of the last byte differing in {@code [start, end)}. */
    static int mirrorDiffEnd(
        ByteBuffer live, ByteBuffer snapshot, int start, int end) {
        int index = end;
        while (index - start >= 8) {
            int word = index - 8;
            if (live.getLong(word) != snapshot.getLong(word)) {
                break;
            }
            index = word;
        }
        while (index > start + 1
            && live.get(index - 1) == snapshot.get(index - 1)) {
            --index;
        }
        return index;
    }

    /** Pushes changed bytes of a mirror mapping span to the device. */
    private void uploadMirrorChanges(
        CompatBuffer buffer, BufferMapping mapping, long relStart, long relEnd) {
        if (!mapping.write || mapping.snapshot == null || buffer.buffer == null) {
            return;
        }
        long clampedStart = Math.max(0L, Math.min(mapping.size, relStart));
        long clampedEnd = Math.max(clampedStart, Math.min(mapping.size, relEnd));
        if (clampedEnd <= clampedStart) {
            return;
        }
        ByteBuffer live = buffer.mirrorView(mapping.offset, mapping.size);
        if (live == null) {
            return;
        }
        CommandEncoder encoder = encoder();
        if (encoder == null) {
            return;
        }
        ByteBuffer snapshot = mapping.snapshot;
        int limit = (int) Math.min(live.capacity(), snapshot.capacity());
        int start = (int) Math.min(clampedStart, limit);
        int end = (int) Math.min(clampedEnd, limit);
        if (end <= start) {
            return;
        }
        ByteBuffer liveRange = live.duplicate();
        liveRange.position(start).limit(end);
        ByteBuffer snapshotRange = snapshot.duplicate();
        snapshotRange.position(start).limit(end);
        int mismatch = liveRange.mismatch(snapshotRange);
        if (mismatch < 0) {
            return;
        }
        int first = start + mismatch;
        int lastExclusive = mirrorDiffEnd(live, snapshot, first, end);
        int spanLength = lastExclusive - first;
        ByteBuffer span = buffer.mirrorView(mapping.offset + first, spanLength);
        if (span == null) {
            return;
        }
        // Unchanged bytes between the first and last modified byte already
        // hold the shadow content, so one upload covering that span is
        // equivalent to one upload per fragmented run.
        encoder.writeToBuffer(
            new GpuBufferSlice(buffer.buffer, mapping.offset + first, spanLength),
            span);
        ByteBuffer liveSpan = live.duplicate();
        liveSpan.position(first).limit(lastExclusive);
        ByteBuffer snapshotSpan = snapshot.duplicate();
        snapshotSpan.position(first).limit(lastExclusive);
        snapshotSpan.put(liveSpan);
    }

    /** Publishes pending mapped writes before a consumer reads the buffer. */
    private void syncMappedBeforeUse(CompatBuffer buffer) {
        if (buffer == null || !this.openMappings.containsKey(buffer)) {
            return;
        }
        BufferMapping mapping = this.openMappings.get(buffer);
        if (mapping == null || !mapping.write || mapping.explicitFlush) {
            return;
        }
        if (mapping.view != null) {
            if (buffer.buffer != null && mapping.size > 0) {
                com.xgdt.dx11.dx11.GlCompatService.flushMappedBuffer(
                    buffer.buffer, 0L, mapping.size);
            }
            return;
        }
        uploadMirrorChanges(buffer, mapping, 0L, mapping.size);
    }

    /**
     * glMapBufferRange access flags are a bitfield, unlike glMapBuffer's enum.
     * Reads/writes stay enabled for the whole mapping; the D3D11 map call is
     * the actual access authority.
     */
    public ByteBuffer mapBufferRange(CompatBuffer buffer, long offset, long size, int access) {
        if (buffer == null || size <= 0) {
            GLError.raise(GLError.INVALID_VALUE);
            return null;
        }
        return mapBufferInternal(buffer, access, offset, size);
    }

    /**
     * glFlushMappedBufferRange: publishes the changed spans of writes made
     * through a mapping.  Offsets are relative to the mapping start. Mirror
     * mappings upload only differing spans; native mappings diff and upload
     * through the native flush entry point, which also bumps the buffer
     * revision when bytes changed.
     */
    public void flushMappedBufferRange(CompatBuffer buffer, long offset, long size) {
        BufferMapping mapping = buffer == null ? null : this.openMappings.get(buffer);
        if (mapping == null) {
            GLError.raise(GLError.INVALID_OPERATION);
            return;
        }
        if (offset < 0 || size < 0 || offset > mapping.size
            || size > mapping.size - offset) {
            GLError.raise(GLError.INVALID_VALUE);
            return;
        }
        if (!mapping.write || size == 0) {
            return;
        }
        if (mapping.view != null) {
            if (buffer.buffer != null) {
                com.xgdt.dx11.dx11.GlCompatService.flushMappedBuffer(
                    buffer.buffer, offset, size);
            }
            return;
        }
        uploadMirrorChanges(buffer, mapping, offset, offset + size);
    }

    /**
     * glUnmapBuffer: releases the mapped view and publishes changed spans for
     * implicit-flush mappings; explicit-flush mappings were already published
     * by glFlushMappedBufferRange and are discarded without another scan.
     */
    public boolean unmapBuffer(CompatBuffer buffer) {
        BufferMapping mapping = buffer == null ? null : this.openMappings.remove(buffer);
        if (mapping == null) {
            GLError.raise(GLError.INVALID_OPERATION);
            return false;
        }
        if (mapping.view != null) {
            if (mapping.explicitFlush) {
                // Explicit-flush mappings already published their written
                // ranges through glFlushMappedBufferRange; unflushed bytes are
                // undefined under GL and do not trigger a whole-mapping scan.
                com.xgdt.dx11.dx11.GlCompatService.discardMappedView(mapping.view);
            } else {
                mapping.view.close();
            }
        } else if (mapping.write && !mapping.explicitFlush) {
            uploadMirrorChanges(buffer, mapping, 0L, mapping.size);
        }
        return true;
    }

    public ByteBuffer mapNamedBuffer(int bufferId, int access) {
        CompatBuffer buffer = namedBuffer(bufferId);
        if (buffer == null) {
            return null;
        }
        return mapBuffer(buffer, access, 0, buffer.byteSize);
    }

    public ByteBuffer mapNamedBufferRange(
        int bufferId, long offset, long size, int access) {
        CompatBuffer buffer = namedBuffer(bufferId);
        if (buffer == null) {
            return null;
        }
        return mapBufferRange(buffer, offset, size, access);
    }

    public void flushMappedNamedBufferRange(int bufferId, long offset, long size) {
        CompatBuffer buffer = namedBuffer(bufferId);
        if (buffer != null) {
            flushMappedBufferRange(buffer, offset, size);
        }
    }

    public boolean unmapNamedBuffer(int bufferId) {
        CompatBuffer buffer = namedBuffer(bufferId);
        if (buffer == null) {
            return false;
        }
        return unmapBuffer(buffer);
    }

    /** Drops an open mapping when its storage is replaced or deleted. */
    private void discardMapping(CompatBuffer buffer) {
        BufferMapping mapping = this.openMappings.remove(buffer);
        if (mapping != null && mapping.view != null) {
            com.xgdt.dx11.dx11.GlCompatService.discardMappedView(mapping.view);
        }
    }

    private static boolean isLinear(int filter) {
        return filter == GL_LINEAR || filter == GL_LINEAR_MIPMAP_NEAREST || filter == GL_LINEAR_MIPMAP_LINEAR;
    }

    // ---- clears / readback / blits ----------------------------------------

    /** D3D11 colour-write mask for one GL draw-buffer slot. */
    private int colorWriteMask(int slot) {
        final boolean r;
        final boolean g;
        final boolean b;
        final boolean a;
        if (slot >= 0 && slot < CompatFramebuffer.MAX_COLOR_ATTACHMENTS
            && this.indexedColorMaskSet[slot]) {
            r = this.indexedColorMask[slot * 4];
            g = this.indexedColorMask[slot * 4 + 1];
            b = this.indexedColorMask[slot * 4 + 2];
            a = this.indexedColorMask[slot * 4 + 3];
        } else {
            r = this.colorMaskR;
            g = this.colorMaskG;
            b = this.colorMaskB;
            a = this.colorMaskA;
        }
        return (r ? 1 : 0) | (g ? 2 : 0) | (b ? 4 : 0) | (a ? 8 : 0);
    }

    /** Package-private test hook: effective write mask for one draw buffer. */
    int effectiveColorMask(int slot) {
        return colorWriteMask(slot);
    }

    /** The colour attachment view a draw-buffer slot clears, or null. */
    private @Nullable GpuTextureView colorSlotView(
        GpuDevice device, @Nullable CompatFramebuffer fbo, int slot) {
        if (fbo == null) {
            return slot == 0 ? GlCompatService.mainTarget() : null;
        }
        int attachment = fbo.drawBufferAttachment(slot);
        if (attachment < 0) {
            return null;
        }
        CompatTexture texture = fbo.colors[attachment];
        return texture == null ? null : texture.levelView(device, fbo.colorLevels[attachment]);
    }

    /** The depth/stencil attachment view a clear targets, or null. */
    private @Nullable GpuTextureView clearDepthView(
        GpuDevice device, @Nullable CompatFramebuffer fbo) {
        if (fbo == null) {
            return GlCompatService.mainDepthView();
        }
        return fbo.depth == null ? null : fbo.depth.levelView(device, fbo.depthLevel);
    }

    /**
     * True when a GL clear is limited to a region (scissor test) or to a
     * partial write mask. Native clears keep the exact GL semantics.
     */
    private boolean clearUsesScissor() {
        return this.scissorEnabled;
    }

    public void clear(int mask) {
        closePass();
        CommandEncoder encoder = encoder();
        GpuDevice device = device();
        if (encoder == null || device == null) {
            return;
        }
        CompatFramebuffer fbo = this.drawFboId == 0 ? null : this.framebuffers.get(this.drawFboId);
        boolean clearColor = (mask & GL_COLOR_BUFFER_BIT) != 0;
        boolean clearDepth = (mask & GL_DEPTH_BUFFER_BIT) != 0;
        boolean clearStencil = (mask & GL_STENCIL_BUFFER_BIT) != 0;
        logClearState(fbo, clearColor, clearDepth, clearStencil);
        boolean hasRect = clearUsesScissor();
        int rx = this.scissor[0];
        int ry = this.scissor[1];
        int rw = this.scissor[2];
        int rh = this.scissor[3];
        if (clearColor) {
            int slots = fbo == null ? 1 : fbo.activeDrawBufferCount();
            for (int slot = 0; slot < slots; ++slot) {
                GpuTextureView view = colorSlotView(device, fbo, slot);
                if (view == null) {
                    continue;
                }
                int colorMask = colorWriteMask(slot);
                if (!GlCompatService.clearColorViewEx(
                        view,
                        this.clearColor[0], this.clearColor[1],
                        this.clearColor[2], this.clearColor[3],
                        hasRect, rx, ry, rw, rh, colorMask,
                        this.framebufferSrgbEnabled)) {
                    // Non-D3D11 fallback: the compatibility encoder only has a
                    // whole-texture 8-bit clear. The real D3D11 path always
                    // takes the exact native clear above.
                    CompatTexture texture = fbo == null ? null : fbo.colors[fbo.drawBufferAttachment(slot)];
                    GpuTexture target = texture != null
                        ? texture.gpuTexture()
                        : GlCompatService.mainTargetTexture();
                    if (target != null) {
                        encoder.clearColorTexture(target, clearColorArgb());
                    }
                }
            }
        }
        if (clearDepth || clearStencil) {
            GpuTextureView view = clearDepthView(device, fbo);
            if (view == null) {
                if (clearDepth) {
                    GlCompatLog.warnOnce(
                        "cleardepth0",
                        "depth clear without a depth attachment ignored");
                }
                if (clearStencil) {
                    GlCompatLog.warnOnce(
                        "clearstencil0",
                        "stencil clear without a depth/stencil attachment ignored");
                }
                return;
            }
            if (!GlCompatService.clearDepthStencilViewEx(
                    view, clearDepth, (float) this.clearDepth, this.depthWriteMask,
                    clearStencil, this.clearStencil, this.stencilWriteMaskGL,
                    hasRect, rx, ry, rw, rh)) {
                GpuTexture target = fbo == null
                    ? GlCompatService.mainDepthTexture()
                    : (fbo.depth == null ? null : fbo.depth.gpuTexture());
                if (target != null) {
                    GlCompatService.clearDepthStencilTexture(
                        target, clearDepth, this.clearDepth, clearStencil, this.clearStencil);
                }
            }
        }
    }

    /**
     * glClearBufferfv/iv/uiv: clears one draw buffer of the bound framebuffer.
     * {@code GL_COLOR} addresses a draw-buffer slot, not an attachment index.
     * The scissor rectangle and the per-target write masks apply exactly as
     * they do to glClear.
     */
    public void clearBuffer(int buffer, int drawBuffer, float red, float green, float blue, float alpha) {
        closePass();
        CommandEncoder encoder = encoder();
        GpuDevice device = device();
        if (encoder == null || device == null) {
            return;
        }
        CompatFramebuffer fbo = this.drawFboId == 0 ? null : this.framebuffers.get(this.drawFboId);
        boolean hasRect = clearUsesScissor();
        int rx = this.scissor[0];
        int ry = this.scissor[1];
        int rw = this.scissor[2];
        int rh = this.scissor[3];
        if (buffer == GL_DEPTH) {
            GpuTextureView view = clearDepthView(device, fbo);
            if (view == null) {
                GlCompatLog.warnOnce(
                    "clearbufferdepth", "glClearBufferfv(GL_DEPTH) without a depth attachment ignored");
            } else if (!GlCompatService.clearDepthStencilViewEx(
                    view, true, red, this.depthWriteMask,
                    false, 0, 0, hasRect, rx, ry, rw, rh)) {
                GpuTexture depth = fbo == null
                    ? GlCompatService.mainDepthTexture()
                    : (fbo.depth == null ? null : fbo.depth.gpuTexture());
                if (depth != null) {
                    encoder.clearDepthTexture(depth, (double) red);
                }
            }
            return;
        }
        if (buffer == GL_STENCIL) {
            clearBufferStencil(Math.round(red));
            return;
        }
        if (buffer != GL_COLOR) {
            GlCompatLog.warnOnce(
                "clearbuffer" + buffer,
                "glClearBuffer on target 0x{} unsupported; ignored",
                Integer.toHexString(buffer));
            return;
        }
        GpuTextureView view = colorSlotView(device, fbo, drawBuffer);
        if (view == null) {
            return;
        }
        if (!GlCompatService.clearColorViewEx(
                view, red, green, blue, alpha, hasRect, rx, ry, rw, rh,
                colorWriteMask(drawBuffer), this.framebufferSrgbEnabled)) {
            GpuTexture main = GlCompatService.mainTargetTexture();
            CompatTexture texture = fbo == null
                ? null
                : fbo.colors[fbo.drawBufferAttachment(drawBuffer)];
            GpuTexture target = texture != null ? texture.gpuTexture() : main;
            if (target != null) {
                int argb = (byteFromFloat(alpha) << 24)
                    | (byteFromFloat(red) << 16)
                    | (byteFromFloat(green) << 8)
                    | byteFromFloat(blue);
                encoder.clearColorTexture(target, argb);
            }
        }
    }

    /** glClearBufferiv(GL_STENCIL): clears only the stencil plane. */
    public void clearBufferStencil(int stencil) {
        closePass();
        CommandEncoder encoder = encoder();
        GpuDevice device = device();
        if (encoder == null || device == null) {
            return;
        }
        CompatFramebuffer fbo = this.drawFboId == 0 ? null : this.framebuffers.get(this.drawFboId);
        GpuTextureView view = clearDepthView(device, fbo);
        boolean hasRect = clearUsesScissor();
        if (view == null) {
            GlCompatLog.warnOnce(
                "clearbufferstencil",
                "glClearBufferiv(GL_STENCIL) without a depth/stencil attachment ignored");
        } else if (!GlCompatService.clearDepthStencilViewEx(
                view, false, 0.0f, false, true, stencil & 0xFF,
                this.stencilWriteMaskGL, hasRect,
                this.scissor[0], this.scissor[1], this.scissor[2], this.scissor[3])) {
            GpuTexture target = fbo == null
                ? GlCompatService.mainDepthTexture()
                : (fbo.depth == null ? null : fbo.depth.gpuTexture());
            if (target != null) {
                GlCompatService.clearDepthStencilTexture(
                    target, false, 0.0, true, stencil & 0xFF);
            }
        }
    }

    /** glClearBufferfi(GL_DEPTH_STENCIL): clears depth and stencil together. */
    public void clearBufferDepthStencil(float depth, int stencil) {
        closePass();
        CommandEncoder encoder = encoder();
        GpuDevice device = device();
        if (encoder == null || device == null) {
            return;
        }
        CompatFramebuffer fbo = this.drawFboId == 0 ? null : this.framebuffers.get(this.drawFboId);
        GpuTextureView view = clearDepthView(device, fbo);
        boolean hasRect = clearUsesScissor();
        if (view == null) {
            GlCompatLog.warnOnce(
                "clearbufferdepthstencil",
                "glClearBufferfi without a depth/stencil attachment ignored");
        } else if (!GlCompatService.clearDepthStencilViewEx(
                view, true, depth, this.depthWriteMask,
                true, stencil & 0xFF, this.stencilWriteMaskGL, hasRect,
                this.scissor[0], this.scissor[1], this.scissor[2], this.scissor[3])) {
            GpuTexture target = fbo == null
                ? GlCompatService.mainDepthTexture()
                : (fbo.depth == null ? null : fbo.depth.gpuTexture());
            if (target != null) {
                GlCompatService.clearDepthStencilTexture(
                    target, true, depth, true, stencil & 0xFF);
            }
        }
    }

    private int clearColorArgb() {
        int r = byteFromFloat(this.clearColor[0]);
        int g = byteFromFloat(this.clearColor[1]);
        int b = byteFromFloat(this.clearColor[2]);
        int a = byteFromFloat(this.clearColor[3]);
        return (a << 24) | (r << 16) | (g << 8) | b;
    }

    private static int byteFromFloat(float value) {
        return Math.max(0, Math.min(255, (int) (value * 255.0f + 0.5f)));
    }

    /**
     * glReadPixels from the bound read framebuffer. Rows are copied straight
     * through: core render targets store rows bottom-up exactly like GL.
     */
    public boolean readPixels(
        int x, int y, int width, int height, int format, int type, ByteBuffer destination) {
        if (destination == null) {
            return false;
        }
        closePass();
        GpuDevice device = device();
        CommandEncoder encoder = encoder();
        if (device == null || encoder == null) {
            return false;
        }
        CompatFramebuffer fbo = this.readFboId == 0 ? null : this.framebuffers.get(this.readFboId);
        boolean depthRead = format == GLFormatMap.GL_DEPTH_COMPONENT
            || format == GLFormatMap.GL_DEPTH_STENCIL || format == 0x1901;
        CompatTexture readTexture = null;
        int readLevel = 0;
        GpuTexture source;
        if (depthRead) {
            if (fbo != null) {
                readTexture = fbo.depth;
                if (readTexture != null) {
                    readLevel = readTexture.viewBaseMip + fbo.depthLevel;
                }
            }
            source = readTexture != null
                ? readTexture.gpuTexture()
                : (fbo == null ? GlCompatService.mainDepthTexture() : null);
        } else {
            if (fbo != null) {
                int attachment = fbo.readAttachment();
                readTexture = attachment < 0 ? null : fbo.colors[attachment];
                if (readTexture != null) {
                    readLevel = readTexture.viewBaseMip + fbo.colorLevels[attachment];
                }
            }
            source = readTexture != null
                ? readTexture.gpuTexture()
                : GlCompatService.mainTargetTexture();
        }
        if (source == null) {
            GLError.raise(GLError.INVALID_OPERATION);
            return false;
        }
        return readTextureRegion(source, readLevel, 0, 1, x, y, width, height,
            format, type, destination, this.packRowLength, this.packImageHeight,
            this.packAlignment, this.packSkipPixels, this.packSkipRows, 0);
    }

    /** Reads a texture level/region honoring the current GL pack state. */
    private boolean readTexturePacked(
        GpuTexture source, int level, int layerStart, int depthSlices,
        int x, int y, int width, int height, int format, int type,
        ByteBuffer destination) {
        return readTextureRegion(source, level, layerStart, depthSlices, x, y,
            width, height, format, type, destination, this.packRowLength,
            this.packImageHeight, this.packAlignment, this.packSkipPixels,
            this.packSkipRows, this.packSkipImages);
    }

    /**
     * Tightly packed readback used by internal probes and legacy helpers. Keeps
     * client pack state from changing diagnostic pixel layouts.
     */
    public boolean readTexture(
        GpuTexture source, int x, int y, int width, int height,
        int format, int type, ByteBuffer destination) {
        return readTexture(source, x, y, width, height, format, type, destination, 0);
    }

    /** Level-aware texture readback (tightly packed; diagnostics only). */
    public boolean readTexture(
        GpuTexture source, int x, int y, int width, int height,
        int format, int type, ByteBuffer destination, int level) {
        return readTextureRegion(source, level, 0, 1, x, y, width, height,
            format, type, destination, 0, height, 1, 0, 0, 0);
    }

    /**
     * Reads a rectangular region from one mip level across depth slices or
     * array layers. Native D3D11 staging is tightly packed; this method applies
     * GL client pack strides, skips, alignment and format conversion.
     */
    private boolean readTextureRegion(
        GpuTexture source, int level, int layerStart, int depthSlices,
        int x, int y, int width, int height, int format, int type,
        ByteBuffer destination, int rowLengthPx, int imageHeightPx,
        int alignment, int skipPixels, int skipRows, int skipImages) {
        GpuDevice device = device();
        CommandEncoder encoder = encoder();
        if (device == null || encoder == null || source == null || destination == null) {
            return false;
        }
        if (width < 0 || height < 0 || depthSlices < 0 || x < 0 || y < 0
            || layerStart < 0 || skipPixels < 0 || skipRows < 0 || skipImages < 0) {
            GLError.raise(GLError.INVALID_VALUE);
            return false;
        }
        if (width == 0 || height == 0 || depthSlices == 0) {
            return true;
        }
        if (level < 0 || level >= Math.max(1, source.getMipLevels())) {
            GLError.raise(GLError.INVALID_VALUE);
            return false;
        }
        if (this.packSwapBytes || this.packLsbFirst) {
            GlCompatLog.warnOnce(
                "readbackpackbits",
                "GL_PACK_SWAP_BYTES/GL_PACK_LSB_FIRST are not supported by texture readback; ignored");
        }
        int mipWidth = Math.max(1, source.getWidth(level));
        int mipHeight = Math.max(1, source.getHeight(level));
        if (x > mipWidth || y > mipHeight || width > mipWidth - x
            || height > mipHeight - y) {
            GLError.raise(GLError.INVALID_VALUE);
            return false;
        }
        int maxLayers = Math.max(1, source.getDepthOrLayers());
        if (layerStart > maxLayers || depthSlices > maxLayers - layerStart) {
            GLError.raise(GLError.INVALID_VALUE);
            return false;
        }
        int kind = GLFormatMap.uploadKind(format);
        if (source.getFormat() == TextureFormat.DEPTH32) {
            kind = GLFormatMap.KIND_DEPTH;
        }
        int clientBytes = GLFormatMap.clientBytesPerPixel(type, kind);
        int deviceBytes = GLFormatMap.deviceBytesPerPixel(source);
        if (clientBytes <= 0 || deviceBytes <= 0) {
            GLError.raise(GLError.INVALID_VALUE);
            return false;
        }
        int rowLength = rowLengthPx > 0 ? rowLengthPx : width;
        int imageHeight = imageHeightPx > 0 ? imageHeightPx : height;
        int align = Math.max(1, alignment);
        long rowStride = ((long) rowLength * clientBytes + align - 1) / align * align;
        long sliceStride = (long) imageHeight * rowStride;
        long startOffset = (long) skipImages * sliceStride
            + (long) skipRows * rowStride
            + (long) skipPixels * clientBytes;
        long endOffset = startOffset
            + (long) (depthSlices - 1) * sliceStride
            + (long) (height - 1) * rowStride
            + (long) width * clientBytes;
        if (endOffset < 0 || endOffset > Integer.MAX_VALUE
            || endOffset > destination.remaining()) {
            GLError.raise(GLError.INVALID_VALUE);
            return false;
        }
        long required = (long) width * height * deviceBytes;
        if (required <= 0 || required > Integer.MAX_VALUE) {
            GLError.raise(GLError.INVALID_VALUE);
            return false;
        }
        ByteBuffer dest = destination.duplicate().order(destination.order());
        int basePosition = dest.position();
        GpuBuffer staging = device.createBuffer(
            (java.util.function.Supplier<String>) () -> "glcompat-readback",
            GpuBuffer.USAGE_MAP_READ | GpuBuffer.USAGE_COPY_DST,
            required);
        try {
            for (int slice = 0; slice < depthSlices; ++slice) {
                int layer = layerStart + slice;
                boolean nativeCopy = GlCompatService.copyTextureToBuffer(
                    device, source, staging, level, layer, x, y, width, height);
                if (!nativeCopy) {
                    if (layer != 0) {
                        GlCompatLog.warnOnce(
                            "readbacklayer" + layer,
                            "layered/volume texture readback is unavailable on this device; skipped");
                        return false;
                    }
                    encoder.copyTextureToBuffer(source, staging, 0, () -> {
                    }, level, x, y, width, height);
                }
                try (GpuBuffer.MappedView view = encoder.mapBuffer(staging, true, false)) {
                    ByteBuffer deviceRows = view.data().duplicate()
                        .order(java.nio.ByteOrder.LITTLE_ENDIAN);
                    deviceRows.position(0).limit(deviceRows.capacity());
                    for (int row = 0; row < height; ++row) {
                        int rowBytes = width * deviceBytes;
                        int rowStart = row * rowBytes;
                        deviceRows.position(rowStart).limit(rowStart + rowBytes);
                        ByteBuffer rowIn = deviceRows.slice()
                            .order(java.nio.ByteOrder.LITTLE_ENDIAN);
                        long dstOffset = startOffset
                            + (long) slice * sliceStride
                            + (long) row * rowStride;
                        int dstStart = basePosition + (int) dstOffset;
                        ByteBuffer rowOut = dest.duplicate().order(dest.order());
                        rowOut.position(dstStart);
                        rowOut.limit(dstStart + width * clientBytes);
                        convertDeviceRow(rowIn, rowOut, width, format, type, kind, source);
                    }
                }
            }
        } finally {
            staging.close();
        }
        return true;
    }

    private static int rowStride(int width, int bytesPerPixel, int alignment) {
        int stride = width * bytesPerPixel;
        int align = Math.max(1, alignment);
        return (stride + align - 1) / align * align;
    }

    /** Native texture bytes -> requested GL format/type bytes. */
    private static void convertDeviceRow(
        ByteBuffer src, ByteBuffer dst, int width, int format, int type, int kind, GpuTexture source) {
        convertDeviceRow(
            src, dst, width, format, type, kind,
            GLFormatMap.nativeFormatOrdinal(source),
            GLFormatMap.deviceBytesPerPixel(source));
    }

    /** Package-visible conversion core for format-level unit tests. */
    static void convertDeviceRow(
        ByteBuffer src, ByteBuffer dst, int width, int format, int type, int kind,
        int nativeFormat, int deviceBytes) {
        if (nativeFormat == GLFormatMap.NATIVE_DEPTH24S8) {
            // D3D11 D24S8: depth low 24 bits, stencil high 8.  GL's packed
            // GL_UNSIGNED_INT_24_8 is the opposite byte order (depth << 8 | stencil).
            for (int x = 0; x < width; ++x) {
                int word = src.getInt();
                int depth24 = word & 0xFFFFFF;
                int stencil = (word >>> 24) & 0xFF;
                if (type == GLFormatMap.GL_UNSIGNED_INT_24_8) {
                    dst.putInt((depth24 << 8) | stencil);
                } else {
                    writeFloat(dst, depth24 / 16777215.0f, type);
                }
            }
            return;
        }
        if (nativeFormat == GLFormatMap.NATIVE_RGB10A2) {
            for (int x = 0; x < width; ++x) {
                int word = src.getInt();
                if (type == GLFormatMap.GL_UNSIGNED_INT_2_10_10_10_REV) {
                    dst.putInt(word);
                    continue;
                }
                float r = (word & 0x3FF) / 1023.0f;
                float g = ((word >>> 10) & 0x3FF) / 1023.0f;
                float b = ((word >>> 20) & 0x3FF) / 1023.0f;
                float a = ((word >>> 30) & 0x3) / 3.0f;
                switch (kind) {
                    case GLFormatMap.KIND_RGBA -> {
                        writeFloat(dst, r, type);
                        writeFloat(dst, g, type);
                        writeFloat(dst, b, type);
                        writeFloat(dst, a, type);
                    }
                    case GLFormatMap.KIND_RGB -> {
                        writeFloat(dst, r, type);
                        writeFloat(dst, g, type);
                        writeFloat(dst, b, type);
                    }
                    case GLFormatMap.KIND_LUMINANCE_ALPHA -> {
                        writeFloat(dst, r, type);
                        writeFloat(dst, a, type);
                    }
                    default -> writeFloat(dst, r, type);
                }
            }
            return;
        }
        if (nativeFormat == GLFormatMap.NATIVE_R11F_G11F_B10F) {
            for (int x = 0; x < width; ++x) {
                int word = src.getInt();
                if (type == GLFormatMap.GL_UNSIGNED_INT_10F_11F_11F_REV) {
                    dst.putInt(word);
                    continue;
                }
                float r = GLFormatMap.decodeUnsignedFloat(word & 0x7FF, 6, 5);
                float g = GLFormatMap.decodeUnsignedFloat((word >>> 11) & 0x7FF, 6, 5);
                float b = GLFormatMap.decodeUnsignedFloat((word >>> 22) & 0x3FF, 5, 5);
                switch (kind) {
                    case GLFormatMap.KIND_RGBA -> {
                        writeFloat(dst, r, type);
                        writeFloat(dst, g, type);
                        writeFloat(dst, b, type);
                        writeFloat(dst, 1.0f, type);
                    }
                    case GLFormatMap.KIND_RGB -> {
                        writeFloat(dst, r, type);
                        writeFloat(dst, g, type);
                        writeFloat(dst, b, type);
                    }
                    case GLFormatMap.KIND_LUMINANCE_ALPHA -> {
                        writeFloat(dst, r, type);
                        writeFloat(dst, 1.0f, type);
                    }
                    default -> writeFloat(dst, r, type);
                }
            }
            return;
        }
        if (nativeFormat == GLFormatMap.NATIVE_R32F) {
            for (int x = 0; x < width; ++x) {
                float value = src.getFloat();
                switch (kind) {
                    case GLFormatMap.KIND_RGBA -> {
                        writeFloat(dst, value, type);
                        writeFloat(dst, 0.0f, type);
                        writeFloat(dst, 0.0f, type);
                        writeFloat(dst, 1.0f, type);
                    }
                    case GLFormatMap.KIND_RGB -> {
                        writeFloat(dst, value, type);
                        writeFloat(dst, 0.0f, type);
                        writeFloat(dst, 0.0f, type);
                    }
                    case GLFormatMap.KIND_LUMINANCE_ALPHA -> {
                        writeFloat(dst, value, type);
                        writeFloat(dst, 1.0f, type);
                    }
                    default -> writeFloat(dst, value, type);
                }
            }
            return;
        }
        if (nativeFormat == GLFormatMap.NATIVE_RED8I
            || nativeFormat == GLFormatMap.NATIVE_R8UI) {
            boolean signed = nativeFormat == GLFormatMap.NATIVE_RED8I;
            for (int x = 0; x < width; ++x) {
                int value = signed ? src.get() : (src.get() & 0xFF);
                writeIntegerChannels(dst, kind, type, value);
            }
            return;
        }
        if (nativeFormat == GLFormatMap.NATIVE_RGBA8UI) {
            for (int x = 0; x < width; ++x) {
                writeRawChannels(dst, kind, type,
                    src.get() & 0xFF, src.get() & 0xFF,
                    src.get() & 0xFF, src.get() & 0xFF);
            }
            return;
        }
        if (nativeFormat == GLFormatMap.NATIVE_RGBA32UI) {
            for (int x = 0; x < width; ++x) {
                writeRawChannels(dst, kind, type,
                    src.getInt(), src.getInt(), src.getInt(), src.getInt());
            }
            return;
        }
        if (nativeFormat == GLFormatMap.NATIVE_RG32UI) {
            for (int x = 0; x < width; ++x) {
                int r = src.getInt();
                int g = src.getInt();
                writeRawChannels(dst, kind, type, r, g, 0, 1);
            }
            return;
        }
        float[] channels = new float[4];
        if (readNativeChannels(src, nativeFormat, channels)) {
            writeChannels(dst, kind, type, channels);
            for (int x = 1; x < width; ++x) {
                readNativeChannels(src, nativeFormat, channels);
                writeChannels(dst, kind, type, channels);
            }
            return;
        }
        if (deviceBytes == 1) {
            for (int x = 0; x < width; ++x) {
                byte r = src.get();
                switch (kind) {
                    case GLFormatMap.KIND_RGBA -> writeComponent4(dst, r, (byte) 0, (byte) 0, (byte) 255, type);
                    case GLFormatMap.KIND_RGB -> writeComponent3(dst, r, (byte) 0, (byte) 0, type);
                    case GLFormatMap.KIND_RED -> writeGray(dst, r, (byte) 255, type, 1);
                    case GLFormatMap.KIND_LUMINANCE -> writeGray(dst, r, (byte) 255, type, 1);
                    case GLFormatMap.KIND_LUMINANCE_ALPHA -> writeGray(dst, r, (byte) 255, type, 2);
                    default -> writeComponent4(dst, r, (byte) 0, (byte) 0, (byte) 255, type);
                }
            }
            return;
        }
        boolean depth = nativeFormat == GLFormatMap.NATIVE_DEPTH32;
        for (int x = 0; x < width; ++x) {
            byte r = src.get();
            byte g = src.get();
            byte b = src.get();
            byte a = src.get();
            if (depth) {
                float value = Float.intBitsToFloat(
                    (r & 0xFF) | ((g & 0xFF) << 8) | ((b & 0xFF) << 16) | ((a & 0xFF) << 24));
                writeFloat(dst, value, type);
                continue;
            }
            switch (kind) {
                case GLFormatMap.KIND_RGBA -> writeComponent4(dst, r, g, b, a, type);
                case GLFormatMap.KIND_RGB -> writeComponent3(dst, r, g, b, type);
                case GLFormatMap.KIND_RED -> writeGray(dst, r, a, type, 1);
                case GLFormatMap.KIND_LUMINANCE -> writeGray(dst, r, (byte) 255, type, 1);
                case GLFormatMap.KIND_LUMINANCE_ALPHA -> writeGray(dst, r, a, type, 2);
                default -> writeComponent4(dst, r, g, b, a, type);
            }
        }
    }

    /**
     * Reads one pixel of a typed native format into RGBA float slots.
     * Returns false for formats handled by the byte-oriented paths above.
     */
    private static boolean readNativeChannels(
        ByteBuffer src, int nativeFormat, float[] out) {
        switch (nativeFormat) {
            case GLFormatMap.NATIVE_RGBA16 -> {
                out[0] = (src.getShort() & 0xFFFF) / 65535.0f;
                out[1] = (src.getShort() & 0xFFFF) / 65535.0f;
                out[2] = (src.getShort() & 0xFFFF) / 65535.0f;
                out[3] = (src.getShort() & 0xFFFF) / 65535.0f;
                return true;
            }
            case GLFormatMap.NATIVE_RG16F -> {
                out[0] = GLFormatMap.floatFromHalf(src.getShort());
                out[1] = GLFormatMap.floatFromHalf(src.getShort());
                out[2] = 0.0f;
                out[3] = 1.0f;
                return true;
            }
            case GLFormatMap.NATIVE_RGBA16F -> {
                out[0] = GLFormatMap.floatFromHalf(src.getShort());
                out[1] = GLFormatMap.floatFromHalf(src.getShort());
                out[2] = GLFormatMap.floatFromHalf(src.getShort());
                out[3] = GLFormatMap.floatFromHalf(src.getShort());
                return true;
            }
            case GLFormatMap.NATIVE_RG32F -> {
                out[0] = src.getFloat();
                out[1] = src.getFloat();
                out[2] = 0.0f;
                out[3] = 1.0f;
                return true;
            }
            case GLFormatMap.NATIVE_RGBA32F -> {
                out[0] = src.getFloat();
                out[1] = src.getFloat();
                out[2] = src.getFloat();
                out[3] = src.getFloat();
                return true;
            }
            case GLFormatMap.NATIVE_R16F -> {
                out[0] = GLFormatMap.floatFromHalf(src.getShort());
                out[1] = 0.0f;
                out[2] = 0.0f;
                out[3] = 1.0f;
                return true;
            }
            case GLFormatMap.NATIVE_RG16 -> {
                out[0] = (src.getShort() & 0xFFFF) / 65535.0f;
                out[1] = (src.getShort() & 0xFFFF) / 65535.0f;
                out[2] = 0.0f;
                out[3] = 1.0f;
                return true;
            }
            case GLFormatMap.NATIVE_R16 -> {
                out[0] = (src.getShort() & 0xFFFF) / 65535.0f;
                out[1] = 0.0f;
                out[2] = 0.0f;
                out[3] = 1.0f;
                return true;
            }
            case GLFormatMap.NATIVE_RG8 -> {
                out[0] = (src.get() & 0xFF) / 255.0f;
                out[1] = (src.get() & 0xFF) / 255.0f;
                out[2] = 0.0f;
                out[3] = 1.0f;
                return true;
            }
            case GLFormatMap.NATIVE_RGBA8_SNORM -> {
                out[0] = signedByte(src.get());
                out[1] = signedByte(src.get());
                out[2] = signedByte(src.get());
                out[3] = signedByte(src.get());
                return true;
            }
            case GLFormatMap.NATIVE_R8_SNORM -> {
                out[0] = signedByte(src.get());
                out[1] = 0.0f;
                out[2] = 0.0f;
                out[3] = 1.0f;
                return true;
            }
            case GLFormatMap.NATIVE_RG8_SNORM -> {
                out[0] = signedByte(src.get());
                out[1] = signedByte(src.get());
                out[2] = 0.0f;
                out[3] = 1.0f;
                return true;
            }
            case GLFormatMap.NATIVE_R16_SNORM -> {
                out[0] = signedShort(src.getShort());
                out[1] = 0.0f;
                out[2] = 0.0f;
                out[3] = 1.0f;
                return true;
            }
            case GLFormatMap.NATIVE_RG16_SNORM -> {
                out[0] = signedShort(src.getShort());
                out[1] = signedShort(src.getShort());
                out[2] = 0.0f;
                out[3] = 1.0f;
                return true;
            }
            case GLFormatMap.NATIVE_RGBA16_SNORM -> {
                out[0] = signedShort(src.getShort());
                out[1] = signedShort(src.getShort());
                out[2] = signedShort(src.getShort());
                out[3] = signedShort(src.getShort());
                return true;
            }
            default -> {
                return false;
            }
        }
    }

    private static float signedByte(byte value) {
        return Math.max(-1.0f, value / 127.0f);
    }

    private static float signedShort(short value) {
        return Math.max(-1.0f, value / 32767.0f);
    }

    /** Writes RGBA float slots into one client pixel of the requested kind/type. */
    private static void writeChannels(ByteBuffer dst, int kind, int type, float[] c) {
        switch (kind) {
            case GLFormatMap.KIND_RGBA -> {
                writeFloat(dst, c[0], type);
                writeFloat(dst, c[1], type);
                writeFloat(dst, c[2], type);
                writeFloat(dst, c[3], type);
            }
            case GLFormatMap.KIND_BGRA -> {
                writeFloat(dst, c[2], type);
                writeFloat(dst, c[1], type);
                writeFloat(dst, c[0], type);
                writeFloat(dst, c[3], type);
            }
            case GLFormatMap.KIND_RGB -> {
                writeFloat(dst, c[0], type);
                writeFloat(dst, c[1], type);
                writeFloat(dst, c[2], type);
            }
            case GLFormatMap.KIND_BGR -> {
                writeFloat(dst, c[2], type);
                writeFloat(dst, c[1], type);
                writeFloat(dst, c[0], type);
            }
            case GLFormatMap.KIND_RG -> {
                writeFloat(dst, c[0], type);
                writeFloat(dst, c[1], type);
            }
            case GLFormatMap.KIND_LUMINANCE_ALPHA -> {
                writeFloat(dst, c[0], type);
                writeFloat(dst, c[3], type);
            }
            default -> writeFloat(dst, c[0], type);
        }
    }

    /** Raw integer readback for integer internal formats (no normalization). */
    private static void writeIntegerChannels(ByteBuffer dst, int kind, int type, int value) {
        switch (kind) {
            case GLFormatMap.KIND_RGBA -> {
                writeRawInteger(dst, value, type);
                writeRawInteger(dst, 0, type);
                writeRawInteger(dst, 0, type);
                writeRawInteger(dst, 1, type);
            }
            case GLFormatMap.KIND_RGB -> {
                writeRawInteger(dst, value, type);
                writeRawInteger(dst, 0, type);
                writeRawInteger(dst, 0, type);
            }
            case GLFormatMap.KIND_RG -> {
                writeRawInteger(dst, value, type);
                writeRawInteger(dst, 0, type);
            }
            case GLFormatMap.KIND_LUMINANCE_ALPHA -> {
                writeRawInteger(dst, value, type);
                writeRawInteger(dst, 1, type);
            }
            default -> writeRawInteger(dst, value, type);
        }
    }

    /** Raw integer readback preserving every channel of a multi-component store. */
    private static void writeRawChannels(
        ByteBuffer dst, int kind, int type, int r, int g, int b, int a) {
        switch (kind) {
            case GLFormatMap.KIND_RGBA -> {
                writeRawInteger(dst, r, type);
                writeRawInteger(dst, g, type);
                writeRawInteger(dst, b, type);
                writeRawInteger(dst, a, type);
            }
            case GLFormatMap.KIND_BGRA -> {
                writeRawInteger(dst, b, type);
                writeRawInteger(dst, g, type);
                writeRawInteger(dst, r, type);
                writeRawInteger(dst, a, type);
            }
            case GLFormatMap.KIND_RGB -> {
                writeRawInteger(dst, r, type);
                writeRawInteger(dst, g, type);
                writeRawInteger(dst, b, type);
            }
            case GLFormatMap.KIND_BGR -> {
                writeRawInteger(dst, b, type);
                writeRawInteger(dst, g, type);
                writeRawInteger(dst, r, type);
            }
            case GLFormatMap.KIND_RG -> {
                writeRawInteger(dst, r, type);
                writeRawInteger(dst, g, type);
            }
            case GLFormatMap.KIND_LUMINANCE_ALPHA -> {
                writeRawInteger(dst, r, type);
                writeRawInteger(dst, a, type);
            }
            case GLFormatMap.KIND_RED, GLFormatMap.KIND_LUMINANCE ->
                writeRawInteger(dst, r, type);
            default -> {
                writeRawInteger(dst, r, type);
                writeRawInteger(dst, g, type);
                writeRawInteger(dst, b, type);
                writeRawInteger(dst, a, type);
            }
        }
    }

    private static void writeRawInteger(ByteBuffer dst, int value, int type) {
        switch (type) {
            case GLFormatMap.GL_BYTE ->
                dst.put((byte) Math.max(-128, Math.min(127, value)));
            case GLFormatMap.GL_UNSIGNED_SHORT ->
                dst.putShort((short) Math.max(0, Math.min(65535, value)));
            case GLFormatMap.GL_SHORT ->
                dst.putShort((short) Math.max(-32768, Math.min(32767, value)));
            case GLFormatMap.GL_UNSIGNED_INT,
                GLFormatMap.GL_INT -> dst.putInt(value);
            default -> dst.put((byte) Math.max(0, Math.min(255, value)));
        }
    }

    /** Writes one float component using the conversion GL applies on readback. */
    private static void writeFloat(ByteBuffer dst, float value, int type) {
        switch (type) {
            case GLFormatMap.GL_FLOAT -> dst.putFloat(value);
            case GLFormatMap.GL_HALF_FLOAT -> dst.putShort(GLFormatMap.floatToHalf(value));
            case GLFormatMap.GL_UNSIGNED_INT -> dst.putInt(
                (int) (Math.max(0.0f, Math.min(1.0f, value)) * 4294967295.0f));
            case GLFormatMap.GL_INT -> dst.putInt(
                (int) (Math.max(-1.0f, Math.min(1.0f, value)) * 2147483647.0f));
            case GLFormatMap.GL_UNSIGNED_SHORT -> dst.putShort(
                (short) (Math.max(0.0f, Math.min(1.0f, value)) * 65535.0f));
            case GLFormatMap.GL_SHORT -> dst.putShort(
                (short) (Math.max(-1.0f, Math.min(1.0f, value)) * 32767.0f));
            case GLFormatMap.GL_BYTE -> dst.put(
                (byte) (Math.max(-1.0f, Math.min(1.0f, value)) * 127.0f));
            default -> dst.put((byte) (Math.max(0.0f, Math.min(1.0f, value)) * 255.0f));
        }
    }

    private static void writeComponent4(ByteBuffer dst, byte r, byte g, byte b, byte a, int type) {
        switch (type) {
            case GLFormatMap.GL_UNSIGNED_BYTE -> dst.put(r).put(g).put(b).put(a);
            case GLFormatMap.GL_FLOAT -> dst.putFloat((r & 0xFF) / 255.0f)
                .putFloat((g & 0xFF) / 255.0f).putFloat((b & 0xFF) / 255.0f).putFloat((a & 0xFF) / 255.0f);
            default -> dst.put(r).put(g).put(b).put(a);
        }
    }

    private static void writeComponent3(ByteBuffer dst, byte r, byte g, byte b, int type) {
        switch (type) {
            case GLFormatMap.GL_UNSIGNED_BYTE -> dst.put(r).put(g).put(b);
            case GLFormatMap.GL_FLOAT -> dst.putFloat((r & 0xFF) / 255.0f)
                .putFloat((g & 0xFF) / 255.0f).putFloat((b & 0xFF) / 255.0f);
            default -> dst.put(r).put(g).put(b);
        }
    }

    private static void writeGray(ByteBuffer dst, byte value, byte alpha, int type, int components) {
        switch (type) {
            case GLFormatMap.GL_UNSIGNED_BYTE -> {
                dst.put(value);
                if (components == 2) {
                    dst.put(alpha);
                }
            }
            case GLFormatMap.GL_FLOAT -> {
                dst.putFloat((value & 0xFF) / 255.0f);
                if (components == 2) {
                    dst.putFloat((alpha & 0xFF) / 255.0f);
                }
            }
            default -> {
                dst.put(value);
                if (components == 2) {
                    dst.put(alpha);
                }
            }
        }
    }

    /** glBlitFramebuffer: same-size copy; scaled blits approximate with copy. */
    public void blitFramebuffer(
        int srcX0, int srcY0, int srcX1, int srcY1,
        int dstX0, int dstY0, int dstX1, int dstY1, int mask) {
        blitFramebufferBetween(this.readFboId, this.drawFboId, srcX0, srcY0, srcX1, srcY1,
            dstX0, dstY0, dstX1, dstY1, mask);
    }

    /**
     * Direct-state-access variant: the source and destination framebuffers
     * arrive as arguments instead of being the bound ones, so the bound ids
     * are swapped for the duration of the copy.
     */
    public void blitFramebufferBetween(
        int readFramebuffer,
        int drawFramebuffer,
        int srcX0, int srcY0, int srcX1, int srcY1,
        int dstX0, int dstY0, int dstX1, int dstY1, int mask) {
        int previousRead = this.readFboId;
        int previousDraw = this.drawFboId;
        this.readFboId = readFramebuffer;
        this.drawFboId = drawFramebuffer;
        try {
            blitBoundFramebuffers(srcX0, srcY0, srcX1, srcY1, dstX0, dstY0, dstX1, dstY1, mask);
        } finally {
            this.readFboId = previousRead;
            this.drawFboId = previousDraw;
        }
    }

    private void blitBoundFramebuffers(
        int srcX0, int srcY0, int srcX1, int srcY1,
        int dstX0, int dstY0, int dstX1, int dstY1, int mask) {
        closePass();
        CommandEncoder encoder = encoder();
        if (encoder == null) {
            return;
        }
        CompatFramebuffer src = this.readFboId == 0 ? null : this.framebuffers.get(this.readFboId);
        CompatFramebuffer dst = this.drawFboId == 0 ? null : this.framebuffers.get(this.drawFboId);
        CompatTexture srcColor = null;
        if (src != null) {
            int read = src.readAttachment();
            srcColor = read < 0 ? null : src.colors[read];
        }
        CompatTexture dstColor = null;
        if (dst != null) {
            int attachment = dst.drawBufferAttachment(0);
            dstColor = attachment < 0 ? null : dst.colors[attachment];
        }
        GpuTexture source = srcColor != null
            ? srcColor.gpuTexture() : GlCompatService.mainTargetTexture();
        GpuTexture target = dstColor != null
            ? dstColor.gpuTexture() : GlCompatService.mainTargetTexture();
        if (source == null || target == null) {
            return;
        }
        int srcW = srcX1 - srcX0;
        int srcH = srcY1 - srcY0;
        int dstW = dstX1 - dstX0;
        int dstH = dstY1 - dstY0;
        if ((mask & GL_COLOR_BUFFER_BIT) != 0 && srcW == dstW && srcH == dstH
            && srcX0 == dstX0 && srcY0 == dstY0) {
            encoder.copyTextureToTexture(source, target, 0, srcX0, srcY0, dstX0, dstY0, srcW, srcH);
        } else if ((mask & GL_COLOR_BUFFER_BIT) != 0) {
            GlCompatLog.warnOnce(
                "scaledblit",
                "scaled glBlitFramebuffer approximated as same-size copy ({}x{} -> {}x{})",
                srcW, srcH, dstW, dstH);
            int w = Math.min(srcW, dstW);
            int h = Math.min(srcH, dstH);
            encoder.copyTextureToTexture(source, target, 0, srcX0, srcY0, dstX0, dstY0, w, h);
        }
        if ((mask & GL_DEPTH_BUFFER_BIT) != 0 && src != null && dst != null
            && src.hasDepth() && dst.hasDepth() && src.depth.gpuTexture() != null
            && dst.depth.gpuTexture() != null) {
            encoder.copyTextureToTexture(
                src.depth.gpuTexture(), dst.depth.gpuTexture(), 0, srcX0, srcY0, dstX0, dstY0,
                Math.min(srcW, dstW), Math.min(srcH, dstH));
        }
    }

    // ---- framebuffer -> texture copies (shader swap passes) ----------------

    /**
     * glCopyTexSubImage2D: copies pixels from the bound read framebuffer into
     * an existing texture. Shader packs use this for the extra swap passes
     * they can request; the engine path is the same subresource copy as
     * glBlitFramebuffer. Only level 0 exists in the compat texture model, and
     * the native copy requires identical formats, so other combinations are
     * reported instead of silently producing garbage.
     */
    public void copyTexSubImage2D(
        int target, int level, int xOffset, int yOffset,
        int x, int y, int width, int height) {
        closePass();
        CommandEncoder encoder = encoder();
        if (encoder == null) {
            return;
        }
        int destinationId = boundTextureIdFor(target);
        CompatTexture destination = texture(destinationId);
        GpuTexture destinationStorage = destination == null ? null : destination.gpuTexture();
        if (destination == null || !destination.defined || destinationStorage == null) {
            GLError.raise(GLError.INVALID_OPERATION);
            return;
        }
        // The GL2 depth-copy fallback uses glCopyTexSubImage2D (and
        // glCopyTexImage2D) with a depth-format destination.  A GL driver
        // resolves that against the read framebuffer's depth attachment, not
        // its color attachment, so do the same here.  Without this the copy
        // is rejected as RGBA8 -> DEPTH32 and depthtex1 keeps stale contents.
        boolean depthDestination = destinationStorage.getFormat() == TextureFormat.DEPTH32;
        GpuTexture source = depthDestination ? readDepthTexture() : readColorTexture();
        if (source == null) {
            GlCompatLog.warnOnce(
                "copytexsource" + (depthDestination ? "d" : "c"),
                "glCopyTexSubImage2D has no {} attachment in the read framebuffer; copy skipped",
                depthDestination ? "depth" : "color");
            return;
        }
        int destinationLevel = destination.viewBaseMip + level;
        if (destinationLevel < 0 || destinationLevel >= destinationStorage.getMipLevels()) {
            GLError.raise(GLError.INVALID_VALUE);
            return;
        }
        if (source.getFormat() != destinationStorage.getFormat()) {
            GlCompatLog.warnOnce(
                "copytexformat",
                "glCopyTexSubImage2D format mismatch ({} -> {}) unit={} texture=#{}; copy skipped",
                source.getFormat(), destinationStorage.getFormat(),
                this.activeUnit, destinationId);
            return;
        }
        if (source == destinationStorage) {
            // Copying a texture onto itself is a no-op; D3D11 rejects the
            // overlapping subresource copy.
            return;
        }
        int copyWidth = Math.min(width, Math.min(
            source.getWidth(0) - x, destination.width - xOffset));
        int copyHeight = Math.min(height, Math.min(
            source.getHeight(0) - y, destination.height - yOffset));
        if (copyWidth <= 0 || copyHeight <= 0) {
            GLError.raise(GLError.INVALID_VALUE);
            return;
        }
        if (depthDestination) {
            GlCompatLog.infoOnce(
                "depthcopy",
                "glCopyTexSubImage2D depth copy {}x{} src=({},{}) dst=({},{}) '{}' {}x{} -> '{}' {}x{}",
                copyWidth, copyHeight, x, y, xOffset, yOffset,
                source.getLabel(), source.getWidth(0), source.getHeight(0),
                destinationStorage.getLabel(), destination.width, destination.height);
        }
        encoder.copyTextureToTexture(
            source, destinationStorage, 0, x, y, xOffset, yOffset, copyWidth, copyHeight);
        destination.markLevelDefined(level);
    }

    /**
     * glCopyTexImage2D: defines level 0 from the read framebuffer when the
     * texture has no storage yet, then copies. A second call with the same
     * layout behaves like glCopyTexSubImage2D, which is what the swap-pass
     * path does after the initial definition.
     */
    public void copyTexImage2D(
        int target, int level, int internalFormat,
        int x, int y, int width, int height, int border) {
        if (level != 0 || border != 0) {
            GlCompatLog.warnOnce(
                "copytexdef" + level,
                "glCopyTexImage2D level {} border {} unsupported; copy skipped",
                level, border);
            return;
        }
        CompatTexture destination = texture(boundTextureIdFor(target));
        if (destination == null) {
            GLError.raise(GLError.INVALID_OPERATION);
            return;
        }
        if (!destination.defined || destination.width != width || destination.height != height) {
            if (!texImage2D(target, 0, internalFormat, width, height, 0, 0, 0, null)) {
                return;
            }
        }
        copyTexSubImage2D(target, 0, 0, 0, x, y, width, height);
    }

    /** Color texture attached to the read framebuffer, or the main target. */
    private @Nullable GpuTexture readColorTexture() {
        CompatFramebuffer sourceFbo = this.readFboId == 0
            ? null
            : this.framebuffers.get(this.readFboId);
        if (sourceFbo != null) {
            int read = sourceFbo.readAttachment();
            CompatTexture color = read < 0 ? null : sourceFbo.colors[read];
            if (color != null && color.gpuTexture() != null) {
                return color.gpuTexture();
            }
        }
        return GlCompatService.mainTargetTexture();
    }

    /** Depth texture attached to the read framebuffer, or the main depth target. */
    private @Nullable GpuTexture readDepthTexture() {
        CompatFramebuffer sourceFbo = this.readFboId == 0
            ? null
            : this.framebuffers.get(this.readFboId);
        if (sourceFbo != null && sourceFbo.hasDepth()
            && sourceFbo.depth.gpuTexture() != null) {
            return sourceFbo.depth.gpuTexture();
        }
        return GlCompatService.mainDepthTexture();
    }

    // ---- frame accounting -------------------------------------------------

    /** Runs once per present; the core calls this from flipFrame hooks. */
    public void noteFrame() {
        this.frameCount++;
        this.frameDraws = 0;
    }

    public long frames() {
        return this.frameCount;
    }

    public long draws() {
        return this.frameDraws;
    }

    // ---- misc -------------------------------------------------------------

    public int glError() {
        return GLError.pop();
    }

    public String glString(int name) {
        GpuDevice device = device();
        return switch (name) {
            case GL_VENDOR -> "DirectXMod";
            case GL_RENDERER -> "Direct3D 11 via DirectXMod GLCompat"
                + (device == null ? "" : " (" + device.getImplementationInformation() + ")");
            case GL_VERSION -> "3.3.0 DirectXMod GLCompat (D3D11 translation layer)";
            case GL_SHADING_LANGUAGE_VERSION -> "3.30";
            case GL_EXTENSIONS -> String.join(" ", extensionList());
            default -> "";
        };
    }

    public String glStringi(int index) {
        List<String> extensions = extensionList();
        return index >= 0 && index < extensions.size() ? extensions.get(index) : "";
    }

    public int extensionsCount() {
        return extensionList().size();
    }

    /** Integer queries; unmatched names raise INVALID_ENUM and return zero. */
    public int getInteger(int pname) {
        GpuDevice device = device();
        if (pname >= GL_DRAW_BUFFER0
            && pname < GL_DRAW_BUFFER0 + CompatFramebuffer.MAX_COLOR_ATTACHMENTS) {
            CompatFramebuffer framebuffer = this.drawFboId == 0
                ? null : this.framebuffers.get(this.drawFboId);
            return framebuffer == null ? GL_NONE
                : framebuffer.drawBuffers[pname - GL_DRAW_BUFFER0];
        }
        return switch (pname) {
            case GL_VIEWPORT -> this.viewport[2];
            case GL_SCISSOR_BOX -> this.scissor[2];
            case 0x0C23 -> (this.colorMaskR ? 1 : 0) | (this.colorMaskG ? 2 : 0)
                | (this.colorMaskB ? 4 : 0) | (this.colorMaskA ? 8 : 0); // COLOR_WRITEMASK
            case GL_MAX_TEXTURE_SIZE -> device == null ? 16384 : device.getMaxTextureSize();
            case GL_MAX_CUBE_MAP_TEXTURE_SIZE, GL_MAX_RENDERBUFFER_SIZE ->
                device == null ? 16384 : device.getMaxTextureSize();
            // D3D11 guarantees 2048 for FL11_0 3D textures. Typical custom
            // volumes are 64^3, so report the guaranteed value.
            case GL_MAX_3D_TEXTURE_SIZE -> 2048;
            case GL_MAX_ARRAY_TEXTURE_LAYERS -> 2048;
            case GL_MAX_DRAW_BUFFERS, GL_MAX_COLOR_ATTACHMENTS ->
                CompatFramebuffer.MAX_COLOR_ATTACHMENTS;
            case GL_READ_BUFFER -> this.readBufferMode();
            case 0x0C01 -> this.drawBufferMode();                 // GL_DRAW_BUFFER
            case GL_MAX_VERTEX_ATTRIBS -> CompatVertexArray.MAX_ATTRIBS;
            case GL_MAX_VERTEX_ATTRIB_BINDINGS -> CompatVertexArray.MAX_BINDING_POINTS;
            case GL_MAX_VERTEX_ATTRIB_RELATIVE_OFFSET -> 2047;
            case 0x82FC -> 1024;                                  // GL_MAX_LABEL_LENGTH
            // D3D11 has 128 SRV slots; expose 32 GL texture units and group
            // equal sampler states onto the 16 available sampler registers.
            case GL_MAX_TEXTURE_IMAGE_UNITS, GL_MAX_VERTEX_TEXTURE_IMAGE_UNITS,
                GL_MAX_COMBINED_TEXTURE_IMAGE_UNITS -> GlCompatService.MAX_TEXTURE_UNITS;
            // D3D11 exposes 8 UAV slots; compute images bind one per slot.
            case 0x8F38, 0x8F39, 0x91BC, 0x91BB ->
                GlCompatService.supportsCompute() ? 8 : 0;
            case 0x91BE -> GlCompatService.supportsCompute() ? 65535 : 0;
            case 0x91BF, 0x90EB -> GlCompatService.supportsCompute() ? 1024 : 0;
            case 0x8262 -> GlCompatService.supportsCompute() ? 32768 : 0;
            case GL_MAJOR_VERSION -> 3;
            case GL_MINOR_VERSION -> 3;
            case 0x9126 -> 0x00000001;                            // GL_CONTEXT_PROFILE_MASK (CORE)
            case GL_NUM_EXTENSIONS -> this.extensionsCount();
            case GL_CURRENT_PROGRAM -> this.currentProgram;
            case GL_FRAMEBUFFER_BINDING -> this.drawFboId;
            case GL_READ_FRAMEBUFFER_BINDING -> this.readFboId;
            case GL_DRAW_FRAMEBUFFER_BINDING -> this.drawFboId;
            case GL_RENDERBUFFER_BINDING -> this.boundRenderbufferId;
            case GL_VERTEX_ARRAY_BINDING -> this.currentVertexArray.id;
            case GL_ACTIVE_TEXTURE -> 0x84C0 + this.activeUnit;
            case GL_SAMPLER_BINDING -> this.unitSampler.getOrDefault(this.activeUnit, 0);
            case GL_ARRAY_BUFFER_BINDING -> this.arrayBufferId;
            case GL_ELEMENT_ARRAY_BUFFER_BINDING -> {
                Integer id = indexBufferId(this.currentVertexArray);
                yield id == null ? 0 : id;
            }
            case GL_PIXEL_PACK_BUFFER_BINDING, GL_PIXEL_UNPACK_BUFFER_BINDING,
                GL_COPY_READ_BUFFER_BINDING, GL_COPY_WRITE_BUFFER_BINDING,
                GL_DRAW_INDIRECT_BUFFER_BINDING, GL_UNIFORM_BUFFER_BINDING, 0x90D6 ->
                this.bufferBindings.getOrDefault(bufferTargetForBinding(pname), 0);
            case GL_TEXTURE_BINDING_1D, GL_TEXTURE_BINDING_2D, GL_TEXTURE_BINDING_3D,
                GL_TEXTURE_BINDING_1D_ARRAY, GL_TEXTURE_BINDING_2D_ARRAY,
                GL_TEXTURE_BINDING_RECTANGLE, GL_TEXTURE_BINDING_CUBE_MAP,
                GL_TEXTURE_BINDING_CUBE_MAP_ARRAY, GL_TEXTURE_BINDING_2D_MULTISAMPLE,
                GL_TEXTURE_BINDING_2D_MULTISAMPLE_ARRAY, GL_TEXTURE_BINDING_BUFFER ->
                boundTextureId(this.activeUnit, textureTargetForBinding(pname));
            case GL_DEPTH_FUNC -> this.depthFuncGL;
            case 0x0B72 -> this.depthWriteMask ? 1 : 0;            // GL_DEPTH_WRITEMASK
            case 0x0B45 -> this.cullFaceGL;                        // GL_CULL_FACE_MODE
            case 0x0B46 -> this.frontFaceGL;                       // GL_FRONT_FACE
            case 0x0B40 -> this.polygonModeGL;                     // GL_POLYGON_MODE
            case GL_STENCIL_TEST_CAP -> this.stencilEnabled ? 1 : 0;
            case GL_FRAMEBUFFER_SRGB_CAP -> this.framebufferSrgbEnabled ? 1 : 0;
            case GL_MULTISAMPLE_CAP -> this.multisampleEnabled ? 1 : 0;
            case GL_SAMPLE_ALPHA_TO_COVERAGE_CAP -> this.sampleAlphaToCoverage ? 1 : 0;
            case GL_SAMPLE_ALPHA_TO_ONE_CAP -> this.sampleAlphaToOne ? 1 : 0;
            case GL_SAMPLE_COVERAGE_CAP -> this.sampleCoverageEnabled ? 1 : 0;
            case GL_SAMPLE_MASK_CAP -> this.sampleMaskEnabled ? 1 : 0;
            case GL_SAMPLE_MASK_VALUE -> this.sampleMaskValue;
            case GL_SAMPLE_SHADING_CAP -> this.sampleShadingEnabled ? 1 : 0;
            case GL_TEXTURE_CUBE_MAP_SEAMLESS_CAP -> this.seamlessCubeMapEnabled ? 1 : 0;
            case GL_PROGRAM_POINT_SIZE_CAP -> this.programPointSizeEnabled ? 1 : 0;
            case GL_PRIMITIVE_RESTART_CAP -> this.primitiveRestartEnabled ? 1 : 0;
            case GL_PRIMITIVE_RESTART_INDEX -> this.primitiveRestartIndex;
            case GL_RASTERIZER_DISCARD_CAP -> this.rasterizerDiscardEnabled ? 1 : 0;
            case GL_DEPTH_CLAMP_CAP -> this.depthClampEnabled ? 1 : 0;
            case GL_LINE_SMOOTH_CAP -> this.lineSmoothEnabled ? 1 : 0;
            case GL_POLYGON_SMOOTH_CAP -> this.polygonSmoothEnabled ? 1 : 0;
            case GL_POLYGON_OFFSET_FILL_CAP -> this.polygonOffsetEnabled ? 1 : 0;
            case GL_POLYGON_OFFSET_LINE_CAP -> this.polygonOffsetLineEnabled ? 1 : 0;
            case GL_POLYGON_OFFSET_POINT_CAP -> this.polygonOffsetPointEnabled ? 1 : 0;
            case GL_DITHER_CAP -> this.ditherEnabled ? 1 : 0;
            case GL_DEBUG_OUTPUT_CAP -> this.debugOutputEnabled ? 1 : 0;
            case GL_DEBUG_OUTPUT_SYNCHRONOUS_CAP -> this.debugOutputSynchronous ? 1 : 0;
            case 0x0B92, 0x8A10 -> this.stencilFuncGL;            // STENCIL_FUNC / BACK
            case 0x0B97, 0x8CA3 -> this.stencilRefGL;             // STENCIL_REF / BACK
            case 0x0B93, 0x8CA4 -> this.stencilReadMaskGL;        // STENCIL_VALUE_MASK
            case 0x0B98, 0x8CA5 -> this.stencilWriteMaskGL;       // STENCIL_WRITEMASK
            case 0x0B94, 0x8A0B -> this.stencilFailGL;            // STENCIL_FAIL / BACK
            case 0x0B95, 0x8A0C -> this.stencilZFailGL;           // PASS_DEPTH_FAIL / BACK
            case 0x0B96, 0x8A0D -> this.stencilPassGL;            // PASS_DEPTH_PASS / BACK
            case 0x0B91 -> this.clearStencil;                     // STENCIL_CLEAR_VALUE
            case GL_UNPACK_ALIGNMENT -> this.unpackAlignment;
            case GL_PACK_ALIGNMENT -> this.packAlignment;
            case GL_UNPACK_ROW_LENGTH -> this.unpackRowLength;
            case GL_PACK_ROW_LENGTH -> this.packRowLength;
            case GL_UNPACK_SKIP_PIXELS -> this.unpackSkipPixels;
            case GL_UNPACK_SKIP_ROWS -> this.unpackSkipRows;
            case GL_UNPACK_SKIP_IMAGES -> this.unpackSkipImages;
            case GL_UNPACK_IMAGE_HEIGHT -> this.unpackImageHeight;
            case GL_PACK_SKIP_PIXELS -> this.packSkipPixels;
            case GL_PACK_SKIP_ROWS -> this.packSkipRows;
            case GL_PACK_SKIP_IMAGES -> this.packSkipImages;
            case GL_PACK_IMAGE_HEIGHT -> this.packImageHeight;
            case GL_UNPACK_SWAP_BYTES -> this.unpackSwapBytes ? 1 : 0;
            case GL_UNPACK_LSB_FIRST -> this.unpackLsbFirst ? 1 : 0;
            case GL_PACK_SWAP_BYTES -> this.packSwapBytes ? 1 : 0;
            case GL_PACK_LSB_FIRST -> this.packLsbFirst ? 1 : 0;
            case GL_BLEND_SRC_RGB -> this.blendSrcColor;
            case GL_BLEND_SRC_ALPHA -> this.blendSrcAlpha;
            case GL_BLEND_DST_RGB -> this.blendDstColor;
            case GL_BLEND_DST_ALPHA -> this.blendDstAlpha;
            case GL_BLEND_SRC -> this.blendSrcColor;
            case GL_BLEND_DST -> this.blendDstColor;
            case GL_BLEND_EQUATION_RGB -> this.blendEquationColor; // same as GL_BLEND_EQUATION
            case GL_BLEND_EQUATION_ALPHA -> this.blendEquationAlpha;
            case GL_TEXTURE_COMPRESSION_HINT -> 0x1100;           // GL_DONT_CARE
            case GL_SAMPLES -> 0;                                 // single-sample storage
            case GL_SAMPLE_BUFFERS -> 0;
            case GL_MAX_SAMPLES -> 1;
            case 0x0D56 -> 24;                                    // GL_DEPTH_BITS
            case 0x0D57 -> 8;                                     // GL_STENCIL_BITS
            case 0x0D52, 0x0D53, 0x0D54, 0x0D55 -> 8;             // RED/GREEN/BLUE/ALPHA_BITS
            case 0x0D50 -> 8;                                     // GL_SUBPIXEL_BITS
            case GL_MAX_UNIFORM_BLOCK_SIZE -> MAX_UNIFORM_BUFFER_BYTES;
            case GL_MAX_UNIFORM_BUFFER_BINDINGS -> 16;
            case GL_UNIFORM_BUFFER_OFFSET_ALIGNMENT -> 256;
            case GL_MAX_TEXTURE_LOD_BIAS -> 15;
            case 0x8DFB, 0x8DFD -> 1024;                          // MAX_VERTEX/FRAGMENT_UNIFORM_VECTORS
            case 0x8DFC, 0x8DFE -> 32;                            // MAX_VARYING/COMBINED? vectors
            case 0x8B49, 0x8B4A -> 4096;                          // MAX_FRAGMENT/VERTEX_UNIFORM_COMPONENTS
            case 0x8B4B -> 128;                                   // MAX_VARYING_COMPONENTS
            default -> {
                GLError.raise(GLError.INVALID_ENUM);
                yield 0;
            }
        };
    }

    private static int bufferTargetForBinding(int pname) {
        return switch (pname) {
            case GL_PIXEL_PACK_BUFFER_BINDING -> 0x88EB;
            case GL_PIXEL_UNPACK_BUFFER_BINDING -> 0x88EC;
            case GL_COPY_READ_BUFFER_BINDING -> 0x8F36;
            case GL_COPY_WRITE_BUFFER_BINDING -> 0x8F37;
            case GL_DRAW_INDIRECT_BUFFER_BINDING -> GL_DRAW_INDIRECT_BUFFER;
            case 0x90D6 -> 0x90D2;                                // SHADER_STORAGE_BUFFER
            default -> GL_UNIFORM_BUFFER;
        };
    }

    private static int textureTargetForBinding(int pname) {
        return switch (pname) {
            case GL_TEXTURE_BINDING_1D -> GL_TEXTURE_1D;
            case GL_TEXTURE_BINDING_3D -> GL_TEXTURE_3D;
            case GL_TEXTURE_BINDING_1D_ARRAY -> GL_TEXTURE_1D_ARRAY;
            case GL_TEXTURE_BINDING_2D_ARRAY -> GL_TEXTURE_2D_ARRAY;
            case GL_TEXTURE_BINDING_RECTANGLE -> GL_TEXTURE_RECTANGLE;
            case GL_TEXTURE_BINDING_CUBE_MAP -> GL_TEXTURE_CUBE_MAP;
            case GL_TEXTURE_BINDING_CUBE_MAP_ARRAY -> GL_TEXTURE_CUBE_MAP_ARRAY;
            case GL_TEXTURE_BINDING_2D_MULTISAMPLE -> GL_TEXTURE_2D_MULTISAMPLE;
            case GL_TEXTURE_BINDING_2D_MULTISAMPLE_ARRAY -> GL_TEXTURE_2D_MULTISAMPLE_ARRAY;
            case GL_TEXTURE_BINDING_BUFFER -> GL_TEXTURE_BUFFER;
            default -> GL_TEXTURE_2D;
        };
    }

    private int drawBufferMode() {
        CompatFramebuffer framebuffer = this.drawFboId == 0
            ? null
            : this.framebuffers.get(this.drawFboId);
        return framebuffer == null ? GL_COLOR_ATTACHMENT0 : framebuffer.drawBuffers[0];
    }

    /** Fills a pname vector (viewport/scissor/mask arrays). */
    public void getIntegerVector(int pname, int[] out, int offset) {
        if (out == null || offset < 0) {
            GLError.raise(GLError.INVALID_VALUE);
            return;
        }
        if (pname >= GL_DRAW_BUFFER0 && pname < GL_DRAW_BUFFER0 + CompatFramebuffer.MAX_COLOR_ATTACHMENTS) {
            CompatFramebuffer framebuffer = this.drawFboId == 0
                ? null
                : this.framebuffers.get(this.drawFboId);
            if (offset < out.length) {
                out[offset] = framebuffer == null
                    ? GL_NONE
                    : framebuffer.drawBuffers[pname - GL_DRAW_BUFFER0];
            }
            return;
        }
        switch (pname) {
            case GL_VIEWPORT -> copyInts(this.viewport, out, offset, 4);
            case GL_SCISSOR_BOX -> copyInts(this.scissor, out, offset, 4);
            case 0x0C23 -> {                                      // GL_COLOR_WRITEMASK
                int[] mask = {
                    this.colorMaskR ? 1 : 0, this.colorMaskG ? 1 : 0,
                    this.colorMaskB ? 1 : 0, this.colorMaskA ? 1 : 0
                };
                copyInts(mask, out, offset, 4);
            }
            case 0x0C22 -> copyInts(new int[] {                // GL_COLOR_CLEAR_VALUE
                floatToInt(this.clearColor[0]), floatToInt(this.clearColor[1]),
                floatToInt(this.clearColor[2]), floatToInt(this.clearColor[3])}, out, offset, 4);
            case GL_BLEND_COLOR -> copyInts(new int[] {        // GL_BLEND_COLOR
                floatToInt(this.blendColorR), floatToInt(this.blendColorG),
                floatToInt(this.blendColorB), floatToInt(this.blendColorA)}, out, offset, 4);
            case 0x0B70 -> copyInts(new int[] {                // GL_DEPTH_RANGE
                floatToInt((float) this.depthRangeNear), floatToInt((float) this.depthRangeFar)},
                out, offset, 2);
            case 0x0B12, 0x0B22, 0x846E -> copyInts(           // POINT/LINE WIDTH RANGE
                new int[] {1, 1}, out, offset, 2);
            case 0x0B40 -> copyInts(                           // GL_POLYGON_MODE
                new int[] {this.polygonModeGL, this.polygonModeGL}, out, offset, 2);
            case 0x0D3A -> {                                   // GL_MAX_VIEWPORT_DIMS
                int max = device() == null ? 16384 : device().getMaxTextureSize();
                copyInts(new int[] {max, max}, out, offset, 2);
            }
            case 0x86A3 -> {                                   // GL_COMPRESSED_TEXTURE_FORMATS
                // No compressed formats are advertised by this layer.
            }
            default -> {
                int value = getInteger(pname);
                if (offset < out.length) {
                    out[offset] = value;
                }
            }
        }
    }

    private static void copyInts(int[] source, int[] out, int offset, int count) {
        int copy = Math.min(count, Math.min(source.length, out.length - offset));
        if (copy > 0) {
            System.arraycopy(source, 0, out, offset, copy);
        }
    }

    private static int floatToInt(float value) {
        return (int) (Math.max(0.0f, Math.min(1.0f, value)) * Integer.MAX_VALUE);
    }

    /** GL_TEXTURE_BORDER_COLOR signed normalized integer -> clamped float. */
    private static float borderIntToFloat(int value) {
        double converted = (2.0 * value + 1.0) / 4294967295.0;
        return (float) Math.max(0.0, Math.min(1.0, converted));
    }

    /** GL_TEXTURE_BORDER_COLOR clamped float -> normalized integer query. */
    private static int borderFloatToInt(float value) {
        double clamped = Math.max(0.0, Math.min(1.0, value));
        return (int) Math.round((clamped * 4294967295.0 - 1.0) * 0.5);
    }

    /** Mip dimension of {@code base} shifted by an absolute mip level. */
    private static int mipDimension(int base, int level) {
        if (base <= 0) {
            return 0;
        }
        int shift = Math.max(0, level);
        return shift >= 31 ? 1 : Math.max(1, base >> shift);
    }

    /** Absolute mip level in the shared root storage for a (possibly view) texture. */
    private static int absoluteMipLevel(CompatTexture texture, int level) {
        return Math.max(0, texture.viewBaseMip) + Math.max(0, level);
    }

    /** glGetIntegeri_v for indexed draw-buffer, blend and VAO state. */
    public int getIntegeri(int target, int index) {
        if (index < 0) {
            GLError.raise(GLError.INVALID_VALUE);
            return 0;
        }
        if (target == 0x0C01) {                                   // GL_DRAW_BUFFER (indexed slot)
            if (index >= CompatFramebuffer.MAX_COLOR_ATTACHMENTS) {
                GLError.raise(GLError.INVALID_VALUE);
                return 0;
            }
            CompatFramebuffer framebuffer = this.drawFboId == 0
                ? null : this.framebuffers.get(this.drawFboId);
            if (framebuffer == null) {
                return index == 0 ? GL_COLOR_ATTACHMENT0 : GL_NONE;
            }
            return framebuffer.drawBuffers[index];
        }
        if (target >= GL_DRAW_BUFFER0 && target < GL_DRAW_BUFFER0 + CompatFramebuffer.MAX_COLOR_ATTACHMENTS) {
            CompatFramebuffer framebuffer = this.drawFboId == 0
                ? null : this.framebuffers.get(this.drawFboId);
            int slot = target - GL_DRAW_BUFFER0;
            return framebuffer == null ? GL_NONE : framebuffer.drawBuffers[slot];
        }
        if (target == GL_BLEND_SRC_RGB || target == GL_BLEND_SRC_ALPHA
            || target == GL_BLEND_DST_RGB || target == GL_BLEND_DST_ALPHA) {
            if (index >= CompatFramebuffer.MAX_COLOR_ATTACHMENTS) {
                GLError.raise(GLError.INVALID_VALUE);
                return 0;
            }
            return switch (target) {
                case GL_BLEND_SRC_RGB -> this.indexedBlendFuncSet[index]
                    ? this.indexedBlendSrcColor[index] : this.blendSrcColor;
                case GL_BLEND_SRC_ALPHA -> this.indexedBlendFuncSet[index]
                    ? this.indexedBlendSrcAlpha[index] : this.blendSrcAlpha;
                case GL_BLEND_DST_RGB -> this.indexedBlendFuncSet[index]
                    ? this.indexedBlendDstColor[index] : this.blendDstColor;
                default -> this.indexedBlendFuncSet[index]
                    ? this.indexedBlendDstAlpha[index] : this.blendDstAlpha;
            };
        }
        if (target == GL_BLEND_EQUATION_RGB || target == GL_BLEND_EQUATION_ALPHA) {
            if (index >= CompatFramebuffer.MAX_COLOR_ATTACHMENTS) {
                GLError.raise(GLError.INVALID_VALUE);
                return 0;
            }
            return target == GL_BLEND_EQUATION_RGB
                ? (this.indexedBlendEquationSet[index]
                    ? this.indexedBlendEquationColor[index] : this.blendEquationColor)
                : (this.indexedBlendEquationSet[index]
                    ? this.indexedBlendEquationAlpha[index] : this.blendEquationAlpha);
        }
        if (target == 0x0B70) {                                   // GL_DEPTH_RANGE? indexed form
            return index == 0 ? floatToInt((float) this.depthRangeNear)
                : index == 1 ? floatToInt((float) this.depthRangeFar) : 0;
        }
        if (target == 0x8A28) {                                   // GL_UNIFORM_BUFFER_BINDING
            if (index >= 16) {
                GLError.raise(GLError.INVALID_VALUE);
                return 0;
            }
            UniformBinding binding = this.uniformBindings.get(index);
            return binding == null ? 0 : binding.bufferId();
        }
        if (target == 0x8A29 || target == 0x8A2A) {               // UNIFORM_BUFFER_START/SIZE
            if (index >= 16) {
                GLError.raise(GLError.INVALID_VALUE);
                return 0;
            }
            UniformBinding binding = this.uniformBindings.get(index);
            if (binding == null) {
                return 0;
            }
            return (int) Math.min(Integer.MAX_VALUE,
                target == 0x8A29 ? binding.offset() : binding.size());
        }
        if (target == 0x8F43) {                                   // GL_DRAW_INDIRECT_BUFFER_BINDING
            return index == 0
                ? this.bufferBindings.getOrDefault(GL_DRAW_INDIRECT_BUFFER, 0) : 0;
        }
        if (target == 0x82D6 || target == 0x82D7 || target == 0x82D8 || target == 0x8F4F) {
            if (index < 0 || index >= CompatVertexArray.MAX_BINDING_POINTS) {
                GLError.raise(GLError.INVALID_VALUE);
                return 0;
            }
            CompatVertexArray vao = this.currentVertexArray;
            return switch (target) {
                case 0x82D6 -> vao.bindingDivisor[index];          // VERTEX_BINDING_DIVISOR
                case 0x82D7 -> (int) Math.min(vao.bindingOffset[index], Integer.MAX_VALUE);
                case 0x82D8 -> vao.bindingStride[index];           // VERTEX_BINDING_STRIDE
                default -> {                                       // VERTEX_BINDING_BUFFER
                    Integer id = vao.bindingBuffer[index];
                    yield id == null ? 0 : id;
                }
            };
        }
        if (target >= 0x8622 && target <= 0x88FE) {               // vertex-attrib indexed state
            return vertexAttribInteger(index, target);
        }
        GLError.raise(GLError.INVALID_ENUM);
        return 0;
    }

    private int vertexAttribInteger(int index, int pname) {
        CompatVertexArray vao = this.currentVertexArray;
        if (index < 0 || index >= CompatVertexArray.MAX_ATTRIBS) {
            GLError.raise(GLError.INVALID_VALUE);
            return 0;
        }
        int binding = vao.attribBinding[index];
        return switch (pname) {
            case 0x8622 -> vao.enabled[index] ? 1 : 0;             // VERTEX_ATTRIB_ARRAY_ENABLED
            case 0x8623 -> vao.count[index];                      // SIZE
            case 0x8624 -> vao.bindingStride[binding];            // STRIDE
            case 0x8625 -> vao.glType[index];                     // TYPE
            case 0x886A -> vao.normalized[index] ? 1 : 0;         // NORMALIZED
            case 0x88FD -> vao.intType[index] ? 1 : 0;            // INTEGER
            case 0x88FE -> vao.bindingDivisor[binding];           // DIVISOR
            case 0x82D4 -> binding;                                // VERTEX_ATTRIB_BINDING
            case 0x82D5 -> (int) Math.min(vao.offset[index], Integer.MAX_VALUE);
            case 0x889F -> {                                      // BUFFER_BINDING
                Integer id = vao.bindingBuffer[binding];
                yield id == null ? 0 : id;
            }
            default -> {
                GLError.raise(GLError.INVALID_ENUM);
                yield 0;
            }
        };
    }

    /** glGetVertexAttribi / glGetVertexAttribiv scalar query. */
    public int getVertexAttribi(int index, int pname) {
        return vertexAttribInteger(index, pname);
    }

    public long getVertexAttribInteger64(int index, int pname) {
        if (index < 0 || index >= CompatVertexArray.MAX_ATTRIBS) {
            GLError.raise(GLError.INVALID_VALUE);
            return 0L;
        }
        if (pname == 0x82D5) {
            return this.currentVertexArray.offset[index];
        }
        return vertexAttribInteger(index, pname);
    }

    /** glGetInteger64i_v; the emulated state is 32-bit except buffer limits. */
    public long getInteger64i(int target, int index) {
        if (target == 0x8A29 || target == 0x8A2A) {                // UNIFORM_BUFFER_START/SIZE
            if (index < 0 || index >= 16) {
                GLError.raise(GLError.INVALID_VALUE);
                return 0L;
            }
            UniformBinding binding = this.uniformBindings.get(index);
            if (binding == null) {
                return 0L;
            }
            return target == 0x8A29 ? binding.offset() : binding.size();
        }
        if (target == 0x82D7) {                                   // VERTEX_BINDING_OFFSET
            if (index < 0 || index >= CompatVertexArray.MAX_BINDING_POINTS) {
                GLError.raise(GLError.INVALID_VALUE);
                return 0L;
            }
            return this.currentVertexArray.bindingOffset[index];
        }
        return getIntegeri(target, index);
    }

    /** glGetFloati_v / glGetDoublei_v. */
    public float getFloati(int target, int index) {
        if (index < 0) {
            GLError.raise(GLError.INVALID_VALUE);
            return 0.0f;
        }
        switch (target) {
            case GL_VIEWPORT -> {
                if (index >= 4) {
                    GLError.raise(GLError.INVALID_VALUE);
                    return 0.0f;
                }
                return this.viewport[index];
            }
            case GL_SCISSOR_BOX -> {
                if (index >= 4) {
                    GLError.raise(GLError.INVALID_VALUE);
                    return 0.0f;
                }
                return this.scissor[index];
            }
            case 0x0C22 -> {                                      // GL_COLOR_CLEAR_VALUE
                if (index >= 4) {
                    GLError.raise(GLError.INVALID_VALUE);
                    return 0.0f;
                }
                return this.clearColor[index];
            }
            case GL_BLEND_COLOR -> {
                if (index >= 4) {
                    GLError.raise(GLError.INVALID_VALUE);
                    return 0.0f;
                }
                return switch (index) {
                    case 0 -> this.blendColorR;
                    case 1 -> this.blendColorG;
                    case 2 -> this.blendColorB;
                    default -> this.blendColorA;
                };
            }
            case 0x0B70 -> {                                      // GL_DEPTH_RANGE
                if (index >= 2) {
                    GLError.raise(GLError.INVALID_VALUE);
                    return 0.0f;
                }
                return index == 0 ? (float) this.depthRangeNear : (float) this.depthRangeFar;
            }
            case GL_DEPTH_CLEAR_VALUE -> {
                return index == 0 ? (float) this.clearDepth : 0.0f;
            }
            case GL_LINE_WIDTH, GL_POINT_SIZE -> {
                return index == 0 ? (target == GL_LINE_WIDTH ? this.lineWidth : 1.0f) : 0.0f;
            }
            case 0x8038 -> {                                      // GL_POLYGON_OFFSET_FACTOR
                return index == 0 ? this.polygonOffsetFactor : 0.0f;
            }
            case 0x2A00 -> {                                      // GL_POLYGON_OFFSET_UNITS
                return index == 0 ? this.polygonOffsetUnits : 0.0f;
            }
            case GL_SAMPLE_COVERAGE_VALUE -> {
                return index == 0 ? this.sampleCoverageValue : 0.0f;
            }
            case GL_MIN_SAMPLE_SHADING_VALUE -> {
                return index == 0 ? this.minSampleShadingValue : 0.0f;
            }
            default -> {
                // Non-indexed float state may still be queried with index 0.
                if (index == 0) {
                    return getFloat(target);
                }
                GLError.raise(GLError.INVALID_ENUM);
                return 0.0f;
            }
        }
    }

    /** Fills a floating-point indexed query vector. */
    public void getFloatiVector(int target, int index, float[] out, int offset) {
        if (out == null || offset < 0 || offset >= out.length || index < 0) {
            GLError.raise(GLError.INVALID_VALUE);
            return;
        }
        switch (target) {
            case GL_VIEWPORT -> {
                if (index != 0) {
                    GlCompatLog.warnOnce(
                        "floati-viewport",
                        "glGetFloati_v(GL_VIEWPORT, {}) ignored; only viewport 0 exists",
                        index);
                }
                copyFloats(toFloats(this.viewport), out, offset, 4);
            }
            case GL_SCISSOR_BOX -> {
                if (index != 0) {
                    GlCompatLog.warnOnce(
                        "floati-scissor",
                        "glGetFloati_v(GL_SCISSOR_BOX, {}) ignored; only scissor 0 exists",
                        index);
                }
                copyFloats(toFloats(this.scissor), out, offset, 4);
            }
            case 0x0C22 -> copyFloats(this.clearColor, out, offset, 4);
            case GL_BLEND_COLOR -> copyFloats(new float[] {
                this.blendColorR, this.blendColorG, this.blendColorB, this.blendColorA},
                out, offset, 4);
            case 0x0B70 -> copyFloats(new float[] {
                (float) this.depthRangeNear, (float) this.depthRangeFar}, out, offset, 2);
            default -> putFloat(out, offset, getFloati(target, index));
        }
    }

    /** glViewportIndexedf; only the single viewport at index 0 exists. */
    public void viewportIndexed(int index, float x, float y, float width, float height) {
        if (index < 0) {
            GLError.raise(GLError.INVALID_VALUE);
            return;
        }
        if (index != 0) {
            GlCompatLog.warnOnce(
                "viewport-indexed",
                "glViewportIndexedf index {} ignored; only viewport 0 exists",
                index);
            return;
        }
        this.setViewport(
            Math.round(x),
            Math.round(y),
            Math.max(0, Math.round(width)),
            Math.max(0, Math.round(height)));
    }

    /**
     * glViewport: raw GL callers and the engine's GlStateManager._viewport
     * both land here.
     */
    public void setViewportFromGl(int x, int y, int width, int height) {
        this.setViewport(x, y, width, height);
    }

    private void setViewport(int x, int y, int width, int height) {
        this.viewport[0] = x;
        this.viewport[1] = y;
        this.viewport[2] = width;
        this.viewport[3] = height;
        mirrorViewportToGlStateManager(x, y, width, height);
    }

    /*
     * Keeps the GlStateManager viewport cache coherent with the emulated
     * viewport. A viewport wrapper can skip the GL call when the requested
     * rectangle matches its cached last-applied rectangle. Viewport changes
     * that bypass GlStateManager._viewport (render-pass opens, raw
     * glViewport, glViewportIndexedf) must refresh that cache through the
     * same entry point; otherwise a later engine viewport request matching
     * the stale cached rectangle is skipped and the emulation keeps the
     * previous target size.
     */
    private static final String VIEWPORT_CACHE_MIXIN_RESOURCE =
        "net/caffeinemc/mods/sodium/mixin/features/render/viewport/GlStateManagerMixin.class";
    private static boolean viewportCacheMixinChecked;
    private static boolean viewportCacheMixinPresent;
    private static boolean mirroringViewport;
    private static boolean viewportMirrorFailed;

    private static boolean hasViewportCacheMixin() {
        if (!viewportCacheMixinChecked) {
            ClassLoader loader = GlEmulation.class.getClassLoader();
            viewportCacheMixinPresent = loader != null
                && loader.getResource(VIEWPORT_CACHE_MIXIN_RESOURCE) != null;
            viewportCacheMixinChecked = true;
        }
        return viewportCacheMixinPresent;
    }

    private static void mirrorViewportToGlStateManager(int x, int y, int width, int height) {
        if (mirroringViewport || viewportMirrorFailed || !hasViewportCacheMixin()) {
            return;
        }
        mirroringViewport = true;
        try {
            // When the rectangle differs from the wrapper's cached value,
            // this call updates the cache and issues the GL call; the guard
            // routes that nested call through the shim without re-entering.
            // When it matches, the GL call is redundant because this.viewport
            // already holds the same rectangle.
            GlStateManager._viewport(x, y, width, height);
        } catch (LinkageError | RuntimeException error) {
            viewportMirrorFailed = true;
            GlCompatLog.warnOnce(
                "glstatemanager-viewport-mirror",
                "GlStateManager viewport cache mirror unavailable ({}); using emulation state only",
                error.toString());
        } finally {
            mirroringViewport = false;
        }
    }

    /** Fills a floating-point query vector. */
    public void getFloatVector(int pname, float[] out, int offset) {
        if (out == null || offset < 0) {
            GLError.raise(GLError.INVALID_VALUE);
            return;
        }
        switch (pname) {
            case GL_VIEWPORT -> copyFloats(toFloats(this.viewport), out, offset, 4);
            case GL_SCISSOR_BOX -> copyFloats(toFloats(this.scissor), out, offset, 4);
            case 0x0C22 -> copyFloats(this.clearColor, out, offset, 4);        // COLOR_CLEAR_VALUE
            case GL_BLEND_COLOR -> copyFloats(new float[] {
                this.blendColorR, this.blendColorG, this.blendColorB, this.blendColorA},
                out, offset, 4);
            case 0x0B70 -> copyFloats(new float[] {
                (float) this.depthRangeNear, (float) this.depthRangeFar}, out, offset, 2);
            case GL_DEPTH_CLEAR_VALUE -> putFloat(out, offset, (float) this.clearDepth);
            case GL_LINE_WIDTH -> putFloat(out, offset, this.lineWidth);
            case 0x0B12 -> copyFloats(new float[] {1.0f, 1.0f}, out, offset, 2); // POINT_SIZE_RANGE
            case 0x0B22, GL_ALIASED_LINE_WIDTH_RANGE -> copyFloats(
                new float[] {1.0f, 1.0f}, out, offset, 2);
            case 0x8038 -> putFloat(out, offset, this.polygonOffsetFactor);    // POLYGON_OFFSET_FACTOR
            case 0x2A00 -> putFloat(out, offset, this.polygonOffsetUnits);     // POLYGON_OFFSET_UNITS
            case GL_SAMPLE_COVERAGE_VALUE -> putFloat(out, offset, this.sampleCoverageValue);
            case GL_MIN_SAMPLE_SHADING_VALUE -> putFloat(out, offset, this.minSampleShadingValue);
            case GL_POINT_SIZE -> putFloat(out, offset, 1.0f);
            case 0x0D3A -> {                                                   // MAX_VIEWPORT_DIMS
                int max = device() == null ? 16384 : device().getMaxTextureSize();
                copyFloats(new float[] {max, max}, out, offset, 2);
            }
            default -> {
                float value = getFloat(pname);
                putFloat(out, offset, value);
            }
        }
    }

    private static void putFloat(float[] out, int offset, float value) {
        if (offset < out.length) {
            out[offset] = value;
        }
    }

    private static void copyFloats(float[] source, float[] out, int offset, int count) {
        int copy = Math.min(count, Math.min(source.length, out.length - offset));
        if (copy > 0) {
            System.arraycopy(source, 0, out, offset, copy);
        }
    }

    private static float[] toFloats(int[] values) {
        float[] out = new float[values.length];
        for (int i = 0; i < values.length; ++i) {
            out[i] = values[i];
        }
        return out;
    }

    /** Fills a double query vector. */
    public void getDoubleVector(int pname, double[] out, int offset) {
        if (out == null || offset < 0) {
            GLError.raise(GLError.INVALID_VALUE);
            return;
        }
        float[] values = new float[out.length - offset];
        getFloatVector(pname, values, 0);
        int copy = Math.min(values.length, out.length - offset);
        for (int i = 0; i < copy; ++i) {
            out[offset + i] = values[i];
        }
    }

    /** Fills a boolean query vector (GL writes one byte per value). */
    public void getBooleanVector(int pname, byte[] out, int offset) {
        if (out == null || offset < 0) {
            GLError.raise(GLError.INVALID_VALUE);
            return;
        }
        int[] values = new int[out.length - offset];
        getIntegerVector(pname, values, 0);
        int copy = Math.min(values.length, out.length - offset);
        for (int i = 0; i < copy; ++i) {
            out[offset + i] = (byte) (values[i] != 0 ? 1 : 0);
        }
    }

    /** String form of an integer query for glGetFloatv/Doublev consumers. */
    public float getFloat(int pname) {
        return switch (pname) {
            case GL_DEPTH_CLEAR_VALUE -> (float) this.clearDepth;
            case GL_LINE_WIDTH -> this.lineWidth;
            case 0x8038 -> this.polygonOffsetFactor;
            case 0x2A00 -> this.polygonOffsetUnits;
            case GL_SAMPLE_COVERAGE_VALUE -> this.sampleCoverageValue;
            case GL_MIN_SAMPLE_SHADING_VALUE -> this.minSampleShadingValue;
            case 0x0B70 -> (float) this.depthRangeNear;
            case GL_BLEND_COLOR -> this.blendColorR;
            case 0x0C22 -> this.clearColor[0];
            case GL_POINT_SIZE -> 1.0f;
            default -> getInteger(pname);
        };
    }

    public void setVertexAttribArray(CompatVertexArray vao, int index, boolean enable) {
        if (index >= 0 && index < CompatVertexArray.MAX_ATTRIBS) {
            vao.enabled[index] = enable;
        }
    }

    public void setVertexAttribPointer(
        CompatVertexArray vao, int index, int size, int type, boolean normalized,
        boolean intType, int stride, long offset, int bufferId) {
        if (index < 0 || index >= CompatVertexArray.MAX_ATTRIBS) {
            GLError.raise(GLError.INVALID_VALUE);
            return;
        }
        vao.count[index] = size;
        vao.glType[index] = type;
        vao.normalized[index] = normalized;
        vao.intType[index] = intType;
        // Classic glVertexAttribPointer binds the attribute to binding point
        // index and stores the pointer as that binding's base offset, leaving
        // the attribute's relative offset at zero.  The binding's divisor is
        // independent state and is preserved (GL 4.3 vertex-attrib-binding).
        vao.attribBinding[index] = index;
        vao.stride[index] = stride;
        vao.offset[index] = 0;
        vao.bindingBuffer[index] = bufferId;
        vao.bindingOffset[index] = offset;
        vao.bindingStride[index] = Math.max(0, stride);
        recordAttribBuffer(vao, index, bufferId);
    }

    /** Resolves a VAO for DSA updates (name 0 denotes the default array). */
    public CompatVertexArray vertexArrayForUpdate(int id) {
        if (id == 0) {
            return this.defaultVertexArray;
        }
        CompatVertexArray array = this.vertexArrays.get(id);
        if (array == null) {
            GLError.raise(GLError.INVALID_OPERATION);
            return null;
        }
        return array;
    }

    public int createVertexArray() {
        return genVertexArray();
    }

    public void createVertexArrays(int count, int[] out, int offset) {
        if (out == null || offset < 0 || count < 0 || offset + count > out.length) {
            GLError.raise(GLError.INVALID_VALUE);
            return;
        }
        for (int i = 0; i < count; ++i) {
            out[offset + i] = genVertexArray();
        }
    }

    private static boolean validVertexAttribSize(int size) {
        return size >= 1 && size <= 4;
    }

    private static boolean validVertexAttribType(int type) {
        return switch (type) {
            case GLFormatMap.GL_BYTE, GLFormatMap.GL_UNSIGNED_BYTE,
                GLFormatMap.GL_SHORT, GLFormatMap.GL_UNSIGNED_SHORT,
                GLFormatMap.GL_INT, GLFormatMap.GL_UNSIGNED_INT,
                GLFormatMap.GL_HALF_FLOAT, GLFormatMap.GL_FLOAT,
                GLFormatMap.GL_DOUBLE -> true;
            default -> false;
        };
    }

    private static boolean validVertexAttribIntegerType(int type) {
        return switch (type) {
            case GLFormatMap.GL_BYTE, GLFormatMap.GL_UNSIGNED_BYTE,
                GLFormatMap.GL_SHORT, GLFormatMap.GL_UNSIGNED_SHORT,
                GLFormatMap.GL_INT, GLFormatMap.GL_UNSIGNED_INT -> true;
            default -> false;
        };
    }

    /**
     * Shared implementation of glVertexAttribFormat / glVertexArrayAttribFormat.
     */
    public void vertexAttribFormat(
        CompatVertexArray vao, int index, int size, int type, boolean normalized,
        int relativeOffset, boolean integer) {
        if (index < 0 || index >= CompatVertexArray.MAX_ATTRIBS) {
            GLError.raise(GLError.INVALID_VALUE);
            return;
        }
        if (relativeOffset < 0) {
            GLError.raise(GLError.INVALID_VALUE);
            return;
        }
        if (!validVertexAttribSize(size) || size == 4 && type == GLFormatMap.GL_DOUBLE
            && integer) {
            GLError.raise(GLError.INVALID_VALUE);
            return;
        }
        if (integer ? !validVertexAttribIntegerType(type) : !validVertexAttribType(type)) {
            GLError.raise(GLError.INVALID_ENUM);
            return;
        }
        if (type == GLFormatMap.GL_DOUBLE) {
            GlCompatLog.warnOnce(
                "attribdouble",
                "double-precision vertex attributes are approximated as 32-bit floats");
        }
        vao.count[index] = size;
        vao.glType[index] = type;
        vao.normalized[index] = !integer && normalized;
        vao.intType[index] = integer;
        vao.offset[index] = relativeOffset;
    }

    public void vertexAttribFormatClassic(
        int index, int size, int type, boolean normalized, int relativeOffset, boolean integer) {
        vertexAttribFormat(
            this.currentVertexArray, index, size, type, normalized, relativeOffset, integer);
    }

    public void vertexAttribBinding(CompatVertexArray vao, int index, int binding) {
        if (index < 0 || index >= CompatVertexArray.MAX_ATTRIBS
            || binding < 0 || binding >= CompatVertexArray.MAX_BINDING_POINTS) {
            GLError.raise(GLError.INVALID_VALUE);
            return;
        }
        vao.attribBinding[index] = binding;
    }

    public void vertexAttribBindingClassic(int index, int binding) {
        vertexAttribBinding(this.currentVertexArray, index, binding);
    }

    public void vertexBindingDivisor(CompatVertexArray vao, int binding, int divisor) {
        if (binding < 0 || binding >= CompatVertexArray.MAX_BINDING_POINTS) {
            GLError.raise(GLError.INVALID_VALUE);
            return;
        }
        if (divisor < 0) {
            GLError.raise(GLError.INVALID_VALUE);
            return;
        }
        vao.bindingDivisor[binding] = divisor;
    }

    public void vertexBindingDivisorClassic(int binding, int divisor) {
        vertexBindingDivisor(this.currentVertexArray, binding, divisor);
    }

    /**
     * glVertexAttribDivisor: updates the divisor of the binding point the
     * attribute currently points at.
     */
    public void vertexAttribDivisor(int index, int divisor) {
        if (index < 0 || index >= CompatVertexArray.MAX_ATTRIBS) {
            GLError.raise(GLError.INVALID_VALUE);
            return;
        }
        if (divisor < 0) {
            GLError.raise(GLError.INVALID_VALUE);
            return;
        }
        CompatVertexArray vao = this.currentVertexArray;
        int binding = vao.attribBinding[index];
        if (binding < 0 || binding >= CompatVertexArray.MAX_BINDING_POINTS) {
            GLError.raise(GLError.INVALID_VALUE);
            return;
        }
        vao.bindingDivisor[binding] = divisor;
    }

    public void vertexAttribDivisorVao(CompatVertexArray vao, int index, int divisor) {
        if (vao == null || index < 0 || index >= CompatVertexArray.MAX_ATTRIBS) {
            GLError.raise(GLError.INVALID_VALUE);
            return;
        }
        if (divisor < 0) {
            GLError.raise(GLError.INVALID_VALUE);
            return;
        }
        int binding = vao.attribBinding[index];
        if (binding < 0 || binding >= CompatVertexArray.MAX_BINDING_POINTS) {
            GLError.raise(GLError.INVALID_VALUE);
            return;
        }
        vao.bindingDivisor[binding] = divisor;
    }

    public void vertexAttribBindingState(CompatVertexArray vao, int index, int binding) {
        vertexAttribBinding(vao, index, binding);
    }

    public void bindVertexBuffer(
        CompatVertexArray vao, int binding, int bufferId, long offset, int stride) {
        if (vao == null) {
            GLError.raise(GLError.INVALID_OPERATION);
            return;
        }
        if (binding < 0 || binding >= CompatVertexArray.MAX_BINDING_POINTS
            || offset < 0 || stride < 0) {
            GLError.raise(GLError.INVALID_VALUE);
            return;
        }
        if (bufferId != 0 && !this.buffers.containsKey(bufferId)) {
            GLError.raise(GLError.INVALID_VALUE);
            return;
        }
        vao.bindingBuffer[binding] = bufferId == 0 ? null : bufferId;
        vao.bindingOffset[binding] = offset;
        vao.bindingStride[binding] = stride;
    }

    public void bindVertexBufferClassic(int binding, int bufferId, long offset, int stride) {
        bindVertexBuffer(this.currentVertexArray, binding, bufferId, offset, stride);
    }

    public void vertexArrayElementBuffer(int vaoId, int bufferId) {
        CompatVertexArray vao = vertexArrayForUpdate(vaoId);
        if (vao == null) {
            return;
        }
        if (bufferId != 0 && !this.buffers.containsKey(bufferId)) {
            GLError.raise(GLError.INVALID_VALUE);
            return;
        }
        recordIndexBuffer(vao, bufferId);
    }

    public void enableVertexArrayAttrib(int vaoId, int index, boolean enable) {
        CompatVertexArray vao = vertexArrayForUpdate(vaoId);
        if (vao == null) {
            return;
        }
        if (index < 0 || index >= CompatVertexArray.MAX_ATTRIBS) {
            GLError.raise(GLError.INVALID_VALUE);
            return;
        }
        vao.enabled[index] = enable;
    }

    public void enableVertexArrayAttribClassic(int index, boolean enable) {
        enableVertexArrayAttrib(this.currentVertexArray.id, index, enable);
    }

    public int activeTextureUnit() {
        return this.activeUnit;
    }

    // ------------------------------------------------------------------
    // glGetBoolean / glGetPointer / scalar texture queries
    // ------------------------------------------------------------------

    /** glGetBooleanv: every boolean query is a zero/non-zero integer query. */
    public boolean getBoolean(int pname) {
        if (pname == 0x8244) {                                 // DEBUG_CALLBACK_FUNCTION
            return this.debugCallbackFunction != 0L;
        }
        if (pname == 0x8245) {                                 // DEBUG_CALLBACK_USER_PARAM
            return this.debugCallbackUserParam != 0L;
        }
        return getInteger(pname) != 0;
    }

    /** glGetPointerv: the debug callback function and its user parameter. */
    public long getPointer(int pname) {
        return switch (pname) {
            case 0x8244 -> this.debugCallbackFunction;
            case 0x8245 -> this.debugCallbackUserParam;
            default -> {
                GLError.raise(GLError.INVALID_ENUM);
                yield 0L;
            }
        };
    }

    /** glGetTexParameteri for the bound texture of {@code target}. */
    public int getTexParameteri(int target, int pname) {
        int id = boundTextureId(target);
        if (id == 0) {
            return 0;
        }
        return getTextureParameteri(id, pname);
    }

    /** glGetTexParameterf for the bound texture of {@code target}. */
    public float getTexParameterf(int target, int pname) {
        int id = boundTextureId(target);
        if (id == 0) {
            return 0.0f;
        }
        return getTextureParameterf(id, pname);
    }

    /** glGetUniformi: 32-bit readback of a synthetic uniform in the scratch mirror. */
    public int getUniformi(int programId, int location) {
        CompatProgram program = this.programs.get(programId);
        if (program == null || location < 0 || location >= 1_000_000) {
            return 0;
        }
        if (location + Integer.BYTES > program.uniformScratch.length) {
            GLError.raise(GLError.INVALID_OPERATION);
            return 0;
        }
        byte[] bytes = program.uniformScratch;
        return (bytes[location] & 0xFF)
            | ((bytes[location + 1] & 0xFF) << 8)
            | ((bytes[location + 2] & 0xFF) << 16)
            | ((bytes[location + 3] & 0xFF) << 24);
    }

    public float getUniformf(int programId, int location) {
        return Float.intBitsToFloat(getUniformi(programId, location));
    }

    // ------------------------------------------------------------------
    // Debug labels, groups, message control and inserted messages
    // ------------------------------------------------------------------

    /** State stored for glDebugMessageControl filters. */
    public record DebugControl(int source, int type, int severity, int[] ids, boolean enabled) {
        public DebugControl {
            ids = ids == null ? new int[0] : ids.clone();
        }
    }

    /** An inserted debug message retained for diagnostics/tests. */
    public record DebugMessage(int source, int type, int id, int severity, String message) {
    }

    private final List<DebugControl> debugControls = new ArrayList<>();
    private final List<DebugMessage> debugMessages = new ArrayList<>();
    private static final int MAX_DEBUG_MESSAGES = 256;

    /** glDebugMessageCallback: records the callback address and user parameter. */
    public void setDebugCallback(long callbackAddress, long userParam) {
        this.debugCallbackFunction = callbackAddress;
        this.debugCallbackUserParam = userParam;
    }

    public void debugMessageControl(
        int source, int type, int severity, @Nullable int[] ids, boolean enabled) {
        if (source <= 0 || type <= 0 || severity <= 0) {
            GLError.raise(GLError.INVALID_ENUM);
            return;
        }
        synchronized (this.debugControls) {
            this.debugControls.add(new DebugControl(source, type, severity, ids, enabled));
            if (this.debugControls.size() > 64) {
                this.debugControls.remove(0);
            }
        }
    }

    public List<DebugControl> debugControls() {
        synchronized (this.debugControls) {
            return List.copyOf(this.debugControls);
        }
    }

    /** True when the control list would deliver this message class. */
    public boolean debugMessageEnabled(int source, int type, int id, int severity) {
        synchronized (this.debugControls) {
            boolean enabled = true;
            for (DebugControl control : this.debugControls) {
                if ((control.source() == 0x1100 || control.source() == source)
                    && (control.type() == 0x1100 || control.type() == type)
                    && (control.severity() == 0x1100 || control.severity() == severity)) {
                    if (control.ids().length == 0) {
                        enabled = control.enabled();
                    } else {
                        for (int candidate : control.ids()) {
                            if (candidate == id) {
                                enabled = control.enabled();
                                break;
                            }
                        }
                    }
                }
            }
            return enabled;
        }
    }

    /** glDebugMessageInsert: retains and logs the message if callback/output is on. */
    public void debugMessageInsert(
        int source, int type, int id, int severity, String message) {
        if (message == null) {
            message = "";
        }
        if (message.length() > 1024) {
            message = message.substring(0, 1024);
        }
        if (!this.debugMessageEnabled(source, type, id, severity)) {
            return;
        }
        synchronized (this.debugMessages) {
            if (this.debugMessages.size() >= MAX_DEBUG_MESSAGES) {
                this.debugMessages.remove(0);
            }
            this.debugMessages.add(new DebugMessage(source, type, id, severity, message));
        }
        if (this.debugOutputEnabled || this.debugCallbackFunction != 0L) {
            GlCompatLog.infoOnce(
                "debugmsg-" + id,
                "GL debug message id={} source=0x{} type=0x{} severity=0x{}: {}",
                id, Integer.toHexString(source), Integer.toHexString(type),
                Integer.toHexString(severity), message);
        }
    }

    public List<DebugMessage> debugMessages() {
        synchronized (this.debugMessages) {
            return List.copyOf(this.debugMessages);
        }
    }

    /** glObjectLabel / glLabelObjectEXT / glObjectPtrLabel. */
    public void labelObject(int identifier, int name, String label) {
        if (identifier <= 0) {
            GLError.raise(GLError.INVALID_ENUM);
            return;
        }
        if (name <= 0) {
            GLError.raise(GLError.INVALID_VALUE);
            return;
        }
        long key = ((long) identifier << 32) | (name & 0xFFFFFFFFL);
        if (label == null || label.isEmpty()) {
            this.objectLabels.remove(key);
            return;
        }
        String stored = label.length() > 1024 ? label.substring(0, 1024) : label;
        this.objectLabels.put(key, stored);
    }

    /** glGetObjectLabel / glGetObjectLabelEXT. */
    public String getObjectLabel(int identifier, int name) {
        if (identifier <= 0) {
            GLError.raise(GLError.INVALID_ENUM);
            return "";
        }
        if (name <= 0) {
            GLError.raise(GLError.INVALID_VALUE);
            return "";
        }
        long key = ((long) identifier << 32) | (name & 0xFFFFFFFFL);
        return this.objectLabels.getOrDefault(key, "");
    }

    public void labelObjectPtr(long pointer, String label) {
        if (pointer == 0L) {
            GLError.raise(GLError.INVALID_VALUE);
            return;
        }
        if (label == null || label.isEmpty()) {
            this.objectLabels.remove(pointer);
            return;
        }
        String stored = label.length() > 1024 ? label.substring(0, 1024) : label;
        this.objectLabels.put(pointer, stored);
    }

    public String getObjectPtrLabel(long pointer) {
        if (pointer == 0L) {
            GLError.raise(GLError.INVALID_VALUE);
            return "";
        }
        return this.objectLabels.getOrDefault(pointer, "");
    }

    /** glPushDebugGroup / glPushGroupMarkerEXT. */
    public void pushDebugGroup(int source, int id, String message) {
        if (source <= 0) {
            GLError.raise(GLError.INVALID_ENUM);
            return;
        }
        this.debugGroupStack.add(message == null ? "" : message);
    }

    public void popDebugGroup() {
        if (this.debugGroupStack.isEmpty()) {
            GLError.raise(GLError.STACK_UNDERFLOW);
            return;
        }
        this.debugGroupStack.remove(this.debugGroupStack.size() - 1);
    }

    public int debugGroupDepth() {
        return this.debugGroupStack.size();
    }
}
