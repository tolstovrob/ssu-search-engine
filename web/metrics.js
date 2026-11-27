import { byId, json, setupJudge } from '/evaluation-ui.js';

const judge = setupJudge();
const run = byId('run');
const grouping = byId('grouping');
const status = byId('status');
const report = byId('report');
const labels = { all: 'Все запросы', dev: 'Dev', test: 'Test', translit: 'Транслит', code: 'Код', typo: 'Опечатки', natural: 'Естественная речь', fact: 'Факты' };
const decimal = new Intl.NumberFormat('ru', { maximumFractionDigits: 3 });
let current = null;
let version = 0;

function render() {
  const rows = byId('rows');
  rows.replaceChildren();
  for (const [name, values] of Object.entries(current?.metrics?.[grouping.value] || {}).sort()) {
    const row = document.createElement('tr');
    const title = document.createElement('th');
    title.scope = 'row';
    title.textContent = labels[name] || name;
    row.append(title);
    for (const key of ['queries', 'judged_at_10', 'p_at_10', 'mrr_at_10', 'ndcg_at_10', 'pooled_recall_at_50', 'p50_ms', 'p95_ms']) {
      const cell = document.createElement('td');
      cell.textContent = values[key] == null ? '—' : decimal.format(values[key]);
      row.append(cell);
    }
    rows.append(row);
  }
  report.hidden = !rows.children.length;
}

async function load() {
  const request = ++version;
  status.textContent = 'Загрузка…';
  const params = new URLSearchParams({ judge: judge() });
  if (run.value) params.set('run_id', run.value);
  try {
    const data = await json(`/v1/metrics?${params}`);
    if (request !== version) return;
    current = data;
    run.replaceChildren(...data.runs.map((name) => new Option(name, name, false, name === data.run_id)));
    status.textContent = data.run_id
      ? `Оценок этого судьи: ${decimal.format(data.judgments)}. Качество считается по доступной разметке.`
      : 'При запуске сервера укажите хотя бы один прогон.';
  } catch (error) {
    if (request !== version) return;
    current = null;
    status.textContent = error.message;
  }
  render();
}

byId('judge-form').onsubmit = (event) => { event.preventDefault(); load(); };
run.onchange = load;
grouping.onchange = render;
load();
