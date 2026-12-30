// Run with node --test forkworld-web/src/test/js/names.test.cjs
const { test } = require('node:test');
const assert = require('node:assert/strict');
const { readFileSync } = require('node:fs');
const { join } = require('node:path');
const { runInNewContext } = require('node:vm');
const source = readFileSync(join(__dirname, '../../main/resources/web/names.js'), 'utf8');
const registry = () => runInNewContext(source + '\nForkWorldNames');

test('registry type isolation, Chinese priority and ID fallback', () => {
  const names = registry();
  names.ingest({'item.test.key':'钥匙', 'dimension.test.key':'钥匙世界', 'entity.test.key':'精灵'});
  names.ingest({names:{'test:key':'Key','minecraft:cobblestone':'Cobblestone'}});
  assert.equal(names.label('item','test:key'), '钥匙 · test:key');
  assert.equal(names.name('dimension','test:key'), '钥匙世界');
  assert.equal(names.name('entity','test:key'), '精灵');
  assert.equal(names.label('component','test:key'), 'test:key');
  assert.equal(names.name('item','minecraft:cobblestone'), '圆石');
});

test('catalog storage retains aliases and omits icons', () => {
  const a = registry(), b = registry();
  a.ingest({'planet.test.a.b':'行星', 'data_component_type.test.power':'能量'});
  a.ingest({dimensions:{'unbound:moon':'月面'}, icons:{'test:a':'unused'}});
  const saved = a.exportNames();
  assert.equal(saved.icons, undefined);
  b.ingest(saved);
  assert.equal(b.name('dimension','test:a/b'), '行星');
  assert.equal(b.name('component','test:power'), '能量');
  assert.equal(b.name('dimension','unbound:moon'), '月面');
  b.clear();
  assert.equal(b.name('dimension','unbound:moon'), '月球');
  assert.equal(b.count(), 0);
});

test('structure names are scoped and preserved on export', () => {
  const names = registry();
  names.ingest({'structure.test.bell.name':'测试钟'});
  assert.equal(names.name('structure','unbound:io_loki_bell'),'洛基之钟');
  assert.equal(names.exportNames().structures['test:bell'],'测试钟');
  assert.equal(names.name('item','test:bell'),undefined);
});
