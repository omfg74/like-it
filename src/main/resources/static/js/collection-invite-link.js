'use strict';

const COLLECTION_INVITE_TOKEN = /^[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$/;
const COLLECTION_LOGIN_PREFIX = '#collection-invite=';

function collectionInvitePath(token) {
  if (!COLLECTION_INVITE_TOKEN.test(token)) throw new Error('Некорректное приглашение');
  return `/collection-invite.html#${token}`;
}

function collectionLoginPath(token) {
  if (!COLLECTION_INVITE_TOKEN.test(token)) throw new Error('Некорректное приглашение');
  return `/login.html${COLLECTION_LOGIN_PREFIX}${token}`;
}

function collectionAfterLogin(hash) {
  if (!hash.startsWith(COLLECTION_LOGIN_PREFIX)) return '/app.html';
  const token = hash.slice(COLLECTION_LOGIN_PREFIX.length);
  return COLLECTION_INVITE_TOKEN.test(token) ? collectionInvitePath(token) : '/app.html';
}
