import { $, buildShareHash, initTheme, parseInitialHash, state, syncHash } from './state.js';
import { api, clearInspectionCache, login, markCookieConfirmed, post, setAuthHandler } from './api.js';
import {
  initCatalogUi,
  loadServerAssets,
  loadServerCatalogIfNeeded,
  setAssetScanCallback,
  setCatalogRefreshCallback,
  updateServerAssetUi,
} from './catalog.js';
import {
  fail,
  initDrawer,
  injectIcons,
  setUncertainChecker,
  showConfirmModal,
  showLoginModal,
  toast,
} from './ui.js';
import { initTaskEvents, isBusy, isUncertain, poll, renderTasks, setTaskHooks, submit } from './tasks.js';
import { initBackupPolicy, initTrendMetric, renderHome, setHomeHooks } from './pages/home.js';
import { initSnapEvents, loadBranch, renderLists, setSnapHooks } from './pages/snaps.js';
import { bumpInspectionEpoch, loadPlayers, setPlayersHooks } from './pages/players.js';
import { loadEnvironment } from './pages/env.js';
import {
  clearFailedTiles,
  configureTerrain,
  setTerrainHeight,
  clearScrubAndTiles,
  clearSelection,
  draw,
  initMapEvents,
  locateOnMap,
  refreshAtlasIfReady,
  refreshDiffLabels,
  requestMap,
  resetMapView,
  showDisk,
  resizeCanvas,
  selectors,
  setMapHooks,
  setMapTool,
  setRefs,
  updateMapControls,
  zoomBy,
} from './pages/map.js';
import { applyAnalysis } from './map/atlas.js';
import { esc, fmtTime } from './utils.js';

let refreshEpoch = 0;
let closeDrawer = () => {};
let staleDismissed = false;

function controls() {
  document.querySelectorAll('.job').forEach((el) => (el.disabled = isBusy()));
  updateMapControls();
}

function setupInspection() {
  bumpInspectionEpoch();
  if (!['players', 'environment'].includes(state.page)) return;
  const mods = state.page === 'environment';
  const ref = $(state.page + 'Ref');
  const base = $(state.page + 'Base');
  const oldRef = ref.value;
  const oldBase = base.value;
  const options = state.snapshots
    .map((s) => `<option value="${s.id}">#${s.id} · ${esc(s.branch)} · ${fmtTime(s.createdAtMillis)}</option>`)
    .join('');
  ref.innerHTML = (mods && state.online ? '<option value="live">当前运行环境</option>' : '') + options;
  base.innerHTML = '<option value="">不对比</option>' + options;
  if (oldRef && [...ref.options].some((o) => o.value === oldRef)) ref.value = oldRef;
  if (oldRef && [...base.options].some((o) => o.value === oldBase)) base.value = oldBase;
  else if (ref.value === 'live' && state.snapshots.length) base.selectedIndex = 1;
  ref.onchange = base.onchange = () => {
    if (base.value === ref.value) base.value = '';
    syncHash(true);
    if (mods) loadEnvironment(ref.value, base.value);
    else loadPlayers(ref.value, base.value);
  };
  ref.onchange();
}

function navigate(next) {
  state.page = next;
  closeDrawer();
  setupInspection();
  for (const el of document.querySelectorAll('main section')) el.hidden = el.id !== next;
  for (const el of document.querySelectorAll('nav button')) {
    const active = el.dataset.page === next;
    el.classList.toggle('active', active);
    if (active) $('title').textContent = el.textContent.trim();
  }
  const shareBtn = $('btnShareLink');
  if (shareBtn) shareBtn.hidden = !['map', 'players', 'environment'].includes(next);
  if (next === 'map') {
    resizeCanvas();
    requestMap();
  } else {
    clearScrubAndTiles();
  }
  if (next === 'tasks') poll();
  if (next === 'snaps') renderLists();
  syncHash(true);
}

async function refreshAll() {
  const epoch = ++refreshEpoch;
  $('btnRefresh').disabled = true;
  $('error').hidden = true;
  try {
    const [st, snaps] = await Promise.all([
      api('/api/status'),
      api('/api/snapshots?limit=' + state.snapLimit),
    ]);
    if (epoch !== refreshEpoch) return;
    markCookieConfirmed();
    configureTerrain(st.terrainRevision, st.tileConcurrency);
    state.online = !!st.onlineServer;
    showDisk(st.cleanup);
    state.live = st.live || null;
    state.pendingOps = st.pendingOps || [];
    state.webPerformance = st.webPerformance || null;
    state.hasServerCatalog = !!st.hasServerCatalog;
    state.assets = st.assets || null;
    updateServerAssetUi(state.assets);
    const staleBar = $('assetStaleBar');
    if (staleBar) {
      staleBar.hidden = staleDismissed || !(state.assets?.enabled && state.assets?.stale);
      const textEl = $('assetStaleText');
      if (textEl && state.assets?.stale) {
        textEl.textContent = state.assets.scannedAtMillis
          ? '检测到模组变动，可增量更新中文名称、物品图标与地形色板。'
          : '尚未扫描服务端模组资源，点击即可提取中文名称、物品图标与地形色板。';
      }
    }
    $('policyToggle').hidden = !state.online;
    $('modeBadge').textContent = state.online ? '在线服务端' : '离线仓库';
    $('modeBadge').classList.toggle('online', state.online);
    $('btnBackup').hidden = $('hotOpSection').hidden = !state.online;
    $('atlasAuto').textContent = st.live?.atlasAutoExport
      ? '定时副本已开启 · 备份后检查'
      : '定时副本关闭 · 可手动导出';
    clearInspectionCache();
    state.snapshots = snaps;
    state.branches = st.branches || [];
    state.tags = st.tags || [];
    if (state.activeBranchFilter) loadBranch(state.activeBranchFilter);
    renderHome(st);
    if (!state.refA && snaps.length) state.refA = String(snaps[0].id);
    renderLists();
    selectors();
    setupInspection();
    if (state.page === 'map') requestMap();
    loadServerAssets();
    loadServerCatalogIfNeeded();
  } catch (e) {
    if (e.status !== 401) {
      $('error').textContent = '加载失败 · ' + e.message + '　请点击刷新重试';
      $('error').hidden = false;
    }
  } finally {
    if (epoch === refreshEpoch) $('btnRefresh').disabled = false;
  }
}

function initGlobalClicks() {
  document.querySelectorAll('[data-page]').forEach((el) => {
    el.onclick = () => navigate(el.dataset.page);
  });
  document.addEventListener('click', (e) => {
    const d = e.target.closest('button')?.dataset;
    if (!d) return;
    if (d.branch !== undefined) loadBranch(d.branch);
    if (d.open || d.a || d.b) {
      setRefs(d.open || d.a || state.refA, d.open ? '' : d.b || state.refB);
      if (d.open) navigate('map');
      else {
        renderLists();
        toast('已选择 A #' + state.refA + (state.refB ? ' · B #' + state.refB : ''));
      }
    }
    if (d.tag) {
      showConfirmModal(
        '为 #' + d.tag + ' 添加标签',
        '',
        async (name, note) => {
          await post('/api/tags', { name, note, ref: d.tag });
          await refreshAll();
        },
        '添加',
        ['标签名', '备注（可选）'],
      );
    }
    if (d.export) {
      showConfirmModal(
        '导出快照 #' + d.export,
        '在服务器导出目录生成完整副本，原世界保持不变。',
        () => submit('export', { ref: d.export }),
        '生成副本',
      );
    }
  });

  $('btnNewBranch').onclick = () =>
    showConfirmModal(
      '新建分支',
      '基于快照 #' + state.refA,
      async (name) => {
        await post('/api/branches', { name, from: state.refA });
        await refreshAll();
      },
      '创建',
      ['分支名'],
    );
  $('btnRefresh').onclick = () => {
    clearFailedTiles();
    refreshAtlasIfReady();
    poll();
    refreshAll();
    draw();
  };
  $('btnBackup').onclick = () =>
    showConfirmModal(
      '创建快照',
      '保存在线世界，提交后可继续浏览地图。',
      (message, full) => submit('backup', { message, full: !!full }),
      '开始备份',
      ['快照备注（可选）', { type: 'checkbox', label: '强制全量扫描', checked: false }],
    );
  $('btnVerify').onclick = () =>
    showConfirmModal(
      '校验仓库',
      '读取并校验全部对象，建议在服务器空闲时执行。',
      () => submit('verify'),
      '开始校验',
    );
  $('btnGc').onclick = () =>
    showConfirmModal(
      '回收孤立对象',
      '永久清理没有快照引用的对象。建议在服务器空闲时执行。',
      () => submit('gc'),
      '确认回收',
      [],
      true,
    );
  $('btnShareLink').onclick = async () => {
    const url = location.origin + location.pathname + buildShareHash();
    try {
      await navigator.clipboard.writeText(url);
      toast('已复制视角链接（不含访问令牌）');
    } catch {
      toast('请从地址栏复制链接');
    }
  };
}

function initKeyboardShortcuts() {
  const PAGE_ORDER = ['home', 'snaps', 'map', 'players', 'environment', 'tasks'];
  window.addEventListener('keydown', (e) => {
    if ($('modal')?.open || $('loginModal')?.open) return;
    if (e.key === 'Escape') {
      if (state.page === 'map') clearSelection();
      closeDrawer();
      return;
    }
    const tag = e.target?.tagName;
    if (tag === 'INPUT' || tag === 'TEXTAREA' || tag === 'SELECT' || e.target?.isContentEditable) return;
    if (e.ctrlKey || e.metaKey || e.altKey) return;
    if (/^[1-6]$/.test(e.key)) {
      navigate(PAGE_ORDER[Number(e.key) - 1]);
      return;
    }
    if (state.page !== 'map') return;
    if (e.key === '+' || e.key === '=') zoomBy(1.3);
    else if (e.key === '-') zoomBy(1 / 1.3);
    else if (e.key === 'r' || e.key === 'R') resetMapView();
    else if (e.key === 'v' || e.key === 'V') setMapTool('pan');
    else if (e.key === 's' || e.key === 'S') setMapTool('select');
    else if (e.key === '[' || e.key === ']') {
      const idx = state.snapshots.findIndex((s) => String(s.id) === String(state.refA));
      if (idx < 0) return;
      const nextIdx = e.key === '[' ? idx + 1 : idx - 1;
      if (nextIdx >= 0 && nextIdx < state.snapshots.length) {
        setRefs(String(state.snapshots[nextIdx].id), state.refB);
      }
    }
  });
}

function restoreInitialHash() {
  const parsed = parseInitialHash();
  if (!parsed) return;
  if (parsed.a) state.refA = parsed.a;
  if (parsed.b) state.refB = parsed.b;
  if (parsed.dim) state.dim = parsed.dim;
  if (parsed.mode && ['overview', 'heatmap', 'terrain', 'split', 'swipe', 'diff'].includes(parsed.mode)) {
    state.mode = parsed.mode;
  }
  if (Number.isFinite(parsed.x)) state.camX = parsed.x;
  if (Number.isFinite(parsed.z)) state.camZ = parsed.z;
  if (Number.isFinite(parsed.zoom)) state.pxPerChunk = Math.max(0.02, Math.min(40, parsed.zoom));
  if (Number.isInteger(parsed.y) && parsed.y >= -2048 && parsed.y <= 2047) setTerrainHeight(parsed.y);
  if (parsed.player) state.selectedPlayer = parsed.player;
  if (parsed.page && parsed.page !== 'home') {
    navigate(parsed.page);
  }
}

function boot() {
  injectIcons();
  initTheme();
  closeDrawer = initDrawer();
  setUncertainChecker(isUncertain);
  setAuthHandler(() => {
    showLoginModal(async (token) => {
      await login(token);
      poll();
      await refreshAll();
    });
  });
  setCatalogRefreshCallback(() => {
    refreshDiffLabels();
    renderTasks();
  });
  setTaskHooks({
    controls,
    onRefresh: refreshAll,
    onAnalysis: applyAnalysis,
    onAssetsUpdated: () => {
      configureTerrain('', 2);
      staleDismissed = false;
      loadServerAssets(true);
      draw();
    },
  });
  setAssetScanCallback((force) => {
    submit('assets', { force: !!force }).catch(fail);
  });
  $('btnStaleScan')?.addEventListener('click', () => {
    submit('assets', { force: false }).catch(fail);
  });
  $('btnDismissStale')?.addEventListener('click', () => {
    staleDismissed = true;
    $('assetStaleBar').hidden = true;
  });
  setHomeHooks({
    locateOp: ({ dim, cx, cz }) => locateOnMap({ dim, cx, cz }),
    openSnap: (id) => {
      setRefs(id, '');
      navigate('map');
    },
  });
  setSnapHooks({ controls, refreshAll });
  setPlayersHooks({ locateMap: locateOnMap });
  setMapHooks({ navigate });

  initCatalogUi();
  initTaskEvents();
  initTrendMetric();
  initBackupPolicy();
  initSnapEvents();
  initMapEvents();
  initGlobalClicks();
  initKeyboardShortcuts();

  resizeCanvas();
  restoreInitialHash();
  poll();
  refreshAll();
}

try {
  boot();
} catch (e) {
  console.error(e);
  const err = $('error');
  if (err) {
    err.textContent = '界面初始化失败 · ' + (e?.message || e);
    err.hidden = false;
  }
}
