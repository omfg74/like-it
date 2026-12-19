'use strict';

const assert = require('node:assert/strict');
const fs = require('node:fs');
const test = require('node:test');
const vm = require('node:vm');

const script = fs.readFileSync('src/main/resources/static/js/item.js', 'utf8');

function openCard(isOwner, extras, mutation = () => assert.fail('Неожиданная отправка благодарности')) {
  const listeners = new Map();
  const error = { textContent: '' };
  const page = { innerHTML: '' };
  const button = {
    disabled: false,
    parentElement: { hidden: false },
    addEventListener(event, listener) { listeners.set(event, listener); },
    get textContent() { return this.label ?? page.innerHTML.match(/id="recommendation-thanks">([^<]*)</)?.[1]; },
    set textContent(label) { this.label = label; },
  };
  const calls = [];
  const item = { id: 17, title: 'Чай', ...extras };
  const context = vm.createContext({
    item, isOwner,
    qs: () => '17',
    getMe: () => new Promise(() => {}),
    api: async (url, opts) => {
      calls.push({ url, method: opts.method, thanked: opts.body.thanked });
      return { available: true, ...(await mutation(opts.body.thanked)) };
    },
    document: {
      getElementById(id) {
        return { page, error, 'recommendation-thanks': button }[id];
      },
      querySelectorAll: () => [],
    },
    safeHttpUrl: () => '',
    escapeHtml: (text) => text,
    fmtDate: () => '',
    wantBtnHtml: () => '',
    showFormError: (node, message) => { node.textContent = message; },
    clearFormError: (node) => { node.textContent = ''; },
  });
  vm.runInContext(script, context);
  vm.runInContext('renderView(item, isOwner)', context);
  return { button, calls, error, page, click: () => listeners.get('click')() };
}

test('eligible owner explicitly sends and revokes from their saved card', async () => {
  let release;
  const card = openCard(true, { original_item_id: 7, recommendation_thanked: false }, (thanked) =>
    thanked ? new Promise((resolve) => { release = resolve; }) : { thanked });
  assert.match(card.page.innerHTML, /href="item\.html\?id=7"/);
  assert.match(card.page.innerHTML, /Поблагодарить за рекомендацию/);
  assert.deepEqual(card.calls, []);

  const pending = card.click();
  assert.equal(card.button.disabled, true);
  await card.click();
  assert.deepEqual(card.calls, [{ url: '/api/items/17/recommendation-thanks', method: 'PUT', thanked: true }]);
  release({ thanked: true });
  await pending;
  assert.equal(card.button.textContent, 'Отозвать благодарность');
  assert.equal(card.button.disabled, false);

  await card.click();
  assert.equal(card.calls[1].thanked, false);
  assert.equal(card.button.textContent, 'Поблагодарить за рекомендацию');
});

test('owner can retry the same desired state after a failed response', async () => {
  let attempts = 0;
  const card = openCard(true, { recommendation_thanked: true }, (thanked) => {
    if (++attempts === 1) throw new Error('Сеть недоступна');
    return { thanked };
  });
  assert.match(card.page.innerHTML, /Отозвать благодарность/);
  await card.click();
  assert.equal(card.error.textContent, 'Сеть недоступна');
  assert.equal(card.button.textContent, 'Отозвать благодарность');
  assert.equal(card.button.disabled, false);
  await card.click();
  assert.deepEqual(card.calls.map(({ thanked }) => thanked), [false, false]);
  assert.equal(card.error.textContent, '');
});

test('only the owner gets the supplied aggregate and ineligible cards have no action', () => {
  const owner = openCard(true, { recommendation_thanks_count: 7 });
  const visitor = openCard(false, { recommendation_thanks_count: 7, recommendation_thanked: true });
  const unavailable = openCard(true, { original_item_id: 5 });
  assert.match(owner.page.innerHTML, /Благодарностей за рекомендацию:\s*7/);
  assert.doesNotMatch(visitor.page.innerHTML, /Благодарностей за рекомендацию/);
  for (const card of [owner, visitor, unavailable]) {
    assert.doesNotMatch(card.page.innerHTML, /Поблагодарить|Отозвать благодарность/);
    assert.deepEqual(card.calls, []);
  }
});

test('revoking thanks for an unavailable original removes the action', async () => {
  const card = openCard(true, { recommendation_thanked: true }, (thanked) => ({ thanked, available: false }));
  assert.doesNotMatch(card.page.innerHTML, /Открыть исходную карточку/);
  await card.click();
  assert.equal(card.button.parentElement.hidden, true);
  assert.equal(card.error.textContent, '');
});
