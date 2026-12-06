'use strict';

window.WANT_PAGE = true;

async function loadWants() {
  const data = await api('/api/wants');
  document.getElementById('grid').innerHTML = data.items.map((i) => tileHtml(i, { showAuthor: true })).join('');
  document.getElementById('empty').style.display = data.items.length ? 'none' : 'block';
}

(async () => {
  const me = await requireAuth();
  renderHeader(me, 'want');
  await loadWants();
})();
