'use strict';

async function loadRelatedItems(item) {
  const section = document.getElementById('item-related');
  const content = document.getElementById('item-related-content');
  section.hidden = true;
  content.replaceChildren();
  if (!item.is_public || item.tags.length === 0) return;

  try {
    // У вспомогательного блока не должно быть глобального редиректа на вход.
    const response = await fetch(`/api/items/${item.id}/related`, { cache: 'no-store' });
    if (response.status === 404) return;
    if (!response.ok) throw new Error(`Связанные карточки: HTTP ${response.status}`);
    const { items } = await response.json();
    if (!Array.isArray(items)) throw new Error('Ожидался список карточек');
    if (items.length === 0) return;

    const list = document.createElement('ul');
    for (const { id, title } of items) {
      if (!Number.isSafeInteger(id) || id <= 0 || typeof title !== 'string') {
        throw new Error('Некорректная карточка в списке');
      }
      const link = document.createElement('a');
      link.href = `/item.html?id=${id}`;
      link.textContent = title;
      const row = document.createElement('li');
      row.append(link);
      list.append(row);
    }
    content.append(list);
  } catch {
    const status = document.createElement('p');
    status.className = 'muted';
    status.textContent = 'Не удалось загрузить другие карточки автора.';
    content.append(status);
  }
  section.hidden = false;
}
