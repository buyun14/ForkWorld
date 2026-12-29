import { $ } from '../state.js';
import { download, readInspection } from '../api.js';
import { esc } from '../utils.js';
import { runInspection } from './players.js';

function table(head, rows) {
  return (
    '<table class="inspectTable"><thead><tr>' +
    head.map((h) => '<th>' + esc(h) + '</th>').join('') +
    '</tr></thead><tbody>' +
    rows
      .map(
        ([changed, ...cells]) =>
          '<tr' +
          (changed ? ' class="delta"' : '') +
          '>' +
          cells.map((v) => '<td>' + esc(v ?? '—') + '</td>').join('') +
          '</tr>',
      )
      .join('') +
    '</tbody></table>'
  );
}

export function loadEnvironment(ref, base) {
  const summary = $('envSummary');
  const filter = $('modFilter');
  const search = $('modSearch');
  const chips = $('envChips');
  $('modList').replaceChildren();
  chips.replaceChildren();
  $('saveManifest').disabled = filter.disabled = true;
  search.oninput = filter.onchange = null;
  filter.value = '';
  if (!ref) {
    summary.textContent = '还没有可查看的环境。';
    return;
  }
  runInspection(summary, async (current) => {
    const to = await readInspection('environment', '/api/environment?ref=' + ref);
    if (!current()) return;
    const from = base && (await readInspection('environment', '/api/environment?ref=' + base));
    if (!current()) return;
    const known = (m) => m && Object.keys(m.mods).length > 0;
    const compare = known(to) && known(from);
    const label = (m) => 'MC ' + m.minecraftVersion + ' · ' + m.loaderName + ' ' + m.loaderVersion;
    const before = new Map(Object.entries(compare ? from.mods : {}));
    const after = new Map(Object.entries(to.mods));
    const rows = [...new Set([...after.keys(), ...before.keys()])].sort().map((id) => {
      const a = before.get(id);
      const b = after.get(id);
      const status = !compare
        ? '清单'
        : !before.has(id)
          ? '新增'
          : !after.has(id)
            ? '移除'
            : a === b
              ? '相同'
              : '版本变化';
      return [!!compare && status !== '相同', status, id, a, b];
    });
    const counts = Object.fromEntries(
      ['新增', '移除', '版本变化', '相同'].map((s) => [s, rows.filter((r) => r[1] === s).length]),
    );
    summary.innerHTML =
      '<b>' +
      esc((from ? label(from) + ' → ' : '') + label(to)) +
      '</b><br>' +
      (!known(to)
        ? '目标未记录模组，无法确认安装情况。'
        : '目标共 ' +
          after.size +
          ' 个模组' +
          (compare
            ? '　新增 ' + counts['新增'] + ' · 移除 ' + counts['移除'] + ' · 版本变化 ' + counts['版本变化']
            : base
              ? '　基准未采集模组，已停用对比。'
              : ''));
    filter.disabled = !compare;
    $('saveManifest').disabled = false;
    $('saveManifest').onclick = () =>
      download(
        new Blob([JSON.stringify(to, null, 2)], { type: 'application/json' }),
        'forkworld-environment-' + ref + '.json',
      );

    if (compare) {
      const chipDefs = [
        ['', '全部 ' + rows.length],
        ['仅变化', '仅变化 ' + (counts['新增'] + counts['移除'] + counts['版本变化'])],
        ['新增', '新增 ' + counts['新增']],
        ['移除', '移除 ' + counts['移除']],
        ['版本变化', '版本变化 ' + counts['版本变化']],
        ['相同', '相同 ' + counts['相同']],
      ];
      chips.innerHTML = chipDefs
        .map(([val, text]) => `<button type="button" data-env-filter="${val}">${text}</button>`)
        .join('');
      chips.onclick = (e) => {
        const btn = e.target.closest('[data-env-filter]');
        if (!btn) return;
        filter.value = btn.dataset.envFilter;
        render();
      };
    }

    function render() {
      const q = search.value.trim().toLowerCase();
      const f = filter.value;
      chips.querySelectorAll('[data-env-filter]').forEach((btn) => {
        btn.classList.toggle('active', btn.dataset.envFilter === f);
      });
      const matches = rows.filter(
        (r) => (!f || (f === '仅变化' ? r[0] : r[1] === f)) && r.slice(2).join(' ').toLowerCase().includes(q),
      );
      $('modList').innerHTML = matches.length
        ? table(
            compare ? ['状态', '模组 ID', '基准', '目标'] : ['状态', '模组 ID', '目标'],
            compare ? matches : matches.map(([c, s, id, , v]) => [c, s, id, v]),
          )
        : rows.length
          ? '没有匹配项'
          : '';
    }
    search.oninput = filter.onchange = render;
    render();
  });
}
