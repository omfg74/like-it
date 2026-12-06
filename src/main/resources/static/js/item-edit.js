'use strict';

/* Создание и редактирование карточки (/item-edit.html) */

const editItemId = qs('id');
let existingPhotos = [];   // [{id, url}] уже сохранённые фото
const removedPhotoIds = []; // id фото, помеченных к удалению
let newFiles = [];          // File[] ещё не загруженные
let itemTags = [];          // теги карточки
let myTagNames = [];        // подсказки: теги пользователя
let visibleBlocks = { photo: false, link: false, geo: false }; // необязательные блоки формы

const BLOCK_IDS = { photo: 'block-photo', link: 'block-link', geo: 'block-geo' };

function photoCellHtml(p) {
  return `
    <div class="photo-cell">
      <img src="${escapeHtml(p.url)}" alt="">
      <button type="button" class="photo-del" data-id="${p.id}" title="Удалить фото">✕</button>
    </div>`;
}

function newFileCellHtml(file, idx) {
  return `
    <div class="photo-cell">
      <img src="${URL.createObjectURL(file)}" alt="">
      <button type="button" class="photo-del" data-new="${idx}" title="Убрать">✕</button>
    </div>`;
}

function renderPhotos() {
  const host = document.getElementById('photo-grid');
  if (!host) return;
  const cells = [
    ...existingPhotos.filter((p) => !removedPhotoIds.includes(p.id)).map(photoCellHtml),
    ...newFiles.map((f, i) => newFileCellHtml(f, i)),
  ].join('');
  host.innerHTML = cells || '';
  host.querySelectorAll('[data-id]').forEach((btn) => {
    btn.addEventListener('click', () => {
      removedPhotoIds.push(Number(btn.dataset.id));
      renderPhotos();
    });
  });
  host.querySelectorAll('[data-new]').forEach((btn) => {
    btn.addEventListener('click', () => {
      newFiles.splice(Number(btn.dataset.new), 1);
      renderPhotos();
    });
  });
}

/* ---------- Теги ---------- */
function normalizeTag(s) {
  return String(s).trim().toLowerCase().replace(/\s+/g, ' ').slice(0, 30);
}

function renderTags() {
  const host = document.getElementById('tags-pills');
  if (!host) return;
  host.innerHTML = itemTags.map((t) => `
    <span class="tag-pill">${tagEmoji(t) ? tagEmoji(t) + ' ' : ''}${escapeHtml(t)}
      <button type="button" data-remove-tag="${escapeHtml(t)}" title="Убрать тег">✕</button>
    </span>`).join('');
  host.querySelectorAll('[data-remove-tag]').forEach((btn) => {
    btn.addEventListener('click', () => {
      itemTags = itemTags.filter((t) => t !== btn.dataset.removeTag);
      renderTags();
    });
  });
}

function addTagFromInput() {
  const input = document.getElementById('f-tag');
  if (!input) return;
  const t = normalizeTag(input.value);
  if (!t) return;
  if (!itemTags.includes(t) && itemTags.length < 10) itemTags.push(t);
  input.value = '';
  renderTags();
}

function renderTagSuggestions() {
  const dl = document.getElementById('tag-suggestions');
  if (!dl) return;
  dl.innerHTML = myTagNames.map((t) => `<option value="${escapeHtml(t)}"></option>`).join('');
}

/* ---------- Форма ---------- */
function fillForm(item) {
  document.getElementById('f-title').value = item.title || '';
  itemTags = Array.isArray(item.tags) ? [...item.tags] : [];
  document.getElementById('f-comment').value = item.comment || '';
  document.getElementById('f-link').value = item.link || '';
  document.getElementById('f-place').value = item.place || '';
  document.getElementById('f-lat').value = item.lat ?? '';
  document.getElementById('f-lng').value = item.lng ?? '';
  document.getElementById('f-public').checked = !!item.is_public;
  // Блоки с уже заполненными данными показываем сразу, чтобы их можно было править
  visibleBlocks = {
    photo: existingPhotos.length > 0,
    link: !!item.link,
    geo: !!(item.place || item.lat != null || item.lng != null),
  };
  renderTags();
}

/** Показать/скрыть необязательные блоки и синхронизировать меню «＋» */
function syncBlocks() {
  for (const key of Object.keys(BLOCK_IDS)) {
    const el = document.getElementById(BLOCK_IDS[key]);
    if (el) el.hidden = !visibleBlocks[key];
  }
  // «Убрать» у фото доступно, только пока нет фотографий
  const photoRemove = document.querySelector('[data-hide="photo"]');
  if (photoRemove) photoRemove.hidden = existingPhotos.length > 0 || newFiles.length > 0;
  const menu = document.getElementById('add-menu');
  if (menu) {
    menu.querySelectorAll('[data-add]').forEach((b) => { b.hidden = visibleBlocks[b.dataset.add]; });
  }
  // Когда добавлены все три блока — кнопка «＋» не нужна
  const addRow = document.querySelector('.add-row');
  if (addRow) addRow.style.display = Object.values(visibleBlocks).every(Boolean) ? 'none' : '';
}

function showBlock(key) {
  visibleBlocks[key] = true;
  closeAddMenu();
  syncBlocks();
  const focusIn = { link: 'f-link', geo: 'f-place', photo: null };
  const id = focusIn[key];
  if (id) document.getElementById(id)?.focus();
}

function hideBlock(key) {
  visibleBlocks[key] = false;
  if (key === 'photo') {
    newFiles = [];
    renderPhotos();
  } else if (key === 'link') {
    document.getElementById('f-link').value = '';
  } else if (key === 'geo') {
    document.getElementById('f-place').value = '';
    document.getElementById('f-lat').value = '';
    document.getElementById('f-lng').value = '';
  }
  syncBlocks();
}

function closeAddMenu() {
  document.getElementById('add-menu')?.classList.remove('open');
}

function collectForm() {
  return {
    title: document.getElementById('f-title').value,
    tags: itemTags,
    comment: document.getElementById('f-comment').value,
    link: document.getElementById('f-link').value.trim(),
    place: document.getElementById('f-place').value.trim(),
    lat: document.getElementById('f-lat').value,
    lng: document.getElementById('f-lng').value,
    is_public: document.getElementById('f-public').checked,
  };
}

async function uploadQueuedPhotos(id) {
  if (!newFiles.length) return;
  const fd = new FormData();
  for (const f of newFiles) fd.append('photos', f);
  await api(`/api/items/${id}/photos`, { method: 'POST', body: fd });
}

async function deleteRemovedPhotos(id) {
  for (const pid of removedPhotoIds) {
    await api(`/api/items/${id}/photos/${pid}`, { method: 'DELETE' });
  }
}

function renderForm(item) {
  document.getElementById('page').innerHTML = `
    <div class="form-card">
      <h2 style="margin-top:0">${editItemId ? 'Редактировать' : 'Новая карточка'}</h2>
      <label class="field"><span>Название *</span>
        <input type="text" id="f-title" placeholder="Чай, который зацепил">
      </label>
      <div class="field-label">Теги (до 10 — например: чай, вино, ресторан, любимое)</div>
      <div class="tags-input" id="tags-box">
        <span id="tags-pills"></span>
        <input type="text" id="f-tag" list="tag-suggestions" placeholder="Добавить тег…" autocomplete="off">
        <datalist id="tag-suggestions"></datalist>
      </div>
      <div class="hint" style="margin-bottom:14px">Enter или запятая — добавить, ✕ — убрать</div>
      <label class="field"><span>Комментарий</span>
        <textarea id="f-comment" placeholder="Чем понравилось, с чем сочетать, сколько стоил…"></textarea>
      </label>
      <div class="add-row">
        <button type="button" class="btn plus" id="add-btn" title="Добавить фото, ссылку или геолокацию">＋</button>
        <span class="hint" style="margin:0">Фото, ссылка и геолокация — необязательно, добавьте по кнопке</span>
        <div class="add-menu" id="add-menu">
          <button type="button" data-add="photo">📷 Фотографии</button>
          <button type="button" data-add="link">🔗 Ссылка</button>
          <button type="button" data-add="geo">📍 Геолокация</button>
        </div>
      </div>
      <div id="block-photo" hidden>
        <div class="field-label block-head"><span>Фотографии (до 10, по 10 МБ)</span>
          <button type="button" class="block-remove" data-hide="photo" title="Убрать блок">убрать ✕</button>
        </div>
        <div class="photo-grid" id="photo-grid"></div>
        <label class="upload-drop" id="drop">
          📷 Нажмите, чтобы выбрать фото
          <input type="file" id="f-photos" accept="image/jpeg,image/png,image/gif,image/webp" multiple hidden>
        </label>
      </div>
      <div id="block-link" hidden>
        <div class="field-label block-head"><span>Ссылка</span>
          <button type="button" class="block-remove" data-hide="link" title="Убрать блок">убрать ✕</button>
        </div>
        <label class="field" style="margin-bottom:14px">
          <input type="url" id="f-link" placeholder="https://…">
        </label>
      </div>
      <div id="block-geo" hidden>
        <div class="field-label block-head"><span>Геолокация</span>
          <button type="button" class="block-remove" data-hide="geo" title="Убрать блок">убрать ✕</button>
        </div>
        <label class="field"><span>Место</span>
          <input type="text" id="f-place" placeholder="Название или адрес">
        </label>
        <div class="field-row" style="margin-bottom:14px">
          <label class="field" style="margin:0"><span>Широта</span><input type="number" step="any" id="f-lat" placeholder="55.75"></label>
          <label class="field" style="margin:0"><span>Долгота</span><input type="number" step="any" id="f-lng" placeholder="37.62"></label>
          <button type="button" class="btn secondary" id="geo-btn" style="align-self:flex-end">📍 Моё местоположение</button>
        </div>
      </div>
      <label class="switch" style="margin-bottom:16px">
        <input type="checkbox" id="f-public"> 🌍 Публичная — видна подписчикам в ленте и всем, у кого есть ссылка
      </label>
      <div class="form-actions">
        <button class="btn" id="save">Сохранить</button>
        ${editItemId ? '<button class="btn danger" id="del">Удалить</button>' : ''}
      </div>
    </div>`;

  if (item) fillForm(item);
  syncBlocks();
  renderPhotos();
  renderTags();
  renderTagSuggestions();

  // Кнопка «＋» и меню добавления блоков
  document.getElementById('add-btn').addEventListener('click', (e) => {
    e.stopPropagation();
    document.getElementById('add-menu').classList.toggle('open');
  });
  document.getElementById('add-menu').querySelectorAll('[data-add]').forEach((b) => {
    b.addEventListener('click', () => showBlock(b.dataset.add));
  });
  document.querySelectorAll('[data-hide]').forEach((b) => {
    b.addEventListener('click', () => hideBlock(b.dataset.hide));
  });
  // Клик мимо меню закрывает его
  document.addEventListener('click', (e) => {
    if (!e.target.closest('.add-row')) closeAddMenu();
  });

  document.getElementById('f-photos').addEventListener('change', (e) => {
    for (const f of e.target.files) {
      if (newFiles.length + existingPhotos.length - removedPhotoIds.length >= 10) break;
      newFiles.push(f);
    }
    e.target.value = '';
    renderPhotos();
  });

  const tagInput = document.getElementById('f-tag');
  tagInput.addEventListener('keydown', (e) => {
    if (e.key === 'Enter' || e.key === ',') {
      e.preventDefault();
      addTagFromInput();
    } else if (e.key === 'Backspace' && !tagInput.value && itemTags.length) {
      itemTags.pop();
      renderTags();
    }
  });
  tagInput.addEventListener('change', addTagFromInput);
  // Клик по свободному месту в боксе возвращает фокус в поле
  document.getElementById('tags-box').addEventListener('click', (e) => {
    if (e.target.id === 'tags-box') tagInput.focus();
  });

  document.getElementById('geo-btn').addEventListener('click', () => {
    if (!navigator.geolocation) return alert('Геолокация не поддерживается браузером');
    navigator.geolocation.getCurrentPosition(
      (pos) => {
        document.getElementById('f-lat').value = pos.coords.latitude.toFixed(6);
        document.getElementById('f-lng').value = pos.coords.longitude.toFixed(6);
      },
      () => alert('Не удалось определить местоположение'),
      { enableHighAccuracy: true, timeout: 10000 },
    );
  });

  document.getElementById('save').addEventListener('click', save);

  const del = document.getElementById('del');
  if (del) {
    del.addEventListener('click', async () => {
      if (!confirm('Удалить карточку вместе с фото?')) return;
      await api(`/api/items/${editItemId}`, { method: 'DELETE' });
      window.location.href = '/app.html';
    });
  }
}

function errBox() {
  return document.getElementById('error');
}

async function save() {
  const err = errBox();
  clearFormError(err);
  const btn = document.getElementById('save');
  btn.disabled = true;
  try {
    let id = editItemId;
    if (!editItemId) {
      const data = await api('/api/items', { method: 'POST', body: collectForm() });
      id = data.item.id;
    } else {
      await api(`/api/items/${editItemId}`, { method: 'PUT', body: collectForm() });
    }
    await deleteRemovedPhotos(id).catch(() => {});
    await uploadQueuedPhotos(id);
    // Новая карточка — возвращаемся на страницу «Мне нравится», редактирование — на просмотр карточки
    window.location.href = editItemId ? `/item.html?id=${id}` : '/app.html';
  } catch (e) {
    showFormError(err, e.message);
    btn.disabled = false;
  }
}

/* ---------- Инициализация ---------- */
(async () => {
  const me = await requireAuth();
  renderHeader(me, 'item');

  const err = errBox();
  // Куда вести «назад»: из редактирования — к просмотру, из создания — в книжку
  document.getElementById('back').href = editItemId ? `/item.html?id=${editItemId}` : '/app.html';

  try {
    if (editItemId) {
      const data = await api(`/api/items/${editItemId}`);
      if (!data.is_owner) {
        // Чужую карточку смотрим, а не редактируем
        window.location.href = `/item.html?id=${editItemId}`;
        return;
      }
      try {
        const tagsData = await api('/api/my-tags');
        myTagNames = tagsData.tags.map((t) => t.name);
      } catch { /* подсказки необязательны */ }
      existingPhotos = data.item.photos;
      renderForm(data.item);
    } else {
      try {
        const tagsData = await api('/api/my-tags');
        myTagNames = tagsData.tags.map((t) => t.name);
      } catch { /* подсказки необязательны */ }
      renderForm(null);
    }
  } catch (e) {
    showFormError(err, e.message);
    document.getElementById('page').innerHTML = '';
  }
})();
