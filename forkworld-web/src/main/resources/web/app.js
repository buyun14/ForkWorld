(() => {
  const qs = new URLSearchParams(location.search);
  const urlToken = qs.get('token');
  const headers = urlToken ? { Authorization: 'Bearer ' + urlToken } : {};

  const state = {
    online: false,
    branches: [],
    tags: [],
    snapshots: [],
    dimensions: [],
    refA: null,
    refB: '',
    dim: '',
    mode: 'overview',
    chunks: [], // [x, z, size, ts, status]
    chunkMaxSize: 1,
    minTs: 0,
    maxTs: 1,
    // Camera in chunk units
    camX: 0,
    camZ: 0,
    pxPerChunk: 6,
    dragging: false,
    selecting: false,
    dragStart: null,
    selStart: null,
    selEnd: null,
    selectedChunk: null,
    selectedRect: null,
    tileImages: new Map(),
    activeBranchFilter: '',
  };

  const $ = (id) => document.getElementById(id);
  const canvas = $('mapCanvas');
  const ctx = canvas.getContext('2d');

  async function api(path, opts = {}) {
    const res = await fetch(path, {
      ...opts,
      headers: { 'Content-Type': 'application/json', ...headers, ...(opts.headers || {}) },
    });
    const data = await res.json();
    if (!res.ok) throw Object.assign(Error(data.error || 'HTTP ' + res.status), { status: res.status });
    return data;
  }

  function toast(msg, ms = 3200) {
    const el = $('toast');
    el.textContent = msg;
    el.hidden = false;
    clearTimeout(toast._t);
    toast._t = setTimeout(() => {
      el.hidden = true;
    }, ms);
  }

  function humanBytes(b) {
    if (!b || b < 1024) return (b || 0) + ' B';
    const k = b / 1024;
    if (k < 1024) return k.toFixed(1) + ' KiB';
    const m = k / 1024;
    if (m < 1024) return m.toFixed(2) + ' MiB';
    return (m / 1024).toFixed(2) + ' GiB';
  }

  function fmtTime(ms) {
    const d = new Date(ms);
    return d.toLocaleString('zh-CN', { hour12: false });
  }

  const icons = {
    person: 'M8 7a4 4 0 1 0 8 0 4 4 0 1 0-8 0 M4 21v-2a6 6 0 0 1 6-6h4a6 6 0 0 1 6 6v2',
    cube: 'M12 2 3 7v10l9 5 9-5V7L12 2 M3 7l9 5 9-5 M12 12v10',
    grid: 'M3 3h7v7H3z M14 3h7v7h-7z M3 14h7v7H3z M14 14h7v7h-7z',
    stack: 'M2 7l10-5 10 5-10 5z M2 12l10 5 10-5 M2 17l10 5 10-5',
    map: 'M2 5l7-3 6 3 7-3v17l-7 3-6-3-7 3z M9 2v17 M15 5v17',
    list: 'M3 5l2 2 3-4 M11 5h10 M3 12l2 2 3-4 M11 12h10 M3 19l2 2 3-4 M11 19h10',
    refresh: 'M20 10a8 8 0 1 0-1 7 M20 4v6h-6',
    panel: 'M3 4h18v16H3z M15 4v16',
    shield: 'M12 2l9 4v6q0 6-9 10-9-4-9-10V6z M8 11l3 3 5-6',
    bin: 'M3 6h18 M9 3h6 M5 6l1 15h12l1-15 M10 10v7 M14 10v7',
  };
  document
    .querySelectorAll('[data-icon]')
    .forEach((el) =>
      el.insertAdjacentHTML(
        'afterbegin',
        '<svg width="17" height="17" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.7" stroke-linejoin="round" stroke-linecap="round"><path d="' +
          icons[el.dataset.icon] +
          '"/></svg>',
      ),
    );
  const esc = escapeHtml,
    post = (path, data, headers = {}) => api(path, { method: 'POST', headers, body: JSON.stringify(data) });
  const fail = (e) => toast(e.message || String(e), 5800);
  const modal = $('modal');
  let page = 'home',
    submitting = false,
    uncertain = false,
    tasks = [],
    polling,
    pollTimer,
    refreshEpoch = 0;
  // Serialize reads and drop superseded work before it reaches SQLite.
  let inspectionEpoch = 0, pendingRead = Promise.resolve();
  // Only keep two results per view in this tab. Never cache downloadable player files.
  const inspectionCache = new Map();
  async function readInspection(kind, path) {
    let cache = inspectionCache.get(kind);
    if (!cache) inspectionCache.set(kind, cache = new Map());
    const hit = cache.get(path);
    if (hit && performance.now() < hit.expires) return hit.value;
    const value = await api(path);
    cache.delete(path);
    if (cache.size >= 2) cache.delete(cache.keys().next().value);
    cache.set(path, {value, expires: performance.now() + (kind === 'players' ? 10000 : 60000)});
    return value;
  }

  function inspect(target, run) {
    const epoch = ++inspectionEpoch;
    const current = () => epoch === inspectionEpoch;
    target.textContent = '正在读取…';
    pendingRead = pendingRead.then(async () => {
      if (!current()) return;
      try { await run(current); }
      catch (e) { if (current()) target.textContent = '读取失败 · ' + e.message; }
    });
  }

  function setupInspection() {
    inspectionEpoch++;
    if (!['players', 'environment'].includes(page)) return;
    const mods = page === 'environment';
    const ref = $(page + 'Ref'), base = $(page + 'Base');
    const oldRef = ref.value, oldBase = base.value;
    const options = state.snapshots.map(s =>
      `<option value="${s.id}">#${s.id} · ${esc(s.branch)} · ${fmtTime(s.createdAtMillis)}</option>`).join('');
    ref.innerHTML = (mods && state.online ? '<option value="live">当前运行环境</option>' : '') + options;
    base.innerHTML = '<option value="">不对比</option>' + options;
    if (oldRef && [...ref.options].some(o => o.value === oldRef)) ref.value = oldRef;
    if (oldRef && [...base.options].some(o => o.value === oldBase)) base.value = oldBase;
    else if (ref.value === 'live' && state.snapshots.length) base.selectedIndex = 1;
    ref.onchange = base.onchange = () => {
      if (base.value === ref.value) base.value = '';
      if (mods) loadEnvironment(ref.value, base.value);
      else loadPlayers(ref.value, base.value);
    };
    ref.onchange();
  }

  function download(blob, name) {
    const a = document.createElement('a');
    a.href = URL.createObjectURL(blob);
    a.download = name;
    a.click();
    setTimeout(() => URL.revokeObjectURL(a.href), 30000);
  }

  function table(head, rows) {
    return '<table class="inspectTable"><thead><tr>' + head.map(h => '<th>' + esc(h) + '</th>').join('') +
      '</tr></thead><tbody>' + rows.map(([changed, ...cells]) =>
        '<tr' + (changed ? ' class="delta"' : '') + '>' +
        cells.map(v => '<td>' + esc(v ?? '—') + '</td>').join('') + '</tr>').join('') + '</tbody></table>';
  }

  function loadEnvironment(ref, base) {
    const summary = $('envSummary'), filter = $('modFilter'), search = $('modSearch');
    $('modList').replaceChildren();
    $('saveManifest').disabled = filter.disabled = true;
    search.oninput = filter.onchange = null;
    filter.value = '';
    if (!ref) { summary.textContent = '还没有可查看的环境。'; return; }
    inspect(summary, async current => {
      const to = await readInspection('environment', '/api/environment?ref=' + ref);
      if (!current()) return;
      const from = base && await readInspection('environment', '/api/environment?ref=' + base);
      if (!current()) return;
      const known = m => m && Object.keys(m.mods).length > 0;
      const compare = known(to) && known(from);
      const label = m => 'MC ' + m.minecraftVersion + ' · ' + m.loaderName + ' ' + m.loaderVersion;
      const before = new Map(Object.entries(compare ? from.mods : {}));
      const after = new Map(Object.entries(to.mods));
      const rows = [...new Set([...after.keys(), ...before.keys()])].sort().map(id => {
        const a = before.get(id), b = after.get(id);
        const status = !compare ? '清单' : !before.has(id) ? '新增' : !after.has(id) ? '移除' :
          a === b ? '相同' : '版本变化';
        return [!!compare && status !== '相同', status, id, a, b];
      });
      const totals = ['新增','移除','版本变化'].map(s => s + ' ' + rows.filter(r => r[1] === s).length);
      summary.innerHTML = '<b>' + esc((from ? label(from) + ' → ' : '') + label(to)) + '</b><br>' +
        (!known(to) ? '目标未记录模组，无法确认安装情况。' : '目标共 ' + after.size + ' 个模组' +
          (compare ? '　' + totals.join(' · ') : base ? '　基准未采集模组，已停用对比。' : ''));
      filter.disabled = !compare;
      $('saveManifest').disabled = false;
      $('saveManifest').onclick = () => download(new Blob([JSON.stringify(to, null, 2)],
        {type:'application/json'}), 'forkworld-environment-' + ref + '.json');
      function render() {
        const q = search.value.trim().toLowerCase(), f = filter.value;
        const matches = rows.filter(r => (!f || (f === '仅变化' ? r[0] : r[1] === f)) &&
          r.slice(2).join(' ').toLowerCase().includes(q));
        $('modList').innerHTML = matches.length ? table(compare ? ['状态','模组 ID','基准','目标'] :
          ['状态','模组 ID','目标'], compare ? matches : matches.map(([c,s,id,,v]) => [c,s,id,v])) :
          rows.length ? '没有匹配项' : '';
      }
      search.oninput = filter.onchange = render;
      render();
    });
  }

  const names = ForkWorldNames, itemIcons = new Map();
  const dimensionLabel = id => names.label('dimension', id);
  const nameKey = 'forkworld.registry.v1';
  function showNameCount() {
    $('catalogCount').textContent = '已导入 ' + names.count() + ' 个名称 · ' + itemIcons.size + ' 个图标';
  }
  try {
    const saved = localStorage.getItem(nameKey);
    if (saved) {
      names.ingest(JSON.parse(saved));
      $('rememberNames').checked = true;
    }
  } catch { /* Browser storage may be disabled. */ }
  showNameCount();

  function saveNames() {
    try {
      if ($('rememberNames').checked) localStorage.setItem(nameKey, JSON.stringify(names.exportNames()));
      else localStorage.removeItem(nameKey);
    } catch {
      toast('浏览器存储不可用或空间不足，本次更改未保存');
    }
  }
  function updateLabel(node) {
    const {kind, resource} = node.dataset;
    const translated = names.name(kind, resource);
    node.textContent = (translated || resource) + (node.dataset.suffix || '');
    if (translated && translated !== resource) {
      const key = document.createElement('span');
      key.className = 'registryId';
      key.textContent = resource;
      node.append(key);
    }
  }
  function resourceLabel(kind, resource) {
    const node = document.createElement('span');
    node.dataset.kind = kind;
    node.dataset.resource = resource;
    updateLabel(node);
    return node;
  }
  function updateDimensions() {
    $('selectDim').replaceChildren(...state.dimensions.map(d => new Option(dimensionLabel(d.dimension), d.dimension)));
    $('selectDim').value = state.dim;
  }
  function refreshNames() {
    saveNames();
    showNameCount();
    updateDimensions();
    if (shownDiff) renderDiff(shownDiff);
    document.querySelectorAll('[data-resource]').forEach(updateLabel);
    $('profile').querySelectorAll('.stackName').forEach(updateIcon);
    $('profile').querySelector('.itemSearch')?.dispatchEvent(new Event('input'));
    renderTasks();
  }
  $('rememberNames').onchange = saveNames;
  $('clearNames').onclick = () => {
    names.clear();
    itemIcons.clear();
    $('rememberNames').checked = false;
    refreshNames();
  };
  document.addEventListener('click', e => {
    if (!$('nameSettings').contains(e.target)) $('nameSettings').open = false;
  });
  $('loadCatalog').onclick = () => $('catalog').click();
  $('catalog').onchange = async e => {
    try {
      for (const file of e.target.files) {
        if (file.size > 64 * 1024 * 1024) throw Error('单份文件上限为 64 MiB');
        const data = JSON.parse((await file.text()).replace(/^\uFEFF/, ''));
        const count = names.ingest(data);
        let icons = 0;
        for (const [id, png] of Object.entries(data.icons || {})) {
          if (typeof png === 'string' && png.length <= 44000 && /^iVBORw0KGgo[A-Za-z0-9+/=]+$/.test(png)) {
            itemIcons.set(id, png);
            icons++;
          }
        }
        if (!count && !icons) throw Error('没有找到可用的名称或图标');
      }
      toast('已更新中文名称');
    } catch (e) { toast(e.message); }
    finally { e.target.value = ''; refreshNames(); }
  };

  function updateIcon(node) {
    const icon = itemIcons.get(node.dataset.resource);
    if (icon) {
      const image = document.createElement('img');
      image.src = 'data:image/png;base64,' + icon;
      image.alt = '';
      image.loading = 'lazy';
      node.prepend(image);
    }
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
    return text.replace(/[a-z0-9_.-]+:[a-z0-9_./-]+/g, id => names.label(kind, id));
  }

  const recoveryPost = data => post('/api/players/recover', data, {'X-ForkWorld-Player': '1'});

  function recoveryStatus(status) {
    const bar = $('recoveryStatus'), job = status.pending;
    bar.textContent = status.mode === 'startup' ? '重启时应用 · 计划有效期 24 小时' :
      status.mode === 'offline' ? '离线恢复 · 确认后立即写入指定世界' : '只读 · 离线恢复需启动 Web 时指定 --player-world';
    if (status.last) bar.append('　上次启动结果：' + status.last);
    if (!job) return;
    bar.append('　待恢复 #' + job.ref + ' · ' + job.uuid + ' · 截止 ' + fmtTime(job.expires) + ' ');
    const cancel = document.createElement('button');
    cancel.textContent = '取消计划';
    cancel.onclick = () => showConfirmModal('取消玩家恢复', job.uuid + ' · #' + job.ref, async () => {
      await recoveryPost({cancel: job.id});
      inspectionCache.clear();
      setupInspection();
      toast('计划已取消，保护备份保留');
    }, '取消计划');
    bar.append(cancel);
  }

  function playerTools(pane, id, ref, data, recovery, hash) {
    const trail = document.createElement('div');
    const history = document.createElement('button');
    history.textContent = '查看位置轨迹';
    pane.querySelector('.profileActions').append(history);
    pane.querySelector('.profileActions').after(trail);
    const snapshots = new Map(state.snapshots.map(s => [String(s.id), s]));
    let cursor = String(ref), point = data;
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
          const line = document.createElement('div');
          line.append('#' + cursor + ' · ' + fmtTime(snap.createdAtMillis) + '　',
            resourceLabel('dimension', point.Dimension || '未知维度'), '　' + (point.Pos?.map(Math.floor).join(' / ') || '未知位置'));
          trail.append(line);
          cursor = String(snap.parentId);
          if (snapshots.has(cursor)) await new Promise(resolve => setTimeout(resolve, 120));
          if (epoch !== inspectionEpoch) return;
        }
        history.textContent = snapshots.has(cursor) ? '再读 5 个历史点' : '已到可用历史起点';
      } catch (e) { toast('轨迹暂停 · ' + e.message); }
      finally { history.disabled = !snapshots.has(cursor); }
    };
    if (recovery.mode === 'disabled' || recovery.pending) return;
    const form = document.createElement('details');
    form.className = 'playerRestore';
    form.innerHTML = '<summary>从快照 #' + ref + ' 选择恢复项</summary>' +
      '<p>以下选项以当前磁盘原档为目标。对比基准只用于查看，不参与写入。</p>' +
      '<label><input type="checkbox" name="xp">经验等级与进度</label>' +
      '<label><input type="checkbox" name="position">维度与位置</label>' +
      '<label><input type="checkbox" name="allEnder">整个末影箱（含清空）</label>';
    for (const [key, name, title] of [['Inventory','inventory','背包'],['EnderItems','ender','末影箱']]) {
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
    all.onchange = () => form.querySelectorAll('[name=ender]').forEach(input => input.disabled = all.checked);
    const btn = document.createElement('button');
    btn.textContent = '预览磁盘变更';
    btn.className = 'primary';
    form.append(btn);
    trail.after(form);
    btn.onclick = async () => {
      const slots = key => [...form.querySelectorAll('[name=' + key + ']:checked')].map(el => Number(el.value));
      const selection = {inventory:slots('inventory'), ender:slots('ender'), allEnder:all.checked,
        xp:form.querySelector('[name=xp]').checked, position:form.querySelector('[name=position]').checked};
      btn.disabled = true;
      try {
        const plan = await recoveryPost({uuid:id, ref:Number(ref), selection});
        if (!pane.contains(form) || page !== 'players') return;
        const warning = '恢复可能覆盖物品或复制已转移的物品。' + (selection.position ? '位置不检查地形安全。' : '') +
          (plan.scheduled ? '请保持玩家离线，重启时再次核验。' : '离线模式无法核实运行环境，请确认世界与模组匹配。');
        showConfirmModal('确认恢复 · #' + ref, [id, plan.world, '当前原档 ' + plan.original.slice(0,12),
          ...plan.changes.map(recoveryChange), warning, '确认后保存原档。预览有效期 90 秒。'].join('\n'), async () => {
          const result = await recoveryPost({token:plan.token});
          inspectionCache.clear();
          setupInspection();
          toast((result.scheduled ? '已安排下次启动恢复' : '已恢复') + ' · 保护备份 ' + result.backup, 12000);
        }, plan.scheduled ? '备份并安排恢复' : '备份并立即恢复', [], true);
      } catch (e) { toast(e.message); }
      finally { btn.disabled = false; }
    };
  }

  function loadPlayers(ref, base) {
    $('recoveryStatus').replaceChildren();
    const list = $('playerList'), count = $('playerCount'), search = $('playerSearch');
    list.onclick = null;
    list.replaceChildren();
    search.oninput = null;
    $('profile').textContent = '选择玩家查看快照中的位置、背包与末影箱。在线名仅用于识别，数据以快照为准。';
    if (!ref) { count.textContent = '尚无快照'; return; }
    inspect(count, async current => {
      const to = await readInspection('players', '/api/players?ref=' + ref);
      if (!current()) return;
      const from = base ? await readInspection('players', '/api/players?ref=' + base) : {players: []};
      if (!current()) return;
      recoveryStatus(to.recovery);
      const index = data => new Map(data.players.map(p => [p.uuid, p]));
      const a = index(from), b = index(to);
      const ids = [...new Set([...b.keys(), ...a.keys()])];
      let selected = '', limit = 100;
      function render() {
        const q = search.value.trim().toLowerCase();
        const matches = ids.filter(id => (id + ' ' + (to.online[id] || '')).toLowerCase().includes(q));
        count.textContent = '目标 ' + b.size + ' 人 · 匹配 ' + matches.length + (base ? '（含基准）' : '');
        list.innerHTML = matches.slice(0, limit).map(id => {
          const p = b.get(id), old = a.get(id);
          const status = !base ? '' : !p ? '仅基准' : !old ? '新增' : p.hash === old.hash ? '相同' : '文件变化';
          return `<button data-uuid="${id}" aria-pressed="${selected === id}">
            <b>${esc(to.online[id] ? to.online[id] + ' · 在线' : id.slice(0,8))}</b>　${status}
            <small>${id}</small><small>${fmtTime((p || old).modified)} · ${humanBytes((p || old).size)}</small></button>`;
        }).join('') + (matches.length > limit ? '<button>显示更多</button>' : '');
      }
      list.onclick = e => {
        const button = e.target.closest('button');
        if (!button) return;
        const id = button.dataset.uuid;
        if (!id) limit += 100;
        else {
          selected = id;
          profile(id, ref, b.get(id), base, a.get(id), to.recovery);
        }
        render();
      };
      search.oninput = () => { limit = 100; render(); };
      render();
    });
  }
  function profile(id, ref, file, base, old, recovery) {
    const pane = $('profile');
    const url = r => '?ref=' + r + '&uuid=' + id;
    inspect(pane, async current => {
      async function read(r) {
        try { return await readInspection('profile', '/api/players' + url(r)); }
        catch (e) { return {error: e.message}; }
      }
      const to = file && await read(ref);
      if (!current()) return;
      const from = old && (old.hash === file?.hash ? to : await read(base));
      if (!current()) return;
      const both = !!base;
      const heading = label => [label, ...(both ? ['基准 #' + base] : []), '目标 #' + ref];
      const row = (name, a, b, changed = a !== b) => [both && changed, name, ...(both ? [a] : []), b];
      const position = p => Array.isArray(p) ? p.map(n => Math.floor(n)).join(' / ') : undefined;
      const vehicle = p => p?.RootVehicle?.Entity;
      const fields = [
        ['维度', p => p?.Dimension], ['位置', p => position(p?.Pos)], ['生命', p => p?.Health],
        ['等级', p => p?.XpLevel], ['乘坐实体', p => vehicle(p)?.id],
        ['实体位置', p => position(vehicle(p)?.Pos)],
      ];
      function inventory(key) {
        function slots(p) {
          return new Map((Array.isArray(p?.[key]) ? p[key] : []).map(i => [i.Slot, i]));
        }
        const a = slots(from), b = slots(to);
        const label = i => i && (i.id || '?') + ' × ' + (i.count ?? i.Count ?? 1);
        const ordered = [...new Set([...a.keys(), ...b.keys()])].sort((x,y) => x-y);
        const rows = ordered.map(slot => {
          const x = a.get(slot), y = b.get(slot), changed = x?.hash !== y?.hash;
          return row(changed && both && label(x) === label(y) ? slot + ' · 数据变化' : slot,
            label(x), label(y), changed);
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
      pane.innerHTML = '<b>' + esc(id) + '</b><p class="muted">' + esc((file || old).path) +
        ' · 原档包含私人数据，请妥善保管。手动替换原档前请停服并备份。</p><div class="profileActions"></div>';
      for (const r of [file && ref, old && base].filter(Boolean)) {
        const button = document.createElement('button');
        button.textContent = '导出 #' + r + ' 原档';
        button.onclick = async () => {
          button.disabled = true;
          try {
            const res = await fetch('/api/players/export' + url(r), {headers});
            if (!res.ok) throw Error((await res.json()).error);
            download(await res.blob(), id + '.dat');
          } catch (e) { toast(e.message); }
          finally { button.disabled = false; }
        };
        pane.querySelector('.profileActions').append(button);
      }
      if (from?.error || to?.error) {
        pane.append('无法预览 · ' + (from?.error || to.error));
        return;
      }
      pane.insertAdjacentHTML('beforeend', table(heading('玩家'), fields.map(([name, get]) =>
        row(name, get(from), get(to)))) + '<h2>背包</h2>' + inventory('Inventory') +
        '<h2>末影箱</h2>' + inventory('EnderItems'));
      const stats = pane.querySelector('tbody');
      for (const [index, kind] of [[0,'dimension'], [4,'entity']]) {
        const get = fields[index][1];
        const cells = stats.rows[index].cells;
        if (both && get(from)) cells[1].replaceChildren(resourceLabel(kind, get(from)));
        if (get(to)) cells[both ? 2 : 1].replaceChildren(resourceLabel(kind, get(to)));
      }
      const stacks = pane.querySelectorAll('tr:has(.stackName)');
      if (stacks.length) {
        const search = document.createElement('input');
        search.type = 'search';
        search.className = 'itemSearch';
        search.placeholder = '筛选背包与末影箱 · 中文名、物品 ID 或组件';
        search.setAttribute('aria-label', search.placeholder);
        const count = document.createElement('small');
        count.className = 'muted';
        search.oninput = () => {
          const q = search.value.trim().toLowerCase();
          let matches = 0;
          for (const tr of stacks) {
            tr.hidden = !tr.textContent.toLowerCase().includes(q);
            if (!tr.hidden) matches++;
          }
          count.textContent = q ? '匹配 ' + matches + ' 个槽位' : '';
        };
        pane.querySelector('h2').before(search, count);
      }
      if (to) playerTools(pane, id, ref, to, recovery, file.hash);
    });
  }

  function navigate(next) {
    page = next;
    setupInspection();
    for (const el of document.querySelectorAll('main section')) el.hidden = el.id !== next;
    for (const el of document.querySelectorAll('nav button')) {
      el.classList.toggle('active', el.dataset.page === next);
      if (el.dataset.page === next) $('title').textContent = el.firstChild.nextSibling.textContent.trim();
    }
    if (page === 'map') {
      resizeCanvas();
      requestMap();
    } else {
      clearTimeout(scrubTimer);
      cancelTilesOutside();
    }
    if (page === 'tasks') poll();
    if (page === 'snaps') renderLists();
  }
  document.querySelectorAll('[data-page]').forEach((el) => (el.onclick = () => navigate(el.dataset.page)));
  function showConfirmModal(title, body, run, label = '确认', fields = [], danger = false) {
    $('question').textContent = title;
    $('body').textContent = body;
    $('warning').textContent = '';
    $('fields').replaceChildren(
      ...fields.map((name, i) => {
        const input = document.createElement('input');
        input.placeholder = name;
        input.setAttribute('aria-label', name);
        input.required = !name.includes('可选');
        return input;
      }),
    );
    const ok = $('confirm');
    ok.textContent = label;
    ok.className = danger ? 'danger' : 'primary';
    ok.disabled = !run;
    $('cancel').disabled = false;
    modal.oncancel = (e) => {
      if ($('cancel').disabled) e.preventDefault();
    };
    $('cancel').onclick = () => modal.close();
    $('confirmForm').onsubmit = async (e) => {
      e.preventDefault();
      if (ok.disabled) return;
      ok.disabled = $('cancel').disabled = true;
      ok.textContent = '处理中…';
      try {
        await run(...Array.from($('fields').children, (i) => i.value.trim()));
        modal.close();
      } catch (e) {
        $('warning').textContent = e.message;
        ok.disabled = danger || uncertain;
      } finally {
        $('cancel').disabled = false;
        ok.textContent = label;
      }
    };
    modal.showModal();
    ($('fields').firstChild || $('cancel')).focus();
  }

  const labels = {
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
    reset: '重置区块',
  };
  function resultText(t) {
    const r = t.result || {};
    if (t.error) return t.error;
    if (t.status === 'running') return '正在' + labels[t.phase] + '…';
    if (r.path) return r.path + ' · ' + r.retained + ' 条记录';
    if (r.snapshotId) return '快照 #' + r.snapshotId;
    if (r.checked != null) return '已校验 ' + r.checked + ' 个对象';
    if (r.deletedBlobs != null) return '回收 ' + humanBytes(r.reclaimedStoredBytes);
    if (r.changes != null) return dimensionLabel(r.dimension) + ' · #' + r.from + ' → #' + r.to + ' · ' + r.changes + ' 条变化';
    return r.message || '完成';
  }
  function busy() {
    return submitting || uncertain || tasks.some((t) => t.status === 'running');
  }
  function controls() {
    document.querySelectorAll('.job').forEach((el) => (el.disabled = busy()));
    $('restore').disabled = busy() || !ready || !state.selectedRect || !$('source').value;
    $('reset').disabled = busy() || !ready || !state.selectedRect;
    $('atlasCompare').disabled = busy() || !ready || !state.refB;
    $('atlasSave').disabled = !ready || !state.selectedRect || savingRule;
    $('atlasExport').disabled = busy() || !ready || !atlas.compared || !atlas.rows.some((r) => r[2] === 8);
    $('swap').disabled = !state.refB;
    $('diffBtn').disabled = !ready || !state.refB;
    for (const el of document.querySelectorAll('[data-mode]')) {
      el.disabled = ['split', 'swipe', 'diff'].includes(el.dataset.mode) && !state.refB;
      el.classList.toggle('active', el.dataset.mode === state.mode);
    }
    const live = tasks.find((t) => t.status === 'running');
    $('running').textContent = live ? '1' : '';
    $('taskStatus').hidden = !busy();
    $('taskStatus').textContent = uncertain ? '状态待核实 · 查询任务' : live ? resultText(live) : '提交中…';
  }
  function renderTasks() {
    $('taskList').innerHTML =
      tasks
        .map(
          (t) => `<div class="task">
      <div><b>${labels[t.action]}</b><small class="${t.status}">${{ running: '进行中', failed: '失败', success: '成功' }[t.status]} · ${labels[t.phase]}</small></div>
      <div>${esc(resultText(t))}<small>${fmtTime(t.started)}　${t.id}</small></div>
      <div>${(Math.max(0, (t.ended || Date.now()) - t.started) / 1000).toFixed(1)} s
      ${t.result?.snapshotId ? '<button data-open="' + t.result.snapshotId + '">查看快照</button>' : ''}</div></div>`,
        )
        .join('') || '<p>本次服务还没有任务。</p>';
    controls();
  }
  async function poll() {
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
          toast(labels[t.action] + (t.error ? '失败' : '成功') + ' · ' + resultText(t), 6000);
          if (t.result?.snapshotId || t.action === 'gc' || ['reset', 'restore', 'hot'].includes(t.action))
            refreshAll();
          if (t.action === 'compare' && !t.error) applyAnalysis(t).catch(fail);
        }
      } catch (e) {
        uncertain = true;
        controls();
      } finally {
        polling = null;
        if (busy() && !document.hidden) pollTimer = setTimeout(poll, uncertain ? 5000 : 1400);
      }
    })();
    return polling;
  }
  document.addEventListener('visibilitychange', () => {
    if (document.hidden) clearTimeout(pollTimer);
    else poll();
  });
  window.addEventListener('online', poll);
  async function submit(action, args = {}) {
    if (busy()) throw Error('存在进行中或状态待核实的任务');
    submitting = true;
    controls();
    try {
      await polling;
      const t = await post('/api/tasks', { action, ...args }, { 'X-ForkWorld-Task': '1' });
      tasks = [{ ...t, status: 'running', ended: 0 }, ...tasks.filter((p) => p.id !== t.id)];
      toast('已受理 · ' + labels[action] + ' · ' + t.id.slice(0, 8));
      renderTasks();
    } catch (e) {
      if (!e.status || e.status >= 500) {
        uncertain = true;
        throw Error('状态待核实，请到任务中心核对，未自动重发。');
      }
      throw Error('未受理 · ' + e.message);
    } finally {
      submitting = false;
      controls();
      poll();
    }
  }

  const policyForm = $('backupPolicy');
  let currentPolicy, policyLoading = false;
  const policyFields = [...policyForm.querySelectorAll('input')];

  function showPolicy(data) {
    currentPolicy = data.policy;
    for (const input of policyFields) {
      const value = currentPolicy[input.name];
      if (input.type === 'checkbox') input.checked = value;
      else input.value = value;
    }
    $('policyState').textContent = data.maintenance;
    $('policyNotice').textContent = (data.branchCap ? '另有每分支上限 ' + data.branchCap + ' 份。' : '') +
      '保留每个分支头和带标签快照。空服维护期间若有人进入，会在下一次删除或 GC 前暂停。长期有人在线时请关注剩余空间。';
    $('policySave').disabled = false;
  }

  async function readPolicy() {
    if (policyLoading) return;
    policyLoading = true;
    $('policySave').disabled = true;
    $('policyState').textContent = '读取中…';
    try { showPolicy(await api('/api/backup-policy')); }
    catch (e) { $('policyState').textContent = e.message; }
    finally { policyLoading = false; }
  }
  $('policyToggle').onclick = () => {
    policyForm.hidden = !policyForm.hidden;
    $('policyToggle').setAttribute('aria-expanded', String(!policyForm.hidden));
    if (!policyForm.hidden) readPolicy();
  };
  $('policyReload').onclick = readPolicy;
  policyForm.onsubmit = e => {
    e.preventDefault();
    if (!currentPolicy || policyLoading) return;
    const expected = currentPolicy, next = {}, changes = [];
    for (const input of policyFields) {
      const value = input.type === 'checkbox' ? input.checked : input.valueAsNumber;
      const key = input.name;
      next[key] = value;
      const label = v => typeof v === 'boolean' ? (v ? '开' : '关') : v;
      if (value !== expected[key])
        changes.push(input.parentElement.textContent.trim() + '　' + label(expected[key]) + ' → ' + label(value));
    }
    if (!changes.length) return toast('没有变更');
    const tighter = ['latest','hourly','daily','weekly'].some(k => next[k] < expected[k]) ||
      (!expected.latest && !expected.hourly && !expected.daily && !expected.weekly &&
        (next.latest || next.hourly || next.daily || next.weekly));
    if (tighter) changes.push('保留范围可能缩小，后续自动维护可能永久删除旧快照。');
    if (!next.idleMaintenance) changes.push('允许有人在线时裁剪与回收，可能增加磁盘等待。');
    if (!next.scheduled && !next.lastLeave) changes.push('定时和离线备份均已关闭。');
    changes.push('保存到服务端配置，仅影响后续任务。保存本身不触发备份或清理。');
    showConfirmModal('确认修改备份策略', changes.join('\n'), async () => {
      const data = await post('/api/backup-policy', {expected, next}, {'X-ForkWorld-Policy':'1'});
      showPolicy(data);
      toast('备份策略已保存');
    }, '保存策略', [], !!tighter);
  };

  async function refreshAll() {
    const epoch = ++refreshEpoch;
    $('btnRefresh').disabled = true;
    $('error').hidden = true;
    try {
      const [st, snaps] = await Promise.all([api('/api/status'), api('/api/snapshots?limit=100')]);
      if (epoch !== refreshEpoch) return;
      state.online = !!st.onlineServer;
      $('policyToggle').hidden = !state.online;
      $('modeBadge').textContent = state.online ? '在线服务端' : '离线仓库';
      $('modeBadge').classList.toggle('online', state.online);
      $('btnBackup').hidden = $('hotOpSection').hidden = !state.online;
      $('atlasAuto').textContent = st.live?.atlasAutoExport
        ? '定时副本已开启 · 备份后检查'
        : '定时副本关闭 · 可手动导出';
      inspectionCache.clear();
      state.snapshots = snaps;
      setupInspection();
      if (state.activeBranchFilter) loadBranch(state.activeBranchFilter);
      state.branches = st.branches || [];
      state.tags = st.tags || [];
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
      const points = snaps.slice(0, 24).reverse();
      const max = Math.max(1, ...points.map((s) => s.chunkCount));
      $('trendHint').textContent = '最近 ' + points.length + ' 次快照';
      $('trend').innerHTML = points.length
        ? `<svg viewBox="0 0 600 120" preserveAspectRatio="none">${points
            .map((s, i) => {
              const w = 600 / points.length,
                h = Math.max(2, (112 * s.chunkCount) / max);
              return `<rect x="${w * (i + 0.5) - Math.min(16, w * 0.36)}" y="${120 - h}" width="${Math.min(32, w * 0.72)}" height="${h}" rx="3" fill="${i === points.length - 1 ? '#6651dd' : '#c0b7fa'}"><title>#${s.id} · ${s.chunkCount} 区块</title></rect>`;
            })
            .join(
              '',
            )}</svg><small><span>#${points[0].id}</span><span>最新 ${points.at(-1).chunkCount.toLocaleString()} 个区块</span><span>#${points.at(-1).id}</span></small>`
        : '暂无快照';
      if (!state.refA && snaps.length) state.refA = String(snaps[0].id);
      renderLists();
      selectors();
      if (page === 'map') requestMap();
    } catch (e) {
      $('error').textContent = '加载失败 · ' + e.message + '　请点击刷新重试';
      $('error').hidden = false;
    } finally {
      if (epoch === refreshEpoch) $('btnRefresh').disabled = false;
    }
  }
  function renderLists() {
    $('branchList').innerHTML = ['', ...state.branches.map((b) => b.name)]
      .map(
        (name, i) =>
          `<button class="${name === state.activeBranchFilter ? 'active' : ''}" data-branch="${esc(name)}">${i ? esc(name) + ' · #' + (state.branches[i - 1].headSnapshotId ?? '–') : '全部分支'}</button>`,
      )
      .join('');
    $('tagList').innerHTML = state.tags
      .map(
        (t) =>
          `<button data-open="${t.snapshotId}" title="${esc(t.note || '')}">${esc(t.name)} · #${t.snapshotId}</button>`,
      )
      .join('');
    const list = state.activeBranchFilter ? state.branchRows || [] : state.snapshots;
    $('snapCountLabel').textContent = '最近 ' + list.length + ' 条';
    const rows = (items, compact) =>
      items
        .map(
          (s) => `<div class="snap">
      <button data-open="${s.id}">#${s.id}</button>
      <div title="${esc([s.message, s.hotspotSummary, s.contentHash].filter(Boolean).join(' · '))}">${esc(s.message || s.branch)}
      <small>${esc(s.branch)} · ${esc(s.shortFingerprint)} ${s.isCheckpoint ? ' · 检查点' : ''} ${esc((s.tags || []).join(' '))}</small></div>
      <div>${fmtTime(s.createdAtMillis).replace(' ', '<br>')}</div>
      <div>${s.logicalHuman}<small>${s.chunkCount} 块 · ${s.modCount} Mods</small></div>
      <div class="row">${
        compact
          ? '<button data-open="' + s.id + '">打开地图 →</button>'
          : `<button data-a="${s.id}">${state.refA == s.id ? '✓ ' : ''}A</button><button data-b="${s.id}">${state.refB == s.id ? '✓ ' : ''}B</button><button data-tag="${s.id}">标签</button><button class="job" data-export="${s.id}">导出</button>`
      }</div></div>`,
        )
        .join('') || '<p>暂无快照</p>';
    $('recent').innerHTML = rows(state.snapshots.slice(0, 5), true);
    $('snapshotList').innerHTML = rows(list, false);
    controls();
  }
  let branchEpoch = 0;
  async function loadBranch(branch) {
    const epoch = ++branchEpoch;
    state.activeBranchFilter = branch;
    state.branchRows = [];
    renderLists();
    if (!branch) return;
    $('snapshotList').textContent = '读取分支…';
    try {
      const rows = await api('/api/snapshots?limit=100&branch=' + encodeURIComponent(branch));
      if (epoch !== branchEpoch) return;
      state.branchRows = rows;
      renderLists();
    } catch (e) {
      if (epoch === branchEpoch) $('snapshotList').textContent = e.message;
    }
  }
  document.addEventListener('click', (e) => {
    const d = e.target.closest('button')?.dataset;
    if (!d) return;
    if (d.branch !== undefined) {
      loadBranch(d.branch);
    }
    if (d.open || d.a || d.b) {
      setRefs(d.open || d.a || state.refA, d.open ? '' : d.b || state.refB);
      if (d.open) navigate('map');
      else {
        renderLists();
        toast('已选择 A #' + state.refA + (state.refB ? ' · B #' + state.refB : ''));
      }
    }
    if (d.tag)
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
    if (d.export)
      showConfirmModal(
        '导出快照 #' + d.export,
        '在服务器导出目录生成完整副本，原世界保持不变。',
        () => submit('export', { ref: d.export }),
        '生成副本',
      );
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
    for (const [key, tile] of state.tileImages) if (tile.failed) state.tileImages.delete(key);
    if (page === 'map' && ready) loadAtlas().catch(fail);
    poll();
    refreshAll();
    draw();
  };
  $('btnBackup').onclick = () =>
    showConfirmModal(
      '创建快照',
      '保存在线世界，提交后可继续浏览地图。',
      (message) => submit('backup', { message }),
      '开始备份',
      ['快照备注（可选）'],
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

  let ready = false,
    savingRule = false,
    scrubTimer,
    current,
    pending,
    lastPreview = 0,
    missing = [],
    displayed = '',
    tileHint = '';
  const dimsCache = new Map(),
    frames = new Map();
  function remember(cache, key, value, limit) {
    cache.delete(key);
    cache.set(key, value);
    while (cache.size > limit) cache.delete(cache.keys().next().value);
    return value;
  }
  function refs() {
    return '#' + state.refA + (state.refB ? ' / #' + state.refB : '');
  }
  function selectors() {
    const list = state.snapshots;
    for (const side of ['A', 'B']) {
      const sel = $('selectRef' + side),
        value = state['ref' + side];
      sel.replaceChildren();
      if (side === 'B') sel.add(new Option('单版本', ''));
      for (const s of list) sel.add(new Option('#' + s.id + ' · ' + s.branch + ' ' + (s.message || ''), s.id));
      if (value && !list.some((s) => s.id == value)) sel.add(new Option('#' + value, value));
      sel.value = value;
    }
    const source = $('source'),
      prev = source.value;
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
    controls();
  }
  function invalidate() {
    lastPreview++;
    missing = [];
    $('missing').textContent = '';
    draw();
  }
  function transition() {
    clearTimeout(scrubTimer);
    ready = false;
    invalidate();
    pending?.abort();
    pending = null;
    cancelTilesOutside();
    $('previewSection').hidden = true;
    shownDiff = null;
    $('diffSummary').textContent = '';
    atlas.compared = false;
    atlas.index = null;
    atlas.rows = [];
    $('atlasSummary').textContent = '选择同一分支的两个快照，按时间从早到晚分析。';
    $('mapLoading').hidden = false;
    $('mapLoading').textContent = (displayed ? '画面 ' + displayed + ' · ' : '') + '准备 ' + refs();
    controls();
  }
  function setRefs(a, b, scrub = false) {
    // Passing the comparison snapshot while scrubbing must not discard B.
    if (!scrub && a === b) b = '';
    if (a === state.refA && b === state.refB) return;
    state.refA = a;
    state.refB = b;
    if (!b && ['split', 'swipe', 'diff'].includes(state.mode)) state.mode = 'overview';
    transition();
    if (scrub) {
      $('selectRefA').value = a;
      $('selectRefB').value = b;
      const snap = state.snapshots.find((s) => s.id == a);
      $('cursor').textContent =
        refs() + ' · ' + fmtTime(snap.createdAtMillis) + ' · ' + (snap.message || snap.branch);
      const select = $('source'),
        keep = select.value;
      select.replaceChildren(new Option('选择快照', ''), new Option('A · #' + a, a));
      if (b) select.add(new Option('B · #' + b, b));
      select.value = [a, b].includes(keep) ? keep : '';
    } else selectors();
    if (page !== 'map') return;
    if (scrub) {
      const cached = frames.get(frameKey());
      if (cached) paintFrame(cached);
      scrubTimer = setTimeout(requestMap, 260);
    } else requestMap();
  }
  function frameKey() {
    return [state.refA, state.refB, state.dim].join('|');
  }
  function paintFrame(data) {
    current = data;
    Object.assign(state, data);
    overview = null;
    displayed = refs();
    $('mapLoading').textContent = '画面 ' + displayed + ' · 预览中';
    updateLegend();
    draw();
  }
  async function requestMap() {
    clearTimeout(scrubTimer);
    if (!state.refA) {
      $('mapLoading').hidden = false;
      $('mapLoading').textContent = '暂无快照';
      return;
    }
    if (page !== 'map' || pending || ready) return;
    const controller = (pending = new AbortController()),
      signal = controller.signal;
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
        data = { chunks, index: regionIndex(chunks), chunkMaxSize: chunks.reduce((m, c) => Math.max(m, c[2]), 1) };
        remember(frames, key, data, chunks.length > 80000 ? 1 : 4);
      }
      if (atlas.dim !== state.dim)
        loadAtlas().catch((e) => {
          atlas.dim = '';
          fail(e);
        });
      ready = true;
      paintFrame(data);
      $('mapLoading').hidden = true;
      controls();
      if (state.selectedRect) inspectSelection(state.selectedRect);
    } catch (e) {
      if (!signal.aborted) {
        $('mapLoading').textContent =
          (displayed ? '画面 ' + displayed + ' · ' : '') + e.message + ' · 点击刷新重试';
      }
    } finally {
      if (controller === pending) pending = null;
    }
  }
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
    invalidate();
    controls();
    updateLegend();
  };
  $('btnResetView').onclick = () => {
    centerViewOnDim(state.dimensions.find((d) => d.dimension === state.dim));
    draw();
  };
  $('panelToggle').onclick = () => {
    $('panel').hidden = !$('panel').hidden;
    resizeCanvas();
  };
  $('diffBtn').onclick = () => loadDiffSummary().catch(fail);
  $('divider').oninput = draw;
  $('swipeSlider').oninput = (e) => ($('imgB').style.clipPath = 'inset(0 0 0 ' + e.target.value + '%)');
  $('locate').onsubmit = (e) => {
    e.preventDefault();
    const parts = $('coords')
      .value.trim()
      .split(/[，,\s]+/)
      .map(Number);
    if (
      !ready ||
      ![2, 3].includes(parts.length) ||
      parts.some((n) => !Number.isFinite(n) || Math.abs(n) >= 30000000)
    )
      return toast('地图就绪后输入 X Z 或 X Y Z');
    const x = Math.floor(parts[0] / 16),
      z = Math.floor(parts.at(-1) / 16);
    state.camX = x + 0.5;
    state.camZ = z + 0.5;
    state.pxPerChunk = Math.max(state.pxPerChunk, 18);
    inspectSelection({ x1: x, x2: x, z1: z, z2: z });
  };
  $('source').onchange = () => {
    invalidate();
    controls();
  };
  async function preview(action) {
    const rect = state.selectedRect,
      ref = $('source').value,
      dim = state.dim;
    if (!ready || !rect || busy()) return;
    invalidate();
    const epoch = lastPreview;
    $('restore').disabled = $('reset').disabled = true;
    $('missing').textContent = '检查保护策略与区块状态…';
    try {
      const pv = await post('/api/actions/chunk-' + action, { ref, dim, ...rect });
      if (epoch !== lastPreview || page !== 'map') return;
      const reset = action === 'reset',
        n = pv.totalChunks - pv.missing.length;
      missing = pv.missing;
      draw();
      const summary = reset
        ? '删除并重新生成 ' + n + ' 个区块，已加载区块可能延迟处理。'
        : '已选 ' +
          pv.totalChunks +
          ' · 可恢复 ' +
          n +
          ' · 缺失 ' +
          missing.length +
          '\n红色标记为缺失区块，保留原状。';
      $('missing').textContent = summary;
      showConfirmModal(
        reset ? '重置在线区块' : '从 #' + pv.resolvedRef + ' 恢复到在线世界',
        dimensionLabel(dim) +
          ' · (' +
          [pv.x1, pv.z1] +
          ') → (' +
          [pv.x2, pv.z2] +
          ')\n' +
          summary +
          '\n保护检查通过 · 已加载 ' +
          pv.loadedChunks +
          ' · 未加载 ' +
          pv.unloadedChunks +
          '\n疏散玩家 ' +
          (pv.affectedPlayers.join('、') || '无') +
          '\n操作前备份 ' +
          (pv.autoBackupEnabled ? '开启' : '关闭') +
          ' · 凭据 60 秒有效',
        n
          ? async () => {
              if (
                epoch !== lastPreview ||
                !ready ||
                dim !== state.dim ||
                ref !== $('source').value ||
                rect !== state.selectedRect
              )
                throw Error('选区或来源变化，请重新预览');
              await submit(action, { confirmToken: pv.token });
            }
          : null,
        (reset ? '重置 ' : '恢复 ') + n + ' 个区块',
        [],
        true,
      );
    } catch (e) {
      if (epoch === lastPreview) $('missing').textContent = '预览失败 · ' + e.message;
    } finally {
      controls();
    }
  }
  $('restore').onclick = () => preview('restore');
  $('reset').onclick = () => preview('reset');
  window.addEventListener('keydown', (e) => {
    if (e.key === 'Escape' && !modal.open) {
      state.selecting = state.dragging = false;
      state.selectedRect = null;
      $('previewSection').hidden = true;
      $('selectionInfo').textContent = '已清除选区';
      invalidate();
      controls();
      showActivity();
    }
  });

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
  let shownDiff;
  async function loadDiffSummary() {
    shownDiff = null;
    const { refA, refB } = state;
    const el = $('diffSummary');
    if (!state.refA || !state.refB || state.refA === state.refB) {
      el.textContent = '选择两个不同快照查看全维度与 Mod 差异。';
      return;
    }
    const d = await api(`/api/diff?a=${encodeURIComponent(state.refA)}&b=${encodeURIComponent(state.refB)}`);
    if (refA !== state.refA || refB !== state.refB) return;
    shownDiff = {chunkDiffsByDimension: d.chunkDiffsByDimension, envDiff: d.envDiff,
      added: d.addedFiles.length, modified: d.modifiedFiles.length, deleted: d.deletedFiles.length};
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
  }

  function updateLegend() {
    const el = $('hudLegend');
    if (['split', 'swipe', 'terrain'].includes(state.mode)) {
      el.textContent =
        (state.mode === 'terrain'
          ? '真实地形 · #' + state.refA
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

  function resizeCanvas() {
    const wrap = $('canvasWrap');
    const dpr = window.devicePixelRatio || 1;
    canvas.width = Math.max(1, Math.floor(wrap.clientWidth * dpr));
    canvas.height = Math.max(1, Math.floor(wrap.clientHeight * dpr));
    ctx.setTransform(dpr, 0, 0, dpr, 0, 0);
    draw();
  }

  function worldToScreen(cx, cz) {
    const w = viewWidth(),
      h = canvas.clientHeight;
    return [w / 2 + (cx - state.camX) * state.pxPerChunk, h / 2 + (cz - state.camZ) * state.pxPerChunk];
  }

  function screenToWorld(sx, sy) {
    const w = canvas.clientWidth,
      h = canvas.clientHeight;
    if (split()) sx %= w / 2;
    return [state.camX + (sx - viewWidth() / 2) / state.pxPerChunk, state.camZ + (sy - h / 2) / state.pxPerChunk];
  }

  // Query only intersecting 32x32 regions. For very wide views walk occupied
  // buckets instead of probing millions of empty coordinates across distant bases.
  function regionIndex(rows) {
    const buckets = new Map();
    for (const row of rows) {
      const x = Math.floor(row[0] / 32),
        z = Math.floor(row[1] / 32);
      const key = x + ',' + z;
      let bucket = buckets.get(key);
      if (!bucket) buckets.set(key, (bucket = { x, z, rows: [] }));
      bucket.rows.push(row);
    }
    return buckets;
  }

  function visible(index, ox, oz, w, h, ppc, visit) {
    if (!index?.size) return;
    const left = Math.floor((-ox / ppc - 1) / 32),
      top = Math.floor((-oz / ppc - 1) / 32);
    const right = Math.floor((w - ox) / ppc / 32),
      bottom = Math.floor((h - oz) / ppc / 32);
    if ((right - left + 1) * (bottom - top + 1) >= index.size) {
      for (const b of index.values()) {
        if (b.x >= left && b.x <= right && b.z >= top && b.z <= bottom) b.rows.forEach(visit);
      }
    } else {
      for (let x = left; x <= right; x++) {
        for (let z = top; z <= bottom; z++) index.get(x + ',' + z)?.rows.forEach(visit);
      }
    }
  }

  // A single padded overview bitmap amortizes subpixel draws while panning.
  // Keep inspection and selection in exact chunk coordinates at every scale.
  let overview;
  function drawBase(w, h, ppc, side) {
    const ox = w / 2 - state.camX * ppc,
      oz = h / 2 - state.camZ * ppc;
    const size = Math.max(1, ppc > 3 ? ppc - 0.3 : ppc);
    function paint(target, x0, z0, width, height) {
      const scale = Math.max(1, Math.min(state.chunkMaxSize, 131072));
      visible(state.index, x0, z0, width, height, ppc, (c) => {
        if ((side === 'A' && c[4] === 1) || (side === 'B' && c[4] === 3)) return;
        const sx = x0 + c[0] * ppc,
          sy = z0 + c[1] * ppc;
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
    if (side || ppc >= 2 || (w + 2 * margin) * (h + 2 * margin) > 8000000) {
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
    }
    ctx.drawImage(overview.image, ox - overview.ox - margin, oz - overview.oz - margin);
  }

  let framePending = false;
  function draw() {
    if (framePending) return;
    framePending = true;
    requestAnimationFrame(() => {
      framePending = false;
      renderFrame();
    });
  }

  function split() {
    return state.mode === 'split' && !!state.refB;
  }
  function viewWidth() {
    return canvas.clientWidth / (split() ? 2 : 1);
  }
  function renderFrame() {
    if (page !== 'map') return;
    const w = viewWidth(),
      h = canvas.clientHeight,
      ppc = state.pxPerChunk;
    const dual = split() || state.mode === 'swipe';
    $('divider').hidden = state.mode !== 'swipe' || !ready;
    const cut = split() ? w : (w * Number($('divider').value)) / 100;
    ctx.fillStyle = '#10131e';
    ctx.fillRect(0, 0, canvas.clientWidth, h);
    if (!current) return;
    const terrain = dual || state.mode === 'terrain';
    const left = Math.floor((state.camX - w / 2 / ppc) / 16),
      right = Math.floor((state.camX + w / 2 / ppc) / 16);
    const top = Math.floor((state.camZ - h / 2 / ppc) / 16),
      bottom = Math.floor((state.camZ + h / 2 / ppc) / 16);
    const budget = (right - left + 1) * (bottom - top + 1) * (dual ? 2 : 1) <= 64;
    const refs = dual ? [state.refA, state.refB] : [state.refA];
    const layers = refs.map((id) => id + '|' + state.dim);
    cancelTilesOutside(
      (e) =>
        terrain &&
        ready &&
        budget &&
        layers.includes(e.layer) &&
        e.tx >= left &&
        e.tx <= right &&
        e.tz >= top &&
        e.tz <= bottom,
    );
    const hint = budget ? '' : '· 放大以加载地形';
    if (tileHint !== hint) {
      tileHint = hint;
      updateLegend();
    }
    for (let i = 0; i < refs.length; i++) {
      ctx.save();
      if (dual) {
        ctx.beginPath();
        ctx.rect(i ? cut : 0, 0, i ? canvas.clientWidth - cut : cut, h);
        ctx.clip();
        if (i && split()) ctx.translate(w, 0);
      }
      if (terrain && budget && ready) drawTerrainTiles(refs[i], layers[i], ppc, left, right, top, bottom);
      else drawBase(w, h, ppc, dual ? (i ? 'B' : 'A') : null);
      overlay(w, h, ppc);
      ctx.restore();
    }
    if (dual) {
      ctx.fillStyle = '#ddd9ff';
      ctx.fillRect(cut - 1, 0, 2, h);
    }
  }
  function overlay(w, h, ppc) {
    drawAtlas(w, h, ppc);
    ctx.fillStyle = '#fc4756';
    for (const [x, z] of missing) ctx.fillRect(...worldToScreen(x, z), Math.max(2, ppc), Math.max(2, ppc));
    // Highlight selected rectangle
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

    // Live drag selection box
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

  let inFlight = 0, tileDelay;
  function settleTerrain() {
    clearTimeout(tileDelay);
    tileDelay = setTimeout(() => {
      tileDelay = null;
      if (page === 'map' && ready) draw();
    }, 140);
  }
  function cancelTilesOutside(keep = () => false) {
    for (const [key, entry] of state.tileImages) {
      if (!entry.loaded && !keep(entry)) {
        state.tileImages.delete(key);
        entry.img.onload = entry.img.onerror = null;
        inFlight--;
        entry.img.removeAttribute('src');
      }
    }
  }

  function drawTerrainTiles(ref, layer, ppc, tMinX, tMaxX, tMinZ, tMaxZ) {
    ctx.imageSmoothingEnabled = false;
    for (let tz = tMinZ; tz <= tMaxZ; tz++) {
      for (let tx = tMinX; tx <= tMaxX; tx++) {
        const key = `${layer}|${tx}|${tz}`;
        let entry = state.tileImages.get(key);
        if (!entry) {
          if (tileDelay || state.dragging || inFlight >= 2) continue;
          inFlight++;
          const img = new Image();
          entry = { img, loaded: false, layer, tx, tz };
          if (state.tileImages.size >= 128) {
            const oldest = state.tileImages.keys().next().value;
            const old = state.tileImages.get(oldest);
            state.tileImages.delete(oldest);
            if (!old.loaded) {
              old.img.onload = old.img.onerror = null;
              inFlight--;
              old.img.removeAttribute('src');
            }
          }
          img.onload = () => {
            inFlight--;
            if (state.tileImages.get(key) === entry) {
              entry.loaded = true;
              draw();
            }
          };
          img.onerror = () => {
            if (state.tileImages.get(key) === entry) {
              inFlight--;
              entry.failed = entry.loaded = true;
              toast('地形瓦片加载失败，可点击刷新重试');
              draw();
            }
          };
          img.src =
            `/api/map/tile?ref=${encodeURIComponent(ref)}&dim=${encodeURIComponent(state.dim)}&tx=${tx}&tz=${tz}` +
            (urlToken ? `&token=${encodeURIComponent(urlToken)}` : '');
        }
        state.tileImages.delete(key);
        state.tileImages.set(key, entry);
        const [sx, sy] = worldToScreen(tx * 16, tz * 16);
        const size = 16 * ppc;
        if (entry.failed) continue;
        if (entry.loaded) {
          ctx.drawImage(entry.img, sx, sy, size, size);
        } else {
          ctx.fillStyle = '#141a24';
          ctx.fillRect(sx, sy, size - 1, size - 1);
        }
      }
    }
  }

  async function inspectSelection(rect) {
    if (!ready) return;
    invalidate();
    state.selectedRect = rect;
    controls();
    const key = frameKey();
    $('chunkHistoryList').textContent = '读取中…';
    showActivity();
    const count = (rect.x2 - rect.x1 + 1) * (rect.z2 - rect.z1 + 1);
    $('selectionInfo').innerHTML =
      `<div>维度: <b data-kind="dimension" data-resource="${esc(state.dim)}">${esc(dimensionLabel(state.dim))}</b></div>` +
      `<div>区块范围: <b>(${rect.x1}, ${rect.z1}) → (${rect.x2}, ${rect.z2})</b> (${count} 个区块)</div>` +
      `<div>方块范围: (${rect.x1 * 16}, ${rect.z1 * 16}) → (${rect.x2 * 16 + 15}, ${rect.z2 * 16 + 15})</div>`;

    draw();
    const cx = rect.x1,
      cz = rect.z1;
    state.selectedChunk = { x: cx, z: cz };

    // Preview single chunk (A vs B swipe if B selected)
    $('previewSection').hidden = false;
    $('previewLabel').textContent = `(${cx}, ${cz})`;
    const tokQ = urlToken ? `&token=${encodeURIComponent(urlToken)}` : '';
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

    // History timeline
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
          <div><b>#${h.snapshotId}</b> [${esc(h.branch)}] ${h.deleted ? '<span style="color:#ef4444">DELETED</span>' : humanBytes(h.rawSize)}</div>
          <div class="muted">${fmtTime(h.createdAtMillis)} · ${h.hashPrefix}</div>
          ${h.message ? `<div>${escapeHtml(h.message)}</div>` : ''}
        </div>
      `,
        )
        .join('');
    }
  }
  const atlas = { rules: [], activity: [], rows: [], epoch: 0, dim: '' };
  const atlasColors = [null, '#52bcfa', '#c394ff', null, null, '#ffac40', '#ef7da0', '#ffef58', '#ff6649'];
  const covers = (z, x, y) => z.x1 <= x && x <= z.x2 && z.z1 <= y && y <= z.z2;
  const atlasPost = (action, data, dim = state.dim) =>
    api('/api/atlas/' + action + '?dim=' + encodeURIComponent(dim), {
      method: 'POST',
      headers: { 'X-ForkWorld-Atlas': '1' },
      body: JSON.stringify(data),
    });
  function atlasRefs() {
    const a = Number(state.refA),
      b = Number(state.refB);
    if (!a || !b || a === b) throw Error('请选择同一分支的两个不同快照');
    const branch = (id) => state.snapshots.find((s) => Number(s.id) === id)?.branch;
    if (!branch(a) || branch(a) !== branch(b)) throw Error('请选择同一分支的两个快照');
    return { from: Math.min(a, b), to: Math.max(a, b) };
  }

  function drawAtlas(w, h, ppc) {
    if (!$('atlasVisible').checked || atlas.dim !== state.dim) return;
    const ox = w / 2 - state.camX * ppc,
      oz = h / 2 - state.camZ * ppc;
    ctx.save();
    ctx.globalAlpha = state.mode === 'terrain' ? 0.41 : 0.92;
    function dot(x, z, k) {
      const a = ox + x * ppc,
        b = oz + z * ppc;
      if (a < -ppc || b < -ppc || a > w || b > h || !atlasColors[k]) return;
      ctx.fillStyle = atlasColors[k];
      ctx.fillRect(a, b, Math.max(1, ppc), Math.max(1, ppc));
    }
    visible(atlas.index, ox, oz, w, h, ppc, ([x, z, k]) => dot(x, z, k));
    visible(atlas.activityIndex, ox, oz, w, h, ppc, ([x, z]) => dot(x, z, 7));
    ctx.globalAlpha = 1;
    ctx.lineWidth = 2;
    for (const rule of atlas.rules) {
      const r = rule.zone;
      const rect = [ox + r.x1 * ppc, oz + r.z1 * ppc, (r.x2 - r.x1 + 1) * ppc, (r.z2 - r.z1 + 1) * ppc];
      ctx.strokeStyle = r.mode === 'protect' ? '#40f3c8' : '#ffa649';
      ctx.fillStyle = ctx.strokeStyle + '20';
      ctx.fillRect(...rect);
      ctx.strokeRect(...rect);
      ctx.fillStyle = ctx.strokeStyle;
      ctx.fillText(rule.name, rect[0] + 3, rect[1] - 4);
    }
    ctx.restore();
  }

  function showActivity() {
    const r = state.selectedRect;
    let adds = 0,
      breaks = 0,
      last = 0;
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

  async function loadAtlas() {
    const epoch = ++atlas.epoch,
      dim = state.dim;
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
    draw();
    const layers = await api('/api/atlas/layers?dim=' + encodeURIComponent(dim));
    if (epoch !== atlas.epoch) return;
    Object.assign(atlas, layers);
    atlas.activityIndex = regionIndex(atlas.activity);
    for (const rule of atlas.rules) {
      const r = rule.zone;
      const row = document.createElement('div'),
        focus = document.createElement('button'),
        del = document.createElement('button');
      row.className = 'atlasRow';
      focus.className = del.className = 'btn';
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
        centerViewOnDim({ minChunkX: r.x1, maxChunkX: r.x2, minChunkZ: r.z1, maxChunkZ: r.z2 });
        inspectSelection(r);
      };
      del.textContent = '移除';
      del.onclick = () =>
        showConfirmModal('移除区域标记', rule.name + ' · 仅删除策略，不删除区块', async () => {
          await atlasPost('remove', { id: rule.id }, dim);
          await loadAtlas();
        });
      row.append(focus, del);
      $('atlasRules').append(row);
    }
    showActivity();
    draw();
  }

  $('atlasVisible').onchange = draw;
  $('atlasType').onchange = () => {
    $('atlasSchedule').hidden = $('atlasType').value !== 'trim';
  };
  $('atlasSave').onclick = async () => {
    try {
      const mode = $('atlasType').value,
        name = $('atlasName').value.trim();
      const days = mode === 'trim' ? Number($('atlasDays').value) : 0;
      if (!state.selectedRect || !name) throw Error('请框选区块并填写名称');
      if (!Number.isInteger(days) || days < 0 || days > 3650) throw Error('周期应为 0 至 3650 的整数');
      const baseline = days ? atlasRefs().from : 0;
      savingRule = true;
      controls();
      await atlasPost('rules', { name, days, baseline, zone: { ...state.selectedRect, mode } });
      $('atlasName').value = '';
      await loadAtlas();
    } catch (e) {
      toast(e.message);
    } finally {
      savingRule = false;
      controls();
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
  async function applyAnalysis(t) {
    const { from, to, dimension } = t.result;
    if (
      !ready ||
      state.dim !== dimension ||
      !state.refB ||
      from !== Math.min(+state.refA, +state.refB) ||
      to !== Math.max(+state.refA, +state.refB)
    )
      return;
    const key = frameKey(),
      epoch = atlas.epoch;
    const report = await api('/api/tasks?analysis=' + t.id);
    if (key !== frameKey() || epoch !== atlas.epoch) return;
    atlas.rows = report.rows;
    const counts = Array(9).fill(0);
    const protect = atlas.rules.filter((r) => r.zone.mode === 'protect');
    const trim = atlas.rules.filter((r) => r.zone.mode === 'trim');
    for (const row of atlas.rows) {
      const [x, z, k] = row;
      if (k === 5 && !protect.some((r) => covers(r.zone, x, z)) && trim.some((r) => covers(r.zone, x, z)))
        row[2] = 8;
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
    draw();

    controls();
  }
  $('atlasExport').onclick = () => {
    const refs = atlasRefs(),
      dim = state.dim;
    showConfirmModal(
      '生成清理副本',
      dimensionLabel(dim) + ' · 从 #' + refs.to + ' 导出，按当前规则重新计算。原世界不变。',
      () => submit('atlas', { ...refs, dim }),
      '导出副本',
    );
  };
  // Canvas interactions
  let moved = false;
  canvas.addEventListener('mousedown', (e) => {
    if (!ready || e.button !== 0) return;
    moved = false;
    const rect = canvas.getBoundingClientRect();
    const sx = e.clientX - rect.left,
      sy = e.clientY - rect.top;
    if (e.shiftKey) {
      state.selecting = true;
      const [wx, wz] = screenToWorld(sx, sy);
      state.selStart = [Math.floor(wx), Math.floor(wz)];
      state.selEnd = state.selStart;
    } else {
      state.dragging = true;
      state.dragStart = [e.clientX, e.clientY, state.camX, state.camZ];
    }
  });
  window.addEventListener('mousemove', (e) => {
    const rect = canvas.getBoundingClientRect();
    const sx = e.clientX - rect.left,
      sy = e.clientY - rect.top;
    const [wx, wz] = screenToWorld(sx, sy);
    const cx = Math.floor(wx),
      cz = Math.floor(wz);
    if (sx >= 0 && sy >= 0 && sx <= rect.width && sy <= rect.height) {
      $('hudCoords').textContent =
        `Chunk (${cx}, ${cz}) | Block (${cx * 16}, ${cz * 16}) | Zoom ${state.pxPerChunk.toFixed(1)}px`;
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
      settleTerrain();
      if (!moved && e.target === canvas) {
        const rect = canvas.getBoundingClientRect();
        const [wx, wz] = screenToWorld(e.clientX - rect.left, e.clientY - rect.top);
        const cx = Math.floor(wx),
          cz = Math.floor(wz);
        inspectSelection({ x1: cx, z1: cz, x2: cx, z2: cz });
      }
    }
  });
  canvas.addEventListener(
    'wheel',
    (e) => {
      e.preventDefault();
      const bounds = canvas.getBoundingClientRect();
      const x = e.clientX - bounds.left,
        y = e.clientY - bounds.top;
      const [wx, wz] = screenToWorld(x, y);
      const factor = e.deltaY < 0 ? 1.25 : 0.8;
      state.pxPerChunk = Math.max(0.02, Math.min(40, state.pxPerChunk * factor));
      const [afterX, afterZ] = screenToWorld(x, y);
      state.camX += wx - afterX;
      state.camZ += wz - afterZ;
      settleTerrain();
      draw();
    },
    { passive: false },
  );

  function escapeHtml(s) {
    return String(s).replace(
      /[&<>"']/g,
      (c) => ({ '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;' })[c],
    );
  }

  window.addEventListener('resize', resizeCanvas);
  resizeCanvas();

  poll();
  refreshAll();
})();
