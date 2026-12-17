'use strict';

const fs = require('fs');
const vm = require('vm');

const context = { console };
vm.createContext(context);
vm.runInContext(fs.readFileSync('src/main/resources/static/js/link-import.js', 'utf8'), context);
const LinkImport = context.LinkImport;
if (!LinkImport) throw new Error('LinkImport не загрузился');

function assert(cond, msg) {
  if (!cond) throw new Error(msg);
}

const link = 'https://shop.test/item';

assert(LinkImport.shouldFetch({
  reason: 'edit', link, keptSavedPhotos: 0, userPhotos: 0,
}) === true, 'пустая карточка и правка ссылки запускают импорт');
assert(LinkImport.shouldFetch({
  reason: 'open', link, keptSavedPhotos: 0, userPhotos: 0,
}) === false, 'открытие карточки импорт не запускает');
assert(LinkImport.shouldFetch({
  reason: 'edit', link, keptSavedPhotos: 1, userPhotos: 0,
}) === false, 'сохранённое фото блокирует импорт');
assert(LinkImport.shouldFetch({
  reason: 'edit', link, keptSavedPhotos: 0, userPhotos: 1,
}) === false, 'новое фото пользователя блокирует импорт');
assert(LinkImport.shouldFetch({
  reason: 'edit', link: 'ftp://shop.test/a', keptSavedPhotos: 0, userPhotos: 0,
}) === false, 'не http не запускает импорт');

const changed = LinkImport.formAfter({
  requestId: 1,
  link: 'https://other.test/b',
  title: 'Своё',
  comment: 'Моё',
  titleEdited: false,
  commentEdited: false,
  keptSavedPhotos: 0,
  userPhotos: 0,
  error: '',
  showImage: false,
}, {
  responseId: 1,
  responseLink: link,
  fetched: true,
  previewTitle: 'Чужое',
  previewDescription: 'Не то',
  hasImage: true,
});
assert(changed.applied === false, 'смена ссылки во время загрузки применяется');
assert(changed.title === 'Своё' && changed.comment === 'Моё', 'устаревший ответ меняет поля');

const photoAdded = LinkImport.formAfter({
  requestId: 4,
  link,
  title: '',
  comment: '',
  titleEdited: false,
  commentEdited: false,
  keptSavedPhotos: 0,
  userPhotos: 1,
  error: '',
  showImage: false,
}, {
  responseId: 4,
  responseLink: link,
  fetched: true,
  previewTitle: 'Чай',
  previewDescription: 'Зелёный',
  hasImage: true,
});
assert(photoAdded.applied === false && photoAdded.title === '', 'фото пользователя не защищает форму');

const edited = LinkImport.formAfter({
  requestId: 2,
  link,
  title: '',
  comment: 'Уже написал',
  titleEdited: true,
  commentEdited: false,
  keptSavedPhotos: 0,
  userPhotos: 0,
  error: '',
  showImage: false,
}, {
  responseId: 2,
  responseLink: link,
  fetched: true,
  previewTitle: 'Чай',
  previewDescription: 'Зелёный',
  hasImage: false,
});
assert(edited.applied === true, 'актуальный ответ не применился');
assert(edited.title === '', 'правка названия во время загрузки затёрта');
assert(edited.comment === 'Уже написал', 'непустое описание затёрто');

const filled = LinkImport.formAfter({
  requestId: 3,
  link,
  title: '',
  comment: '',
  titleEdited: false,
  commentEdited: false,
  keptSavedPhotos: 0,
  userPhotos: 0,
  error: '',
  showImage: false,
}, {
  responseId: 3,
  responseLink: link,
  fetched: true,
  previewTitle: 'Чай',
  previewDescription: 'Зелёный',
  hasImage: true,
});
assert(filled.title === 'Чай' && filled.comment === 'Зелёный' && filled.showImage === true, 'пустые поля не заполнились');

const failed = LinkImport.formAfter({
  requestId: 5,
  link,
  title: 'Ручное',
  comment: '',
  titleEdited: false,
  commentEdited: false,
  keptSavedPhotos: 0,
  userPhotos: 0,
  error: '',
  showImage: false,
}, {
  responseId: 5,
  responseLink: link,
  fetched: false,
  error: 'Сайт не ответил вовремя',
  previewTitle: 'Нельзя',
  previewDescription: 'Нельзя',
  hasImage: true,
});
assert(failed.applied === true, 'ошибка загрузки не показана');
assert(failed.error === 'Сайт не ответил вовремя', 'нет причины');
assert(failed.title === 'Ручное' && failed.showImage === false, 'ошибка загрузки подменила форму');

const firstSave = LinkImport.savePlan({ persistedId: '' });
assert(firstSave.blocked === false && firstSave.method === 'create', 'после ошибки превью сохранение заблокировано');
const retry = LinkImport.savePlan({ persistedId: '15' });
assert(retry.blocked === false && retry.method === 'update' && retry.itemId === '15',
  'повтор после сбоя фото создаёт вторую карточку');

const attach = {
  importedLink: link,
  formLink: link,
  keptSavedPhotos: 0,
  userPhotos: 0,
};
assert(LinkImport.shouldAttach(attach) === true, 'актуальное фото не прикрепляется');
assert(LinkImport.shouldAttach({ ...attach, formLink: 'https://other.test/b' }) === false, 'старая ссылка всё ещё клеит фото');
assert(LinkImport.shouldAttach({ ...attach, userPhotos: 1 }) === false, 'своё фото не отменяет импорт');
assert(LinkImport.shouldAttachAfterRefresh(attach, { link, photos: [] }) === true, 'сервер без фото не принимает импорт');
assert(LinkImport.shouldAttachAfterRefresh(attach, { link, photos: [{ id: 1 }] }) === false, 'появившееся фото не останавливает импорт');

const editor = fs.readFileSync('src/main/resources/static/js/item-edit.js', 'utf8');
assert(editor.includes('LinkImport.shouldFetch'), 'редактор не спрашивает, можно ли импортировать');
assert(editor.includes('LinkImport.formAfter'), 'редактор применяет ответ в обход проверки актуальности');
assert(editor.includes('LinkImport.savePlan'), 'редактор не использует план сохранения');
assert(editor.includes('LinkImport.shouldAttachAfterRefresh'), 'редактор клеит фото без повторной проверки');
assert(!editor.includes("reason: 'open'"), 'редактор передаёт открытие карточки как повод для импорта');

console.log('link-import rules ok');
