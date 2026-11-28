const byId = (id) => document.getElementById(id);
const query = byId('query');
const modeSelect = byId('search-mode');
const filterForm = byId('filters');
const results = byId('results');
const status = byId('status');
const dialog = byId('details');
const details = byId('details-content');
const filters = { hubs: [] };
const date = new Intl.DateTimeFormat('ru', { dateStyle: 'medium', timeZone: 'UTC' });
const number = new Intl.NumberFormat('ru', { maximumFractionDigits: 2 });
let requestVersion = 0;
let dialogVersion = 0;

function element(tag, text, className) {
  const node = document.createElement(tag);
  if (text !== undefined) node.textContent = text;
  if (className) node.className = className;
  return node;
}

function button(label, action) {
  const node = element('button', label);
  node.type = 'button';
  node.addEventListener('click', action);
  return node;
}

function original(url, title) {
  const link = element('a', title);
  try {
    const parsed = new URL(url);
    if (parsed.protocol === 'https:' && parsed.hostname === 'habr.com') link.href = parsed.href;
  } catch { /* Keep malformed URLs as text. */ }
  return link;
}

async function api(path, data) {
  const options = data === undefined ? {} : {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify(data),
  };
  const response = await fetch(path, options);
  const value = await response.json();
  if (!response.ok) throw new Error(value.error || 'Ошибка сервера');
  return value;
}

function snippet(html, kind) {
  const paragraph = kind === 'code'
    ? element('pre', undefined, 'snippet code-snippet')
    : element('p', undefined, 'snippet');
  const template = document.createElement('template');
  template.innerHTML = html;
  for (const child of template.content.childNodes) {
    if (child.nodeName === 'MARK') paragraph.append(element('mark', child.textContent));
    else paragraph.append(document.createTextNode(child.textContent));
  }
  return paragraph;
}

function toggleHub(hub) {
  filters.hubs = filters.hubs.includes(hub)
    ? filters.hubs.filter((name) => name !== hub)
    : [...filters.hubs, hub];
  search();
}

function renderFacets(values, list, interactive) {
  const top = values.slice(0, 8);
  list.replaceChildren(...top.map(({ value, count }) => {
    const item = element('li');
    const content = interactive
      ? button(value, () => toggleHub(value))
      : element('span', value, 'facet-value');
    if (interactive) {
      content.setAttribute('aria-pressed', String(filters.hubs.includes(value)));
      content.disabled = filters.hubs.length >= 10 && !filters.hubs.includes(value);
    }
    content.append(element('span', number.format(count), 'count'));
    item.append(content);
    return item;
  }));
  if (!top.length) list.append(element('li', '—', 'facet-value'));
}

function renderChips() {
  const entries = filters.hubs.map((hub) => button(`${hub} ×`, () => toggleHub(hub)));
  for (const [field, label] of [['date_from', 'От'], ['date_to', 'До'], ['min_rating', 'Рейтинг ≥']]) {
    if (filters[field] === undefined) continue;
    entries.push(button(`${label} ${filters[field]} ×`, () => {
      delete filters[field];
      filterForm.elements.namedItem(field).value = '';
      search();
    }));
  }
  byId('chips').replaceChildren(...entries);
}

async function show(title, build) {
  const version = ++dialogVersion;
  byId('details-title').textContent = title;
  details.replaceChildren(element('p', 'Загрузка…'));
  if (!dialog.open) dialog.showModal();
  try {
    const nodes = await build();
    if (version === dialogVersion) details.replaceChildren(...nodes);
  } catch (error) {
    if (version === dialogVersion) details.replaceChildren(element('p', error.message));
  }
}

function showPassage(id, offset = 0) {
  show('Фрагмент статьи', async () => {
    const passage = await api(`/v1/passages/${encodeURIComponent(id)}?offset=${offset}`);
    const nodes = [];
    if (passage.section) nodes.push(element('h3', passage.section));
    nodes.push(element(passage.kind === 'code' ? 'pre' : 'p', passage.text));
    if (passage.next_offset !== null) {
      nodes.push(button('Продолжение фрагмента', () => showPassage(id, passage.next_offset)));
    }
    nodes.push(original(passage.url, 'Открыть на Хабре'));
    return nodes;
  });
}

function showDocument(hit, offset = 0) {
  show(hit.title, async () => {
    const article = await api(`/v1/documents/${encodeURIComponent(hit.id)}?offset=${offset}`);
    const list = element('ol');
    list.start = offset + 1;
    for (const passage of article.passages) {
      const item = element('li');
      const label = passage.section || (passage.kind === 'code' ? 'Блок кода' : 'Абзац');
      item.append(button(label, () => showPassage(passage.id)));
      list.append(item);
    }
    const nodes = [original(article.url, 'Открыть на Хабре'), list];
    if (!article.passages.length) nodes.push(element('p', 'Фрагментов больше нет.'));
    if (article.passages.length === 30) nodes.push(button('Ещё фрагменты', () => showDocument(hit, offset + 30)));
    return nodes;
  });
}

function showSimilar(hit) {
  show('Похожие статьи', async () => {
    const response = await api(`/v1/documents/${encodeURIComponent(hit.id)}/similar`);
    if (!response.hits.length) return [element('p', 'Похожие статьи не найдены.')];
    const list = element('ol', undefined, 'similar-list');
    for (const candidate of response.hits) {
      const row = element('li');
      row.append(original(candidate.url, candidate.title), snippet(candidate.snippet, candidate.snippet_kind));
      if (candidate.passage_id) {
        row.append(button('Найденный фрагмент', () => showPassage(candidate.passage_id, candidate.passage_offset || 0)));
      }
      list.append(row);
    }
    return [list];
  });
}

function renderHit(hit, text, activeFilters, mode, similarAvailable) {
  const row = element('li');
  const meta = element('p', undefined, 'hit-meta');
  const published = element('time', date.format(new Date(hit.published_at)));
  published.dateTime = hit.published_at;
  meta.append(published);
  if (hit.author) meta.append(element('span', hit.author));
  if (hit.rating !== null) meta.append(element('span', `Рейтинг ${number.format(hit.rating)}`));
  for (const hub of hit.hubs) meta.append(element('span', hub));
  const title = element('h3', undefined, 'hit-title');
  title.append(original(hit.url, hit.title));
  const actions = element('div', undefined, 'hit-actions');
  if (hit.passage_id) actions.append(button('Найденный фрагмент', () => showPassage(hit.passage_id, hit.passage_offset || 0)));
  actions.append(button('Фрагменты', () => showDocument(hit)));
  if (similarAvailable) actions.append(button('Похожие', () => showSimilar(hit)));
  if (text) {
    actions.append(button('Почему этот результат', () => show('Почему этот результат', async () => {
      const value = await api('/v1/explain', { query: text, filters: activeFilters, id: hit.id, mode });
      return [element('pre', value.explanation)];
    })));
    const label = mode === 'rerank' ? 'Реранкер' : mode === 'hybrid' ? 'RRF' : mode === 'vector' ? 'Вектор' : 'BM25';
    const score = mode === 'hybrid' ? hit.score.toFixed(4) : number.format(hit.score);
    actions.append(element('span', `${label} ${score}`, 'hit-score'));
  }
  row.append(meta, title, snippet(hit.snippet, hit.snippet_kind), actions);
  return row;
}

async function search() {
  const version = ++requestVersion;
  const text = query.value.trim();
  const mode = modeSelect.value;
  const expansions = byId('expansions');
  expansions.textContent = '';
  const activeFilters = { ...filters, hubs: [...filters.hubs] };
  const params = new URLSearchParams();
  if (text) params.set('q', text);
  if (mode !== 'bm25') params.set('mode', mode);
  history.replaceState(null, '', params.size ? `?${params}` : '/');
  renderChips();
  byId('results-heading').textContent = text ? 'Результаты' : 'Свежие статьи';
  status.textContent = 'Загрузка…';
  results.setAttribute('aria-busy', 'true');
  try {
    const route = text ? 'search' : 'filter';
    const response = await api(`/v1/${route}`, { query: text, filters: activeFilters, mode });
    if (version !== requestVersion) return;
    results.replaceChildren(...response.hits.map((hit) => renderHit(hit, text, activeFilters, response.fallback?.startsWith("BM25:") ? "bm25" : response.fallback?.startsWith("RRF:") ? "hybrid" : mode, response.similar_available)));
    renderFacets(response.facets.hubs || [], byId('hubs'), true);
    renderFacets(response.facets.tags || [], byId('tags'), false);
    byId('snapshot').textContent = response.snapshot;
    if (response.expansions.length) {
      expansions.textContent = response.expansions.map(({ from, to }) => `${from} → ${to}`).join(' · ');
    }
    status.textContent = response.hits.length
      ? `Показано ${number.format(response.hits.length)} · ${number.format(response.timings_ms.search)} мс`
      : 'Совпадений нет';
    if (response.facet_scope === 'candidates') status.textContent += ' · фасеты по кандидатам';
    if (response.fallback) status.textContent += ` · ${response.fallback}`;
  } catch (error) {
    if (version !== requestVersion) return;
    results.replaceChildren();
    status.textContent = error.message;
  } finally {
    if (version === requestVersion) results.removeAttribute('aria-busy');
  }
}

const suggested = byId('query-suggestions');
let suggestionTimer;
let suggestionVersion = 0;
query.addEventListener('input', () => {
  const prefix = query.value.trim();
  const request = ++suggestionVersion;
  clearTimeout(suggestionTimer);
  suggested.replaceChildren();
  if (prefix.length < 2 || prefix.length > 128) return;
  suggestionTimer = setTimeout(async () => {
    try {
      const response = await api(`/v1/suggest?${new URLSearchParams({ prefix })}`);
      if (request === suggestionVersion) {
        suggested.replaceChildren(...response.suggestions.map(value => new Option(value, value)));
      }
    } catch {
      if (request === suggestionVersion) suggested.replaceChildren();
    }
  }, 140);
});

byId('parse-query').addEventListener('click', async (event) => {
  const text = query.value.trim();
  if (!text) return;
  const control = event.currentTarget;
  control.disabled = true;
  const request = ++requestVersion;
  status.textContent = 'Распознаю фильтры…';
  try {
    const parsed = await api('/v1/parse', { query: text, filters });
    if (request !== requestVersion || query.value.trim() !== text) return;
    query.value = parsed.query;
    if (!filters.hubs.length) filters.hubs = parsed.filters.hubs;
    for (const name of ['date_from', 'date_to', 'min_rating']) {
      if (filters[name] === undefined && parsed.filters[name] != null) {
        filters[name] = parsed.filters[name];
        filterForm.elements.namedItem(name).value = parsed.filters[name];
      }
    }
    await search();
  } catch (error) {
    if (request === requestVersion) status.textContent = error.message;
  } finally {
    control.disabled = false;
  }
});

byId('search').addEventListener('submit', (event) => {
  event.preventDefault();
  search();
});
filterForm.addEventListener('submit', (event) => {
  event.preventDefault();
  for (const field of ['date_from', 'date_to', 'min_rating']) {
    const value = filterForm.elements.namedItem(field).value;
    if (!value) delete filters[field];
    else filters[field] = field === 'min_rating' ? Number(value) : value;
  }
  search();
});
byId('toggle-filters').addEventListener('click', (event) => {
  const expanded = document.querySelector('.workspace').classList.toggle('show-filters');
  event.currentTarget.setAttribute('aria-expanded', String(expanded));
});
dialog.addEventListener('close', () => { dialogVersion += 1; });
const initial = new URLSearchParams(location.search);
query.value = (initial.get('q') || '').slice(0, 512);
if ([...modeSelect.options].some(option => option.value === initial.get('mode'))) modeSelect.value = initial.get('mode');
modeSelect.addEventListener('change', search);
search();
