# GitHub Pages 发布说明

## 目录约定

- `maven/`：自动生成的标准 Maven 仓库；重新生成时会被整体替换，请不要把自定义界面文件放进去。
- `data/releases.json`：自动生成的版本清单，供自定义页面读取。
- `index.html`、`assets/`：可自由编辑的页面界面；重新生成 Maven 仓库时不会修改它们。
- `1.7-Beta/`：原始发布 JAR、sources 与原生 DLL 等文件，页面下载链接直接指向这里。

## 更新 Maven 仓库

在 PowerShell 中运行：

```powershell
powershell -NoProfile -ExecutionPolicy Bypass -File .\dist\rebuild-maven-repo.ps1
```

脚本会扫描 `dist\1.7-Beta\DirectXmod-<modVersion>-<gameVersion>[-sources].jar`，
重建：

- `maven/com/dx12/gl4dx12/<version>/...`
- `maven/com/dx12/gl4dx12/maven-metadata.xml`
- `data/releases.json`

Maven 版本号格式为 `<modVersion>+<主游戏版本>`，例如 `1.7-Beta+26.3`；
`26.4~26.4.1` 的 JAR 会发布为 `1.7-Beta+26.4`，并在 `releases.json` 的
`gameVersions` 中同时标记 `26.4` 和 `26.4.1`。

## Maven 地址

发布到 GitHub Pages 后：

```gradle
repositories {
    maven { url = uri("https://366862732.github.io/DirectXmod/maven") }
}

dependencies {
    modImplementation "com.dx12:gl4dx12:1.7-Beta+26.3"
}
```

## 发布到 gh-pages

`dist/` 目录本身即 GitHub Pages 站点根目录。将 `dist/` 内容发布到 `gh-pages`
分支后，页面地址为 `https://366862732.github.io/DirectXmod/`，Maven 仓库地址为
`https://366862732.github.io/DirectXmod/maven/`。
