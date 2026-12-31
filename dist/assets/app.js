// ============================================================================
// DirectXmod Repository — Reposilite 风格静态主界面逻辑
// ----------------------------------------------------------------------------
// 数据来源（由 rebuild-maven-repo.ps1 自动生成）：
//   - ./data/releases.json    版本、JAR / sources / 校验信息
//   - ./data/repository.json  文件树（用于左侧文件浏览器）
// 界面可自由修改本文件；主界面布局参考 Reposilite 前端（Apache-2.0）。
// ============================================================================

import { SITE_CONFIG } from './config.js';

const FORMATS = [
  { name: 'Maven' },
  { name: 'Gradle Kotlin' },
  { name: 'Gradle Groovy' },
  { name: 'SBT' },
];

const HASH_FILE_PATTERN = /\.(asc|md5|sha1|sha256|sha512)$/i;

const STORAGE = {
  theme: 'theme-mode',
  cardTab: 'card-tab',
  compact: 'file-browser-compact-view',
  reverseOrder: 'directxmod-adjustments-reverse-order',
  showHashFiles: 'directxmod-adjustments-show-hash-files',
};

const $ = (id) => document.getElementById(id);

const elements = {
  siteTitle: $('site-title'),
  topAction: $('top-action'),
  themeToggle: $('theme-toggle'),
  themeAuto: $('theme-auto'),
  themeSun: $('theme-sun'),
  themeMoon: $('theme-moon'),
  heroLogo: $('hero-logo'),
  heroDescription: $('hero-description'),
  heroLink: $('hero-link'),
  snippetCard: $('snippet-card'),
  snippetTitle: $('snippet-card-title'),
  snippetTabs: $('snippet-tabs'),
  snippetMobile: $('snippet-mobile'),
  snippetMobileToggle: $('snippet-mobile-toggle'),
  snippetMobileLabel: $('snippet-mobile-label'),
  snippetMobileOptions: $('snippet-mobile-options'),
  copyButton: $('copy-button'),
  copyStatus: $('copy-status'),
  copyIcon: $('copy-icon'),
  copiedIcon: $('copied-icon'),
  snippetCode: $('snippet-code'),
  snippetLinks: $('snippet-links'),
  breadcrumb: $('breadcrumb'),
  viewToggle: $('view-toggle'),
  iconViewList: $('icon-view-list'),
  iconViewGrid: $('icon-view-grid'),
  adjustmentsOpen: $('adjustments-open'),
  adjustmentsDialog: $('adjustments-dialog'),
  adjustmentsClose: $('adjustments-close'),
  reverseOrder: $('reverse-order'),
  showHashFiles: $('show-hash-files'),
  fileList: $('file-list'),
  browserStatus: $('browser-status'),
};

const themeMedia = window.matchMedia('(prefers-color-scheme: dark)');

function setHidden(element, hidden) {
  element.toggleAttribute('hidden', hidden);
}

function safeGet(key, fallback) {
  try {
    const value = localStorage.getItem(key);
    return value === null ? fallback : value;
  } catch (error) {
    return fallback;
  }
}

function safeSet(key, value) {
  try {
    localStorage.setItem(key, value);
  } catch (error) {
    // localStorage 不可用时忽略持久化，不影响交互。
  }
}

const savedTab = safeGet(STORAGE.cardTab, 'Maven');
const savedTheme = safeGet(STORAGE.theme, 'auto');

const state = {
  themeMode: ['auto', 'light', 'dark'].includes(savedTheme) ? savedTheme : 'auto',
  cardTab: FORMATS.some((format) => format.name === savedTab) ? savedTab : 'Maven',
  compact: safeGet(STORAGE.compact, 'false') === 'true',
  reverseOrder: safeGet(STORAGE.reverseOrder, 'false') === 'true',
  showHashFiles: safeGet(STORAGE.showHashFiles, 'false') === 'true',
  releases: [],
  repositoryFiles: [],
  tree: null,
  currentPath: '',
  loading: true,
  error: null,
  mobileMenuOpen: false,
  currentSnippetText: '',
  copyResetTimer: null,
};

/* -------------------------------------------------------------------------- */
/* 配置与主题                                                                  */
/* -------------------------------------------------------------------------- */

function applyConfig() {
  document.title = SITE_CONFIG.title;
  const metaDescription = document.querySelector('meta[name="description"]');
  if (metaDescription) metaDescription.content = SITE_CONFIG.description;

  elements.siteTitle.textContent = SITE_CONFIG.title;
  elements.heroDescription.textContent = SITE_CONFIG.description;
  elements.heroLink.href = SITE_CONFIG.website;
  elements.heroLink.textContent = SITE_CONFIG.websiteLabel;
  elements.heroLogo.src = SITE_CONFIG.logo;
  elements.heroLogo.alt = `${SITE_CONFIG.title} logo`;

  if (SITE_CONFIG.topAction) {
    elements.topAction.textContent = SITE_CONFIG.topAction.label;
    elements.topAction.href = SITE_CONFIG.topAction.href;
  }
}

function resolvedTheme() {
  if (state.themeMode === 'auto') {
    return themeMedia.matches ? 'dark' : 'light';
  }
  return state.themeMode;
}

function applyTheme() {
  const dark = resolvedTheme() === 'dark';
  document.documentElement.classList.toggle('dark', dark);

  const labels = { auto: '自动', light: '浅色', dark: '深色' };
  const label = `当前主题：${labels[state.themeMode] || state.themeMode}（点击切换）`;
  elements.themeToggle.setAttribute('aria-label', label);
  elements.themeToggle.title = label;

  setHidden(elements.themeAuto, state.themeMode !== 'auto');
  setHidden(elements.themeSun, state.themeMode !== 'light');
  setHidden(elements.themeMoon, state.themeMode !== 'dark');
}

function cycleTheme() {
  const next = { auto: 'light', light: 'dark', dark: 'auto' };
  state.themeMode = next[state.themeMode] || 'auto';
  safeSet(STORAGE.theme, state.themeMode);
  applyTheme();
}

/* -------------------------------------------------------------------------- */
/* 路由与路径                                                                  */
/* -------------------------------------------------------------------------- */

function getPathFromHash() {
  const raw = window.location.hash.replace(/^#\/?/, '').replace(/^\/+|\/+$/g, '');
  if (!raw) return '';
  return raw
    .split('/')
    .filter(Boolean)
    .map((segment) => {
      try {
        return decodeURIComponent(segment);
      } catch (error) {
        return segment;
      }
    })
    .join('/');
}

function hashForPath(path) {
  if (!path) return '#/';
  return '#/' + path.split('/').filter(Boolean).map(encodeURIComponent).join('/') + '/';
}

function fileHref(path) {
  return './' + path.split('/').filter(Boolean).map(encodeURIComponent).join('/');
}

/* -------------------------------------------------------------------------- */
/* 数据加载与目录树                                                            */
/* -------------------------------------------------------------------------- */

async function fetchJson(url) {
  const response = await fetch(url, { cache: 'no-store' });
  if (!response.ok) {
    throw new Error(`HTTP ${response.status}`);
  }
  return response.json();
}

function buildTree(files) {
  const root = { type: 'DIRECTORY', name: '', path: '', children: new Map() };

  for (const file of files) {
    if (!file || typeof file.path !== 'string') continue;
    const parts = file.path.split('/').filter(Boolean);
    if (parts.length === 0) continue;

    let directory = root;
    for (let index = 0; index < parts.length - 1; index += 1) {
      const name = parts[index];
      const dirPath = parts.slice(0, index + 1).join('/');
      if (!directory.children.has(name)) {
        directory.children.set(name, {
          type: 'DIRECTORY',
          name,
          path: dirPath,
          children: new Map(),
        });
      }
      directory = directory.children.get(name);
    }

    const name = parts[parts.length - 1];
    directory.children.set(name, {
      type: 'FILE',
      name,
      path: parts.join('/'),
      size: Number.isFinite(file.size) ? file.size : 0,
      modified: file.modified || '',
    });
  }

  return root;
}

function findDirectory(path) {
  if (!state.tree) return null;
  if (!path) return state.tree;

  let node = state.tree;
  for (const segment of path.split('/')) {
    if (!node.children || !node.children.has(segment)) return null;
    node = node.children.get(segment);
    if (node.type !== 'DIRECTORY') return null;
  }
  return node;
}

async function loadData() {
  state.loading = true;
  state.error = null;
  renderBrowser();

  try {
    const [releaseManifest, repositoryManifest] = await Promise.all([
      fetchJson(SITE_CONFIG.data.releases),
      fetchJson(SITE_CONFIG.data.repository),
    ]);

    state.releases = Array.isArray(releaseManifest.releases) ? releaseManifest.releases : [];
    state.repositoryFiles = Array.isArray(repositoryManifest.files) ? repositoryManifest.files : [];
    state.tree = buildTree(state.repositoryFiles);
    state.loading = false;

    renderSnippetCard();
    renderBrowser();
  } catch (error) {
    state.loading = false;
    state.error = window.location.protocol === 'file:'
      ? '无法加载仓库数据：请通过 HTTP 服务访问页面，而不是直接双击 index.html。'
      : `无法加载仓库数据：${String(error && error.message ? error.message : error)}`;
    renderBrowser();
  }
}

/* -------------------------------------------------------------------------- */
/* 代码片段卡片                                                                */
/* -------------------------------------------------------------------------- */

function getMavenUrl() {
  const configured = (SITE_CONFIG.publicBaseUrl || '').trim();
  let base;
  if (configured) {
    base = new URL(configured, window.location.href).href;
  } else {
    base = new URL('./', window.location.href).href;
  }
  if (!base.endsWith('/')) base += '/';
  return new URL('maven/', base).href.replace(/\/$/, '');
}

function toGradleId(id) {
  const joined = String(id)
    .split(/[-_]+/)
    .filter(Boolean)
    .map((part) => part.charAt(0).toUpperCase() + part.slice(1))
    .join('');
  if (!joined) return String(id);
  return joined.charAt(0).toLowerCase() + joined.slice(1);
}

const token = (cls, text) => ({ cls, text });
const plain = (text) => token('', text);
const bracket = (text) => token('tok-bracket', text);
const tag = (text) => token('tok-tag', text);
const stringToken = (text) => token('tok-string', `"${text}"`);

function xmlLeaf(indent, tagName, value) {
  return [
    plain(indent),
    bracket('<'), tag(tagName), bracket('>'),
    plain(value),
    bracket('</'), tag(tagName), bracket('>'),
  ];
}

function buildRepositorySnippet(formatName) {
  const { id, name } = SITE_CONFIG.repository;
  const domain = getMavenUrl();

  if (formatName === 'Maven') {
    return [
      [bracket('<'), tag('repository'), bracket('>')],
      xmlLeaf('  ', 'id', id),
      xmlLeaf('  ', 'name', name),
      xmlLeaf('  ', 'url', domain),
      [bracket('</'), tag('repository'), bracket('>')],
    ];
  }

  if (formatName === 'Gradle Groovy') {
    return [
      [plain('maven '), bracket('{')],
      [plain('    name '), stringToken(toGradleId(id))],
      [plain('    url '), stringToken(domain)],
      [bracket('}')],
    ];
  }

  if (formatName === 'Gradle Kotlin') {
    return [
      [plain('maven '), bracket('{')],
      [plain('    name = '), stringToken(toGradleId(id))],
      [plain('    url = uri'), bracket('('), stringToken(domain), bracket(')')],
      [bracket('}')],
    ];
  }

  return [
    [plain('resolvers +=')],
    [plain('  '), stringToken(id)],
    [plain('     at '), stringToken(domain)],
  ];
}

function buildArtifactSnippet(formatName, release) {
  const groupId = release.groupId || (release.maven && release.maven.groupId) || SITE_CONFIG.repository.groupId;
  const artifactId = release.artifactId || (release.maven && release.maven.artifactId) || SITE_CONFIG.repository.artifactId;
  const version = (release.maven && release.maven.version) || release.version;
  const coords = `${groupId}:${artifactId}:${version}`;

  if (formatName === 'Maven') {
    return [
      [bracket('<'), tag('dependency'), bracket('>')],
      xmlLeaf('  ', 'groupId', groupId),
      xmlLeaf('  ', 'artifactId', artifactId),
      xmlLeaf('  ', 'version', version),
      [bracket('</'), tag('dependency'), bracket('>')],
    ];
  }

  if (formatName === 'Gradle Kotlin') {
    return [[plain('implementation'), bracket('('), stringToken(coords), bracket(')')]];
  }

  if (formatName === 'Gradle Groovy') {
    return [[plain('implementation '), stringToken(coords)]];
  }

  return [[stringToken(groupId), plain(' % '), stringToken(artifactId), plain(' % '), stringToken(version)]];
}

function getActiveFormat() {
  return FORMATS.find((format) => format.name === state.cardTab) || FORMATS[0];
}

function getArtifactContext() {
  const repository = SITE_CONFIG.repository;
  const groupPath = repository.groupId.split('.').join('/');
  const artifactBase = `maven/${groupPath}/${repository.artifactId}`;
  const currentPath = state.currentPath;

  if (currentPath === artifactBase) {
    const latest = state.releases[state.releases.length - 1];
    return latest ? latest : null;
  }

  if (currentPath.startsWith(`${artifactBase}/`)) {
    const remainder = currentPath.slice(artifactBase.length + 1);
    const versionSegment = remainder.split('/')[0];
    const release = state.releases.find((item) => {
      const version = (item.maven && item.maven.version) || item.version;
      return version === versionSegment;
    });
    return release || null;
  }

  return null;
}

function updateSnippetTabUi() {
  const format = getActiveFormat();

  elements.snippetTabs.querySelectorAll('.snippet-tab').forEach((button) => {
    const active = button.dataset.format === format.name;
    button.classList.toggle('is-active', active);
    button.setAttribute('aria-selected', String(active));
  });

  elements.snippetMobileOptions.querySelectorAll('.snippet-mobile-option').forEach((button) => {
    button.classList.toggle('is-active', button.dataset.format === format.name);
  });

  elements.snippetMobileLabel.textContent = format.name;
  updateMobileMenuUi();
}

function updateMobileMenuUi() {
  setHidden(elements.snippetMobileOptions, !state.mobileMenuOpen);
  elements.snippetMobileToggle.setAttribute('aria-expanded', String(state.mobileMenuOpen));
}

function initSnippetTabs() {
  for (const format of FORMATS) {
    const button = document.createElement('button');
    button.type = 'button';
    button.className = 'snippet-tab';
    button.setAttribute('role', 'tab');
    button.dataset.format = format.name;
    button.textContent = format.name;
    button.addEventListener('click', () => selectCardTab(format.name));
    elements.snippetTabs.append(button);

    const listItem = document.createElement('li');
    const option = document.createElement('button');
    option.type = 'button';
    option.className = 'snippet-mobile-option';
    option.dataset.format = format.name;
    option.textContent = format.name;
    option.addEventListener('click', () => {
      selectCardTab(format.name);
      state.mobileMenuOpen = false;
      updateMobileMenuUi();
    });
    listItem.append(option);
    elements.snippetMobileOptions.append(listItem);
  }
}

function selectCardTab(name) {
  if (!FORMATS.some((format) => format.name === name)) return;
  state.cardTab = name;
  safeSet(STORAGE.cardTab, name);
  state.mobileMenuOpen = false;
  renderSnippetCard();
}

function resetCopyState() {
  if (state.copyResetTimer) {
    window.clearTimeout(state.copyResetTimer);
    state.copyResetTimer = null;
  }
  setCopiedState(false);
}

function setCopiedState(copied) {
  elements.copyButton.classList.remove('is-copy-failed');
  elements.copyButton.classList.toggle('is-copied', copied);
  setHidden(elements.copyStatus, !copied);
  elements.copyStatus.textContent = copied ? 'Copied' : '';
  setHidden(elements.copyIcon, copied);
  setHidden(elements.copiedIcon, !copied);
  const label = copied ? 'Snippet copied' : 'Copy snippet';
  elements.copyButton.setAttribute('aria-label', label);
  elements.copyButton.title = label;
}

function showCopyFailure() {
  elements.copyButton.classList.remove('is-copied');
  elements.copyButton.classList.add('is-copy-failed');
  setHidden(elements.copyStatus, false);
  elements.copyStatus.textContent = 'Copy failed';
  setHidden(elements.copyIcon, false);
  setHidden(elements.copiedIcon, true);
  elements.copyButton.setAttribute('aria-label', 'Copy failed');
  elements.copyButton.title = 'Copy failed';
  if (state.copyResetTimer) window.clearTimeout(state.copyResetTimer);
  state.copyResetTimer = window.setTimeout(() => {
    state.copyResetTimer = null;
    setCopiedState(false);
  }, 2000);
}

function legacyCopyText(text) {
  const textarea = document.createElement('textarea');
  textarea.value = text;
  textarea.setAttribute('readonly', '');
  textarea.style.position = 'fixed';
  textarea.style.top = '0';
  textarea.style.left = '-9999px';
  textarea.style.opacity = '0';
  textarea.style.pointerEvents = 'none';
  document.body.append(textarea);
  textarea.focus();
  textarea.select();
  textarea.setSelectionRange(0, textarea.value.length);
  let copied = false;
  try {
    copied = document.execCommand('copy');
  } finally {
    textarea.remove();
  }
  return copied;
}

async function copySnippet() {
  const text = state.currentSnippetText || '';
  if (!text) return;

  // 先执行同步复制，避免 await 导致用户手势失效；失败后再尝试 Clipboard API。
  let copied = false;
  try {
    copied = legacyCopyText(text);
  } catch (error) {
    copied = false;
  }

  if (!copied && navigator.clipboard && window.isSecureContext) {
    try {
      await navigator.clipboard.writeText(text);
      copied = true;
    } catch (error) {
      copied = false;
    }
  }

  if (!copied) {
    showCopyFailure();
    return;
  }

  setCopiedState(true);
  if (state.copyResetTimer) window.clearTimeout(state.copyResetTimer);
  state.copyResetTimer = window.setTimeout(() => {
    state.copyResetTimer = null;
    setCopiedState(false);
  }, 2000);
}

function renderSnippetLinks(release) {
  elements.snippetLinks.replaceChildren();

  if (!release) {
    setHidden(elements.snippetLinks, true);
    return;
  }

  const gameVersions = Array.isArray(release.gameVersions) ? release.gameVersions : [];
  const label = document.createElement('span');
  label.className = 'snippet-links-label';
  label.textContent = gameVersions.length > 0
    ? `Minecraft ${gameVersions.join(' / ')}`
    : 'Maven artifact';
  elements.snippetLinks.append(label);

  if (release.jar && release.jar.path) {
    const jarLink = document.createElement('a');
    jarLink.href = fileHref(release.jar.path);
    jarLink.target = '_blank';
    jarLink.rel = 'noopener noreferrer';
    jarLink.textContent = 'Download JAR';
    elements.snippetLinks.append(jarLink);
  }

  if (release.sources && release.sources.path) {
    const sourcesLink = document.createElement('a');
    sourcesLink.href = fileHref(release.sources.path);
    sourcesLink.target = '_blank';
    sourcesLink.rel = 'noopener noreferrer';
    sourcesLink.textContent = 'Sources';
    elements.snippetLinks.append(sourcesLink);
  }

  setHidden(elements.snippetLinks, false);
}

function renderSnippetCard() {
  resetCopyState();

  const release = getArtifactContext();
  elements.snippetTitle.textContent = release ? 'Artifact details' : 'Repository details';

  updateSnippetTabUi();
  const format = getActiveFormat();
  const lines = release
    ? buildArtifactSnippet(format.name, release)
    : buildRepositorySnippet(format.name);

  const plainText = lines.map((line) => line.map((part) => part.text).join('')).join('\n');
  state.currentSnippetText = plainText;

  const code = document.createElement('code');
  lines.forEach((line, lineIndex) => {
    line.forEach((part) => {
      const span = document.createElement('span');
      if (part.cls) span.className = part.cls;
      span.textContent = part.text;
      code.append(span);
    });
    if (lineIndex < lines.length - 1) {
      code.append(document.createTextNode('\n'));
    }
  });
  elements.snippetCode.replaceChildren(code);
  elements.snippetCode.scrollLeft = 0;

  renderSnippetLinks(release);
}

/* -------------------------------------------------------------------------- */
/* 文件浏览器                                                                  */
/* -------------------------------------------------------------------------- */

function formatBytes(bytes) {
  if (!Number.isFinite(bytes)) return '';
  if (bytes === 0) return '0 B';
  const units = ['B', 'kB', 'MB', 'GB', 'TB'];
  const exponent = Math.min(Math.floor(Math.log(bytes) / Math.log(1000)), units.length - 1);
  const value = bytes / Math.pow(1000, exponent);
  if (exponent === 0) return `${Math.round(value)} B`;
  const digits = Math.max(0, 2 - Math.floor(Math.log10(value)));
  return `${value.toFixed(digits)} ${units[exponent]}`;
}

function updateDocumentTitle() {
  document.title = state.currentPath
    ? `${state.currentPath}/ · ${SITE_CONFIG.title}`
    : SITE_CONFIG.title;
}

function renderBreadcrumbs() {
  const segments = state.currentPath ? state.currentPath.split('/') : [];
  const fragment = document.createDocumentFragment();

  const indexLink = document.createElement('a');
  indexLink.href = '#/';
  indexLink.textContent = 'Index of ';
  fragment.append(indexLink);

  if (segments.length === 0) {
    const rootLink = document.createElement('a');
    rootLink.href = '#/';
    rootLink.textContent = '/';
    rootLink.setAttribute('aria-label', 'Root directory');
    rootLink.setAttribute('aria-current', 'page');
    fragment.append(rootLink);
  } else {
    const rootLink = document.createElement('a');
    rootLink.href = '#/';
    rootLink.textContent = '/';
    rootLink.setAttribute('aria-label', 'Root directory');
    fragment.append(rootLink);

    segments.forEach((segment, index) => {
      const crumbPath = segments.slice(0, index + 1).join('/');
      const isLast = index === segments.length - 1;
      const link = document.createElement('a');
      link.href = hashForPath(crumbPath);
      link.textContent = isLast ? segment : `${segment}/`;
      link.setAttribute('aria-label', isLast ? segment : `${segment} directory`);
      if (isLast) link.setAttribute('aria-current', 'page');
      fragment.append(link);
    });
  }

  const parentPath = segments.slice(0, -1).join('/');
  const upLink = document.createElement('a');
  upLink.className = 'breadcrumb-up';
  upLink.href = hashForPath(parentPath);
  upLink.textContent = ' ⤴ ';
  upLink.setAttribute('aria-label', 'Go to parent directory');
  upLink.title = 'Go to parent directory';
  fragment.append(upLink);

  elements.breadcrumb.replaceChildren(fragment);
}

function compareNames(a, b) {
  return a.localeCompare(b, undefined, { numeric: true, sensitivity: 'base' });
}

function getVisibleEntries(directory) {
  const entries = Array.from(directory.children.values()).filter((entry) => {
    if (state.showHashFiles) return true;
    if (entry.type === 'DIRECTORY') return true;
    return !HASH_FILE_PATTERN.test(entry.name);
  });

  const directories = entries
    .filter((entry) => entry.type === 'DIRECTORY')
    .sort((a, b) => compareNames(a.name, b.name));

  const files = entries.filter((entry) => entry.type === 'FILE');
  if (state.reverseOrder) {
    files.sort((a, b) => {
      const timeA = Date.parse(a.modified || '') || 0;
      const timeB = Date.parse(b.modified || '') || 0;
      if (timeA !== timeB) return timeB - timeA;
      return compareNames(a.name, b.name);
    });
  } else {
    files.sort((a, b) => compareNames(a.name, b.name));
  }

  return directories.concat(files);
}

function createSkeletonRows() {
  const widths = ['11rem', '7rem', '14rem', '9rem', '12rem'];
  return widths.map((width) => {
    const item = document.createElement('li');
    const row = document.createElement('div');
    row.className = `entry ${state.compact ? 'entry--compact' : 'entry--detailed'} entry--skeleton`;
    row.setAttribute('aria-hidden', 'true');

    const main = document.createElement('span');
    main.className = 'entry-main skeleton-bars';
    const dot = document.createElement('span');
    dot.className = 'skeleton-dot';
    const nameBar = document.createElement('span');
    nameBar.className = 'skeleton-bar';
    nameBar.style.width = width;
    main.append(dot, nameBar);

    const details = document.createElement('span');
    details.className = 'entry-details skeleton-bars';
    const sizeBar = document.createElement('span');
    sizeBar.className = 'skeleton-bar skeleton-bar-size';
    details.append(sizeBar);

    row.append(main, details);
    item.append(row);
    return item;
  });
}

function createEntryElement(entry) {
  const item = document.createElement('li');
  const isDirectory = entry.type === 'DIRECTORY';
  const link = document.createElement('a');
  link.className = `entry ${state.compact ? 'entry--compact' : 'entry--detailed'}`;

  if (isDirectory) {
    link.href = hashForPath(entry.path);
    link.setAttribute('aria-label', `Open ${entry.name} directory`);
  } else {
    link.href = fileHref(entry.path);
    link.target = '_blank';
    link.rel = 'noopener noreferrer';
    link.setAttribute('aria-label', `Download ${entry.name}`);
  }

  const main = document.createElement('span');
  main.className = 'entry-main';

  const dot = document.createElement('span');
  dot.className = `entry-dot ${isDirectory ? 'entry-dot--dir' : 'entry-dot--file'}`;
  dot.setAttribute('aria-hidden', 'true');

  const name = document.createElement('span');
  name.className = 'entry-name';
  name.textContent = entry.name;

  main.append(dot, name);

  const details = document.createElement('span');
  details.className = 'entry-details';
  if (!isDirectory) {
    const size = document.createElement('span');
    size.className = 'entry-size';
    size.textContent = formatBytes(entry.size);
    details.append(size);
  }

  link.append(main, details);
  item.append(link);
  return item;
}

function renderStatus(message, options = {}) {
  const status = elements.browserStatus;
  status.replaceChildren();

  if (!message) {
    setHidden(status, true);
    return;
  }

  setHidden(status, false);
  const paragraph = document.createElement('p');
  paragraph.textContent = message;
  status.append(paragraph);

  if (options.retry) {
    const retryButton = document.createElement('button');
    retryButton.type = 'button';
    retryButton.className = 'status-action';
    retryButton.textContent = 'Retry';
    retryButton.addEventListener('click', () => loadData());
    status.append(retryButton);
  }

  if (options.backToRoot) {
    const rootLink = document.createElement('a');
    rootLink.className = 'status-action';
    rootLink.href = '#/';
    rootLink.textContent = 'Back to root';
    status.append(rootLink);
  }
}

function renderBrowser() {
  renderBreadcrumbs();
  updateDocumentTitle();

  elements.viewToggle.setAttribute('aria-pressed', String(state.compact));
  const viewLabel = state.compact ? 'Use detailed file view' : 'Use compact file view';
  elements.viewToggle.title = viewLabel;
  elements.viewToggle.setAttribute('aria-label', viewLabel);
  setHidden(elements.iconViewGrid, !state.compact);
  setHidden(elements.iconViewList, state.compact);

  elements.fileList.classList.toggle('is-compact', state.compact);
  elements.fileList.setAttribute('aria-busy', String(state.loading));

  if (state.loading) {
    elements.fileList.replaceChildren(...createSkeletonRows());
    renderStatus('');
    return;
  }

  if (state.error) {
    elements.fileList.replaceChildren();
    renderStatus(state.error, { retry: true });
    return;
  }

  const directory = findDirectory(state.currentPath);
  if (!directory) {
    elements.fileList.replaceChildren();
    renderStatus('Directory not found', { backToRoot: true });
    return;
  }

  const entries = getVisibleEntries(directory);
  elements.fileList.replaceChildren(...entries.map(createEntryElement));

  if (entries.length === 0) {
    renderStatus('Directory is empty');
  } else {
    renderStatus('');
  }
}

function toggleCompactView() {
  state.compact = !state.compact;
  safeSet(STORAGE.compact, String(state.compact));
  renderBrowser();
}

/* -------------------------------------------------------------------------- */
/* 设置弹窗与事件                                                              */
/* -------------------------------------------------------------------------- */

function openAdjustments() {
  elements.reverseOrder.checked = state.reverseOrder;
  elements.showHashFiles.checked = state.showHashFiles;
  if (typeof elements.adjustmentsDialog.showModal === 'function') {
    if (!elements.adjustmentsDialog.open) {
      elements.adjustmentsDialog.showModal();
    }
  } else {
    elements.adjustmentsDialog.setAttribute('open', '');
  }
}

function closeAdjustments() {
  if (typeof elements.adjustmentsDialog.close === 'function') {
    if (elements.adjustmentsDialog.open) {
      elements.adjustmentsDialog.close();
    }
  } else {
    elements.adjustmentsDialog.removeAttribute('open');
  }
}

function handleRouteChange() {
  const nextPath = getPathFromHash();
  const changed = nextPath !== state.currentPath;
  state.currentPath = nextPath;
  state.mobileMenuOpen = false;
  updateMobileMenuUi();
  renderSnippetCard();
  renderBrowser();
  if (changed) {
    window.scrollTo({ top: 0, behavior: 'auto' });
  }
}

function initEvents() {
  elements.themeToggle.addEventListener('click', cycleTheme);

  const onThemeChange = () => {
    if (state.themeMode === 'auto') applyTheme();
  };
  if (typeof themeMedia.addEventListener === 'function') {
    themeMedia.addEventListener('change', onThemeChange);
  } else if (typeof themeMedia.addListener === 'function') {
    themeMedia.addListener(onThemeChange);
  }

  elements.viewToggle.addEventListener('click', toggleCompactView);
  elements.adjustmentsOpen.addEventListener('click', openAdjustments);
  elements.adjustmentsClose.addEventListener('click', closeAdjustments);

  elements.adjustmentsDialog.addEventListener('click', (event) => {
    if (event.target === elements.adjustmentsDialog) closeAdjustments();
  });

  elements.reverseOrder.addEventListener('change', () => {
    state.reverseOrder = elements.reverseOrder.checked;
    safeSet(STORAGE.reverseOrder, String(state.reverseOrder));
    renderBrowser();
  });

  elements.showHashFiles.addEventListener('change', () => {
    state.showHashFiles = elements.showHashFiles.checked;
    safeSet(STORAGE.showHashFiles, String(state.showHashFiles));
    renderBrowser();
  });

  elements.copyButton.addEventListener('click', copySnippet);

  elements.snippetMobileToggle.addEventListener('click', (event) => {
    event.stopPropagation();
    state.mobileMenuOpen = !state.mobileMenuOpen;
    updateMobileMenuUi();
  });

  document.addEventListener('click', (event) => {
    if (state.mobileMenuOpen && !elements.snippetMobile.contains(event.target)) {
      state.mobileMenuOpen = false;
      updateMobileMenuUi();
    }
  });

  document.addEventListener('keydown', (event) => {
    if (event.key === 'Escape' && state.mobileMenuOpen) {
      state.mobileMenuOpen = false;
      updateMobileMenuUi();
    }
  });

  window.addEventListener('hashchange', handleRouteChange);
}

/* -------------------------------------------------------------------------- */
/* 启动                                                                        */
/* -------------------------------------------------------------------------- */

function init() {
  applyConfig();
  applyTheme();
  initSnippetTabs();
  initEvents();

  state.currentPath = getPathFromHash();
  renderSnippetCard();
  renderBrowser();
  loadData();
}

init();
