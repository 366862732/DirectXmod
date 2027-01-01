# GitHub Pages 发布说明

`dist/` 是可直接作为 GitHub Pages 站点根目录发布的静态站点，主界面采用
Reposilite 风格：顶部项目介绍、面包屑文件浏览器、主题切换、以及 Maven /
Gradle / SBT 依赖片段卡片。

## 目录约定

自动生成（重新运行脚本时会整体重建，请不要把自定义界面放进去）：

- `maven/`：标准 Maven 仓库，包含 `com.dx12:gl4dx12` 与 `com.xgdt:gl4dx11`
  的各版本 JAR、sources、POM、`maven-metadata.xml` 及校验文件。
- `data/releases.json`：版本与下载信息清单，供依赖片段卡片和下载链接使用。
- `data/repository.json`：站点文件索引，供左侧文件浏览器显示目录结构。

可自由编辑（重新生成 Maven 仓库不会覆盖）：

- `index.html`：页面结构。
- `assets/config.js`：标题、简介、链接、Logo、Maven 坐标、公开站点地址。
- `assets/style.css`：颜色变量（`--accent`、`--page-bg` 等）与全部样式。
- `assets/app.js`：文件浏览器、代码片段卡片、主题切换交互。
- `assets/facion.png`：Logo（可替换为自己的图片并在 `config.js` 中修改路径）。

原始发布产物：

- `1.7-Beta/`：页面直接下载的 JAR、sources 与 `artifacts/` 原生 DLL。

其他：

- `THIRD-PARTY-NOTICES.md`、`licenses/`：Reposilite 与 Heroicons 的开源许可说明。
- `GH-PAGES.md`：本说明。

## 界面自定义速查

- 改标题 / 简介 / 链接 / Logo：编辑 `assets/config.js` 中的 `SITE_CONFIG`。
- 改地址片段卡片中的 Maven 仓库地址：修改 `SITE_CONFIG.publicBaseUrl`，
  默认是 `https://366862732.github.io/DirectXmod/`；自定义域名时改成你的站点根地址。
- 改主题配色、圆角、字体：编辑 `assets/style.css` 顶部的 `:root` 与 `:root.dark`
  变量区，以及对应组件规则。
- 改页面结构或文案：编辑 `index.html`；当前界面标签保持 Reposilite 风格的英文
  （`Overview`、`Repository details`、`Index of` 等），可直接替换为中文。
- 本地预览（页面通过 `fetch` 读取 JSON，需使用 HTTP 服务）：

```powershell
python -m http.server 8000 --directory .\dist
# 然后打开 http://localhost:8000/
```

## 更新 Maven 仓库与文件索引

在 PowerShell 中运行：

```powershell
powershell -NoProfile -ExecutionPolicy Bypass -File .\dist\rebuild-maven-repo.ps1
```

脚本会扫描 `dist\1.7-Beta\DirectXmod-<modVersion>-<gameVersion>[-perf|-glcompat][-sources].jar`，
重建：

- `maven/com/dx12/gl4dx12/<version>/...`（及 `com.xgdt:gl4dx11`）
- `maven/com/dx12/gl4dx12/maven-metadata.xml`
- `data/releases.json`
- `data/repository.json`（只索引发布产物，不索引 `index.html`、`assets/` 等站点内部文件）

Maven 版本号格式为 `<modVersion>+<主游戏版本>`，例如 `1.7-Beta+26.3`；
`26.4~26.4.1` 的 JAR 会发布为 `1.7-Beta+26.4`，并在 `releases.json` 的
`gameVersions` 中同时标记 `26.4` 和 `26.4.1`。

## Maven 地址

发布到 GitHub Pages 后：

```gradle
repositories {
    maven {
        url = uri("https://366862732.github.io/DirectXmod/maven")
    }
}

dependencies {
    modImplementation "com.dx12:gl4dx12:1.7-Beta+26.3"
}
```

## 发布到 gh-pages

`dist/` 目录本身即 GitHub Pages 站点根目录。将 `dist/` 内容发布到 `gh-pages`
分支后，页面地址为 `https://366862732.github.io/DirectXmod/`，Maven 仓库地址为
`https://366862732.github.io/DirectXmod/maven/`。

可使用 Git worktree 或 orphan 分支单独维护 `gh-pages`，例如：

```powershell
git subtree push --prefix dist origin gh-pages
```

或在 GitHub 仓库的 Settings → Pages 中将 Source 设为 `gh-pages` 分支根目录。

## 第三方界面说明

主界面布局与交互参考 Reposilite 前端（Apache-2.0），图标路径来自 Heroicons
（MIT）。许可文本与归属说明见 `THIRD-PARTY-NOTICES.md` 与 `licenses/`。
