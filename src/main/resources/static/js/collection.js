'use strict';

const KEY = /^[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$/;
const title = document.getElementById('shared-title');
const list = document.getElementById('shared-entries');
const empty = document.getElementById('shared-empty');
const error = document.getElementById('shared-error');
const loading = document.getElementById('shared-loading');
const participation = document.getElementById('shared-participation');
const participationWrap = document.getElementById('shared-participation-wrap');
let current;

function card({ itemId, title, caption, photoUrl }) {
  const entry = document.createElement('li');
  entry.className = 'tile';
  const link = document.createElement('a');
  link.href = `/item.html?id=${itemId}`;
  if (photoUrl) {
    const cover = document.createElement('div');
    cover.className = 'tile-photo';
    const image = document.createElement('img');
    image.src = photoUrl;
    image.alt = '';
    image.loading = 'lazy';
    cover.append(image);
    link.append(cover);
  }
  const heading = document.createElement('h2');
  heading.className = 'tile-body tile-title';
  heading.textContent = title;
  link.append(heading);
  entry.append(link);
  if (caption) {
    const note = document.createElement('p');
    note.className = 'collection-caption';
    note.textContent = caption;
    entry.append(note);
  }
  return entry;
}

async function loadCollection() {
  current?.abort();
  const request = new AbortController();
  current = request;
  empty.hidden = true;
  participationWrap.hidden = true;
  loading.hidden = false;
  error.classList.remove('show');
  error.textContent = '';
  title.textContent = 'Подборка';
  document.title = 'Подборка — like·it';
  list.replaceChildren();

  const key = location.hash.slice(1);
  const notFound = 'Подборка недоступна. Возможно, ссылку заменили или подборку удалили.';
  try {
    if (!KEY.test(key)) throw new Error(notFound);
    const response = await fetch(`/api/collections/share/${key}`, {
      cache: 'no-store', credentials: 'omit', signal: request.signal,
    });
    if (response.status === 404) throw new Error(notFound);
    if (!response.ok) throw new Error('Не удалось загрузить подборку. Попробуйте обновить страницу.');
    const data = await response.json();
    if (request.signal.aborted) return;
    title.textContent = data.title;
    document.title = `${data.title} — like·it`;
    list.replaceChildren(...data.entries.map(card));
    empty.hidden = data.entries.length !== 0;
    participation.href = `/collection-participation.html#${key}`;
    participationWrap.hidden = false;
  } catch (e) {
    if (request.signal.aborted) return;
    error.textContent = e instanceof TypeError || e instanceof SyntaxError
      ? 'Не удалось загрузить подборку. Попробуйте обновить страницу.'
      : e.message;
    error.classList.add('show');
  } finally {
    if (!request.signal.aborted) loading.hidden = true;
  }
}

window.addEventListener('hashchange', loadCollection);
window.addEventListener('pageshow', (event) => {
  if (event.persisted) loadCollection();
});
loadCollection();
