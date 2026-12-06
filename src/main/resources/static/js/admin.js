'use strict';

let editingId = null; // null → создание

async function loadUsers() {
  const data = await api('/api/admin/users');
  document.getElementById('rows').innerHTML = data.users.map((u) => `
    <tr>
      <td><b>${escapeHtml(u.username)}</b></td>
      <td>${escapeHtml(u.display_name || '')}</td>
      <td>
        <span class="pill ${u.role === 'admin' ? 'role' : 'priv'}">${u.role}</span>
        ${u.is_active ? '' : '<span class="pill off">не подтверждён</span>'}
      </td>
      <td>${u.telegram_username ? '@' + escapeHtml(u.telegram_username) : '<span class="muted">—</span>'}</td>
      <td>${u.items_count}</td>
      <td>${fmtDate(u.created_at)}</td>
      <td class="actions">
        <button class="btn small secondary" data-edit="${u.id}">Изменить</button>
        <button class="btn small danger" data-delete="${u.id}" data-name="${escapeHtml(u.username)}">Удалить</button>
      </td>
    </tr>`).join('');
  document.querySelectorAll('[data-edit]').forEach((b) =>
    b.addEventListener('click', () => openEdit(Number(b.dataset.edit))));
  document.querySelectorAll('[data-delete]').forEach((b) =>
    b.addEventListener('click', () => removeUser(Number(b.dataset.delete), b.dataset.name)));
}

function openAdd() {
  editingId = null;
  document.getElementById('dlg-title').textContent = 'Новый пользователь';
  document.getElementById('d-username').value = '';
  document.getElementById('d-username').disabled = false;
  document.getElementById('d-display').value = '';
  document.getElementById('d-password').value = '';
  document.getElementById('d-pass-label').textContent = 'Пароль *';
  document.getElementById('d-role').value = 'user';
  document.getElementById('d-active').checked = true;
  clearFormError(document.getElementById('dlg-error'));
  document.getElementById('dlg').showModal();
}

async function openEdit(id) {
  const data = await api('/api/admin/users');
  const u = data.users.find((x) => x.id === id);
  if (!u) return;
  editingId = id;
  document.getElementById('dlg-title').textContent = 'Изменить: ' + u.username;
  document.getElementById('d-username').value = u.username;
  document.getElementById('d-username').disabled = true;
  document.getElementById('d-display').value = u.display_name || '';
  document.getElementById('d-password').value = '';
  document.getElementById('d-pass-label').textContent = 'Новый пароль (пусто — не менять)';
  document.getElementById('d-role').value = u.role;
  document.getElementById('d-active').checked = u.is_active;
  clearFormError(document.getElementById('dlg-error'));
  document.getElementById('dlg').showModal();
}

async function saveUser() {
  const err = document.getElementById('dlg-error');
  clearFormError(err);
  const payload = {
    display_name: document.getElementById('d-display').value,
    password: document.getElementById('d-password').value,
    role: document.getElementById('d-role').value,
    is_active: document.getElementById('d-active').checked,
  };
  try {
    if (editingId == null) {
      payload.username = document.getElementById('d-username').value;
      await api('/api/admin/users', { method: 'POST', body: payload });
    } else {
      await api(`/api/admin/users/${editingId}`, { method: 'PUT', body: payload });
    }
    document.getElementById('dlg').close();
    await loadUsers();
  } catch (e) {
    showFormError(err, e.message);
  }
}

async function removeUser(id, name) {
  if (!confirm(`Удалить пользователя ${name} вместе с его карточками и фото?`)) return;
  try {
    await api(`/api/admin/users/${id}`, { method: 'DELETE' });
    await loadUsers();
  } catch (e) {
    showFormError(document.getElementById('error'), e.message);
  }
}

/* --- Инвайт-коды --- */

async function loadInvites() {
  const data = await api('/api/admin/invites');
  document.getElementById('invite-rows').innerHTML = data.invites.map((i) => `
    <tr>
      <td><b>${escapeHtml(i.code)}</b></td>
      <td>${i.used
        ? `использован · ${escapeHtml(i.used_by_username || '')}`
        : '<span class="pill pub">свободен</span>'}</td>
      <td>${fmtDate(i.created_at)}</td>
      <td class="actions">
        ${i.used ? '' : `<button class="btn small secondary" data-copy="${escapeHtml(i.code)}">Скопировать</button>
        <button class="btn small danger" data-revoke="${escapeHtml(i.code)}">Удалить</button>`}
      </td>
    </tr>`).join('') || '<tr><td colspan="4" class="muted">Инвайтов ещё нет</td></tr>';
  document.querySelectorAll('[data-copy]').forEach((b) =>
    b.addEventListener('click', () => navigator.clipboard.writeText(b.dataset.copy)));
  document.querySelectorAll('[data-revoke]').forEach((b) =>
    b.addEventListener('click', () => revokeInvite(b.dataset.revoke)));
}

async function createInvite() {
  try {
    const data = await api('/api/admin/invites', { method: 'POST' });
    try { await navigator.clipboard.writeText(data.code); } catch { /* буфер недоступен — код виден в списке */ }
    await loadInvites();
  } catch (e) {
    showFormError(document.getElementById('invites-error'), e.message);
  }
}

async function revokeInvite(code) {
  if (!confirm(`Удалить неиспользованный инвайт ${code}?`)) return;
  try {
    await api(`/api/admin/invites/${encodeURIComponent(code)}`, { method: 'DELETE' });
    await loadInvites();
  } catch (e) {
    showFormError(document.getElementById('invites-error'), e.message);
  }
}

(async () => {
  const me = await requireAuth();
  renderHeader(me, 'admin');
  if (me.role !== 'admin') { window.location.href = '/app.html'; return; }
  document.getElementById('add').addEventListener('click', openAdd);
  document.getElementById('invite-add').addEventListener('click', createInvite);
  document.getElementById('d-save').addEventListener('click', (e) => {
    e.preventDefault();
    saveUser();
  });
  document.getElementById('d-cancel').addEventListener('click', () => document.getElementById('dlg').close());
  await loadUsers();
  await loadInvites();
})();
