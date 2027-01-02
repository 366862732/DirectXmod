# DirectXmod / DirectX11mod

为 Minecraft 提供原生 D3D12 / D3D11 GPU 渲染后端的 Fabric Mod，让游戏绕过 OpenGL 直接走 Direct3D 管线，并集成 NVIDIA DLSS / AMD XESS 超分辨率与帧生成、体素 LOD 远景渲染、射线追踪阴影等高端特性。

作者：

**xiaozi Graphics Development Team** | 爱睡觉的白洲梓 (DirectX12)

Lelouch | izaart95-jpg (DirectX11)

---

## 模块概览

仓库统一在 `main` 分支维护，按 Minecraft 版本分目录存放（`fabric-<版本>` / `native-<版本>`）：

| 模块 | 目录 | 说明 |
|---|---|---|
| **DirectXmod (26.4)** | `fabric-26.4/` | D3D12 后端，面向 Minecraft 26.4.1（Java 25） |
| **DirectXmod (26.3)** | `fabric-26.3/` | D3D12 后端，面向 Minecraft 26.3（Java 25） |
| **DirectXmod (26.2)** | `fabric-26.2/` | D3D12 后端，面向 Minecraft 26.2（Java 25） |
| **DirectX11mod** | `fabric-1.21.11/` | D3D11 后端，面向 Minecraft 1.21.11，面向 Intel HD 3000 级别旧硬件 |
| **DirectX11mod-perf** | `fabric-1.21.11/perf/` | DirectX11mod 的可选性能层，提供区域渲染、即时模式批处理、裁剪、上传调度及 `/dx11perf` 调试覆盖层 |
| **DirectX11mod-compat** | `fabric-1.21.11/gl-compat/` | DirectX11mod 的可选 OpenGL 兼容层，把其他模组的 OpenGL 调用转译到 D3D11 设备 |
| **原生 DLL (D3D12)** | `native-26.4/`、`native-26.3/`、`native-26.2/` | C++ 工程，编译对应版本的 `dx12_mc.dll` |
| **原生 DLL (D3D11)** | `native-1.21.11/` | C++ 工程，编译 `dx11_mc.dll`，承载 D3D11 设备与交换链 |
| **DLSS SDK** | `DLSS/` | NVIDIA NGX SDK（含 DLSS / DLSS-Frame-Gen / DLSS-Deep-DLSS 头文件与库） |
| **Voxy 参考** | `voxy/` | Voxy LOD 渲染引擎源码（作为体素 LOD 设计的参考实现） |
| **CI 构建** | `.github/workflows/` | `build-26.4.yml`、`build-26.3.yml` 按路径自动构建；`manual-build.yml` 手动构建 26.2 与 1.21.11 |

---

## 功能特性

### DirectXmod（主模块）

- **D3D12 GPU 后端**：通过 JNI 调用原生 C++ DLL，绕过 vanilla OpenGL，使用 Direct3D 12 完整渲染管线
- **NVIDIA DLSS / DLSS Frame-Gen**：通过 NGX SDK 调用 DLSS 超分辨率与帧生成
- **AMD XESS**：调用 AMD XESS 超分辨率
- **体素 LOD 远景**：自研 LOD 区块缓存 / 体素 meshing / mip atlas，支持 32–1024 区块渲染距离
- **射线追踪阴影（RT）**：DXR 场景构建 + 光线投射阴影
- **抗锯齿（FXAA）**
- **内部渲染分辨率缩放**（50%–100%）
- **离线 ITRP 渲染**（F10 切换）：冻结时间 + 亚像素抖动 + 时间累积自动截图
- **Shader Pack 支持**：自定义着色包加载
- **退出看门狗**：防止渲染线程消失后 JVM 卡死，自动 dump 线程栈并强制退出

### DirectX11mod（1.21.11 模块）

- **D3D11 附加式后端**：feature level 10_1，面向 Intel HD 3000 等旧硬件
- **Phase 0 探测**：启动时自动创建 D3D11 设备、报告适配器与 feature level、编译 SM4.0/SM4.1 shader，失败则回退 OpenGL
- **性能层（可选）**：
  - 区域地形存储 + 合并区域绘制 + 每帧上传预算
  - 紧凑 24 字节地形顶点
  - 半透明区域排序 + 雾/实体裁剪
  - ImmediatelyFast 风格即时模式批处理
  - Lithium 风格客户端 tick 微优化
  - `stb_rect_pack` 精灵图集拼接（大幅加速资源重载）
  - 树叶隐藏面裁剪
  - `/dx11perf` 计数器 + FPS/CPU/GPU 调试覆盖层
- **OpenGL 兼容层（可选）**：把其他模组与光影包的 OpenGL 调用转译到 D3D11 设备（含 GLSL 编译）

---

## 目录结构

```
DirectXmod/
├── fabric-26.4/             # DirectXmod 主模块（MC 26.4.1）
├── fabric-26.3/             # DirectXmod 模块（MC 26.3）
├── fabric-26.2/             # DirectXmod 兼容模块（MC 26.2）
├── fabric-1.21.11/          # DirectX11mod 模块（MC 1.21.11）
│   ├── src/main/java/com/xgdt/dx11/
│   ├── perf/                # 可选性能层
│   ├── gl-compat/           # 可选 OpenGL 兼容层
│   ├── build.gradle
│   └── README.md            # DirectX11mod 独立文档
│
├── native-26.4/             # C++ 原生 DLL 工程（D3D12，MC 26.4）
├── native-26.3/             # C++ 原生 DLL 工程（D3D12，MC 26.3）
├── native-26.2/             # C++ 原生 DLL 工程（D3D12，MC 26.2）
├── native-1.21.11/          # C++ 原生 DLL 工程（D3D11，MC 1.21.11）
│   ├── src/
│   └── build.bat
│
├── DLSS/                    # NVIDIA NGX SDK（DLSS/DLSS-FG/DLSS-D）
├── voxy/                    # Voxy LOD 参考实现
├── .github/workflows/
│   ├── build-26.4.yml       # 26.4 自动构建
│   ├── build-26.3.yml       # 26.3 自动构建
│   └── manual-build.yml     # 手动构建 26.2 / 1.21.11
└── settings.gradle
```

---

## 环境要求

### DirectXmod

| 项目 | 版本 |
|---|---|
| 操作系统 | Windows 10/11 x64 |
| Java（JDK） | 25（64-bit） |
| Minecraft | 26.2 / 26.3 / 26.4.x（按目录选择） |
| Fabric Loader | ≥ 0.19.3（26.4 / 26.3 为 0.20.1） |
| Fabric API | 对应版本（见各 `fabric-*/gradle.properties`） |
| GPU | 支持 D3D12 的独立显卡（DLSS/XESS 需对应厂商标志显卡） |
| 构建 | Visual Studio 2022 Build Tools + CMake 3.20+（原生 DLL） |

### DirectX11mod

| 项目 | 版本 |
|---|---|
| 操作系统 | Windows 10/11（或 Win 7 SP1 + Platform Update） |
| Java（JDK） | 21（64-bit） |
| Minecraft | 1.21.11 |
| Fabric Loader | ≥ 0.19.0 |
| GPU | Intel HD 3000 及以上（feature level 10_1） |
| 构建 | Visual Studio 2022 Build Tools + CMake 3.20+ |

---

## 构建

### DirectXmod（`fabric-26.4/`、`fabric-26.3/`、`fabric-26.2/`）

1. **编译原生 DLL**（可选，若使用预编译 `dx12_mc.dll` 可跳过）：
   ```bat
   cd native-26.4
   cmake -S . -B build -DCMAKE_BUILD_TYPE=Release
   cmake --build build --config Release --parallel
   ```
   把对应版本目录名换成 `native-26.3` 或 `native-26.2`。产物写入 `build/bin/Release/dx12_mc.dll`，Gradle 构建时自动打包进 jar。

2. **编译 fabric jar**：
   ```bat
   cd fabric-26.4
   gradlew build -x test
   ```
   产物：`fabric-26.4/build/libs/*.jar`（其他版本在对应的 `fabric-<版本>/build/libs/`）。

### DirectX11mod（`fabric-1.21.11/`）

```bat
cd native-1.21.11
build.bat

cd ..\fabric-1.21.11
gradlew.bat build
```

产物：
- `build/libs/*.jar`（核心 D3D11 引擎，必须）
- `perf/build/libs/*.jar`（性能层，可选）
- `gl-compat/build/libs/*.jar`（OpenGL 兼容层，可选）
- `fabric-api-0.161.1+26.2.jar`（Fabric API是必须的）

### CI（GitHub Actions）

- `.github/workflows/build-26.4.yml`：`main` 上 `fabric-26.4/**` 或 `native-26.4/**` 变化时自动构建 26.4。
- `.github/workflows/build-26.3.yml`：`main` 上 `fabric-26.3/**` 或 `native-26.3/**` 变化时自动构建 26.3。
- `.github/workflows/manual-build.yml`：手动触发，用 CMake 编译 26.2 与 1.21.11 的原生 DLL，再分别用 Gradle 构建 `fabric-26.2`、`fabric-1.21.11`。

---

## 安装

将 jar 文件放入 Fabric `mods/` 目录：

```
mods/
├── DirectXmod-1.7-Beta-<游戏版本>.jar   # 按游戏版本选择对应 jar
├── modmenu-20.0.1.jar                 # ModMenu（可选，提供设置界面）
└── ...
```

DirectX11mod 场景下可额外放入 `fabric-1.21.11/perf` 构建出的性能层 jar 启用性能层，或 `fabric-1.21.11/gl-compat` 构建出的兼容层 jar 启用 OpenGL 兼容。

---

## 配置

配置存储在 `{game_dir}/config/DirectXmod.properties`，主要选项：

| 配置项 | 说明 | 默认值 |
|---|---|---|
| `aa_mode` | 抗锯齿模式（0=关闭，1=FXAA） | 1 |
| `render_scale` | 内部渲染分辨率（50–100%） | 100 |
| `upscale_mode` | 上采样滤镜（0=双线性，1=CAS 锐化） | 0 |
| `upscale_sharpness` | CAS 锐化强度（0–100） | 60 |
| `frame_gen` | DLSS 帧生成开关（0/1） | 0 |
| `dlss_sr` | DLSS 超分辨率开关 | 0 |
| `dlss_quality` | DLSS 质量档位 | — |
| `xess_sr` | XESS 超分辨率开关 | 0 |
| `lod_enabled` | 体素 LOD 远景开关 | 0 |
| `lod_distance` | LOD 最大渲染距离（区块，32–1024） | — |
| `lod_quality` | LOD 质量档位 | — |

---

## 快捷键与命令

| 按键 / 命令 | 功能 |
|---|---|
| **F10** | 切换 ITRP 离线渲染模式（冻结时间 + 抖动 + 时间累积截图） |
| `/dx11perf stats` | 显示性能计数器（DirectX11mod 性能层） |
| `/dx11perf debugOverlay on` | 开启 FPS/CPU/GPU 调试覆盖层 |
| `/dx11perf performancemode on` | 全量启用性能优化 |
| `/dx11perf toggle <flag>` | 单独切换某项优化 |

---

## 调试选项

### DirectXmod — 环境变量

DirectXmod 的调试开关通过**环境变量**控制（启动 Minecraft 前设置，或在启动器的 JVM 参数里用 `-D` 传入等效系统属性）：

| 变量 / 属性 | 取值 | 作用 |
|---|---|---|
| `DX12_LOG_VERBOSE=1` | 0/1 | 开启所有高频诊断日志。默认关闭；关闭时 `MinecraftRunTickDebugMixin` 等 Debug Mixin 直接早退，避免单会话约 1.7 万行日志。 |
| `DX12_PROF=1` | 0/1 | 开启 P3 帧时间插桩。`Dx12RenderProf` / `Dx12StackSampler` 每 N 帧采样，`Dx12CommandEncoderBackend` 记录帧起点与间隔，用于 GPU 耗时分析。 |
| `DX12_DIAG_GREEN=1` | 0/1 | 诊断探针：向 fragment shader 注入 GREEN 颜色，验证 shader 编译与管线通路是否正常。 |
| `DX12_DIAG_WHITE=1` | 0/1 | 诊断探针：强制 fragment 输出纯白，用于确认渲染 pass 是否被正确执行。 |
| `DX12_DIAG_GRAY=<0.0-1.0>` | 浮点 | 诊断探针：强制 fragment 输出指定灰度值，可精确定位某段 shader 代码的执行边界。 |
| `DX12_DIAG_WHITE_LIGHT=1` | 0/1 | 诊断探针：白光源模式，排除光照/阴影因素，验证几何体本身是否正确。 |
| `DX12_ASYNC=0` / `dx12.async=0` | 0/1 | 关闭并行 Bundle 录制，回退到串行模式，用于排查多线程竞争问题。 |
| `DX12_ASYNC_WORKERS=N` / `dx12.async.workers=N` | 1–8 | 指定 Bundle 录制的 worker 线程数（默认 8）。 |
| `DX12_BUNDLE_MODE=serial\|parallel` / `dx12.bundleMode=...` | serial / parallel | 强制 Bundle 分区模式，默认按批量自适应。 |

### DirectXmod — 配置文件（`DirectXmod.properties`）中的调试项

| 配置项 | 取值 | 作用 |
|---|---|---|
| `lod_debug` | 0 / 1 | 体素 LOD mip 热图探针：开启后 LOD 面片用颜色编码显示 mip 质量，**品红色** = 该面没有 sprite 矩形（即纹理缺失或采样失败），用于定位 LOD 远景渲染问题。 |

### DirectX11mod — JVM 系统属性（`-D`）

DirectX11mod 的调试开关通过 **JVM 系统属性**控制（在启动器里加 `-D` 参数，或在启动脚本里设置）：

| 属性 | 取值 | 作用 |
|---|---|---|
| `-Dgl4dx.backend=auto\|dx11\|gl` | auto / dx11 / gl | 后端选择：`auto` 自动探测（默认），`dx11` 强制 D3D11，`gl` 强制 vanilla OpenGL（用于对比测试）。 |
| `-DDirectX11mod.maxFeatureLevel=10_0\|10_1\|11_0\|...` | 特征等级 | 在 WARP 或非真机上钳制请求的 D3D11 feature level，用于兼容性测试。 |
| `-DDirectX11mod.debug=true` | true / false | 每帧输出详细 D3D11 日志（draws / binds / clears / presents），**非常吵**，仅在排查渲染管线 bug 时临时开启。 |
| `-DDirectX11mod.nativePath=<dll路径>` | 文件路径 | 直接加载指定本地 `dx11_mc.dll`，跳过 jar 内资源解包，方便调试本地编译的原生 DLL。 |
| `-DDirectX11mod.debug.dumpDir=<dir>` | 目录路径 | 指定诊断 dump 输出目录（默认回落到 `user.dir`）。 |
| `-DDirectX11mod.perf.enabled=true` | true / false | 强制启用 perf 层，无视 JSON 配置中的 `enabled` 字段，用于快速验证性能层行为。 |
| `-DDirectX11mod.perf.debug=true` | true / false | 每秒输出 perf 计数器日志（draws / indexed / binds / uniforms / passes / uploads / MiB），用于性能调优。 |
| `-DDirectX11mod.perf.forceImmediate=true` | true / false | 验证用：即便 D3D11 后端不可用，也运行 ImmediatelyFast 风格批处理层（区域渲染器仍被后端门控）。 |

### DirectX11mod-perf — 配置文件（`DirectX11mod-perf.json`）中的调试项

| 字段 | 类型 | 默认值 | 作用 |
|---|---|---|---|
| `debugHud` | boolean | `false` | 在 F3 调试屏底部追加一行 perf 计数器摘要（region size / draws / binds / uniforms / passes / uploads / MiB），无需打开完整覆盖层即可快速查看。 |
| `debugOverlay` | boolean | `false` | 开启左上角 FPS / CPU / GPU 调试覆盖层（含 CPU/GPU/VSync 瓶颈徽章），按 F1 或打开 F3 时自动隐藏。 |
| `debugLog` | boolean | `false` | 每秒向日志文件输出 perf 计数器 delta（与 `-DDirectX11mod.perf.debug=true` 等效，但可持久化）。 |

### 调试 Mixin 一览（DirectXmod）

DirectXmod 内置两组调试 Mixin，默认在 `DX12_LOG_VERBOSE=1` / `DX12_PROF=1` 未设置时**全部早退**，对正常游戏性能无影响：

| 组 | 文件 | 注入点 | 作用 |
|---|---|---|---|
| Debug（11 个） | `MinecraftRunDebugMixin` | `Minecraft.run` HEAD | 确认主循环进入 |
| | `MinecraftRunTickDebugMixin` | `Minecraft.runTick` HEAD | 打印 tick 状态（需 `DX12_LOG_VERBOSE=1`） |
| | `MinecraftSetLevelDebugMixin` | 进入世界 | 打印 level 切换 |
| | `MinecraftDoWorldLoadDebugMixin` | 世界加载 | 打印加载进度 |
| | `MinecraftResourceLoadDebugMixin` | 资源加载 | 打印资源加载阶段 |
| | `ClientPacketListenerLoginDebugMixin` | 登录包 | 打印登录流程 |
| | `LevelRendererPrepareChunksDebugMixin` | 区块准备 | 打印每帧区块调度 |
| | `CameraUpdateDebugMixin` | 相机更新 | 打印相机变换 |
| | `FogRendererUpdateDebugMixin` | 雾更新 | 打印雾参数 |
| | `GameRendererRenderDebugMixin` | `GameRenderer.render` HEAD | 打印渲染帧状态（resourcesLoaded / gameTime / 暂停） |
| | `SectionRenderDispatcherGetSliceDebugMixin` | 区块切片 | 打印 slice 分配 |
| Prof（10 个） | `MinecraftRenderFrameProfMixin` 等 | 各渲染阶段 | GPU 帧时间插桩（需 `DX12_PROF=1`） |

---

## 许可

- 本项目：**Apache License 2.0**（见 [LICENSE](LICENSE)）
- 资产来源见 [ASSET-LICENSE](ASSET-LICENSE) 与 [NOTICE](NOTICE)
- DLSS SDK 由 NVIDIA 提供，遵循其自身许可条款（见 `DLSS/` 内说明）
- AMD XESS 头文件随 `native/third_party/xess/` 分发
