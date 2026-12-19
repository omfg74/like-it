'use strict';

const inviteField = (id) => document.getElementById(`invite-${id}`);
const inviteToken = location.hash.slice(1);
const inviteAccept = inviteField('accept');

function showInviteError(error) {
  inviteField('ready').hidden = true;
  if (error.status === 401) {
    inviteField('login-link').href = collectionLoginPath(inviteToken);
    inviteField('login').hidden = false;
  } else {
    showFormError(inviteField('error'), error.message);
  }
}

inviteAccept.addEventListener('click', async () => {
  if (inviteAccept.disabled) return;
  inviteAccept.disabled = true;
  clearFormError(inviteField('error'));
  try {
    const { collectionId } = await collectionRequest('/api/collections/invitations/accept', {
      method: 'POST', body: { token: inviteToken },
    });
    location.replace(`/collection-participation.html?edit=${collectionId}`);
  } catch (error) {
    if (error.status === 401 || error.status === 404 || error.status === 409) showInviteError(error);
    else showFormError(inviteField('error'), 'Не удалось подтвердить участие. Попробуйте ещё раз.');
  } finally {
    inviteAccept.disabled = false;
  }
});

reloadCollectionOnRestore();
window.addEventListener('hashchange', () => location.reload());

(async () => {
  try {
    if (!COLLECTION_INVITE_TOKEN.test(inviteToken)) throw new Error('Проверьте ссылку-приглашение');
    const preview = await collectionRequest('/api/collections/invitations/preview', {
      method: 'POST', body: { token: inviteToken },
    });
    inviteField('title').textContent = preview.title;
    if (preview.joinedCollectionId !== null) {
      inviteField('accept-wrap').hidden = true;
      inviteField('open').href = `/collection-participation.html?edit=${preview.joinedCollectionId}`;
      inviteField('open-wrap').hidden = false;
    }
    inviteField('ready').hidden = false;
  } catch (error) {
    showInviteError(error);
  } finally {
    inviteField('loading').hidden = true;
  }
})();
