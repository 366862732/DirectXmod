package com.xgdt.dx11.dx11;

import com.xgdt.dx11.dx11.GlCompatService.ActiveAttributeInfo;
import com.xgdt.dx11.dx11.GlCompatService.ActiveUniformInfo;
import com.xgdt.dx11.dx11.GlCompatService.GlProgramHandle;
import com.xgdt.dx11.dx11.GlCompatService.UniformBlockInfo;
import java.util.List;
import java.util.Map;

/**
 * Test-only factory exposing {@link GlProgramHandle}'s package-private
 * constructor so the gl-compat tests can seed reflected program metadata
 * without a native D3D11 device.
 */
public final class ProgramHandleFixture {
    private ProgramHandleFixture() {
    }

    public static GlProgramHandle create(
        int id,
        List<String> attributes,
        Map<String, Integer> vertexUniforms,
        Map<String, Integer> fragmentUniforms,
        List<String> samplerNames,
        List<String> uniformBlockNames,
        List<ActiveUniformInfo> activeUniforms,
        List<ActiveAttributeInfo> activeAttributes,
        List<UniformBlockInfo> uniformBlocks) {
        return new GlProgramHandle(
            id, null, null, attributes, vertexUniforms, fragmentUniforms,
            samplerNames, uniformBlockNames, List.of(),
            activeUniforms, activeAttributes, uniformBlocks);
    }
}
