import { activeSession, assertSession, modeKey, otherKey, onPeer, otherToken, selectPeer, type Credentials } from './terminalSession';
export { otherToken } from './terminalSession';

export type TradingEnvironment = 'DEMO' | 'LIVE' | 'DISABLED';
export type Terminal = {
  username: string;
  mode: TradingEnvironment;
  paired: boolean;
  bound: boolean;
  engine: string;
  running: number;
  holding: number;
  pending: number;
  alerts: string[];
};

// Never retarget an existing document or its outstanding requests.
const primary = import.meta.env.VITE_QUANT_API_URL?.trim() || '/api/quant';
const peer = '/api/peer/quant';
export const apiBase = onPeer ? peer : primary;
const otherBase = onPeer ? primary : peer;

export function rememberEnvironment(response: Response) {
  assertSession();
  const mode = response.headers.get('X-Quant-Environment');
  const pinned = sessionStorage.getItem(modeKey);
  if (!mode && !pinned) return; // Single, older backend.
  if (!mode || !['DEMO', 'LIVE', 'DISABLED'].includes(mode) || (pinned && pinned !== mode)) throw new Error('MISMATCH');
  sessionStorage.setItem(modeKey, mode);
}

export function expectedHeaders(): Record<string, string> {
  assertSession();
  const mode = sessionStorage.getItem(modeKey);
  return mode ? { 'X-Quant-Environment': mode } : {};
}

export async function logoutOther(owner: string) {
  const token = otherToken(owner);
  const mode = sessionStorage.getItem(otherKey);
  if (!token || !mode) return;
  await fetch(otherBase + '/auth/logout', {
    method: 'POST', headers: { Authorization: 'Bearer ' + token, 'X-Quant-Environment': mode },
    redirect: 'error', signal: AbortSignal.timeout(5000),
  });
}

export async function terminalStatus(owner: string, token: string, expected?: TradingEnvironment,
                                     signal?: AbortSignal): Promise<Terminal> {
  const current = activeSession();
  assertSession(expected ? current.token : token);
  if (!token || owner !== current.username) throw new Error('MISMATCH');
  const base = expected ? otherBase : apiBase;
  const mode = expected ?? sessionStorage.getItem(modeKey);
  const res = await fetch(base + '/terminal', {
    headers: { Authorization: 'Bearer ' + token, ...(mode ? { 'X-Quant-Environment': mode } : {}) },
    signal, cache: 'no-store', redirect: 'error',
  });
  if (!res.ok) throw new Error(res.status === 401 ? 'EXPIRED' : 'UNAVAILABLE');
  const view: Terminal = await res.json();
  assertSession(current.token);
  if (view.username !== owner || !['DEMO', 'LIVE', 'DISABLED'].includes(view.mode)
      || res.headers.get('X-Quant-Environment') !== view.mode || (mode && view.mode !== mode)
      || (expected && !view.paired) || !Array.isArray(view.alerts)
      || typeof view.paired !== 'boolean' || typeof view.bound !== 'boolean' || typeof view.engine !== 'string'
      || ![view.running, view.holding, view.pending].every(n => Number.isSafeInteger(n) && n >= 0)) throw new Error('MISMATCH');
  if (!expected) sessionStorage.setItem(modeKey, view.mode);
  return view;
}

export async function switchTerminal(current: Terminal) {
  assertSession();
  if (!current.paired || current.mode === 'DISABLED') throw new Error('UNAVAILABLE');
  const target = current.mode === 'DEMO' ? 'LIVE' : 'DEMO';
  const owner = current.username;
  const active = activeSession();
  if (!active.token || active.username !== owner || current.mode !== sessionStorage.getItem(modeKey)) throw new Error('MISMATCH');
  const signal = AbortSignal.timeout(10000);
  let token = otherToken(owner);
  if (token) {
    try {
      await terminalStatus(owner, token, target, signal);
      selectPeer(owner, target, active.token, token);
      return;
    } catch (reason) {
      if ((reason as Error).message !== 'EXPIRED') throw reason;
    }
  }
  if (onPeer || target !== 'LIVE') throw new Error('EXPIRED');
  const res = await fetch(primary + '/auth/peer-session', {
    method: 'POST', redirect: 'error', signal, cache: 'no-store',
    headers: { Authorization: 'Bearer ' + active.token, 'X-Quant-Environment': current.mode },
  });
  assertSession(active.token);
  if (!res.ok || res.headers.get('X-Quant-Environment') !== current.mode) throw new Error('UNAVAILABLE');
  const fresh = await res.json() as Credentials;
  assertSession(active.token);
  if (!fresh.authenticated || fresh.username !== owner || !fresh.token?.startsWith('peer.')
    || fresh.role !== active.role || fresh.token === active.token) throw new Error('MISMATCH');
  token = fresh.token;
  await terminalStatus(owner, token, target, signal);
  selectPeer(owner, target, active.token, token, fresh);
}
