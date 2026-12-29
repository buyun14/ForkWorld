const qs = new URLSearchParams(location.search);
let urlToken = qs.get('token') || '';
let cookieConfirmed = false;
let authHandler = null;

export function setAuthHandler(fn) {
  authHandler = fn;
}

export function authHeaders() {
  return urlToken && !cookieConfirmed ? { Authorization: 'Bearer ' + urlToken } : {};
}

export function authQuery() {
  return urlToken && !cookieConfirmed ? '&token=' + encodeURIComponent(urlToken) : '';
}

export function markCookieConfirmed() {
  if (cookieConfirmed) return;
  cookieConfirmed = true;
  if (qs.has('token')) {
    qs.delete('token');
    const rest = qs.toString();
    history.replaceState(null, '', location.pathname + (rest ? '?' + rest : '') + location.hash);
    urlToken = '';
  }
}

export async function api(path, opts = {}) {
  const res = await fetch(path, {
    ...opts,
    credentials: 'same-origin',
    headers: { 'Content-Type': 'application/json', ...authHeaders(), ...(opts.headers || {}) },
  });
  let data;
  try {
    data = await res.json();
  } catch {
    data = { error: 'HTTP ' + res.status };
  }
  if (!res.ok) {
    if (res.status === 401 && path !== '/api/auth' && authHandler) {
      authHandler();
    }
    throw Object.assign(Error(data.error || 'HTTP ' + res.status), { status: res.status });
  }
  return data;
}

export const post = (path, data, extraHeaders = {}) =>
  api(path, { method: 'POST', headers: extraHeaders, body: JSON.stringify(data) });

export const del = (path, extraHeaders = {}) =>
  api(path, { method: 'DELETE', headers: extraHeaders });

export async function login(token) {
  const res = await fetch('/api/auth', {
    method: 'POST',
    credentials: 'same-origin',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ token }),
  });
  const data = await res.json().catch(() => ({}));
  if (!res.ok) throw Error(data.error || '访问令牌无效');
  cookieConfirmed = true;
  urlToken = '';
  return data;
}

// Only keep two results per view in this tab. Never cache downloadable player files.
const inspectionCache = new Map();

export function clearInspectionCache() {
  inspectionCache.clear();
}

export async function readInspection(kind, path) {
  let cache = inspectionCache.get(kind);
  if (!cache) inspectionCache.set(kind, (cache = new Map()));
  const hit = cache.get(path);
  if (hit && performance.now() < hit.expires) return hit.value;
  const value = await api(path);
  cache.delete(path);
  if (cache.size >= 2) cache.delete(cache.keys().next().value);
  cache.set(path, { value, expires: performance.now() + (kind === 'players' ? 10000 : 60000) });
  return value;
}

export function download(blob, name) {
  const a = document.createElement('a');
  a.href = URL.createObjectURL(blob);
  a.download = name;
  a.click();
  setTimeout(() => URL.revokeObjectURL(a.href), 30000);
}
