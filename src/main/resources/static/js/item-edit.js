'use strict';

/* Создание и редактирование карточки (/item-edit.html) */

const editItemId = qs('id');
const wantSourceId = qs('from-want');
let wantAttempt;
let existingPhotos = [];   // [{id, url}] уже сохранённые фото
const removedPhotoIds = []; // id фото, помеченных к удалению
let newFiles = [];          // [{key, file}] ещё не загруженные
let newFileSeq = 1;
let selectedKey = '';       // e:<id> или n:<key> — фото для распознавания
let itemTags = [];          // теги карточки
let myTagNames = [];        // подсказки: теги пользователя
let visibleBlocks = { photo: false, link: false, geo: false }; // необязательные блоки формы
let previewUrls = [];
let visionStatus = null;
let visionStatusError = null;
let recognizing = false;
let recognizedPhoto = '';
let linkTimer = 0;
let importSeq = 0;
let importRequest = null;
let titleEditedDuringImport = false;
let commentEditedDuringImport = false;
let importedPreview = null;
let linkHint = '';
let linkHintWarn = false;
let persistedId = editItemId || '';
let applyingPreview = false;
let lastAppliedLink = '';

const BLOCK_IDS = { photo: 'block-photo', link: 'block-link', geo: 'block-geo' };

function keptSavedPhotos() {
  return existingPhotos.filter((p) => !removedPhotoIds.includes(p.id)).length;
}

function clearImportedPreview() {
  if (importedPreview && importedPreview.url) URL.revokeObjectURL(importedPreview.url);
  importedPreview = null;
}

function fileFromPreview(image) {
  const binary = atob(image.base64);
  const bytes = new Uint8Array(binary.length);
  for (let i = 0; i < binary.length; i += 1) bytes[i] = binary.charCodeAt(i);
  const type = image.content_type || 'application/octet-stream';
  const ext = type.includes('png') ? 'png' : type.includes('gif') ? 'gif' : type.includes('webp') ? 'webp' : 'jpg';
  return new File([bytes], 'link.' + ext, { type });
}

function renderLinkHint() {
  const el = document.getElementById('link-import-hint');
  if (!el) return;
  el.textContent = linkHint;
  el.classList.toggle('warn', linkHintWarn);
}

function photoKeys() {
  const keys = [];
  for (const p of existingPhotos) {
    if (!removedPhotoIds.includes(p.id)) keys.push('e:' + p.id);
  }
  for (const file of newFiles) keys.push('n:' + file.key);
  return keys;
}

function syncSelection() {
  const keys = photoKeys();
  if (keys.length === 1) selectedKey = keys[0];
  else if (!keys.includes(selectedKey)) selectedKey = '';
}

function photoCellHtml(p) {
  const key = 'e:' + p.id;
  return `
    <div class="photo-cell${selectedKey === key ? ' picked' : ''}" data-key="${key}" title="Выбрать для распознавания">
      <img src="${escapeHtml(p.url)}" alt="">
      <button type="button" class="photo-del" data-id="${p.id}" title="Удалить фото">✕</button>
    </div>`;
}

function newFileCellHtml(entry) {
  const key = 'n:' + entry.key;
  const url = URL.createObjectURL(entry.file);
  previewUrls.push(url);
  return `
    <div class="photo-cell${selectedKey === key ? ' picked' : ''}" data-key="${key}" title="Выбрать для распознавания">
      <img src="${url}" alt="">
      <button type="button" class="photo-del" data-new="${entry.key}" title="Убрать">✕</button>
    </div>`;
}

function importedCellHtml() {
  if (!importedPreview) return '';
  return `
    <div class="photo-cell" title="Фото со страницы">
      <img src="${escapeHtml(importedPreview.url)}" alt="">
      <button type="button" class="photo-del" data-imported="1" title="Убрать">✕</button>
    </div>`;
}

function renderPhotos() {
  const host = document.getElementById('photo-grid');
  if (!host) return;
  for (const url of previewUrls) URL.revokeObjectURL(url);
  previewUrls = [];
  syncSelection();
  if (recognizedPhoto && recognizedPhoto !== selectedKey) {
    const suggestion = document.getElementById('vision-suggest');
    suggestion.replaceChildren();
    suggestion.hidden = true;
    recognizedPhoto = '';
  }
  const cells = [
    ...existingPhotos.filter((p) => !removedPhotoIds.includes(p.id)).map(photoCellHtml),
    ...newFiles.map(newFileCellHtml),
    importedCellHtml(),
  ].join('');
  host.innerHTML = cells || '';
  host.querySelectorAll('[data-id]').forEach((btn) => {
    btn.addEventListener('click', (e) => {
      e.stopPropagation();
      removedPhotoIds.push(Number(btn.dataset.id));
      renderPhotos();
    });
  });
  host.querySelectorAll('[data-new]').forEach((btn) => {
    btn.addEventListener('click', (e) => {
      e.stopPropagation();
      newFiles = newFiles.filter((file) => String(file.key) !== btn.dataset.new);
      renderPhotos();
    });
  });
  host.querySelectorAll('[data-imported]').forEach((btn) => {
    btn.addEventListener('click', (e) => {
      e.stopPropagation();
      clearImportedPreview();
      renderPhotos();
      syncBlocks();
    });
  });
  host.querySelectorAll('.photo-cell').forEach((cell) => {
    cell.addEventListener('click', () => {
      if (!cell.dataset.key) return;
      selectedKey = cell.dataset.key;
      renderPhotos();
    });
  });
  renderVisionControl();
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
  if (photoRemove) photoRemove.hidden = existingPhotos.length > 0 || newFiles.length > 0 || !!importedPreview;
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
    selectedKey = '';
    clearImportedPreview();
    renderPhotos();
  } else if (key === 'link') {
    document.getElementById('f-link').value = '';
    importSeq += 1;
    importRequest = null;
    clearImportedPreview();
    linkHint = '';
    linkHintWarn = false;
    renderLinkHint();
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
  for (const entry of newFiles) fd.append('photos', entry.file);
  await api(`/api/items/${id}/photos`, { method: 'POST', body: fd });
}

/** Кнопка активна только после подтверждения сервером, что модель принимает изображения. */
function visionButtonState(status, statusError, keys, selected) {
  if (statusError) {
    return { disabled: true, reason: 'Не удалось получить статус распознавания' };
  }
  if (!status) {
    return { disabled: true, reason: 'Проверяем доступность модели' };
  }
  if (status.available !== true) {
    if (typeof status.reason !== 'string' || !status.reason.trim()) {
      return { disabled: true, reason: 'Не удалось получить статус распознавания' };
    }
    return { disabled: true, reason: status.reason.trim() };
  }
  if (!keys.length) return { disabled: true, reason: 'Добавьте фото этикетки' };
  if (!selected || !keys.includes(selected)) {
    return { disabled: true, reason: 'Выберите фото для распознавания' };
  }
  return { disabled: false, reason: '' };
}

function renderVisionControl() {
  const btn = document.getElementById('recognize');
  const reason = document.getElementById('vision-reason');
  const notice = document.getElementById('vision-notice');
  if (!btn || !reason || !notice) return;
  const state = visionButtonState(visionStatus, visionStatusError, photoKeys(), selectedKey);
  btn.disabled = recognizing || state.disabled;
  reason.textContent = recognizing ? 'Распознаём этикетку…' : state.reason;
  if (visionStatus && visionStatus.available === true && visionStatus.service) {
    notice.textContent = 'Выбранное фото будет отправлено на ' + visionStatus.service
      + '. Распознавание ничего не записывает в карточку.';
  } else {
    notice.textContent = '';
  }
}

async function loadVisionStatus() {
  try {
    const status = await api('/api/vision/status');
    if (typeof status.available !== 'boolean' || typeof status.reason !== 'string') {
      throw new Error('Сервер не сообщил, доступна ли модель');
    }
    visionStatus = status;
    visionStatusError = null;
  } catch (e) {
    visionStatus = null;
    visionStatusError = e.message || 'Не удалось получить статус распознавания';
  }
  renderVisionControl();
}

function addSuggestedTags(tags) {
  let skipped = 0;
  for (const raw of tags) {
    const tag = normalizeTag(raw);
    if (!tag || itemTags.includes(tag)) continue;
    if (itemTags.length >= 10) {
      skipped += 1;
      continue;
    }
    itemTags.push(tag);
  }
  renderTags();
  return skipped;
}

function showSuggestion(data) {
  const host = document.getElementById('vision-suggest');
  if (!host) return;
  if (typeof data.title !== 'string' || !Array.isArray(data.tags) || typeof data.readable !== 'boolean') {
    showFormError(errBox(), 'Модель вернула некорректный ответ');
    return;
  }
  host.hidden = false;
  if (!data.readable) {
    host.innerHTML = '<p>Не удалось разобрать надписи на этикетке. Название и теги не изменены.</p>';
    return;
  }
  const current = document.getElementById('f-title').value.trim();
  const titleButton = data.title
    ? `<button type="button" class="btn small" id="apply-title">${current ? 'Заменить название' : 'Подставить название'}</button>`
    : '<p>Название на этикетке не разобрано.</p>';
  const tagsButton = data.tags.length
    ? `<p>Теги: ${data.tags.map((tag) => escapeHtml(tag)).join(', ')}</p>
       <button type="button" class="btn small" id="apply-tags">Добавить теги</button>`
    : '';
  host.innerHTML = `
    <p><b>Предложение</b></p>
    ${data.title ? `<p>Название: ${escapeHtml(data.title)}</p>${titleButton}` : titleButton}
    ${tagsButton}
    ${data.title ? '<div class="vision-duplicates" aria-live="polite"></div>' : ''}`;
  document.getElementById('apply-title')?.addEventListener('click', () => {
    document.getElementById('f-title').value = data.title;
  });
  document.getElementById('apply-tags')?.addEventListener('click', () => {
    const skipped = addSuggestedTags(data.tags);
    const btn = document.getElementById('apply-tags');
    if (btn) btn.textContent = skipped
      ? 'Добавлены не все теги: в карточке не больше 10'
      : 'Теги добавлены';
  });
  if (data.title) void showDuplicateSuggestions(data.title, host.querySelector('.vision-duplicates'));
}

async function showDuplicateSuggestions(title, host) {
  const body = { title };
  if (persistedId) body.exclude_id = Number(persistedId);
  try {
    const { suggestions } = await api('/api/items/duplicate-suggestions', { method: 'POST', body });
    if (!host.isConnected || !suggestions.length) return;
    const heading = document.createElement('p');
    heading.textContent = 'Уже сохраняли? Похожие карточки:';
    const list = document.createElement('ul');
    for (const { id, title } of suggestions) {
      const entry = document.createElement('li');
      const link = document.createElement('a');
      link.href = `/item.html?id=${encodeURIComponent(id)}`;
      link.textContent = title;
      link.target = '_blank';
      link.rel = 'noopener';
      entry.append(link);
      list.append(entry);
    }
    host.append(heading, list);
  } catch (e) {
    if (host.isConnected) host.textContent = `Не удалось проверить похожие карточки: ${e.message}`;
  }
}

async function recognize() {
  const btn = document.getElementById('recognize');
  if (!btn || btn.disabled) return;
  const err = errBox();
  clearFormError(err);
  const state = visionButtonState(visionStatus, visionStatusError, photoKeys(), selectedKey);
  if (state.disabled) return;
  const key = selectedKey;
  recognizing = true;
  renderVisionControl();
  try {
    let data;
    if (key.startsWith('n:')) {
      const entry = newFiles.find((file) => 'n:' + file.key === key);
      if (!entry) throw new Error('Выберите фото для распознавания');
      const fd = new FormData();
      fd.append('photo', entry.file, entry.file.name || 'label.jpg');
      data = await api('/api/items/recognize', { method: 'POST', body: fd });
    } else if (key.startsWith('e:') && editItemId) {
      data = await api(`/api/items/${editItemId}/photos/${key.slice(2)}/recognize`, { method: 'POST' });
    } else {
      throw new Error('Выберите фото для распознавания');
    }
    if (key === selectedKey) {
      recognizedPhoto = key;
      showSuggestion(data);
    }
  } catch (e) {
    if (key === selectedKey) showFormError(err, e.message);
    await loadVisionStatus();
  } finally {
    recognizing = false;
    renderVisionControl();
  }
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
      ${wantSourceId ? `<p class="hint">Попробовал · <a href="item.html?id=${encodeURIComponent(wantSourceId)}">Открыть оригинал</a>.
        Карточка останется в want-it, пока вы не сохраните свою.</p>` : ''}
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
      <div class="vision-box" id="vision-box">
        <div class="field-label">Этикетка на фото</div>
        <div class="form-actions" style="margin-top:0">
          <button type="button" class="btn secondary" id="recognize" disabled>Распознать</button>
          <span class="vision-reason" id="vision-reason">Проверяем доступность модели</span>
        </div>
        <p class="hint" id="vision-notice"></p>
        <div class="vision-suggest" id="vision-suggest" hidden></div>
      </div>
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
        <label class="field" style="margin-bottom:0">
          <input type="url" id="f-link" placeholder="https://…">
        </label>
        <p class="hint" id="link-import-hint"></p>
      </div>
      <div id="block-geo" hidden>
        <div class="field-label block-head"><span>Геолокация</span>
          <button type="button" class="block-remove" data-hide="geo" title="Убрать блок">убрать ✕</button>
        </div>
        <label class="field"><span>Место</span>
          <input type="text" id="f-place" placeholder="Название или адрес">
        </label>
        <div class="field-row" style="margin-bottom:0">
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
  if (wantSourceId || qs('recognize') === '1') visibleBlocks.photo = true;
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
    let added = false;
    for (const f of e.target.files) {
      if (newFiles.length + existingPhotos.length - removedPhotoIds.length >= 10) break;
      newFiles.push({ key: newFileSeq, file: f });
      newFileSeq += 1;
      added = true;
    }
    e.target.value = '';
    if (added) {
      importSeq += 1;
      importRequest = null;
      clearImportedPreview();
    }
    renderPhotos();
  });
  bindLinkImport();
  document.getElementById('recognize').addEventListener('click', recognize);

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
  if (qs('recognize') === '1') document.getElementById('vision-box')?.scrollIntoView({ block: 'center' });
  loadVisionStatus();

  const del = document.getElementById('del');
  if (del) {
    del.addEventListener('click', async () => {
      if (!confirm('Удалить карточку вместе с фото?')) return;
      await api(`/api/items/${editItemId}`, { method: 'DELETE' });
      window.location.href = '/app.html';
    });
  }
}

function bindLinkImport() {
  const input = document.getElementById('f-link');
  const title = document.getElementById('f-title');
  const comment = document.getElementById('f-comment');
  if (!input || !title || !comment) return;
  let pasteAt = 0;
  title.addEventListener('input', () => {
    if (applyingPreview || !importRequest) return;
    titleEditedDuringImport = true;
  });
  comment.addEventListener('input', () => {
    if (applyingPreview || !importRequest) return;
    commentEditedDuringImport = true;
  });
  input.addEventListener('paste', () => {
    pasteAt = Date.now();
    clearTimeout(linkTimer);
    linkTimer = setTimeout(() => startLinkImport('paste'), 0);
  });
  input.addEventListener('change', () => {
    clearTimeout(linkTimer);
    startLinkImport('change');
  });
  input.addEventListener('input', () => {
    if (Date.now() - pasteAt < 50) return;
    clearTimeout(linkTimer);
    linkTimer = setTimeout(() => startLinkImport('input'), 500);
  });
}

function startLinkImport(trigger) {
  const input = document.getElementById('f-link');
  if (!input) return;
  const link = input.value.trim();
  const fetchIt = LinkImport.shouldFetch({
    reason: 'edit',
    link,
    keptSavedPhotos: keptSavedPhotos(),
    userPhotos: newFiles.length,
  });
  if (importedPreview && importedPreview.link !== link) clearImportedPreview();
  if (!fetchIt) {
    importSeq += 1;
    importRequest = null;
    if (keptSavedPhotos() > 0 || newFiles.length > 0) {
      linkHint = '';
      linkHintWarn = false;
    }
    renderPhotos();
    renderLinkHint();
    return;
  }
  if (importRequest && importRequest.link === link) return;
  if (trigger !== 'paste' && lastAppliedLink === link && !linkHintWarn) return;
  const id = importSeq + 1;
  importSeq = id;
  importRequest = { id, link };
  titleEditedDuringImport = false;
  commentEditedDuringImport = false;
  linkHint = 'Смотрю страницу…';
  linkHintWarn = false;
  renderLinkHint();
  api('/api/items/link-preview', { method: 'POST', body: { url: link } })
    .then((data) => applyLinkResponse(id, data))
    .catch((e) => applyLinkResponse(id, {
      fetched: false,
      url: link,
      error: e.message || 'Сервер не сообщил причину',
    }));
}

function applyLinkResponse(requestId, data) {
  const form = {
    requestId: importRequest ? importRequest.id : null,
    link: document.getElementById('f-link').value.trim(),
    title: document.getElementById('f-title').value,
    comment: document.getElementById('f-comment').value,
    titleEdited: titleEditedDuringImport,
    commentEdited: commentEditedDuringImport,
    keptSavedPhotos: keptSavedPhotos(),
    userPhotos: newFiles.length,
    error: linkHintWarn ? linkHint : '',
    showImage: !!importedPreview,
    imageError: '',
  };
  const response = {
    responseId: requestId,
    responseLink: data.url,
    fetched: data.fetched === true,
    error: data.fetched === false
      ? (typeof data.error === 'string' && data.error.trim() ? data.error.trim() : 'Сервер не сообщил причину')
      : '',
    previewTitle: typeof data.title === 'string' ? data.title : '',
    previewDescription: typeof data.description === 'string' ? data.description : '',
    hasImage: !!(data.image && data.image.base64),
    imageError: typeof data.image_error === 'string' ? data.image_error : '',
  };
  const next = LinkImport.formAfter(form, response);
  if (!next.applied) return;
  importRequest = null;
  applyingPreview = true;
  document.getElementById('f-title').value = next.title;
  document.getElementById('f-comment').value = next.comment;
  applyingPreview = false;
  clearImportedPreview();
  if (next.showImage) {
    const file = fileFromPreview(data.image);
    importedPreview = { link: data.url, file, url: URL.createObjectURL(file) };
    visibleBlocks.photo = true;
  }
  if (data.fetched === true) lastAppliedLink = data.url;
  if (!data.fetched) {
    linkHint = next.error;
    linkHintWarn = true;
  } else if (!next.title.trim() && !next.comment.trim() && !next.showImage) {
    linkHint = 'Страница открылась, но название, описание и фото на ней не найдены. Сохранить можно вручную.';
    linkHintWarn = false;
  } else {
    linkHint = 'Подставил то, что нашлось на странице. Сохранение — кнопкой «Сохранить».';
    if (next.imageError) linkHint += ' ' + next.imageError;
    linkHintWarn = !!next.imageError;
  }
  renderPhotos();
  renderLinkHint();
  syncBlocks();
}

function errBox() {
  return document.getElementById('error');
}

function triedApiPath() {
  return `/api/items/${encodeURIComponent(wantSourceId)}/tried`;
}

function openSavedTrial(id) {
  if (!Number.isSafeInteger(id) || id < 1) throw new Error('Сервер не вернул номер сохранённой карточки');
  window.location.replace(`item.html?id=${id}`);
}

async function loadTriedSeed() {
  if (editItemId !== null || !/^[1-9][0-9]*$/.test(wantSourceId)) {
    throw new Error('Некорректная ссылка на оригинал');
  }
  const url = new URL(window.location.href);
  wantAttempt = url.searchParams.get('attempt');
  if (wantAttempt === null) {
    // getRandomValues доступен и при локальном доступе по HTTP.
    wantAttempt = Array.from(crypto.getRandomValues(new Uint8Array(16)),
      (byte) => byte.toString(16).padStart(2, '0')).join('');
    url.searchParams.set('attempt', wantAttempt);
    history.replaceState(null, '', url);
  }
  return api(`${triedApiPath()}?attempt=${encodeURIComponent(wantAttempt)}`, { cache: 'no-store' });
}

async function saveTried() {
  const item = collectForm();
  const fd = new FormData();
  fd.append('attempt', wantAttempt);
  fd.append('item', new Blob([JSON.stringify(item)], { type: 'application/json' }));
  for (const entry of newFiles) fd.append('photos', entry.file);
  if (LinkImport.shouldAttach({
    importedLink: importedPreview?.link,
    formLink: item.link,
    keptSavedPhotos: keptSavedPhotos(),
    userPhotos: newFiles.length,
  })) {
    fd.append('photos', importedPreview.file);
  }
  const data = await api(triedApiPath(), { method: 'POST', body: fd });
  if (data.replayed === true) {
    alert('Эта карточка уже сохранена предыдущей попыткой. Открываем сохранённую версию; при необходимости её можно отредактировать.');
  }
  openSavedTrial(data.item_id);
}

async function save() {
  const err = errBox();
  clearFormError(err);
  const btn = document.getElementById('save');
  if (btn.disabled) return;
  if (wantSourceId) {
    btn.disabled = true;
    try {
      await saveTried();
    } catch (e) {
      showFormError(err, e.message);
      err.scrollIntoView({ block: 'nearest' });
      btn.disabled = false;
    }
    return;
  }
  const plan = LinkImport.savePlan({ persistedId });
  if (plan.blocked) return;
  btn.disabled = true;
  try {
    let id = plan.itemId;
    if (plan.method === 'create') {
      const data = await api('/api/items', { method: 'POST', body: collectForm() });
      id = data.item.id;
      persistedId = String(id);
      if (!editItemId) history.replaceState(null, '', `/item-edit.html?id=${id}`);
    } else {
      await api(`/api/items/${id}`, { method: 'PUT', body: collectForm() });
    }
    await deleteRemovedPhotos(id);
    await uploadQueuedPhotos(id);
    const fresh = await api(`/api/items/${id}`);
    if (LinkImport.shouldAttachAfterRefresh({
      importedLink: importedPreview ? importedPreview.link : '',
      formLink: document.getElementById('f-link').value.trim(),
      keptSavedPhotos: keptSavedPhotos(),
      userPhotos: newFiles.length,
    }, fresh.item)) {
      const fd = new FormData();
      fd.append('photos', importedPreview.file, importedPreview.file.name || 'link.jpg');
      await api(`/api/items/${id}/photos`, { method: 'POST', body: fd });
    }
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
  if (!me) return;
  renderHeader(me, 'item');

  const err = errBox();
  document.getElementById('back').href = wantSourceId !== null
    ? 'want.html'
    : editItemId ? `/item.html?id=${editItemId}` : '/app.html';

  try {
    if (editItemId && wantSourceId === null) {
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
      let item = null;
      if (wantSourceId !== null) {
        const seed = await loadTriedSeed();
        if (Object.hasOwn(seed, 'item_id')) return openSavedTrial(seed.item_id);
        if (typeof seed.title !== 'string') throw new Error('Сервер не вернул название оригинала');
        item = { title: seed.title };
      }
      try {
        const tagsData = await api('/api/my-tags');
        myTagNames = tagsData.tags.map((t) => t.name);
      } catch { /* подсказки необязательны */ }
      renderForm(item);
    }
  } catch (e) {
    showFormError(err, e.message);
    document.getElementById('page').innerHTML = '';
  }
})();
