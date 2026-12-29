package com.xgdt.dx11.dx11;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * fxc refuses to compile shaders whose constant loops are too large to
 * unroll.  Shader packs hit this with loops of 70, 180 or more iterations,
 * and a single stage can contain several of them.  The retry path adds
 * {@code [loop]} to every loop in the failing stage, so the shader compiles
 * as dynamic loops without needing one retry per loop.
 */
class HlslLoopControlTest {
    private static final String FRAGMENT = """
        void frag_main()
        {
            float4 sum = 0.0f.xxxx;
            for (int i = 0; i < 70; i++)
            {
                sum += 1.0f.xxxx;
            }
            while (sum.x > 0.0f)
            {
                sum.x -= 1.0f;
            }
        }
        """;

    private static final String VERTEX = """
        struct SPIRV_Cross_Output
        {
            float4 position : SV_Position;
        };

        SPIRV_Cross_Output main(float2 pos : POSITION)
        {
            SPIRV_Cross_Output output;
            output.position = float4(pos, 0.0f, 1.0f);
            return output;
        }
        """;

    @Test
    void annotatesEveryLoopInTheFailingStage() {
        String rewritten = HlslLoopControl.annotate(FRAGMENT, Set.of(4));

        assertTrue(rewritten.contains("    [loop] for (int i = 0; i < 70; i++)"), rewritten);
        assertTrue(rewritten.contains("    [loop] while (sum.x > 0.0f)"),
            "one retry must cover every loop fxc can reject: " + rewritten);
    }

    @Test
    void parsesThePixelShaderErrorLineFromFxc() {
        String message = """
            D3DCompile(ps_4_0) failed: 0x80004005 (E_FAIL) - C:\\game\\pipelines\\89\\1.ps(1098,25-138): warning X3571: pow(f, e) will not work for negative f
            C:\\game\\pipelines\\89\\1.ps(4,5-41): error X3511: unable to unroll loop, loop does not appear to terminate in a timely manner (70 iterations)
            D3DCompile(ps_4_1) failed: 0x80004005 (E_FAIL)
            """;

        HlslLoopControl.Rewrite rewrite =
            HlslLoopControl.forFailure(message, VERTEX, FRAGMENT);

        assertNotNull(rewrite);
        assertEquals(VERTEX, rewrite.vertexHlsl(), "pixel-shader line numbers must not touch the vertex shader");
        assertTrue(rewrite.fragmentHlsl().contains("[loop] for (int i = 0; i < 70; i++)"));
        assertTrue(rewrite.fragmentHlsl().contains("[loop] while (sum.x > 0.0f)"));
        assertEquals(2, rewrite.loopCount());
    }

    @Test
    void mapsVertexShaderErrorsToTheVertexStage() {
        String vertex = """
            void vert_main()
            {
                for (int i = 0; i < 180; i++)
                {
                    position.x += 0.0f;
                }
            }
            """;
        String message =
            "C:\\\\game\\\\pipelines\\\\91\\\\3.vs(3,5-45): error X3512: unable to unroll loop";

        HlslLoopControl.Rewrite rewrite =
            HlslLoopControl.forFailure(message, vertex, FRAGMENT);

        assertNotNull(rewrite);
        assertTrue(rewrite.vertexHlsl().contains("[loop] for (int i = 0; i < 180; i++)"));
        assertEquals(FRAGMENT, rewrite.fragmentHlsl());
    }

    @Test
    void fallsBackToEveryLoopWhenTheReportedLineIsNotAHeader() {
        String message =
            "C:\\\\game\\\\pipelines\\\\91\\\\3.ps(5,9-31): error X3511: unable to unroll loop";
        String rewritten = HlslLoopControl.annotate(FRAGMENT, Set.of(5));

        assertTrue(rewritten.contains("[loop] for (int i = 0; i < 70; i++)"), rewritten);
        assertTrue(rewritten.contains("[loop] while (sum.x > 0.0f)"), rewritten);
    }

    @Test
    void annotatesDoWhileOnlyAtItsHeader() {
        String hlsl = """
            void frag_main()
            {
                do
                {
                    sum.x -= 1.0f;
                } while (sum.x > 0.0f);
            }
            """;
        String rewritten = HlslLoopControl.annotate(hlsl, Set.of(3));

        assertTrue(rewritten.contains("    [loop] do"), rewritten);
        assertTrue(rewritten.contains("} while (sum.x > 0.0f);"),
            "the trailing while of a do-while is not a loop header: " + rewritten);
    }

    @Test
    void convertsExistingUnrollAttributes() {
        String hlsl = """
            void frag_main()
            {
                [unroll]
                for (int i = 0; i < 4; i++)
                {
                }
                [unroll(2)] while (sum.x > 0.0f)
                {
                    sum.x -= 1.0f;
                }
            }
            """;
        String rewritten = HlslLoopControl.annotate(hlsl, Set.of(4));

        assertFalse(rewritten.contains("[unroll"), rewritten);
        assertTrue(rewritten.contains("    [loop]\n    for (int i = 0; i < 4; i++)"), rewritten);
        assertTrue(rewritten.contains("    [loop] while (sum.x > 0.0f)"), rewritten);
    }

    @Test
    void forFailureConvertsExistingUnrollAttributes() {
        String hlsl = """
            void frag_main()
            {
                [unroll]
                for (int i = 0; i < 4; i++)
                {
                }
                [unroll(2)] while (sum.x > 0.0f)
                {
                    sum.x -= 1.0f;
                }
            }
            """;
        String message =
            "C:\\\\game\\\\pipelines\\\\89\\\\1.ps(4,5-45): error X3511: unable to unroll loop";

        HlslLoopControl.Rewrite rewrite =
            HlslLoopControl.forFailure(message, VERTEX, hlsl);

        assertNotNull(rewrite);
        assertFalse(rewrite.fragmentHlsl().contains("[unroll"), rewrite.fragmentHlsl());
        assertTrue(rewrite.fragmentHlsl().contains("[loop]"), rewrite.fragmentHlsl());
        assertEquals(2, rewrite.loopCount());
    }

    @Test
    void leavesLoopFreeStageAloneWhenRetrying() {
        String hlsl = """
            float4 frag_main() : SV_Target
            {
                return 1.0f.xxxx;
            }
            """;
        String message =
            "C:\\\\game\\\\pipelines\\\\89\\\\1.ps(3,5-45): error X3511: unable to unroll loop";
        assertNull(HlslLoopControl.forFailure(message, VERTEX, hlsl));
    }

    @Test
    void ignoresFailuresThatAreNotLoopUnrollErrors() {
        assertNull(HlslLoopControl.forFailure(
            "D3DCompile(ps_4_0) failed: syntax error", VERTEX, FRAGMENT));
        assertNull(HlslLoopControl.forFailure(null, VERTEX, FRAGMENT));
    }

    @Test
    void doesNotDuplicateAnExistingLoopAttribute() {
        String already = """
            void frag_main()
            {
                [loop] for (int i = 0; i < 70; i++)
                {
                }
            }
            """;
        assertEquals(already, HlslLoopControl.annotate(already, Set.of(3)));
        assertNull(HlslLoopControl.forFailure(
            "C:\\\\game\\\\1.ps(3,5-45): error X3511: unable to unroll loop",
            VERTEX, already));
    }
}
