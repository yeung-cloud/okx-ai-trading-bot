import { clearAuthSession, getAuthToken } from './auth';

import { assertSession } from './terminalSession';
import { apiBase, expectedHeaders, rememberEnvironment } from './terminal';

export const apiBaseUrl = apiBase;

export type JsonRecord = Record<string, unknown>;

export async function quantFetch<T = unknown>(
  path: string,
  options: RequestInit = {},
): Promise<T> {
  const token = getAuthToken();
  const response = await fetch(`${apiBaseUrl}${path}`, {
    ...options,
    redirect: 'error',
    headers: {
      Accept: 'application/json',
      ...(options.body ? { 'Content-Type': 'application/x-www-form-urlencoded' } : {}),
      ...(token ? { Authorization: `Bearer ${token}` } : {}),
      ...options.headers,
      ...expectedHeaders(),
    },
  });

  assertSession(token);
  if (!response.ok) {
    if (response.status === 401 && getAuthToken() === token) {
      clearAuthSession();
    }
    const text = await response.text();
    let errorMessage = '';
    try {
      const errorPayload = JSON.parse(text);
      if (errorPayload && typeof errorPayload === 'object' && 'message' in errorPayload) {
        errorMessage = String(errorPayload.message);
      }
    } catch {
      errorMessage = '';
    }
    const error = new Error(errorMessage || text || `HTTP ${response.status}: ${response.statusText}`);
    (error as Error & { status?: number }).status = response.status;
    throw error;
  }

  rememberEnvironment(response);
  const payload = await response.json();
  assertSession(token);
  if (payload && typeof payload === 'object' && 'success' in payload) {
    if (payload.success === false) {
      throw new Error(String(payload.message ?? 'Request failed'));
    }
    return payload.data as T;
  }

  return payload as T;
}

export function postParams(params: Record<string, string>) {
  return new URLSearchParams(params).toString();
}

export function asArray(value: unknown): JsonRecord[] {
  if (Array.isArray(value)) {
    return value as JsonRecord[];
  }
  if (value && typeof value === 'object' && Array.isArray((value as JsonRecord).content)) {
    return (value as { content: JsonRecord[] }).content;
  }
  return [];
}

export function withId(record: JsonRecord, fallback: string | number): JsonRecord {
  return { ...record, id: record.id ?? fallback };
}
