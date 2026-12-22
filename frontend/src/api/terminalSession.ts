// A session group binds the two independent logins to one primary sign-in.
// The group id is public metadata. Never copy a peer bearer to localStorage.
const selectionKey = 'quant.terminal.endpoint';
const primarySlot = 'quant.';
const peerSlot = 'quant.peer.';
export type Credentials = { token?: string; username?: string; authenticated?: boolean; role?: string };

function read(store: Storage, prefix: string) {
  return {
    id: store.getItem(prefix + 'auth.sessionId'),
    token: store.getItem(prefix + 'auth.token') ?? '',
    username: store.getItem(prefix + 'auth.user') ?? '',
    role: store.getItem(prefix + 'auth.role') ?? '',
  };
}
function write(store: Storage, prefix: string, session: Credentials, id: string) {
  store.setItem(prefix + 'auth.user', session.username!);
  store.setItem(prefix + 'auth.role', session.role ?? '');
  store.setItem(prefix + 'auth.token', session.token!);
  store.setItem(prefix + 'auth.sessionId', id);
}
function newGroup() {
  return crypto.getRandomValues(new Uint32Array(4)).join('-');
}
function dropPeer() {
  for (const key of ['auth.token', 'auth.user', 'auth.role', 'auth.sessionId', 'expectedMode']) {
    sessionStorage.removeItem(peerSlot + key);
  }
  sessionStorage.removeItem(selectionKey);
}
function resetSelection() {
  dropPeer();
  sessionStorage.removeItem(primarySlot + 'expectedMode');
}

let root = read(localStorage, primarySlot);
// Support users who were already signed in before paired terminals were installed.
if (root.token && root.username && !root.id) {
  localStorage.setItem(primarySlot + 'auth.sessionId', newGroup());
  root = read(localStorage, primarySlot);
}
const saved = read(sessionStorage, peerSlot);
if (saved.token || sessionStorage.getItem(selectionKey) === 'peer') {
  if (!saved.id || !saved.token || saved.id !== root.id || saved.username !== root.username) resetSelection();
}
export const onPeer = sessionStorage.getItem(selectionKey) === 'peer';
export const modeKey = (onPeer ? peerSlot : primarySlot) + 'expectedMode';
export const otherKey = (onPeer ? primarySlot : peerSlot) + 'expectedMode';
let active = onPeer ? saved : root;
let changing = false;

export function activeSession() { return active; }

function reload() {
  changing = true;
  // Never carry an account-specific identifier or an open form across sessions.
  if (window.location.hash.includes('?') || window.location.search) {
    window.history.replaceState(null, '', window.location.pathname + window.location.hash.split('?')[0]);
  }
  window.location.reload();
}

function sameAccount(a: typeof root, b: typeof root) {
  return a.id === b.id && a.username === b.username && a.token === b.token && a.role === b.role;
}

// Test the live storage synchronously before sending and before accepting a
// response. A storage event in a different tab can arrive after a button click.
function matchesDocument() {
  if (changing) return false;
  const now = read(localStorage, primarySlot);
  if (onPeer && root.id && now.id === root.id && now.username === root.username && !now.token) {
    // A primary 401 expires that bearer only. A logout also removes the group.
    root = now;
  }
  if (sameAccount(root, now) && (!onPeer || sameAccount(active, read(sessionStorage, peerSlot)))) return true;
  resetSelection();
  reload();
  return false;
}
export function assertSession(token = active.token) {
  if (!matchesDocument() || token !== active.token) throw new Error('TERMINAL_SESSION_CHANGED');
}
window.addEventListener('storage', event => {
  if (event.storageArea === localStorage && (!event.key || event.key.startsWith('quant.auth.'))) matchesDocument();
});
window.addEventListener('pageshow', event => { if (event.persisted) matchesDocument(); });

export function installSession(session: Credentials) {
  assertSession();
  if (!session.token || !session.username) throw new Error('INVALID_SESSION');
  if (active.token === session.token) {
    if (active.username !== session.username) {
      expireSession();
      throw new Error('MISMATCH');
    }
    const store = onPeer ? sessionStorage : localStorage;
    store.setItem((onPeer ? peerSlot : primarySlot) + 'auth.role', session.role ?? '');
    active = { ...active, role: session.role ?? '' };
    if (!onPeer) root = active;
    return;
  }
  if (onPeer) throw new Error('MISMATCH');
  const replaced = Boolean(active.token);
  dropPeer();
  write(localStorage, primarySlot, session, newGroup());
  root = read(localStorage, primarySlot);
  active = root;
  if (replaced) reload();
}

export function expireSession() {
  if (!matchesDocument() || !active.token) return;
  if (onPeer) {
    dropPeer();
    reload();
  } else {
    localStorage.removeItem(primarySlot + 'auth.token');
    localStorage.removeItem(primarySlot + 'auth.role');
    root = read(localStorage, primarySlot);
    active = root;
  }
}

export function logoutSession() {
  if (!matchesDocument() || !active.token) return;
  resetSelection();
  for (const key of ['auth.sessionId', 'auth.token', 'auth.user', 'auth.role']) localStorage.removeItem(primarySlot + key);
  root = read(localStorage, primarySlot);
  active = root;
  if (onPeer) reload();
}

export function otherToken(owner: string) {
  if (!matchesDocument() || !root.id || !owner || owner !== active.username) return null;
  const other = onPeer ? root : read(sessionStorage, peerSlot);
  return other.id === root.id && other.username === owner && other.token ? other.token : null;
}

export function selectPeer(owner: string, mode: string, currentToken: string, token: string, fresh?: Credentials) {
  assertSession(currentToken);
  if (!root.id || active.username !== owner || root.username !== owner
    || (fresh ? fresh.username !== owner || fresh.token !== token : otherToken(owner) !== token)) throw new Error('MISMATCH');
  if (fresh) {
    if (onPeer) write(localStorage, primarySlot, fresh, newGroup());
    else write(sessionStorage, peerSlot, fresh, root.id);
    if (onPeer) sessionStorage.setItem(peerSlot + 'auth.sessionId', localStorage.getItem(primarySlot + 'auth.sessionId')!);
  }
  sessionStorage.setItem(otherKey, mode);
  sessionStorage.setItem(selectionKey, onPeer ? 'primary' : 'peer');
  reload();
}
