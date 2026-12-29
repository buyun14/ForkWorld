import { test } from 'node:test';
import assert from 'node:assert/strict';
import { encodeHash, decodeHash } from '../../main/resources/web/js/utils.js';
import { tileIndex, visibleTiles, parentIndex, tileKey } from '../../main/resources/web/js/map/terrain.js';

const row = (x, z, status = 0) => [x, z, 10, 0, status];
const refs = ['10', '11'];

test('swipe clips both snapshots and handles a divider exactly on a negative tile edge', () => {
  const index = tileIndex([row(-32, 0), row(-1, 0)]);
  const plan = (cut) => visibleTiles(index, refs, 'dim', 320, 160, -16, 8, 10, cut, true);
  assert.deepEqual(plan(160).map(t => t.key), ['10|dim|-2|0', '11|dim|-1|0']);
  assert.equal(plan(161).length, 3);
  assert.ok(plan(0).every(t => t.side === 1));
  assert.ok(plan(320).every(t => t.side === 0));
});

test('empty space and changes absent on one side do not issue requests', () => {
  const index = tileIndex([row(-1, 0, 3), row(16, 0, 1), row(32, 0, 1), row(33, 0, 3)]);
  const plan = visibleTiles(index, refs, 'dim', 1024, 256, 16, 8, 16, 1024, false);
  assert.deepEqual(plan.map(t => t.key).sort(), ['10|dim|-1|0', '10|dim|2|0', '11|dim|1|0', '11|dim|2|0']);
});

test('center loads first and a comparison does not change the base key', () => {
  const index = tileIndex([row(-16, 0), row(0, 0), row(16, 0)]);
  const plan = (ids) => visibleTiles(index, ids, 'dim', 768, 256, 8, 8, 16, 768, false);
  assert.equal(plan(['10'])[0].key, '10|dim|0|0');
  assert.equal(plan(refs)[0].key, plan(['10'])[0].key);
  assert.equal(plan(refs)[1].key, '11|dim|0|0');
});

test('LOD parents preserve signed positions and isolate height and dimension', () => {
  const child = tileIndex([row(-1, -1, 1), row(-32, -32, 3), row(31, 31)]);
  const parent = parentIndex(child);
  assert.equal(parent.get('-1,-1'), 3);
  assert.equal(parent.get('0,0'), 3);
  const [tile] = visibleTiles(parent, ['10'], 'dim', 256, 256, -16, -16, 8, 256, false, 1, -12);
  assert.equal(tile.tx, -1);
  assert.equal(tile.x, 0);
  assert.equal(tile.size, 256);
  assert.notEqual(tile.key, tileKey('10', 'dim', -1, -1, 1));
  assert.notEqual(tile.key, tileKey('10', 'dim', -1, -1, 0, -12));
  assert.notEqual(tile.key, tileKey('10', 'other', -1, -1, 1, -12));
});

test('shared terrain views retain zero and negative ceilings, auto omits y', () => {
  for (const y of [0, -52, 128]) assert.equal(decodeHash(encodeHash({page: 'map', y})).y, y);
  assert.equal(decodeHash(encodeHash({page: 'map', y: null})).y, undefined);
});
