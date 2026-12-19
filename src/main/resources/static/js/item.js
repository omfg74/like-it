'use strict';

/* Просмотр карточки (/item.html). Создание и редактирование — на /item-edit.html */

const viewItemId = qs('id');
let viewPhotos = [];   // [{id, url}] фото текущей карточки
let lightboxIdx = -1;  // открытое в лайтбоксе фото, -1 — закрыт

/* ---------- Лайтбокс (фото на весь экран) ---------- */
function ensureLightbox() {
  if (document.getElementById('lightbox')) return;
  const lb = document.createElement('div');
  lb.id = 'lightbox';
  lb.className = 'lightbox';
  lb.innerHTML = `
    <button type="button" class="lb-close" title="Закрыть">✕</button>
    <button type="button" class="lb-nav lb-prev" title="Предыдущее фото">‹</button>
    <img id="lb-img" src="" alt="">
    <button type="button" class="lb-nav lb-next" title="Следующее фото">›</button>`;
  document.body.appendChild(lb);
  lb.addEventListener('click', (e) => {
    if (e.target === lb || e.target.classList.contains('lb-close')) closeLightbox();
    else if (e.target.classList.contains('lb-prev')) stepLightbox(-1);
    else if (e.target.classList.contains('lb-next')) stepLightbox(1);
  });
  document.addEventListener('keydown', (e) => {
    const box = document.getElementById('lightbox');
    if (!box || !box.classList.contains('open')) return;
    if (e.key === 'Escape') closeLightbox();
    else if (e.key === 'ArrowLeft') stepLightbox(-1);
    else if (e.key === 'ArrowRight') stepLightbox(1);
  });
}

function openLightbox(idx) {
  ensureLightbox();
  lightboxIdx = idx;
  renderLightbox();
}

function closeLightbox() {
  const box = document.getElementById('lightbox');
  if (box) box.classList.remove('open');
  lightboxIdx = -1;
}

function stepLightbox(delta) {
  if (!viewPhotos.length) return;
  lightboxIdx = (lightboxIdx + delta + viewPhotos.length) % viewPhotos.length;
  renderLightbox();
}

function renderLightbox() {
  const box = document.getElementById('lightbox');
  const img = document.getElementById('lb-img');
  if (!box || !img) return;
  img.src = viewPhotos[lightboxIdx].url;
  box.classList.add('open');
  const single = viewPhotos.length < 2;
  box.querySelector('.lb-prev').style.display = single ? 'none' : '';
  box.querySelector('.lb-next').style.display = single ? 'none' : '';
}

function recommendationThanksLabel(thanked) {
  return thanked ? 'Отозвать благодарность' : 'Поблагодарить за рекомендацию';
}

function bindRecommendationThanks(itemId, thanked) {
  const button = document.getElementById('recommendation-thanks');
  const error = document.getElementById('error');
  button.addEventListener('click', async () => {
    if (button.disabled) return;
    const desired = !thanked;
    clearFormError(error);
    button.disabled = true;
    try {
      const data = await api(`/api/items/${itemId}/recommendation-thanks`, {
        method: 'PUT', body: { thanked: desired },
      });
      if (data.thanked !== desired) throw new Error('Сервер не подтвердил изменение благодарности');
      thanked = data.thanked;
      button.textContent = recommendationThanksLabel(thanked);
      button.parentElement.hidden = !data.available;
    } catch (e) {
      showFormError(error, e.message);
    } finally {
      button.disabled = false;
    }
  });
}

/* ---------- Просмотр ---------- */
function renderView(item, isOwner) {
  const a = item.author;
  const rows = [];
  const tags = item.tags || [];
  const photos = item.photos || [];
  viewPhotos = photos;
  if (tags.length) {
    rows.push(`<div class="row"><span class="k">Теги</span><span>${tags.map(tagPill).join(' ')}</span></div>`);
  }
  const link = safeHttpUrl(item.link);
  if (link) rows.push(`<div class="row"><span class="k">Ссылка</span><a href="${escapeHtml(link)}" target="_blank" rel="noopener">${escapeHtml(link)}</a></div>`);
  const originalId = item.original_item_id;
  if (Number.isSafeInteger(originalId) && originalId > 0) {
    rows.push(`<div class="row"><span class="k">Оригинал</span><a href="item.html?id=${originalId}">Открыть исходную карточку</a></div>`);
  }
  const thanksCount = item.recommendation_thanks_count;
  if (isOwner && Number.isSafeInteger(thanksCount) && thanksCount > 0) {
    rows.push(`<div class="row">Благодарностей за рекомендацию: ${thanksCount}</div>`);
  }
  const canThank = isOwner && typeof item.recommendation_thanked === 'boolean';
  if (item.place) rows.push(`<div class="row"><span class="k">Место</span>${escapeHtml(item.place)}</div>`);
  if (item.lat != null && item.lng != null) {
    rows.push(`<div class="row"><span class="k">На карте</span><a href="${mapLink(item.lat, item.lng)}" target="_blank" rel="noopener">📍 открыть в Яндекс.Картах</a></div>`);
  }
  rows.push(`<div class="row"><span class="k">Добавлено</span>${fmtDate(item.created_at)} <span class="pill ${item.is_public ? 'pub' : 'priv'}">${item.is_public ? '🌍 публичная' : '🔒 приватная'}</span></div>`);
  if (a) rows.push(`<div class="row"><span class="k">Автор</span><a href="/user.html?username=${encodeURIComponent(a.username)}">${escapeHtml(a.display_name || a.username)}</a></div>`);

  document.getElementById('page').innerHTML = `
    <div class="form-card">
      <div class="view-head">
        <h2>${escapeHtml(item.title)}</h2>
        ${isOwner ? `<span class="view-actions">
          <a class="btn small secondary" href="/item-edit.html?id=${item.id}&recognize=1">Распознать</a>
          <a class="btn small secondary edit-btn" href="/item-edit.html?id=${item.id}" title="Редактировать">✏️</a>
        </span>` : ''}
      </div>
      ${photos.length ? `<div class="view-photos">${photos.map((p, i) =>
        `<img src="${escapeHtml(p.url)}" alt="" loading="lazy" data-photo-idx="${i}" title="Открыть на весь экран">`).join('')}</div>` : ''}
      ${item.comment ? `<p style="white-space:pre-wrap">${escapeHtml(item.comment)}</p>` : ''}
      <div class="view-meta">${rows.join('')}</div>
      ${canThank ? `<div class="want-bar"><button type="button" class="btn small secondary"
        id="recommendation-thanks">${recommendationThanksLabel(item.recommendation_thanked)}</button></div>` : ''}
      ${wantBtnHtml(item) ? `<div class="want-bar">${wantBtnHtml(item)}</div>` : ''}
    </div>`;

  if (canThank) bindRecommendationThanks(item.id, item.recommendation_thanked);
  document.querySelectorAll('#page [data-photo-idx]').forEach((img) => {
    img.addEventListener('click', () => openLightbox(Number(img.dataset.photoIdx)));
  });
}

/* ---------- Инициализация ---------- */
(async () => {
  const me = await getMe();
  renderHeader(me || { username: '', display_name: '', role: '' }, 'item');
  if (!me) {
    document.getElementById('header').innerHTML = `
      <div class="header-inner">
        <a href="/" class="logo">like<span>·</span>it</a>
        <div class="header-right"><a class="btn small" href="/login.html">Войти</a></div>
      </div>`;
  }

  const err = document.getElementById('error');
  if (!viewItemId) {
    // Без id страница просмотра не имеет смысла — отправляем на форму создания
    window.location.href = '/item-edit.html';
    return;
  }

  try {
    const data = await api(`/api/items/${viewItemId}`);
    document.getElementById('back').href = me ? '/app.html' : 'javascript:history.back()';
    renderView(data.item, data.is_owner);
    void loadRelatedItems(data.item);
  } catch (e) {
    showFormError(err, e.message);
    document.getElementById('page').innerHTML = '';
  }
})();
