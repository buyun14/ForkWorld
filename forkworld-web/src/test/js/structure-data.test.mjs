import { test } from 'node:test';
import assert from 'node:assert/strict';
import { exportRecords, labRecords } from '../../main/resources/web/js/map/structure-data.js';

test('isolated results stay separate and reject invalid coordinates or dimensions', () => {
  const dim = 'unbound:io';
  const entry = {id:'unbound:io_loki_bell',x1:1649,x2:1679,y1:97,y2:128,z1:1329,z2:1359};
  const file = exportRecords([{...entry,seed:'private'}],dim,2);
  assert.equal(file.starts[0].seed,undefined);
  const [lab] = labRecords(file,dim);
  assert.equal(lab.x,1664);
  assert.equal(lab.z,1344);
  assert.equal(lab.lab,true);
  assert.throws(() => labRecords(file,'unbound:europa'));
  assert.throws(() => labRecords({...file,starts:Array(513).fill(entry)},dim));
  for (const x1 of [undefined,'0',-30000001,1680]) {
    assert.throws(() => labRecords({...file,starts:[{...entry,x1}]},dim));
  }
});
