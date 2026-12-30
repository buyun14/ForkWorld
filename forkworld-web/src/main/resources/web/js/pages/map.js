import { initStructures, clearStructures, drawStructures, updateStructures } from '../map/structures.js';
import { $, state, syncHash } from '../state.js';
import { decodeTile, tileIndex, parentIndex, tileKey, visibleTiles } from '../map/terrain.js';
import { api, authHeaders, authQuery, post } from '../api.js';
import { dimensionLabel, updateDimensions } from '../catalog.js';
import { isBusy, submit } from '../tasks.js';
import { fail, showConfirmModal, toast } from '../ui.js';
import { esc, fmtTime, humanBytes, parseCoords, regionIndex, visibleRegions } from '../utils.js';
import {
  atlas,
  atlasZoneAt,
  drawAtlas,
  initAtlasEvents,
  isSavingRule,
  loadAtlas,
  resetAtlasComparison,
  setAtlasHooks,
  showActivity,
} from '../map/atlas.js';

const canvas = $('mapCanvas');
const ctx = canvas.getContext('2d');

let ready = false;
let scrubTimer = null;
let current = null;
let pending = null;
let lastPreview = 0;
let missing = [];
let displayed = '';
let tileHint = '';
const overviews = new Map();
const miniatures = new Map();
let shownDiff = null;
let framePending = false;
let inFlight = 0;
let terrainRevision = '';
let tileConcurrency = 2;
let heightTimer;
let chunkLookup = new Map();
let navigateFn = () => {};

const dimsCache = new Map();
const frames = new Map();

export function setMapHooks({ navigate }) {
  if (navigate) navigateFn = navigate;
}

export function isMapReady() {
  return ready;
}

function remember(cache, key, value, limit) {
  cache.delete(key);
  cache.set(key, value);
  while (cache.size > limit) cache.delete(cache.keys().next().value);
  return value;
}

function refs() {
  return '#' + state.refA + (state.refB ? ' / #' + state.refB : '');
}

export function frameKey() {
  return [state.refA, state.refB, state.dim].join('|');
}

export function updateMapControls() {
  updateStructures();
  $('restore').disabled = isBusy() || !ready || !state.selectedRect || !$('source').value;
  $('diskPreview').disabled = checkingDisk || isBusy() || !ready || !state.selectedRect;
  $('reset').disabled = isBusy() || !ready || !state.selectedRect;
  $('atlasCompare').disabled = isBusy() || !ready || !state.refB;
  $('atlasSave').disabled = !ready || !state.selectedRect || isSavingRule();
  $('atlasExport').disabled = isBusy() || !ready || !atlas.compared || !atlas.rows.some((r) => r[2] === 8);
  $('swap').disabled = !state.refB;
  $('diffBtn').disabled = !ready || !state.refB;
  for (const el of document.querySelectorAll('[data-mode]')) {
    el.disabled = ['split', 'swipe', 'diff'].includes(el.dataset.mode) && !state.refB;
    el.classList.toggle('active', el.dataset.mode === state.mode);
  }
  $('terrainHeight').hidden = !['terrain', 'swipe', 'split'].includes(state.mode);
  const diffToggle = $('terrainDiffToggle');
  if (diffToggle) {
    diffToggle.hidden = state.mode !== 'terrain' || !state.refB;
    diffToggle.classList.toggle('active', state.terrainDiff);
  }
  $('gridToggle')?.classList.toggle('active', state.showGrid);
  $('toolPan')?.classList.toggle('active', state.tool === 'pan');
  $('toolSelect')?.classList.toggle('active', state.tool === 'select');
  canvas.classList.toggle('selecting', state.tool === 'select');
}

export function selectors() {
  const list = state.snapshots;
  for (const side of ['A', 'B']) {
    const sel = $('selectRef' + side);
    const value = state['ref' + side];
    sel.replaceChildren();
    if (side === 'B') sel.add(new Option('单版本', ''));
    for (const s of list) sel.add(new Option('#' + s.id + ' · ' + s.branch + ' ' + (s.message || ''), s.id));
    if (value && !list.some((s) => s.id == value)) sel.add(new Option('#' + value, value));
    sel.value = value;
  }
  const source = $('source');
  const prev = source.value;
  source.replaceChildren(new Option('选择快照', ''));
  for (const side of ['A', 'B']) {
    const v = state['ref' + side];
    if (v) source.add(new Option(side + ' · #' + v, v));
  }
  source.value = [state.refA, state.refB].includes(prev) ? prev : '';
  const i = list.findIndex((s) => s.id == state.refA);
  $('timeline').max = Math.max(0, list.length - 1);
  $('timeline').disabled = list.length < 2;
  $('timeline').value = list.length - 1 - i;
  $('cursor').textContent =
    i < 0 ? '' : refs() + ' · ' + fmtTime(list[i].createdAtMillis) + ' · ' + (list[i].message || list[i].branch);
  $('btnNewBranch').disabled = !state.refA;
  updateMapControls();
}

function invalidate() {
  lastPreview++;
  missing = [];
  $('missing').textContent = '';
  draw();
}

function transition() {
  clearStructures();
  clearTimeout(scrubTimer);
  ready = false;
  invalidate();
  pending?.abort();
  pending = null;
  cancelTilesOutside();
  $('previewSection').hidden = true;
  shownDiff = null;
  $('diffSummary').textContent = '';
  $('diffFiles').hidden = true;
  $('diffFiles').replaceChildren();
  resetAtlasComparison();
  $('mapLoading').hidden = false;
  $('mapLoading').textContent = (displayed ? '画面 ' + displayed + ' · ' : '') + '准备 ' + refs();
  updateMapControls();
}

export function setRefs(a, b, scrub = false) {
  if (!scrub && a === b) b = '';
  if (a === state.refA && b === state.refB) return;
  state.refA = a;
  state.refB = b;
  if (!b && ['split', 'swipe', 'diff'].includes(state.mode)) state.mode = 'overview';
  if (!b) state.terrainDiff = false;
  transition();
  if (scrub) {
    $('selectRefA').value = a;
    $('selectRefB').value = b;
    const snap = state.snapshots.find((s) => s.id == a);
    if (snap) {
      $('cursor').textContent =
        refs() + ' · ' + fmtTime(snap.createdAtMillis) + ' · ' + (snap.message || snap.branch);
    }
    const select = $('source');
    const keep = select.value;
    select.replaceChildren(new Option('选择快照', ''), new Option('A · #' + a, a));
    if (b) select.add(new Option('B · #' + b, b));
    select.value = [a, b].includes(keep) ? keep : '';
  } else {
    selectors();
  }
  if (state.page !== 'map') return;
  syncHash(true);
  if (scrub) {
    const cached = frames.get(frameKey());
    if (cached) paintFrame(cached);
    scrubTimer = setTimeout(requestMap, 260);
  } else {
    requestMap();
  }
}

export function clearScrubAndTiles() {
  clearTimeout(scrubTimer);
  cancelTilesOutside();
}

export function clearFailedTiles() {
  for (const [key, tile] of state.tileImages) if (tile.failed) state.tileImages.delete(key);
}

export function refreshAtlasIfReady() {
  if (state.page === 'map' && ready) loadAtlas().catch(fail);
}

function paintFrame(data) {
  current = data;
  state.chunks = data.chunks;
  state.index = data.index;
  state.chunkMaxSize = data.chunkMaxSize;
  chunkLookup = data.lookup || new Map();
  overviews.clear();
  displayed = refs();
  $('mapLoading').textContent = '画面 ' + displayed + ' · 预览中';
  updateLegend();
  draw();
}

export async function requestMap() {
  clearTimeout(scrubTimer);
  if (!state.refA) {
    $('mapLoading').hidden = false;
    $('mapLoading').textContent = '暂无快照';
    return;
  }
  if (state.page !== 'map' || pending || ready) return;
  const controller = (pending = new AbortController());
  const signal = controller.signal;
  $('mapLoading').hidden = false;
  $('mapLoading').textContent = (displayed ? '画面 ' + displayed + ' · ' : '') + '加载 ' + refs();
  try {
    const dims = new Map();
    for (const id of [state.refA, state.refB].filter(Boolean)) {
      const list =
        dimsCache.get(id) || remember(dimsCache, id, await api('/api/map/dimensions?ref=' + id, { signal }), 16);
      if (signal.aborted) return;
      for (const d of list) if (!dims.has(d.dimension)) dims.set(d.dimension, d);
    }
    state.dimensions = [...dims.values()];
    updateDimensions();
    if (!dims.has(state.dim)) {
      state.dim = dims.keys().next().value || '';
      state.selectedRect = null;
      $('selectionInfo').textContent = '点击区块或按 Shift 拖动框选';
      centerViewOnDim(dims.get(state.dim));
    }
    $('selectDim').value = state.dim;
    if (!state.dim) throw Error('此快照没有可浏览的维度');
    const key = frameKey();
    let data = frames.get(key);
    if (!data) {
      const q = new URLSearchParams({ ref: state.refA, dim: state.dim });
      if (state.refB) q.set('compare', state.refB);
      const { chunks } = await api('/api/map/chunks?' + q, { signal });
      if (signal.aborted) return;
      const lookup = new Map();
      for (const c of chunks) lookup.set(c[0] + ',' + c[1], c);
      data = {
        chunks,
        index: regionIndex(chunks),
        levels: [tileIndex(chunks)],
        masks: new Map(),
        lookup,
        chunkMaxSize: chunks.reduce((m, c) => Math.max(m, c[2]), 1),
      };
      remember(frames, key, data, chunks.length > 80000 ? 1 : 4);
    }
    if (atlas.dim !== state.dim) {
      loadAtlas().catch((e) => {
        atlas.dim = '';
        fail(e);
      });
    }
    ready = true;
    paintFrame(data);
    $('mapLoading').hidden = true;
    updateMapControls();
    if (state.selectedRect) inspectSelection(state.selectedRect);
    syncHash(true);
  } catch (e) {
    if (!signal.aborted) {
      $('mapLoading').textContent =
        (displayed ? '画面 ' + displayed + ' · ' : '') + e.message + ' · 点击刷新重试';
    }
  } finally {
    if (controller === pending) pending = null;
  }
}

export async function locateOnMap({ ref, dim, cx, cz, trail } = {}) {
  if (ref && state.snapshots.some((s) => String(s.id) === String(ref))) {
    state.refA = String(ref);
  }
  if (dim && dim !== state.dim) {
    state.dim = dim;
    ready = false;
  }
  if (trail) {
    state.playerTrail = trail;
    updateTrailBanner();
  }
  state.camX = cx + 0.5;
  state.camZ = cz + 0.5;
  state.pxPerChunk = Math.max(state.pxPerChunk, 16);
  state.selectedRect = { x1: cx, x2: cx, z1: cz, z2: cz };
  navigateFn('map');
  if (ready) {
    inspectSelection(state.selectedRect);
    draw();
  }
  syncHash(true);
}

function updateTrailBanner() {
  const banner = $('trailBanner');
  if (state.playerTrail && state.playerTrail.points?.length) {
    banner.hidden = false;
    $('trailBannerText').textContent =
      `玩家轨迹：${state.playerTrail.label || ''} · ${state.playerTrail.points.length} 个点`;
  } else {
    banner.hidden = true;
  }
}

function centerViewOnDim(d) {
  if (!d) return;
  state.camX = (d.minChunkX + d.maxChunkX) / 2;
  state.camZ = (d.minChunkZ + d.maxChunkZ) / 2;
  const spanX = Math.max(16, d.maxChunkX - d.minChunkX + 1);
  const spanZ = Math.max(16, d.maxChunkZ - d.minChunkZ + 1);
  const w = canvas.clientWidth || 800;
  const h = canvas.clientHeight || 600;
  state.pxPerChunk = Math.max(0.02, Math.min(24, Math.min(w / spanX, h / spanZ) * 0.85));
}

export function refreshDiffLabels() {
  if (shownDiff) renderDiff(shownDiff);
}

async function loadDiffSummary() {
  shownDiff = null;
  const { refA, refB } = state;
  const el = $('diffSummary');
  const filesEl = $('diffFiles');
  filesEl.hidden = true;
  filesEl.replaceChildren();
  if (!state.refA || !state.refB || state.refA === state.refB) {
    el.textContent = '选择两个不同快照查看全维度与 Mod 差异。';
    return;
  }
  const d = await api(`/api/diff?a=${encodeURIComponent(state.refA)}&b=${encodeURIComponent(state.refB)}`);
  if (refA !== state.refA || refB !== state.refB) return;
  shownDiff = {
    chunkDiffsByDimension: d.chunkDiffsByDimension,
    envDiff: d.envDiff,
    addedFiles: d.addedFiles || [],
    modifiedFiles: d.modifiedFiles || [],
    deletedFiles: d.deletedFiles || [],
    added: (d.addedFiles || []).length,
    modified: (d.modifiedFiles || []).length,
    deleted: (d.deletedFiles || []).length,
  };
  renderDiff(shownDiff);
}

function renderDiff(d) {
  const el = $('diffSummary');
  const dims = Object.entries(d.chunkDiffsByDimension || {});
  let txt =
    dims.length === 0
      ? '区块无变化'
      : dims.map(([k, v]) => `${dimensionLabel(k)}: +${v.added} ~${v.modified} -${v.deleted}`).join('\n');
  txt += `\n文件: +${d.added} ~${d.modified} -${d.deleted}`;
  if (
    d.envDiff &&
    (d.envDiff.missingMods.length || d.envDiff.addedMods.length || d.envDiff.changedVersions.length)
  ) {
    txt += `\n⚠ Mod差异: 缺${d.envDiff.missingMods.length} 增${d.envDiff.addedMods.length} 变${d.envDiff.changedVersions.length}`;
  }
  el.textContent = txt;

  const filesEl = $('diffFiles');
  const all = [
    ...d.addedFiles.map((f) => ['+', f, '#22c55e']),
    ...d.modifiedFiles.map((f) => ['~', f, '#f59e0b']),
    ...d.deletedFiles.map((f) => ['-', f, '#ef4444']),
  ];
  if (!all.length) {
    filesEl.hidden = true;
    filesEl.replaceChildren();
    return;
  }
  filesEl.hidden = false;
  filesEl.innerHTML =
    `<input type="search" id="diffFileSearch" placeholder="过滤文件路径 (${all.length})" />` +
    `<div class="diffFileList" id="diffFileList"></div>`;
  const listEl = $('diffFileList');
  const drawFiles = () => {
    const q = ($('diffFileSearch')?.value || '').trim().toLowerCase();
    const hits = all.filter(([, f]) => !q || f.toLowerCase().includes(q));
    listEl.innerHTML =
      hits
        .slice(0, 200)
        .map(([sym, f, color]) => `<div><b style="color:${color}">${sym}</b> ${esc(f)}</div>`)
        .join('') + (hits.length > 200 ? `<div class="muted">…仅显示前 200 / ${hits.length} 条</div>` : '');
  };
  $('diffFileSearch').oninput = drawFiles;
  drawFiles();
}

function updateLegend() {
  const el = $('hudLegend');
  if (['split', 'swipe', 'terrain'].includes(state.mode)) {
    const diffHint = state.mode === 'terrain' && state.terrainDiff && state.refB ? ' · 叠加变更' : '';
    el.textContent =
      (state.mode === 'terrain'
        ? '真实地形 · #' + state.refA + diffHint
        : '左 A #' + state.refA + '　右 B #' + state.refB) +
      ' ' +
      tileHint;
    return;
  }
  if (state.mode === 'diff') {
    el.innerHTML =
      `<span><i class="dot" style="background:#22c55e"></i>新增</span>` +
      `<span><i class="dot" style="background:#f59e0b"></i>修改</span>` +
      `<span><i class="dot" style="background:#ef4444"></i>删除</span>` +
      `<span><i class="dot" style="background:#334155"></i>未变</span>`;
  } else if (state.mode === 'heatmap') {
    el.innerHTML =
      `<span><i class="dot" style="background:#1e3a8a"></i>小</span>` +
      `<span><i class="dot" style="background:#06b6d4"></i>中</span>` +
      `<span><i class="dot" style="background:#f59e0b"></i>大</span>` +
      `<span><i class="dot" style="background:#ef4444"></i>超大/异常</span>`;
  } else {
    el.innerHTML = `<span><i class="dot" style="background:#2563eb"></i>已生成区块 (${state.chunks.length})</span>`;
  }
}

export function resizeCanvas() {
  const wrap = $('canvasWrap');
  const dpr = window.devicePixelRatio || 1;
  canvas.width = Math.max(1, Math.floor(wrap.clientWidth * dpr));
  canvas.height = Math.max(1, Math.floor(wrap.clientHeight * dpr));
  ctx.setTransform(dpr, 0, 0, dpr, 0, 0);
  draw();
}

function split() {
  return state.mode === 'split' && !!state.refB;
}

function viewWidth() {
  return canvas.clientWidth / (split() ? 2 : 1);
}

function worldToScreen(cx, cz) {
  const w = viewWidth();
  const h = canvas.clientHeight;
  return [w / 2 + (cx - state.camX) * state.pxPerChunk, h / 2 + (cz - state.camZ) * state.pxPerChunk];
}

function screenToWorld(sx, sy) {
  const w = canvas.clientWidth;
  const h = canvas.clientHeight;
  if (split()) sx %= w / 2;
  return [state.camX + (sx - viewWidth() / 2) / state.pxPerChunk, state.camZ + (sy - h / 2) / state.pxPerChunk];
}

function drawBase(w, h, ppc, side) {
  const ox = w / 2 - state.camX * ppc;
  const oz = h / 2 - state.camZ * ppc;
  const size = Math.max(1, ppc > 3 ? ppc - 0.3 : ppc);
  function paint(target, x0, z0, width, height) {
    const scale = Math.max(1, Math.min(state.chunkMaxSize, 131072));
    visibleRegions(state.index, x0, z0, width, height, ppc, (c) => {
      if ((side === 'A' && c[4] === 1) || (side === 'B' && c[4] === 3)) return;
      const sx = x0 + c[0] * ppc;
      const sy = z0 + c[1] * ppc;
      if (sx + size < 0 || sy + size < 0 || sx > width || sy > height) return;
      if (state.mode === 'diff') {
        target.fillStyle = c[4] === 1 ? '#22c55e' : c[4] === 2 ? '#f59e0b' : c[4] === 3 ? '#ef4444' : '#2b3648';
      } else if (state.mode === 'heatmap') {
        const ratio = c[2] / scale;
        target.fillStyle =
          ratio < 0.25 ? '#1e3a8a' : ratio < 0.5 ? '#06b6d4' : ratio < 0.78 ? '#f59e0b' : '#ef4444';
      } else {
        target.fillStyle = '#2563eb';
      }
      target.fillRect(sx, sy, size, size);
    });
  }
  const margin = 160;
  let overview = overviews.get(side);
  if (ppc >= 2 || (w + 2 * margin) * (h + 2 * margin) > 8000000) {
    paint(ctx, ox, oz, w, h);
    return;
  }
  if (
    !overview ||
    overview.mode !== state.mode ||
    overview.ppc !== ppc ||
    overview.w !== w ||
    overview.h !== h ||
    Math.abs(overview.ox - ox) > margin ||
    Math.abs(overview.oz - oz) > margin
  ) {
    const image = overview?.image || document.createElement('canvas');
    image.width = w + 2 * margin;
    image.height = h + 2 * margin;
    paint(image.getContext('2d'), ox + margin, oz + margin, image.width, image.height);
    overview = { mode: state.mode, ppc, ox, oz, w, h, image };
    overviews.set(side, overview);
  }
  ctx.drawImage(overview.image, ox - overview.ox - margin, oz - overview.oz - margin);
}

export function draw() {
  if (framePending) return;
  framePending = true;
  requestAnimationFrame(() => {
    framePending = false;
    renderFrame();
  });
}

function drawGridOverlay(w, h, ppc) {
  if (!state.showGrid) return;
  const leftChunk = Math.floor(state.camX - w / 2 / ppc);
  const rightChunk = Math.ceil(state.camX + w / 2 / ppc);
  const topChunk = Math.floor(state.camZ - h / 2 / ppc);
  const bottomChunk = Math.ceil(state.camZ + h / 2 / ppc);

  ctx.save();
  // Individual chunk grid lines when zoomed in
  if (ppc >= 10) {
    ctx.strokeStyle = 'rgba(255,255,255,0.12)';
    ctx.lineWidth = 1;
    ctx.beginPath();
    for (let cx = leftChunk; cx <= rightChunk; cx++) {
      const [sx] = worldToScreen(cx, 0);
      ctx.moveTo(Math.round(sx) + 0.5, 0);
      ctx.lineTo(Math.round(sx) + 0.5, h);
    }
    for (let cz = topChunk; cz <= bottomChunk; cz++) {
      const [, sy] = worldToScreen(0, cz);
      ctx.moveTo(0, Math.round(sy) + 0.5);
      ctx.lineTo(w, Math.round(sy) + 0.5);
    }
    ctx.stroke();
  }

  // 32x32 .mca Region boundaries
  const leftR = Math.floor(leftChunk / 32);
  const rightR = Math.floor(rightChunk / 32);
  const topR = Math.floor(topChunk / 32);
  const bottomR = Math.floor(bottomChunk / 32);
  if ((rightR - leftR + 1) * (bottomR - topR + 1) <= 400) {
    ctx.strokeStyle = 'rgba(148, 163, 184, 0.45)';
    ctx.lineWidth = 1;
    ctx.beginPath();
    for (let rx = leftR; rx <= rightR + 1; rx++) {
      const [sx] = worldToScreen(rx * 32, 0);
      ctx.moveTo(Math.round(sx) + 0.5, 0);
      ctx.lineTo(Math.round(sx) + 0.5, h);
    }
    for (let rz = topR; rz <= bottomR + 1; rz++) {
      const [, sy] = worldToScreen(0, rz * 32);
      ctx.moveTo(0, Math.round(sy) + 0.5);
      ctx.lineTo(w, Math.round(sy) + 0.5);
    }
    ctx.stroke();

    if (ppc * 32 >= 56) {
      ctx.font = '11px monospace';
      ctx.fillStyle = 'rgba(226, 232, 240, 0.72)';
      for (let rx = leftR; rx <= rightR; rx++) {
        for (let rz = topR; rz <= bottomR; rz++) {
          const [sx, sy] = worldToScreen(rx * 32, rz * 32);
          ctx.fillText(`r.${rx}.${rz}`, sx + 4, sy + 13);
        }
      }
    }
  }

  // Compass (N)
  ctx.fillStyle = 'rgba(23, 26, 38, 0.85)';
  ctx.fillRect(w - 42, h - 78, 28, 28);
  ctx.fillStyle = '#e2e5f0';
  ctx.font = '700 12px sans-serif';
  ctx.textAlign = 'center';
  ctx.fillText('N', w - 28, h - 60);
  ctx.textAlign = 'left';

  // Scale bar
  const targetPx = 80;
  const rawChunks = targetPx / ppc;
  const niceBlocks = [16, 32, 64, 128, 256, 512, 1024, 2048, 4096].find((b) => (b / 16) * ppc >= 48) || 8192;
  const barW = Math.min(160, (niceBlocks / 16) * ppc);
  ctx.fillStyle = 'rgba(23, 26, 38, 0.85)';
  ctx.fillRect(w - barW - 22, h - 42, barW + 14, 26);
  ctx.strokeStyle = '#e2e5f0';
  ctx.lineWidth = 2;
  ctx.beginPath();
  ctx.moveTo(w - barW - 15, h - 22);
  ctx.lineTo(w - 15, h - 22);
  ctx.stroke();
  ctx.fillStyle = '#e2e5f0';
  ctx.font = '11px monospace';
  ctx.fillText(niceBlocks + 'm (' + (niceBlocks / 16) + 'c)', w - barW - 15, h - 27);
  ctx.restore();
  void rawChunks;
}

function drawPendingOpsOverlay(ppc) {
  const ops = (state.pendingOps || []).filter((op) => op.dimension === state.dim);
  if (!ops.length) return;
  ctx.save();
  ctx.setLineDash([4, 3]);
  ctx.strokeStyle = '#fbbf24';
  ctx.fillStyle = 'rgba(251, 191, 36, 0.16)';
  ctx.lineWidth = 1.5;
  for (const op of ops) {
    const [sx, sy] = worldToScreen(op.chunkX, op.chunkZ);
    const sz = Math.max(4, ppc);
    ctx.fillRect(sx, sy, sz, sz);
    ctx.strokeRect(sx, sy, sz, sz);
  }
  ctx.restore();
}

function drawTrailOverlay() {
  const trail = state.playerTrail;
  if (!trail || trail.dim !== state.dim || !trail.points?.length) return;
  const pts = trail.points;
  ctx.save();
  ctx.strokeStyle = '#e879f9';
  ctx.lineWidth = 2.5;
  ctx.beginPath();
  pts.forEach((p, i) => {
    const [sx, sy] = worldToScreen(p.cx + 0.5, p.cz + 0.5);
    if (i === 0) ctx.moveTo(sx, sy);
    else ctx.lineTo(sx, sy);
  });
  ctx.stroke();
  ctx.font = '700 10px sans-serif';
  ctx.textAlign = 'center';
  ctx.textBaseline = 'middle';
  pts.forEach((p, i) => {
    const [sx, sy] = worldToScreen(p.cx + 0.5, p.cz + 0.5);
    ctx.beginPath();
    ctx.fillStyle = i === 0 ? '#a855f7' : '#d946ef';
    ctx.arc(sx, sy, 8, 0, Math.PI * 2);
    ctx.fill();
    ctx.strokeStyle = '#ffffff';
    ctx.lineWidth = 1.5;
    ctx.stroke();
    ctx.fillStyle = '#ffffff';
    ctx.fillText(String(i + 1), sx, sy + 0.5);
  });
  ctx.restore();
}

function updateSwipeHandle(cut) {
  const isSwipe = state.mode === 'swipe' && ready && !!state.refB;
  const handle = $('swipeHandle');
  const divider = $('divider');
  handle.hidden = !isSwipe;
  divider.hidden = !isSwipe;
  if (isSwipe) {
    handle.style.left = cut + 'px';
  }
}

function renderFrame() {
  if (state.page !== 'map') return;
  const w = viewWidth();
  const h = canvas.clientHeight;
  const ppc = state.pxPerChunk;
  const dual = split() || state.mode === 'swipe';
  const cut = split() ? w : (w * Number($('divider').value)) / 100;
  updateSwipeHandle(cut);
  ctx.fillStyle = '#10131e';
  ctx.fillRect(0, 0, canvas.clientWidth, h);
  if (!current) return;
  const terrain = dual || state.mode === 'terrain';
  const refsList = dual ? [state.refA, state.refB] : [state.refA];
  let lod = Math.max(0, Math.min(4, Math.floor(Math.log2(16 / ppc))));
  let tiles = [];
  if (terrain && ready) {
    for (;;) {
      while (current.levels.length <= lod) current.levels.push(parentIndex(current.levels.at(-1)));
      tiles = visibleTiles(current.levels[lod], refsList, state.dim, w, h, state.camX, state.camZ, ppc,
        cut, state.mode === 'swipe', lod, state.terrainY);
      if (tiles.length <= 96 || lod === 4) break;
      lod++;
    }
  }
  const visible = tiles.slice(0, 96);
  scheduleTiles(visible);
  const loading = visible.filter(t => {
    const entry = state.tileImages.get(t.key);
    return !entry || entry.controller;
  }).length;
  const hint = '· 1 像素 = ' + (1 << lod) + ' 方块' + (state.terrainY === null ? '' : ' · Y ≤ ' + state.terrainY)
    + (loading ? ' · 加载中 ' + (visible.length - loading) + '/' + visible.length : '')
    + (tiles.length > visible.length ? ' · 优先显示中心地形' : '');
  if (tileHint !== hint) {
    tileHint = hint;
    updateLegend();
  }
  for (let i = 0; i < refsList.length; i++) {
    ctx.save();
    if (dual) {
      ctx.beginPath();
      ctx.rect(i ? cut : 0, 0, i ? canvas.clientWidth - cut : cut, h);
      ctx.clip();
      if (i && split()) ctx.translate(w, 0);
    }
    if (terrain && ready) {
      const partial = tiles.length > visible.length || (lod > 0 && loading > 0);
      if (partial) {
        drawBase(w, h, ppc, i ? 'B' : 'A');
        drawMiniatures(refsList[i], w, h, ppc);
      }
      drawTerrainTiles(visible, i, ppc, partial);
    } else {
      drawBase(w, h, ppc, dual ? (i ? 'B' : 'A') : terrain ? 'A' : null);
    }
    if (ready && state.mode === 'terrain' && state.terrainDiff && state.refB) drawChanges(w, h, ppc);
    overlay(w, h, ppc, i === 0);
    ctx.restore();
  }
  drawGridOverlay(canvas.clientWidth, h, ppc);
  if (dual) {
    ctx.fillStyle = '#ddd9ff';
    ctx.fillRect(cut - 1, 0, 2, h);
  }
}

function overlay(w, h, ppc, primary) {
  drawAtlas(ctx, w, h, ppc);
  if (primary) drawStructures(ctx, worldToScreen, ppc);
  drawPendingOpsOverlay(ppc);
  drawTrailOverlay();
  ctx.fillStyle = '#fc4756';
  for (const [x, z] of missing) ctx.fillRect(...worldToScreen(x, z), Math.max(2, ppc), Math.max(2, ppc));
  if (state.selectedRect) {
    const r = state.selectedRect;
    const [sx, sy] = worldToScreen(r.x1, r.z1);
    const rw = (r.x2 - r.x1 + 1) * ppc;
    const rh = (r.z2 - r.z1 + 1) * ppc;
    ctx.strokeStyle = '#38bdf8';
    ctx.lineWidth = 2;
    ctx.fillStyle = 'rgba(56, 189, 248, 0.18)';
    ctx.fillRect(sx, sy, rw, rh);
    ctx.strokeRect(sx, sy, rw, rh);
  }
  if (state.selecting && state.selStart && state.selEnd) {
    const x1 = Math.min(state.selStart[0], state.selEnd[0]);
    const z1 = Math.min(state.selStart[1], state.selEnd[1]);
    const x2 = Math.max(state.selStart[0], state.selEnd[0]);
    const z2 = Math.max(state.selStart[1], state.selEnd[1]);
    const [sx, sy] = worldToScreen(x1, z1);
    ctx.strokeStyle = '#facc15';
    ctx.lineWidth = 2;
    ctx.fillStyle = 'rgba(250, 204, 21, 0.18)';
    ctx.fillRect(sx, sy, (x2 - x1 + 1) * ppc, (z2 - z1 + 1) * ppc);
    ctx.strokeRect(sx, sy, (x2 - x1 + 1) * ppc, (z2 - z1 + 1) * ppc);
  }
}

export function configureTerrain(revision, concurrency) {
  tileConcurrency = Math.max(1, Math.min(8, Number(concurrency) || 2));
  if (revision === terrainRevision) return;
  terrainRevision = revision;
  cancelTilesOutside();
  for (const tile of state.tileImages.values()) tile.img?.close?.();
  state.tileImages.clear();
  miniatures.clear();
  draw();
}

function cancelTilesOutside(keep = () => false) {
  for (const [key, entry] of state.tileImages) {
    if (entry.controller && !keep(key)) {
      state.tileImages.delete(key);
      entry.controller.abort();
      entry.img?.close?.();
    }
  }
}

async function loadTile({ key, ref, dim, tx, tz, lod, ceiling }) {
  const controller = new AbortController();
  const entry = { controller };
  state.tileImages.set(key, entry);
  inFlight++;
  try {
    const params = new URLSearchParams({ ref, dim, tx, tz, lod, rev: terrainRevision });
    if (ceiling !== null) params.set('y', ceiling);
    for (;;) {
      const response = await fetch('/api/map/tile?' + params, { headers: authHeaders(), signal: controller.signal });
      if (!response.ok) throw Error('HTTP ' + response.status);
      const image = await decodeTile(await response.blob());
      if (state.tileImages.get(key) !== entry) {
        image.close?.();
        return;
      }
      entry.img?.close?.();
      entry.img = image;
      if (response.status !== 202) break;
      draw();
      await new Promise(resolve => setTimeout(resolve, 50));
    }
    // Retain a cheap overview of explored tiles beyond the full-resolution LRU.
    const preview = document.createElement('canvas');
    preview.width = preview.height = 16;
    const context = preview.getContext('2d');
    context.imageSmoothingQuality = 'high';
    context.drawImage(entry.img, 0, 0, 16, 16);
    remember(miniatures, key, { ref, dim, tx, tz, lod, ceiling, preview }, 512);
  } catch (error) {
    if (!controller.signal.aborted) {
      entry.img?.close?.();
      entry.img = null;
      entry.failed = true;
      toast('地形瓦片加载失败，可点击刷新重试');
    }
  } finally {
    entry.controller = null;
    inFlight--;
    draw();
  }
}

function scheduleTiles(tiles) {
  const wanted = new Set(tiles.map((tile) => tile.key));
  cancelTilesOutside((key) => wanted.has(key));
  const limit = state.dragging ? Math.min(2, tileConcurrency) : tileConcurrency;
  for (const tile of tiles) {
    const entry = state.tileImages.get(tile.key);
    if (entry) {
      state.tileImages.delete(tile.key);
      state.tileImages.set(tile.key, entry);
    } else if (inFlight < limit) {
      loadTile(tile);
    }
  }
  for (const [key, entry] of state.tileImages) {
    if (state.tileImages.size <= 128) break;
    if (!wanted.has(key)) {
      state.tileImages.delete(key);
      entry.img?.close?.();
    }
  }
}

function drawMiniatures(ref, w, h, ppc) {
  for (const tile of miniatures.values()) {
    if (tile.ref !== ref || tile.dim !== state.dim || tile.ceiling !== state.terrainY) continue;
    const width = 16 << tile.lod;
    const span = width * ppc;
    const [x, z] = worldToScreen(tile.tx * width, tile.tz * width);
    if (x < w && z < h && x + span > 0 && z + span > 0) ctx.drawImage(tile.preview, x, z, span, span);
  }
}

// Adjacent tiles share rounded device-pixel edges at fractional zoom and display scaling.
function tileRect(tile) {
  const dpr = window.devicePixelRatio || 1;
  const snap = value => Math.round(value * dpr) / dpr;
  const x = snap(tile.x), z = snap(tile.z);
  return [x, z, snap(tile.x + tile.size) - x, snap(tile.z + tile.size) - z];
}

function drawParent(tile) {
  for (let level = tile.lod + 1; level <= 4; level++) {
    const scale = 1 << (level - tile.lod);
    const x = Math.floor(tile.tx / scale), z = Math.floor(tile.tz / scale);
    const parent = state.tileImages.get(tileKey(tile.ref, tile.dim, x, z, level, tile.ceiling));
    if (!parent?.img || parent.controller) continue;
    const width = 256 / scale;
    ctx.drawImage(parent.img, (tile.tx - x * scale) * width, (tile.tz - z * scale) * width,
      width, width, ...tileRect(tile));
    return true;
  }
  return false;
}

function drawTerrainTiles(tiles, side, ppc, partial) {
  ctx.imageSmoothingEnabled = ppc < 16;
  for (const tile of tiles) {
    if (tile.side !== side) continue;
    const entry = state.tileImages.get(tile.key);
    const { x, z, size } = tile;
    if (entry?.img) {
      ctx.drawImage(entry.img, ...tileRect(tile));
      continue;
    }
    if (!entry?.failed && drawParent(tile)) continue;
    const fallback = miniatures.get(tile.key);
    if (fallback) {
      ctx.drawImage(fallback.preview, ...tileRect(tile));
      continue;
    }
    if (partial && !entry?.failed) continue;
    if (tile.lod) {
      ctx.fillStyle = '#66323b';
      ctx.fillRect(x, z, size, size);
      continue;
    }
    // Rasterize the generated footprint once, not 256 lookups per tile on every animation frame.
    const maskKey = tile.key + (entry?.failed ? '|failed' : '|loading');
    let mask = current.masks.get(maskKey);
    if (!mask) {
      mask = document.createElement('canvas');
      mask.width = mask.height = 16;
      const context = mask.getContext('2d');
      context.fillStyle = entry?.failed ? '#66323b' : '#25415a';
      for (let dz = 0; dz < 16; dz++) {
        for (let dx = 0; dx < 16; dx++) {
          const row = chunkLookup.get((tile.tx * 16 + dx) + ',' + (tile.tz * 16 + dz));
          if (row && row[4] !== (side ? 3 : 1)) context.fillRect(dx, dz, 1, 1);
        }
      }
      remember(current.masks, maskKey, mask, 128);
    }
    ctx.drawImage(mask, x, z, size, size);
  }
}

function drawChanges(w, h, ppc) {
  const [ox, oz] = worldToScreen(0, 0);
  const colors = ['', '#22c55e', '#f59e0b', '#ef4444'];
  ctx.save();
  ctx.lineWidth = Math.min(2, ppc / 8);
  visibleRegions(state.index, ox, oz, w, h, ppc, ([cx, cz, , , status]) => {
    if (!status) return;
    const x = ox + cx * ppc;
    const z = oz + cz * ppc;
    ctx.fillStyle = ctx.strokeStyle = colors[status];
    ctx.globalAlpha = ppc < 5 ? 0.8 : 0.25;
    ctx.fillRect(x, z, Math.max(1, ppc), Math.max(1, ppc));
    if (ppc >= 5) {
      ctx.globalAlpha = 0.78;
      ctx.strokeRect(x, z, ppc, ppc);
    }
  });
  ctx.restore();
}

async function inspectSelection(rect) {
  if (!ready) return;
  invalidate();
  state.selectedRect = rect;
  updateMapControls();
  const key = frameKey();
  $('chunkHistoryList').textContent = '读取中…';
  showActivity();
  const count = (rect.x2 - rect.x1 + 1) * (rect.z2 - rect.z1 + 1);
  $('selectionInfo').innerHTML =
    `<div>维度: <b data-kind="dimension" data-resource="${esc(state.dim)}">${esc(dimensionLabel(state.dim))}</b></div>` +
    `<div>区块范围: <b>(${rect.x1}, ${rect.z1}) → (${rect.x2}, ${rect.z2})</b> (${count} 个区块)</div>` +
    `<div>方块范围: (${rect.x1 * 16}, ${rect.z1 * 16}) → (${rect.x2 * 16 + 15}, ${rect.z2 * 16 + 15})</div>`;

  draw();
  const cx = rect.x1;
  const cz = rect.z1;
  state.selectedChunk = { x: cx, z: cz };

  $('previewSection').hidden = false;
  $('previewLabel').textContent = `(${cx}, ${cz})`;
  const tokQ = authQuery();
  const failed = new Set();
  for (const side of ['A', 'B']) {
    const img = $('img' + side);
    img.style.visibility = 'hidden';
    img.onload = () => {
      img.style.visibility = 'visible';
    };
    img.onerror = () => {
      failed.add(side);
      $('swipeCaption').textContent = [...failed].join(' / ') + ' 无此区块或预览加载失败';
    };
  }
  $('imgA').src =
    `/api/map/chunk-preview?ref=${encodeURIComponent(state.refA)}&dim=${encodeURIComponent(state.dim)}&x=${cx}&z=${cz}${tokQ}`;
  if (state.refB && state.refB !== state.refA) {
    $('imgB').src =
      `/api/map/chunk-preview?ref=${encodeURIComponent(state.refB)}&dim=${encodeURIComponent(state.dim)}&x=${cx}&z=${cz}${tokQ}`;
    $('imgB').hidden = false;
    $('swipeSlider').hidden = false;
    $('swipeCaption').textContent = `左: #${state.refA}  |  右: #${state.refB}`;
  } else {
    $('imgB').hidden = true;
    $('swipeSlider').hidden = true;
    $('swipeCaption').textContent = `快照 #${state.refA}`;
  }

  let hist;
  try {
    hist = await api(`/api/map/chunk-history?dim=${encodeURIComponent(state.dim)}&x=${cx}&z=${cz}`);
  } catch (e) {
    if (state.selectedRect === rect && key === frameKey()) $('chunkHistoryList').textContent = e.message;
    return;
  }
  if (state.selectedRect !== rect || key !== frameKey()) return;
  const hEl = $('chunkHistoryList');
  if (!hist.length) {
    hEl.innerHTML = '<div class="muted">暂无变更记录</div>';
  } else {
    hEl.innerHTML = hist
      .map(
        (h) => `
      <div class="history-item">
        <div><b>#${h.snapshotId}</b> [${esc(h.branch)}] ${h.deleted ? '<span class="failed">DELETED</span>' : humanBytes(h.rawSize)}</div>
        <div class="muted">${fmtTime(h.createdAtMillis)} · ${esc(h.hashPrefix)}</div>
        ${h.message ? `<div>${esc(h.message)}</div>` : ''}
        <div class="historyActions">
          <button type="button" data-hist-a="${h.snapshotId}">设为 A</button>
          <button type="button" data-hist-b="${h.snapshotId}">设为 B</button>
          ${state.online && !h.deleted ? `<button type="button" data-hist-src="${h.snapshotId}">设为恢复源</button>` : ''}
        </div>
      </div>`,
      )
      .join('');
    hEl.querySelectorAll('[data-hist-a]').forEach((btn) => {
      btn.onclick = () => setRefs(btn.dataset.histA, state.refB);
    });
    hEl.querySelectorAll('[data-hist-b]').forEach((btn) => {
      btn.onclick = () => setRefs(state.refA, btn.dataset.histB);
    });
    hEl.querySelectorAll('[data-hist-src]').forEach((btn) => {
      btn.onclick = () => {
        const id = btn.dataset.histSrc;
        const src = $('source');
        if (![...src.options].some((o) => o.value === id)) src.add(new Option('#' + id, id));
        src.value = id;
        updateMapControls();
        toast('已设恢复来源 #' + id);
      };
    });
  }
}

let checkingDisk = false;
const diskPost = data => post('/api/cleanup',data,{'X-ForkWorld-Cleanup':'1'});
export function showDisk(status) {
  const pending = status?.selection;
  $('diskHint').textContent = !status ? '离线 Web 需指定 --cleanup-world，在线服需配置可用的保护目录。' :
    status.online ? '仅预约本次进程正常停服后执行。24 小时内有效，不会自动停服。' :
    '直接操作指定的停服世界。只读当前磁盘文件头估算，与所选历史快照无关。';
  $('diskOptions').hidden = !status || !!pending;
  $('diskCancel').hidden = !pending;
  $('diskState').textContent = (status?.phase || '') + (pending ?
    (status.release ? ' · 成功后永久删除原档' : ' · 保留原档') + ' · ' + dimensionLabel(pending.dim) + ' (' + [pending.x1,pending.z1] + ') → (' + [pending.x2,pending.z2] + ') · ' +
    fmtTime(status.expires) + ' 前有效' : '');
  if (pending) $('diskSection').open = true;
  $('diskCancel').onclick = async () => {
    try {
      await diskPost({cancel:status.id});
      showDisk(await api('/api/cleanup'));
    } catch (e) { fail(e); }
  };
}

function diskSelection() {
  return {dim:state.dim, ...state.selectedRect, entities:$('diskEntities').checked,
    poi:$('diskPoi').checked, delayMs:Number($('diskDelay').value), release:$('diskRelease').checked};
}
async function previewDisk() {
  if (checkingDisk || isBusy() || !ready || !state.selectedRect) return;
  checkingDisk = true;
  updateMapControls();
  const spec = diskSelection();
  const unchanged = () => state.page === 'map' && ready && JSON.stringify(diskSelection()) === JSON.stringify(spec);
  $('diskState').textContent = '正在核对区域文件头和保护范围…';
  try {
    const p = await diskPost(spec);
    if (!unchanged()) throw Error('选区或清理选项变化，请重新预览');
    const summary = '地形 ' + p.terrain + ' · 实体区块 ' + p.entities + ' · POI 区块 ' + p.poi +
      '\n删除文件 ' + p.removed + ' · 整理 ' + (p.files-p.removed) + ' · 世界预计缩小 ' + humanBytes(p.saved);
    $('diskState').textContent = summary;
    const phrase = spec.release ? '永久清理' : '清理';
    showConfirmModal(p.online ? '预约停服后清理' : '清理停服世界',
      [p.world, dimensionLabel(spec.dim) + ' (' + [spec.x1,spec.z1] + ') → (' + [spec.x2,spec.z2] + ')',
        summary, '原档暂存 ' + humanBytes(p.original) + ' · ' + p.backups,
        spec.release ? '成功后永久删除此次暂存的原档！预计净释放约 ' + humanBytes(p.saved) + '。请先核实独立备份。' :
        p.external ? '备份位于其他文件系统，请确认底层磁盘容量。' :
          '同盘保留原档，当前净释放为零，额外占用约 ' + humanBytes(p.staged) + '。移走备份后才能释放空间。',
        '选区内未记录的建筑也会删除。不会主动生成新区块。历史快照不变。',
        '预览有效期 90 秒。输入「' + phrase + '」确认。'].join('\n'),
      async word => {
        if (word !== phrase) throw Error('确认文字不匹配，请重新预览');
        if (!unchanged()) throw Error('选区或选项已变更');
        await submit('cleanup',{confirmToken:p.token,phrase:word});
        $('diskRelease').checked = false;
      },p.online ? '预约清理' : '暂存并清理',[phrase],true);
  } catch (e) { $('diskState').textContent = e.message; }
  finally { checkingDisk = false; updateMapControls(); }
}

async function previewHotOp(action) {
  const rect = state.selectedRect;
  const ref = $('source').value;
  const dim = state.dim;
  if (!ready || !rect || isBusy()) return;
  invalidate();
  const epoch = lastPreview;
  $('restore').disabled = $('reset').disabled = true;
  $('missing').textContent = '检查保护策略与区块状态…';
  try {
    const pv = await post('/api/actions/chunk-' + action, { ref, dim, ...rect });
    if (epoch !== lastPreview || state.page !== 'map') return;
    const isReset = action !== 'restore', immediate = action === 'regenerate';
    const n = pv.totalChunks - pv.missing.length;
    missing = pv.missing;
    draw();
    const summary = isReset
      ? immediate
          ? '删除 ' + n + ' 个地形区块后依次请求生成。可能连带加载邻区，耗时较长。失败后部分地形可能留待下次加载。'
          : '删除 ' + n + ' 个地形区块，下次加载时生成。已加载区块排队至停服处理。'
      : '已选 ' + pv.totalChunks + ' · 可恢复 ' + n + ' · 缺失 ' + missing.length + '\n红色标记为缺失区块，保留原状。';
    $('missing').textContent = summary;
    showConfirmModal(
      isReset ? (immediate ? '立即生成地形' : '按需重置地形') : '从 #' + pv.resolvedRef + ' 恢复到在线世界',
      dimensionLabel(dim) +
        ' · (' + [pv.x1, pv.z1] + ') → (' + [pv.x2, pv.z2] + ')\n' +
        summary +
        '\n保护检查通过 · 已加载 ' + pv.loadedChunks + ' · 未加载 ' + pv.unloadedChunks +
        '\n疏散玩家 ' + (pv.affectedPlayers.join('、') || '无') +
        '\n操作前备份 ' + (pv.autoBackupEnabled ? '开启' : '关闭') + ' · 凭据 60 秒有效',
      n
        ? async () => {
            if (epoch !== lastPreview || !ready || dim !== state.dim || ref !== $('source').value || rect !== state.selectedRect) {
              throw Error('选区或来源变化，请重新预览');
            }
            await submit(action, { confirmToken: pv.token });
          }
        : null,
      (isReset ? (immediate ? '立即生成 ' : '按需重置 ') : '恢复 ') + n + ' 个区块',
      [],
      true,
    );
  } catch (e) {
    if (epoch === lastPreview) $('missing').textContent = '预览失败 · ' + e.message;
  } finally {
    updateMapControls();
  }
}

export function zoomBy(factor) {
  state.pxPerChunk = Math.max(0.02, Math.min(40, state.pxPerChunk * factor));
  syncHash();
  draw();
}

export function resetMapView() {
  centerViewOnDim(state.dimensions.find((d) => d.dimension === state.dim));
  syncHash();
  draw();
}

export function setMapTool(tool) {
  state.tool = tool === 'select' ? 'select' : 'pan';
  updateMapControls();
}

export function clearSelection() {
  state.selecting = state.dragging = false;
  state.selectedRect = null;
  $('previewSection').hidden = true;
  $('selectionInfo').textContent = '已清除选区';
  invalidate();
  updateMapControls();
  showActivity();
}

export function setTerrainHeight(value) {
  clearTimeout(heightTimer);
  state.terrainY = value;
  $('autoHeight').classList.toggle('active', value === null);
  const slider = $('heightRange');
  slider.min = Math.min(-64, value ?? 64);
  slider.max = Math.max(320, value ?? 64);
  slider.value = value ?? 64;
  $('heightInput').value = value ?? '';
  syncHash();
  draw();
}

export function initMapEvents() {
  initStructures({ draw, isMapReady, focus(x,z) {
    state.camX = (x + 0.5) / 16;
    state.camZ = (z + 0.5) / 16;
    state.pxPerChunk = Math.max(18, state.pxPerChunk);
    syncHash(true);
    draw();
  } });
  const slider = $('heightRange');
  const field = $('heightInput');
  $('autoHeight').onclick = () => setTerrainHeight(null);
  slider.oninput = () => {
    field.value = slider.value;
    clearTimeout(heightTimer);
    heightTimer = setTimeout(() => setTerrainHeight(Number(slider.value)), 180);
  };
  slider.onchange = () => setTerrainHeight(Number(slider.value));
  field.onchange = () => setTerrainHeight(field.value === '' ? null
    : Math.max(-2048, Math.min(2047, Math.round(Number(field.value)))));

  setAtlasHooks({
    isReady: () => ready,
    frameKey,
    draw,
    controls: updateMapControls,
    centerViewOnDim,
    inspectSelection,
    dimensionLabel,
  });
  initAtlasEvents();

  $('timeline').oninput = (e) => {
    const id = String(state.snapshots[state.snapshots.length - 1 - Number(e.target.value)].id);
    setRefs(id, state.refB, true);
  };
  $('timeline').onchange = requestMap;
  $('selectRefA').onchange = (e) => setRefs(e.target.value, state.refB);
  $('selectRefB').onchange = (e) => setRefs(state.refA, e.target.value);
  $('swap').onclick = () => setRefs(state.refB, state.refA);
  $('selectDim').onchange = (e) => {
    transition();
    state.dim = e.target.value;
    state.selectedRect = null;
    centerViewOnDim(state.dimensions.find((d) => d.dimension === state.dim));
    requestMap();
  };
  $('viewModeGroup').onclick = (e) => {
    const mode = e.target.dataset.mode;
    if (!mode) return;
    state.mode = mode;
    if (mode !== 'terrain') state.terrainDiff = false;
    invalidate();
    updateMapControls();
    updateLegend();
    syncHash();
  };
  $('toolPan').onclick = () => setMapTool('pan');
  $('toolSelect').onclick = () => setMapTool('select');
  $('zoomIn').onclick = () => zoomBy(1.3);
  $('zoomOut').onclick = () => zoomBy(1 / 1.3);
  $('gridToggle').onclick = () => {
    state.showGrid = !state.showGrid;
    updateMapControls();
    draw();
  };
  $('terrainDiffToggle').onclick = () => {
    state.terrainDiff = !state.terrainDiff;
    updateMapControls();
    updateLegend();
    draw();
  };
  $('clearTrail').onclick = () => {
    state.playerTrail = null;
    updateTrailBanner();
    draw();
  };
  $('btnResetView').onclick = resetMapView;
  $('panelToggle').onclick = () => {
    $('panel').hidden = !$('panel').hidden;
    resizeCanvas();
  };
  $('diffBtn').onclick = () => loadDiffSummary().catch(fail);
  $('divider').oninput = draw;
  $('swipeSlider').oninput = (e) => ($('imgB').style.clipPath = 'inset(0 0 0 ' + e.target.value + '%)');

  // Custom draggable swipe handle
  const handle = $('swipeHandle');
  let swiping = false;
  const moveSwipe = (clientX) => {
    const rect = $('canvasWrap').getBoundingClientRect();
    const pct = Math.max(2, Math.min(98, ((clientX - rect.left) / Math.max(1, rect.width)) * 100));
    $('divider').value = String(pct);
    draw();
  };
  handle.addEventListener('pointerdown', (e) => {
    swiping = true;
    handle.setPointerCapture(e.pointerId);
    e.preventDefault();
  });
  handle.addEventListener('pointermove', (e) => {
    if (swiping) moveSwipe(e.clientX);
  });
  handle.addEventListener('pointerup', () => {
    swiping = false;
  });
  handle.addEventListener('keydown', (e) => {
    if (e.key === 'ArrowLeft' || e.key === 'ArrowRight') {
      const cur = Number($('divider').value);
      const next = Math.max(2, Math.min(98, cur + (e.key === 'ArrowLeft' ? -3 : 3)));
      $('divider').value = String(next);
      draw();
      e.preventDefault();
    }
  });

  $('locate').onsubmit = (e) => {
    e.preventDefault();
    const parsed = parseCoords($('coords').value);
    if (!ready || !parsed) return toast('地图就绪后输入 X Z 或 X Y Z');
    state.camX = parsed.cx + 0.5;
    state.camZ = parsed.cz + 0.5;
    state.pxPerChunk = Math.max(state.pxPerChunk, 18);
    inspectSelection({ x1: parsed.cx, x2: parsed.cx, z1: parsed.cz, z2: parsed.cz });
    syncHash(true);
  };
  $('source').onchange = () => {
    invalidate();
    updateMapControls();
  };
  $('restore').onclick = () => previewHotOp('restore');
  $('reset').onclick = () => previewHotOp($('resetTiming').value);
  $('resetTiming').onchange = invalidate;
  $('diskPreview').onclick = previewDisk;

  // Canvas interactions
  let moved = false;
  canvas.addEventListener('mousedown', (e) => {
    if (!ready || e.button !== 0) return;
    moved = false;
    const rect = canvas.getBoundingClientRect();
    const sx = e.clientX - rect.left;
    const sy = e.clientY - rect.top;
    if (e.shiftKey || state.tool === 'select') {
      state.selecting = true;
      const [wx, wz] = screenToWorld(sx, sy);
      state.selStart = [Math.floor(wx), Math.floor(wz)];
      state.selEnd = state.selStart;
    } else {
      state.dragging = true;
      canvas.classList.add('panning');
      state.dragStart = [e.clientX, e.clientY, state.camX, state.camZ];
    }
  });
  window.addEventListener('mousemove', (e) => {
    const rect = canvas.getBoundingClientRect();
    const sx = e.clientX - rect.left;
    const sy = e.clientY - rect.top;
    const [wx, wz] = screenToWorld(sx, sy);
    const cx = Math.floor(wx);
    const cz = Math.floor(wz);
    if (state.page === 'map' && sx >= 0 && sy >= 0 && sx <= rect.width && sy <= rect.height) {
      const rx = Math.floor(cx / 32);
      const rz = Math.floor(cz / 32);
      const info = chunkLookup.get(cx + ',' + cz);
      const parts = [`区块 (${cx}, ${cz})`, `方块 (${cx * 16}, ${cz * 16})`, `r.${rx}.${rz}`, `${state.pxPerChunk.toFixed(1)}px`];
      if (info) {
        parts.push(humanBytes(info[2]));
        if (state.refB) {
          const status = ['', '新增', '修改', '删除'][info[4]] || '未变';
          parts.push(status);
        }
      }
      const zone = atlasZoneAt(cx, cz);
      if (zone) parts.push(zone);
      $('hudCoords').textContent = parts.join(' | ');
    }
    if (state.selecting) {
      moved = true;
      state.selEnd = [cx, cz];
      draw();
    } else if (state.dragging && state.dragStart) {
      const dx = e.clientX - state.dragStart[0];
      const dy = e.clientY - state.dragStart[1];
      if (Math.abs(dx) > 3 || Math.abs(dy) > 3) moved = true;
      state.camX = state.dragStart[2] - dx / state.pxPerChunk;
      state.camZ = state.dragStart[3] - dy / state.pxPerChunk;
      draw();
    }
  });
  window.addEventListener('mouseup', (e) => {
    if (state.selecting) {
      state.selecting = false;
      const r = {
        x1: Math.min(state.selStart[0], state.selEnd[0]),
        z1: Math.min(state.selStart[1], state.selEnd[1]),
        x2: Math.max(state.selStart[0], state.selEnd[0]),
        z2: Math.max(state.selStart[1], state.selEnd[1]),
      };
      inspectSelection(r);
    } else if (state.dragging) {
      state.dragging = false;
      canvas.classList.remove('panning');
      draw();
      syncHash();
      if (!moved && e.target === canvas) {
        const rect = canvas.getBoundingClientRect();
        const [wx, wz] = screenToWorld(e.clientX - rect.left, e.clientY - rect.top);
        const cx = Math.floor(wx);
        const cz = Math.floor(wz);
        inspectSelection({ x1: cx, z1: cz, x2: cx, z2: cz });
      }
    }
  });
  canvas.addEventListener(
    'wheel',
    (e) => {
      e.preventDefault();
      const bounds = canvas.getBoundingClientRect();
      const x = e.clientX - bounds.left;
      const y = e.clientY - bounds.top;
      const [wx, wz] = screenToWorld(x, y);
      const factor = e.deltaY < 0 ? 1.25 : 0.8;
      state.pxPerChunk = Math.max(0.02, Math.min(40, state.pxPerChunk * factor));
      const [afterX, afterZ] = screenToWorld(x, y);
      state.camX += wx - afterX;
      state.camZ += wz - afterZ;
      syncHash();
      draw();
    },
    { passive: false },
  );
  window.addEventListener('resize', resizeCanvas);
  new ResizeObserver(() => {
    if (state.page === 'map') resizeCanvas();
  }).observe($('canvasWrap'));
}
