# SPIRV-Cross (third-party)

This directory is reserved for the [KhronosGroup/SPIRV-Cross](https://github.com/KhronosGroup/SPIRV-Cross)
sources used by the Minecraft 26.4+ backend.

## Why

Minecraft 26.4 replaced the GLSL shader path with SPIR-V (`GpuDevice.createSpvModule`).
A D3D12 backend cannot consume SPIR-V directly, so SPIRV-Cross is used to translate
SPIR-V to HLSL, which is then compiled by DXC/FXC inside `dx12_mc.dll`.

## License / attribution

SPIRV-Cross is Apache License 2.0, Copyright (c) 2016-2025 ARM Limited and
contributors. When the sources are vendored here, keep the upstream files:

- `LICENSE` (upstream)
- `LICENSE.APACHE2` (full Apache-2.0 text)
- `README.md` (upstream)

and keep the entry in the repository root `NOTICE` (it is already there). Do not
strip the license headers from the upstream files. The library is compiled as an
unmodified separate target (`spirv-cross-core` + `spirv-cross-hlsl`) and linked
into `dx12_mc.dll`; no upstream source is modified.

## Planned CMake wiring (not enabled yet)

```cmake
# native/CMakeLists.txt
option(GL4DX12_SPIRV_CROSS "Build the SPIRV-Cross based SPIR-V -> HLSL path" OFF)
if(GL4DX12_SPIRV_CROSS)
    add_subdirectory(third_party/spirv-cross EXCLUDE_FROM_ALL)
    target_link_libraries(dx12_mc PRIVATE spirv-cross-hlsl spirv-cross-core)
    target_compile_definitions(dx12_mc PRIVATE GL4DX12_HAVE_SPIRV_CROSS=1)
endif()
```
