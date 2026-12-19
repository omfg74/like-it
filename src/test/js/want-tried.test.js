'use strict';

const assert = require('node:assert/strict');
const fs = require('node:fs');
const test = require('node:test');
const vm = require('node:vm');

const ATTEMPT = 'a'.repeat(32);
const SOURCE_TITLE = '<img src=x onerror=alert(1)> Чай';

function documentStub() {
  const nodes = new Map();
  return {
    getElementById(id) {
      if (!nodes.has(id)) nodes.set(id, {
        value: '', textContent: '', innerHTML: '', classList: { toggle() {} },
        addEventListener() {}, scrollIntoView() {}, querySelectorAll: () => [],
      });
      return nodes.get(id);
    },
    querySelector: () => null,
    querySelectorAll: () => [],
    addEventListener() {},
  };
}

function runScript(name, { url, api, ...extras }) {
  const document = documentStub();
  const location = new URL(url);
  const entries = [location.href];
  const replace = (value) => {
    location.href = new URL(value, location).href;
    entries[entries.length - 1] = location.href;
  };
  const browserLocation = {
    get href() { return location.href; },
    set href(value) {
      location.href = new URL(value, location).href;
      entries.push(location.href);
    },
    replace,
  };
  const context = vm.createContext({
    atob, Blob, File, FormData, URL, crypto, document, api,
    window: { location: browserLocation },
    history: { replaceState: (_state, _unused, href) => replace(href) },
    qs: (key) => location.searchParams.get(key),
    renderHeader() {},
    requireAuth: async () => ({ id: 2 }),
    clearFormError: (node) => { node.textContent = ''; },
    showFormError: (node, error) => { node.textContent = error; },
    escapeHtml: (text) => text.replace(/</g, '&lt;'),
    ...extras,
  });
  if (name === 'item-edit') {
    vm.runInContext(fs.readFileSync('src/main/resources/static/js/link-import.js', 'utf8'), context);
  }
  vm.runInContext(fs.readFileSync(`src/main/resources/static/js/${name}.js`, 'utf8'), context);
  return { context, document, location, entries };
}

const settle = () => new Promise(setImmediate);

test('only saved foreign public tiles offer a relative editor link', () => {
  const actions = [];
  const tile = { querySelector: () => ({ append: (_space, action) => actions.push(action) }) };
  const { context } = runScript('want', {
    url: 'https://gateway.test/like-it/want.html',
    requireAuth: () => new Promise(() => {}),
    document: {
      createElement: (tag) => tag === 'template' ? { content: { firstElementChild: tile } } : {},
    },
    tileHtml: () => '',
  });
  context.window.ME = { id: 2 };
  vm.runInContext(`
    const saved = { id: 7, user_id: 3, is_public: true, wanted_by_me: true };
    triedTile(saved);
    triedTile({ ...saved, user_id: 2 });
    triedTile({ ...saved, is_public: false });
    triedTile({ ...saved, wanted_by_me: false });
  `, context);
  assert.equal(actions.length, 1);
  assert.equal(actions[0].textContent, 'Попробовал');
  assert.equal(new URL(actions[0].href, 'https://gateway.test/like-it/want.html').href,
    'https://gateway.test/like-it/item-edit.html?from-want=7');
  assert.throws(() => vm.runInContext('triedTile({ ...saved, id: "javascript:alert(1)" })', context),
    /некорректный номер карточки/);
});

test('editor seeds only the title, never imports the original link and retries with the same files and id', async () => {
  const calls = [];
  const alerts = [];
  const { context, document, location, entries } = runScript('item-edit', {
    url: `https://gateway.test/like-it/item-edit.html?from-want=7&attempt=${ATTEMPT}`,
    alert: (message) => alerts.push(message),
    async api(path, options) {
      calls.push({ path, options });
      if (path === '/api/vision/status') return { available: false, reason: 'нет модели' };
      if (path === '/api/my-tags') return { tags: [] };
      if (path === `/api/items/7/tried?attempt=${ATTEMPT}`) {
        return { title: SOURCE_TITLE, comment: 'чужой текст', is_public: true, link: 'https://other.test/' };
      }
      if (path === '/api/items/7/tried' && options.method === 'POST') {
        const attempts = calls.filter((call) => call.options?.method === 'POST');
        if (attempts.length === 1) throw new Error('Сеть недоступна');
        return { item_id: 17, replayed: true };
      }
      throw new Error(`Неожиданный запрос: ${path}`);
    },
  });
  await settle();
  const byId = (id) => document.getElementById(id);
  assert.equal(byId('f-title').value, SOURCE_TITLE);
  assert.equal(byId('f-comment').value, '');
  assert.equal(byId('f-public').checked, false);
  assert.equal(byId('f-link').value, '');
  assert.doesNotMatch(byId('page').innerHTML, /onerror=|чужой текст/);
  const original = byId('page').innerHTML.match(/href="([^"]+)">Открыть оригинал/)[1];
  assert.equal(new URL(original, location).href, 'https://gateway.test/like-it/item.html?id=7');
  assert.equal(new URL(original, 'http://localhost:3000/item-edit.html').href,
    'http://localhost:3000/item.html?id=7');
  assert.deepEqual(calls.map(({ path }) => path),
    [`/api/items/7/tried?attempt=${ATTEMPT}`, '/api/my-tags', '/api/vision/status']);

  byId('f-comment').value = 'Мой комментарий';
  context.photo = new File(['image'], 'own.jpg', { type: 'image/jpeg' });
  vm.runInContext('newFiles.push({ key: 1, file: photo })', context);
  await vm.runInContext('save()', context);
  assert.equal(byId('error').textContent, 'Сеть недоступна');
  assert.equal(byId('save').disabled, false);
  assert.equal(location.pathname, '/like-it/item-edit.html');
  await vm.runInContext('save()', context);
  assert.equal(location.href, 'https://gateway.test/like-it/item.html?id=17');
  assert.deepEqual(entries, [location.href]);
  assert.match(alerts[0], /сохранена предыдущей попыткой/);

  const posts = calls.filter((call) => call.options?.method === 'POST');
  assert.equal(posts.length, 2);
  for (const { path, options: { body } } of posts) {
    assert.equal(path, '/api/items/7/tried');
    assert.equal(body.get('attempt'), ATTEMPT);
    assert.equal(body.get('photos').name, 'own.jpg');
    const item = JSON.parse(await body.get('item').text());
    assert.equal(item.is_public, false);
    assert.equal(item.comment, 'Мой комментарий');
    assert.equal(item.link, '');
  }
});

const PREVIEW_LINK = 'https://shop.test/tea';
for (const [label, currentLink, expectedPhotos] of [
  ['changed', 'https://shop.test/coffee', []],
  ['cleared', '', []],
  ['unchanged', ` ${PREVIEW_LINK} `, ['link.png']],
]) {
  test(`editor submits the expected photos when the preview URL is ${label}`, async () => {
    const posts = [];
    const { context, document } = runScript('item-edit', {
      url: `http://localhost:3000/item-edit.html?from-want=7&attempt=${ATTEMPT}`,
      async api(path, options) {
        if (path === `/api/items/7/tried?attempt=${ATTEMPT}`) return { title: 'Чай' };
        if (path === '/api/my-tags') return { tags: [] };
        if (path === '/api/vision/status') return { available: false, reason: 'нет модели' };
        if (path === '/api/items/link-preview') {
          assert.equal(options.body.url, PREVIEW_LINK);
          return {
            url: PREVIEW_LINK, fetched: true, image: { base64: 'aW1hZ2U=', content_type: 'image/png' },
          };
        }
        if (path === '/api/items/7/tried' && options.method === 'POST') {
          posts.push(options.body);
          return { item_id: 17 };
        }
        assert.fail(`Неожиданный запрос ${path}`);
      },
    });
    await settle();
    const linkInput = document.getElementById('f-link');
    linkInput.value = PREVIEW_LINK;
    vm.runInContext("startLinkImport('change')", context);
    await settle();
    assert.match(document.getElementById('photo-grid').innerHTML, /Фото со страницы/);

    // Сохраняем до обработки изменения ссылки отложенным импортом.
    linkInput.value = currentLink;
    await vm.runInContext('save()', context);
    assert.equal(posts.length, 1);
    assert.ok(posts[0] instanceof FormData);
    assert.equal(JSON.parse(await posts[0].get('item').text()).link, currentLink.trim());
    assert.deepEqual(posts[0].getAll('photos').map((file) => file.name), expectedPhotos);
  });
}

test('editor persists the new attempt in its local URL before opening the seed', async () => {
  const calls = [];
  const { location } = runScript('item-edit', {
    url: 'http://localhost:3000/item-edit.html?from-want=7',
    api: async (path) => {
      calls.push(path);
      if (path.startsWith('/api/items/7/tried?')) return { title: 'Чай' };
      if (path === '/api/my-tags') return { tags: [] };
      if (path === '/api/vision/status') return { available: false, reason: 'нет модели' };
      assert.fail(`Неожиданный запрос ${path}`);
    },
  });
  await settle();
  const attempt = location.searchParams.get('attempt');
  assert.match(attempt, /^[0-9a-f]{32}$/);
  assert.equal(calls[0], `/api/items/7/tried?attempt=${attempt}`);

  const reopened = runScript('item-edit', {
    url: location.href,
    api: async (path) => {
      assert.equal(path, calls[0]);
      return { item_id: 17 };
    },
  });
  await settle();
  assert.equal(reopened.location.href, 'http://localhost:3000/item.html?id=17');
  assert.deepEqual(reopened.entries, [reopened.location.href]);
  assert.equal(reopened.document.getElementById('page').innerHTML, '');
});

test('rejects a scripted source id before calling the API or rendering the editor', async () => {
  const { document } = runScript('item-edit', {
    url: 'http://localhost:3000/item-edit.html?from-want=javascript%3Aalert%281%29',
    api: () => assert.fail('API не должен вызываться для произвольного id'),
  });
  await settle();
  assert.equal(document.getElementById('page').innerHTML, '');
  assert.equal(document.getElementById('error').textContent, 'Некорректная ссылка на оригинал');
});

test('detail only renders a numeric attribution link', () => {
  const { context, document } = runScript('item', {
    url: 'http://localhost:3000/item.html?id=17',
    getMe: () => new Promise(() => {}),
    safeHttpUrl: () => '',
    fmtDate: () => '',
    wantBtnHtml: () => '',
  });
  vm.runInContext('renderView({ title: "Чай", original_item_id: "javascript:alert(1)" }, false)', context);
  assert.doesNotMatch(document.getElementById('page').innerHTML, /Оригинал|javascript:/);
  vm.runInContext('renderView({ title: "Чай", original_item_id: 7 }, false)', context);
  assert.match(document.getElementById('page').innerHTML, /href="item\.html\?id=7"/);
});
