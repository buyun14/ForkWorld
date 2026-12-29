import { $, state } from '../state.js';
import { api } from '../api.js';
import { submit } from '../tasks.js';
import { fail, showConfirmModal, toast } from '../ui.js';
import { fmtTime, regionIndex, visibleRegions } from '../utils.js';

export const atlas = {
  rules: [],
  activity: [],
  rows: [],
  epoch: 0,
  dim: '',
  index: null,
  activityIndex: null,
  compared: false,
};

export const ATLAS_COLORS = [
  null,
  '#52bcfa',
  '#c394ff',
  null,
  null,
  '#ffac40',
  '#ef7da0',
  '#ffef58',
  '#ff6649',
];

export const covers = (z, x, y) => z.x1 <= x && x <= z.x2 && z.z1 <= y && y <= z.z2;

let savingRule = false;
let hooks = {
  isReady: () => false,
  frameKey: () => '',
  draw: () => {},
  controls: () => {},
  centerViewOnDim: () => {},
  inspectSelection: () => {},
  dimensionLabel: (id) => id,
};

export function isSavingRule() {
  return savingRule;
}

export function setAtlasHooks(next) {
  hooks = { ...hooks, ...next };
}

export function resetAtlasComparison() {
  atlas.compared = false;
  atlas.index = null;
  atlas.rows = [];
  const el = $('atlasSummary');
  if (el) el.textContent = '选择同一分支的两个快照，按时间从早到晚分析。';
}

export function atlasZoneAt(cx, cz) {
  if (atlas.dim !== state.dim) return null;
  const hit = atlas.rules.find((r) => covers(r.zone, cx, cz));
  return hit ? (hit.zone.mode === 'protect' ? '保护:' : '清理:') + hit.name : null;
}

const atlasPost = (action, data, dim = state.dim) =>
  api('/api/atlas/' + action + '?dim=' + encodeURIComponent(dim), {
    method: 'POST',
    headers: { 'X-ForkWorld-Atlas': '1' },
    body: JSON.stringify(data),
  });

function atlasRefs() {
  const a = Number(state.refA);
  const b = Number(state.refB);
  if (!a || !b || a === b) throw Error('请选择同一分支的两个不同快照');
  const branch = (id) => state.snapshots.find((s) => Number(s.id) === id)?.branch;
  if (!branch(a) || branch(a) !== branch(b)) throw Error('请选择同一分支的两个快照');
  return { from: Math.min(a, b), to: Math.max(a, b) };
}

export function drawAtlas(ctx, w, h, ppc) {
  if (!$('atlasVisible')?.checked || atlas.dim !== state.dim) return;
  const ox = w / 2 - state.camX * ppc;
  const oz = h / 2 - state.camZ * ppc;
  ctx.save();
  ctx.globalAlpha = state.mode === 'terrain' ? 0.41 : 0.92;
  const dot = (x, z, k) => {
    const a = ox + x * ppc;
    const b = oz + z * ppc;
    if (a < -ppc || b < -ppc || a > w || b > h || !ATLAS_COLORS[k]) return;
    ctx.fillStyle = ATLAS_COLORS[k];
    ctx.fillRect(a, b, Math.max(1, ppc), Math.max(1, ppc));
  };
  visibleRegions(atlas.index, ox, oz, w, h, ppc, ([x, z, k]) => dot(x, z, k));
  visibleRegions(atlas.activityIndex, ox, oz, w, h, ppc, ([x, z]) => dot(x, z, 7));
  ctx.globalAlpha = 1;
  ctx.lineWidth = 2;
  ctx.font = '600 11px sans-serif';
  for (const rule of atlas.rules) {
    const r = rule.zone;
    const rx = ox + r.x1 * ppc;
    const ry = oz + r.z1 * ppc;
    const rw = (r.x2 - r.x1 + 1) * ppc;
    const rh = (r.z2 - r.z1 + 1) * ppc;
    ctx.strokeStyle = r.mode === 'protect' ? '#40f3c8' : '#ffa649';
    ctx.fillStyle = ctx.strokeStyle + '20';
    ctx.fillRect(rx, ry, rw, rh);
    ctx.strokeRect(rx, ry, rw, rh);
    // Pill-backed readable label, hidden when too zoomed out
    if (Math.max(rw, rh) >= 28 && rule.name) {
      const label = (r.mode === 'protect' ? '🛡 ' : '✂ ') + rule.name;
      const tw = ctx.measureText(label).width;
      const lx = rx + 2;
      const ly = Math.max(14, ry - 5);
      ctx.fillStyle = 'rgba(15, 18, 28, 0.82)';
      ctx.fillRect(lx - 2, ly - 12, tw + 6, 15);
      ctx.fillStyle = ctx.strokeStyle;
      ctx.fillText(label, lx + 1, ly - 1);
    }
  }
  ctx.restore();
}

export function showActivity() {
  const r = state.selectedRect;
  let adds = 0;
  let breaks = 0;
  let last = 0;
  for (const [x, z, a, b, t] of atlas.activity) {
    if (r && !covers(r, x, z)) continue;
    adds += a;
    breaks += b;
    last = Math.max(last, t);
  }
  $('atlasActivity').textContent =
    (r ? '选区' : '本维度') +
    ' · 放置 ' +
    adds +
    ' · 破坏 ' +
    breaks +
    (last ? ' · 最近 ' + fmtTime(last) : ' · 未记录');
}

export async function loadAtlas() {
  const epoch = ++atlas.epoch;
  const dim = state.dim;
  if (atlas.dim !== dim) {
    state.selectedRect = null;
    state.selectedChunk = null;
    $('selectionInfo').textContent = '点击区块或按 Shift 拖拽框选';
    $('previewSection').hidden = true;
  }
  Object.assign(atlas, {
    rows: [],
    activity: [],
    rules: [],
    dim,
    index: null,
    activityIndex: null,
    compared: false,
  });
  $('atlasRules').replaceChildren();
  $('atlasExport').disabled = true;
  $('atlasSummary').textContent = '选择两个快照，按时间从早到晚分析。';
  hooks.draw();
  const layers = await api('/api/atlas/layers?dim=' + encodeURIComponent(dim));
  if (epoch !== atlas.epoch) return;
  Object.assign(atlas, layers);
  atlas.activityIndex = regionIndex(atlas.activity);
  for (const rule of atlas.rules) {
    const r = rule.zone;
    const row = document.createElement('div');
    const focus = document.createElement('button');
    const delBtn = document.createElement('button');
    row.className = 'atlasRow';
    focus.textContent =
      (r.mode === 'protect' ? '保护 · ' : '清理 · ') +
      rule.name +
      ' (' +
      [r.x1, r.z1] +
      ') → (' +
      [r.x2, r.z2] +
      ')' +
      (rule.days
        ? ' · 每 ' +
          rule.days +
          ' 天 · 基线 #' +
          rule.baseline +
          ' · 下次 ' +
          fmtTime(rule.nextRun) +
          ' ' +
          rule.lastResult
        : '');
    focus.onclick = () => {
      hooks.centerViewOnDim({ minChunkX: r.x1, maxChunkX: r.x2, minChunkZ: r.z1, maxChunkZ: r.z2 });
      hooks.inspectSelection(r);
    };
    delBtn.textContent = '移除';
    delBtn.onclick = () =>
      showConfirmModal('移除区域标记', rule.name + ' · 仅删除策略，不删除区块', async () => {
        await atlasPost('remove', { id: rule.id }, dim);
        await loadAtlas();
      });
    row.append(focus, delBtn);
    $('atlasRules').append(row);
  }
  showActivity();
  hooks.draw();
}

export async function applyAnalysis(t) {
  const { from, to, dimension } = t.result;
  if (
    !hooks.isReady() ||
    state.dim !== dimension ||
    !state.refB ||
    from !== Math.min(+state.refA, +state.refB) ||
    to !== Math.max(+state.refA, +state.refB)
  ) {
    return;
  }
  const key = hooks.frameKey();
  const epoch = atlas.epoch;
  const report = await api('/api/tasks?analysis=' + t.id);
  if (key !== hooks.frameKey() || epoch !== atlas.epoch) return;
  atlas.rows = report.rows;
  const counts = Array(9).fill(0);
  const protect = atlas.rules.filter((r) => r.zone.mode === 'protect');
  const trim = atlas.rules.filter((r) => r.zone.mode === 'trim');
  for (const row of atlas.rows) {
    const [x, z, k] = row;
    if (k === 5 && !protect.some((r) => covers(r.zone, x, z)) && trim.some((r) => covers(r.zone, x, z))) {
      row[2] = 8;
    }
    counts[row[2]]++;
  }
  atlas.index = regionIndex(atlas.rows);
  atlas.compared = true;
  $('atlasVisible').checked = true;
  $('atlasSummary').textContent =
    '#' +
    from +
    ' → #' +
    to +
    ' · 蓝色方块编码相同 ' +
    counts[1] +
    ' · 紫色编码变化 ' +
    counts[2] +
    '\n橙色初筛 ' +
    (counts[5] + counts[8]) +
    ' · 红色拟排除 ' +
    counts[8] +
    ' · 解析异常 ' +
    counts[6];
  $('atlasExport').disabled = !counts[8];
  hooks.draw();
  hooks.controls();
}

export function initAtlasEvents() {
  $('atlasVisible').onchange = () => hooks.draw();
  $('atlasType').onchange = () => {
    $('atlasSchedule').hidden = $('atlasType').value !== 'trim';
  };
  $('atlasSave').onclick = async () => {
    try {
      const mode = $('atlasType').value;
      const name = $('atlasName').value.trim();
      const days = mode === 'trim' ? Number($('atlasDays').value) : 0;
      if (!state.selectedRect || !name) throw Error('请框选区块并填写名称');
      if (!Number.isInteger(days) || days < 0 || days > 3650) throw Error('周期应为 0 至 3650 的整数');
      const baseline = days ? atlasRefs().from : 0;
      savingRule = true;
      hooks.controls();
      await atlasPost('rules', { name, days, baseline, zone: { ...state.selectedRect, mode } });
      $('atlasName').value = '';
      await loadAtlas();
    } catch (e) {
      toast(e.message);
    } finally {
      savingRule = false;
      hooks.controls();
    }
  };
  $('atlasCompare').onclick = async () => {
    try {
      await submit('compare', { ...atlasRefs(), dim: state.dim });
      $('atlasSummary').textContent = '任务中心可查看分析结果';
    } catch (e) {
      fail(e);
    }
  };
  $('atlasExport').onclick = () => {
    const refs = atlasRefs();
    const dim = state.dim;
    showConfirmModal(
      '生成清理副本',
      hooks.dimensionLabel(dim) + ' · 从 #' + refs.to + ' 导出，按当前规则重新计算。原世界不变。',
      () => submit('atlas', { ...refs, dim }),
      '导出副本',
    );
  };
}
