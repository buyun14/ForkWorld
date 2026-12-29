import { decodeHash, encodeHash } from './utils.js';

export const $ = (id) => document.getElementById(id);

export const state = {
  page: 'home',
  online: false,
  live: null,
  pendingOps: [],
  webPerformance: null,
  hasServerCatalog: false,
  assets: null,
  branches: [],
  tags: [],
  snapshots: [],
  snapLimit: 100,
  snapSearch: '',
  snapTrigger: '',
  gfsPreviewOn: false,
  branchRows: [],
  activeBranchFilter: '',
  trendMetric: 'chunks',
  policy: null,
  branchCap: 0,
  dimensions: [],
  refA: null,
  refB: '',
  dim: '',
  mode: 'overview',
  tool: 'pan',
  showGrid: false,
  terrainDiff: false,
  terrainY: null,
  chunks: [],
  index: null,
  chunkMaxSize: 1,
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
  playerTrail: null,
  selectedPlayer: '',
  tileImages: new Map(),
  theme: 'auto',
};

const THEME_KEY = 'forkworld.theme';
const THEME_CYCLE = ['auto', 'light', 'dark'];
const THEME_LABELS = { auto: '自动', light: '浅色', dark: '暗色' };

export function initTheme() {
  let saved = 'auto';
  try {
    const raw = localStorage.getItem(THEME_KEY);
    if (THEME_CYCLE.includes(raw)) saved = raw;
  } catch { /* ignore storage restrictions */ }
  applyTheme(saved);
  const btn = $('themeToggle');
  if (btn) {
    btn.onclick = () => {
      const next = THEME_CYCLE[(THEME_CYCLE.indexOf(state.theme) + 1) % THEME_CYCLE.length];
      applyTheme(next);
      try { localStorage.setItem(THEME_KEY, next); } catch { /* ignore */ }
    };
  }
}

export function applyTheme(theme) {
  state.theme = THEME_CYCLE.includes(theme) ? theme : 'auto';
  document.documentElement.setAttribute('data-theme', state.theme);
  const btn = $('themeToggle');
  if (btn) {
    const label = THEME_LABELS[state.theme];
    const span = btn.querySelector('span') || btn.lastChild;
    if (span && span.nodeType === Node.TEXT_NODE) span.textContent = label;
    else btn.append(label);
    btn.title = '切换主题（当前：' + label + '）';
  }
}

let hashTimer = null;
export function buildShareHash() {
  const params = { page: state.page };
  if (state.page === 'map') {
    params.a = state.refA;
    params.b = state.refB;
    params.dim = state.dim;
    params.x = Math.round(state.camX * 10) / 10;
    params.z = Math.round(state.camZ * 10) / 10;
    params.zoom = Math.round(state.pxPerChunk * 100) / 100;
    params.mode = state.mode;
    params.y = state.terrainY;
  } else if (state.page === 'players') {
    params.a = $('playersRef')?.value || '';
    params.b = $('playersBase')?.value || '';
    params.player = state.selectedPlayer;
  } else if (state.page === 'environment') {
    params.a = $('environmentRef')?.value || '';
    params.b = $('environmentBase')?.value || '';
  }
  return encodeHash(params);
}

export function syncHash(immediate = false) {
  const write = () => {
    const next = buildShareHash();
    if (location.hash !== next) {
      history.replaceState(null, '', location.pathname + location.search + next);
    }
  };
  clearTimeout(hashTimer);
  if (immediate) write();
  else hashTimer = setTimeout(write, 220);
}

export function parseInitialHash() {
  return decodeHash(location.hash);
}
