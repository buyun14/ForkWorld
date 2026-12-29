import { $ } from './state.js';

const icons = {
  person: 'M8 7a4 4 0 1 0 8 0 4 4 0 1 0-8 0 M4 21v-2a6 6 0 0 1 6-6h4a6 6 0 0 1 6 6v2',
  cube: 'M12 2 3 7v10l9 5 9-5V7L12 2 M3 7l9 5 9-5 M12 12v10',
  grid: 'M3 3h7v7H3z M14 3h7v7h-7z M3 14h7v7H3z M14 14h7v7h-7z',
  stack: 'M2 7l10-5 10 5-10 5z M2 12l10 5 10-5 M2 17l10 5 10-5',
  map: 'M2 5l7-3 6 3 7-3v17l-7 3-6-3-7 3z M9 2v17 M15 5v17',
  list: 'M3 5l2 2 3-4 M11 5h10 M3 12l2 2 3-4 M11 12h10 M3 19l2 2 3-4 M11 19h10',
  refresh: 'M20 10a8 8 0 1 0-1 7 M20 4v6h-6',
  panel: 'M3 4h18v16H3z M15 4v16',
  shield: 'M12 2l9 4v6q0 6-9 10-9-4-9-10V6z M8 11l3 3 5-6',
  bin: 'M3 6h18 M9 3h6 M5 6l1 15h12l1-15 M10 10v7 M14 10v7',
  menu: 'M4 6h16 M4 12h16 M4 18h16',
  link: 'M10 13a5 5 0 0 0 7.54.54l3-3a5 5 0 0 0-7.07-7.07l-1.72 1.71 M14 11a5 5 0 0 0-7.54-.54l-3 3a5 5 0 0 0 7.07 7.07l1.71-1.71',
  theme: 'M21 12.79A9 9 0 1 1 11.21 3 7 7 0 0 0 21 12.79z',
};

export function injectIcons() {
  document.querySelectorAll('[data-icon]').forEach((el) => {
    const key = el.dataset.icon;
    if (!icons[key] || el.querySelector('svg')) return;
    el.insertAdjacentHTML(
      'afterbegin',
      '<svg width="17" height="17" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.7" stroke-linejoin="round" stroke-linecap="round"><path d="' +
        icons[key] +
        '"/></svg>',
    );
  });
}

export function toast(msg, ms = 3200) {
  const el = $('toast');
  if (!el) return;
  el.textContent = msg;
  el.hidden = false;
  clearTimeout(toast._t);
  toast._t = setTimeout(() => {
    el.hidden = true;
  }, ms);
}

export const fail = (e) => toast(e?.message || String(e), 5800);

let isUncertainFn = () => false;
export function setUncertainChecker(fn) {
  isUncertainFn = fn;
}

/**
 * Modal dialog supporting text input strings and checkbox descriptors ({type:'checkbox', label, checked}).
 */
export function showConfirmModal(title, body, run, label = '确认', fields = [], danger = false) {
  const modal = $('modal');
  $('question').textContent = title;
  $('body').textContent = body;
  $('warning').textContent = '';

  const controls = fields.map((spec) => {
    if (spec && typeof spec === 'object' && spec.type === 'checkbox') {
      const wrap = document.createElement('label');
      wrap.className = 'modalCheck';
      const input = document.createElement('input');
      input.type = 'checkbox';
      input.checked = !!spec.checked;
      wrap.append(input, document.createTextNode(spec.label || ''));
      wrap._readValue = () => input.checked;
      wrap._focusTarget = input;
      return wrap;
    }
    const name = String(spec);
    const input = document.createElement('input');
    input.placeholder = name;
    input.setAttribute('aria-label', name);
    input.required = !name.includes('可选');
    input._readValue = () => input.value.trim();
    input._focusTarget = input;
    return input;
  });

  $('fields').replaceChildren(...controls);
  const ok = $('confirm');
  ok.textContent = label;
  ok.className = danger ? 'danger' : 'primary';
  ok.disabled = !run;
  $('cancel').disabled = false;
  modal.oncancel = (e) => {
    if ($('cancel').disabled) e.preventDefault();
  };
  $('cancel').onclick = () => modal.close();
  $('confirmForm').onsubmit = async (e) => {
    e.preventDefault();
    if (ok.disabled) return;
    ok.disabled = $('cancel').disabled = true;
    ok.textContent = '处理中…';
    try {
      await run(...controls.map((el) => el._readValue()));
      modal.close();
    } catch (err) {
      $('warning').textContent = err.message || String(err);
      ok.disabled = danger || isUncertainFn();
    } finally {
      $('cancel').disabled = false;
      ok.textContent = label;
    }
  };
  modal.showModal();
  (controls[0]?._focusTarget || $('cancel')).focus();
}

export function showLoginModal(onSubmit) {
  const modal = $('loginModal');
  if (!modal || modal.open) return;
  const input = $('loginTokenInput');
  const errEl = $('loginError');
  const submitBtn = $('loginSubmit');
  errEl.textContent = '';
  input.value = '';
  modal.oncancel = (e) => e.preventDefault();
  $('loginForm').onsubmit = async (e) => {
    e.preventDefault();
    const token = input.value.trim();
    if (!token) return;
    submitBtn.disabled = true;
    errEl.textContent = '';
    try {
      await onSubmit(token);
      modal.close();
    } catch (err) {
      errEl.textContent = err.message || '访问令牌无效';
    } finally {
      submitBtn.disabled = false;
    }
  };
  modal.showModal();
  input.focus();
}

export function initDrawer() {
  const toggle = $('navToggle');
  const backdrop = $('navBackdrop');
  const close = () => {
    document.body.classList.remove('nav-open');
    if (backdrop) backdrop.hidden = true;
  };
  if (toggle) {
    toggle.onclick = () => {
      const open = document.body.classList.toggle('nav-open');
      if (backdrop) backdrop.hidden = !open;
    };
  }
  if (backdrop) backdrop.onclick = close;
  return close;
}
