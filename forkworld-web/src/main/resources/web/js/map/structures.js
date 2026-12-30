import { labRecords, exportRecords } from './structure-data.js';
import { $, state } from '../state.js';
import { api } from '../api.js';
import { names } from '../catalog.js';
import { isBusy } from '../tasks.js';
import { toast } from '../ui.js';

let hooks, request, selected, key, notice = '';
let live = [], lab = [], starts = [], landmarks = [], grid = [], rows = [], next = 0;
const context = () => [state.refA, state.dim].join('|');
const title = s => names.name('structure',s.id) || s.name || s.id;
const distance = s => Math.round(Math.hypot(s.x - state.camX*16, s.z - state.camZ*16));
const status = text => { $('structureState').textContent = text; };

export function clearStructures() {
  request?.abort();
  request = selected = key = null;
  live = [];
  lab = [];
  $('liveAnswer').textContent = '';
  $('liveActions').replaceChildren();
  if (registry?.[state.dim]) { $('liveDimension').value = state.dim; filterLive(); }
  $('structureForget').hidden = true;
  $('structureExport').disabled = true;
  starts = []; landmarks = []; grid = []; rows = [];
  next = 0;
  notice = '';
  $('structureResults').replaceChildren();
  $('structureMore').hidden = $('structureGrid').hidden = $('structureCopy').hidden = true;
  status('');
}

export function updateStructures() {
  if (!hooks) return;
  if (key && key !== context()) clearStructures();
  const disabled = !hooks.isMapReady() || isBusy() || !!request;
  for (const id of ['structureLoad','structureMore','structurePredict']) $(id).disabled = disabled;
  const r = state.selectedRect;
  $('structureCheck').disabled = disabled || !r || (r.x2-r.x1+1)*(r.z2-r.z1+1)>16;
  $('structureCheck').textContent = request ? '取消请求' : '补查选区';
  if (request) $('structureCheck').disabled = false;
}

async function copy(text) {
  try {
    await navigator.clipboard.writeText(text);
    toast('已复制');
  } catch {
    const field = $('structureCopy');
    field.value = text;
    field.hidden = false;
    field.select();
    toast('按 Ctrl+C 复制');
  }
}

function button(label, action) {
  const el = document.createElement('button');
  el.type = 'button';
  el.textContent = label;
  el.onclick = action;
  return el;
}

function render() {
  const q = $('structureQuery').value.trim().toLowerCase();
  $('structureForget').hidden = !lab.length;
  $('structureExport').disabled = starts.length === 0;
  const hits = [...live, ...starts, ...lab, ...landmarks, ...grid]
    .filter(s => (title(s)+' '+s.id).toLowerCase().includes(q))
    .sort((a,b) => distance(a)-distance(b));
  rows = hits.slice(0,40);
  if (!rows.includes(selected)) selected = null;
  const list = $('structureResults');
  list.replaceChildren();
  $('structureCopy').hidden = true;
  $('structureMore').hidden = !next;
  status([notice, '快照 A #'+state.refA+' · 已加载 '+starts.length+' 条记录'+(next?'（还有更多）':''),
    '匹配 '+hits.length+' 条 · 按查询时距地图中心排序，最多显示 40 条',
    lab.length ? '紫色为外部对照，不能证明当前存档已生成。' : '',
    grid.length || landmarks.length ? '地标和候选来自当前配置，未经地形验证。' : '',
    rows.some(s => s.y2 != null && !s.lab) ? '传送命令指向结构上方，复制后请先检查高度和飞行状态。' : ''].filter(Boolean).join('\n'));
  for (const s of rows) {
    const card = document.createElement('article');
    const name = document.createElement('b'), info = document.createElement('small'), desc = document.createElement('small');
    name.textContent = title(s);
    info.textContent = s.id;
    desc.textContent = s.kind+' · '+s.x+', '+s.z+' · '+distance(s)+' 格'+(s.y2 != null ? ' · Y '+s.y1+'…'+s.y2 : '');
    const tools = document.createElement('div');
    tools.className = 'row';
    tools.append(button('定位', () => {
      selected = s;
      for (const item of list.children) item.toggleAttribute('data-selected',item === card);
      hooks.focus(s.x,s.z);
    }), button('复制坐标', () => copy(s.x+' '+s.z)));
    if (!s.lab && s.y2 != null) tools.append(button('复制传送', () =>
      copy('/execute in '+state.dim+' run tp @s '+s.x+' '+(s.y2+3)+' '+s.z)));
    card.toggleAttribute('data-selected',selected === s);
    card.append(name,info,desc,tools);
    list.append(card);
  }
  hooks.draw();
}

async function load(mode) {
  if (request || !hooks.isMapReady() || isBusy()) return;
  const token = new AbortController();
  request = token;
  key = context();
  const params = new URLSearchParams({ref:state.refA,dim:state.dim});
  const url = () => '/api/map/structures?'+params;
  updateStructures();
  status('正在查询…');
  notice = '';
  try {
    if (mode === 'predict') {
      const id = $('structureType').value;
      params.set('predict',id);
      params.set('x',Math.floor(state.camX*16));
      params.set('z',Math.floor(state.camZ*16));
      const data = await api(url(),{signal:token.signal});
      if (request !== token || key !== context()) return;
      $('structureQuery').value = id;
      grid = data.map(s => ({...s,kind:'网格候选'}));
    } else {
      if (mode === 'check') {
        for (const [k,v] of Object.entries(state.selectedRect)) params.set(k,v);
        const result = await api(url(),{method:'POST',headers:{'X-ForkWorld-Structures':'1'},signal:token.signal});
        if (request !== token) return;
        notice = '读取 '+result.chunks+' 块 · 跳过 '+result.skipped+' · 找到 '+result.starts+' 个起点';
      }
      if (mode === 'more') params.set('cursor',next);
      const data = await api(url(),{signal:token.signal});
      if (request !== token || key !== context()) return;
      if (mode !== 'more') { starts = []; grid = []; selected = null; }
      next = data.next;
      for (const s of data.starts) starts.push({...s,kind:'快照记录',x:Math.floor((s.x1+s.x2)/2),z:Math.floor((s.z1+s.z2)/2)});
      landmarks = data.landmarks.filter(p => !starts.some(s => s.id===p.id && p.x>=s.x1 && p.x<=s.x2 && p.z>=s.z1 && p.z<=s.z2))
        .map(p => ({...p,kind:'固定地标'}));
      $('structureGrid').hidden = !data.types.length;
      if (mode !== 'more') $('structureType').replaceChildren(...data.types.map(id => new Option(names.label('structure',id),id)));
    }
    render();
  } catch (e) {
    if (request === token) status(token.signal.aborted ? '已取消等待' : e.message);
  } finally {
    if (request === token) { request = null; updateStructures(); }
  }
}

let registry, locating = false;
async function loadRegistry() {
  if (registry || !state.online) return;
  try {
    registry = await api('/api/map/locator');
    const dims = Object.keys(registry).filter(d => registry[d].length);
    if (!dims.length) return;
    $('liveLocator').hidden = false;
    $('liveDimension').replaceChildren(...dims.map(d => new Option(names.label('dimension',d),d)));
    if (registry[state.dim]?.length) $('liveDimension').value = state.dim;
    filterLive();
  } catch (e) { toast(e.message); }
}

function filterLive() {
  const q = $('liveFilter').value.trim().toLowerCase();
  const ids = (registry?.[$('liveDimension').value] || []).filter(id => names.label('structure',id).toLowerCase().includes(q));
  $('liveStructure').replaceChildren(...ids.map(id => new Option(names.label('structure',id),id)));
  $('liveFind').disabled = locating || !ids.length;
  $('liveAnswer').textContent = ids.length ? '' : '当前维度没有匹配的结构';
  $('liveActions').replaceChildren();
}

async function findLive() {
  if (locating) return;
  const id = $('liveStructure').value, dim = $('liveDimension').value, frame = context();
  const raw = $('liveOrigin').value.trim();
  const coords = raw ? raw.split(/[\s,，]+/).map(Number) : [Math.floor(state.camX*16),Math.floor(state.camZ*16)];
  if (coords.length !== 2 || !coords.every(n => Number.isInteger(n) && Math.abs(n)<30000000))
    return toast('请输入起点方块坐标 X Z');
  const [x,z] = coords;
  const out = $('liveAnswer'), actions = $('liveActions');
  locating = true;
  for (const field of ['liveDimension','liveFilter','liveOrigin','liveStructure']) $(field).disabled = true;
  $('liveFind').disabled = true;
  actions.replaceChildren();
  out.textContent = '隔离进程正在查询，通常在 25 秒内返回…';
  try {
    const hit = await api('/api/map/locator?'+new URLSearchParams({dim,id,x,z}),
      {method:'POST',headers:{'X-ForkWorld-Locate':'1'}});
    if (frame !== context()) return;
    if (hit.error) { out.textContent = hit.error; return; }
    out.textContent = names.label('dimension',dim)+' · '+title(hit)+' · 同种子推算 X '+hit.x+' Z '+hit.z+
      ' · Y '+hit.y1+'…'+hit.y2+' · 距起点约 '+Math.round(Math.hypot(hit.x-x,hit.z-z))+' 格。地形可能有差异。';
    actions.append(button('复制坐标',()=>copy(hit.x+' '+hit.z)),
      button('复制传送（需飞行）',()=>copy('/execute in '+dim+' run tp @s '+hit.x+' '+(hit.y2+3)+' '+hit.z)));
    if (state.dim === dim) {
      key = frame;
      live = [{id,x:hit.x,z:hit.z,kind:'同种子推算'}];
      $('structureQuery').value = '';
      selected = live[0];
      render();
      hooks.focus(hit.x,hit.z);
    }
  } catch (e) { out.textContent = e.message; }
  finally {
    locating = false;
    for (const field of ['liveDimension','liveFilter','liveOrigin','liveStructure']) $(field).disabled = false;
    $('liveFind').disabled = !$('liveStructure').value;
  }
}

export function initStructures(callbacks) {
  hooks = callbacks;
  $('structureLoad').onclick = () => load('new');
  $('structureCheck').onclick = () => request ? request.abort() : load('check');
  $('structureMore').onclick = () => load('more');
  $('structurePredict').onclick = () => load('predict');
  $('structureQuery').oninput = () => { if (key === context() && !request) render(); };
  $('structureQuery').onkeydown = e => {
    e.stopPropagation();
    if (e.key === 'Enter') load('new');
  };
  $('structureExport').disabled = true;
  $('structureExport').onclick = () => {
    if (key !== context() || !starts.length) return;
    const q = $('structureQuery').value.trim().toLowerCase();
    const filtered = starts.filter(s => (title(s)+' '+s.id).toLowerCase().includes(q));
    if (!filtered.length || filtered.length > 512) return toast('请筛选出 1–512 条快照记录');
    const json = JSON.stringify(exportRecords(filtered,state.dim,state.refA));
    const link = document.createElement('a');
    link.href = URL.createObjectURL(new Blob([json],{type:'application/json'}));
    link.download = 'forkworld-structures-'+state.refA+'.json';
    link.click();
    setTimeout(() => URL.revokeObjectURL(link.href),1000);
  };
  $('structureImport').onclick = () => $('structureFile').click();
  $('structureForget').onclick = () => { lab = []; render(); };
  $('structureFile').onchange = async e => {
    const file = e.target.files[0], frame = context();
    e.target.value = '';
    if (!file || !hooks.isMapReady()) return;
    if (file.size > 512*1024) return toast('对照文件不能超过 512 KiB');
    try {
      const text = await file.text();
      if (frame !== context()) return;
      lab = labRecords(JSON.parse(text),state.dim);
      key = frame;
      render();
    } catch (error) { toast(error.message); }
  };
  $('structures').ontoggle = () => {
    hooks.draw();
    if ($('structures').open) loadRegistry();
  };
  $('liveDimension').onchange = filterLive;
  $('liveFilter').oninput = filterLive;
  $('liveStructure').onchange = () => { $('liveAnswer').textContent=''; $('liveActions').replaceChildren(); };
  $('liveFind').onclick = findLive;
  updateStructures();
}

export function drawStructures(ctx, project, scale) {
  if (key !== context() || !$('structures').open) return;
  ctx.save();
  for (const s of rows) {
    const [x,z] = project((s.x+0.5)/16,(s.z+0.5)/16);
    const color = s.lab ? '#bf99ff' : s.y2 != null ? '#23d6a3' : '#ffbd49';
    ctx.strokeStyle = color;
    ctx.lineWidth = selected === s ? 3 : 1.5;
    if (s.y2 != null) {
      const [a,b] = project(s.x1/16,s.z1/16);
      ctx.strokeRect(a,b,(s.x2-s.x1+1)*scale/16,(s.z2-s.z1+1)*scale/16);
    }
    ctx.fillStyle = color;
    ctx.strokeStyle = '#192335';
    ctx.beginPath();
    ctx.arc(x,z,selected === s ? 7 : 4,0,2*Math.PI);
    ctx.fill(); ctx.stroke();
    if (selected === s) {
      ctx.font = 'bold 13px sans-serif';
      ctx.lineWidth = 4;
      ctx.strokeText(title(s),x+11,z-8);
      ctx.fillText(title(s),x+11,z-8);
    }
  }
  ctx.restore();
}
