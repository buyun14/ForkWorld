import { $, state, syncHash } from '../state.js';
import { api, authHeaders, clearInspectionCache, download, post, readInspection } from '../api.js';
import { iconSrc, names, resourceLabel, updateIcon, updateLabel } from '../catalog.js';
import { showConfirmModal, toast } from '../ui.js';
import { esc, fmtTime, humanBytes, playerGroups, possibleMoves } from '../utils.js';

let inspectionEpoch = 0;
let pendingRead = Promise.resolve();
let viewMode = 'grid'; // 'grid' | 'table'
let onLocateMap = () => {};

export function setPlayersHooks({ locateMap }) {
  if (locateMap) onLocateMap = locateMap;
}

export function bumpInspectionEpoch() {
  inspectionEpoch++;
}

export function runInspection(target, run) {
  const epoch = ++inspectionEpoch;
  const current = () => epoch === inspectionEpoch;
  target.textContent = '正在读取…';
  pendingRead = pendingRead.then(async () => {
    if (!current()) return;
    try {
      await run(current);
    } catch (e) {
      if (current()) target.textContent = '读取失败 · ' + e.message;
    }
  });
}

function table(head, rows) {
  return (
    '<table class="inspectTable"><thead><tr>' +
    head.map((h) => '<th>' + esc(h) + '</th>').join('') +
    '</tr></thead><tbody>' +
    rows
      .map(
        ([changed, ...cells]) =>
          '<tr' +
          (changed ? ' class="delta"' : '') +
          '>' +
          cells.map((v) => '<td>' + esc(v ?? '—') + '</td>').join('') +
          '</tr>',
      )
      .join('') +
    '</tbody></table>'
  );
}

function itemCell(cell, item) {
  if (!item) return;
  const node = resourceLabel('item', item.id || '?');
  node.className = 'stackName';
  node.dataset.suffix = ' × ' + (item.count ?? item.Count ?? 1);
  updateLabel(node);
  updateIcon(node);
  cell.replaceChildren(node);
  const parts = Object.entries(item.components || {});
  if (parts.length) {
    const info = document.createElement('details');
    const summary = document.createElement('summary');
    summary.textContent = '组件 · ' + parts.length;
    info.append(summary);
    for (const [key, value] of parts) {
      const row = document.createElement('small');
      row.append(resourceLabel('component', key), ' · ' + value);
      info.append(row);
    }
    cell.append(info);
  }
}

function recoveryChange(text) {
  const kind = text.startsWith('位置 ') ? 'dimension' : 'item';
  return text.replace(/[a-z0-9_.-]+:[a-z0-9_./-]+/g, (id) => names.label(kind, id));
}

const recoveryPost = (data) => post('/api/players/recover', data, { 'X-ForkWorld-Player': '1' });

function recoveryStatus(status) {
  const bar = $('recoveryStatus');
  const job = status.pending;
  bar.textContent =
    status.mode === 'startup'
      ? '重启时应用 · 计划有效期 24 小时'
      : status.mode === 'offline'
        ? '离线恢复 · 确认后立即写入指定世界'
        : '只读 · 离线恢复需启动 Web 时指定 --player-world';
  if (status.last) bar.append('　上次启动结果：' + status.last);
  if (!job) return;
  bar.append('　待恢复 #' + job.ref + ' · ' + job.uuid + ' · 截止 ' + fmtTime(job.expires) + ' ');
  const cancel = document.createElement('button');
  cancel.textContent = '取消计划';
  cancel.onclick = () =>
    showConfirmModal(
      '取消玩家恢复',
      job.uuid + ' · #' + job.ref,
      async () => {
        await recoveryPost({ cancel: job.id });
        clearInspectionCache();
        loadPlayers($('playersRef').value, $('playersBase').value);
        toast('计划已取消，保护备份保留');
      },
      '取消计划',
    );
  bar.append(cancel);
}

function durabilityInfo(item) {
  const c = item?.components;
  if (!c) return null;
  const dmg = Number(c['minecraft:damage']);
  const max = Number(c['minecraft:max_damage']);
  if (!Number.isFinite(dmg) || !Number.isFinite(max) || max <= 0 || dmg <= 0) return null;
  const ratio = Math.max(0, Math.min(1, (max - dmg) / max));
  const color = ratio > 0.5 ? '#22c55e' : ratio > 0.2 ? '#f59e0b' : '#ef4444';
  return { ratio, color };
}

function searchText(...items) {
  return items.filter(Boolean).flatMap(item => [
    item.id, names.name('item', item.id), ...Object.entries(item.components || {}).flat(),
  ]).join(' ').toLowerCase();
}

function createSlotButton(slot, item, oldItem, both, keyName, detailEl, formRef) {
  const btn = document.createElement('button');
  btn.type = 'button';
  btn.className = 'mc-slot' + (item ? '' : ' empty');
  btn.dataset.slot = String(slot);
  btn.dataset.inv = keyName;
  const changed = both && oldItem?.hash !== item?.hash;
  if (changed) {
    btn.classList.add(!oldItem ? 'delta-add' : !item ? 'delta-del' : 'delta-mod');
  }
  const active = item || oldItem;
  if (active) {
    const labelText = names.label('item', active.id || '?');
    const count = active.count ?? active.Count ?? 1;
    btn.title = `槽位 ${slot} · ${labelText} × ${count}`;
    btn.dataset.searchText = searchText(item, oldItem);
    if (changed && oldItem && item) btn.title += ' · 基准 ' + names.label('item', oldItem.id);
    const src = iconSrc(active.id);
    if (src) {
      const img = document.createElement('img');
      img.src = src;
      img.alt = '';
      img.loading = 'lazy';
      btn.append(img);
    } else {
      const abbr = document.createElement('span');
      abbr.className = 'mc-slot-abbr';
      const short = (names.name('item', active.id) || active.id?.split(':').pop() || '?').slice(0, 4);
      abbr.textContent = short;
      btn.append(abbr);
    }
    if (count > 1) {
      const c = document.createElement('span');
      c.className = 'mc-slot-count';
      c.textContent = String(count);
      btn.append(c);
    }
    const dur = durabilityInfo(active);
    if (dur) {
      const bar = document.createElement('span');
      bar.className = 'mc-durability';
      const fill = document.createElement('i');
      fill.style.width = Math.round(dur.ratio * 100) + '%';
      fill.style.background = dur.color;
      bar.append(fill);
      btn.append(bar);
    }
  } else {
    btn.title = `槽位 ${slot} · 空`;
  }

  btn.onclick = () => {
    // Update detail box
    if (!active) {
      detailEl.textContent = `槽位 ${slot} · 空`;
      return;
    }
    detailEl.replaceChildren();
    const title = document.createElement('b');
    title.textContent = '槽位 ' + slot + (keyName === 'inventory' || keyName === 'ender' ? '' : ' · 只读');
    detailEl.append(title);
    for (const [label, stack] of [...(both ? [['基准', oldItem]] : []), ['目标', item]]) {
      const line = document.createElement('div');
      line.append(label + ' · ');
      if (stack) {
        const content = document.createElement('span');
        itemCell(content, stack);
        line.append(content);
      }
      else line.append('空');
      detailEl.append(line);
    }
    // Bidirectional toggle with recovery form when open & source item exists
    const form = formRef.current;
    if (form && form.open && item && keyName !== 'readonly' && keyName !== 'storage') {
      const cb = form.querySelector(`input[name="${keyName}"][value="${slot}"]`);
      if (cb && !cb.disabled) {
        cb.checked = !cb.checked;
        btn.classList.toggle('selected', cb.checked);
      }
    }
  };
  return btn;
}

function playerTools(pane, id, ref, data, recovery, hash, formRef, playerLabel) {
  const trailPoints = [];
  if (data.Dimension && Array.isArray(data.Pos)) {
    const cx = Math.floor(data.Pos[0] / 16);
    const cz = Math.floor(data.Pos[2] / 16);
    trailPoints.push({ ref: String(ref), dim: data.Dimension, cx, cz, ts: Date.now() });
    const locBtn = document.createElement('button');
    locBtn.textContent = '在地图中定位';
    locBtn.onclick = () => onLocateMap({ ref: String(ref), dim: data.Dimension, cx, cz });
    pane.querySelector('.profileActions').append(locBtn);
  }

  const trail = document.createElement('div');
  trail.className = 'trailList';
  const showTrailBtn = document.createElement('button');
  showTrailBtn.textContent = '在地图显示轨迹';
  showTrailBtn.hidden = true;
  showTrailBtn.onclick = () => {
    const currentDim = trailPoints[0]?.dim || data.Dimension;
    const sameDim = trailPoints.filter((p) => p.dim === currentDim);
    if (!sameDim.length) return toast('当前维度无轨迹点');
    onLocateMap({
      ref: String(ref),
      dim: currentDim,
      cx: sameDim[0].cx,
      cz: sameDim[0].cz,
      trail: { label: playerLabel, dim: currentDim, points: sameDim },
    });
  };

  const history = document.createElement('button');
  history.textContent = '查看位置轨迹';
  pane.querySelector('.profileActions').append(history, showTrailBtn);
  pane.querySelector('.profileActions').after(trail);

  const snapshots = new Map(state.snapshots.map((s) => [String(s.id), s]));
  let cursor = String(ref);
  let point = data;
  trailPoints.length = 0;

  history.onclick = async () => {
    history.disabled = true;
    const epoch = inspectionEpoch;
    try {
      for (let n = 0; n < 5 && snapshots.has(cursor); n++) {
        const snap = snapshots.get(cursor);
        if (cursor !== String(ref)) {
          const next = await api('/api/players/position?ref=' + cursor + '&uuid=' + id + '&previous=' + hash);
          if (!next.unchanged) {
            point = next.point;
            hash = next.hash;
          }
        }
        if (epoch !== inspectionEpoch || !pane.contains(trail)) return;
        const dim = point.Dimension || '';
        const hasPos = Array.isArray(point.Pos) && point.Pos.length >= 3;
        const cx = hasPos ? Math.floor(point.Pos[0] / 16) : 0;
        const cz = hasPos ? Math.floor(point.Pos[2] / 16) : 0;
        if (dim && hasPos) {
          trailPoints.push({ ref: cursor, dim, cx, cz, ts: snap.createdAtMillis });
          showTrailBtn.hidden = false;
        }
        const line = document.createElement('div');
        line.className = 'trailItem';
        line.append(
          '#' + cursor + ' · ' + fmtTime(snap.createdAtMillis) + '　',
          resourceLabel('dimension', dim || '未知维度'),
          '　' + (hasPos ? point.Pos.map(Math.floor).join(' / ') : '未知位置'),
        );
        if (dim && hasPos) {
          const jump = document.createElement('button');
          jump.textContent = '定位';
          jump.onclick = () => onLocateMap({ ref: cursor, dim, cx, cz });
          line.append(jump);
        }
        trail.append(line);
        cursor = String(snap.parentId);
        if (snapshots.has(cursor)) await new Promise((resolve) => setTimeout(resolve, 120));
        if (epoch !== inspectionEpoch) return;
      }
      history.textContent = snapshots.has(cursor) ? '再读 5 个历史点' : '已到可用历史起点';
    } catch (e) {
      toast('轨迹暂停 · ' + e.message);
    } finally {
      history.disabled = !snapshots.has(cursor);
    }
  };

  if (recovery.mode === 'disabled' || recovery.pending) return;
  const form = document.createElement('details');
  form.className = 'playerRestore';
  form.innerHTML =
    '<summary>从快照 #' +
    ref +
    ' 选择恢复项（展开后可直接在上方格子点击勾选）</summary>' +
    '<p>以下选项以当前磁盘原档为目标。对比基准只用于查看，不参与写入。</p>' +
    '<label><input type="checkbox" name="xp">经验等级与进度</label>' +
    '<label><input type="checkbox" name="position">维度与位置</label>' +
    '<label><input type="checkbox" name="allEnder">整个末影箱（含清空）</label>';
  for (const [key, name, title] of [
    ['Inventory', 'inventory', '背包'],
    ['EnderItems', 'ender', '末影箱'],
  ]) {
    if (!Array.isArray(data[key]) || !data[key].length) continue;
    const group = document.createElement('fieldset');
    group.innerHTML = '<legend>' + title + ' · 选择来源槽位</legend>';
    for (const i of data[key]) {
      if (!Number.isInteger(i.Slot)) continue;
      const label = document.createElement('label');
      label.innerHTML = '<input type="checkbox" name="' + name + '" value="' + i.Slot + '">';
      label.append(i.Slot + ' · ', resourceLabel('item', i.id), ' × ' + (i.count ?? i.Count ?? 1));
      group.append(label);
    }
    form.append(group);
  }
  const all = form.querySelector('[name=allEnder]');
  const syncSlotHighlights = () => {
    pane.querySelectorAll('.mc-slot').forEach((slotBtn) => {
      if (!['inventory', 'ender'].includes(slotBtn.dataset.inv)) return;
      const cb = form.querySelector(
        `input[name="${slotBtn.dataset.inv}"][value="${slotBtn.dataset.slot}"]`,
      );
      slotBtn.classList.toggle('selected', !!cb?.checked);
    });
  };
  all.onchange = () => {
    form.querySelectorAll('[name=ender]').forEach((input) => (input.disabled = all.checked));
    syncSlotHighlights();
  };
  form.addEventListener('change', syncSlotHighlights);

  const btn = document.createElement('button');
  btn.textContent = '预览磁盘变更';
  btn.className = 'primary';
  form.append(btn);
  trail.after(form);
  formRef.current = form;

  btn.onclick = async () => {
    const slots = (key) => [...form.querySelectorAll('[name=' + key + ']:checked')].map((el) => Number(el.value));
    const selection = {
      inventory: slots('inventory'),
      ender: slots('ender'),
      allEnder: all.checked,
      xp: form.querySelector('[name=xp]').checked,
      position: form.querySelector('[name=position]').checked,
    };
    btn.disabled = true;
    try {
      const plan = await recoveryPost({ uuid: id, ref: Number(ref), selection });
      if (!pane.contains(form) || state.page !== 'players') return;
      const warning =
        '恢复可能覆盖物品或复制已转移的物品。' +
        (selection.position ? '位置不检查地形安全。' : '') +
        (plan.scheduled ? '请保持玩家离线，重启时再次核验。' : '离线模式无法核实运行环境，请确认世界与模组匹配。');
      showConfirmModal(
        '确认恢复 · #' + ref,
        [
          id,
          plan.world,
          '当前原档 ' + plan.original.slice(0, 12),
          ...plan.changes.map(recoveryChange),
          warning,
          '确认后保存原档。预览有效期 90 秒。',
        ].join('\n'),
        async () => {
          const result = await recoveryPost({ token: plan.token });
          clearInspectionCache();
          loadPlayers($('playersRef').value, $('playersBase').value);
          toast((result.scheduled ? '已安排下次启动恢复' : '已恢复') + ' · 保护备份 ' + result.backup, 12000);
        },
        plan.scheduled ? '备份并安排恢复' : '备份并立即恢复',
        [],
        true,
      );
    } catch (e) {
      toast(e.message);
    } finally {
      btn.disabled = false;
    }
  };
}

export function loadPlayers(ref, base) {
  $('recoveryStatus').replaceChildren();
  const list = $('playerList');
  const count = $('playerCount');
  const search = $('playerSearch');
  list.onclick = null;
  list.replaceChildren();
  search.oninput = null;
  $('profile').textContent = '选择玩家查看快照中的位置、背包与末影箱。在线名与缓存名仅用于识别，数据以快照为准。';
  if (!ref) {
    count.textContent = '尚无快照';
    return;
  }
  runInspection(count, async (current) => {
    const to = await readInspection('players', '/api/players?ref=' + ref);
    if (!current()) return;
    const from = base ? await readInspection('players', '/api/players?ref=' + base) : { players: [] };
    if (!current()) return;
    recoveryStatus(to.recovery);
    const known = to.knownNames || {};
    const index = (data) => new Map(data.players.map((p) => [p.uuid, p]));
    const a = index(from);
    const b = index(to);
    const ids = [...new Set([...b.keys(), ...a.keys()])];
    let selected = state.selectedPlayer || '';
    let limit = 100;

    function nameInfo(id) {
      const onlineName = to.online?.[id];
      if (onlineName) return { label: onlineName, badge: '<span class="badge badge-online">在线</span>', search: onlineName };
      const cached = known[id.toLowerCase()];
      if (cached) return { label: cached, badge: '<span class="badge badge-cached">缓存名</span>', search: cached };
      return { label: id.slice(0, 8), badge: '', search: '' };
    }

    function render() {
      const q = search.value.trim().toLowerCase();
      const matches = ids.filter((id) => {
        const info = nameInfo(id);
        return (id + ' ' + info.search).toLowerCase().includes(q);
      });
      count.textContent = '目标 ' + b.size + ' 人 · 匹配 ' + matches.length + (base ? '（含基准）' : '');
      list.innerHTML =
        matches
          .slice(0, limit)
          .map((id) => {
            const p = b.get(id);
            const old = a.get(id);
            const info = nameInfo(id);
            const status = !base ? '' : !p ? '仅基准' : !old ? '新增' : p.hash === old.hash ? '原档相同' : '文件变化';
            return `<button data-uuid="${id}" aria-pressed="${selected === id}">
              <b>${esc(info.label)}</b> ${info.badge} ${status}
              <small>${id}</small><small>${fmtTime((p || old).modified)} · ${humanBytes((p || old).size)}</small></button>`;
          })
          .join('') + (matches.length > limit ? '<button data-more="1">显示更多</button>' : '');
    }

    list.onclick = (e) => {
      const button = e.target.closest('button');
      if (!button) return;
      if (button.dataset.more) {
        limit += 100;
        render();
        return;
      }
      const id = button.dataset.uuid;
      if (!id) return;
      selected = id;
      state.selectedPlayer = id;
      syncHash(true);
      // Update aria-pressed in place without rebuilding #playerList DOM (preserves scroll position).
      list.querySelectorAll('button[data-uuid]').forEach((b) => {
        b.setAttribute('aria-pressed', String(b.dataset.uuid === id));
      });
      profile(id, ref, b.get(id), base, a.get(id), to.recovery, nameInfo(id).label);
    };
    search.oninput = () => {
      limit = 100;
      render();
    };
    render();
    if (selected && (b.has(selected) || a.has(selected))) {
      profile(selected, ref, b.get(selected), base, a.get(selected), to.recovery, nameInfo(selected).label);
    }
  });
}

function profile(id, ref, file, base, old, recovery, displayLabel) {
  const pane = $('profile');
  const url = (r) => '?ref=' + r + '&uuid=' + id;
  runInspection(pane, async (current) => {
    async function read(r) {
      try {
        return await readInspection('profile', '/api/players' + url(r));
      } catch (e) {
        return { error: e.message };
      }
    }
    const to = file && (await read(ref));
    if (!current()) return;
    // External backpack contents can change even when both player blobs are identical.
    const after = playerGroups(to || {});
    const reusable = old?.hash === file?.hash && ![...after.values()].some(group => group.item);
    const from = old && (reusable ? to : await read(base));
    if (!current()) return;
    const both = !!base;
    const heading = (label) => [label, ...(both ? ['基准 #' + base] : []), '目标 #' + ref];
    const row = (name, a, b, changed = a !== b) => [both && changed, name, ...(both ? [a] : []), b];
    const position = (p) => (Array.isArray(p) ? p.map((n) => Math.floor(n)).join(' / ') : undefined);
    const vehicle = (p) => p?.RootVehicle?.Entity;
    const fields = [
      ['维度', (p) => p?.Dimension],
      ['位置', (p) => position(p?.Pos)],
      ['生命', (p) => p?.Health],
      ['等级', (p) => p?.XpLevel],
      ['乘坐实体', (p) => vehicle(p)?.id],
      ['实体位置', (p) => position(vehicle(p)?.Pos)],
      ['总经验', (p) => p?.XpTotal],
      ['饥饿 / 饱和', (p) => p?.foodLevel == null ? undefined : p.foodLevel + ' / ' + Number(p.foodSaturationLevel ?? 0).toFixed(1)],
    ];

    pane.innerHTML =
      '<b>' +
      esc(displayLabel !== id.slice(0, 8) ? displayLabel + ' · ' + id : id) +
      '</b><p class="muted">' +
      esc((file || old).path) +
      ' · 原档包含私人数据，请妥善保管。手动替换原档前请停服并备份。</p><div class="profileActions"></div>';

    for (const r of [file && ref, old && base].filter(Boolean)) {
      const button = document.createElement('button');
      button.textContent = '导出 #' + r + ' 原档';
      button.onclick = async () => {
        button.disabled = true;
        try {
          const res = await fetch('/api/players/export' + url(r), {
            credentials: 'same-origin',
            headers: authHeaders(),
          });
          if (!res.ok) throw Error((await res.json()).error);
          download(await res.blob(), id + '.dat');
        } catch (e) {
          toast(e.message);
        } finally {
          button.disabled = false;
        }
      };
      pane.querySelector('.profileActions').append(button);
    }

    if (from?.error || to?.error) {
      pane.append('无法预览 · ' + (from?.error || to.error));
      return;
    }

    pane.insertAdjacentHTML(
      'beforeend',
      table(
        heading('玩家'),
        fields.map(([name, get]) => row(name, get(from), get(to))),
      ),
    );
    const stats = pane.querySelector('tbody');
    for (const [index, kind] of [
      [0, 'dimension'],
      [4, 'entity'],
    ]) {
      const get = fields[index][1];
      const cells = stats.rows[index].cells;
      if (both && get(from)) cells[1].replaceChildren(resourceLabel(kind, get(from)));
      if (get(to)) cells[both ? 2 : 1].replaceChildren(resourceLabel(kind, get(to)));
    }

    // Search + View mode toggle
    const headerBar = document.createElement('div');
    headerBar.className = 'invHeader';
    const invTitle = document.createElement('h2');
    invTitle.textContent = '随身物品';
    const toggleGroup = document.createElement('div');
    toggleGroup.className = 'toolGroup';
    const gridBtn = document.createElement('button');
    gridBtn.type = 'button';
    gridBtn.textContent = '网格视图';
    const tableBtn = document.createElement('button');
    tableBtn.type = 'button';
    tableBtn.textContent = '表格视图';
    toggleGroup.append(gridBtn, tableBtn);
    headerBar.append(invTitle, toggleGroup);

    const search = document.createElement('input');
    search.type = 'search';
    search.className = 'itemSearch';
    search.placeholder = '搜索全部栏位 · 中文名、物品 ID 或组件';
    search.setAttribute('aria-label', search.placeholder);
    const searchCount = document.createElement('small');
    searchCount.className = 'muted';

    const gridContainer = document.createElement('div');
    const tableContainer = document.createElement('div');
    const detailEl = document.createElement('div');
    detailEl.className = 'mc-slot-detail muted';
    detailEl.textContent = '点击格子查看详情。装备、饰品和精妙背包内容只读，展开恢复后可勾选物品栏与末影箱。';
    const formRef = { current: null };

    const before = playerGroups(from || {});
    const keys = [...new Set([...after.keys(), ...before.keys()])];
    gridContainer.append(detailEl);
    const sections = [];
    const categories = new Map();
    const tabs = document.createElement('div');
    tabs.className = 'playerCategories';
    let selectedCategory = '全部';
    for (const key of keys) {
      const a = before.get(key), b = after.get(key);
      const group = b || a;
      const category = key === 'gear' ? '装备' : key.startsWith('curio-') ? '饰品' :
        group.mode === 'storage' ? '精妙背包' : key === 'ender' ? '末影箱' : '物品栏';
      if (!categories.has(category)) categories.set(category, 0);
      const slots = [...new Set([...(b?.items.keys() || []), ...(a?.items.keys() || [])])];
      const grid = document.createElement('section');
      const list = document.createElement('section');
      const title = document.createElement('h3');
      title.textContent = group.name;
      if (group.item) {
        title.append(' · ', resourceLabel('item', group.item.id), ' · ' + group.location);
        if (a && b && a.location !== b.location) title.append('（基准 ' + a.location + '）');
      }
      const occupied = (g) => [...g.items.values()].filter(Boolean).length + '/' + g.items.size;
      const count = (g) => !g ? '—' : g.warning ? '未知' : occupied(g);
      const stats = document.createElement('small');
      stats.className = 'muted';
      stats.textContent = '  ' + (both ? count(a) + ' → ' : '') + count(b);
      title.append(stats);
      grid.append(title);
      if (group.item?.storageId) {
        const storage = document.createElement('small');
        storage.className = 'muted';
        storage.textContent = '存储 ' + group.item.storageId + ' · 相同标识指向同一份内容';
        grid.append(storage);
      }
      for (const [side, g] of [['基准', a], ['目标', b]]) {
        if (g?.warning) {
          const msg = document.createElement('p');
          msg.textContent = side + ' · ' + g.warning;
          grid.append(msg);
        }
      }
      for (const node of grid.children) list.append(node.cloneNode(true));
      const cells = document.createElement('div');
      cells.className = 'mc-grid' + (key === 'gear' ? ' mc-equip' : '');
      grid.append(cells);
      const rows = [];
      const known = !a?.warning && !b?.warning;
      for (const slot of slots) {
        const x = a?.items.get(slot), y = b?.items.get(slot);
        const btn = createSlotButton(slot, y, x, both && known, group.mode, detailEl, formRef);
        if (!known) {
          btn.onclick = () => {
            detailEl.textContent = group.name + ' · 对比数据不完整，无法判断变化。';
            if (y || x) detailEl.append(resourceLabel('item', (y || x).id));
          };
        }
        if (key === 'hotbar' && slot === to?.SelectedItemSlot) {
          btn.classList.add('held');
          btn.title += ' · 当前手持';
        }
        btn.setAttribute('aria-label', group.name + ' · ' + btn.title);
        if (key === 'gear') {
          const cell = document.createElement('div');
          cell.append(btn, slot);
          cells.append(cell);
        } else cells.append(btn);
        if (x || y) rows.push({slot, x, y, changed: known && x?.hash !== y?.hash});
      }
      if (rows.length) {
        list.insertAdjacentHTML('beforeend', table(heading('槽位'), rows.map(r =>
          row(r.slot, a?.warning ? '未知' : '—', b?.warning ? '未知' : '—', r.changed))));
        list.querySelectorAll('tbody tr').forEach((tr, i) => {
          const {x, y} = rows[i];
          if (both) itemCell(tr.cells[1], x);
          itemCell(tr.cells[both ? 2 : 1], y);
          tr.dataset.searchText = searchText(x, y);
        });
      }
      categories.set(category, categories.get(category) + rows.filter(r => r.y).length);
      sections.push({grid, list, category});
      gridContainer.append(grid);
      tableContainer.append(list);
    }
    for (const category of ['全部', '装备', '饰品', '物品栏', '精妙背包', '末影箱']) {
      if (category !== '全部' && !categories.has(category)) continue;
      const button = document.createElement('button');
      button.textContent = category + (category === '全部' ? '' : ' ' + categories.get(category));
      button.setAttribute('aria-pressed', String(selectedCategory === category));
      button.onclick = () => {
        selectedCategory = category;
        for (const el of tabs.children) el.setAttribute('aria-pressed', String(el === button));
        search.dispatchEvent(new Event('input'));
      };
      tabs.append(button);
    }
    const onlyChanges = document.createElement('input');
    onlyChanges.type = 'checkbox';
    const filter = document.createElement('label');
    filter.append(onlyChanges, ' 仅变化');
    if (both) headerBar.append(filter);
    onlyChanges.onchange = () => search.dispatchEvent(new Event('input'));

    const applyMode = (m) => {
      viewMode = m;
      gridBtn.classList.toggle('active', m === 'grid');
      tableBtn.classList.toggle('active', m === 'table');
      gridContainer.hidden = m !== 'grid';
      tableContainer.hidden = m !== 'table';
      search.dispatchEvent(new Event('input'));
    };
    gridBtn.onclick = () => applyMode('grid');
    tableBtn.onclick = () => applyMode('table');

    search.oninput = () => {
      const q = search.value.trim().toLowerCase();
      let matches = 0;
      const filtering = !!q || onlyChanges.checked;
      for (const {list, grid, category} of sections) {
        const tableMode = viewMode === 'table';
        const section = tableMode ? list : grid;
        if (selectedCategory !== '全部' && selectedCategory !== category) {
          section.hidden = true;
          continue;
        }
        let hits = 0;
        section.querySelectorAll(tableMode ? 'tbody tr' : '.mc-slot').forEach(el => {
          const changed = el.matches('.delta, .delta-add, .delta-del, .delta-mod');
          const hit = el.dataset.searchText && el.dataset.searchText.includes(q) && (!onlyChanges.checked || changed);
          if (tableMode) el.hidden = filtering && !hit;
          else el.classList.toggle('dimmed', filtering && !hit);
          if (hit) hits++;
        });
        section.hidden = filtering && !hits && !section.querySelector('p');
        matches += hits;
      }
      searchCount.textContent = filtering ? '匹配 ' + matches + ' 个槽位' : '';
    };

    pane.append(headerBar, tabs, search, searchCount);
    if (from && to) {
      const moves = possibleMoves(before, after);
      if (moves.length) {
        const panel = document.createElement('details');
        const summary = document.createElement('summary');
        summary.textContent = '可能移动 · ' + moves.length + '（同 ID、数量一致且各侧仅一组，无法确认是同一件）';
        panel.append(summary);
        for (const move of moves) {
          const line = document.createElement('div');
          line.append(resourceLabel('item', move.id), ' · ' + move.from + ' → ' + move.to);
          panel.append(line);
        }
        pane.append(panel);
      }
    }
    pane.append(gridContainer, tableContainer);
    applyMode(viewMode);

    if (to?.attachments?.length || from?.attachments?.length) {
      const info = document.createElement('details');
      const summary = document.createElement('summary');
      summary.textContent = 'NeoForge 附件（除 Curios 外仅列名称）';
      info.append(summary);
      for (const [side, profile] of [['基准', from], ['目标', to]]) {
        if (!profile?.attachments) continue;
        const line = document.createElement('p');
        line.textContent = side + ' · ' + profile.attachments.join(' · ');
        info.append(line);
      }
      pane.append(info);
    }
    if (to) playerTools(pane, id, ref, to, recovery, file.hash, formRef, displayLabel);
  });
}
