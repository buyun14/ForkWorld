(() => {
  const qs = new URLSearchParams(location.search);
  const urlToken = qs.get('token');
  const headers = urlToken ? { 'Authorization': 'Bearer ' + urlToken } : {};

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
    activeBranchFilter: ''
  };

  const $ = id => document.getElementById(id);
  const canvas = $('mapCanvas');
  const ctx = canvas.getContext('2d');

  async function api(path, opts = {}) {
    const res = await fetch(path, {
      ...opts,
      headers: { 'Content-Type': 'application/json', ...headers, ...(opts.headers || {}) }
    });
    const data = await res.json();
    if (!res.ok) throw new Error(data.error || ('HTTP ' + res.status));
    return data;
  }

  function toast(msg, ms = 3200) {
    const el = $('toast');
    el.textContent = msg;
    el.hidden = false;
    clearTimeout(toast._t);
    toast._t = setTimeout(() => { el.hidden = true; }, ms);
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

  async function refreshAll() {
    const st = await api('/api/status');
    state.online = !!st.onlineServer;
    $('atlasAuto').textContent=st.live?.atlasAutoExport?'定时副本已开启 · 备份后检查':'定时副本关闭 · 允许手动导出';
    state.branches = st.branches || [];
    state.tags = st.tags || [];

    const badge = $('modeBadge');
    badge.textContent = state.online ? '在线服务端' : '离线模式';
    badge.className = 'badge ' + (state.online ? 'badge-online' : 'badge-offline');
    $('btnBackup').hidden = !state.online;
    $('hotOpSection').hidden = !state.online;

    $('topStats').innerHTML =
      `<span>快照 <b>${st.stats.snapshotCount}</b></span>` +
      `<span>唯一对象 <b>${st.stats.uniqueBlobs}</b></span>` +
      `<span>原始 <b>${humanBytes(st.stats.totalRawBytes)}</b></span>` +
      `<span>存储 <b>${humanBytes(st.stats.totalStoredBytes)}</b> (${st.compressionPercent}%)</span>` +
      `<span title="模组方块预计算颜色数">色板 <b>${Number(st.materialColors) || '内置'}</b></span>` +
      `<span>DB <b>${humanBytes(st.stats.dbFileBytes)}</b></span>`;

    const snaps = await api('/api/snapshots?limit=100' +
      (state.activeBranchFilter ? '&branch=' + encodeURIComponent(state.activeBranchFilter) : ''));
    state.snapshots = snaps;

    renderBranchesAndTags();
    renderSelectors();
    renderTimeline();

    if (!state.refA && snaps.length > 0) {
      state.refA = String(snaps[0].id);
      $('selectRefA').value = state.refA;
    }
    if (state.refA) {
      await refreshMap();
    }
  }

  function renderBranchesAndTags() {
    const bEl = $('branchList');
    bEl.innerHTML = '';
    const allChip = document.createElement('span');
    allChip.className = 'badge badge-branch' + (!state.activeBranchFilter ? ' active' : '');
    allChip.textContent = '全部';
    allChip.onclick = () => { state.activeBranchFilter = ''; refreshAll(); };
    bEl.appendChild(allChip);

    for (const b of state.branches) {
      const sp = document.createElement('span');
      sp.className = 'badge badge-branch' + (state.activeBranchFilter === b.name ? ' active' : '');
      sp.textContent = `${b.name} #${b.headSnapshotId ?? '-'}`;
      sp.onclick = () => { state.activeBranchFilter = b.name; refreshAll(); };
      bEl.appendChild(sp);
    }

    const tEl = $('tagList');
    tEl.innerHTML = '';
    for (const t of state.tags) {
      const sp = document.createElement('span');
      sp.className = 'badge badge-tag';
      sp.textContent = `🏷 ${t.name} → #${t.snapshotId}`;
      sp.title = t.note || '点击设为基准 A';
      sp.onclick = () => {
        state.refA = String(t.snapshotId);
        $('selectRefA').value = state.refA;
        renderTimeline();
        refreshMap().catch(e => toast(e.message));
      };
      tEl.appendChild(sp);
    }
  }

  function renderSelectors() {
    const a = $('selectRefA');
    const b = $('selectRefB');
    const prevA = state.refA || a.value;
    const prevB = state.refB || b.value;
    a.innerHTML = '';
    b.innerHTML = '<option value="">(不对比)</option>';
    for (const s of state.snapshots) {
      const label = `#${s.id} [${s.branch}] ${s.shortFingerprint} ${s.message ? '- ' + s.message : ''}`;
      a.add(new Option(label, String(s.id)));
      b.add(new Option(label, String(s.id)));
    }
    if (prevA) a.value = prevA;
    if (prevB) b.value = prevB;
  }

  function renderTimeline() {
    const list = $('snapshotList');
    $('snapCountLabel').textContent = `${state.snapshots.length} 条`;
    list.innerHTML = '';
    for (const s of state.snapshots) {
      const card = document.createElement('div');
      const isA = String(s.id) === String(state.refA);
      const isB = String(s.id) === String(state.refB);
      card.className = 'snap-card' + (isA ? ' selected-a' : '') + (isB ? ' selected-b' : '');
      const tagsHtml = (s.tags || []).map(t => `<span class="badge badge-tag">🏷 ${t}</span>`).join('');
      const ckptHtml = s.isCheckpoint ? '<span class="badge badge-ckpt">CKPT</span>' : '';
      card.innerHTML = `
        <div class="snap-top">
          <span class="snap-id">#${s.id} <span class="muted">[${s.branch}]</span> ${ckptHtml}</span>
          <span class="snap-fp" title="SHA-256 根指纹: ${s.contentHash}">${s.shortFingerprint}</span>
        </div>
        <div class="snap-meta">${fmtTime(s.createdAtMillis)} · ${s.logicalHuman} · ${s.chunkCount} 区块 · ${s.modCount} Mods</div>
        ${s.hotspotSummary ? `<div class="snap-meta">热点: ${s.hotspotSummary}</div>` : ''}
        ${s.message ? `<div class="snap-msg">${escapeHtml(s.message)}</div>` : ''}
        ${tagsHtml ? `<div class="snap-tags">${tagsHtml}</div>` : ''}
        <div class="snap-tags">
          <button class="btn btn-xs" data-act="setA">设为 A</button>
          <button class="btn btn-xs" data-act="setB">设为 B</button>
          <button class="btn btn-xs" data-act="tag">打标签</button>
        </div>
      `;
      card.querySelector('[data-act="setA"]').onclick = (ev) => {
        ev.stopPropagation();
        state.refA = String(s.id);
        $('selectRefA').value = state.refA;
        renderTimeline();
        refreshMap().catch(e => toast(e.message));
      };
      card.querySelector('[data-act="setB"]').onclick = (ev) => {
        ev.stopPropagation();
        state.refB = String(s.id);
        $('selectRefB').value = state.refB;
        renderTimeline();
        loadChunks();
        loadDiffSummary();
      };
      card.querySelector('[data-act="tag"]').onclick = async (ev) => {
        ev.stopPropagation();
        const name = prompt(`为快照 #${s.id} 添加标签名 (如 pre-update):`);
        if (!name) return;
        const note = prompt('标签备注 (可选):') || '';
        await api('/api/tags', { method: 'POST', body: JSON.stringify({ name, ref: String(s.id), note }) });
        toast('已添加标签: ' + name);
        refreshAll();
      };
      list.appendChild(card);
    }
  }

  let dimensionEpoch = 0;
  async function refreshMap() {
    const epoch = ++dimensionEpoch;
    chunkRequest?.abort();
    atlas.epoch++;
    $('atlasExport').disabled = true;
    if (!await loadDimensions() || epoch !== dimensionEpoch) return;
    await Promise.all([loadChunks(), loadDiffSummary()]);
  }

  async function loadDimensions() {
    const ref = state.refA;
    if (!state.refA) return;
    const dims = await api(`/api/map/dimensions?ref=${encodeURIComponent(state.refA)}`);
    if (ref !== state.refA) return false;
    state.dimensions = dims;
    const sel = $('selectDim');
    const prev = state.dim;
    sel.innerHTML = '';
    for (const d of dims) {
      sel.add(new Option(`${d.dimension} (${d.chunkCount} chunks)`, d.dimension));
    }
    if (dims.some(d => d.dimension === prev)) {
      state.dim = prev;
      sel.value = prev;
    } else if (dims.length > 0) {
      state.dim = dims[0].dimension;
      sel.value = state.dim;
      centerViewOnDim(dims[0]);
    } else {
      state.dim = '';
      state.index = overview = null;
      state.chunks = [];
      state.selectedRect = null;
      $('mapLoading').hidden = true;
      cancelTilesOutside();
      updateLegend();
      draw();
      return false;
    }
    return true;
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

  let chunkRequest;
  async function loadChunks() {
    chunkRequest?.abort();
    if (!state.refA || !state.dim) return;
    const request = chunkRequest = new AbortController();
    state.chunks = [];
    state.index = overview = null;
    loadAtlas().catch(e=>toast(e.message));
    $('mapLoading').hidden = false;
    try {
      const cmp = state.refB ? `&compare=${encodeURIComponent(state.refB)}` : '';
      const data = await api(`/api/map/chunks?ref=${encodeURIComponent(state.refA)}&dim=${encodeURIComponent(state.dim)}${cmp}`, {signal: request.signal});
      if (request.signal.aborted) return;
      state.chunks = data.chunks || [];
      state.index = regionIndex(state.chunks);
      overview = null;
      let maxSz = 1, minTs = Infinity, maxTs = 0;
      for (const c of state.chunks) {
        if (c[2] > maxSz) maxSz = c[2];
        if (c[3] > 0 && c[3] < minTs) minTs = c[3];
        if (c[3] > maxTs) maxTs = c[3];
      }
      state.chunkMaxSize = maxSz;
      state.minTs = isFinite(minTs) ? minTs : 0;
      state.maxTs = maxTs || 1;
      updateLegend();
      draw();
    } catch (err) {
      if (!request.signal.aborted) toast(err.message);
    } finally {
      if (request === chunkRequest) $('mapLoading').hidden = true;
    }
  }

  async function loadDiffSummary() {
    const {refA, refB} = state;
    const el = $('diffSummary');
    if (!state.refA || !state.refB || state.refA === state.refB) {
      el.textContent = '选择两个不同快照查看全维度与 Mod 差异。';
      return;
    }
    const d = await api(`/api/diff?a=${encodeURIComponent(state.refA)}&b=${encodeURIComponent(state.refB)}`);
    if (refA !== state.refA || refB !== state.refB) return;
    const dims = Object.entries(d.chunkDiffsByDimension || {});
    let txt = dims.length === 0 ? '区块无变化' : dims.map(([k, v]) => `${k}: +${v.added} ~${v.modified} -${v.deleted}`).join('\n');
    txt += `\n文件: +${d.addedFiles.length} ~${d.modifiedFiles.length} -${d.deletedFiles.length}`;
    if (d.envDiff && (d.envDiff.missingMods.length || d.envDiff.addedMods.length || d.envDiff.changedVersions.length)) {
      txt += `\n⚠ Mod差异: 缺${d.envDiff.missingMods.length} 增${d.envDiff.addedMods.length} 变${d.envDiff.changedVersions.length}`;
    }
    el.textContent = txt;
  }

  function updateLegend() {
    const el = $('hudLegend');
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
    } else if (state.mode === 'terrain') {
      el.innerHTML = `<span>真实 1:1 方块俯视地形瓦片 (按需解码 NBT)</span>`;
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
    const w = canvas.clientWidth, h = canvas.clientHeight;
    return [w / 2 + (cx - state.camX) * state.pxPerChunk, h / 2 + (cz - state.camZ) * state.pxPerChunk];
  }

  function screenToWorld(sx, sy) {
    const w = canvas.clientWidth, h = canvas.clientHeight;
    return [state.camX + (sx - w / 2) / state.pxPerChunk, state.camZ + (sy - h / 2) / state.pxPerChunk];
  }

  // Query only intersecting 32x32 regions. For very wide views walk occupied
  // buckets instead of probing millions of empty coordinates across distant bases.
  function regionIndex(rows) {
    const buckets = new Map();
    for (const row of rows) {
      const x = Math.floor(row[0] / 32), z = Math.floor(row[1] / 32);
      const key = x + ',' + z;
      let bucket = buckets.get(key);
      if (!bucket) buckets.set(key, bucket = {x, z, rows: []});
      bucket.rows.push(row);
    }
    return buckets;
  }

  function visible(index, ox, oz, w, h, ppc, visit) {
    if (!index?.size) return;
    const left = Math.floor((-ox / ppc - 1) / 32), top = Math.floor((-oz / ppc - 1) / 32);
    const right = Math.floor((w - ox) / ppc / 32), bottom = Math.floor((h - oz) / ppc / 32);
    if ((right-left+1)*(bottom-top+1) >= index.size) {
      for (const b of index.values()) {
        if (b.x >= left && b.x <= right && b.z >= top && b.z <= bottom) b.rows.forEach(visit);
      }
    } else {
      for (let x=left; x<=right; x++) {
        for (let z=top; z<=bottom; z++) index.get(x + ',' + z)?.rows.forEach(visit);
      }
    }
  }

  // A single padded overview bitmap amortizes subpixel draws while panning.
  // Keep inspection and selection in exact chunk coordinates at every scale.
  let overview;
  function drawBase(w, h, ppc) {
    const ox = w / 2 - state.camX * ppc, oz = h / 2 - state.camZ * ppc;
    const size = Math.max(1, ppc > 3 ? ppc - 0.3 : ppc);
    function paint(target, x0, z0, width, height) {
      const scale = Math.max(1, Math.min(state.chunkMaxSize, 131072));
      visible(state.index, x0, z0, width, height, ppc, c => {
        const sx = x0 + c[0]*ppc, sy = z0 + c[1]*ppc;
        if (sx + size < 0 || sy + size < 0 || sx > width || sy > height) return;
        if (state.mode === 'diff') {
          target.fillStyle = c[4] === 1 ? '#22c55e' : c[4] === 2 ? '#f59e0b' : c[4] === 3 ? '#ef4444' : '#2b3648';
        } else if (state.mode === 'heatmap') {
          const ratio = c[2] / scale;
          target.fillStyle = ratio < 0.25 ? '#1e3a8a' : ratio < 0.5 ? '#06b6d4' : ratio < 0.78 ? '#f59e0b' : '#ef4444';
        } else {
          target.fillStyle = '#2563eb';
        }
        target.fillRect(sx, sy, size, size);
      });
    }
    const margin = 160;
    if (ppc >= 2 || (w+2*margin)*(h+2*margin) > 8000000) {
      paint(ctx, ox, oz, w, h);
      return;
    }
    if (!overview || overview.mode !== state.mode || overview.ppc !== ppc ||
        overview.w !== w || overview.h !== h ||
        Math.abs(overview.ox-ox) > margin || Math.abs(overview.oz-oz) > margin) {
      const image = overview?.image || document.createElement('canvas');
      image.width = w+2*margin;
      image.height = h+2*margin;
      paint(image.getContext('2d'), ox+margin, oz+margin, image.width, image.height);
      overview = {mode: state.mode, ppc, ox, oz, w, h, image};
    }
    ctx.drawImage(overview.image, ox-overview.ox-margin, oz-overview.oz-margin);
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

  function renderFrame() {
    const w = canvas.clientWidth, h = canvas.clientHeight;
    ctx.fillStyle = '#070a10';
    ctx.fillRect(0, 0, w, h);

    const ppc = state.pxPerChunk;
    if (state.mode !== 'terrain') cancelTilesOutside();
    if (state.mode === 'terrain') {
      drawTerrainTiles(w, h, ppc);
    } else {
      drawBase(w, h, ppc);
      // Draw subtle region grid (32x32 chunks) when zoomed reasonably
      if (ppc >= 1.5) {
        const [minX, minZ] = screenToWorld(0, 0);
        const [maxX, maxZ] = screenToWorld(w, h);
        ctx.strokeStyle = 'rgba(148, 163, 184, 0.16)';
        ctx.lineWidth = 1;
        ctx.beginPath();
        for (let rx = Math.floor(minX / 32) * 32; rx <= maxX; rx += 32) {
          const [x] = worldToScreen(rx, 0);
          ctx.moveTo(x, 0); ctx.lineTo(x, h);
        }
        for (let rz = Math.floor(minZ / 32) * 32; rz <= maxZ; rz += 32) {
          const [, y] = worldToScreen(0, rz);
          ctx.moveTo(0, y); ctx.lineTo(w, y);
        }
        ctx.stroke();
      }
    }

    drawAtlas(w,h,ppc);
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

  function cancelTilesOutside(keep = () => false) {
    for (const [key, entry] of state.tileImages) {
      if (!entry.loaded && !keep(entry)) {
        state.tileImages.delete(key);
        entry.img.removeAttribute('src');
      }
    }
  }

  function drawTerrainTiles(w, h, ppc) {
    if (!state.refA || !state.dim) return;
    const [minX, minZ] = screenToWorld(0, 0);
    const [maxX, maxZ] = screenToWorld(w, h);
    const tMinX = Math.floor(minX / 16);
    const tMaxX = Math.floor(maxX / 16);
    const tMinZ = Math.floor(minZ / 16);
    const tMaxZ = Math.floor(maxZ / 16);
    const maxTiles = 64;
    if ((tMaxX - tMinX + 1) * (tMaxZ - tMinZ + 1) > maxTiles) {
      cancelTilesOutside();
      ctx.fillStyle = '#94a3b8';
      ctx.font = '13px system-ui';
      ctx.fillText('请放大地图（滚轮向上）以加载真实地形瓦片...', w / 2 - 140, h / 2);
      return;
    }

    ctx.imageSmoothingEnabled = false;
    // Atlas supplies its own overlay. Render the newer snapshot underneath, even when A is older.
    const comparing=atlas.compared && $('atlasVisible').checked;
    const ref=comparing ? Math.max(+state.refA,+state.refB) : state.refA;
    const cmp = !comparing && state.refB ? `&compare=${encodeURIComponent(state.refB)}` : '';
    const layer = `${ref}|${cmp}|${state.dim}`;
    cancelTilesOutside(e => e.layer === layer && e.tx >= tMinX && e.tx <= tMaxX && e.tz >= tMinZ && e.tz <= tMaxZ);
    for (let tz = tMinZ; tz <= tMaxZ; tz++) {
      for (let tx = tMinX; tx <= tMaxX; tx++) {
        const key = `${layer}|${tx}|${tz}`;
        let entry = state.tileImages.get(key);
        if (!entry) {
          const img = new Image();
          entry = { img, loaded: false, layer, tx, tz };
          if (state.tileImages.size >= 128) {
            const oldest = state.tileImages.keys().next().value;
            const old = state.tileImages.get(oldest);
            state.tileImages.delete(oldest);
            if (!old.loaded) old.img.removeAttribute('src');
          }
          img.onload = () => {
            if (state.tileImages.get(key) === entry) { entry.loaded = true; draw(); }
          };
          img.onerror = () => {
            if (state.tileImages.get(key) === entry) state.tileImages.delete(key);
          };
          img.src = `/api/map/tile?ref=${encodeURIComponent(ref)}&dim=${encodeURIComponent(state.dim)}&tx=${tx}&tz=${tz}${cmp}` +
            (urlToken ? `&token=${encodeURIComponent(urlToken)}` : '');
        }
        state.tileImages.delete(key);
        state.tileImages.set(key, entry);
        const [sx, sy] = worldToScreen(tx * 16, tz * 16);
        const size = 16 * ppc;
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
    state.selectedRect = rect;
    showActivity();
    const count = (rect.x2 - rect.x1 + 1) * (rect.z2 - rect.z1 + 1);
    $('selectionInfo').innerHTML =
      `<div>维度: <b>${state.dim}</b></div>` +
      `<div>区块范围: <b>(${rect.x1}, ${rect.z1}) → (${rect.x2}, ${rect.z2})</b> (${count} 个区块)</div>` +
      `<div>方块范围: (${rect.x1 * 16}, ${rect.z1 * 16}) → (${rect.x2 * 16 + 15}, ${rect.z2 * 16 + 15})</div>`;

    draw();
    const cx = rect.x1, cz = rect.z1;
    state.selectedChunk = { x: cx, z: cz };

    // Preview single chunk (A vs B swipe if B selected)
    $('previewSection').hidden = false;
    $('previewLabel').textContent = `(${cx}, ${cz})`;
    const tokQ = urlToken ? `&token=${encodeURIComponent(urlToken)}` : '';
    $('imgA').src = `/api/map/chunk-preview?ref=${encodeURIComponent(state.refA)}&dim=${encodeURIComponent(state.dim)}&x=${cx}&z=${cz}${tokQ}`;
    if (state.refB && state.refB !== state.refA) {
      $('imgB').src = `/api/map/chunk-preview?ref=${encodeURIComponent(state.refB)}&dim=${encodeURIComponent(state.dim)}&x=${cx}&z=${cz}${tokQ}`;
      $('imgB').hidden = false;
      $('swipeSlider').hidden = false;
      $('swipeCaption').textContent = `左: #${state.refA}  |  右: #${state.refB}`;
    } else {
      $('imgB').hidden = true;
      $('swipeSlider').hidden = true;
      $('swipeCaption').textContent = `快照 #${state.refA}`;
    }

    // History timeline
    const hist = await api(`/api/map/chunk-history?dim=${encodeURIComponent(state.dim)}&x=${cx}&z=${cz}`);
    if (state.selectedRect !== rect) return;
    const hEl = $('chunkHistoryList');
    if (!hist.length) {
      hEl.innerHTML = '<div class="muted">暂无变更记录</div>';
    } else {
      hEl.innerHTML = hist.map(h => `
        <div class="history-item">
          <div><b>#${h.snapshotId}</b> [${h.branch}] ${h.deleted ? '<span style="color:#ef4444">DELETED</span>' : humanBytes(h.rawSize)}</div>
          <div class="muted">${fmtTime(h.createdAtMillis)} · ${h.hashPrefix}</div>
          ${h.message ? `<div>${escapeHtml(h.message)}</div>` : ''}
        </div>
      `).join('');
    }
  }

  function showConfirmModal(title, body, onConfirm) {
    $('modalTitle').textContent = title;
    $('modalBody').textContent = body;
    $('modalBackdrop').hidden = false;
    $('modalCancel').onclick = () => { $('modalBackdrop').hidden = true; };
    $('modalConfirm').onclick = async () => {
      $('modalBackdrop').hidden = true;
      try {
        await onConfirm();
      } catch (e) {
        toast('操作失败: ' + e.message, 4500);
      }
    };
  }

  const atlas = { rules: [], activity: [], rows: [], epoch: 0, dim: '' };
  const atlasColors = [null, '#52bcfa', '#c394ff', null, null, '#ffac40', '#ef7da0', '#ffef58', '#ff6649'];
  const covers = (z,x,y) => z.x1<=x && x<=z.x2 && z.z1<=y && y<=z.z2;
  const atlasPost = (action,data,dim=state.dim) => api('/api/atlas/'+action+'?dim='+encodeURIComponent(dim), {
    method:'POST', headers:{'X-ForkWorld-Atlas':'1'}, body:JSON.stringify(data)
  });
  function atlasRefs() {
    const a=Number(state.refA), b=Number(state.refB);
    if (!a || !b || a===b) throw Error('请选择同一分支的两个不同快照');
    const branch=id=>state.snapshots.find(s=>Number(s.id)===id)?.branch;
    if (!branch(a) || branch(a)!==branch(b)) throw Error('请选择同一分支的两个快照');
    return {from:Math.min(a,b), to:Math.max(a,b)};
  }

  function drawAtlas(w,h,ppc) {
    if (!$('atlasVisible').checked || atlas.dim!==state.dim) return;
    const ox=w/2-state.camX*ppc, oz=h/2-state.camZ*ppc;
    ctx.save();
    ctx.globalAlpha=state.mode==='terrain' ? 0.41 : 0.92;
    function dot(x,z,k) {
      const a=ox+x*ppc,b=oz+z*ppc;
      if (a < -ppc || b < -ppc || a>w || b>h || !atlasColors[k]) return;
      ctx.fillStyle=atlasColors[k];
      ctx.fillRect(a,b,Math.max(1,ppc),Math.max(1,ppc));
    }
    visible(atlas.index,ox,oz,w,h,ppc, ([x,z,k]) => dot(x,z,k));
    visible(atlas.activityIndex,ox,oz,w,h,ppc, ([x,z]) => dot(x,z,7));
    ctx.globalAlpha=1;
    ctx.lineWidth=2;
    for (const rule of atlas.rules) {
      const r=rule.zone;
      const rect=[ox+r.x1*ppc,oz+r.z1*ppc,(r.x2-r.x1+1)*ppc,(r.z2-r.z1+1)*ppc];
      ctx.strokeStyle=r.mode==='protect'?'#40f3c8':'#ffa649';
      ctx.fillStyle=ctx.strokeStyle+'20';
      ctx.fillRect(...rect); ctx.strokeRect(...rect);
      ctx.fillStyle=ctx.strokeStyle;
      ctx.fillText(rule.name,rect[0]+3,rect[1]-4);
    }
    ctx.restore();
  }

  function showActivity() {
    const r=state.selectedRect;
    let adds=0, breaks=0, last=0;
    for (const [x,z,a,b,t] of atlas.activity) {
      if (r && !covers(r,x,z)) continue;
      adds+=a; breaks+=b; last=Math.max(last,t);
    }
    $('atlasActivity').textContent=(r?'选区':'本维度')+' · 放置 '+adds+' · 破坏 '+breaks+
      (last?' · 最近 '+fmtTime(last):' · 未记录');
  }

  async function loadAtlas() {
    const epoch=++atlas.epoch, dim=state.dim;
    if (atlas.dim!==dim) {
      state.selectedRect=null; state.selectedChunk=null;
      $('selectionInfo').textContent='点击区块或按 Shift 拖拽框选';
      $('previewSection').hidden=true;
    }
    Object.assign(atlas,{rows:[],activity:[],rules:[],dim,index:null,activityIndex:null,compared:false});
    $('atlasRules').replaceChildren();
    $('atlasExport').disabled=true;
    $('atlasSummary').textContent='选择两个快照，按时间从早到晚分析。';
    draw();
    const layers=await api('/api/atlas/layers?dim='+encodeURIComponent(dim));
    if (epoch!==atlas.epoch) return;
    Object.assign(atlas,layers);
    atlas.activityIndex=regionIndex(atlas.activity);
    for (const rule of atlas.rules) {
      const r=rule.zone;
      const row=document.createElement('div'), focus=document.createElement('button'), del=document.createElement('button');
      row.className='atlasRow'; focus.className=del.className='btn';
      focus.textContent=(r.mode==='protect'?'保护 · ':'清理 · ')+rule.name+' ('+[r.x1,r.z1]+') → ('+[r.x2,r.z2]+')'+
        (rule.days?' · 每 '+rule.days+' 天 · 基线 #'+rule.baseline+' · 下次 '+fmtTime(rule.nextRun)+' '+rule.lastResult:'');
      focus.onclick=()=>{
        centerViewOnDim({minChunkX:r.x1,maxChunkX:r.x2,minChunkZ:r.z1,maxChunkZ:r.z2});
        inspectSelection(r);
      };
      del.textContent='移除';
      del.onclick=()=>showConfirmModal('移除区域标记',rule.name+' · 仅删除策略，不删除区块',async()=>{
        await atlasPost('remove',{id:rule.id},dim); await loadAtlas();
      });
      row.append(focus,del); $('atlasRules').append(row);
    }
    showActivity(); draw();
  }

  $('atlasVisible').onchange=draw;
  $('atlasType').onchange=()=>{ $('atlasSchedule').hidden=$('atlasType').value!=='trim'; };
  $('atlasSave').onclick=async()=>{
    try {
      const mode=$('atlasType').value, name=$('atlasName').value.trim();
      const days=mode==='trim'?Number($('atlasDays').value):0;
      if (!state.selectedRect || !name) throw Error('请框选区块并填写名称');
      if (!Number.isInteger(days) || days<0 || days>3650) throw Error('周期应为 0 至 3650 的整数');
      const baseline=days?atlasRefs().from:0;
      await atlasPost('rules',{name,days,baseline,zone:{...state.selectedRect,mode}});
      $('atlasName').value=''; await loadAtlas();
    } catch(e) { toast(e.message); }
  };

  $('atlasCompare').onclick=async()=>{
    const epoch=atlas.epoch;
    try {
      const {from,to}=atlasRefs();
      $('atlasCompare').disabled=true; $('atlasExport').disabled=true;
      $('atlasSummary').textContent='正在分析地形与建设记录…';
      const report=await api('/api/atlas/compare?sparse=1&dim='+encodeURIComponent(state.dim)+'&from='+from+'&to='+to);
      if (epoch!==atlas.epoch) return;
      atlas.rows=report.rows;
      const counts=Array(9).fill(0);
      const protect=atlas.rules.filter(r=>r.zone.mode==='protect');
      const trim=atlas.rules.filter(r=>r.zone.mode==='trim');
      for (const row of atlas.rows) {
        const [x,z,k]=row;
        if (k===5 && !protect.some(r=>covers(r.zone,x,z)) && trim.some(r=>covers(r.zone,x,z))) row[2]=8;
        counts[row[2]]++;
      }
      atlas.index=regionIndex(atlas.rows);
      atlas.compared=true;
      $('atlasVisible').checked=true;
      $('atlasSummary').textContent='#'+from+' → #'+to+' · 蓝色方块编码相同 '+counts[1]+' · 紫色编码变化 '+counts[2]+
        '\n橙色初筛 '+(counts[5]+counts[8])+' · 红色拟排除 '+counts[8]+' · 解析异常 '+counts[6];
      $('atlasExport').disabled=!counts[8];
      draw();
    } catch(e) { $('atlasSummary').textContent=e.message; }
    finally { $('atlasCompare').disabled=false; }
  };
  $('atlasExport').onclick=()=>{
    const refs=atlasRefs(), dim=state.dim;
    showConfirmModal('生成清理副本',dim+' · 从 #'+refs.to+' 导出，服务器将重算全部当前区域规则。原世界不变。',async()=>{
      $('atlasExport').disabled=true;
      try {
        const result=await atlasPost('export',refs,dim);
        toast('副本已生成 '+result.path+' · 保留 '+result.retained+' 条记录',12000);
      } finally { $('atlasExport').disabled=!atlas.rows.some(row=>row[2]===8); }
    });
  };

  // Event bindings
  $('swipeSlider').oninput = (e) => {
    $('imgB').style.clipPath = `inset(0 0 0 ${e.target.value}%)`;
  };
  $('selectDim').onchange = (e) => {
    state.dim = e.target.value;
    const d = state.dimensions.find(x => x.dimension === state.dim);
    centerViewOnDim(d);
    loadChunks();
  };
  $('selectRefA').onchange = (e) => {
    state.refA = e.target.value;
    renderTimeline();
    refreshMap().catch(e => toast(e.message));
  };
  $('selectRefB').onchange = (e) => {
    state.refB = e.target.value;
    renderTimeline();
    loadChunks();
    loadDiffSummary();
  };
  $('viewModeGroup').onclick = (e) => {
    const btn = e.target.closest('button');
    if (!btn) return;
    document.querySelectorAll('#viewModeGroup button').forEach(b => b.classList.remove('active'));
    btn.classList.add('active');
    state.mode = btn.dataset.mode;
    if (state.mode === 'terrain' && state.pxPerChunk < 6) {
      state.pxPerChunk = 12;
    }
    updateLegend();
    draw();
  };
  $('btnResetView').onclick = () => {
    const d = state.dimensions.find(x => x.dimension === state.dim);
    centerViewOnDim(d);
    draw();
  };
  $('btnRefresh').onclick = () => refreshAll().catch(e => toast(e.message));
  $('btnNewBranch').onclick = async () => {
    const name = prompt('新分支名称:');
    if (!name) return;
    await api('/api/branches', { method: 'POST', body: JSON.stringify({ name, from: state.refA }) });
    toast('已创建分支 ' + name);
    refreshAll();
  };
  $('btnBackup').onclick = async () => {
    const message = prompt('快照备注 (可选):', 'web-manual') ?? '';
    await api('/api/actions/backup', { method: 'POST', body: JSON.stringify({ message, full: false }) });
    toast('已触发在线一致性快照，请稍候刷新。');
    setTimeout(refreshAll, 2500);
  };
  $('btnVerify').onclick = async () => {
    toast('正在校验仓库 SHA-256 完整性...');
    const rep = await api('/api/actions/verify', { method: 'POST', body: JSON.stringify({}) });
    toast(`校验${rep.ok ? '通过' : '失败'}: ${rep.validBlobs}/${rep.checkedBlobs} valid, corrupt=${rep.corruptBlobs}, missing=${rep.missingBlobs}`, 5000);
  };
  $('btnGc').onclick = async () => {
    const g = await api('/api/actions/gc', { method: 'POST', body: JSON.stringify({}) });
    toast(`GC 完成: 清理 ${g.deletedBlobs} 个孤立对象, 回收 ${humanBytes(g.reclaimedStoredBytes)}`, 5000);
    refreshAll();
  };
  $('btnPreviewRestore').onclick = async () => {
    if (!state.selectedRect) { toast('请先选择区块'); return; }
    const r = state.selectedRect;
    const pv = await api('/api/actions/chunk-restore', {
      method: 'POST',
      body: JSON.stringify({ ref: state.refA, dim: state.dim, x1: r.x1, z1: r.z1, x2: r.x2, z2: r.z2 })
    });
    showConfirmModal('确认热回滚区块至 #' + state.refA,
      `${pv.message}\n总区块: ${pv.totalChunks} (已加载: ${pv.loadedChunks}, 未加载: ${pv.unloadedChunks})\n` +
      `受影响玩家(将疏散至出生点): ${pv.affectedPlayers.length ? pv.affectedPlayers.join(', ') : '无'}\n` +
      `自动保护快照: ${pv.autoBackupEnabled ? '开启' : '已关闭'}`,
      async () => {
        const res = await api('/api/actions/chunk-restore', { method: 'POST', body: JSON.stringify({ confirmToken: pv.token }) });
        toast(res.message, 5000);
        setTimeout(refreshAll, 1500);
      });
  };
  $('btnPreviewReset').onclick = async () => {
    if (!state.selectedRect) { toast('请先选择区块'); return; }
    const r = state.selectedRect;
    const pv = await api('/api/actions/chunk-reset', {
      method: 'POST',
      body: JSON.stringify({ dim: state.dim, x1: r.x1, z1: r.z1, x2: r.x2, z2: r.z2 })
    });
    showConfirmModal('确认删区重置（重新生成地形）',
      `${pv.message}\n总区块: ${pv.totalChunks} (已加载: ${pv.loadedChunks}, 未加载: ${pv.unloadedChunks}, 强加载: ${pv.forceLoadedChunks})\n` +
      `受影响玩家(将疏散至出生点): ${pv.affectedPlayers.length ? pv.affectedPlayers.join(', ') : '无'}\n` +
      `自动保护快照: ${pv.autoBackupEnabled ? '开启' : '已关闭'}`,
      async () => {
        const res = await api('/api/actions/chunk-reset', { method: 'POST', body: JSON.stringify({ confirmToken: pv.token }) });
        toast(res.message, 5000);
      });
  };

  // Canvas interactions
  let moved = false;
  canvas.addEventListener('mousedown', e => {
    moved = false;
    const rect = canvas.getBoundingClientRect();
    const sx = e.clientX - rect.left, sy = e.clientY - rect.top;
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
  window.addEventListener('mousemove', e => {
    const rect = canvas.getBoundingClientRect();
    const sx = e.clientX - rect.left, sy = e.clientY - rect.top;
    const [wx, wz] = screenToWorld(sx, sy);
    const cx = Math.floor(wx), cz = Math.floor(wz);
    if (sx >= 0 && sy >= 0 && sx <= rect.width && sy <= rect.height) {
      $('hudCoords').textContent = `Chunk (${cx}, ${cz}) | Block (${cx * 16}, ${cz * 16}) | Zoom ${state.pxPerChunk.toFixed(1)}px`;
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
  window.addEventListener('mouseup', e => {
    if (state.selecting) {
      state.selecting = false;
      const r = {
        x1: Math.min(state.selStart[0], state.selEnd[0]),
        z1: Math.min(state.selStart[1], state.selEnd[1]),
        x2: Math.max(state.selStart[0], state.selEnd[0]),
        z2: Math.max(state.selStart[1], state.selEnd[1])
      };
      inspectSelection(r);
    } else if (state.dragging) {
      state.dragging = false;
      if (!moved && e.target === canvas) {
        const rect = canvas.getBoundingClientRect();
        const [wx, wz] = screenToWorld(e.clientX - rect.left, e.clientY - rect.top);
        const cx = Math.floor(wx), cz = Math.floor(wz);
        inspectSelection({ x1: cx, z1: cz, x2: cx, z2: cz });
      }
    }
  });
  canvas.addEventListener('wheel', e => {
    e.preventDefault();
    const bounds = canvas.getBoundingClientRect();
    const x = e.clientX - bounds.left, y = e.clientY - bounds.top;
    const [wx,wz] = screenToWorld(x,y);
    const factor = e.deltaY < 0 ? 1.25 : 0.8;
    state.pxPerChunk = Math.max(0.02, Math.min(40, state.pxPerChunk * factor));
    const [afterX,afterZ] = screenToWorld(x,y);
    state.camX += wx-afterX;
    state.camZ += wz-afterZ;
    draw();
  }, { passive: false });

  function escapeHtml(s) {
    return String(s).replace(/[&<>"']/g, c => ({ '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;' }[c]));
  }

  window.addEventListener('resize', resizeCanvas);
  resizeCanvas();
  refreshAll().catch(e => toast('初始化失败: ' + e.message, 6000));
})();
