// Compact SPIRV-Tools optimization for oversized shader stages.
//
// The performance pipeline inside shaderc runs the full -O recipe, including
// exhaustive entry-point inlining, which expands some shader-pack pixel stages
// to several times their source shape.  The compact pipeline runs every -O
// pass except that inlining step: resource names and entry-point semantics are
// preserved, the module keeps its call structure, and SPIRV-Cross emits HLSL
// that fxc can still compile in bounded time while receiving genuinely
// optimized SPIR-V (CSE, SSA, dead-code elimination, simplification, loop
// unrolling) instead of raw glslang output.
#pragma once

#include <cstddef>
#include <cstdint>
#include <string>
#include <vector>

namespace dx11mc {

// Runs the compact SPIRV-Tools pass pipeline for Vulkan 1.2 on a SPIR-V
// module given as 32-bit words.  On failure returns false and fills |error|;
// |optimized| is only valid on success.
bool optimizeSpirvCompact(const uint32_t* words, size_t wordCount,
                          std::vector<uint32_t>& optimized,
                          std::string& error);

}  // namespace dx11mc
