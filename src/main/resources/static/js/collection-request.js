'use strict';

class CollectionRequestError extends Error {
  constructor(message, status) {
    super(message);
    this.status = status;
  }
}

async function collectionRequest(path, { method = 'GET', body } = {}) {
  const response = await fetch(path, {
    method,
    cache: 'no-store',
    headers: body === undefined ? undefined : { 'Content-Type': 'application/json' },
    body: body === undefined ? undefined : JSON.stringify(body),
  });
  if (response.status === 204) return;
  if (!response.ok) {
    const data = await response.json().catch(() => null);
    throw new CollectionRequestError(data?.error || 'Не удалось выполнить запрос. Попробуйте ещё раз.', response.status);
  }
  return response.json();
}

function reloadCollectionOnRestore() {
  function hide() {
    document.body.hidden = true;
    window.ME = null;
  }
  window.addEventListener('pagehide', (event) => {
    if (event.persisted) hide();
  });
  window.addEventListener('pageshow', (event) => {
    if (!event.persisted) return;
    hide();
    location.reload();
  });
}
