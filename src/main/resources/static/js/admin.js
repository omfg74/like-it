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

/* --- Распознавание этикеток --- */

function visionKeyText(settings) {
  if (!settings.key_configured) return 'Ключ в .env не задан. Запрос уйдёт без него.';
  if (settings.key_applies) return 'Ключ задан и отправится только на origin этого URL.';
  if (!settings.base_url) return 'Ключ задан. Он уйдёт на сервис, только если origin базового URL совпадёт с VISION_API_ORIGIN.';
  return 'Ключ задан, но на этот URL не отправляется: origin не совпадает с VISION_API_ORIGIN.';
}

function clearModelList() {
  document.getElementById('v-models-list').replaceChildren();
}

function showModelList(models, result) {
  if (!Array.isArray(models)) throw new Error('Сервер не вернул список моделей');
  for (const id of models) {
    if (typeof id !== 'string' || !id.trim()) throw new Error('Сервер вернул список моделей в неожиданном виде');
  }
  const host = document.getElementById('v-models-list');
  host.replaceChildren();
  if (models.length === 0) {
    result.textContent = 'Сервис не вернул ни одной модели.';
    return;
  }
  result.textContent = 'Нажмите модель, чтобы подставить её ID. Это ничего не сохраняет и не включает распознавание.';
  const current = document.getElementById('v-model').value;
  for (const id of models) {
    const button = document.createElement('button');
    button.type = 'button';
    button.className = 'btn small secondary' + (id === current ? ' picked' : '');
    button.textContent = id;
    button.addEventListener('click', () => {
      document.getElementById('v-model').value = id;
      host.querySelectorAll('button').forEach((item) => item.classList.toggle('picked', item === button));
    });
    host.appendChild(button);
  }
}

function fillVision(settings) {
  document.getElementById('v-enabled').checked = settings.enabled;
  document.getElementById('v-url').value = settings.base_url;
  document.getElementById('v-model').value = settings.model;
  document.getElementById('v-key').textContent = visionKeyText(settings);
}

async function loadVision() {
  const settings = await api('/api/admin/vision');
  if (typeof settings.enabled !== 'boolean'
      || typeof settings.base_url !== 'string'
      || typeof settings.model !== 'string') {
    throw new Error('Сервер вернул настройки распознавания без обязательных полей');
  }
  fillVision(settings);
}

async function saveVision() {
  const err = document.getElementById('vision-error');
  clearFormError(err);
  const settings = await api('/api/admin/vision', {
    method: 'PUT',
    body: {
      enabled: document.getElementById('v-enabled').checked,
      base_url: document.getElementById('v-url').value,
      model: document.getElementById('v-model').value,
    },
  });
  fillVision(settings);
  return settings;
}

(async () => {
  const me = await requireAuth();
  renderHeader(me, 'admin');
  if (me.role !== 'admin') { window.location.href = '/app.html'; return; }
  document.getElementById('add').addEventListener('click', openAdd);
  document.getElementById('d-save').addEventListener('click', (e) => {
    e.preventDefault();
    saveUser();
  });
  document.getElementById('d-cancel').addEventListener('click', () => document.getElementById('dlg').close());
  document.getElementById('v-save').addEventListener('click', async () => {
    try {
      await saveVision();
      clearModelList();
      document.getElementById('v-check-result').textContent = 'Настройки сохранены. Доступность модели нужно проверить заново.';
    } catch (e) {
      showFormError(document.getElementById('vision-error'), e.message);
    }
  });
  document.getElementById('v-models').addEventListener('click', async () => {
    const err = document.getElementById('vision-error');
    const result = document.getElementById('v-check-result');
    clearFormError(err);
    clearModelList();
    result.textContent = 'Запрашиваем список моделей…';
    try {
      await saveVision();
      const data = await api('/api/admin/vision/models', { method: 'POST' });
      showModelList(data.models, result);
    } catch (e) {
      result.textContent = '';
      showFormError(err, e.message);
    }
  });
  document.getElementById('v-check').addEventListener('click', async () => {
    const err = document.getElementById('vision-error');
    const result = document.getElementById('v-check-result');
    clearFormError(err);
    result.textContent = 'Проверяем, принимает ли модель изображение…';
    try {
      await saveVision();
      const status = await api('/api/admin/vision/check', { method: 'POST' });
      if (status.available === true) {
        result.textContent = 'Модель доступна. Кнопку «Распознать» можно нажимать.';
      } else if (typeof status.reason === 'string' && status.reason) {
        result.textContent = status.reason;
      } else {
        throw new Error('Сервер не сообщил, доступна ли модель');
      }
    } catch (e) {
      result.textContent = '';
      showFormError(err, e.message);
    }
  });
  await loadUsers();
  try {
    await loadVision();
  } catch (e) {
    showFormError(document.getElementById('vision-error'), e.message);
  }
})();
