// Pure, DOM-free helpers shared by the Web UI and Node unit tests.

export function esc(s) {
  return String(s ?? '').replace(
    /[&<>"']/g,
    (c) => ({ '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;' })[c],
  );
}

export function humanBytes(b) {
  if (!b || b < 1024) return (b || 0) + ' B';
  const k = b / 1024;
  if (k < 1024) return k.toFixed(1) + ' KiB';
  const m = k / 1024;
  if (m < 1024) return m.toFixed(2) + ' MiB';
  return (m / 1024).toFixed(2) + ' GiB';
}

export function fmtTime(ms) {
  if (!ms) return '—';
  const d = new Date(ms);
  return d.toLocaleString('zh-CN', { hour12: false });
}

export function parseCoords(input) {
  const parts = String(input ?? '')
    .trim()
    .split(/[，,\s]+/)
    .filter(Boolean)
    .map(Number);
  if (
    ![2, 3].includes(parts.length) ||
    parts.some((n) => !Number.isFinite(n) || Math.abs(n) >= 30000000)
  ) {
    return null;
  }
  const bx = parts[0];
  const bz = parts.at(-1);
  return { bx, bz, cx: Math.floor(bx / 16), cz: Math.floor(bz / 16) };
}

export function regionIndex(rows) {
  const buckets = new Map();
  for (const row of rows || []) {
    const x = Math.floor(row[0] / 32);
    const z = Math.floor(row[1] / 32);
    const key = x + ',' + z;
    let bucket = buckets.get(key);
    if (!bucket) buckets.set(key, (bucket = { x, z, rows: [] }));
    bucket.rows.push(row);
  }
  return buckets;
}

export function visibleRegions(index, ox, oz, w, h, ppc, visit) {
  if (!index?.size) return;
  const left = Math.floor((-ox / ppc - 1) / 32);
  const top = Math.floor((-oz / ppc - 1) / 32);
  const right = Math.floor((w - ox) / ppc / 32);
  const bottom = Math.floor((h - oz) / ppc / 32);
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

function utcDayOfYear(date) {
  const start = Date.UTC(date.getUTCFullYear(), 0, 0);
  const current = Date.UTC(date.getUTCFullYear(), date.getUTCMonth(), date.getUTCDate());
  return Math.floor((current - start) / 86400000);
}

function isoWeekKey(date) {
  const d = new Date(Date.UTC(date.getUTCFullYear(), date.getUTCMonth(), date.getUTCDate()));
  const dayNum = d.getUTCDay() || 7;
  d.setUTCDate(d.getUTCDate() + 4 - dayNum);
  const yearStart = new Date(Date.UTC(d.getUTCFullYear(), 0, 1));
  const week = Math.ceil((((d - yearStart) / 86400000) + 1) / 7);
  return d.getUTCFullYear() + '-W' + week;
}

/**
 * Mirror of ForkWorldRepository.pruneBatch GFS retention logic (UTC buckets).
 * Expects snapshots ordered newest-first (id DESC).
 */
export function gfsPreview(snaps, branches = [], policy = {}, cap = 0) {
  const entries = new Map();
  let keepCount = 0;
  let pruneCount = 0;
  if (!Array.isArray(snaps) || !snaps.length) {
    return { entries, keep: 0, prune: 0 };
  }

  const keepLatest = Number(policy.latest ?? policy.keepLatest ?? 0) || 0;
  const keepHourly = Number(policy.hourly ?? policy.keepHourly ?? 0) || 0;
  const keepDaily = Number(policy.daily ?? policy.keepDaily ?? 0) || 0;
  const keepWeekly = Number(policy.weekly ?? policy.keepWeekly ?? 0) || 0;
  const branchCap = Number(cap) || 0;
  const unlimited = keepLatest <= 0 && keepHourly <= 0 && keepDaily <= 0 && keepWeekly <= 0;

  if (unlimited && branchCap <= 0) {
    for (const s of snaps) {
      entries.set(s.id, { keep: true, reason: '无限制' });
      keepCount++;
    }
    return { entries, keep: keepCount, prune: 0 };
  }

  const protectedReasons = new Map();
  const branchHeads = new Set();
  for (const b of branches || []) {
    if (b.headSnapshotId != null) branchHeads.add(b.headSnapshotId);
  }
  protectedReasons.set(snaps[0].id, '最新头');
  for (const s of snaps) {
    if (branchHeads.has(s.id)) protectedReasons.set(s.id, '分支头');
    else if (Array.isArray(s.tags) && s.tags.length > 0 && !protectedReasons.has(s.id)) {
      protectedReasons.set(s.id, '标签');
    }
  }

  const keepReasons = new Map();
  for (let i = 0; i < Math.min(keepLatest, snaps.length); i++) {
    keepReasons.set(snaps[i].id, '最新');
  }

  const hourlyBuckets = new Set();
  const dailyBuckets = new Set();
  const weeklyBuckets = new Set();
  for (const s of snaps) {
    const dt = new Date(s.createdAtMillis);
    const doy = utcDayOfYear(dt);
    const hourKey = dt.getUTCFullYear() + '-' + doy + '-' + dt.getUTCHours();
    const dayKey = dt.getUTCFullYear() + '-' + doy;
    const weekKey = isoWeekKey(dt);
    if (hourlyBuckets.size < keepHourly && !hourlyBuckets.has(hourKey)) {
      hourlyBuckets.add(hourKey);
      if (!keepReasons.has(s.id)) keepReasons.set(s.id, '小时');
    }
    if (dailyBuckets.size < keepDaily && !dailyBuckets.has(dayKey)) {
      dailyBuckets.add(dayKey);
      if (!keepReasons.has(s.id)) keepReasons.set(s.id, '天');
    }
    if (weeklyBuckets.size < keepWeekly && !weeklyBuckets.has(weekKey)) {
      weeklyBuckets.add(weekKey);
      if (!keepReasons.has(s.id)) keepReasons.set(s.id, '周');
    }
  }

  for (let i = 0; i < snaps.length; i++) {
    const s = snaps[i];
    if (protectedReasons.has(s.id)) {
      entries.set(s.id, { keep: true, reason: protectedReasons.get(s.id) });
      keepCount++;
    } else if (branchCap > 0 && i >= branchCap) {
      entries.set(s.id, { keep: false, reason: '超出分支上限' });
      pruneCount++;
    } else if (!unlimited && !keepReasons.has(s.id)) {
      entries.set(s.id, { keep: false, reason: '可清理' });
      pruneCount++;
    } else {
      entries.set(s.id, { keep: true, reason: keepReasons.get(s.id) || '保留' });
      keepCount++;
    }
  }
  return { entries, keep: keepCount, prune: pruneCount };
}

/**
 * Group Minecraft inventory / ender chest slots into visual layout buckets.
 * Note: PlayerPreview converts signed byte -106 (offhand) to unsigned 150.
 */
export function slotLayout(inventoryItems = [], enderItems = []) {
  const invMap = new Map();
  for (const item of inventoryItems || []) {
    if (Number.isInteger(item?.Slot)) invMap.set(item.Slot, item);
  }
  const armorSlots = [103, 102, 101, 100];
  const offhandSlot = invMap.has(150) ? 150 : invMap.has(-106) ? -106 : 150;
  const mainSlots = Array.from({ length: 27 }, (_, i) => 9 + i);
  const hotbarSlots = Array.from({ length: 9 }, (_, i) => i);
  const knownInv = new Set([...armorSlots, 150, -106, ...mainSlots, ...hotbarSlots]);
  const extraInv = [...invMap.keys()].filter((s) => !knownInv.has(s)).sort((a, b) => a - b);

  const enderMap = new Map();
  for (const item of enderItems || []) {
    if (Number.isInteger(item?.Slot)) enderMap.set(item.Slot, item);
  }
  const enderSlots = Array.from({ length: 27 }, (_, i) => i);
  const extraEnder = [...enderMap.keys()].filter((s) => s < 0 || s >= 27).sort((a, b) => a - b);

  return {
    armor: armorSlots.map((slot) => ({ slot, item: invMap.get(slot) || null })),
    offhand: { slot: offhandSlot, item: invMap.get(offhandSlot) || null },
    main: mainSlots.map((slot) => ({ slot, item: invMap.get(slot) || null })),
    hotbar: hotbarSlots.map((slot) => ({ slot, item: invMap.get(slot) || null })),
    extraInv: extraInv.map((slot) => ({ slot, item: invMap.get(slot) || null })),
    ender: enderSlots.map((slot) => ({ slot, item: enderMap.get(slot) || null })),
    extraEnder: extraEnder.map((slot) => ({ slot, item: enderMap.get(slot) || null })),
  };
}

export function encodeHash(params = {}) {
  const page = params.page || 'home';
  const q = new URLSearchParams();
  for (const key of ['a', 'b', 'dim', 'x', 'z', 'y', 'zoom', 'mode', 'player']) {
    const v = params[key];
    if (v !== undefined && v !== null && v !== '') {
      q.set(key, String(v));
    }
  }
  const str = q.toString();
  return '#/' + encodeURIComponent(page) + (str ? '?' + str : '');
}

export function decodeHash(hash) {
  const raw = String(hash ?? '').replace(/^#\/?/, '');
  if (!raw) return null;
  const qIdx = raw.indexOf('?');
  const pageRaw = qIdx >= 0 ? raw.slice(0, qIdx) : raw;
  const page = decodeURIComponent(pageRaw);
  const allowedPages = new Set(['home', 'snaps', 'map', 'players', 'environment', 'tasks']);
  if (!allowedPages.has(page)) return null;
  const out = { page };
  if (qIdx >= 0) {
    const q = new URLSearchParams(raw.slice(qIdx + 1));
    for (const key of ['a', 'b', 'dim', 'mode', 'player']) {
      const v = q.get(key);
      if (v) out[key] = v;
    }
    for (const key of ['x', 'z', 'y', 'zoom']) {
      const v = q.get(key);
      if (v !== null && v !== '') {
        const n = Number(v);
        if (Number.isFinite(n)) out[key] = n;
      }
    }
  }
  return out;
}
