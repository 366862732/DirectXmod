#include "dx11_spirv_opt.h"

#include "spirv-tools/libspirv.hpp"
#include "spirv-tools/optimizer.hpp"

#include <utility>

namespace dx11mc {
namespace {

// Exact SPIRV-Tools v2026.5 -O recipe with inline-entry-points-exhaustive
// removed.  The order matters: passes are registered and run in this order.
constexpr const char* kCompactPasses[] = {
    "--wrap-opkill",
    "--eliminate-dead-branches",
    "--merge-return",
    "--eliminate-dead-functions",
    "--eliminate-dead-code-aggressive",
    "--private-to-local",
    "--eliminate-local-single-block",
    "--eliminate-local-single-store",
    "--eliminate-dead-code-aggressive",
    "--scalar-replacement=0",
    "--convert-local-access-chains",
    "--eliminate-local-single-block",
    "--eliminate-local-single-store",
    "--eliminate-dead-code-aggressive",
    "--ssa-rewrite",
    "--eliminate-dead-code-aggressive",
    "--ccp",
    "--eliminate-dead-code-aggressive",
    "--loop-unroll",
    "--eliminate-dead-branches",
    "--redundancy-elimination",
    "--combine-access-chains",
    "--simplify-instructions",
    "--scalar-replacement=0",
    "--convert-local-access-chains",
    "--eliminate-local-single-block",
    "--eliminate-local-single-store",
    "--eliminate-dead-code-aggressive",
    "--ssa-rewrite",
    "--eliminate-dead-code-aggressive",
    "--vector-dce",
    "--eliminate-dead-inserts",
    "--eliminate-dead-branches",
    "--simplify-instructions",
    "--if-conversion",
    "--copy-propagate-arrays",
    "--reduce-load-size",
    "--eliminate-dead-code-aggressive",
    "--merge-blocks",
    "--redundancy-elimination",
    "--eliminate-dead-branches",
    "--merge-blocks",
    "--simplify-instructions",
};

}  // namespace

bool optimizeSpirvCompact(const uint32_t* words, size_t wordCount,
                          std::vector<uint32_t>& optimized,
                          std::string& error) {
    if (!words || wordCount == 0) {
        error = "empty SPIR-V module";
        return false;
    }
    spvtools::Optimizer optimizer(SPV_ENV_VULKAN_1_2);
    std::string messages;
    optimizer.SetMessageConsumer(
        [&messages](spv_message_level_t, const char*,
                    const spv_position_t& position, const char* message) {
            if (!messages.empty()) {
                messages += "; ";
            }
            messages += "[" + std::to_string(position.index) + "] " +
                        (message ? message : "SPIRV-Tools error");
        });
    for (const char* pass : kCompactPasses) {
        if (!optimizer.RegisterPassFromFlag(pass)) {
            error = std::string("SPIRV-Tools rejected compact pass ") + pass;
            return false;
        }
    }
    optimized.clear();
    if (!optimizer.Run(words, wordCount, &optimized)) {
        error = "SPIRV-Tools compact pipeline rejected the module";
        if (!messages.empty()) {
            error += ": " + messages;
        }
        return false;
    }
    if (optimized.empty()) {
        error = "SPIRV-Tools compact pipeline returned an empty module";
        return false;
    }
    return true;
}

}  // namespace dx11mc
