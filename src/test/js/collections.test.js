'use strict';

const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const test = require('node:test');
const vm = require('node:vm');

const staticDir = path.resolve(__dirname, '../../main/resources/static');
const key = 'aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa';
const caption = 'Подпись первого аккаунта';
const me = { id: 1, username: 'Первый аккаунт', role: 'user', telegram_linked: true };
const settle = () => new Promise(setImmediate);
const response = (data, status = 200) => ({ status, ok: status < 400, json: async () => data });

function node() {
  const classes = new Set();
  return {
    hidden: false, value: '', innerHTML: '', textContent: '', children: [],
    classList: {
      add: (value) => classes.add(value),
      remove: (value) => classes.delete(value),
      contains: (value) => classes.has(value),
    },
    replaceChildren(...children) { this.children = children; },
    append(...children) { this.children.push(...children); },
    addEventListener() {},
  };
}

function openPage(name, suffix, fetch) {
  const html = fs.readFileSync(path.join(staticDir, `${name}.html`), 'utf8');
  const nodes = new Map(Array.from(html.matchAll(/<[^>]*\sid="([^"]+)"[^>]*>/g), ([tag, id]) => {
    const element = node();
    element.hidden = /\shidden(?=[\s>])/.test(tag);
    return [id, element];
  }));
  const listeners = new Map();
  const url = new URL(`https://like-it.test/${name}.html${suffix}`);
  const reload = test.mock.fn();
  const location = {
    reload, origin: url.origin,
    get search() { return url.search; },
    get hash() { return url.hash; },
    get pathname() { return url.pathname; },
    set href(value) { url.href = new URL(value, url).href; },
  };
  const document = { body: node(), getElementById: (id) => nodes.get(id), createElement: node, addEventListener() {} };
  const window = { location, addEventListener: (event, handler) => listeners.set(event, handler) };
  const context = vm.createContext({ window, document, location, fetch, URL, URLSearchParams, FormData, AbortController });
  for (const [, script] of html.matchAll(/<script src="\/js\/([^"]+)"/g)) {
    vm.runInContext(fs.readFileSync(path.join(staticDir, 'js', script), 'utf8'), context, { filename: script });
  }
  return {
    reload, window, document, element: document.getElementById,
    dispatch: (event, persisted) => listeners.get(event)?.({ persisted }),
  };
}

test('guest renders full unbroken titles and captions as text', async () => {
  const title = 'Ш'.repeat(120);
  const cardTitle = 'W'.repeat(120);
  const page = openPage('collection', `#${key}`, async (url, options) => {
    assert.equal(url, `/api/collections/share/${key}`);
    assert.equal(options.credentials, 'omit');
    return response({ title, entries: [{ itemId: 7, title: cardTitle, caption }] });
  });
  await settle();
  assert.equal(page.element('shared-title').textContent, title);
  const [tile] = page.element('shared-entries').children;
  const [link, note] = tile.children;
  assert.equal(link.href, '/item.html?id=7');
  assert.equal(link.children[0].textContent, cardTitle);
  assert.equal(note.textContent, caption);
});

test('owner editor masks keys and captions before restoring, then reloads with the current account', async () => {
  const account2 = { ...me, id: 2, username: 'Второй аккаунт' };
  let account = me;
  const fetch = test.mock.fn(async (url) => {
    if (url === '/api/auth/me') {
      return response({ user: account });
    }
    if (url === '/api/collections/3') {
      if (account === account2) return response({ error: 'Подборка не найдена' }, 404);
      return response({
        collection: { title: 'Подборка', key },
        entries: [{ itemId: 7, title: 'Чай', published: true, caption }],
      });
    }
    assert.equal(url, '/api/collections/cards?q=&offset=0');
    return response({ cards: [], hasMore: false });
  });
  const page = openPage('collections', '?edit=3', fetch);
  await settle();
  assert.equal(page.element('collection-form').hidden, false);
  assert.match(page.element('collection-link').value, new RegExp(key));
  assert.ok(page.element('collection-entries').innerHTML.includes(caption));
  assert.equal(page.window.ME, me);
  page.dispatch('pageshow', false);
  assert.equal(page.reload.mock.callCount(), 0);

  page.dispatch('pagehide', true);
  account = account2;
  assert.equal(page.document.body.hidden, true);
  assert.equal(page.window.ME, null);
  page.dispatch('pageshow', true);
  assert.equal(page.document.body.hidden, true);
  assert.equal(page.reload.mock.callCount(), 1);

  const reopened = openPage('collections', '?edit=3', fetch);
  await settle();
  assert.equal(reopened.window.ME, account2);
  assert.equal(reopened.element('collection-form').hidden, true);
  assert.equal(reopened.element('collection-link').value, '');
  assert.equal(reopened.element('collection-entries').innerHTML, '');
  assert.equal(reopened.element('collection-error').textContent, 'Подборка не найдена');
  const authCalls = fetch.mock.calls.filter(({ arguments: [url] }) => url === '/api/auth/me');
  assert.deepEqual(authCalls.map(({ arguments: [, options] }) => options.cache), ['no-store', 'no-store']);
});

test('owner list masks previous keys until reload and redirects if the session ended', async () => {
  let signedIn = true;
  const fetch = test.mock.fn(async (url) => {
    if (url === '/api/auth/me') return signedIn ? response({ user: me }) : response({}, 401);
    assert.equal(url, '/api/collections');
    assert.equal(signedIn, true);
    return response([{ id: 3, title: 'Подборка', key }]);
  });
  const page = openPage('collections', '', fetch);
  await settle();
  assert.equal(page.element('collection-list-view').hidden, false);
  assert.ok(page.element('collection-list').innerHTML.includes(key));

  signedIn = false;
  page.dispatch('pageshow', true);
  assert.equal(page.window.ME, null);
  assert.equal(page.document.body.hidden, true);
  assert.equal(page.reload.mock.callCount(), 1);

  const reopened = openPage('collections', '', fetch);
  await settle();
  assert.equal(reopened.window.location.pathname, '/login.html');
  assert.equal(reopened.element('collection-list-view').hidden, true);
  assert.deepEqual(fetch.mock.calls.map(({ arguments: [url] }) => url),
    ['/api/auth/me', '/api/collections', '/api/auth/me']);
});
