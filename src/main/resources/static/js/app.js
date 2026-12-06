'use strict';

let activeCategory = '';
let searchTimer = null;

async function loadItems() {
  const params = new URLSearchParams();
  if (activeCategory) params.set('category', activeCategory);
  const q = document.getElementById('search').value.trim();
  if (q) params.set('q', q);
  const data = await api('/api/items?' + params.toString());
  const grid = document.getElementById('grid');
  grid.innerHTML = data.items.map((i) => tileHtml(i)).join('');
  document.getElementById('empty').style.display = data.items.length ? 'none' : 'block';
}

function renderChips() {
  const host = document.getElementById('chips');
  const all = `<button class="chip ${activeCategory === '' ? 'active' : ''}" data-cat="">Все</button>`;
  host.innerHTML = all + CATEGORIES.map(([c, emoji]) =>
    `<button class="chip ${activeCategory === c ? 'active' : ''}" data-cat="${c}">${emoji} ${c}</button>`
  ).join('');
  host.querySelectorAll('.chip').forEach((chip) => {
    chip.addEventListener('click', () => {
      activeCategory = chip.dataset.cat;
      renderChips();
      loadItems();
    });
  });
}

(async () => {
  const me = await requireAuth();
  renderHeader(me, 'app');
  renderChips();
  document.getElementById('search').addEventListener('input', () => {
    clearTimeout(searchTimer);
    searchTimer = setTimeout(loadItems, 300);
  });
  await loadItems();
})();
