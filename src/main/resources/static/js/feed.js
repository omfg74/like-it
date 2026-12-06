'use strict';

function personHtml(u) {
  const name = u.display_name || u.username;
  return `
    <div class="person">
      <div class="avatar">${escapeHtml((name[0] || '?').toUpperCase())}</div>
      <div class="name">${escapeHtml(name)}<small>@${escapeHtml(u.username)}</small></div>
      <button class="btn small ${u.is_following ? 'secondary' : ''}" data-id="${u.id}" data-following="${u.is_following ? '1' : ''}">
        ${u.is_following ? 'Отписаться' : 'Подписаться'}
      </button>
    </div>`;
}

async function loadPeople() {
  const q = document.getElementById('people-search').value.trim();
  const data = await api('/api/users?q=' + encodeURIComponent(q));
  document.getElementById('people').innerHTML = data.users.length
    ? data.users.map(personHtml).join('')
    : '<div class="hint">Никого не найдено</div>';
  document.querySelectorAll('#people [data-id]').forEach((btn) => {
    btn.addEventListener('click', async () => {
      const following = btn.dataset.following === '1';
      await api(`/api/users/${btn.dataset.id}/${following ? 'unfollow' : 'follow'}`, { method: 'POST' });
      await Promise.all([loadPeople(), loadFeed()]);
    });
  });
}

async function loadFeed() {
  const data = await api('/api/feed');
  document.getElementById('grid').innerHTML = data.items.map((i) => tileHtml(i, { showAuthor: true })).join('');
  document.getElementById('empty').style.display = data.items.length ? 'none' : 'block';
}

(async () => {
  const me = await requireAuth();
  renderHeader(me, 'feed');
  let timer = null;
  document.getElementById('people-search').addEventListener('input', () => {
    clearTimeout(timer);
    timer = setTimeout(loadPeople, 300);
  });
  await Promise.all([loadFeed(), loadPeople()]);
})();
