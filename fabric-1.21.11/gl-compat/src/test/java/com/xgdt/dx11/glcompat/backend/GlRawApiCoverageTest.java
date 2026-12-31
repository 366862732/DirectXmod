package com.xgdt.dx11.glcompat.backend;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.xgdt.dx11.glcompat.shim.GLShims;
import com.xgdt.dx11.glcompat.backend.CompatBuffer;
import java.lang.reflect.Method;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.lwjgl.PointerBuffer;
import org.lwjgl.system.MemoryStack;

/**
 * Regression coverage for the raw GL 2.0/3.0 object API. These are the entry
 * points renderers and shader layers use directly (rather than through
 * Minecraft's GlStateManager), and they must stay on the typed shim path: a
 * generated
 * fallback returns zero/null and turns a shader build into an obscure link
 * failure instead of a working program.
 */
class GlRawApiCoverageTest {
    private static final int GL_VERTEX_SHADER = 0x8B31;
    private static final int GL_FRAGMENT_SHADER = 0x8B30;
    private static final int GL_COMPILE_STATUS = 0x8B81;
    private static final int GL_LINK_STATUS = 0x8B82;
    private static final int GL_COPY_READ_BUFFER = 0x8F36;
    private static final long GL_MAP_READ_BIT = 0x0001L;
    private static final long GL_MAP_WRITE_BIT = 0x0002L;

    private GlEmulation emulation;

    @BeforeEach
    void reset() {
        this.emulation = GlEmulation.get();
        this.emulation.resetForTest();
    }

    @Test
    void createProgramIsAnObjectNameInItsOwnNamespace() {
        int shader = GLShims.glCreateShader(GL_VERTEX_SHADER);
        int program = GLShims.glCreateProgram();

        assertTrue(shader > 0, "shader name must be non-zero");
        assertTrue(program > 0, "program name must be non-zero");
        assertTrue(GLShims.glIsShader(shader));
        assertTrue(GLShims.glIsProgram(program));

        // GL names are per-namespace: the first shader and the first program
        // may both be named 1, and deleting one must not disturb the other.
        GLShims.glDeleteShader(shader);
        assertFalse(GLShims.glIsShader(shader));
        assertTrue(GLShims.glIsProgram(program));
        GLShims.glDeleteProgram(program);
        assertFalse(GLShims.glIsProgram(program));
    }

    @Test
    void nativeShaderSourceStoresThePointerArray() {
        int shader = GLShims.glCreateShader(GL_VERTEX_SHADER);
        String source = "void main() { gl_Position = vec4(0.0); }";
        try (MemoryStack stack = MemoryStack.stackPush()) {
            PointerBuffer strings = stack.mallocPointer(1);
            strings.put(0, stack.UTF8(source, true));
            GLShims.nglShaderSource(shader, 1, strings.address0(), 0L);
        }

        assertEquals(source, this.emulation.shaderSourceFor(shader));
        assertEquals(source, GLShims.glGetShaderSource(shader));
        assertEquals(1, GLShims.glGetShaderi(shader, GL_COMPILE_STATUS));
    }

    @Test
    void nativeShaderSourceHonoursExplicitLengths() {
        int shader = GLShims.glCreateShader(GL_FRAGMENT_SHADER);
        // The supplied length must truncate the C string; ignoring it would
        // leave the trailing comment in place and change the shader key.
        String full = "void main() { } /* not part of the shader */";
        String source = "void main() { }";
        try (MemoryStack stack = MemoryStack.stackPush()) {
            PointerBuffer strings = stack.mallocPointer(1);
            strings.put(0, stack.UTF8(full, true));
            java.nio.IntBuffer lengths = stack.mallocInt(1);
            lengths.put(0, source.length());
            GLShims.nglShaderSource(
                shader, 1, strings.address0(), org.lwjgl.system.MemoryUtil.memAddress(lengths));
        }

        assertEquals(source, this.emulation.shaderSourceFor(shader));
    }

    @Test
    void attachedShaderPairReachesTheLinker() {
        int vertex = GLShims.glCreateShader(GL_VERTEX_SHADER);
        int fragment = GLShims.glCreateShader(GL_FRAGMENT_SHADER);
        GLShims.glShaderSource(vertex, "void main() { gl_Position = vec4(0.0); }");
        GLShims.glShaderSource(fragment, "void main() { }");

        int program = GLShims.glCreateProgram();
        GLShims.glAttachShader(program, vertex);
        GLShims.glAttachShader(program, fragment);
        GLShims.glBindAttribLocation(program, 3, "a_Position");
        GLShims.glBindFragDataLocation(program, 0, "fragColor");
        GLShims.glLinkProgram(program);

        CompatProgram compat = this.emulation.program(program);
        assertNotNull(compat);
        // No D3D11 device in unit tests, but the link must get far enough to
        // see both stages instead of failing for empty sources. Depending on
        // whether the backend classes are on this classpath, the failure is
        // reported as "device not active" or "backend unavailable".
        assertFalse(compat.linked);
        assertTrue(compat.infoLog.startsWith("link failed: D3D11"), compat.infoLog);
        assertEquals(0, GLShims.glGetProgrami(program, GL_LINK_STATUS));
        assertEquals(0, GLShims.glGetFragDataLocation(program, "fragColor"));
    }

    @Test
    void attachedShaderDeletedBeforeLinkStillReachesTheLinker() {
        int vertex = GLShims.glCreateShader(GL_VERTEX_SHADER);
        int fragment = GLShims.glCreateShader(GL_FRAGMENT_SHADER);
        GLShims.glShaderSource(vertex, "void main() { gl_Position = vec4(0.0); }");
        GLShims.glShaderSource(fragment, "void main() { }");

        int program = GLShims.glCreateProgram();
        GLShims.glAttachShader(program, vertex);
        GLShims.glAttachShader(program, fragment);
        // GL only flags an attached shader on delete; the shader stays alive
        // until it is detached or its program is deleted. Loaders rely on
        // this by deleting both stages before they link.
        GLShims.glDeleteShader(vertex);
        GLShims.glDeleteShader(fragment);
        GLShims.glLinkProgram(program);

        CompatProgram compat = this.emulation.program(program);
        assertNotNull(compat);
        assertTrue(compat.infoLog.startsWith("link failed: D3D11"), compat.infoLog);

        // Deleting the program releases the shaders flagged for deletion.
        GLShims.glDeleteProgram(program);
        assertFalse(GLShims.glIsShader(vertex));
        assertFalse(GLShims.glIsShader(fragment));
    }

    @Test
    void detachedShaderFlaggedForDeletionIsReleased() {
        int shader = GLShims.glCreateShader(GL_VERTEX_SHADER);
        int program = GLShims.glCreateProgram();
        GLShims.glAttachShader(program, shader);
        GLShims.glDeleteShader(shader);
        GLShims.glDetachShader(program, shader);

        assertFalse(GLShims.glIsShader(shader));
    }

    @Test
    void explicitAttributeBindingsOverrideDeclarationOrder() {
        CompatProgram program = new CompatProgram(1);
        program.requestedAttributeLocations.put("a_Color", 0);
        program.requestedAttributeLocations.put("a_Position", 3);

        GlEmulation.resolveAttributeLocations(program, List.of("a_Position", "a_Color", "a_TexCoord"));

        assertEquals(3, program.attributeLocations.get("a_Position"));
        assertEquals(0, program.attributeLocations.get("a_Color"));
        assertEquals(1, program.attributeLocations.get("a_TexCoord"));
        assertEquals("a_Color", program.attributeNamesByLocation.get(0));
        assertEquals("a_TexCoord", program.attributeNamesByLocation.get(1));
        assertEquals("a_Position", program.attributeNamesByLocation.get(3));
    }

    @Test
    void explicitShaderLayoutLocationsOverrideBindingsAndDeclarationOrder() {
        CompatProgram program = new CompatProgram(1);
        program.layoutAttributeLocations.put("aColor", 1);
        program.layoutAttributeLocations.put("aMaterial", 5);
        program.requestedAttributeLocations.put("aColor", 4);
        program.requestedAttributeLocations.put("aPosition", 2);

        GlEmulation.resolveAttributeLocations(program,
            List.of("aPosition", "aColor", "aMaterial", "aTranslateSubChunk"));

        assertEquals(1, program.attributeLocations.get("aColor"),
            "shader layout qualifier wins over glBindAttribLocation");
        assertEquals(5, program.attributeLocations.get("aMaterial"));
        assertEquals(2, program.attributeLocations.get("aPosition"));
        assertEquals(0, program.attributeLocations.get("aTranslateSubChunk"),
            "remaining attributes get the lowest unused location");
        assertEquals("aTranslateSubChunk", program.attributeNamesByLocation.get(0));
        assertEquals("aColor", program.attributeNamesByLocation.get(1));
        assertEquals("aPosition", program.attributeNamesByLocation.get(2));
        assertEquals("aMaterial", program.attributeNamesByLocation.get(5));
    }

    @Test
    void bufferTargetsOutsideTheVaoAreTrackedSeparately() {
        int buffer = this.emulation.genBuffer();
        GLShims.glBindBuffer(GL_COPY_READ_BUFFER, buffer);

        assertSame(this.emulation.buffer(buffer), this.emulation.boundBuffer(GL_COPY_READ_BUFFER));
        GLShims.glBindBuffer(GL_COPY_READ_BUFFER, 0);
        assertEquals(null, this.emulation.boundBuffer(GL_COPY_READ_BUFFER));
    }

    @Test
    void uniformBlocksResolveByDeclaredNameAndBindingPoint() {
        int program = GLShims.glCreateProgram();
        CompatProgram compat = this.emulation.program(program);
        compat.uniformBlockNames.add("ChunkData");

        int index = GLShims.glGetUniformBlockIndex(program, "ChunkData");
        assertEquals(0, index);
        assertEquals(-1, GLShims.glGetUniformBlockIndex(program, "MissingBlock"));

        GLShims.glUniformBlockBinding(program, index, 2);
        assertEquals(2, compat.uniformBlockBindings.get("ChunkData"));

        int buffer = this.emulation.genBuffer();
        CompatBuffer storage = this.emulation.buffer(buffer);
        storage.byteSize = 1024;
        GLShims.glBindBufferBase(GlEmulation.GL_UNIFORM_BUFFER, 2, buffer);
        assertSame(storage, this.emulation.uniformBuffer(2));

        // A zero buffer detaches the point. An out-of-range attachment is a GL
        // error and leaves the previous binding untouched; a valid sub-range
        // keeps the buffer attached.
        GLShims.glBindBufferBase(GlEmulation.GL_UNIFORM_BUFFER, 2, 0);
        assertEquals(null, this.emulation.uniformBuffer(2));
        GLShims.glBindBufferRange(GlEmulation.GL_UNIFORM_BUFFER, 2, buffer, 0, 1024);
        assertSame(storage, this.emulation.uniformBuffer(2));
        GLShims.glBindBufferRange(GlEmulation.GL_UNIFORM_BUFFER, 2, buffer, 512, 1024);
        assertSame(storage, this.emulation.uniformBuffer(2));
        GLShims.glBindBufferRange(GlEmulation.GL_UNIFORM_BUFFER, 2, buffer, 512, 512);
        assertSame(storage, this.emulation.uniformBuffer(2));
    }

    @Test
    void arrayDrawBuffersReachTheEmulation() {
        // MRT setup can go through GL32C.glDrawBuffers(int[]). That overload is
        // declared on GL20C, but the call-site rewrite is keyed by the owner
        // the caller compiled against; without a matching typed shim the call
        // silently took the no-op fallback.
        int framebuffer = GLShims.glGenFramebuffers();
        GLShims.glBindFramebuffer(GlEmulation.GL_DRAW_FRAMEBUFFER, framebuffer);

        GLShims.glDrawBuffers(new int[] {
            GlEmulation.GL_COLOR_ATTACHMENT0, GlEmulation.GL_NONE});
        CompatFramebuffer compat = this.emulation.framebuffer(framebuffer);
        assertEquals(GlEmulation.GL_COLOR_ATTACHMENT0, compat.drawBuffers[0]);
        assertEquals(GlEmulation.GL_NONE, compat.drawBuffers[1]);

        // Slot i names an attachment; it is not the same as attachment i.
        GLShims.glDrawBuffers(new int[] {
            GlEmulation.GL_COLOR_ATTACHMENT0 + 2, GlEmulation.GL_COLOR_ATTACHMENT0});
        assertEquals(2, compat.drawBufferAttachment(0));
        assertEquals(0, compat.drawBufferAttachment(1));

        GLShims.glBindFramebuffer(GlEmulation.GL_DRAW_FRAMEBUFFER, 0);
        GLShims.glDeleteFramebuffers(framebuffer);
    }

    @Test
    void bufferTextureAttachmentTracksFormatAndStore() {
        CompatBuffer buffer = GlTestSupport.seedBuffer(this.emulation, 64);
        int texture = GLShims.glGenTextures();
        GLShims.glBindTexture(GlEmulation.GL_TEXTURE_BUFFER, texture);
        GLShims.glTexBuffer(GlEmulation.GL_TEXTURE_BUFFER, GLFormatMap.GL_RGBA8UI, buffer.id);
        GLShims.glBindTexture(GlEmulation.GL_TEXTURE_BUFFER, 0);

        CompatTexture attached = this.emulation.texture(texture);
        assertTrue(attached.defined);
        assertEquals(GlEmulation.GL_TEXTURE_BUFFER, attached.textureTarget);
        assertEquals(buffer.id, attached.bufferId);
        assertEquals(GLFormatMap.NATIVE_RGBA8UI, attached.nativeFormat);
        assertEquals(16, attached.width);
        assertEquals(64L, attached.bufferSize);

        // A buffer texture has no standalone GpuTexture; the image-sampler
        // lookup must ignore it while the buffer-sampler lookup finds it.
        GLShims.glActiveTexture(0x84C0 + 3);
        GLShims.glBindTexture(GlEmulation.GL_TEXTURE_BUFFER, texture);
        assertNull(this.emulation.boundTextureForUnit(3, true));
        assertSame(attached, this.emulation.boundBufferTexture(3));
        GLShims.glBindTexture(GlEmulation.GL_TEXTURE_BUFFER, 0);

        GLShims.glDeleteBuffers(buffer.id);
        assertFalse(attached.defined);
        assertEquals(0, attached.bufferId);
        GLShims.glDeleteTextures(texture);
    }

    @Test
    void bufferTextureAttachmentAcceptsRgba32ui() {
        CompatBuffer buffer = GlTestSupport.seedBuffer(this.emulation, 64);
        int texture = GLShims.glGenTextures();
        GLShims.glBindTexture(GlEmulation.GL_TEXTURE_BUFFER, texture);
        GLShims.glTexBuffer(GlEmulation.GL_TEXTURE_BUFFER, GLFormatMap.GL_RGBA32UI, buffer.id);
        GLShims.glBindTexture(GlEmulation.GL_TEXTURE_BUFFER, 0);

        CompatTexture attached = this.emulation.texture(texture);
        assertTrue(attached.defined);
        assertEquals(GlEmulation.GL_TEXTURE_BUFFER, attached.textureTarget);
        assertEquals(buffer.id, attached.bufferId);
        assertEquals(GLFormatMap.NATIVE_RGBA32UI, attached.nativeFormat);
        assertEquals(4, attached.width, "64 bytes hold four RGBA32UI texels");
        assertEquals(64L, attached.bufferSize);

        GLShims.glDeleteBuffers(buffer.id);
        GLShims.glDeleteTextures(texture);
    }

    @Test
    void isFramebufferReflectsLiveNames() {
        int framebuffer = GLShims.glGenFramebuffers();
        assertTrue(GLShims.glIsFramebuffer(framebuffer));
        GLShims.glDeleteFramebuffers(framebuffer);
        assertFalse(GLShims.glIsFramebuffer(framebuffer));
        assertFalse(GLShims.glIsFramebuffer(0));
    }

    @Test
    void programUniformWritesWithoutChangingTheActiveProgram() {
        int program = GLShims.glCreateProgram();
        // Direct-state-access uniforms target the named program and must be
        // accepted while no program is current.
        GLShims.glProgramUniform1i(program, 42, 7);
        GLShims.glProgramUniform1f(program, 43, 2.5f);
        GLShims.glProgramUniformMatrix4fv(program, 44, false,
            new float[] {1, 0, 0, 0, 0, 1, 0, 0, 0, 0, 1, 0, 0, 0, 0, 1});
        GLShims.glDeleteProgram(program);
    }

    @Test
    void rawObjectApiEntryPointsAreTypedShims() throws Exception {
        Set<String> signatures = new HashSet<>();
        for (Method method : GLShims.class.getMethods()) {
            signatures.add(method.getName()
                + org.objectweb.asm.Type.getMethodDescriptor(method));
        }
        assertTrue(signatures.contains("glCreateProgram()I"));
        assertTrue(signatures.contains("nglShaderSource(IIJJ)V"));
        assertTrue(signatures.contains("glBindAttribLocation(IILjava/lang/CharSequence;)V"));
        assertTrue(signatures.contains("glBindAttribLocation(IILjava/nio/ByteBuffer;)V"));
        assertTrue(signatures.contains("nglBindAttribLocation(IIJ)V"));
        assertTrue(signatures.contains("glBindFragDataLocation(IILjava/lang/CharSequence;)V"));
        assertTrue(signatures.contains("glGetFragDataLocation(ILjava/lang/CharSequence;)I"));
        assertTrue(signatures.contains("glDetachShader(II)V"));
        assertTrue(signatures.contains("nglBufferSubData(IJJJ)V"));
        assertTrue(signatures.contains("glBufferStorage(IJI)V"));
        assertTrue(signatures.contains("glCopyBufferSubData(IIJJJ)V"));
        assertTrue(signatures.contains("glMapBufferRange(IJJI)Ljava/nio/ByteBuffer;"));
        assertTrue(signatures.contains("glFlushMappedBufferRange(IJJ)V"));
        assertTrue(signatures.contains("nglMultiDrawElementsBaseVertex(IJIJIJ)V"));
        assertTrue(signatures.contains("glBindBufferBase(III)V"));
        assertTrue(signatures.contains("glBindBufferRange(IIIJJ)V"));
        assertTrue(signatures.contains("glGetUniformBlockIndex(ILjava/lang/CharSequence;)I"));
        assertTrue(signatures.contains("glUniformBlockBinding(III)V"));
        assertTrue(signatures.contains("glPolygonOffset(FF)V"));
        assertTrue(signatures.contains("glLogicOp(I)V"));
        assertTrue(signatures.contains("glGetTexLevelParameteri(III)I"));
        assertTrue(signatures.contains("glIsFramebuffer(I)Z"));
        assertTrue(signatures.contains("glProgramUniform1i(III)V"));
        assertTrue(signatures.contains("glProgramUniformMatrix4fv(IIZLjava/nio/FloatBuffer;)V"));
        assertTrue(signatures.contains("glTexBuffer(III)V"));
        assertTrue(signatures.contains("glTexBufferRange(IIIJJ)V"));
        assertTrue(signatures.contains("glTextureBuffer(III)V"));
        assertTrue(signatures.contains("glTextureBufferRange(IIIJJ)V"));
    }
}
