// 可自定义脚本：可直接替换实现自己的界面。
// 数据来自 ../data/releases.json（由 rebuild-maven-repo.ps1 生成，勿手动依赖其内部结构以外的东西）。
const container = document.getElementById('releases');

function formatSize(bytes) {
  if (!Number.isFinite(bytes)) return '';
  const mb = bytes / (1024 * 1024);
  return mb >= 1 ? `${mb.toFixed(1)} MB` : `${(bytes / 1024).toFixed(0)} KB`;
}

function createReleaseCard(release) {
  const card = document.createElement('article');
  card.className = 'release';

  const info = document.createElement('div');
  const title = document.createElement('h3');
  title.textContent = release.gameVersions.join(' / ');
  const meta = document.createElement('div');
  meta.className = 'meta';
  meta.textContent = `${release.modVersion} · ${release.groupId}:${release.artifactId}:${release.version} · ${formatSize(release.jar.size)}`;
  info.append(title, meta);

  const actions = document.createElement('div');
  actions.className = 'actions';

  const jar = document.createElement('a');
  jar.className = 'btn primary';
  jar.href = `./${release.jar.path}`;
  jar.textContent = '下载 JAR';

  actions.append(jar);
  if (release.sources) {
    const sources = document.createElement('a');
    sources.className = 'btn';
    sources.href = `./${release.sources.path}`;
    sources.textContent = 'Sources';
    actions.append(sources);
  }

  card.append(info, actions);
  return card;
}

async function loadReleases() {
  try {
    const response = await fetch('./data/releases.json', { cache: 'no-store' });
    if (!response.ok) throw new Error(`HTTP ${response.status}`);
    const manifest = await response.json();
    container.replaceChildren();
    for (const release of manifest.releases) {
      container.append(createReleaseCard(release));
    }
  } catch (error) {
    container.innerHTML = `<p class="hint">无法加载 data/releases.json（请通过 HTTP 访问页面）：${String(error.message ?? error)}</p>`;
  }
}

loadReleases();
