# DirectXmod / DirectX11mod

A Fabric Mod providing native D3D12 / D3D11 GPU rendering backends for Minecraft, bypassing OpenGL and going directly through the Direct3D pipeline, with integrated NVIDIA DLSS / AMD XESS upscaling and frame generation, voxel LOD far-distance rendering, ray-traced shadows, and other high-end features.

Authors:

**xiaozi Graphics Development Team** | Sleepy Shirakawa Azusa (DirectX12)

Lelouch | izaart95-jpg (DirectX11)

---

## Module Overview

The project contains two parallel Minecraft version backends and a shared native C++ DLL project:

| Module | Directory | Description |
|---|---|---|
| **DirectXmod** | `fabric/` | D3D12 backend, targets Minecraft 26.2 (Java 25), supports DLSS / XESS / RT Shadows / Voxel LOD |
| **DirectX11mod** | `fabric-1.21.11/` | D3D11 backend, targets Minecraft 1.21.11 (Java 21), aimed at older hardware at the Intel HD 3000 level |
| **DirectX11mod-perf** | `fabric-1.21.11/perf/` | Optional performance layer for DirectX11mod, providing region rendering, immediate-mode batching, culling, upload scheduling, and the `/dx11perf` debug overlay |
| **DirectX11mod-compat** | `fabric-1.21.11/gl-compat/` | Optional OpenGL compatibility layer for DirectX11mod, translating OpenGL calls from other mods onto the D3D11 device |
| **Native DLL** | `native/` | C++ project, builds `dx12_mc.dll`, hosting the D3D12 device, swapchain, ray-tracing scene, and DLSS/XESS calls |
| **Native DLL (D3D11)** | `native-1.21.11/` | C++ project, builds `dx11_mc.dll`, hosting the D3D11 device and swapchain |
| **DLSS SDK** | `DLSS/` | NVIDIA NGX SDK (includes DLSS / DLSS-Frame-Gen / DLSS-Deep-DLSS headers and libraries) |
| **Voxy Reference** | `voxy/` | Voxy LOD rendering engine source (as a reference implementation for the voxel LOD design) |
| **CI Build** | `.github/workflows/manual-build.yml` | GitHub Actions manual trigger: CMake compiles DLL → Gradle builds fabric jar |

---

## Features

### DirectXmod (main module)

- **D3D12 GPU backend**: Calls the native C++ DLL via JNI, bypasses vanilla OpenGL, and uses the full Direct3D 12 rendering pipeline
- **NVIDIA DLSS / DLSS Frame-Gen**: Invokes DLSS upscaling and frame generation through the NGX SDK
- **AMD XESS**: Invokes AMD XESS upscaling
- **Voxel LOD far-distance**: Self-developed LOD chunk cache / voxel meshing / mip atlas, supporting 32–1024 chunk render distance
- **Ray-traced shadows (RT)**: DXR scene construction + ray-cast shadows
- **Anti-aliasing (FXAA)**
- **Internal render resolution scaling** (50%–100%)
- **Offline ITRP rendering** (toggle with F10): frozen time + sub-pixel dithering + temporal accumulation auto-screenshots
- **Shader Pack support**: Custom shader pack loading
- **Exit watchdog**: Prevents the JVM from hanging after the render thread dies; auto-dumps thread stacks and forces exit

### DirectX11mod (1.21.11 module)

- **D3D11 additive backend**: feature level 10_1, aimed at older hardware like Intel HD 3000
- **Phase 0 probe**: On startup, automatically creates a D3D11 device, reports adapter and feature level, compiles SM4.0/SM4.1 shaders; falls back to OpenGL on failure
- **Performance layer (optional)**:
  - Region terrain storage + merged region draws + per-frame upload budget
  - Compact 24-byte terrain vertices
  - Translucent region sorting + fog/entity culling
  - ImmediatelyFast-style immediate-mode batching
  - Lithium-style client tick micro-optimizations
  - `stb_rect_pack` sprite atlas packing (greatly speeds up resource reloading)
  - Leaf hidden-face culling
  - `/dx11perf` counters + FPS/CPU/GPU debug overlay
- **OpenGL compatibility layer (optional)**: translates OpenGL calls from other mods and shader packs onto the D3D11 device, including GLSL program compilation

---

## Directory Structure

```
DirectXmod/
├── fabric/                  # DirectXmod main module (MC 26.2)
│   ├── src/main/java/com/xgdt/dx12/
│   │   ├── Dx12Mod.java       # Fabric entry point
│   │   ├── config/            # Config management
│   │   ├── d3d12/             # D3D12 device/context abstractions
│   │   ├── dx12/              # D3D12 rendering pipeline implementation
│   │   ├── gui/               # Settings UI / Video settings UI / Shader Pack UI
│   │   ├── lod/               # Voxel LOD chunk cache / meshing
│   │   ├── mixin/             # All Mixin injection points
│   │   └── shaderpack/        # Shader Pack management
│   ├── src/main/resources/
│   │   ├── dx12_mc.dll        # Precompiled D3D12 native DLL
│   │   ├── fabric.mod.json
│   │   └── DirectXmod.mixins.json
│   ├── build.gradle
│   └── gradle.properties
│
├── fabric-1.21.11/          # DirectX11mod module (MC 1.21.11)
│   ├── src/main/java/com/xgdt/dx11/
│   ├── perf/                # Optional performance layer
│   ├── gl-compat/           # Optional OpenGL compatibility layer
│   ├── build.gradle
│   └── README.md            # DirectX11mod standalone documentation
│
├── native/                  # C++ native DLL project (D3D12)
│   ├── src/
│   │   ├── dx12_device.cpp/h
│   │   ├── dx12_raytracing.cpp
│   │   ├── dx12_rt_scene.cpp/h
│   │   ├── dx12_surface.cpp
│   │   ├── ngx_dlss.cpp/h       # DLSS wrapper
│   │   ├── ngx_dlss_render.cpp/h
│   │   ├── xess_render.cpp/h    # XESS wrapper
│   │   └── jni_bridge*.cpp      # JNI bridge
│   ├── third_party/xess/         # AMD XESS headers
│   └── CMakeLists.txt
│
├── native-1.21.11/          # C++ native DLL project (D3D11)
│   ├── src/
│   │   ├── dx11_device.cpp/h
│   │   ├── dx11_probe.cpp/h
│   │   └── jni_bridge*.cpp
│   └── build.bat
│
├── DLSS/                   # NVIDIA NGX SDK (DLSS/DLSS-FG/DLSS-D)
├── voxy/                   # Voxy LOD reference implementation
├── .github/workflows/
│   └── manual-build.yml    # CI: CMake + Gradle manual build
└── settings.gradle
```

---

## Requirements

### DirectXmod

| Item | Version |
|---|---|
| OS | Windows 10/11 x64 |
| Java (JDK) | 25 (64-bit) |
| Minecraft | 26.2 |
| Fabric Loader | ≥ 0.19.3 |
| Fabric API | 0.156.0+26.2 |
| GPU | Dedicated GPU with D3D12 support (DLSS/XESS require corresponding vendor-flagged GPUs) |
| Build | Visual Studio 2022 Build Tools + CMake 3.20+ (native DLL) |

### DirectX11mod

| Item | Version |
|---|---|
| OS | Windows 10/11 (or Win 7 SP1 + Platform Update) |
| Java (JDK) | 21 (64-bit) |
| Minecraft | 1.21.11 |
| Fabric Loader | ≥ 0.19.0 |
| GPU | Intel HD 3000 or above (feature level 10_1) |
| Build | Visual Studio 2022 Build Tools + CMake 3.20+ |

---

## Building

### DirectXmod (fabric/)

1. **Build the native DLL** (optional; skip if using the precompiled `dx12_mc.dll`):
   ```bat
   cd native
   cmake -S . -B build -DCMAKE_BUILD_TYPE=Release
   cmake --build build --config Release --parallel
   ```
   The output goes to `build/bin/Release/dx12_mc.dll`; Gradle automatically packages it into the jar at build time.

2. **Build the fabric jar**:
   ```bat
   cd fabric-26.4
   gradlew build -x test
   ```
   Output: `fabric/build/libs/DirectXmod-0.1.0.jar`

### DirectX11mod (fabric-1.21.11/)

```bat
cd native-1.21.11
build.bat

cd ..\fabric-1.21.11
gradlew.bat build
```

Output:
- `build/libs/gl4dx11-1.7-Beta.jar` (core D3D11 engine, required)
- `perf/build/libs/gl4dx11-perf-1.7-Beta.jar` (performance layer, optional)
- `gl-compat/build/libs/gl4dx11-glcompat-1.7-Beta.jar` (OpenGL compatibility layer, optional)
- `fabric-api-0.161.1+1.21.11.jar` (Fabric API is required)

### CI (GitHub Actions)

The repo provides a manually-triggered `.github/workflows/manual-build.yml`:
1. On a Windows Runner, compile `dx12_mc.dll` with CMake
2. Download the artifact to `fabric/src/main/resources/native/`
3. Run `gradlew.bat build -x test`

---

## Installation

Place the jar file in the Fabric `mods/` directory:

```
mods/
├── DirectXmod-0.1.0.jar        # main module
├── modmenu-20.0.1.jar       # ModMenu (optional, provides the settings UI)
└── ...
```

In a DirectX11mod setup, you can additionally place the `gl4dx11-perf` jar to enable the performance layer or the `gl4dx11-glcompat` jar to enable the OpenGL compatibility layer.

---

## Configuration

Configuration is stored in `{game_dir}/config/DirectXmod.properties`. Key options:

| Option | Description | Default |
|---|---|---|
| `aa_mode` | Anti-aliasing mode (0=off, 1=FXAA) | 1 |
| `render_scale` | Internal render resolution (50–100%) | 100 |
| `upscale_mode` | Upscaling filter (0=bilinear, 1=CAS sharpen) | 0 |
| `upscale_sharpness` | CAS sharpen strength (0–100) | 60 |
| `frame_gen` | DLSS frame generation toggle (0/1) | 0 |
| `dlss_sr` | DLSS upscaling toggle | 0 |
| `dlss_quality` | DLSS quality preset | — |
| `xess_sr` | XESS upscaling toggle | 0 |
| `lod_enabled` | Voxel LOD far-distance toggle | 0 |
| `lod_distance` | Max LOD render distance (chunks, 32–1024) | — |
| `lod_quality` | LOD quality preset | — |

---

## Hotkeys & Commands

| Key / Command | Function |
|---|---|
| **F10** | Toggle ITRP offline render mode (frozen time + dithering + temporal-accumulation screenshots) |
| `/dx11perf stats` | Show performance counters (DirectX11mod perf layer) |
| `/dx11perf debugOverlay on` | Enable the FPS/CPU/GPU debug overlay |
| `/dx11perf performancemode on` | Enable all performance optimizations |
| `/dx11perf toggle <flag>` | Toggle a single optimization flag |

---

## Debugging Options

### DirectXmod — Environment Variables

DirectXmod debug switches are controlled via **environment variables** (set before launching Minecraft, or pass equivalent system properties via `-D` in the launcher's JVM args):

| Variable / Property | Values | Purpose |
|---|---|---|
| `DX12_LOG_VERBOSE=1` | 0/1 | Enable all high-frequency diagnostic logging. Off by default; when off, debug Mixins like `MinecraftRunTickDebugMixin` return early, avoiding roughly 17,000 log lines per session. |
| `DX12_PROF=1` | 0/1 | Enable P3 frame-time instrumentation. `Dx12RenderProf` / `Dx12StackSampler` sample every N frames, and `Dx12CommandEncoderBackend` records frame start and interval for GPU time analysis. |
| `DX12_DIAG_GREEN=1` | 0/1 | Diagnostic probe: injects GREEN color into the fragment shader to verify shader compilation and pipeline path. |
| `DX12_DIAG_WHITE=1` | 0/1 | Diagnostic probe: forces fragment output to pure white, confirming whether the render pass is executed correctly. |
| `DX12_DIAG_GRAY=<0.0-1.0>` | float | Diagnostic probe: forces fragment output to a given gray value, to precisely locate the execution boundary of a shader code segment. |
| `DX12_DIAG_WHITE_LIGHT=1` | 0/1 | Diagnostic probe: white-light source mode, excludes lighting/shadow factors, verifies geometry correctness. |
| `DX12_ASYNC=0` / `dx12.async=0` | 0/1 | Disable parallel Bundle recording, fall back to serial mode, for diagnosing multi-threaded race issues. |
| `DX12_ASYNC_WORKERS=N` / `dx12.async.workers=N` | 1–8 | Set the number of Bundle recording worker threads (default 8). |
| `DX12_BUNDLE_MODE=serial\|parallel` / `dx12.bundleMode=...` | serial / parallel | Force Bundle partitioning mode; adaptive by batch size by default. |

### DirectXmod — Debug options in the config file (`DirectXmod.properties`)

| Option | Values | Purpose |
|---|---|---|
| `lod_debug` | 0 / 1 | Voxel LOD mip heatmap probe: when on, LOD quads are color-coded to show mip quality. **Magenta** = the quad has no sprite rect (i.e. texture missing or sampling failure), used to locate LOD far-distance rendering issues. |

### DirectX11mod — JVM system properties (`-D`)

DirectX11mod debug switches are controlled via **JVM system properties** (add `-D` args in the launcher, or set them in the launch script):

| Property | Values | Purpose |
|---|---|---|
| `-Dgl4dx.backend=auto\|dx11\|gl` | auto / dx11 / gl | Backend selection: `auto` auto-detect (default), `dx11` force D3D11, `gl` force vanilla OpenGL (for comparison testing). |
| `-DDirectX11mod.maxFeatureLevel=10_0\|10_1\|11_0\|...` | Feature level | Clamp the requested D3D11 feature level on WARP or non-real hardware, for compatibility testing. |
| `-DDirectX11mod.debug=true` | true / false | Print detailed D3D11 logs per frame (draws / binds / clears / presents). **Very noisy**; only enable temporarily when debugging render pipeline bugs. |
| `-DDirectX11mod.nativePath=<dll path>` | File path | Load a specified local `dx11_mc.dll` directly, skipping jar resource extraction, for debugging locally-compiled native DLLs. |
| `-DDirectX11mod.debug.dumpDir=<dir>` | Directory path | Specify the diagnostic dump output directory (falls back to `user.dir` by default). |
| `-DDirectX11mod.perf.enabled=true` | true / false | Force-enable the perf layer, ignoring the `enabled` field in the JSON config, for quickly verifying perf layer behavior. |
| `-DDirectX11mod.perf.debug=true` | true / false | Print perf counter logs every second (draws / indexed / binds / uniforms / passes / uploads / MiB), for performance tuning. |
| `-DDirectX11mod.perf.forceImmediate=true` | true / false | For verification: run the ImmediatelyFast-style batching layer even when the D3D11 backend is unavailable (the region renderer is still gated by the backend). |

### DirectX11mod-perf — Debug options in the config file (`DirectX11mod-perf.json`)

| Field | Type | Default | Purpose |
|---|---|---|---|
| `debugHud` | boolean | `false` | Appends a perf counter summary line at the bottom of the F3 debug screen (region size / draws / binds / uniforms / passes / uploads / MiB), so you can quickly check without opening the full overlay. |
| `debugOverlay` | boolean | `false` | Enables the FPS / CPU / GPU debug overlay in the top-left corner (with CPU/GPU/VSync bottleneck badges); auto-hidden when F1 is pressed or F3 is opened. |
| `debugLog` | boolean | `false` | Writes perf counter deltas to the log file every second (equivalent to `-DDirectX11mod.perf.debug=true`, but persistent). |

### Debug Mixins (DirectXmod)

DirectXmod ships two groups of debug Mixins that **all return early** by default when `DX12_LOG_VERBOSE=1` / `DX12_PROF=1` are not set, so they have no impact on normal game performance:

| Group | File | Injection point | Purpose |
|---|---|---|---|
| Debug (11) | `MinecraftRunDebugMixin` | `Minecraft.run` HEAD | Confirm the main loop is entered |
| | `MinecraftRunTickDebugMixin` | `Minecraft.runTick` HEAD | Print tick state (requires `DX12_LOG_VERBOSE=1`) |
| | `MinecraftSetLevelDebugMixin` | Entering a world | Print level switch |
| | `MinecraftDoWorldLoadDebugMixin` | World load | Print load progress |
| | `MinecraftResourceLoadDebugMixin` | Resource load | Print resource load stage |
| | `ClientPacketListenerLoginDebugMixin` | Login packet | Print login flow |
| | `LevelRendererPrepareChunksDebugMixin` | Chunk prepare | Print per-frame chunk scheduling |
| | `CameraUpdateDebugMixin` | Camera update | Print camera transform |
| | `FogRendererUpdateDebugMixin` | Fog update | Print fog parameters |
| | `GameRendererRenderDebugMixin` | `GameRenderer.render` HEAD | Print render frame state (resourcesLoaded / gameTime / paused) |
| | `SectionRenderDispatcherGetSliceDebugMixin` | Chunk slice | Print slice allocation |
| Prof (10) | `MinecraftRenderFrameProfMixin` etc. | Each render stage | GPU frame-time instrumentation (requires `DX12_PROF=1`) |

---

## License

- This project: **Apache License 2.0** (see [LICENSE](LICENSE))
- Asset sources are documented in [ASSET-LICENSE](ASSET-LICENSE) and [NOTICE](NOTICE)
- DLSS SDK is provided by NVIDIA and is subject to its own license terms (see the notes in `DLSS/`)
- AMD XESS headers are distributed with `native/third_party/xess/`
