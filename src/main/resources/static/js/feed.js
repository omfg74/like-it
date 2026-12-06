'use strict';

const PEOPLE_PAGE_SIZE = 50;
let peopleOffset = 0;
let peopleHasMore = false;
let people = [];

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

async function loadPeople({ append = false } = {}) {
  if (!append) {
    peopleOffset = 0;
    people = [];
  }
  const q = document.getElementById('people-search').value.trim();
  const data = await api('/api/users?q=' + encodeURIComponent(q) + '&offset=' + peopleOffset);
  people = people.concat(data.users);
  peopleOffset += data.users.length;
  peopleHasMore = !!data.has_more;
  const container = document.getElementById('people');
  container.innerHTML = people.length
    ? people.map(personHtml).join('') +
      (peopleHasMore ? '<button class="btn secondary load-more" id="load-more">Показать ещё</button>' : '')
    : '<div class="hint">Никого не найдено</div>';
  container.querySelectorAll('.person [data-id]').forEach((btn) => {
    btn.addEventListener('click', async () => {
      const following = btn.dataset.following === '1';
      await api(`/api/users/${btn.dataset.id}/${following ? 'unfollow' : 'follow'}`, { method: 'POST' });
      // Статус подписки переключаем локально, чтобы не сбрасывать накопленный список
      btn.dataset.following = following ? '' : '1';
      btn.classList.toggle('secondary', !following);
      btn.textContent = following ? 'Подписаться' : 'Отписаться';
      await loadFeed();
    });
  });
  const more = document.getElementById('load-more');
  if (more) {
    more.addEventListener('click', () => loadPeople({ append: true }));
  }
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
