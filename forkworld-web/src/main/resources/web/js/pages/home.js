import { $, state } from '../state.js';
import { api, post } from '../api.js';
import { dimensionLabel } from '../catalog.js';
import { showConfirmModal, toast } from '../ui.js';
import { esc, fmtTime, gfsPreview, humanBytes } from '../utils.js';

let currentPolicy = null;
let policyLoading = false;
let onLocateOp = () => {};
let onOpenSnap = () => {};

export function setHomeHooks({ locateOp, openSnap }) {
  if (locateOp) onLocateOp = locateOp;
  if (openSnap) onOpenSnap = openSnap;
}

export function renderHome(st) {
  const s = st.stats;
  $('topStats').innerHTML = [
    ['快照总数', s.snapshotCount],
    ['唯一对象', s.uniqueBlobs.toLocaleString()],
    ['原始数据', humanBytes(s.totalRawBytes)],
    ['实际存储', humanBytes(s.totalStoredBytes)],
  ]
    .map(([name, v]) => '<div>' + name + '<b>' + v + '</b></div>')
    .join('');

  $('storage').textContent =
    '数据库 ' +
    humanBytes(s.dbFileBytes) +
    ' · 压缩比 ' +
    st.compressionPercent +
    '% · 色板 ' +
    (st.materialColors || '内置');

  // Live server status bar
  const liveBar = $('liveBar');
  if (st.live && st.onlineServer) {
    const l = st.live;
    const parts = [
      `<span>当前分支 <b>${esc(l.activeBranch || 'main')}</b></span>`,
      `<span>在线玩家 <b>${l.playersOnline ?? 0}</b></span>`,
      `<span>待备份脏区块 <b>${(l.dirtyChunks ?? 0).toLocaleString()}</b> (${l.dirtyRegions ?? 0} 个区域)</span>`,
    ];
    if (l.busy) parts.push('<span class="badge badge-warn">后台忙碌</span>');
    if (l.lastSummary) parts.push(`<span class="muted">上次：${esc(l.lastSummary)}</span>`);
    liveBar.innerHTML = parts.join('');
    liveBar.hidden = false;
  } else {
    liveBar.hidden = true;
    liveBar.replaceChildren();
  }

  // Pending deferred ops card
  const pending = Array.isArray(st.pendingOps) ? st.pendingOps : [];
  state.pendingOps = pending;
  const pCard = $('pendingOpsCard');
  if (pending.length) {
    pCard.hidden = false;
    $('pendingOpsCount').textContent = pending.length + ' 项';
    $('pendingOpsList').innerHTML = pending
      .map(
        (op) => `<div class="pendingRow">
          <span><span class="badge badge-warn">${esc(op.opType)}</span>
            <b>${esc(dimensionLabel(op.dimension))}</b> · 区块 (${op.chunkX}, ${op.chunkZ})
            ${op.snapshotRef ? '· 来源 #' + esc(op.snapshotRef) : ''}
            <small>${fmtTime(op.createdAtMillis)} · ${esc(op.status)}</small></span>
          <button type="button" data-locate-op="${esc(op.dimension)}" data-cx="${op.chunkX}" data-cz="${op.chunkZ}">地图定位</button>
        </div>`,
      )
      .join('');
    $('pendingOpsList').querySelectorAll('[data-locate-op]').forEach((btn) => {
      btn.onclick = () =>
        onLocateOp({
          dim: btn.dataset.locateOp,
          cx: Number(btn.dataset.cx),
          cz: Number(btn.dataset.cz),
        });
    });
  } else {
    pCard.hidden = true;
    $('pendingOpsList').replaceChildren();
  }

  // Web performance & cache stats
  const perf = st.webPerformance;
  const perfDetails = $('perfDetails');
  if (perf) {
    perfDetails.hidden = false;
    const c = perf.cache || {};
    const surfaces = perf.surfaces;
    const reqs = perf.requests || 0;
    const avg = reqs ? (perf.elapsedMillis / reqs).toFixed(1) : '0.0';
    $('perfStats').innerHTML =
      `累计请求 ${reqs.toLocaleString()} · 累计耗时 ${(perf.elapsedMillis || 0).toLocaleString()} ms（均 ${avg} ms）<br>` +
      `响应缓存 ${humanBytes(c.bytes || 0)} · 命中 ${c.hits || 0} · 未命中 ${c.misses || 0} · 合并 ${c.joined ?? c.coalesced ?? 0}` +
      (surfaces ? `<br>地表缓存 ${surfaces.entries} / ${surfaces.capacity} · 命中 ${surfaces.hits} · 未命中 ${surfaces.misses}` +
        (surfaces.diskEnabled ? `<br>地形磁盘缓存 · 命中 ${surfaces.diskHits} · 写入 ${surfaces.diskWrites} · 待写 ${surfaces.diskQueued || 0} · 跳过 ${surfaces.diskDropped || 0} · 后台处理 ${st.terrainWarmed || 0} 张` : '') : '');
  } else {
    perfDetails.hidden = true;
  }

  renderTrend();
}

export function renderTrend() {
  const snaps = state.snapshots || [];
  const points = snaps.slice(0, 24).reverse();
  const metric = state.trendMetric || 'chunks';
  $('trendHint').textContent = '最近 ' + points.length + ' 次快照';
  if (!points.length) {
    $('trend').textContent = '暂无快照';
    return;
  }
  const values = points.map((s, i) => {
    if (metric === 'bytes') return s.logicalBytes || 0;
    if (metric === 'delta') {
      if (i === 0) return 0;
      return Math.max(0, (s.logicalBytes || 0) - (points[i - 1].logicalBytes || 0));
    }
    return s.chunkCount || 0;
  });
  const max = Math.max(1, ...values);
  const fmtVal = (v) => (metric === 'chunks' ? v.toLocaleString() + ' 块' : humanBytes(v));

  const rects = points
    .map((s, i) => {
      const val = values[i];
      const w = 600 / points.length;
      const h = Math.max(3, (112 * val) / max);
      const x = w * (i + 0.5) - Math.min(16, w * 0.36);
      const rw = Math.min(32, w * 0.72);
      const fill = i === points.length - 1 ? 'var(--accent)' : 'var(--accent-soft)';
      return `<rect data-open-snap="${s.id}" x="${x}" y="${120 - h}" width="${rw}" height="${h}" rx="3" fill="${fill}"><title>#${s.id} · ${fmtVal(val)} · ${esc(s.message || s.branch)}</title></rect>`;
    })
    .join('');

  $('trend').innerHTML =
    `<svg viewBox="0 0 600 120" preserveAspectRatio="none">${rects}</svg>` +
    `<small><span>#${points[0].id}</span><span>最新 ${fmtVal(values.at(-1))}</span><span>#${points.at(-1).id}</span></small>`;

  $('trend').querySelectorAll('[data-open-snap]').forEach((rect) => {
    rect.onclick = () => onOpenSnap(rect.getAttribute('data-open-snap'));
  });
}

export function initTrendMetric() {
  const sel = $('trendMetric');
  if (!sel) return;
  sel.onchange = () => {
    state.trendMetric = sel.value;
    renderTrend();
  };
}

function readPolicyFields(form) {
  const next = {};
  for (const input of form.querySelectorAll('input')) {
    next[input.name] = input.type === 'checkbox' ? input.checked : input.valueAsNumber;
  }
  return next;
}

function updatePolicyPreview(form) {
  const previewEl = $('policyPreview');
  if (!previewEl) return;
  const draft = readPolicyFields(form);
  const res = gfsPreview(state.snapshots, state.branches, draft, state.branchCap);
  const scopeNote = state.snapshots.length >= state.snapLimit ? '（仅基于已加载的最近 ' + state.snapshots.length + ' 份）' : '';
  previewEl.innerHTML =
    `预演结果${scopeNote}：` +
    `<span class="badge badge-keep">保留 ${res.keep}</span> ` +
    `<span class="badge ${res.prune ? 'badge-prune' : 'badge-cached'}">可清理 ${res.prune}</span>` +
    (state.branchCap ? ` · 另有每分支上限 ${state.branchCap} 份` : '');
}

function showPolicy(data) {
  const form = $('backupPolicy');
  currentPolicy = data.policy;
  state.policy = data.policy;
  state.branchCap = data.branchCap || 0;
  for (const input of form.querySelectorAll('input')) {
    const value = currentPolicy[input.name];
    if (input.type === 'checkbox') input.checked = value;
    else input.value = value;
  }
  $('policyState').textContent = data.maintenance;
  $('policyNotice').textContent =
    (data.branchCap ? '另有每分支上限 ' + data.branchCap + ' 份。' : '') +
    '保留每个分支头和带标签快照。空服维护期间若有人进入，会在下一次删除或 GC 前暂停。长期有人在线时请关注剩余空间。';
  $('policySave').disabled = false;
  updatePolicyPreview(form);
}

async function readPolicy() {
  if (policyLoading) return;
  policyLoading = true;
  $('policySave').disabled = true;
  $('policyState').textContent = '读取中…';
  try {
    showPolicy(await api('/api/backup-policy'));
  } catch (e) {
    $('policyState').textContent = e.message;
  } finally {
    policyLoading = false;
  }
}

export function initBackupPolicy() {
  const form = $('backupPolicy');
  if (!form) return;
  form.addEventListener('input', () => updatePolicyPreview(form));
  $('policyToggle').onclick = () => {
    form.hidden = !form.hidden;
    $('policyToggle').setAttribute('aria-expanded', String(!form.hidden));
    if (!form.hidden) readPolicy();
  };
  $('policyReload').onclick = readPolicy;
  form.onsubmit = (e) => {
    e.preventDefault();
    if (!currentPolicy || policyLoading) return;
    const expected = currentPolicy;
    const next = {};
    const changes = [];
    for (const input of form.querySelectorAll('input')) {
      const value = input.type === 'checkbox' ? input.checked : input.valueAsNumber;
      const key = input.name;
      next[key] = value;
      const label = (v) => (typeof v === 'boolean' ? (v ? '开' : '关') : v);
      if (value !== expected[key]) {
        changes.push(input.parentElement.textContent.trim() + '　' + label(expected[key]) + ' → ' + label(value));
      }
    }
    if (!changes.length) return toast('没有变更');
    const tighter =
      ['latest', 'hourly', 'daily', 'weekly'].some((k) => next[k] < expected[k]) ||
      (!expected.latest &&
        !expected.hourly &&
        !expected.daily &&
        !expected.weekly &&
        (next.latest || next.hourly || next.daily || next.weekly));
    if (tighter) changes.push('保留范围可能缩小，后续自动维护可能永久删除旧快照。');
    if (!next.idleMaintenance) changes.push('允许有人在线时裁剪与回收，可能增加磁盘等待。');
    if (!next.scheduled && !next.lastLeave) changes.push('定时和离线备份均已关闭。');
    changes.push('保存到服务端配置，仅影响后续任务。保存本身不触发备份或清理。');
    showConfirmModal(
      '确认修改备份策略',
      changes.join('\n'),
      async () => {
        const data = await post('/api/backup-policy', { expected, next }, { 'X-ForkWorld-Policy': '1' });
        showPolicy(data);
        toast('备份策略已保存');
      },
      '保存策略',
      [],
      !!tighter,
    );
  };
}
