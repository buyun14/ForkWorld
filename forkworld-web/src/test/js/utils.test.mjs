// Run with node --test forkworld-web/src/test/js/utils.test.mjs
import { test } from 'node:test';
import assert from 'node:assert/strict';
import {
  decodeHash,
  encodeHash,
  gfsPreview,
  parseCoords,
  regionIndex,
  slotLayout, playerGroups, possibleMoves,
  visibleRegions,
} from '../../main/resources/web/js/utils.js';

test('parseCoords parses X Z and X Y Z including negative values', () => {
  assert.deepEqual(parseCoords('-830 78 -240'), { bx: -830, bz: -240, cx: -52, cz: -15 });
  assert.deepEqual(parseCoords('16, 32'), { bx: 16, bz: 32, cx: 1, cz: 2 });
  assert.deepEqual(parseCoords('16，-1'), { bx: 16, bz: -1, cx: 1, cz: -1 });
  assert.equal(parseCoords('onlyone'), null);
  assert.equal(parseCoords('1 2 3 4'), null);
  assert.equal(parseCoords('99999999 0'), null);
  assert.equal(parseCoords('abc def'), null);
});

test('regionIndex and visibleRegions return intersecting chunks', () => {
  const rows = [
    [0, 0, 100],
    [31, 31, 200],
    [32, 0, 300],
    [-1, -1, 400],
  ];
  const idx = regionIndex(rows);
  assert.equal(idx.size, 3);
  const hit = [];
  // Viewport around origin with ppc=1, width=20, height=20
  visibleRegions(idx, 10, 10, 20, 20, 1, (r) => hit.push([r[0], r[1]]));
  assert.deepEqual(hit.sort(), [
    [-1, -1],
    [0, 0],
    [31, 31],
  ]);
});

test('gfsPreview mirrors branch head, tags, UTC buckets, cap, and unlimited', () => {
  const hour = 3600 * 1000;
  const base = Date.UTC(2026, 5, 10, 12, 0, 0);
  const snaps = [
    { id: 5, branch: 'main', createdAtMillis: base, tags: [] },
    { id: 4, branch: 'main', createdAtMillis: base - 10 * 60 * 1000, tags: [] }, // same hour
    { id: 3, branch: 'main', createdAtMillis: base - 2 * hour, tags: ['release'] }, // tagged
    { id: 2, branch: 'main', createdAtMillis: base - 3 * hour, tags: [] }, // different hour
    { id: 1, branch: 'main', createdAtMillis: base - 30 * hour, tags: [] }, // different day
  ];
  const branches = [{ name: 'main', headSnapshotId: 5 }];

  // Unlimited + no cap keeps all
  const unlim = gfsPreview(snaps, branches, { latest: 0, hourly: 0, daily: 0, weekly: 0 }, 0);
  assert.equal(unlim.keep, 5);
  assert.equal(unlim.prune, 0);

  // latest=1, hourly=1, daily=1, weekly=0
  // #5: protected (branch head), also counts as latest/hour/day bucket
  // #4: same hour/day -> prune
  // #3: protected (tag)
  // #2: same day, hourly full -> prune
  // #1: same week, daily full -> prune
  const res = gfsPreview(snaps, branches, { latest: 1, hourly: 1, daily: 1, weekly: 0 }, 0);
  assert.equal(res.entries.get(5).keep, true);
  assert.equal(res.entries.get(4).keep, false);
  assert.equal(res.entries.get(3).keep, true);
  assert.equal(res.entries.get(3).reason, '标签');
  assert.equal(res.entries.get(2).keep, false);
  assert.equal(res.entries.get(1).keep, false);
  assert.equal(res.keep, 2);
  assert.equal(res.prune, 3);

  // Branch cap=2 marks non-protected items at index >= 2 as prune
  const capped = gfsPreview(snaps, branches, { latest: 0, hourly: 0, daily: 0, weekly: 0 }, 2);
  assert.equal(capped.entries.get(5).keep, true);
  assert.equal(capped.entries.get(4).keep, true);
  assert.equal(capped.entries.get(3).keep, true); // tag protects even past cap
  assert.equal(capped.entries.get(2).keep, false);
  assert.equal(capped.entries.get(2).reason, '超出分支上限');
  assert.equal(capped.entries.get(1).keep, false);
});

test('slotLayout groups armor, unsigned offhand 150, signed -106, main, hotbar, and ender', () => {
  const layout = slotLayout(
    [
      { Slot: 103, id: 'minecraft:diamond_helmet' },
      { Slot: 150, id: 'minecraft:shield' },
      { Slot: 9, id: 'minecraft:stone' },
      { Slot: 0, id: 'minecraft:diamond_sword' },
      { Slot: 200, id: 'mod:trinket' },
    ],
    [
      { Slot: 2, id: 'minecraft:ender_pearl' },
      { Slot: 30, id: 'mod:extra_ender' },
    ],
  );
  assert.equal(layout.armor[0].slot, 103);
  assert.equal(layout.armor[0].item.id, 'minecraft:diamond_helmet');
  assert.equal(layout.offhand.slot, 150);
  assert.equal(layout.offhand.item.id, 'minecraft:shield');
  assert.equal(layout.main[0].item.id, 'minecraft:stone');
  assert.equal(layout.hotbar[0].item.id, 'minecraft:diamond_sword');
  assert.equal(layout.extraInv.length, 1);
  assert.equal(layout.extraInv[0].slot, 200);
  assert.equal(layout.ender[2].item.id, 'minecraft:ender_pearl');
  assert.equal(layout.extraEnder[0].slot, 30);

  const signed = slotLayout([{ Slot: -106, id: 'minecraft:totem_of_undying' }], []);
  assert.equal(signed.offhand.slot, -106);
  assert.equal(signed.offhand.item.id, 'minecraft:totem_of_undying');
});

test('encodeHash and decodeHash round-trip cleanly', () => {
  const hash = encodeHash({
    page: 'map',
    a: 12,
    b: 10,
    dim: 'minecraft:overworld',
    x: -10.5,
    z: 24,
    zoom: 12.25,
    mode: 'swipe',
  });
  assert.ok(hash.startsWith('#/map?'));
  const decoded = decodeHash(hash);
  assert.deepEqual(decoded, {
    page: 'map',
    a: '12',
    b: '10',
    dim: 'minecraft:overworld',
    x: -10.5,
    z: 24,
    zoom: 12.25,
    mode: 'swipe',
  });
  assert.equal(decodeHash('#/unknown?a=1'), null);
  assert.equal(decodeHash(''), null);
});

test('equipment swap and Curios storage are searchable without aliasing inventory slots', () => {
  const chest = {id: 'minecraft:netherite_chestplate'};
  const wing = {id: 'minecraft:elytra'};
  const bag = {id: 'sophisticatedbackpacks:gold_backpack', storageId: 'a'};
  const base = playerGroups({Inventory:[{...chest,Slot:4}], equipment:{chest:wing}});
  const target = playerGroups({
    Inventory:[{...wing,Slot:4}], equipment:{chest},
    curios:{back:[{},bag], 'ring:cosmetic':[{}, {id:'mod:ring'}]},
    backpacks:{a:{inventory:[{}, {id:'mod:ore'}], upgrades:[{id:'mod:upgrade'}]}},
  });
  assert.equal(target.get('gear').items.get('胸部'), chest);
  assert.equal(target.get('curio-back').items.get(1), bag);
  assert.equal(target.get('curio-ring:cosmetic').items.get(1).id, 'mod:ring');
  assert.equal(target.get('bag-a').items.get(1).id, 'mod:ore');
  assert.equal(target.get('bag-a-upgrades').items.get(0).id, 'mod:upgrade');
  assert.equal(possibleMoves(base,target).length, 2);
  assert.ok(playerGroups({curios:{back:[bag]}}).get('bag-a').warning);
  assert.equal(playerGroups({Inventory:[{...wing,Slot:102}]}).get('gear').items.get('胸部').id, wing.id);
  assert.equal(possibleMoves(base,playerGroups({Inventory:[{...wing,Slot:2},{...wing,Slot:3}]})).length,0);
});
