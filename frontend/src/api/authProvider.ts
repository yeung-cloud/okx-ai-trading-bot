import type { AuthProvider } from 'react-admin';
import { clearAuthSession, getAuthRole, getAuthToken, getAuthUser, setAuthSession, type AuthSession } from './auth';
import { assertSession } from './terminalSession';
import { expectedHeaders, logoutOther, rememberEnvironment } from './terminal';
import { apiBaseUrl } from './http';
import { t } from '../i18n';

async function authFetch(path: string, options: RequestInit = {}) {
  const token = getAuthToken();
  const response = await fetch(`${apiBaseUrl}${path}`, {
    ...options,
    redirect: 'error',
    headers: {
      Accept: 'application/json',
      ...(options.body ? { 'Content-Type': 'application/json' } : {}),
      ...(token ? { Authorization: `Bearer ${token}` } : {}),
      ...options.headers,
      ...expectedHeaders(),
    },
  });

  assertSession(token);
  if (!response.ok) {
    const text = await response.text();
    let message = text || `HTTP ${response.status}`;
    try {
      const payload = JSON.parse(text);
      if (payload && typeof payload === 'object' && 'message' in payload) {
        message = String(payload.message);
      }
    } catch {
      // Keep the original response text.
    }
    throw Object.assign(new Error(message), { status: response.status });
  }
  rememberEnvironment(response);
  const result = (await response.json()) as AuthSession;
  assertSession(token);
  return result;
}

export type RegistrationConfig = {
  registrationEnabled: boolean;
  inviteCodeRequired: boolean;
};

export async function fetchRegistrationConfig(): Promise<RegistrationConfig> {
  try {
    const response = await fetch(`${apiBaseUrl}/auth/registration-config`, {
      headers: { Accept: 'application/json' },
      cache: 'no-store',
    });
    if (!response.ok) {
      return { registrationEnabled: true, inviteCodeRequired: false };
    }
    return (await response.json()) as RegistrationConfig;
  } catch {
    return { registrationEnabled: true, inviteCodeRequired: false };
  }
}

export type SendEmailCodeResponse = {
  sent: boolean;
  provider: string;
  cooldownSeconds: number;
  devCode?: string | null;
  message: string;
};

async function publicAuthPost<T>(path: string, body: Record<string, unknown>): Promise<T> {
  const response = await fetch(`${apiBaseUrl}${path}`, {
    method: 'POST',
    redirect: 'error',
    headers: {
      Accept: 'application/json',
      'Content-Type': 'application/json',
    },
    body: JSON.stringify(body),
  });
  if (!response.ok) {
    const text = await response.text();
    let message = text || `HTTP ${response.status}`;
    try {
      const payload = JSON.parse(text);
      if (payload && typeof payload === 'object' && 'message' in payload) {
        message = String(payload.message);
      }
    } catch {
      // Keep original text.
    }
    throw Object.assign(new Error(message), { status: response.status });
  }
  return (await response.json()) as T;
}

export async function sendEmailVerificationCode(
  email: string,
  purpose: 'REGISTER' | 'RESET_PASSWORD',
): Promise<SendEmailCodeResponse> {
  return publicAuthPost<SendEmailCodeResponse>('/auth/email/send-code', {
    email,
    purpose,
  });
}

export async function resetPasswordByEmail(params: {
  email: string;
  emailCode: string;
  newPassword: string;
}): Promise<{ ok: boolean; message: string }> {
  return publicAuthPost<{ ok: boolean; message: string }>('/auth/password/forgot-reset', {
    email: params.email,
    emailCode: params.emailCode,
    newPassword: params.newPassword,
  });
}

export async function registerAccount(params: {
  username: string;
  email: string;
  emailCode: string;
  password: string;
  inviteCode?: string;
}): Promise<AuthSession> {
  const session = await authFetch('/auth/register', {
    method: 'POST',
    body: JSON.stringify({
      username: params.username,
      email: params.email,
      emailCode: params.emailCode,
      password: params.password,
      inviteCode: params.inviteCode ?? '',
    }),
  });
  if (!session.authenticated || !session.token) {
    throw new Error(t('注册失败'));
  }
  setAuthSession(session);
  validatedSession = { token: session.token, expiresAt: session.expiresAtEpochMillis ?? Infinity };
  return session;
}

let validatedSession: { token: string; expiresAt: number } | undefined;
let sessionRequest: { token: string; promise: Promise<void> } | undefined;

async function validateSession(token: string): Promise<void> {
  let session: AuthSession | undefined;
  try {
    session = await authFetch('/auth/session', { cache: 'no-store' });
  } catch (error) {
    if (getAuthToken() !== token) return checkSession();
    const status = (error as { status?: number } | null)?.status;
    if (status !== 401 && status !== 403) throw new Error(t('登录会话校验失败'));
  }
  if (getAuthToken() !== token) return checkSession();
  if (!session?.authenticated || session.token !== token) {
    validatedSession = undefined;
    clearAuthSession();
    throw new Error(t('登录已失效'));
  }
  setAuthSession(session);
  validatedSession = { token, expiresAt: session.expiresAtEpochMillis ?? Infinity };
}

async function checkSession(): Promise<void> {
  const token = getAuthToken();
  if (!token) throw new Error(t('需要登录'));
  if (validatedSession?.token === token && validatedSession.expiresAt > Date.now()) return;
  if (sessionRequest?.token === token) return sessionRequest.promise;

  const promise = validateSession(token);
  sessionRequest = { token, promise };
  try {
    await promise;
  } finally {
    if (sessionRequest?.promise === promise) sessionRequest = undefined;
  }
}

export const authProvider: AuthProvider = {
  async login(params) {
    const session = await authFetch('/auth/login', {
      method: 'POST',
      body: JSON.stringify({
        username: params.username,
        password: params.password,
      }),
    });
    if (!session.authenticated || !session.token) {
      throw new Error(t("登录失败"));
    }
    setAuthSession(session);
  },

  async logout(params) {
    const token = getAuthToken();
    validatedSession = undefined;
    // react-admin calls logout({}) after a failed checkAuth, even on a temporary
    // connection error. Only explicit account actions revoke both sessions.
    if (params?.explicit !== true) {
      clearAuthSession();
      return;
    }
    try {
      if (token) {
        await Promise.allSettled([authFetch('/auth/logout', { method: 'POST', signal: AbortSignal.timeout(5000) }), logoutOther(getAuthUser())]);
      }
    } catch {
      // Logout must clear local state even when the backend is unavailable or the session already expired.
    } finally {
      if (getAuthToken() === token) clearAuthSession('logout');
    }
  },

  checkAuth: checkSession,

  async checkError(error) {
    if (error?.status === 401 || String(error?.message ?? '').includes('401')) {
      validatedSession = undefined;
      clearAuthSession();
      throw new Error(t("登录已失效"));
    }
  },

  async getIdentity() {
    return {
      id: getAuthUser(),
      fullName: getAuthUser(),
    };
  },

  async getPermissions() {
    return getAuthRole();
  },
};
