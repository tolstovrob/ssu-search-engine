import { byId, json, setupJudge } from '/evaluation-ui.js';

const judge = setupJudge();
const status = byId('status');
const grades = byId('grades');
const references = byId('references');
const excerpt = byId('excerpt');
const more = byId('more');
let current = null;
let version = 0;

async function loadExcerpt(task, passage) {
  excerpt.hidden = false;
  excerpt.classList.toggle('code', passage.kind === 'code');
  excerpt.textContent = 'Загрузка…';
  const request = Symbol();
  task.excerptRequest = request;
  try {
    const data = await json(`/v1/passages/${encodeURIComponent(passage.id)}`);
    if (current === task && task.excerptRequest === request) excerpt.textContent = data.text;
  } catch (error) {
    if (current === task && task.excerptRequest === request) excerpt.textContent = error.message;
  }
}

function renderReferences(task, passages, offset) {
  const count = passages.length;
  for (const passage of passages) {
    const li = document.createElement('li');
    const open = document.createElement('button');
    open.type = 'button';
    open.textContent = passage.section || (passage.kind === 'code' ? 'Блок кода' : 'Абзац');
    open.onclick = () => loadExcerpt(task, passage);
    li.append(open);
    references.append(li);
  }
  more.hidden = count < 30;
  more.onclick = async () => {
    more.disabled = true;
    try {
      const doc = await json(`/v1/documents/${encodeURIComponent(task.article.id)}?offset=${offset + count}`);
      if (current === task) renderReferences(task, doc.passages, offset + count);
    } catch (error) {
      status.textContent = error.message;
    } finally {
      more.disabled = false;
    }
  };
}

async function next(offset = 0) {
  const request = ++version;
  const user = judge();
  status.textContent = 'Загрузка…';
  grades.disabled = true;
  try {
    const page = await json(`/v1/eval/next?${new URLSearchParams({ judge: user, offset })}`);
    if (version !== request) return;
    current = page.task ? { ...page.task, user } : null;
    byId('task').hidden = !current;
    status.textContent = current ? `Размечено ${page.reviewed} из ${page.total}` : `Очередь завершена · ${page.reviewed} из ${page.total}`;
    if (!current) return;
    const article = current.article;
    byId('task-query').textContent = current.query;
    byId('article-title').textContent = article.title;
    byId('article-meta').textContent = [article.author, article.published_at.slice(0, 10), ...article.hubs].filter(Boolean).join(' · ');
    const url = new URL(article.url);
    if (url.protocol === 'https:' && url.hostname === 'habr.com') byId('article-url').href = url.href;
    else byId('article-url').removeAttribute('href');
    excerpt.hidden = true;
    references.replaceChildren();
    renderReferences(current, article.passages, 0);
    const introductory = article.passages.find((passage) => passage.kind !== 'code');
    if (introductory) loadExcerpt(current, introductory);
  } catch (error) {
    if (request === version) {
      current = null;
      byId('task').hidden = true;
      status.textContent = error.message;
    }
  } finally {
    if (request === version) grades.disabled = false;
  }
}

byId('judge-form').onsubmit = (event) => { event.preventDefault(); next(); };
byId('defer').onclick = () => { if (current) next(current.next_offset); };
for (const choice of grades.querySelectorAll('button[value]')) {
  choice.onclick = async () => {
    if (!current) return;
    const task = current;
    grades.disabled = true;
    try {
      await json('/v1/eval/judgments', {
        judge: task.user, query_id: task.query_id, article_id: task.article.id, grade: Number(choice.value),
      });
      if (current === task) await next(task.next_offset);
    } catch (error) {
      if (current === task) {
        status.textContent = error.message;
        grades.disabled = false;
      }
    }
  };
}
next();
