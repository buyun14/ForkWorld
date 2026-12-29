import { $, state } from '../state.js';
import { api, del } from '../api.js';
import { showConfirmModal, toast } from '../ui.js';
import { esc, fmtTime, gfsPreview } from '../utils.js';

const LANE_COLORS = ['#604bdc', '#0ea5e9', '#10b981', '#f59e0b', '#ec4899', '#8b5cf6'];
const LIMIT_STEPS = [100, 250, 500, 1000];

let branchEpoch = 0;
let hooks = {
  controls: () => {},
  refreshAll: () => {},
};

export function setSnapHooks(next) {
  hooks = { ...hooks, ...next };
}

function buildDagInfo(items) {
  const byId = new Map(items.map((s) => [s.id, s]));
  const branchLanes = new Map();
  const branchNames = [];
  for (const s of items) {
    if (!branchLanes.has(s.branch)) {
      branchLanes.set(s.branch, branchLanes.size);
      branchNames.push(s.branch);
    }
  }
  const heads = new Set((state.branches || []).map((b) => b.headSnapshotId).filter((v) => v != null));
  const laneCount = Math.max(1, Math.min(6, branchLanes.size));
  const active = new Set();
  const rows = items.map((s) => {
    const lane = (branchLanes.get(s.branch) || 0) % 6;
    const parent = byId.get(s.parentId);
    const parentLane = parent ? (branchLanes.get(parent.branch) || 0) % 6 : lane;
    const passing = [...active];
    const isHead = heads.has(s.id);
    if (parent) active.add(parentLane);
    return { lane, parentLane, hasParent: !!parent, passing, isHead, color: LANE_COLORS[lane], parentColor: LANE_COLORS[parentLane] };
  });
  return { laneCount, rows };
}

function renderDagSvg(info, laneCount) {
  const w = Math.max(24, laneCount * 16 + 8);
  const h = 58;
  const cx = (lane) => 12 + lane * 16;
  const cy = h / 2;
  const parts = [];
  for (const l of info.passing) {
    parts.push(`<line x1="${cx(l)}" y1="0" x2="${cx(l)}" y2="${h}" stroke="${LANE_COLORS[l]}" stroke-width="2" opacity="0.35"/>`);
  }
  if (info.hasParent) {
    if (info.parentLane === info.lane) {
      parts.push(`<line x1="${cx(info.lane)}" y1="${cy}" x2="${cx(info.lane)}" y2="${h}" stroke="${info.color}" stroke-width="2"/>`);
    } else {
      parts.push(`<path d="M ${cx(info.lane)} ${cy} C ${cx(info.lane)} ${h - 4}, ${cx(info.parentLane)} ${cy + 4}, ${cx(info.parentLane)} ${h}" fill="none" stroke="${info.parentColor}" stroke-width="2"/>`);
    }
  }
  if (info.isHead) {
    parts.push(`<circle cx="${cx(info.lane)}" cy="${cy}" r="6.5" fill="none" stroke="${info.color}" stroke-width="2"/>`);
  }
  return { w, h, cx: cx(info.lane), cy, parts };
}

export function renderLists() {
  $('branchList').innerHTML = ['', ...state.branches.map((b) => b.name)]
    .map(
      (name, i) =>
        `<button class="${name === state.activeBranchFilter ? 'active' : ''}" data-branch="${esc(name)}">${
          i ? esc(name) + ' · #' + (state.branches[i - 1].headSnapshotId ?? '–') : '全部分支'
        }</button>`,
    )
    .join('');

  $('tagList').innerHTML = state.tags
    .map(
      (t) =>
        `<span class="tagChip"><button type="button" data-open="${t.snapshotId}" title="${esc(t.note || '')}">${esc(t.name)} · #${t.snapshotId}</button>` +
        `<button type="button" class="tagDel" data-del-tag="${esc(t.name)}" title="删除标签" aria-label="删除标签 ${esc(t.name)}">×</button></span>`,
    )
    .join('');

  const source = state.activeBranchFilter ? state.branchRows || [] : state.snapshots;

  // Populate trigger filter options dynamically
  const triggerSel = $('snapTriggerFilter');
  if (triggerSel) {
    const triggers = [...new Set(source.map((s) => s.triggerReason).filter(Boolean))].sort();
    const prev = state.snapTrigger;
    triggerSel.replaceChildren(new Option('全部触发方式', ''), ...triggers.map((t) => new Option(t, t)));
    triggerSel.value = triggers.includes(prev) ? prev : '';
  }

  // Optional GFS dry-run preview
  let gfs = null;
  if (state.gfsPreviewOn) {
    const policy = state.policy || { latest: 24, hourly: 12, daily: 7, weekly: 4 };
    gfs = gfsPreview(source, state.branches, policy, state.branchCap);
    $('gfsSummary').textContent =
      (state.policy ? '' : '（默认规则预演）') + `保留 ${gfs.keep} · 可清理 ${gfs.prune}`;
  } else {
    $('gfsSummary').textContent = '';
  }

  const q = (state.snapSearch || '').trim().toLowerCase();
  const trig = state.snapTrigger || '';
  const list = source.filter((s) => {
    if (trig && s.triggerReason !== trig) return false;
    if (!q) return true;
    const hay = ['#' + s.id, s.message, s.branch, s.shortFingerprint, s.contentHash, ...(s.tags || [])]
      .filter(Boolean)
      .join(' ')
      .toLowerCase();
    return hay.includes(q);
  });

  $('snapCountLabel').textContent =
    list.length === source.length ? '最近 ' + list.length + ' 条' : `匹配 ${list.length} / ${source.length} 条`;

  const compactRows = (items) =>
    items
      .map(
        (s) => `<div class="snap">
      <button data-open="${s.id}">#${s.id}</button>
      <div title="${esc([s.message, s.hotspotSummary, s.contentHash].filter(Boolean).join(' · '))}">${esc(s.message || s.branch)}
      <small>${esc(s.branch)} · ${esc(s.shortFingerprint)}${s.isCheckpoint ? ' · 检查点' : ''}${s.tags?.length ? ' ' + s.tags.map((t) => '<span class="badge badge-tag">' + esc(t) + '</span>').join(' ') : ''}</small></div>
      <div>${fmtTime(s.createdAtMillis).replace(' ', '<br>')}</div>
      <div>${s.logicalHuman}<small>${s.chunkCount} 块 · ${s.modCount} Mods</small></div>
      <div class="row"><button data-open="${s.id}">打开地图 →</button></div></div>`,
      )
      .join('') || '<p>暂无快照</p>';

  const dag = buildDagInfo(list);
  const fullRows = list
    .map((s, idx) => {
      const info = dag.rows[idx];
      const svgMeta = renderDagSvg(info, dag.laneCount);
      const node = s.isCheckpoint
        ? `<rect x="${svgMeta.cx - 4}" y="${svgMeta.cy - 4}" width="8" height="8" fill="${info.color}" transform="rotate(45 ${svgMeta.cx} ${svgMeta.cy})"/>`
        : `<circle cx="${svgMeta.cx}" cy="${svgMeta.cy}" r="3.6" fill="${info.color}"/>`;
      const gfsInfo = gfs ? gfs.entries.get(s.id) : null;
      const gfsBadge = gfsInfo
        ? `<span class="badge ${gfsInfo.keep ? 'badge-keep' : 'badge-prune'}">${gfsInfo.keep ? '留' : '删'} · ${esc(gfsInfo.reason)}</span>`
        : '';
      return `<div class="snap-row">
        <svg class="snap-dag" width="${svgMeta.w}" height="${svgMeta.h}" viewBox="0 0 ${svgMeta.w} ${svgMeta.h}" aria-hidden="true">${svgMeta.parts.join('')}${node}</svg>
        <div class="snap">
          <button data-open="${s.id}">#${s.id}</button>
          <div title="${esc([s.message, s.hotspotSummary, s.contentHash].filter(Boolean).join(' · '))}">${esc(s.message || s.branch)} ${gfsBadge}
          <small>${esc(s.branch)} · ${esc(s.shortFingerprint)}${s.triggerReason ? ' · ' + esc(s.triggerReason) : ''}${s.isCheckpoint ? ' · 检查点' : ''}${s.tags?.length ? ' ' + s.tags.map((t) => '<span class="badge badge-tag">' + esc(t) + '</span>').join(' ') : ''}</small></div>
          <div>${fmtTime(s.createdAtMillis).replace(' ', '<br>')}</div>
          <div>${s.logicalHuman}<small>${s.chunkCount} 块 · ${s.modCount} Mods</small></div>
          <div class="row"><button data-a="${s.id}">${state.refA == s.id ? '✓ ' : ''}A</button><button data-b="${s.id}">${state.refB == s.id ? '✓ ' : ''}B</button><button data-tag="${s.id}">标签</button><button class="job" data-export="${s.id}">导出</button></div>
        </div>
      </div>`;
    })
    .join('') || '<p>暂无匹配的快照</p>';

  $('recent').innerHTML = compactRows(state.snapshots.slice(0, 5));
  $('snapshotList').innerHTML = fullRows;

  // Pagination button visibility
  const loadMoreBtn = $('loadMoreSnaps');
  if (loadMoreBtn) {
    const nextStep = LIMIT_STEPS.find((n) => n > state.snapLimit);
    loadMoreBtn.hidden = !nextStep || source.length < state.snapLimit;
    if (nextStep) loadMoreBtn.textContent = `加载更多快照（当前上限 ${state.snapLimit} → ${nextStep}）`;
  }

  hooks.controls();
}

export async function loadBranch(branch) {
  const epoch = ++branchEpoch;
  state.activeBranchFilter = branch;
  state.branchRows = [];
  renderLists();
  if (!branch) return;
  $('snapshotList').textContent = '读取分支…';
  try {
    const rows = await api(
      '/api/snapshots?limit=' + state.snapLimit + '&branch=' + encodeURIComponent(branch),
    );
    if (epoch !== branchEpoch) return;
    state.branchRows = rows;
    renderLists();
  } catch (e) {
    if (epoch === branchEpoch) $('snapshotList').textContent = e.message;
  }
}

export function initSnapEvents() {
  $('snapSearch')?.addEventListener('input', (e) => {
    state.snapSearch = e.target.value;
    renderLists();
  });
  $('snapTriggerFilter')?.addEventListener('change', (e) => {
    state.snapTrigger = e.target.value;
    renderLists();
  });
  $('gfsPreviewToggle')?.addEventListener('change', async (e) => {
    state.gfsPreviewOn = e.target.checked;
    if (state.gfsPreviewOn && state.online && !state.policy) {
      try {
        const data = await api('/api/backup-policy');
        state.policy = data.policy;
        state.branchCap = data.branchCap || 0;
      } catch { /* fall back to default preview */ }
    }
    renderLists();
  });
  $('loadMoreSnaps')?.addEventListener('click', () => {
    const nextStep = LIMIT_STEPS.find((n) => n > state.snapLimit);
    if (!nextStep) return;
    state.snapLimit = nextStep;
    if (state.activeBranchFilter) loadBranch(state.activeBranchFilter);
    hooks.refreshAll();
  });
  $('tagList')?.addEventListener('click', (e) => {
    const btn = e.target.closest('[data-del-tag]');
    if (!btn) return;
    const tagName = btn.dataset.delTag;
    showConfirmModal(
      '删除标签',
      `移除标签「${tagName}」？该快照将不再受此标签保护。`,
      async () => {
        await del('/api/tags/' + encodeURIComponent(tagName));
        toast('已删除标签 · ' + tagName);
        await hooks.refreshAll();
      },
      '删除',
      [],
      true,
    );
  });
}
