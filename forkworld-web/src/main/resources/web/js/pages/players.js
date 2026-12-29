import { $, state, syncHash } from '../state.js';
import { api, authHeaders, clearInspectionCache, download, post, readInspection } from '../api.js';
import { itemIcons, names, resourceLabel, updateIcon, updateLabel } from '../catalog.js';
import { showConfirmModal, toast } from '../ui.js';
import { esc, fmtTime, humanBytes, slotLayout } from '../utils.js';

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
    btn.dataset.searchText = [
      slot,
      active.id,
      names.name('item', active.id || '?'),
      ...Object.entries(active.components || {}).flat(),
    ]
      .filter(Boolean)
      .join(' ')
      .toLowerCase();
    const icon = itemIcons.get(active.id);
    if (icon) {
      const img = document.createElement('img');
      img.src = 'data:image/png;base64,' + icon;
      img.alt = '';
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
    title.append(`槽位 ${slot} · `, resourceLabel('item', active.id || '?'), ` × ${active.count ?? active.Count ?? 1}`);
    detailEl.append(title);
    if (changed) {
      detailEl.append(
        document.createTextNode(
          !oldItem ? ' [新增]' : !item ? ' [基准独有]' : ' [已变化]',
        ),
      );
    }
    const comps = Object.entries(active.components || {});
    if (comps.length) {
      const list = document.createElement('div');
      for (const [k, v] of comps) {
        const line = document.createElement('small');
        line.append(resourceLabel('component', k), ' · ' + v + '  ');
        list.append(line);
      }
      detailEl.append(list);
    }
    // Bidirectional toggle with recovery form when open & source item exists
    const form = formRef.current;
    if (form && form.open && item) {
      const cb = form.querySelector(`input[name="${keyName}"][value="${slot}"]`);
      if (cb && !cb.disabled) {
        cb.checked = !cb.checked;
        btn.classList.toggle('selected', cb.checked);
      }
    }
  };
  return btn;
}

function buildGridContainer(items, oldItems, both, keyName, detailEl, formRef) {
  const wrap = document.createElement('div');
  wrap.className = 'mc-wrap';
  const layout = slotLayout(keyName === 'inventory' ? items : [], keyName === 'ender' ? items : []);
  const oldLayout = slotLayout(keyName === 'inventory' ? oldItems : [], keyName === 'ender' ? oldItems : []);

  const addGrid = (label, cells, oldCells, extraClass = '') => {
    if (!cells.length) return;
    const lbl = document.createElement('div');
    lbl.className = 'mc-row-label';
    lbl.textContent = label;
    const grid = document.createElement('div');
    grid.className = 'mc-grid' + (extraClass ? ' ' + extraClass : '');
    cells.forEach((cell, i) => {
      const oldCell = oldCells[i];
      grid.append(createSlotButton(cell.slot, cell.item, oldCell?.item || null, both, keyName, detailEl, formRef));
    });
    wrap.append(lbl, grid);
  };

  if (keyName === 'inventory') {
    const equip = [...layout.armor, layout.offhand];
    const oldEquip = [...oldLayout.armor, oldLayout.offhand];
    addGrid('装备（头盔 / 胸甲 / 护腿 / 靴）与副手', equip, oldEquip, 'mc-equip');
    addGrid('主背包 (9–35)', layout.main, oldLayout.main);
    addGrid('快捷栏 (0–8)', layout.hotbar, oldLayout.hotbar);
    if (layout.extraInv.length || oldLayout.extraInv.length) {
      const extraSlots = new Map(layout.extraInv.map((c) => [c.slot, c.item]));
      const oldExtra = new Map(oldLayout.extraInv.map((c) => [c.slot, c.item]));
      const ids = [...new Set([...extraSlots.keys(), ...oldExtra.keys()])].sort((a, b) => a - b);
      addGrid(
        '其他槽位',
        ids.map((s) => ({ slot: s, item: extraSlots.get(s) || null })),
        ids.map((s) => ({ slot: s, item: oldExtra.get(s) || null })),
      );
    }
  } else {
    addGrid('末影箱 (0–26)', layout.ender, oldLayout.ender);
    if (layout.extraEnder.length || oldLayout.extraEnder.length) {
      const extraSlots = new Map(layout.extraEnder.map((c) => [c.slot, c.item]));
      const oldExtra = new Map(oldLayout.extraEnder.map((c) => [c.slot, c.item]));
      const ids = [...new Set([...extraSlots.keys(), ...oldExtra.keys()])].sort((a, b) => a - b);
      addGrid(
        '其他槽位',
        ids.map((s) => ({ slot: s, item: extraSlots.get(s) || null })),
        ids.map((s) => ({ slot: s, item: oldExtra.get(s) || null })),
      );
    }
  }
  return wrap;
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
            const status = !base ? '' : !p ? '仅基准' : !old ? '新增' : p.hash === old.hash ? '相同' : '文件变化';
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
    const from = old && (old.hash === file?.hash ? to : await read(base));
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
    ];

    function inventoryTable(key) {
      const slots = (p) => new Map((Array.isArray(p?.[key]) ? p[key] : []).map((i) => [i.Slot, i]));
      const a = slots(from);
      const b = slots(to);
      const label = (i) => i && (i.id || '?') + ' × ' + (i.count ?? i.Count ?? 1);
      const ordered = [...new Set([...a.keys(), ...b.keys()])].sort((x, y) => x - y);
      const rows = ordered.map((slot) => {
        const x = a.get(slot);
        const y = b.get(slot);
        const changed = x?.hash !== y?.hash;
        return row(changed && both && label(x) === label(y) ? slot + ' · 数据变化' : slot, label(x), label(y), changed);
      });
      if (!rows.length) return '无物品记录';
      const host = document.createElement('div');
      host.innerHTML = table(heading('槽位'), rows);
      host.querySelectorAll('tbody tr').forEach((tr, index) => {
        const slot = ordered[index];
        if (both) itemCell(tr.cells[1], a.get(slot));
        itemCell(tr.cells[both ? 2 : 1], b.get(slot));
      });
      return host.innerHTML;
    }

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
    invTitle.textContent = '背包与末影箱';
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
    search.placeholder = '筛选背包与末影箱 · 中文名、物品 ID 或组件';
    search.setAttribute('aria-label', search.placeholder);
    const searchCount = document.createElement('small');
    searchCount.className = 'muted';

    const gridContainer = document.createElement('div');
    const tableContainer = document.createElement('div');
    const detailEl = document.createElement('div');
    detailEl.className = 'mc-slot-detail muted';
    detailEl.textContent = '点击任意格子查看物品详情与组件（展开下方恢复表单时点击可勾选/取消）';
    const formRef = { current: null };

    const invHeading = document.createElement('h3');
    invHeading.textContent = '背包';
    const enderHeading = document.createElement('h3');
    enderHeading.textContent = '末影箱';
    gridContainer.append(
      detailEl,
      invHeading,
      buildGridContainer(to?.Inventory || [], from?.Inventory || [], both, 'inventory', detailEl, formRef),
      enderHeading,
      buildGridContainer(to?.EnderItems || [], from?.EnderItems || [], both, 'ender', detailEl, formRef),
    );
    tableContainer.innerHTML = '<h3>背包</h3>' + inventoryTable('Inventory') + '<h3>末影箱</h3>' + inventoryTable('EnderItems');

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
      if (viewMode === 'table') {
        tableContainer.querySelectorAll('tr:has(.stackName)').forEach((tr) => {
          const hit = !q || tr.textContent.toLowerCase().includes(q);
          tr.hidden = !hit;
          if (hit) matches++;
        });
      } else {
        gridContainer.querySelectorAll('.mc-slot').forEach((slotBtn) => {
          if (!slotBtn.dataset.searchText) {
            slotBtn.classList.toggle('dimmed', !!q);
            return;
          }
          const hit = !q || slotBtn.dataset.searchText.includes(q);
          slotBtn.classList.toggle('dimmed', !hit);
          if (hit) matches++;
        });
      }
      searchCount.textContent = q ? '匹配 ' + matches + ' 个槽位' : '';
    };

    pane.append(headerBar, search, searchCount, gridContainer, tableContainer);
    applyMode(viewMode);

    if (to) playerTools(pane, id, ref, to, recovery, file.hash, formRef, displayLabel);
  });
}
