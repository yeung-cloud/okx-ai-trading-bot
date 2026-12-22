import { activeSession, expireSession, installSession, logoutSession, type Credentials } from './terminalSession';

const AUTH_CHANGE_EVENT = 'quant-auth-change';

export type AuthSession = Credentials & { expiresAtEpochMillis?: number };

export function getAuthToken() { return activeSession().token; }
export function getAuthUser() { return activeSession().username || 'admin'; }
export function getAuthRole() { return activeSession().role; }

export function setAuthSession(session: AuthSession) {
  installSession(session);
  window.dispatchEvent(new Event(AUTH_CHANGE_EVENT));
}

export function clearAuthSession(reason: 'expired' | 'logout' = 'expired') {
  if (reason === 'logout') logoutSession();
  else expireSession();
  window.dispatchEvent(new Event(AUTH_CHANGE_EVENT));
}

export function subscribeAuthChange(listener: () => void) {
  window.addEventListener(AUTH_CHANGE_EVENT, listener);
  window.addEventListener('storage', listener);
  return () => {
    window.removeEventListener(AUTH_CHANGE_EVENT, listener);
    window.removeEventListener('storage', listener);
  };
}
