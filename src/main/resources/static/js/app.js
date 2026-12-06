'use strict';

let activeTag = qs('tag') || '';
let searchTimer = null;

async function loadItems() {
  const params = new URLSearchParams();
  if (activeTag) params.set('tag', activeTag);
  const q = document.getElementById('search').value.trim();
  if (q) params.set('q', q);
  const data = await api('/api/items?' + params.toString());
  const grid = document.getElementById('grid');
  grid.innerHTML = data.items.map((i) => tileHtml(i)).join('');
  document.getElementById('empty').style.display = data.items.length ? 'none' : 'block';
}

async function renderChips() {
  const host = document.getElementById('chips');
  const data = await api('/api/my-tags');
  const all = `<button class="chip ${activeTag === '' ? 'active' : ''}" data-tag="">Все</button>`;
  host.innerHTML = all + data.tags.map((t) =>
    `<button class="chip ${activeTag === t.name ? 'active' : ''}" data-tag="${escapeHtml(t.name)}">
       ${tagEmoji(t.name) ? tagEmoji(t.name) + ' ' : ''}${escapeHtml(t.name)} <small>${t.cnt}</small>
     </button>`
  ).join('');
  host.querySelectorAll('.chip').forEach((chip) => {
    chip.addEventListener('click', () => {
      activeTag = chip.dataset.tag;
      renderChips();
      loadItems();
    });
  });
}

(async () => {
  const me = await requireAuth();
  renderHeader(me, 'app');
  await renderChips();
  document.getElementById('search').addEventListener('input', () => {
    clearTimeout(searchTimer);
    searchTimer = setTimeout(loadItems, 300);
  });
  await loadItems();
})();
