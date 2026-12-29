import { $ } from './state.js';
import { api, post } from './api.js';
import { dimensionLabel } from './catalog.js';
import { toast, fail } from './ui.js';
import { esc, fmtTime, humanBytes } from './utils.js';

export const labels = {
  hot: '游戏内区块操作',
  backup: '创建快照',
  saving: '保存世界',
  flushing: '等待写盘',
  snapshot: '写入快照',
  verify: '完整性校验',
  gc: '回收孤立对象',
  export: '导出快照',
  atlas: '导出清理副本',
  compare: 'Atlas 分析',
  restore: '恢复区块',
  reset: '按需重置',
  regenerate: '立即生成',
  cleanup: '空间清理',
  assets: '扫描模组资源',
};

const BACKUP_STEPS = [
  ['saving', '保存世界'],
  ['flushing', '等待写盘'],
  ['snapshot', '写入快照'],
];

let tasks = [];
let submitting = false;
let uncertain = false;
let polling = null;
let pollTimer = null;
let tickTimer = null;

let hooks = {
  controls: () => {},
  onRefresh: () => {},
  onAnalysis: async () => {},
};

export function setTaskHooks(next) {
  hooks = { ...hooks, ...next };
}

export function isUncertain() {
  return uncertain;
}

export function isBusy() {
  return submitting || uncertain || tasks.some((t) => t.status === 'running');
}

export function liveTask() {
  return tasks.find((t) => t.status === 'running') || null;
}

export function resultText(t) {
  const r = t.result || {};
  if (t.error) return t.error;
  if (t.status === 'running') return '正在' + (labels[t.phase] || t.phase) + '…';
  if (r.path) return r.path + ' · ' + r.retained + ' 条记录';
  if (r.snapshotId) return '快照 #' + r.snapshotId;
  if (r.checked != null) return '已校验 ' + r.checked + ' 个对象';
  if (r.deletedBlobs != null) return '回收 ' + humanBytes(r.reclaimedStoredBytes);
  if (r.changes != null) {
    return dimensionLabel(r.dimension) + ' · #' + r.from + ' → #' + r.to + ' · ' + r.changes + ' 条变化';
  }
  if (r.jarCount != null && r.nameCount != null) {
    return `扫描 ${r.rescannedJars}/${r.jarCount} 个 JAR · 名称 ${r.nameCount} · 图标 ${r.iconCount} · 地形色 ${r.colorCount}`;
  }
  return r.message || '完成';
}

function renderSteps(t) {
  if (t.action !== 'backup') return '';
  const idx = BACKUP_STEPS.findIndex(([k]) => k === t.phase);
  return (
    '<div class="task-steps">' +
    BACKUP_STEPS.map(([key, name], i) => {
      const cls =
        t.status === 'success' || (t.status === 'running' && idx > i)
          ? 'done'
          : t.status === 'running' && idx === i
            ? 'active'
            : '';
      return `<span class="${cls}">${name}</span>`;
    }).join('') +
    '</div>'
  );
}

export function updateTaskIndicator() {
  const live = liveTask();
  $('running').textContent = live ? '1' : '';
  const statusEl = $('taskStatus');
  statusEl.hidden = !isBusy();
  statusEl.textContent = uncertain ? '状态待核实 · 查询任务' : live ? resultText(live) : '提交中…';

  clearInterval(tickTimer);
  if (live) {
    tickTimer = setInterval(() => {
      document.querySelectorAll('[data-task-elapsed]').forEach((el) => {
        const started = Number(el.dataset.taskElapsed);
        el.textContent = (Math.max(0, Date.now() - started) / 1000).toFixed(1) + ' s';
      });
    }, 1000);
  }
}

export function renderTasks() {
  const listEl = $('taskList');
  if (!listEl) return;
  listEl.innerHTML =
    tasks
      .map(
        (t) => `<div class="task">
      <div><b>${esc(labels[t.action] || t.action)}</b><small class="${t.status}">${
        { running: '进行中', failed: '失败', success: '成功' }[t.status] || t.status
      } · ${esc(labels[t.phase] || t.phase)}</small></div>
      <div>${esc(resultText(t))}${renderSteps(t)}<small>${fmtTime(t.started)}　${esc(t.id)}</small></div>
      <div><span ${t.ended ? '' : `data-task-elapsed="${t.started}"`}>${(Math.max(0, (t.ended || Date.now()) - t.started) / 1000).toFixed(1)} s</span>
      ${t.result?.snapshotId ? '<button data-open="' + t.result.snapshotId + '">查看快照</button>' : ''}</div></div>`,
      )
      .join('') || '<p>本次服务还没有任务。</p>';
  updateTaskIndicator();
  hooks.controls();
}

export async function poll() {
  clearTimeout(pollTimer);
  if (document.hidden || submitting) return;
  if (polling) return polling;
  polling = (async () => {
    try {
      const active = tasks.find((t) => !t.ended);
      let next;
      if (active && !uncertain) {
        try {
          const item = await api('/api/tasks?id=' + active.id);
          next = tasks.map((t) => (t.id === item.id ? item : t));
        } catch (e) {
          if (e.status !== 400) throw e;
        }
      }
      if (!next) next = await api('/api/tasks');
      const finished = next.filter((t) => t.ended && tasks.some((p) => p.id === t.id && !p.ended));
      tasks = next;
      uncertain = false;
      renderTasks();
      for (const t of finished) {
        toast((labels[t.action] || t.action) + (t.error ? '失败' : '成功') + ' · ' + resultText(t), 6000);
        if (t.action === 'assets' && !t.error) {
          hooks.onAssetsUpdated?.();
          hooks.onRefresh();
        } else if (t.result?.snapshotId || t.action === 'gc' || ['reset', 'regenerate', 'cleanup', 'restore', 'hot'].includes(t.action)) {
          hooks.onRefresh();
        }
        if (t.action === 'compare' && !t.error) hooks.onAnalysis(t).catch(fail);
      }
    } catch {
      uncertain = true;
      updateTaskIndicator();
      hooks.controls();
    } finally {
      polling = null;
      if (isBusy() && !document.hidden) pollTimer = setTimeout(poll, uncertain ? 5000 : 850);
    }
  })();
  return polling;
}

export async function submit(action, args = {}) {
  if (isBusy()) throw Error('存在进行中或状态待核实的任务');
  submitting = true;
  updateTaskIndicator();
  hooks.controls();
  try {
    await polling;
    const t = await post('/api/tasks', { action, ...args }, { 'X-ForkWorld-Task': '1' });
    tasks = [{ ...t, status: 'running', ended: 0 }, ...tasks.filter((p) => p.id !== t.id)];
    toast('已受理 · ' + (labels[action] || action) + ' · ' + t.id.slice(0, 8));
    renderTasks();
  } catch (e) {
    if (!e.status || e.status >= 500) {
      uncertain = true;
      throw Error('状态待核实，请到任务中心核对，未自动重发。');
    }
    throw Error('未受理 · ' + e.message);
  } finally {
    submitting = false;
    updateTaskIndicator();
    hooks.controls();
    poll();
  }
}

export function initTaskEvents() {
  document.addEventListener('visibilitychange', () => {
    if (document.hidden) clearTimeout(pollTimer);
    else poll();
  });
  window.addEventListener('online', poll);
}
