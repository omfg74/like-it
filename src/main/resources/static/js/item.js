'use strict';

const itemId = qs('id');
let existingPhotos = [];   // [{id, url}] уже сохранённые фото
const removedPhotoIds = []; // id фото, помеченных к удалению
let newFiles = [];          // File[] ещё не загруженные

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

function fillForm(item) {
  document.getElementById('f-title').value = item.title || '';
  document.getElementById('f-category').value = item.category || 'другое';
  document.getElementById('f-comment').value = item.comment || '';
  document.getElementById('f-link').value = item.link || '';
  document.getElementById('f-place').value = item.place || '';
  document.getElementById('f-lat').value = item.lat ?? '';
  document.getElementById('f-lng').value = item.lng ?? '';
  document.getElementById('f-public').checked = !!item.is_public;
}

function collectForm() {
  return {
    title: document.getElementById('f-title').value,
    category: document.getElementById('f-category').value,
    comment: document.getElementById('f-comment').value,
    link: document.getElementById('f-link').value.trim(),
    place: document.getElementById('f-place').value.trim(),
    lat: document.getElementById('f-lat').value,
    lng: document.getElementById('f-lng').value,
    is_public: document.getElementById('f-public').checked,
  };
}

async function uploadQueuedPhotos(id, errBox) {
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

/* ---------- Форма (создание / редактирование) ---------- */
function renderForm(item) {
  document.getElementById('page').innerHTML = `
    <div class="form-card">
      <h2 style="margin-top:0">${itemId ? 'Редактировать' : 'Новая карточка'}</h2>
      <label class="field"><span>Название *</span>
        <input type="text" id="f-title" placeholder="Чай, который зацепил">
      </label>
      <label class="field"><span>Категория</span>
        <select id="f-category">
          ${CATEGORIES.map(([c, e]) => `<option value="${c}">${e} ${c}</option>`).join('')}
        </select>
      </label>
      <label class="field"><span>Фотографии (до 10, по 10 МБ)</span></label>
      <div class="photo-grid" id="photo-grid"></div>
      <label class="upload-drop" id="drop">
        📷 Нажмите, чтобы выбрать фото
        <input type="file" id="f-photos" accept="image/jpeg,image/png,image/gif,image/webp" multiple hidden>
      </label>
      <label class="field"><span>Комментарий</span>
        <textarea id="f-comment" placeholder="Чем понравилось, с чем сочетать, сколько стоил…"></textarea>
      </label>
      <label class="field"><span>Ссылка</span>
        <input type="url" id="f-link" placeholder="https://…">
      </label>
      <label class="field"><span>Место</span>
        <input type="text" id="f-place" placeholder="Название или адрес">
      </label>
      <div class="field-label">Геолокация</div>
      <div class="field-row" style="margin-bottom:14px">
        <label class="field" style="margin:0"><span>Широта</span><input type="number" step="any" id="f-lat" placeholder="55.75"></label>
        <label class="field" style="margin:0"><span>Долгота</span><input type="number" step="any" id="f-lng" placeholder="37.62"></label>
        <button type="button" class="btn secondary" id="geo-btn" style="align-self:flex-end">📍 Моё местоположение</button>
      </div>
      <label class="switch" style="margin-bottom:16px">
        <input type="checkbox" id="f-public"> 🌍 Публичная — видна подписчикам в ленте и всем, у кого есть ссылка
      </label>
      <div class="form-actions">
        <button class="btn" id="save">Сохранить</button>
        ${itemId ? '<button class="btn danger" id="del">Удалить</button>' : ''}
      </div>
    </div>`;

  if (item) fillForm(item);
  renderPhotos();

  document.getElementById('f-photos').addEventListener('change', (e) => {
    for (const f of e.target.files) {
      if (newFiles.length + existingPhotos.length - removedPhotoIds.length >= 10) break;
      newFiles.push(f);
    }
    e.target.value = '';
    renderPhotos();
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

  document.getElementById('save').addEventListener('click', () => save(errBox()));

  const del = document.getElementById('del');
  if (del) {
    del.addEventListener('click', async () => {
      if (!confirm('Удалить карточку вместе с фото?')) return;
      await api(`/api/items/${itemId}`, { method: 'DELETE' });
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
    let id = itemId;
    if (!itemId) {
      const data = await api('/api/items', { method: 'POST', body: collectForm() });
      id = data.item.id;
    } else {
      await api(`/api/items/${itemId}`, { method: 'PUT', body: collectForm() });
    }
    await deleteRemovedPhotos(id).catch(() => {});
    await uploadQueuedPhotos(id);
    window.location.href = `/item.html?id=${id}`;
  } catch (e) {
    showFormError(err, e.message);
    btn.disabled = false;
  }
}

/* ---------- Просмотр (публичная карточка / чужая) ---------- */
function renderView(item) {
  const a = item.author;
  const rows = [];
  rows.push(`<div class="row"><span class="k">Категория</span><span class="pill cat">${catEmoji(item.category)} ${escapeHtml(catLabel(item.category))}</span></div>`);
  if (item.link) rows.push(`<div class="row"><span class="k">Ссылка</span><a href="${escapeHtml(item.link)}" target="_blank" rel="noopener">${escapeHtml(item.link)}</a></div>`);
  if (item.place) rows.push(`<div class="row"><span class="k">Место</span>${escapeHtml(item.place)}</div>`);
  if (item.lat != null && item.lng != null) {
    rows.push(`<div class="row"><span class="k">На карте</span><a href="${mapLink(item.lat, item.lng)}" target="_blank" rel="noopener">📍 открыть в Яндекс.Картах</a></div>`);
  }
  rows.push(`<div class="row"><span class="k">Добавлено</span>${fmtDate(item.created_at)} <span class="pill ${item.is_public ? 'pub' : 'priv'}">${item.is_public ? '🌍 публичная' : '🔒 приватная'}</span></div>`);
  if (a) rows.push(`<div class="row"><span class="k">Автор</span><a href="/user.html?username=${encodeURIComponent(a.username)}">${escapeHtml(a.display_name || a.username)}</a></div>`);

  document.getElementById('page').innerHTML = `
    <div class="form-card">
      <h2 style="margin-top:0">${escapeHtml(item.title)}</h2>
      ${item.photos.length ? `<div class="view-photos">${item.photos.map((p) => `<img src="${escapeHtml(p.url)}" alt="" loading="lazy">`).join('')}</div>` : ''}
      ${item.comment ? `<p style="white-space:pre-wrap">${escapeHtml(item.comment)}</p>` : ''}
      <div class="view-meta">${rows.join('')}</div>
    </div>`;
}

/* ---------- Инициализация ---------- */
(async () => {
  const me = await getMe();
  renderHeader(me || { username: '', display_name: '', role: '' }, 'item');
  // Для анонима на публичной карточке шапку рисуем упрощённо
  if (!me) {
    document.getElementById('header').innerHTML = `
      <div class="header-inner">
        <a href="/" class="logo">like<span>·</span>it</a>
        <div class="header-right"><a class="btn small" href="/login.html">Войти</a></div>
      </div>`;
  }

  const err = errBox();
  if (!itemId) {
    if (!me) { window.location.href = '/login.html'; return; }
    renderForm(null);
    return;
  }

  try {
    const data = await api(`/api/items/${itemId}`);
    document.getElementById('back').href = me ? '/app.html' : `javascript:history.back()`;
    if (data.is_owner) {
      existingPhotos = data.item.photos;
      renderForm(data.item);
    } else {
      renderView(data.item);
    }
  } catch (e) {
    showFormError(err, e.message);
    document.getElementById('page').innerHTML = '';
  }
})();
