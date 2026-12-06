'use strict';

(async () => {
  const me = await getMe();
  if (me) renderHeader(me, 'feed');
  else {
    document.getElementById('header').innerHTML = `
      <div class="header-inner">
        <a href="/" class="logo">like<span>·</span>it</a>
        <div class="header-right"><a class="btn small" href="/login.html">Войти</a></div>
      </div>`;
  }

  const username = qs('username');
  const err = document.getElementById('error');
  let data;
  try {
    data = await api(`/api/users/${encodeURIComponent(username)}`);
  } catch (e) {
    showFormError(err, e.message);
    return;
  }

  const u = data.user;
  const name = u.display_name || u.username;
  const followBtn = me && me.username !== u.username
    ? `<button class="btn ${u.is_following ? 'secondary' : ''}" id="follow-btn">
         ${u.is_following ? 'Отписаться' : 'Подписаться'}
       </button>`
    : '';

  document.getElementById('profile').innerHTML = `
    <div class="profile-head">
      <div class="avatar">${escapeHtml((name[0] || '?').toUpperCase())}</div>
      <div style="flex:1">
        <div style="font-weight:800;font-size:18px">${escapeHtml(name)}</div>
        <div class="profile-stats">
          <span>@${escapeHtml(u.username)}</span>
          <span><b>${data.items.length}</b> карточек</span>
          <span><b>${u.followers}</b> подписчиков</span>
          <span><b>${u.following}</b> подписок</span>
        </div>
      </div>
      ${followBtn}
    </div>`;

  document.getElementById('grid').innerHTML = data.items.map((i) => tileHtml(i)).join('');
  document.getElementById('empty').style.display = data.items.length ? 'none' : 'block';

  const btn = document.getElementById('follow-btn');
  if (btn) {
    btn.addEventListener('click', async () => {
      const following = btn.textContent.trim() === 'Отписаться';
      await api(`/api/users/${u.id}/${following ? 'unfollow' : 'follow'}`, { method: 'POST' });
      window.location.reload();
    });
  }
})();
