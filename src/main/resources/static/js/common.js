/* like-it — общие помощники: api, шапка, карточки */
'use strict';

/* Эмодзи для знакомых тегов, остальные без эмодзи */
const KNOWN_TAG_EMOJI = {
  'чай': '🍵',
  'кофе': '☕',
  'вино': '🍷',
  'ресторан': '🍽️',
  'кафе': '🍰',
  'продукт': '🛒',
  'место': '📍',
  'десерт': '🍰',
  'ужин': '🌙',
  'завтрак': '🍳',
  'подарок': '🎁',
  'книга': '📚',
};

function tagEmoji(tag) {
  return KNOWN_TAG_EMOJI[tag] || '';
}

function tagPill(tag) {
  return `<span class="tag-pill">${tagEmoji(tag) ? tagEmoji(tag) + ' ' : ''}${escapeHtml(tag)}</span>`;
}

function escapeHtml(s) {
  return String(s ?? '')
    .replaceAll('&', '&amp;')
    .replaceAll('<', '&lt;')
    .replaceAll('>', '&gt;')
    .replaceAll('"', '&quot;')
    .replaceAll("'", '&#39;');
}

function fmtDate(sqlDate) {
  if (!sqlDate) return '';
  const d = new Date(String(sqlDate).replace(' ', 'T') + 'Z');
  if (Number.isNaN(d.getTime())) return sqlDate;
  return d.toLocaleDateString('ru-RU', { day: 'numeric', month: 'long', year: 'numeric' });
}

function mapLink(lat, lng) {
  return `https://yandex.ru/maps/?pt=${lng},${lat}&z=17&l=map`;
}

async function api(path, opts = {}) {
  const isForm = opts.body instanceof FormData;
  const res = await fetch(path, {
    ...opts,
    headers: opts.body && !isForm ? { 'Content-Type': 'application/json' } : undefined,
    body: opts.body ? (isForm ? opts.body : JSON.stringify(opts.body)) : undefined,
  });
  if (res.status === 401) {
    window.location.href = '/login.html';
    throw new Error('Требуется вход');
  }
  const data = await res.json().catch(() => ({}));
  if (!res.ok) throw new Error(data.error || 'Ошибка запроса');
  return data;
}

async function getMe() {
  try {
    const res = await fetch('/api/auth/me');
    if (!res.ok) return null;
    const data = await res.json();
    return data.user;
  } catch {
    return null;
  }
}

async function requireAuth() {
  const me = await getMe();
  if (!me) window.location.href = '/login.html';
  return me;
}

async function logout() {
  await fetch('/api/auth/logout', { method: 'POST' });
  window.location.href = '/login.html';
}

function renderHeader(me, active) {
  const host = document.getElementById('header');
  if (!host) return;
  const link = (href, label, key) =>
    `<a href="${href}" class="${active === key ? 'active' : ''}">${label}</a>`;
  host.innerHTML = `
    <div class="header-inner">
      <a href="/app.html" class="logo">like<span>·</span>it</a>
      <nav class="nav">
        ${link('/app.html', 'Мне нравится', 'app')}
        ${link('/feed.html', 'Друзьям нравится', 'feed')}
        ${me && me.role === 'admin' ? link('/admin.html', 'Админка', 'admin') : ''}
      </nav>
      <div class="header-right">
        <span class="header-user">${escapeHtml(me.display_name || me.username)}</span>
        <button class="btn small secondary" onclick="logout()">Выйти</button>
      </div>
    </div>`;
}

function showFormError(el, message) {
  if (!el) return;
  el.textContent = message;
  el.classList.add('show');
}

function clearFormError(el) {
  if (!el) return;
  el.textContent = '';
  el.classList.remove('show');
}

/** Плитка карточки для сеток (книжка, профиль, лента) */
function tileHtml(item, { showAuthor = false } = {}) {
  const photo = item.photos && item.photos.length
    ? `<img src="${escapeHtml(item.photos[0].url)}" alt="" loading="lazy">`
    : (item.tags && item.tags.length ? (tagEmoji(item.tags[0]) || '📌') : '📌');
  const icons = [];
  if (item.link) icons.push(`<a href="${escapeHtml(item.link)}" target="_blank" rel="noopener" title="Ссылка" onclick="event.stopPropagation()">🔗</a>`);
  if (item.lat != null && item.lng != null) icons.push(`<a href="${mapLink(item.lat, item.lng)}" target="_blank" rel="noopener" title="На карте" onclick="event.stopPropagation()">📍</a>`);
  const tags = (item.tags || []).slice(0, 3).map(tagPill).join('');
  return `
    <a class="tile" href="/item.html?id=${item.id}">
      <div class="tile-photo">${photo}
        ${tags ? `<span class="tile-badge">${tags}</span>` : ''}
      </div>
      <div class="tile-body">
        <div class="tile-title">${escapeHtml(item.title)}</div>
        ${item.place ? `<div class="tile-meta">📍 ${escapeHtml(item.place)}</div>` : ''}
        <div class="tile-meta">
          <span>${fmtDate(item.created_at)}</span>
          ${item.is_public ? '<span title="Публичная">🌍</span>' : '<span title="Только для вас">🔒</span>'}
          <span class="tile-icons">${icons.join('')}</span>
        </div>
        ${showAuthor && item.author ? `<div class="tile-author">by <b>${escapeHtml(item.author.display_name || item.author.username)}</b></div>` : ''}
      </div>
    </a>`;
}

function qs(name) {
  return new URLSearchParams(window.location.search).get(name);
}
