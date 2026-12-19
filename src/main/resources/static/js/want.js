'use strict';

window.WANT_PAGE = true;

function triedTile(item) {
  if (!Number.isSafeInteger(item.id) || item.id < 1) throw new Error('Сервер вернул некорректный номер карточки');
  const template = document.createElement('template');
  template.innerHTML = tileHtml(item, { showAuthor: true });
  const tile = template.content.firstElementChild;
  if (!item.is_public || !item.wanted_by_me || item.user_id === window.ME.id) return tile;
  const action = document.createElement('a');
  action.className = 'btn small secondary';
  action.href = `item-edit.html?from-want=${item.id}`;
  action.textContent = 'Попробовал';
  tile.querySelector('.tile-want').append(' ', action);
  return tile;
}

async function loadWants() {
  const err = document.getElementById('error');
  const grid = document.getElementById('grid');
  const empty = document.getElementById('empty');
  clearFormError(err);
  try {
    const data = await api('/api/wants', { cache: 'no-store' });
    grid.replaceChildren(...data.items.map(triedTile));
    empty.style.display = data.items.length ? 'none' : 'block';
  } catch (e) {
    grid.replaceChildren();
    empty.style.display = 'none';
    showFormError(err, e.message);
  }
}

(async () => {
  const me = await requireAuth();
  if (!me) return;
  renderHeader(me, 'want');
  await loadWants();
  window.addEventListener('pageshow', (e) => { if (e.persisted) loadWants(); });
})();
