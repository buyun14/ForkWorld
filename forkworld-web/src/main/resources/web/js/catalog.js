import { $, state } from './state.js';
import { toast } from './ui.js';
import { api, authHeaders, authQuery } from './api.js';
import { fmtTime } from './utils.js';

export const names = typeof ForkWorldNames !== 'undefined' ? ForkWorldNames : globalThis.ForkWorldNames;
export const itemIcons = new Map();
export const serverIconIds = new Set();
export const dimensionLabel = (id) => names.label('dimension', id);

const NAME_KEY = 'forkworld.registry.v1';
const CLEARED_KEY = 'forkworld.catalog.cleared';
const IDB_NAME = 'forkworld-catalog-v1';
const IDB_STORE = 'kv';
const IDB_KEY = 'catalog';

let serverCatalogFetched = false;
let assetRevision = '';
let lastLoadedRevision = null;
let refreshCallback = null;
let scanCallback = null;

export function setCatalogRefreshCallback(fn) {
  refreshCallback = fn;
}

export function setAssetScanCallback(fn) {
  scanCallback = fn;
}

export function iconSrc(itemId) {
  if (!itemId) return null;
  const local = itemIcons.get(itemId);
  if (local) return 'data:image/png;base64,' + local;
  if (serverIconIds.has(itemId)) {
    return (
      '/api/assets/icon?id=' +
      encodeURIComponent(itemId) +
      (assetRevision ? '&v=' + encodeURIComponent(assetRevision) : '') +
      authQuery()
    );
  }
  return null;
}

function openDb() {
  return new Promise((resolve, reject) => {
    if (typeof indexedDB === 'undefined') return reject(Error('No IndexedDB'));
    const req = indexedDB.open(IDB_NAME, 1);
    req.onupgradeneeded = () => {
      const db = req.result;
      if (!db.objectStoreNames.contains(IDB_STORE)) db.createObjectStore(IDB_STORE);
    };
    req.onsuccess = () => resolve(req.result);
    req.onerror = () => reject(req.error);
  });
}

async function idbGet() {
  const db = await openDb();
  try {
    return await new Promise((resolve, reject) => {
      const tx = db.transaction(IDB_STORE, 'readonly');
      const req = tx.objectStore(IDB_STORE).get(IDB_KEY);
      req.onsuccess = () => resolve(req.result || null);
      req.onerror = () => reject(req.error);
    });
  } finally {
    db.close();
  }
}

async function idbPut(value) {
  const db = await openDb();
  try {
    await new Promise((resolve, reject) => {
      const tx = db.transaction(IDB_STORE, 'readwrite');
      const req = tx.objectStore(IDB_STORE).put(value, IDB_KEY);
      req.onsuccess = () => resolve();
      req.onerror = () => reject(req.error);
    });
  } finally {
    db.close();
  }
}

async function idbClear() {
  const db = await openDb();
  try {
    await new Promise((resolve, reject) => {
      const tx = db.transaction(IDB_STORE, 'readwrite');
      const req = tx.objectStore(IDB_STORE).delete(IDB_KEY);
      req.onsuccess = () => resolve();
      req.onerror = () => reject(req.error);
    });
  } finally {
    db.close();
  }
}

function ingestIcons(iconsObj) {
  let count = 0;
  for (const [id, png] of Object.entries(iconsObj || {})) {
    if (typeof png === 'string' && png.length <= 44000 && /^iVBORw0KGgo[A-Za-z0-9+/=]+$/.test(png)) {
      itemIcons.set(id, png);
      count++;
    }
  }
  return count;
}

export function showNameCount() {
  const el = $('catalogCount');
  if (el) el.textContent = '本地导入 ' + names.count() + ' 个名称 · ' + itemIcons.size + ' 个图标';
}

export function updateServerAssetUi(status) {
  const info = $('serverAssetInfo');
  if (!info) return;
  if (!status) {
    info.textContent = '未连接服务端资源索引';
    return;
  }
  const parts = [];
  if (status.nameCount || status.iconCount || status.colorCount) {
    parts.push(
      `名称 ${status.nameCount || 0} · 图标 ${status.iconCount || 0} · 地形色 ${status.colorCount || 0}`,
    );
  } else {
    parts.push(status.enabled ? '尚未扫描模组资源' : '离线模式（启动时传入 --mods 可启用扫描）');
  }
  if (status.customNameCount || status.customIconCount) {
    parts.push(`补充 ${status.customNameCount || 0} 名 / ${status.customIconCount || 0} 图标`);
  }
  if (status.scannedAtMillis) {
    parts.push('更新于 ' + fmtTime(status.scannedAtMillis));
  }
  if (status.stale) {
    parts.push('模组有变动，建议更新');
  }
  info.textContent = parts.join('\n');
  const scanBtn = $('btnScanAssets');
  const fullBtn = $('btnScanAssetsFull');
  const clearCustomBtn = $('btnClearServerCustom');
  if (scanBtn) scanBtn.hidden = !status.enabled;
  if (fullBtn) fullBtn.hidden = !status.enabled;
  if (clearCustomBtn) clearCustomBtn.hidden = !(status.customNameCount || status.customIconCount);
}

export async function loadServerAssets(force = false) {
  const rev = state.assets?.revision || '';
  if (!force && lastLoadedRevision === rev) return;
  try {
    const data = await api('/api/assets/names');
    assetRevision = data.revision || rev;
    lastLoadedRevision = assetRevision;
    const c = names.ingest(data);
    serverIconIds.clear();
    for (const id of data.iconIds || []) serverIconIds.add(id);
    if (c || serverIconIds.size || force) {
      updateDimensions();
      document.querySelectorAll('[data-resource]').forEach(updateLabel);
      $('profile')?.querySelectorAll('.stackName').forEach(updateIcon);
      if (refreshCallback) refreshCallback();
    }
  } catch {
    // Asset names are optional enhancement; ignore fetch errors silently.
  }
}

export function updateLabel(node) {
  const { kind, resource } = node.dataset;
  if (!kind || !resource) return;
  const translated = names.name(kind, resource);
  node.textContent = (translated || resource) + (node.dataset.suffix || '');
  if (translated && translated !== resource) {
    const key = document.createElement('span');
    key.className = 'registryId';
    key.textContent = resource;
    node.append(key);
  }
}

export function resourceLabel(kind, resource) {
  const node = document.createElement('span');
  node.dataset.kind = kind;
  node.dataset.resource = resource;
  updateLabel(node);
  return node;
}

export function updateIcon(node) {
  const existing = node.querySelector('img');
  if (existing) existing.remove();
  const src = iconSrc(node.dataset.resource);
  if (src) {
    const image = document.createElement('img');
    image.src = src;
    image.alt = '';
    image.loading = 'lazy';
    node.prepend(image);
  }
}

export function updateDimensions() {
  const sel = $('selectDim');
  if (!sel) return;
  sel.replaceChildren(...state.dimensions.map((d) => new Option(dimensionLabel(d.dimension), d.dimension)));
  sel.value = state.dim;
}

async function persistCatalog() {
  const remember = $('rememberNames')?.checked;
  if (!remember) {
    try { localStorage.removeItem(NAME_KEY); } catch { /* ignore */ }
    try { await idbClear(); } catch { /* ignore */ }
    return;
  }
  const exported = names.exportNames();
  const icons = Object.fromEntries(itemIcons.entries());
  try {
    await idbPut({ names: exported, icons });
    try { localStorage.removeItem(NAME_KEY); } catch { /* ignore */ }
  } catch {
    // Graceful fallback to localStorage for names only
    try {
      localStorage.setItem(NAME_KEY, JSON.stringify(exported));
    } catch {
      toast('浏览器存储不可用或空间不足，本次更改未保存');
    }
  }
}

export async function refreshNames() {
  await persistCatalog();
  showNameCount();
  updateDimensions();
  document.querySelectorAll('[data-resource]').forEach(updateLabel);
  $('profile')?.querySelectorAll('.stackName').forEach(updateIcon);
  $('profile')?.querySelector('.itemSearch')?.dispatchEvent(new Event('input'));
  if (refreshCallback) refreshCallback();
}

export async function loadServerCatalogIfNeeded() {
  if (!state.hasServerCatalog || serverCatalogFetched) return;
  try {
    if (localStorage.getItem(CLEARED_KEY) === '1') return;
  } catch { /* ignore */ }
  if (names.count() > 0 || itemIcons.size > 0) return;
  serverCatalogFetched = true;
  try {
    const data = await api('/api/catalog');
    const c = names.ingest(data);
    const ic = ingestIcons(data.icons);
    if (c || ic) {
      showNameCount();
      updateDimensions();
      document.querySelectorAll('[data-resource]').forEach(updateLabel);
      if (refreshCallback) refreshCallback();
    }
  } catch {
    // Server catalog is strictly optional; ignore failures silently.
  }
}

export function initCatalogUi() {
  // Fast synchronous fallback load from localStorage
  try {
    const saved = localStorage.getItem(NAME_KEY);
    if (saved) {
      names.ingest(JSON.parse(saved));
      $('rememberNames').checked = true;
    }
  } catch { /* ignore */ }
  showNameCount();

  // Async restore from IndexedDB (names + icons)
  idbGet()
    .then((saved) => {
      if (saved && typeof saved === 'object') {
        if (saved.names) names.ingest(saved.names);
        if (saved.icons) ingestIcons(saved.icons);
        $('rememberNames').checked = true;
        showNameCount();
        updateDimensions();
        document.querySelectorAll('[data-resource]').forEach(updateLabel);
        if (refreshCallback) refreshCallback();
      }
    })
    .catch(() => { /* IndexedDB may be disabled in private contexts */ });

  $('rememberNames').onchange = () => {
    persistCatalog();
  };
  $('btnScanAssets')?.addEventListener('click', () => scanCallback && scanCallback(false));
  $('btnScanAssetsFull')?.addEventListener('click', () => scanCallback && scanCallback(true));
  $('btnUploadServerCatalog')?.addEventListener('click', () => $('serverCatalogInput')?.click());
  $('serverCatalogInput')?.addEventListener('change', async (e) => {
    const file = e.target.files?.[0];
    if (!file) return;
    try {
      if (file.size > 32 * 1024 * 1024) throw Error('服务端补充图鉴上限为 32 MiB');
      const body = await file.text();
      const res = await fetch('/api/assets/upload', {
        method: 'POST',
        credentials: 'same-origin',
        headers: {
          'Content-Type': 'application/json',
          'X-ForkWorld-Assets': '1',
          ...authHeaders(),
        },
        body,
      });
      const data = await res.json().catch(() => ({}));
      if (!res.ok) throw Error(data.error || 'HTTP ' + res.status);
      state.assets = data;
      updateServerAssetUi(data);
      lastLoadedRevision = null;
      await loadServerAssets(true);
      toast('已上传到服务端并同步给所有管理员');
    } catch (err) {
      toast(err.message);
    } finally {
      e.target.value = '';
    }
  });
  $('btnClearServerCustom')?.addEventListener('click', async () => {
    try {
      const res = await fetch('/api/assets/custom', {
        method: 'DELETE',
        credentials: 'same-origin',
        headers: { 'X-ForkWorld-Assets': '1', ...authHeaders() },
      });
      const data = await res.json().catch(() => ({}));
      if (!res.ok) throw Error(data.error || 'HTTP ' + res.status);
      state.assets = data;
      updateServerAssetUi(data);
      lastLoadedRevision = null;
      await loadServerAssets(true);
      toast('已清除服务端补充图鉴');
    } catch (err) {
      toast(err.message);
    }
  });
  $('clearNames').onclick = async () => {
    names.clear();
    itemIcons.clear();
    $('rememberNames').checked = false;
    try { localStorage.setItem(CLEARED_KEY, '1'); } catch { /* ignore */ }
    await refreshNames();
    toast('已清除导入的名称与图标');
  };
  document.addEventListener('click', (e) => {
    const settings = $('nameSettings');
    if (settings && !settings.contains(e.target)) settings.open = false;
  });
  $('loadCatalog').onclick = () => $('catalog').click();
  $('catalog').onchange = async (e) => {
    try {
      let total = 0;
      for (const file of e.target.files) {
        if (file.size > 64 * 1024 * 1024) throw Error('单份文件上限为 64 MiB');
        const data = JSON.parse((await file.text()).replace(/^\uFEFF/, ''));
        const count = names.ingest(data);
        const icons = ingestIcons(data.icons);
        total += count + icons;
      }
      if (!total) throw Error('没有找到可用的名称或图标');
      try { localStorage.removeItem(CLEARED_KEY); } catch { /* ignore */ }
      if (!$('rememberNames').checked) $('rememberNames').checked = true;
      toast('已更新中文名称与图标');
    } catch (err) {
      toast(err.message);
    } finally {
      e.target.value = '';
      await refreshNames();
    }
  };
}
