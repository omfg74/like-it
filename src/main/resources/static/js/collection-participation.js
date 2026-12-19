'use strict';

const field = (id) => document.getElementById(`part-${id}`);
const apiRoot = '/api/collections';
const publicPath = (key) => `/collection.html#${encodeURIComponent(key)}`;
const dashboardPath = '/collection-participation.html';
const maxContributions = 25;
const edit = qs('edit');
const manage = qs('manage');
const errorBox = field('error');
const statusBox = field('status');
let entries = [];
let choices = [];
let search = '';
let hasMore = false;
let pickerBusy = false;

function showError(error, box = errorBox) {
  if (error.status === 401) location.href = '/login.html';
  else showFormError(box, error.message);
}

function showDashboard(collections) {
  const sharedKey = location.hash.slice(1);
  if (sharedKey) {
    const membership = collections.find(({ key }) => key === sharedKey);
    if (membership) {
      location.replace(`${dashboardPath}?edit=${membership.id}`);
      return;
    }
    statusBox.textContent = 'Для участия в этой подборке нужна отдельная ссылка-приглашение от владельца.';
  }
  field('memberships').innerHTML = collections.map(({ id, title, key }) => `
    <li class="collection-row form-card">
      <strong>${escapeHtml(title)}</strong>
      <div class="form-actions">
        <a class="btn secondary" href="${dashboardPath}?edit=${id}">Редактировать мой вклад</a>
        <a class="btn secondary" href="${publicPath(key)}">Посмотреть</a>
      </div>
    </li>`).join('');
  field('empty').hidden = collections.length !== 0;
  field('dashboard').hidden = false;
}

async function mutate(fields, action) {
  if (fields.disabled) return;
  const control = document.activeElement;
  fields.disabled = true;
  clearFormError(errorBox);
  statusBox.textContent = '';
  try {
    await action();
  } catch (error) {
    showError(error);
  } finally {
    fields.disabled = false;
    if (fields.contains(control) && !control.disabled) control.focus();
  }
}

function renderPicker() {
  const selected = new Set(entries.map(({ itemId }) => itemId));
  const available = choices.filter(({ id }) => !selected.has(id));
  const choice = field('choice');
  const previous = choice.value;
  choice.replaceChildren(...available.map(({ id, title }) => new Option(title, id)));
  if (available.some(({ id }) => String(id) === previous)) choice.value = previous;
  choice.disabled = pickerBusy || available.length === 0;
  field('caption').disabled = field('add').disabled = choice.disabled || entries.length >= maxContributions;
  field('more-wrap').hidden = !hasMore;
  field('more').disabled = pickerBusy;
  const pickerStatus = field('picker-status');
  if (pickerBusy) pickerStatus.textContent = 'Поиск карточек…';
  else if (field('picker-error').classList.contains('show')) pickerStatus.textContent = '';
  else if (entries.length >= maxContributions) pickerStatus.textContent = 'Вы добавили максимум 25 карточек.';
  else pickerStatus.textContent = available.length ? '' : 'Среди загруженных карточек нет доступных.';
}

async function loadChoices(append = false) {
  if (pickerBusy) return;
  pickerBusy = true;
  const pickerError = field('picker-error');
  clearFormError(pickerError);
  if (!append) {
    search = field('search').value;
    choices = [];
    hasMore = false;
  }
  renderPicker();
  try {
    const data = await collectionRequest(`${apiRoot}/cards?q=${encodeURIComponent(search)}&offset=${choices.length}`);
    choices.push(...data.cards);
    hasMore = data.hasMore;
  } catch (error) {
    showError(error, pickerError);
  } finally {
    pickerBusy = false;
    renderPicker();
  }
}

async function refreshEditor(base) {
  const data = await collectionRequest(`${base}/participation`);
  field('title').textContent = data.collection.title;
  field('preview').href = publicPath(data.collection.key);
  entries = data.entries;
  field('no-entries').hidden = entries.length !== 0;
  field('entries').innerHTML = entries.map(({ itemId, title, published, caption }) => `
    <li class="collection-entry">
      <strong>${escapeHtml(title)}</strong>
      ${published ? '' : '<p>Скрыта для гостей</p>'}
      ${caption ? `<p class="collection-caption">${escapeHtml(caption)}</p>` : ''}
      <button type="button" class="btn secondary" data-remove-card="${itemId}">Убрать из подборки</button>
    </li>`).join('');
  renderPicker();
}

async function loadEditor(base) {
  await refreshEditor(base);
  const fields = field('editor-fields');
  field('search-form').addEventListener('submit', (event) => {
    event.preventDefault();
    loadChoices();
  });
  field('more').addEventListener('click', () => loadChoices(true));
  field('add-form').addEventListener('submit', (event) => {
    event.preventDefault();
    const id = field('choice').value;
    if (!id) return;
    mutate(fields, async () => {
      await collectionRequest(`${base}/contributions/${id}`, {
        method: 'PUT', body: { caption: field('caption').value },
      });
      field('caption').value = '';
      statusBox.textContent = 'Карточка добавлена.';
      await refreshEditor(base);
    });
  });
  field('entries').addEventListener('click', (event) => {
    const remove = event.target.closest('[data-remove-card]');
    if (!remove) return;
    mutate(fields, async () => {
      await collectionRequest(`${base}/contributions/${remove.dataset.removeCard}`, { method: 'DELETE' });
      statusBox.textContent = 'Карточка убрана из подборки.';
      await refreshEditor(base);
    });
  });
  field('leave').addEventListener('click', () => {
    if (!confirm('Выйти из подборки? Ваш вклад будет убран, а карточки останутся у вас.')) return;
    mutate(fields, async () => {
      await collectionRequest(`${base}/participation`, { method: 'DELETE' });
      location.replace(dashboardPath);
    });
  });
  field('editor').hidden = false;
  await loadChoices();
}

function renderInvitation(expiresAt, token = null) {
  const active = expiresAt !== null;
  field('expiry').textContent = active
    ? `Действует до ${new Date(expiresAt * 1000).toLocaleString('ru-RU')}.`
    : 'Активного приглашения нет.';
  field('issue').textContent = active ? 'Заменить приглашение' : 'Создать приглашение';
  field('revoke-wrap').hidden = !active;
  field('invite-link-wrap').hidden = token === null;
  field('invite-link').value = token === null ? '' : new URL(collectionInvitePath(token), location.origin).href;
}

function renderMembers(members) {
  field('no-members').hidden = members.length !== 0;
  field('members').innerHTML = members.map(({ id, name }) => `
    <li class="collection-entry">
      <strong>${escapeHtml(name)}</strong>
      <div class="form-actions">
        <button type="button" class="btn secondary" data-remove-member="${id}">Исключить участника</button>
      </div>
    </li>`).join('');
}

async function loadManagement(base) {
  const data = await collectionRequest(`${base}/collaboration`);
  field('title').textContent = data.title;
  field('owner-edit').href = `/collections.html?edit=${manage}`;
  renderInvitation(data.invitationExpiresAt);
  renderMembers(data.members);

  const fields = field('management-fields');
  let issued = null;
  field('issue').addEventListener('click', () => mutate(fields, async () => {
    if (!field('revoke-wrap').hidden && !confirm('Заменить приглашение? Старая ссылка перестанет работать.')) return;
    issued = await collectionRequest(`${base}/invitation`, { method: 'POST' });
    renderInvitation(issued.expiresAt, issued.token);
    statusBox.textContent = 'Приглашение готово. Отправьте его вручную.';
  }));
  field('revoke').addEventListener('click', () => mutate(fields, async () => {
    await collectionRequest(`${base}/invitation`, { method: 'DELETE' });
    issued = null;
    renderInvitation(null);
    statusBox.textContent = 'Приглашение отозвано.';
  }));
  field('copy').addEventListener('click', async () => {
    const link = field('invite-link');
    try {
      await navigator.clipboard.writeText(link.value);
      statusBox.textContent = 'Приглашение скопировано.';
    } catch {
      link.focus();
      link.select();
      statusBox.textContent = 'Автокопирование недоступно. Скопируйте выделенную ссылку.';
    }
  });
  field('members').addEventListener('click', (event) => {
    const remove = event.target.closest('[data-remove-member]');
    if (!remove || !confirm('Исключить участника? Его вклад будет убран, а оригиналы карточек сохранятся.')) return;
    mutate(fields, async () => {
      await collectionRequest(`${base}/members/${remove.dataset.removeMember}`, { method: 'DELETE' });
      statusBox.textContent = 'Участник исключён.';
      const current = await collectionRequest(`${base}/collaboration`);
      renderMembers(current.members);
      if (issued && issued.expiresAt !== current.invitationExpiresAt) issued = null;
      renderInvitation(current.invitationExpiresAt, issued ? issued.token : null);
    });
  });
  field('management').hidden = false;
}

reloadCollectionOnRestore();
window.addEventListener('hashchange', () => location.reload());

(async () => {
  try {
    const { user: me } = await collectionRequest('/api/auth/me');
    window.ME = me;
    renderHeader(me, 'collections');
    const id = edit === null ? manage : edit;
    if (id === null) {
      showDashboard(await collectionRequest(`${apiRoot}/participating`));
      return;
    }
    if (!/^[1-9]\d*$/.test(id)) throw new Error('Подборка не найдена');
    if (edit !== null) await loadEditor(`${apiRoot}/${id}`);
    else await loadManagement(`${apiRoot}/${id}`);
  } catch (error) {
    showError(error);
  } finally {
    field('loading').hidden = true;
  }
})();
