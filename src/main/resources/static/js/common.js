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

/** Только абсолютные http(s). javascript: и прочие схемы в href не попадают. */
function safeHttpUrl(s) {
  const raw = String(s ?? '').trim();
  if (!/^https?:\/\//i.test(raw)) return '';
  try {
    const u = new URL(raw);
    if (u.protocol !== 'http:' && u.protocol !== 'https:') return '';
    if (!u.hostname) return '';
    return u.href;
  } catch {
    return '';
  }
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
    window.ME = data.user;
    return data.user;
  } catch {
    window.ME = null;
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
  // Колокольчик новых регистраций — только для админа
  const bell = me && me.role === 'admin' ? `
        <button type="button" class="bell" id="bell-btn" title="Ждут подтверждения">
          🔔<span class="bell-badge" id="bell-badge" hidden></span>
        </button>` : '';
  const telegramButton = me && me.id && !me.telegram_linked
    ? `<button type="button" class="btn small secondary" id="tg-link">Привязать Telegram</button>`
    : '';
  host.innerHTML = `
    <div class="header-inner">
      <a href="/app.html" class="logo">like<span>·</span>it</a>
      <nav class="nav">
        ${link('/app.html', 'like-it', 'app')}
        ${link('/want.html', 'Want-it', 'want')}
        ${link('/feed.html', 'see-it', 'feed')}
        ${link('/collections.html', 'Подборки', 'collections')}
        ${me && me.role === 'admin' ? link('/admin.html', 'Админка', 'admin') : ''}
      </nav>
      <div class="header-right">
        ${bell}
        <span class="header-user">${escapeHtml(me.display_name || me.username)}</span>
        ${telegramButton}
        <button class="btn small secondary" onclick="logout()">Выйти</button>
        <div class="bell-panel" id="bell-panel" hidden>
          <div class="bell-panel-title">Новые регистрации</div>
          <div class="error-box" id="bell-error"></div>
          <div id="bell-list"></div>
        </div>
      </div>
    </div>`;
  if (me && me.role === 'admin') initAdminBell();
  const telegramLink = document.getElementById('tg-link');
  if (telegramLink) {
    telegramLink.addEventListener('click', async () => {
      telegramLink.disabled = true;
      try {
        const data = await api('/api/auth/telegram-link', { method: 'POST' });
        const opened = window.open(data.url, '_blank');
        if (opened) opened.opener = null;
        else window.location.href = data.url;
        telegramLink.disabled = false;
      } catch (e) {
        telegramLink.disabled = false;
        alert(e.message);
      }
    });
  }
}

/* --- Колокольчик новых регистраций (админ) --- */

function initAdminBell() {
  const btn = document.getElementById('bell-btn');
  const panel = document.getElementById('bell-panel');
  if (!btn || !panel) return;

  const refreshCount = async () => {
    try {
      const data = await api('/api/admin/pending');
      const badge = document.getElementById('bell-badge');
      badge.textContent = data.count;
      badge.hidden = data.count === 0;
    } catch { /* шапка не критична */ }
  };

  const renderList = (users) => {
    const list = document.getElementById('bell-list');
    list.innerHTML = users.length ? users.map((u) => `
      <div class="bell-item">
        <div class="bell-item-info">
          <b>${escapeHtml(u.display_name || u.username)}</b>
          <span class="muted">${escapeHtml(u.username)} · ${fmtDate(u.created_at)}</span>
        </div>
        <div class="bell-item-actions">
          <button class="btn small" data-approve="${u.id}">Подтвердить</button>
          <button class="btn small danger" data-reject="${u.id}">Отклонить</button>
        </div>
      </div>`).join('') : '<div class="bell-empty">Новых регистраций нет 🎉</div>';
    list.querySelectorAll('[data-approve]').forEach((b) =>
      b.addEventListener('click', () => decideUser(Number(b.dataset.approve), true)));
    list.querySelectorAll('[data-reject]').forEach((b) =>
      b.addEventListener('click', () => decideUser(Number(b.dataset.reject), false)));
  };

  const loadList = async () => {
    try {
      const data = await api('/api/admin/pending');
      renderList(data.users);
    } catch (e) {
      showFormError(document.getElementById('bell-error'), e.message);
    }
  };

  const decideUser = async (id, approve) => {
    try {
      if (approve) {
        await api(`/api/admin/users/${id}`, { method: 'PUT', body: { is_active: true } });
      } else {
        if (!confirm('Отклонить регистрацию? Аккаунт будет удалён вместе с данными.')) return;
        await api(`/api/admin/users/${id}`, { method: 'DELETE' });
      }
      await refreshCount();
      if (!panel.hidden) await loadList();
    } catch (e) {
      showFormError(document.getElementById('bell-error'), e.message);
    }
  };

  btn.addEventListener('click', async () => {
    panel.hidden = !panel.hidden;
    if (!panel.hidden) await loadList();
  });
  // Клик мимо шапки закрывает список
  document.addEventListener('click', (e) => {
    if (!panel.hidden && !e.target.closest('.header-right')) panel.hidden = true;
  });

  refreshCount();
  setInterval(refreshCount, 60000);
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

/** Кнопка/счётчик want-it под карточкой: интерактивная для чужих карточек, счётчик — для своих и анонима */
function wantBtnHtml(item) {
  const count = item.wants || 0;
  const mine = window.ME && item.user_id === window.ME.id;
  if (!window.ME || mine) {
    return count ? `<span class="want-btn static" title="Добавили в want-it">❤️ <span class="want-count">${count}</span></span>` : '';
  }
  return `<button type="button" class="want-btn ${item.wanted_by_me ? 'active' : ''}" data-want-id="${item.id}"
            title="Хочу это — сохранится в раздел Want-it">
            ${item.wanted_by_me ? '❤️' : '🤍'} <span class="want-label">want-it</span>
            <span class="want-count">${count}</span>
          </button>`;
}

/** Плитка карточки для сеток (книжка, want-it, профиль, лента) */
function tileHtml(item, { showAuthor = false } = {}) {
  const photo = item.photos && item.photos.length
    ? `<img src="${escapeHtml(item.photos[0].url)}" alt="" loading="lazy">`
    : (item.tags && item.tags.length ? (tagEmoji(item.tags[0]) || '📌') : '📌');
  const icons = [];
  if (window.ME && item.user_id === window.ME.id) icons.push(`<a href="/item-edit.html?id=${item.id}" title="Редактировать" onclick="event.stopPropagation()">✏️</a>`);
  const link = safeHttpUrl(item.link);
  if (link) icons.push(`<a href="${escapeHtml(link)}" target="_blank" rel="noopener" title="Ссылка" onclick="event.stopPropagation()">🔗</a>`);
  if (item.lat != null && item.lng != null) icons.push(`<a href="${mapLink(item.lat, item.lng)}" target="_blank" rel="noopener" title="На карте" onclick="event.stopPropagation()">📍</a>`);
  const tags = (item.tags || []).slice(0, 3).map(tagPill).join('');
  const want = wantBtnHtml(item);
  return `
    <div class="tile" data-href="/item.html?id=${item.id}">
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
        ${want ? `<div class="tile-want">${want}</div>` : ''}
      </div>
    </div>`;
}

/* Делегированные клики: навигация по плитке и переключение want-it */
document.addEventListener('click', (e) => {
  const wantBtn = e.target.closest('.want-btn[data-want-id]');
  if (wantBtn) {
    e.preventDefault();
    toggleWant(wantBtn);
    return;
  }
  if (e.target.closest('.tile a')) return; // внутренние ссылки работают сами
  const tile = e.target.closest('.tile[data-href]');
  if (tile) window.location.href = tile.dataset.href;
});

async function toggleWant(btn) {
  if (!window.ME) {
    window.location.href = '/login.html';
    return;
  }
  const id = btn.dataset.wantId;
  try {
    const data = await api(`/api/items/${id}/want`, { method: 'POST' });
    document.querySelectorAll(`.want-btn[data-want-id="${id}"]`).forEach((b) => {
      b.classList.toggle('active', data.wanted);
      b.innerHTML = `${data.wanted ? '❤️' : '🤍'} <span class="want-label">want-it</span>
        <span class="want-count">${data.count}</span>`;
    });
    // На странице Want-it снятый лайк убирает карточку из списка
    if (window.WANT_PAGE && !data.wanted) {
      const tile = btn.closest('.tile');
      if (tile) tile.remove();
      const grid = document.getElementById('grid');
      const empty = document.getElementById('empty');
      if (grid && empty && !grid.children.length) empty.style.display = 'block';
    }
  } catch (e) {
    alert(e.message);
  }
}

function qs(name) {
  return new URLSearchParams(window.location.search).get(name);
}
