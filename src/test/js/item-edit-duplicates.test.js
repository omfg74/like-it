'use strict';

const assert = require('node:assert/strict');
const fs = require('node:fs');
const test = require('node:test');
const vm = require('node:vm');

const LOOKUP = '/api/items/duplicate-suggestions';
const LABEL_TITLE = 'Зелёный чай';
const DUPLICATE_TITLE = '<em>Зелёный чай</em>';
const settle = () => new Promise(setImmediate);

function node(tag) {
  return {
    tag,
    textContent: '',
    children: [],
    append(...children) { this.children.push(...children); },
  };
}

function editorModel() {
  let resolveLookup;
  const pendingLookup = new Promise((resolve) => { resolveLookup = resolve; });
  const lookups = [];
  const photoClicks = new Map();
  let duplicateHost;
  const suggestion = {
    hidden: true,
    set innerHTML(markup) {
      this.replaceChildren();
      if (markup.includes('class="vision-duplicates"')) {
        duplicateHost = { ...node('div'), isConnected: true };
      }
    },
    replaceChildren() {
      if (duplicateHost) duplicateHost.isConnected = false;
      duplicateHost = null;
    },
    querySelector(selector) {
      assert.equal(selector, '.vision-duplicates');
      return duplicateHost;
    },
  };
  const title = { value: 'Моё название' };
  const elements = {
    'f-title': title,
    'photo-grid': {
      querySelectorAll(selector) {
        if (selector !== '.photo-cell') return [];
        return [...this.innerHTML.matchAll(/data-key="([^"]+)"/g)].map(([, key]) => ({
          dataset: { key },
          addEventListener(_event, listener) { photoClicks.set(key, listener); },
        }));
      },
    },
    recognize: { disabled: true },
    'vision-notice': {},
    'vision-reason': {},
    'vision-suggest': suggestion,
  };
  const context = vm.createContext({
    URL, URLSearchParams, FormData,
    window: { location: new URL('http://localhost:3000/item-edit.html?id=7') },
    document: {
      addEventListener() {},
      getElementById: (id) => elements[id] ?? null,
      createElement: node,
    },
    fetch(path, options) {
      // Инициализируем только состояние полей, не подменяя api() редактора.
      if (path === '/api/auth/me') return new Promise(() => {});
      if (path === '/api/items/7/photos/1/recognize') {
        return Promise.resolve(Response.json({ title: LABEL_TITLE, tags: [], readable: true }));
      }
      if (path === LOOKUP) {
        lookups.push(options);
        return pendingLookup;
      }
      assert.fail(`Неожиданный запрос ${path}`);
    },
  });
  for (const script of ['common', 'item-edit']) {
    vm.runInContext(fs.readFileSync(`src/main/resources/static/js/${script}.js`, 'utf8'), context);
  }
  vm.runInContext(`
    existingPhotos = [{ id: 1, url: '/photo/1' }, { id: 2, url: '/photo/2' }];
    visionStatus = { available: true };
    renderPhotos();
  `, context);
  photoClicks.get('e:1')();
  return {
    lookups, photoClicks, title, suggestion,
    recognize: () => vm.runInContext('recognize()', context),
    resolveLookup: () => resolveLookup(Response.json({
      suggestions: [{ id: 11, title: DUPLICATE_TITLE }],
    })),
  };
}

test('editor sends one JSON object through api() and renders duplicate titles as text', async () => {
  const editor = editorModel();
  await editor.recognize();
  assert.equal(editor.lookups.length, 1);
  const [request] = editor.lookups;
  assert.equal(request.method, 'POST');
  assert.equal(request.headers['Content-Type'], 'application/json');
  assert.deepEqual(JSON.parse(request.body), { title: LABEL_TITLE, exclude_id: 7 });

  editor.resolveLookup();
  await settle();
  const [, list] = editor.suggestion.querySelector('.vision-duplicates').children;
  const [link] = list.children[0].children;
  assert.equal(link.tag, 'a');
  assert.equal(link.textContent, DUPLICATE_TITLE);
  assert.equal(link.innerHTML, undefined);
  assert.equal(link.href, '/item.html?id=11');
  assert.equal(link.target, '_blank');
  assert.equal(link.rel, 'noopener');
  assert.equal(editor.title.value, 'Моё название');
});

test('editor ignores a duplicate response after the selected photo changes', async () => {
  const editor = editorModel();
  await editor.recognize();
  assert.equal(editor.lookups.length, 1);
  const previousHost = editor.suggestion.querySelector('.vision-duplicates');
  assert.equal(editor.suggestion.hidden, false);

  editor.photoClicks.get('e:2')();
  assert.equal(editor.suggestion.hidden, true);
  assert.equal(previousHost.isConnected, false);
  editor.resolveLookup();
  await settle();
  assert.deepEqual(previousHost.children, []);
  assert.equal(previousHost.textContent, '');
  assert.equal(editor.suggestion.querySelector('.vision-duplicates'), null);
});
