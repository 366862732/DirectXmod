# dx11_mc — additive Direct3D 11 backend for Minecraft 1.21.11.
#
# This library is intentionally separate from ../native (dx12_mc.dll):
# dx12_mc.dll imports d3d12.dll, which does not exist on DirectX 10.1-only
# machines. dx11_mc.dll imports only d3d11.dll and dxgi.dll.

cmake_minimum_required(VERSION 3.22.1)
project(dx11_mc LANGUAGES CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

# ---- Output ----
set(CMAKE_RUNTIME_OUTPUT_DIRECTORY ${CMAKE_BINARY_DIR}/bin)
set(CMAKE_LIBRARY_OUTPUT_DIRECTORY ${CMAKE_BINARY_DIR}/bin)

# ---- JNI headers (JDK) ----
if(NOT DEFINED JAVA_HOME)
    set(JAVA_HOME "C:/Program Files/Java/jdk-21")
endif()
include_directories("${JAVA_HOME}/include" "${JAVA_HOME}/include/win32")

# ---- SPIRV-Tools (static, embedded) ----
# The Java compile policy's compact tier calls the real SPIRV-Tools optimizer
# through JNI, so dx11_mc.dll embeds SPIRV-Tools' static libraries.
#
# By default the pinned releases are fetched with FetchContent; this needs
# Git, Python 3 (SPIRV-Tools generates its grammar tables with it) and network
# access the first time.  For an offline or pre-checked-out build, pass
# -DDX11_SPIRV_TOOLS_DIR=<SPIRV-Tools source tree> and
# -DDX11_SPIRV_HEADERS_DIR=<SPIRV-Headers source tree> (the matching
# environment variables are honored too).
if(NOT DEFINED DX11_SPIRV_TOOLS_DIR AND DEFINED ENV{DX11_SPIRV_TOOLS_DIR})
    set(DX11_SPIRV_TOOLS_DIR "$ENV{DX11_SPIRV_TOOLS_DIR}")
endif()
if(NOT DEFINED DX11_SPIRV_HEADERS_DIR AND DEFINED ENV{DX11_SPIRV_HEADERS_DIR})
    set(DX11_SPIRV_HEADERS_DIR "$ENV{DX11_SPIRV_HEADERS_DIR}")
endif()

if(POLICY CMP0169)
    cmake_policy(SET CMP0169 OLD)
endif()
include(FetchContent)

if(DEFINED DX11_SPIRV_HEADERS_DIR)
    set(DX11_SPIRV_HEADERS_SOURCE "${DX11_SPIRV_HEADERS_DIR}")
else()
    FetchContent_Declare(dx11_spirv_headers
        GIT_REPOSITORY https://github.com/KhronosGroup/SPIRV-Headers.git
        GIT_TAG fb1379425b16e58dcbdda7be0f8604a7f5cdce78
        GIT_SHALLOW FALSE)
    FetchContent_GetProperties(dx11_spirv_headers)
    if(NOT dx11_spirv_headers_POPULATED)
        FetchContent_Populate(dx11_spirv_headers)
    endif()
    set(DX11_SPIRV_HEADERS_SOURCE "${dx11_spirv_headers_SOURCE_DIR}")
endif()
set(SPIRV-Headers_SOURCE_DIR "${DX11_SPIRV_HEADERS_SOURCE}" CACHE PATH
    "SPIR-V Headers source tree" FORCE)

if(DEFINED DX11_SPIRV_TOOLS_DIR)
    set(DX11_SPIRV_TOOLS_SOURCE "${DX11_SPIRV_TOOLS_DIR}")
else()
    FetchContent_Declare(dx11_spirv_tools
        GIT_REPOSITORY https://github.com/KhronosGroup/SPIRV-Tools.git
        GIT_TAG v2026.5
        GIT_SHALLOW TRUE)
    FetchContent_GetProperties(dx11_spirv_tools)
    if(NOT dx11_spirv_tools_POPULATED)
        FetchContent_Populate(dx11_spirv_tools)
    endif()
    set(DX11_SPIRV_TOOLS_SOURCE "${dx11_spirv_tools_SOURCE_DIR}")
endif()

# Static libraries only; skip the command line tools and tests.  Warnings are
# not errors because newer compilers can warn on code this SPIRV-Tools release
# was not built against.  mimalloc and the SPIR-V compression codec are off so
# the DLL gains no extra runtime dependency.
set(SPIRV_SKIP_TESTS ON CACHE BOOL "" FORCE)
set(SPIRV_SKIP_EXECUTABLES ON CACHE BOOL "" FORCE)
set(SPIRV_WERROR OFF CACHE BOOL "" FORCE)
set(SPIRV_TOOLS_BUILD_STATIC ON CACHE BOOL "" FORCE)
set(SPIRV_TOOLS_USE_MIMALLOC OFF CACHE BOOL "" FORCE)
set(SPIRV_TOOLS_USE_MIMALLOC_IN_STATIC_BUILD OFF CACHE BOOL "" FORCE)
set(SPIRV_BUILD_COMPRESSION OFF CACHE BOOL "" FORCE)
set(BUILD_SHARED_LIBS OFF CACHE BOOL "" FORCE)

if(MSVC)
    # Link the MSVC runtime statically (/MT) in both dx11_mc and the embedded
    # SPIRV-Tools libraries.  The target machine may not have the Visual C++
    # redistributable, and mixing /MT and /MD objects is a link error.
    set(CMAKE_MSVC_RUNTIME_LIBRARY "MultiThreaded$<$<CONFIG:Debug>:Debug>")
endif()

add_subdirectory("${DX11_SPIRV_TOOLS_SOURCE}" "${CMAKE_BINARY_DIR}/spirv-tools"
    EXCLUDE_FROM_ALL)

add_library(dx11_mc SHARED
    src/dx11_common.cpp
    src/dx11_device.cpp
    src/dx11_probe.cpp
    src/dx11_spirv_opt.cpp
    src/jni_bridge.cpp
    src/jni_bridge_device.cpp
)

# d3d11 + dxgi only. D3DCompiler is loaded dynamically at runtime
# (d3dcompiler_47/46/43.dll) so that dx11_mc.dll still loads on systems
# without the compiler DLL and the probe can report a clean error instead
# of making the whole JVM fail to resolve the native library.  SPIRV-Tools is
# linked statically, so the optimizer adds no DLL dependency.
target_link_libraries(dx11_mc PRIVATE d3d11 dxgi SPIRV-Tools-opt)

if(MSVC)
    target_compile_options(dx11_mc PRIVATE /W3 /utf-8)
    # CMP0091 is NEW because of the minimum CMake version, so the runtime
    # property is honored on the target as well as in the subproject.
    set_property(TARGET dx11_mc PROPERTY MSVC_RUNTIME_LIBRARY
        "MultiThreaded$<$<CONFIG:Debug>:Debug>")
endif()
