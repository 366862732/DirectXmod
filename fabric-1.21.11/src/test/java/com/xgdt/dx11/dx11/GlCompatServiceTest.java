package com.xgdt.dx11.dx11;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.mojang.blaze3d.pipeline.RenderPipeline;
import com.mojang.blaze3d.platform.DepthTestFunction;
import com.mojang.blaze3d.vertex.VertexFormat;
import com.mojang.blaze3d.vertex.VertexFormatElement;
import java.util.List;
import java.util.Map;
import net.minecraft.resources.Identifier;
import org.junit.jupiter.api.Test;

/**
 * The uniform-wrapping preprocessing of {@link GlCompatService}: default
 * uniforms move into the GlCompatUniforms std140 block (the Vulkan SPIR-V
 * target rejects non-block uniforms), samplers stay put, and vertex
 * attributes define the GL attribute indices.
 */
class GlCompatServiceTest {
    private static final String VERTEX = """
        #version 330
        in vec3 aPosition;
        in vec4 aColor;
        uniform mat4 uModelView;
        uniform mat4 uProj;
        uniform vec4 uTint;
        uniform float uScale;
        uniform vec3 uOffsets[3];
        out vec4 vColor;
        void main() {
            vec4 p = uProj * uModelView * vec4(aPosition * uScale + uOffsets[0].xyz, 1.0);
            gl_Position = p;
            vColor = aColor * uTint;
        }
        """;
    private static final String FRAGMENT = """
        #version 330
        in vec4 vColor;
        uniform sampler2D uTex;
        uniform vec4 uFog;
        out vec4 fragColor;
        void main() {
            fragColor = vColor * texture(uTex, vec2(0.5)) + uFog;
        }
        """;

    /**
     * A shader pack can inject {@code uniform isamplerBuffer CloudFaces;} and
     * declare it as a TEXEL_BUFFER with RED8I.  If the wrapper moves it into
     * the std140 block, glslang rejects the program ("member of block cannot
     * be or contain a sampler"), which aborts every shader pack with "The
     * shaderpack failed to load!".
     */
    @Test
    void everySamplerAndImageTypeStaysOutOfTheDefaultBlock() {
        String source = """
            #version 330
            uniform isamplerBuffer CloudFaces;
            uniform samplerBuffer rawFaces;
            uniform usampler2DArray tileIds;
            uniform samplerCubeArray probe;
            uniform imageBuffer imgOut;
            uniform iimage2D imgSigned;
            uniform uimage3D imgUnsigned;
            uniform atomic_uint counter;
            uniform float exposure;
            void main() {}
            """;
        GlCompatService.Wrapped wrapped = GlCompatService.wrapUniforms(source);

        assertTrue(wrapped.stripped().contains("uniform isamplerBuffer CloudFaces;"),
            "buffer samplers must stay global declarations");
        assertTrue(wrapped.stripped().contains("uniform samplerCubeArray probe;"));
        assertTrue(wrapped.stripped().contains("uniform imageBuffer imgOut;"));
        assertTrue(wrapped.stripped().contains("uniform atomic_uint counter;"));
        assertTrue(!wrapped.stripped().contains("uniform float exposure;"),
            "ordinary uniforms move into the generated block");
        assertTrue(wrapped.members().contains("float exposure;"));
        for (String member : wrapped.members()) {
            assertTrue(!member.contains("CloudFaces")
                    && !member.contains("rawFaces")
                    && !member.contains("tileIds")
                    && !member.contains("probe")
                    && !member.contains("imgOut")
                    && !member.contains("imgSigned")
                    && !member.contains("imgUnsigned")
                    && !member.contains("counter"),
                "opaque uniform leaked into the block: " + member);
        }
    }

    @Test
    void wrapUniformsExtractsDefaultsAndKeepsSamplers() {
        GlCompatService.Wrapped wrapped = GlCompatService.wrapUniforms(VERTEX);
        assertTrue(wrapped.members().contains("mat4 uModelView;"));
        assertTrue(wrapped.members().contains("vec3 uOffsets[3];"));
        assertTrue(wrapped.stripped().contains("in vec3 aPosition;"), "attributes stay");
        assertTrue(!wrapped.stripped().contains("uniform mat4 uModelView;"),
            "default uniforms are removed from the body");

        GlCompatService.Wrapped fragment = GlCompatService.wrapUniforms(FRAGMENT);
        assertTrue(fragment.members().contains("vec4 uFog;"));
        assertTrue(fragment.stripped().contains("uniform sampler2D uTex;"),
            "opaque samplers must not be moved into the block");
    }

    @Test
    void existingBlocksAndCommentsAreUntouched() {
        String withBlock = "#version 330\n"
            + "layout(std140) uniform Globals { vec4 FogColor; };\n"
            + "uniform float uTime;\n"
            + "void main() {}\n";
        GlCompatService.Wrapped wrapped = GlCompatService.wrapUniforms(withBlock);
        assertTrue(wrapped.members().contains("float uTime;"));
        assertTrue(wrapped.stripped().contains("uniform Globals { vec4 FogColor; };"),
            "explicit blocks stay in place");
    }

    @Test
    void explicitUniformBlocksAreDiscoveredInBothStages() {
        String vertex = "#version 330\n"
            + "layout(std140) uniform ChunkData { ivec4 fades[64]; };\n"
            + "void main() {}\n";
        String fragment = "#version 330\n"
            + "uniform Globals { vec4 FogColor; };\n"
            + "uniform ChunkData { ivec4 fades[64]; };\n"
            + "void main() {}\n";
        assertEquals(List.of("ChunkData", "Globals"),
            GlCompatService.parseUniformBlocks(vertex, fragment));

        String samplersOnly = "#version 330\nuniform sampler2D uTex;\nvoid main() {}\n";
        assertTrue(GlCompatService.parseUniformBlocks(samplersOnly).isEmpty(),
            "sampler declarations are not uniform blocks");
    }

    @Test
    void sharedUniformsAcrossStagesAreDeclaredOnce() {
        GlCompatService.Wrapped vertex = GlCompatService.wrapUniforms(VERTEX);
        GlCompatService.Wrapped fragment = GlCompatService.wrapUniforms("""
            #version 330
            uniform mat4 uModelView;
            uniform mat4 uProj;
            uniform vec4 uFog;
            void main() { gl_FragColor = uFog; }
            """);
        String merged = GlCompatService.mergeUniformMembers(vertex, fragment);
        // Shared uniforms appear once; stage-only uniforms from both sides stay.
        assertEquals(1, countOccurrences(merged, " uModelView;"));
        assertEquals(1, countOccurrences(merged, " uProj;"));
        assertTrue(merged.contains("vec4 uFog;"));
        assertTrue(merged.contains("vec4 uTint;"));
    }

    @Test
    void initializersPrecisionAndMultipleDeclaratorsAreWrapped() {
        String source = """
            #version 330
            uniform bool heavyFog = false;
            uniform bool isElytraFlying = false;
            uniform highp float cloudHeight = 192.0;
            uniform lowp vec3 tint = vec3(1.0, 0.5, 0.25), glow[2];
            uniform mediump float inSulfurCaves = 0.0;
            void main() { gl_Position = vec4(float(heavyFog) + cloudHeight + tint.x + glow[0].x + inSulfurCaves); }
            """;
        GlCompatService.Wrapped wrapped = GlCompatService.wrapUniforms(source);

        assertTrue(!wrapped.stripped().contains("heavyFog = false"),
            "an initializer cannot stay on a block member");
        assertTrue(wrapped.stripped().contains("void main()"), "the body stays");
        assertTrue(wrapped.members().contains("bool heavyFog;"));
        assertTrue(wrapped.members().contains("bool isElytraFlying;"));
        assertTrue(wrapped.members().contains("float cloudHeight;"),
            "precision qualifiers are not block-member syntax");
        assertTrue(wrapped.members().contains("vec3 tint;"),
            "an initializer with commas must not split the declarator list");
        assertTrue(wrapped.members().contains("vec3 glow[2];"),
            "declarators after the first stay the same type");
        assertTrue(wrapped.members().contains("float inSulfurCaves;"));

        // Literal initializers survive as block defaults.
        assertEquals(0, intDefault(wrapped, "heavyFog"));
        assertEquals(192.0f, floatDefault(wrapped, "cloudHeight"), 0.0f);
        assertEquals(0.0f, floatDefault(wrapped, "inSulfurCaves"), 0.0f);
    }

    @Test
    void scannerKeepsOpaqueBlocksAndCommentedDeclarations() {
        String source = """
            #version 330
            // uniform float commentedOut = 1.0;
            /* uniform float alsoCommented = 2.0; */
            uniform sampler2D uTex;
            uniform highp sampler2D uTex2[2];
            layout(std140) uniform Globals { vec4 fog; };
            uniform float /* inline */ uTime = 0.5;
            void main() { gl_FragColor = texture2D(uTex, vec2(0.0)) * uTime + fog; }
            """;
        GlCompatService.Wrapped wrapped = GlCompatService.wrapUniforms(source);

        assertTrue(wrapped.stripped().contains("uniform sampler2D uTex;"),
            "samplers keep their GL declaration");
        assertTrue(wrapped.stripped().contains("uniform highp sampler2D uTex2[2];"));
        assertTrue(wrapped.stripped().contains("// uniform float commentedOut = 1.0;"),
            "a commented-out declaration is not code");
        assertTrue(wrapped.stripped().contains("uniform Globals { vec4 fog; };"),
            "explicit blocks keep their layout");
        assertTrue(!wrapped.stripped().contains("uniform float /* inline */ uTime"),
            "a declaration with an inline comment is still a default uniform");
        assertTrue(wrapped.members().contains("float uTime;"));
        assertEquals(0.5f, floatDefault(wrapped, "uTime"), 0.0f);
    }

    @Test
    void declarationsSharingALineAreScannedIndividually() {
        String source = "#version 330\nuniform float a; uniform int b = 3; void main() {}\n";
        GlCompatService.Wrapped wrapped = GlCompatService.wrapUniforms(source);
        assertTrue(wrapped.members().contains("float a;"));
        assertTrue(wrapped.members().contains("int b;"));
        assertEquals(3, intDefault(wrapped, "b"));
        assertTrue(wrapped.stripped().contains("void main()"));
    }

    private static float floatDefault(GlCompatService.Wrapped wrapped, String name) {
        for (GlCompatService.UniformDefault value : wrapped.defaults()) {
            if (value.name().equals(name)) {
                return java.nio.ByteBuffer.wrap(value.bytes())
                    .order(java.nio.ByteOrder.LITTLE_ENDIAN)
                    .getFloat();
            }
        }
        return Float.NaN;
    }

    private static int intDefault(GlCompatService.Wrapped wrapped, String name) {
        for (GlCompatService.UniformDefault value : wrapped.defaults()) {
            if (value.name().equals(name)) {
                return java.nio.ByteBuffer.wrap(value.bytes())
                    .order(java.nio.ByteOrder.LITTLE_ENDIAN)
                    .getInt();
            }
        }
        return Integer.MIN_VALUE;
    }

    private static int countOccurrences(String text, String needle) {
        int count = 0;
        for (int i = text.indexOf(needle); i >= 0; i = text.indexOf(needle, i + 1)) {
            ++count;
        }
        return count;
    }

    @Test
    void injectedBlockSitsAfterVersionLine() {
        GlCompatService.Wrapped wrapped = GlCompatService.wrapUniforms(VERTEX);
        String injected = GlCompatService.injectBlock(wrapped.stripped(),
            String.join("\n", wrapped.members()));
        int versionEnd = injected.indexOf('\n');
        int blockStart = injected.indexOf("layout(std140) uniform GlCompatUniforms");
        assertTrue(blockStart > 0, "block must be present");
        assertTrue(versionEnd < blockStart, "block must come after #version");
        assertTrue(injected.contains("mat4 uModelView;"));
    }

    @Test
    void attributesParseInDeclarationOrder() {
        List<String> attributes = GlCompatService.parseAttributes(VERTEX);
        assertEquals(List.of("aPosition", "aColor"), attributes);
    }

    @Test
    void legacyAttributeKeywordIsRecognized() {
        String legacy = "#version 120\nattribute vec3 position;\nvarying vec2 uv;\n"
            + "void main() { gl_Position = vec4(position, 1.0); }";
        assertEquals(List.of("position"), GlCompatService.parseAttributes(legacy));
    }

    @Test
    void layoutQualifiedAttributesParseAndKeepExplicitLocations() {
        String source = """
            #version 330 core
            layout (location = 1) in vec4 aColor;
            layout(location = 2) in vec3 aScale;
            layout (location = 3) in ivec3 aTranslateChunk;
            layout (location = 4) in vec3 aTranslateSubChunk;
            layout (location = 5) in int aMaterial;
            in vec3 vPosition;
            void main() {
                gl_Position = vec4(vPosition, 1.0);
            }
            """;
        assertEquals(
            List.of("aColor", "aScale", "aTranslateChunk", "aTranslateSubChunk",
                "aMaterial", "vPosition"),
            GlCompatService.parseAttributes(source));
        Map<String, Integer> locations =
            GlCompatService.parseAttributeLayoutLocations(source);
        assertEquals(5, locations.size());
        assertEquals(1, locations.get("aColor"));
        assertEquals(2, locations.get("aScale"));
        assertEquals(3, locations.get("aTranslateChunk"));
        assertEquals(4, locations.get("aTranslateSubChunk"));
        assertEquals(5, locations.get("aMaterial"));
        assertTrue(!locations.containsKey("vPosition"));
    }

    @Test
    void compatDxgiFormatMatchesPackedIntegerAttributes() {
        // A packed 20-byte chunk vertex: uvec2 position @0, normalized
        // ubyte4 colour @8, uvec2 ushort texture @12, ubyte4 integer light @16.
        assertEquals(17, GlCompatService.compatDxgiFormat(
            VertexFormatElement.Type.UINT, 2, false, true), "uvec2 position");
        assertEquals(28, GlCompatService.compatDxgiFormat(
            VertexFormatElement.Type.UBYTE, 4, true, false), "normalized colour");
        assertEquals(36, GlCompatService.compatDxgiFormat(
            VertexFormatElement.Type.USHORT, 2, false, true), "uvec2 texture");
        assertEquals(30, GlCompatService.compatDxgiFormat(
            VertexFormatElement.Type.UBYTE, 4, false, true), "integer ubyte4 light");
        assertEquals(31, GlCompatService.compatDxgiFormat(
            VertexFormatElement.Type.BYTE, 3, true, false), "normalized byte3 normal");
        assertEquals(35, GlCompatService.compatDxgiFormat(
            VertexFormatElement.Type.USHORT, 2, true, false), "normalized ushort2");
        assertEquals(11, GlCompatService.compatDxgiFormat(
            VertexFormatElement.Type.USHORT, 4, true, false), "normalized ushort4");
        assertEquals(13, GlCompatService.compatDxgiFormat(
            VertexFormatElement.Type.SHORT, 4, true, false), "normalized short4");
        assertEquals(3, GlCompatService.compatDxgiFormat(
            VertexFormatElement.Type.UINT, 4, false, true), "uvec4");
        assertEquals(4, GlCompatService.compatDxgiFormat(
            VertexFormatElement.Type.INT, 4, false, true), "ivec4");
    }

    @Test
    void unnormalizedFloatAttributesKeepTheirRawIntegerValue() {
        // glVertexAttribPointer converts these to float without normalizing;
        // feeding the UNORM/SNORM format would turn 1234 into 0.0188.
        assertEquals(36, GlCompatService.compatDxgiFormat(
            VertexFormatElement.Type.USHORT, 2, false, false), "mc_midTexCoord");
        assertEquals(32, GlCompatService.compatDxgiFormat(
            VertexFormatElement.Type.BYTE, 3, false, false), "at_midBlock");
        assertEquals(30, GlCompatService.compatDxgiFormat(
            VertexFormatElement.Type.UBYTE, 4, false, false), "un-normalized ubyte4");
        assertEquals(17, GlCompatService.compatDxgiFormat(
            VertexFormatElement.Type.UINT, 2, false, false), "un-normalized uvec2");
        assertEquals(4, GlCompatService.compatDxgiFormat(
            VertexFormatElement.Type.INT, 4, false, false), "un-normalized ivec4");
        // An explicitly normalized pointer keeps the UNORM conversion.
        assertEquals(28, GlCompatService.compatDxgiFormat(
            VertexFormatElement.Type.UBYTE, 4, true, false), "normalized colour");
    }

    @Test
    void perTargetBlendStateIsRegisteredForTheNativePipeline() {
        Identifier vertexId = Identifier.fromNamespaceAndPath(
            "gl4dx11-glcompat", "programs/8/vsh");
        Identifier fragmentId = Identifier.fromNamespaceAndPath(
            "gl4dx11-glcompat", "programs/8/fsh");
        GlCompatService.GlProgramHandle handle = new GlCompatService.GlProgramHandle(
            8, vertexId, fragmentId,
            List.of("aPosition"), Map.of(), Map.of(), List.of(), List.of(), List.of());
        VertexFormat format = VertexFormat.builder()
            .add("aPosition", VertexFormatElement.POSITION)
            .build();
        List<GlCompatService.CompatBlendTarget> targets = List.of(
            new GlCompatService.CompatBlendTarget(
                true,
                new com.mojang.blaze3d.pipeline.BlendFunction(
                    com.mojang.blaze3d.platform.SourceFactor.SRC_ALPHA,
                    com.mojang.blaze3d.platform.DestFactor.ONE_MINUS_SRC_ALPHA,
                    com.mojang.blaze3d.platform.SourceFactor.ONE,
                    com.mojang.blaze3d.platform.DestFactor.ZERO),
                0x8006, 0x8006, 0xF),
            new GlCompatService.CompatBlendTarget(false, null, 0x800A, 0x800B, 0x1));

        RenderPipeline pipeline = GlCompatService.buildPipeline(
            handle, format,
            List.of(new GlCompatService.CompatVertexInput("aPosition", 6, 0)), 12,
            VertexFormat.Mode.TRIANGLES,
            DepthTestFunction.NO_DEPTH_TEST, false, null, targets, false, true, true, false,
            0.0f, 0.0f, false, null);

        assertEquals(targets, GlCompatService.blendTargets(pipeline),
            "the native pipeline compiler must see the exact per-target state");
        assertTrue(pipeline.getBlendFunction().isPresent(),
            "one enabled target is still reported as blended pipeline metadata");
    }

    @Test
    void syntheticPipelineAndShaderIdsKeepTheCompatNamespace() {
        Identifier vertexId = Identifier.fromNamespaceAndPath(
            "gl4dx11-glcompat", "programs/7/vsh");
        Identifier fragmentId = Identifier.fromNamespaceAndPath(
            "gl4dx11-glcompat", "programs/7/fsh");
        GlCompatService.GlProgramHandle handle = new GlCompatService.GlProgramHandle(
            7, vertexId, fragmentId,
            List.of("aPosition"), Map.of("uModelView", 0), Map.of("uFog", 0),
            List.of("uTex"), List.of(), List.of());
        VertexFormat format = VertexFormat.builder()
            .add("aPosition", VertexFormatElement.POSITION)
            .build();

        RenderPipeline pipeline = GlCompatService.buildPipeline(
            handle, format,
            List.of(new GlCompatService.CompatVertexInput("aPosition", 6, 0)), 12,
            VertexFormat.Mode.TRIANGLES,
            DepthTestFunction.NO_DEPTH_TEST, false, null, false, true, true, false,
            0.0f, 0.0f, false);

        assertEquals("gl4dx11-glcompat", pipeline.getLocation().getNamespace(),
            "the compat namespace must not be swallowed by minecraft:");
        assertTrue(pipeline.getLocation().getPath().startsWith("pipelines/7/"));
        assertEquals(vertexId, pipeline.getVertexShader());
        assertEquals(fragmentId, pipeline.getFragmentShader());
    }

    /**
     * Vanilla pipelines are precompiled by {@code GameRenderer.preloadPrograms}
     * before any compat program exists, so no plan is registered for them.
     * The compiler reads the plan during that precompile; a null return used
     * to crash startup with a NullPointerException in
     * {@code Dx11ShaderCompiler.addToBindGroup}.
     */
    @Test
    void pipelinesWithoutAGroupingPlanReturnAnEmptyPlanNotNull() {
        RenderPipeline pipeline = RenderPipeline.builder()
            .withLocation(Identifier.fromNamespaceAndPath(
                "minecraft", "pipelines/gui_textured_no_plan_test"))
            .withVertexShader(Identifier.fromNamespaceAndPath("minecraft", "core/gui"))
            .withFragmentShader(Identifier.fromNamespaceAndPath("minecraft", "core/gui"))
            .withVertexFormat(
                VertexFormat.builder().add("Position", VertexFormatElement.POSITION).build(),
                VertexFormat.Mode.QUADS)
            .build();

        Map<String, Integer> plan = GlCompatService.samplerPlan(pipeline);
        assertTrue(plan != null, "the shader compiler must never see a null plan");
        assertTrue(plan.isEmpty(), "no plan means the direct 1:1 sampler mapping");
    }

    @Test
    void samplerRegistersGroupEqualStatesWhenTheProgramExceedsTheD3d11Limit() {
        java.util.List<String> names = new java.util.ArrayList<>();
        java.util.List<String> signatures = new java.util.ArrayList<>();
        for (int i = 0; i < 24; ++i) {
            names.add("sampler" + i);
            signatures.add(i < 3 ? "nearest" : "linear");
        }

        java.util.Map<String, Integer> slots =
            GlCompatService.groupSamplerSlots(names, signatures);

        assertEquals(slots.get("sampler0"), slots.get("sampler1"));
        assertEquals(slots.get("sampler0"), slots.get("sampler2"));
        assertEquals(slots.get("sampler3"), slots.get("sampler23"));
        assertEquals(2, new java.util.HashSet<>(slots.values()).size(),
            "24 samplers with two states need two registers");
        assertEquals(24, slots.size(), "every declared sampler gets a register");
    }

    @Test
    void programsWithinTheRegisterLimitKeepTheirDirectSlots() {
        assertEquals(null, GlCompatService.groupSamplerSlots(
            List.of("a", "b"), List.of("x", "y")));
        assertEquals(null, GlCompatService.groupSamplerSlots(
            java.util.Collections.nCopies(16, "a"), java.util.Collections.nCopies(16, "x")));
    }

    @Test
    void worldProbeSummaryIsSafeWithoutAClient() {
        String summary = GlCompatService.worldProbeSummary();
        assertTrue(summary.startsWith("world probe: "), summary);
    }

    @Test
    void moreThanSixteenDistinctStatesDegradeToTheFirstRegister() {
        java.util.List<String> names = new java.util.ArrayList<>();
        java.util.List<String> signatures = new java.util.ArrayList<>();
        for (int i = 0; i < 18; ++i) {
            names.add("sampler" + i);
            signatures.add("state" + i);
        }

        java.util.Map<String, Integer> slots =
            GlCompatService.groupSamplerSlots(names, signatures);

        assertEquals(0, slots.get("sampler16"));
        assertEquals(0, slots.get("sampler17"));
        assertEquals(GlCompatService.MAX_SAMPLER_SLOTS - 1, slots.get("sampler15"));
    }
}
