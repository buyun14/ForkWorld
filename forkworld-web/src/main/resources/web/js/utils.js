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

// Group by physical slot for worn items and by storage identity for portable inventories.
export function playerGroups(profile = {}) {
  const groups = new Map();
  const bags = new Map();
  const add = (key, name, slots, mode = 'readonly') => {
    const items = new Map(slots.map(({slot, item}) => [slot, item?.id ? item : null]));
    groups.set(key, {name, items, mode});
    for (const [slot, item] of items) {
      if (mode === 'storage' || !item?.id.startsWith('sophisticatedbackpacks:')) continue;
      const location = name + ' ' + slot;
      const id = item.storageId || 'unlinked-' + key + '-' + slot;
      if (!bags.has(id)) bags.set(id, {item, locations: []});
      bags.get(id).locations.push(location);
    }
  };
  const indexed = (items) => items.map((item, slot) => ({slot, item}));
  const layout = slotLayout(profile.Inventory, profile.EnderItems);
  const gear = profile.equipment;
  const labels = {head:'头部', chest:'胸部', legs:'腿部', feet:'脚部', offhand:'副手', body:'身体', saddle:'鞍'};
  const legacy = [...layout.armor, layout.offhand];
  add('gear', '装备与副手', Object.entries(labels).flatMap(([key, slot], i) => {
    if (i >= 5 && !gear?.[key]) return [];
    return [{slot, item: gear?.[key] ?? legacy[i]?.item}];
  }));
  const types = {head:'头饰', necklace:'项链', back:'背部', ring:'戒指', belt:'腰带', curio:'通用', hands:'手部',
    bracelet:'手镯', charm:'护符', body:'身体', feet:'脚部'};
  for (const [key, slots] of Object.entries(profile.curios || {})) {
    const [type, cosmetic] = key.split(':');
    add('curio-' + key, '饰品 · ' + (Object.hasOwn(types, type) ? types[type] : type) + (cosmetic ? ' · 外观' : ''), indexed(slots));
  }
  add('main', '主物品栏', layout.main, 'inventory');
  add('hotbar', '快捷栏', layout.hotbar, 'inventory');
  if (layout.extraInv.length) add('extra', '其他槽位', layout.extraInv, 'inventory');
  add('ender', '末影箱', [...layout.ender, ...layout.extraEnder], 'ender');
  for (const [id, {item, locations}] of bags) {
    const bag = profile.backpacks?.[id];
    const key = 'bag-' + id;
    add(key, '精妙背包', indexed(bag?.inventory || []), 'storage');
    Object.assign(groups.get(key), {item, location: locations.join('、'),
      warning: !Array.isArray(bag?.inventory) ? profile.storageError || '无对应存储记录，内容未知' : ''});
    if (bag?.upgrades?.length) add(key + '-upgrades', '升级槽', indexed(bag.upgrades), 'storage');
  }
  return groups;
}

// An item ID is not an identity. Only suggest a move for unambiguous, equal-size stacks.
export function possibleMoves(before, after) {
  function unique(groups) {
    const seen = new Map();
    for (const [key, group] of groups) {
      for (const [slot, stack] of group.items) {
        if (!stack) continue;
        const id = stack.storageId || stack.id;
        seen.set(id, seen.has(id) ? null : {
          id: stack.id, count: stack.count ?? stack.Count ?? 1, key, slot,
          label: (group.item?.id || group.name) + ' ' + slot,
        });
      }
    }
    return seen;
  }
  const target = unique(after);
  const result = [];
  for (const [id, a] of unique(before)) {
    const b = target.get(id);
    if (!a || !b || a.count !== b.count || a.id !== b.id || (a.key === b.key && a.slot === b.slot)) continue;
    result.push({id: a.id, from: a.label, to: b.label});
  }
  return result;
}
