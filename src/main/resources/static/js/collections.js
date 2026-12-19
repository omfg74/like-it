'use strict';

const byId = (id) => document.getElementById(`collection-${id}`);
const sharePath = (key) => `/collection.html#${encodeURIComponent(key)}`;
const MAX_ENTRIES = 100;
const errorBox = byId('error');
const formError = byId('form-error');
const pickerError = byId('picker-error');
const entryList = byId('entries');
const editId = qs('edit');
let entries = [];
let choices = [];
let hasMore = false;
let search = '';
let pickerBusy = false;

function showCollections(collections) {
  byId('list').innerHTML = collections.map(({ id, title, key }) => {
    const name = escapeHtml(title);
    return `
    <li class="collection-row form-card">
      <strong>${name}</strong>
      <div class="form-actions">
        <a class="btn secondary" href="/collections.html?edit=${id}" aria-label="Редактировать: ${name}">Редактировать</a>
        <a class="btn secondary" href="${sharePath(key)}" aria-label="Предпросмотр: ${name}">Предпросмотр</a>
      </div>
    </li>`;
  }).join('');
  byId('empty').hidden = collections.length !== 0;
  byId('list-view').hidden = false;
}

function renderEntries() {
  byId('no-entries').hidden = entries.length !== 0;
  entryList.innerHTML = entries.map(({ title, published, caption }, index) => `
    <li class="collection-entry" data-index="${index}">
      <strong>${escapeHtml(title)}</strong>
      ${published ? '' : '<p>Скрыта для гостей</p>'}
      <label class="field">
        Подпись к карточке ${index + 1} (необязательно)
        <input type="text" maxlength="300" value="${escapeHtml(caption)}">
      </label>
      <div class="form-actions">
        <button type="button" class="btn secondary" data-action="up" ${index === 0 ? 'disabled' : ''}>Выше</button>
        <button type="button" class="btn secondary" data-action="down" ${index === entries.length - 1 ? 'disabled' : ''}>Ниже</button>
        <button type="button" class="btn secondary" data-action="remove">Убрать</button>
      </div>
    </li>`).join('');
}

function renderChoices() {
  const selectedIds = new Set(entries.map(({ itemId }) => itemId));
  const available = choices.filter(({ id }) => !selectedIds.has(id));
  const select = byId('choice');
  const previous = select.value;
  select.replaceChildren(...available.map(({ id, title }) => new Option(title, id)));
  if (available.some(({ id }) => String(id) === previous)) select.value = previous;
  select.disabled = pickerBusy || !available.length;
  byId('add').disabled = select.disabled || entries.length >= MAX_ENTRIES;
  byId('more-wrap').hidden = !hasMore;
  const status = byId('picker-status');
  if (pickerBusy) status.textContent = 'Поиск карточек…';
  else if (pickerError.classList.contains('show')) status.textContent = '';
  else if (entries.length >= MAX_ENTRIES) status.textContent = 'В подборке может быть не больше 100 карточек.';
  else if (!available.length) status.textContent = 'Нет доступных карточек среди загруженных.';
  else status.textContent = '';
}

async function loadChoices(append = false) {
  if (pickerBusy) return;
  pickerBusy = true;
  clearFormError(pickerError);
  if (!append) {
    search = byId('search').value;
    choices = [];
    hasMore = false;
  }
  byId('search-button').disabled = byId('more').disabled = true;
  renderChoices();
  try {
    const data = await api(`/api/collections/cards?q=${encodeURIComponent(search)}&offset=${choices.length}`);
    choices.push(...data.cards);
    hasMore = data.hasMore;
  } catch (e) {
    showFormError(pickerError, e.message);
  } finally {
    pickerBusy = false;
    byId('search-button').disabled = byId('more').disabled = false;
    renderChoices();
  }
}

function entryInput(index, action) {
  const row = entryList.children[index];
  if (!row) return byId('choice').disabled ? byId('search') : byId('choice');
  return row.querySelector(`button[data-action="${action}"]:not(:disabled)`) || row.querySelector('input');
}

function editEntries(event) {
  const button = event.target.closest('button[data-action]');
  if (!button) return;
  const index = Number(button.closest('[data-index]').dataset.index);
  const action = button.dataset.action;
  let focusIndex;
  if (action === 'remove') {
    const [removed] = entries.splice(index, 1);
    focusIndex = Math.min(index, entries.length - 1);
    byId('status').textContent = `Карточка «${removed.title}» убрана.`;
  } else {
    focusIndex = index + (action === 'up' ? -1 : 1);
    [entries[index], entries[focusIndex]] = [entries[focusIndex], entries[index]];
    byId('status').textContent = `Новая позиция карточки «${entries[focusIndex].title}»: ${focusIndex + 1}.`;
  }
  renderEntries();
  renderChoices();
  entryInput(focusIndex, action).focus();
}

function addEntry() {
  const id = Number(byId('choice').value);
  const card = choices.find((choice) => choice.id === id);
  if (!card || entries.length >= MAX_ENTRIES || entries.some(({ itemId }) => itemId === id)) return;
  entries.push({ itemId: id, title: card.title, caption: '', published: true });
  renderEntries();
  renderChoices();
  entryList.lastElementChild.querySelector('input').focus();
  byId('status').textContent = `Карточка «${card.title}» добавлена.`;
}

function showShare(key) {
  byId('link').value = new URL(sharePath(key), location.origin).href;
  byId('preview').href = sharePath(key);
  byId('collaboration').href = `/collection-participation.html?manage=${editId}`;
  byId('sharing').hidden = false;
}

async function copyLink() {
  try {
    await navigator.clipboard.writeText(byId('link').value);
    byId('status').textContent = 'Ссылка скопирована.';
  } catch {
    byId('link').focus();
    byId('link').select();
    byId('status').textContent = 'Автокопирование недоступно. Скопируйте выделенную ссылку.';
  }
}

async function mutate(action) {
  const control = document.activeElement;
  byId('fields').disabled = true;
  clearFormError(formError);
  byId('status').textContent = '';
  try {
    await action();
  } catch (e) {
    showFormError(formError, e.message);
  } finally {
    byId('fields').disabled = false;
    if (formError.classList.contains('show')) formError.focus();
    else if (byId('fields').contains(control)) control.focus();
  }
}

function wireEditor() {
  entryList.addEventListener('click', editEntries);
  entryList.addEventListener('input', (event) => {
    const row = event.target.closest('[data-index]');
    entries[Number(row.dataset.index)].caption = event.target.value;
  });
  byId('add').addEventListener('click', addEntry);
  byId('search-button').addEventListener('click', () => loadChoices());
  byId('search').addEventListener('keydown', (event) => {
    if (event.key === 'Enter' && !event.isComposing) {
      event.preventDefault();
      loadChoices();
    }
  });
  byId('more').addEventListener('click', () => loadChoices(true));
  byId('copy').addEventListener('click', copyLink);
  byId('rotate').addEventListener('click', () => {
    if (!confirm('Заменить ссылку? Старая ссылка сразу перестанет работать.')) return;
    mutate(async () => {
      const { key } = await api(`/api/collections/${editId}/rotate`, { method: 'POST' });
      showShare(key);
      byId('status').textContent = 'Новая ссылка готова. Старая больше не действует.';
    });
  });
  byId('delete').addEventListener('click', () => {
    if (!confirm('Удалить подборку? Её ссылка перестанет работать, а карточки останутся.')) return;
    mutate(async () => {
      await api(`/api/collections/${editId}`, { method: 'DELETE' });
      location.replace('/collections.html');
    });
  });
  byId('form').addEventListener('submit', (event) => {
    event.preventDefault();
    mutate(async () => {
      const body = {
        title: byId('title').value,
        entries: entries.map(({ itemId, caption }) => ({ itemId, caption })),
      };
      if (editId === null) {
        const { id } = await api('/api/collections', { method: 'POST', body });
        location.replace(`/collections.html?edit=${id}&created=1`);
      } else {
        const { key } = await api(`/api/collections/${editId}`, { method: 'PUT', body });
        showShare(key);
        byId('status').textContent = 'Подборка сохранена.';
      }
    });
  });
}

async function loadEditor() {
  const heading = document.getElementById('page-title');
  if (editId === null) {
    heading.textContent = 'Новая подборка';
  } else {
    if (!/^[1-9]\d*$/.test(editId)) throw new Error('Подборка не найдена');
    const data = await api(`/api/collections/${editId}`);
    heading.textContent = 'Редактировать подборку';
    byId('title').value = data.collection.title;
    entries = data.entries;
    showShare(data.collection.key);
    if (qs('created') === '1') byId('status').textContent = 'Подборка создана. Ссылку уже можно отправить.';
  }
  renderEntries();
  wireEditor();
  byId('form').hidden = false;
  await loadChoices();
}

function hideOwnerPage() {
  // Сохранённая страница не должна мелькнуть до перезагрузки с текущей сессией.
  document.body.hidden = true;
  window.ME = null;
}

window.addEventListener('pagehide', (event) => {
  if (event.persisted) hideOwnerPage();
});
window.addEventListener('pageshow', (event) => {
  if (!event.persisted) return;
  hideOwnerPage();
  location.reload();
});

(async () => {
  try {
    const { user: me } = await api('/api/auth/me', { cache: 'no-store' });
    if (document.body.hidden) return;
    if (!me) throw new Error('Не удалось проверить сессию.');
    window.ME = me;
    renderHeader(me, 'collections');
    if (editId !== null || qs('new') !== null) await loadEditor();
    else showCollections(await api('/api/collections'));
  } catch (e) {
    showFormError(errorBox, e.message);
  } finally {
    byId('loading').hidden = true;
  }
})();
