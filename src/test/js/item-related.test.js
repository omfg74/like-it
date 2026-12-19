'use strict';

const assert = require('node:assert/strict');
const fs = require('node:fs');
const test = require('node:test');
const vm = require('node:vm');

const staticDir = 'src/main/resources/static';
const item = { id: 7, is_public: true, tags: ['чай'] };

function node(tag) {
  return {
    tag,
    textContent: '',
    children: [],
    append(...children) { this.children.push(...children); },
    replaceChildren(...children) { this.children = children; },
  };
}

function page(fetch) {
  const section = { hidden: true };
  const content = node('div');
  const elements = { 'item-related': section, 'item-related-content': content };
  const context = vm.createContext({
    fetch,
    document: { getElementById: (id) => elements[id], createElement: node },
  });
  vm.runInContext(fs.readFileSync(`${staticDir}/js/item-related.js`, 'utf8'), context);
  return { section, content, elements, context, load: context.loadRelatedItems };
}

test('the hidden related section is below the card and the script loads before item.js', () => {
  const html = fs.readFileSync(`${staticDir}/item.html`, 'utf8');
  assert.match(html, /id="page"[\s\S]*<section[^>]*id="item-related"[^>]*hidden/);
  assert.match(html, /src="\/js\/item-related\.js"[\s\S]*src="\/js\/item\.js"/);
});

test('opening a public card as a guest loads its related cards', async () => {
  const requests = [];
  const { section, content, elements, context } = page(async (path) => {
    requests.push(path);
    return Response.json({ items: [{ id: 8, title: 'Улун' }] });
  });
  Object.assign(elements, { header: {}, back: {}, error: {}, page: {} });
  context.document.querySelectorAll = () => [];
  Object.assign(context, {
    getMe: async () => null,
    qs: () => '7',
    renderHeader: () => {},
    api: async () => ({ item: { ...item, title: 'Чай' }, is_owner: false }),
    tagPill: (tag) => tag,
    safeHttpUrl: () => '',
    escapeHtml: (text) => text,
    fmtDate: () => '',
    wantBtnHtml: () => '',
    showFormError: (element, message) => { element.textContent = message; },
  });

  vm.runInContext(fs.readFileSync(`${staticDir}/js/item.js`, 'utf8'), context);
  await new Promise(setImmediate);

  assert.equal(elements.error.textContent, undefined);
  assert.match(elements.page.innerHTML, /Чай/);
  assert.deepEqual(requests, ['/api/items/7/related']);
  assert.equal(section.hidden, false);
  assert.equal(content.children[0].children[0].children[0].textContent, 'Улун');
});

test('renders ordered local links and literal titles', async () => {
  const title = '<em>Чай</em>';
  const { section, content, load } = page(async (path, options) => {
    assert.equal(path, '/api/items/7/related');
    assert.equal(options.cache, 'no-store');
    return Response.json({ items: [{ id: 3, title }, { id: 2, title: 'Улун' }] });
  });

  await load(item);

  assert.equal(section.hidden, false);
  assert.equal(content.children.length, 1);
  const [list] = content.children;
  assert.equal(list.tag, 'ul');
  const links = list.children.map((li) => {
    assert.equal(li.tag, 'li');
    assert.equal(li.children[0].tag, 'a');
    return [li.children[0].href, li.children[0].textContent];
  });
  assert.deepEqual(links, [['/item.html?id=3', title], ['/item.html?id=2', 'Улун']]);
});

test('does not request related cards for private or untagged sources', async () => {
  let requests = 0;
  const { section, load } = page(async () => { requests++; });
  await load({ ...item, is_public: false });
  await load({ ...item, tags: [] });
  assert.equal(requests, 0);
  assert.equal(section.hidden, true);
});

test('hides empty results and sources that became unavailable', async () => {
  for (const response of [Response.json({ items: [] }), new Response(null, { status: 404 })]) {
    const { section, content, load } = page(async () => response);
    await load(item);
    assert.equal(section.hidden, true);
    assert.equal(content.children.length, 0);
  }
});

test('request and response errors show a local message with no links', async () => {
  const failures = [
    async () => new Response(null, { status: 401 }),
    async () => { throw new Error('Сеть недоступна'); },
    async () => Response.json({ items: [{ id: '/other.html', title: 'Чай' }] }),
  ];
  for (const fetch of failures) {
    const { section, content, load } = page(fetch);
    await load(item);
    assert.equal(section.hidden, false);
    assert.equal(content.children.length, 1);
    const [status] = content.children;
    assert.equal(status.tag, 'p');
    assert.equal(status.textContent, 'Не удалось загрузить другие карточки автора.');
  }
});
