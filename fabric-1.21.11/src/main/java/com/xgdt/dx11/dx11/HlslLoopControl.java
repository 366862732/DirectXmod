package com.xgdt.dx11.dx11;

import java.util.LinkedHashSet;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import net.fabricmc.api.EnvType;
import net.fabricmc.api.Environment;
import org.jspecify.annotations.Nullable;

/**
 * Rewrites HLSL loops that fxc refused to unroll.
 *
 * <p>SM4 compilation aggressively unrolls loops whose iteration count is a
 * compile-time constant.  Shader packs contain loops with 70 or more
 * iterations (volumetric clouds, bloom, ray marches), and unrolling those
 * exceeds the compiler's code-size limit:</p>
 *
 * <pre>
 * error X3511: unable to unroll loop, loop does not appear to terminate in a
 * timely manner (70 iterations) or unrolled loop is too large, use the
 * [unroll(n)] attribute to force an exact higher number
 * </pre>
 *
 * <p>fxc aborts the shader instead of falling back to a dynamic loop.  The
 * {@code [loop]} attribute requests exactly that fallback.  The code-size
 * budget is shared by the whole stage, so after one loop is forced fxc can
 * still name the next one; a single shader stage may contain more such loops
 * than a fixed number of retries can reach.  The first X351x
 * failure therefore annotates every loop in the failing stage, and existing
 * {@code [unroll]} hints are converted as well.  Stages the compile budget
 * demoted to the compact or raw pipeline are annotated before the first
 * compile attempt instead: those are already known to be too large for fxc to
 * optimize cheaply, and spending the unroll failure first doubles the compile
 * time.  Ordinary performance stages keep fxc's normal unrolling until an
 * actual X351x failure.</p>
 */
@Environment(EnvType.CLIENT)
final class HlslLoopControl {
    /** fxc reports these when a loop cannot be unrolled. */
    private static final Pattern UNROLL_ERROR = Pattern.compile("error X351\\d");
    /** Error locations look like {@code ...\pipelines\89\1.ps(881,5-41):}. */
    private static final Pattern STAGE_LOCATION = Pattern.compile("\\.(ps|vs)\\((\\d+),");
    /** A loop header emitted by SPIRV-Cross, indented but otherwise complete. */
    private static final Pattern LOOP_HEADER = Pattern.compile("^([ \\t]*)(for|while)\\s*\\(");
    /** SPIRV-Cross can also emit a do-while; its trailing while is left alone. */
    private static final Pattern DO_HEADER = Pattern.compile("^([ \\t]*)do\\b");
    /** SPIRV-Cross may pin a small loop with {@code [unroll]} or {@code [unroll(n)]}. */
    private static final Pattern UNROLL_ATTRIBUTE =
        Pattern.compile("\\[unroll(?:\\([^)]*\\))?\\]");

    private HlslLoopControl() {
    }

    /**
     * Builds rewritten shader sources when {@code message} is an fxc
     * loop-unroll failure.
     *
     * @return the rewritten sources, or {@code null} when the failure is not
     *         a loop-unroll error or no loop could be annotated
     */
    static @Nullable Rewrite forFailure(
        @Nullable String message, String vertexHlsl, String fragmentHlsl) {
        if (message == null || !message.contains("unable to unroll loop")) {
            return null;
        }
        Set<Integer> vertexLines = new LinkedHashSet<>();
        Set<Integer> fragmentLines = new LinkedHashSet<>();
        for (String line : message.split("\\R")) {
            if (!UNROLL_ERROR.matcher(line).find()) {
                continue;
            }
            Matcher location = STAGE_LOCATION.matcher(line);
            while (location.find()) {
                int lineNumber = Integer.parseInt(location.group(2));
                if ("vs".equals(location.group(1))) {
                    vertexLines.add(lineNumber);
                } else {
                    fragmentLines.add(lineNumber);
                }
            }
        }
        String rewrittenVertex = annotate(vertexHlsl, vertexLines);
        String rewrittenFragment = annotate(fragmentHlsl, fragmentLines);
        if (rewrittenVertex.equals(vertexHlsl) && rewrittenFragment.equals(fragmentHlsl)) {
            return null;
        }
        int loops = insertedLoops(vertexHlsl, rewrittenVertex)
            + insertedLoops(fragmentHlsl, rewrittenFragment);
        if (loops == 0) {
            return null;
        }
        return new Rewrite(rewrittenVertex, rewrittenFragment, loops);
    }

    /**
     * Adds {@code [loop]} to every loop in the failing stage and converts
     * existing {@code [unroll]} hints.  The reported line numbers only select
     * the stage: fxc unrolls the whole stage against one code-size budget, so
     * fixing one loop at a time can need more retries than the compile path
     * allows.
     */
    static String annotate(String hlsl, Set<Integer> reportedLines) {
        if (reportedLines.isEmpty()) {
            return hlsl;
        }
        return rewrite(hlsl);
    }

    /**
     * Annotates every loop in a stage without waiting for an fxc failure.
     * Used for stages the compile budget already demoted to compact or raw
     * HLSL.
     */
    static String annotateAll(String hlsl) {
        return rewrite(hlsl);
    }

    /** Number of {@code [loop]} attributes in a stage. */
    static int countLoops(String hlsl) {
        return count(hlsl, "[loop]");
    }

    private static String rewrite(String hlsl) {
        String[] lines = hlsl.split("\n", -1);
        boolean changed = false;
        for (int i = 0; i < lines.length; ++i) {
            String replaced = replaceUnrollAttributes(lines[i]);
            if (!replaced.equals(lines[i])) {
                lines[i] = replaced;
                changed = true;
            }
        }
        for (int i = 0; i < lines.length; ++i) {
            int indent = loopHeaderIndent(lines[i]);
            if (indent < 0 || hasLoopAttribute(lines[i])) {
                continue;
            }
            if (precedingLineHasLoopAttribute(lines, i)) {
                continue;
            }
            lines[i] = lines[i].substring(0, indent) + "[loop] "
                + lines[i].substring(indent);
            changed = true;
        }
        return changed ? String.join("\n", lines) : hlsl;
    }

    /** Indentation width of a loop header, or -1 when the line is not one. */
    private static int loopHeaderIndent(String line) {
        Matcher header = LOOP_HEADER.matcher(line);
        if (header.find()) {
            return header.group(1).length();
        }
        Matcher doHeader = DO_HEADER.matcher(line);
        return doHeader.find() ? doHeader.group(1).length() : -1;
    }

    /** Rewrites loop-control attributes without touching a trailing comment. */
    private static String replaceUnrollAttributes(String line) {
        int comment = line.indexOf("//");
        String code = comment < 0 ? line : line.substring(0, comment);
        if (!UNROLL_ATTRIBUTE.matcher(code).find()) {
            return line;
        }
        String replaced = UNROLL_ATTRIBUTE.matcher(code).replaceAll("[loop]");
        return comment < 0 ? replaced : replaced + line.substring(comment);
    }

    /** True when an attribute directly above the header also applies to it. */
    private static boolean precedingLineHasLoopAttribute(String[] lines, int headerLine) {
        for (int i = headerLine - 1; i >= 0; --i) {
            String trimmed = lines[i].stripLeading();
            if (!trimmed.startsWith("[")) {
                return false;
            }
            if (hasLoopAttribute(trimmed)) {
                return true;
            }
        }
        return false;
    }

    /** True when the line already carries a loop-control attribute. */
    private static boolean hasLoopAttribute(String line) {
        return line.contains("[loop]") || line.contains("[unroll");
    }

    /** Counts how many {@code [loop]} attributes the rewrite added. */
    private static int insertedLoops(String before, String after) {
        return count(after, "[loop]") - count(before, "[loop]");
    }

    private static int count(String text, String needle) {
        int total = 0;
        int index = 0;
        while ((index = text.indexOf(needle, index)) >= 0) {
            ++total;
            index += needle.length();
        }
        return total;
    }

    /** Both shader stages with the loop-control attributes applied. */
    record Rewrite(String vertexHlsl, String fragmentHlsl, int loopCount) {
    }
}
