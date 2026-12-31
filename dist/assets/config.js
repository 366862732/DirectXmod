// ============================================================================
// DirectXmod GitHub Pages 自定义配置
// 修改本文件即可调整标题、简介、链接、Logo、仓库坐标与 Maven 地址。
// 重新运行 rebuild-maven-repo.ps1 不会覆盖这里。
// ============================================================================
export const SITE_CONFIG = {
  // 页面标题（浏览器标签页、页头标题）
  title: 'DirectXmod Repository',

  // 页头下方的项目简介
  description: 'Minecraft 原生 DirectX 12 渲染后端 · 支持 1.21.11 / 26.2 / 26.3 / 26.4 / 26.4.1',

  // 组织/项目主页（Hero 中的地球图标链接）
  website: 'https://github.com/366862732/DirectXmod',
  websiteLabel: 'github.com/366862732/DirectXmod',

  // 页头右侧胶囊按钮
  topAction: {
    label: 'GitHub',
    href: 'https://github.com/366862732/DirectXmod',
  },

  // 圆形 Logo 图片路径（可替换为 ./assets/facion.png 或自己的图片）
  logo: './assets/facion.png',

  // Maven 坐标与代码片段卡片中显示的仓库信息
  repository: {
    id: 'directxmod',
    name: 'DirectXmod Repository',
    groupId: 'com.dx12',
    artifactId: 'gl4dx12',
  },

  // 生成 Maven 片段时使用的站点根地址。
  // 留空则自动使用当前页面地址；自定义域名时请改成你的站点根地址（保留末尾 /）。
  publicBaseUrl: 'https://366862732.github.io/DirectXmod/',

  // 自动生成的数据文件（由 rebuild-maven-repo.ps1 维护）
  data: {
    releases: './data/releases.json',
    repository: './data/repository.json',
  },
};
