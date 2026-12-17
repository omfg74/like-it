'use strict';

/* Решение, когда подставлять данные со страницы. Сам запрос делает item-edit.js. */

function shouldFetch(input) {
  if (!input || input.reason !== 'edit') return false;
  if (input.keptSavedPhotos > 0 || input.userPhotos > 0) return false;
  const link = String(input.link || '').trim();
  return /^https?:\/\/\S+$/i.test(link);
}

function applyPreview(state) {
  const current = state.requestId != null
    && state.requestId === state.responseId
    && state.link === state.responseLink
    && state.keptSavedPhotos === 0
    && state.userPhotos === 0;
  if (!current) {
    return {
      applied: false,
      title: state.title,
      comment: state.comment,
      error: state.error || '',
      showImage: !!state.showImage,
      imageError: state.imageError || '',
    };
  }
  if (!state.fetched) {
    return {
      applied: true,
      title: state.title,
      comment: state.comment,
      error: state.error || 'Сервер не сообщил причину',
      showImage: false,
      imageError: '',
    };
  }
  const title = !String(state.title || '').trim() && !state.titleEdited && state.previewTitle
    ? state.previewTitle
    : state.title;
  const comment = !String(state.comment || '').trim() && !state.commentEdited && state.previewDescription
    ? state.previewDescription
    : state.comment;
  return {
    applied: true,
    title,
    comment,
    error: '',
    showImage: !!state.hasImage,
    imageError: state.imageError || '',
  };
}

/** Устаревший ответ не меняет уже введённые поля. */
function formAfter(form, response) {
  const result = applyPreview(Object.assign({}, form, response));
  if (!result.applied) {
    return {
      applied: false,
      title: form.title,
      comment: form.comment,
      error: form.error || '',
      showImage: !!form.showImage,
      imageError: form.imageError || '',
    };
  }
  return result;
}

function shouldAttach(state) {
  if (!state || !state.importedLink) return false;
  if (state.formLink !== state.importedLink) return false;
  if (state.keptSavedPhotos > 0 || state.userPhotos > 0) return false;
  return true;
}

function shouldAttachAfterRefresh(state, fresh) {
  if (!shouldAttach(state)) return false;
  if (!fresh || fresh.link !== state.importedLink) return false;
  if (!Array.isArray(fresh.photos) || fresh.photos.length !== 0) return false;
  return true;
}

/** Ошибка превью сохранение не блокирует. Повтор после сбоя фото идёт в уже созданную карточку. */
function savePlan(state) {
  const id = state && state.persistedId ? String(state.persistedId) : '';
  return {
    blocked: false,
    method: id ? 'update' : 'create',
    itemId: id,
  };
}

var LinkImport = {
  shouldFetch,
  applyPreview,
  formAfter,
  shouldAttach,
  shouldAttachAfterRefresh,
  savePlan,
};
