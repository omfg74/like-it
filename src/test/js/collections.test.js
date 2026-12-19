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
  const handlers = new Map();
  const button = {};
  return {
    hidden: false, value: '', innerHTML: '', textContent: '', children: [],
    classList: {
      add: (value) => classes.add(value),
      remove: (value) => classes.delete(value),
      contains: (value) => classes.has(value),
    },
    replaceChildren(...children) { this.children = children; },
    append(...children) { this.children.push(...children); },
    addEventListener(event, handler) { handlers.set(event, handler); },
    trigger(event, detail) { return handlers.get(event)?.(detail); },
    querySelector(selector) { return selector === 'button' ? button : null; },
    contains() { return false; },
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
    replace(value) { this.href = value; },
    get search() { return url.search; },
    get hash() { return url.hash; },
    get pathname() { return url.pathname; },
    set href(value) { url.href = new URL(value, url).href; },
  };
  const document = { body: node(), getElementById: (id) => nodes.get(id), createElement: node, addEventListener() {} };
  const window = { location, addEventListener: (event, handler) => listeners.set(event, handler) };
  const context = vm.createContext({ window, document, location, fetch, URL, URLSearchParams, FormData, AbortController,
    confirm: () => true,
    Option: class { constructor(text, value) { this.text = text; this.value = value; } },
  });
  for (const [, script, inline] of html.matchAll(/<script(?: src="\/js\/([^"]+)"[^>]*>[\s\S]*?|>([\s\S]*?))<\/script>/g)) {
    const source = script ? fs.readFileSync(path.join(staticDir, 'js', script), 'utf8') : inline;
    vm.runInContext(source, context, { filename: script || name });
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
  assert.equal(page.element('shared-participation').href, `/collection-participation.html#${key}`);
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

test('invite stays in the fragment through login and only an explicit click joins', async () => {
  const guestFetch = test.mock.fn(async () => response({ error: 'Требуется вход' }, 401));
  const asGuest = openPage('collection-invite', `#${key}`, guestFetch);
  await settle();
  assert.equal(asGuest.element('invite-login-link').href, `/login.html#collection-invite=${key}`);
  assert.equal(asGuest.element('invite-ready').hidden, true);
  assert.deepEqual(guestFetch.mock.calls.map(({ arguments: [url] }) => url), ['/api/collections/invitations/preview']);

  const login = openPage('login', `#collection-invite=${key}`, async () => response({ user: me }));
  await login.element('form').trigger('submit', { preventDefault() {} });
  assert.equal(login.window.location.pathname, '/collection-invite.html');
  assert.equal(login.window.location.hash, `#${key}`);
  assert.equal(login.window.location.search, '');

  const submitted = test.mock.fn(async (url, options) => {
    assert.equal(options.method, 'POST');
    assert.equal(options.cache, 'no-store');
    assert.deepEqual(JSON.parse(options.body), { token: key });
    if (url === '/api/collections/invitations/preview') return response({ title: '<title>', joinedCollectionId: null });
    assert.equal(url, '/api/collections/invitations/accept');
    return response({ collectionId: 7 });
  });
  const asMember = openPage('collection-invite', `#${key}`, submitted);
  await settle();
  assert.equal(asMember.element('invite-title').textContent, '<title>');
  assert.equal(asMember.element('invite-ready').hidden, false);
  assert.equal(submitted.mock.callCount(), 1);
  await asMember.element('invite-accept').trigger('click');
  assert.equal(submitted.mock.callCount(), 2);
  assert.equal(asMember.window.location.pathname, '/collection-participation.html');
  assert.equal(asMember.window.location.search, '?edit=7');
  assert.equal(asMember.window.location.hash, '');
});

test('invalid invite fragments and arbitrary login redirects are rejected', async () => {
  for (const suffix of [
    '?redirect=//evil.test', '#https://evil.test', '#collection-invite=//evil.test',
    `#collection-invite=${key}%0A`, `#collection-invite=${key}&next=//evil.test`,
  ]) {
    const login = openPage('login', suffix, async () => response({ user: me }));
    await login.element('form').trigger('submit', { preventDefault() {} });
    assert.equal(login.window.location.pathname, '/app.html');
    assert.equal(login.window.location.hash, '');
  }
  const fetch = test.mock.fn();
  const invalid = openPage('collection-invite', `?token=${key}#${key}%0A`, fetch);
  await settle();
  assert.equal(fetch.mock.callCount(), 0);
  assert.equal(invalid.element('invite-error').textContent, 'Проверьте ссылку-приглашение');
});

test('shared page opens only the current account’s matching contribution editor', async () => {
  function fetch(url) {
    if (url === '/api/auth/me') return response({ user: me });
    assert.equal(url, '/api/collections/participating');
    return response([{ id: 7, title: '<Совместная>', key }]);
  }
  const matching = openPage('collection-participation', `#${key}`, async (url) => fetch(url));
  const unmatched = openPage('collection-participation', '#invalid', async (url) => fetch(url));
  await settle();
  assert.equal(matching.window.location.search, '?edit=7');
  assert.equal(unmatched.window.location.search, '');
  assert.equal(unmatched.element('part-dashboard').hidden, false);
  assert.match(unmatched.element('part-memberships').innerHTML, /&lt;Совместная&gt;/);
  assert.match(unmatched.element('part-status').textContent, /отдельная ссылка/);
});

test('owner can copy a separate invitation and revoke it without changing their public link', async () => {
  const fetch = test.mock.fn(async (url, options) => {
    if (url === '/api/auth/me') return response({ user: me });
    if (url === '/api/collections/7/collaboration') {
      return response({ title: 'Коллекция', members: [{ id: 3, name: '<Гость>' }], invitationExpiresAt: null });
    }
    assert.equal(url, '/api/collections/7/invitation');
    if (options.method === 'POST') return response({ token: key, expiresAt: 1_800_000_000 });
    assert.equal(options.method, 'DELETE');
    return response(null, 204);
  });
  const owner = openPage('collection-participation', '?manage=7', fetch);
  await settle();
  assert.equal(owner.element('part-management').hidden, false);
  assert.match(owner.element('part-members').innerHTML, /&lt;Гость&gt;/);
  await owner.element('part-issue').trigger('click');
  assert.equal(owner.element('part-invite-link').value, `https://like-it.test/collection-invite.html#${key}`);
  assert.equal(owner.element('part-revoke-wrap').hidden, false);
  // Вторая загрузка страницы не получает токен из API управления.
  const restored = openPage('collection-participation', '?manage=7', fetch);
  await settle();
  assert.equal(restored.element('part-invite-link').value, '');
  await owner.element('part-revoke').trigger('click');
  assert.equal(owner.element('part-invite-link').value, '');
  assert.equal(owner.element('part-invite-link-wrap').hidden, true);
});

test('a participant can add a captioned card and leave the collection', async () => {
  const base = '/api/collections/7';
  const entries = [];
  const writes = [];
  const participant = openPage('collection-participation', '?edit=7', async (url, options) => {
    if (url === '/api/auth/me') return response({ user: me });
    if (url === '/api/collections/cards?q=&offset=0') {
      return response({ cards: [{ id: 8, title: '<Чай>' }], hasMore: false });
    }
    if (url === `${base}/participation` && options.method === 'GET') {
      return response({ collection: { title: 'На выходные', key }, entries: entries.slice() });
    }
    writes.push([url, options.method, options.body]);
    if (options.method === 'PUT') {
      entries.push({ itemId: 8, title: '<Чай>', published: true, caption: JSON.parse(options.body).caption });
    } else {
      entries.length = 0;
    }
    return response(null, 204);
  });
  await settle();
  assert.equal(participant.element('part-editor').hidden, false);
  assert.equal(participant.element('part-preview').href, `/collection.html#${key}`);
  assert.equal(participant.element('part-choice').children[0].value, 8);
  participant.element('part-choice').value = '8';
  participant.element('part-caption').value = '<Моя подпись>';
  participant.element('part-add-form').trigger('submit', { preventDefault() {} });
  await settle();
  assert.match(participant.element('part-entries').innerHTML, /&lt;Моя подпись&gt;/);
  assert.equal(participant.element('part-choice').children.length, 0);

  participant.element('part-leave').trigger('click');
  await settle();
  assert.deepEqual(writes, [
    [`${base}/contributions/8`, 'PUT', '{"caption":"<Моя подпись>"}'],
    [`${base}/participation`, 'DELETE', undefined],
  ]);
  assert.equal(participant.window.location.search, '');
});
