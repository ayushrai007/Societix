import { getIdTokenResult, type User } from '@react-native-firebase/auth';
import type { CheckIn, Operation, PushResult } from './protocol';

export function gateApi(user: User, guardTenant?: string) {
  async function request<T>(path: string, body?: unknown, method?: string): Promise<T> {
    const origin = process.env.EXPO_PUBLIC_API_URL;
    if (!origin?.startsWith('https://')) throw new Error('HTTPS API URL required');
    const identity = await getIdTokenResult(user);
    if (guardTenant && (identity.claims.tenantId !== guardTenant ||
      !Array.isArray(identity.claims.roles) || !identity.claims.roles.includes('GUARD'))) {
      throw new Error('Gate session no longer matches the local society');
    }
    const controller = new AbortController();
    const timer = setTimeout(() => controller.abort(), 15000);
    try {
      const response = await fetch(origin.replace(/\/$/, '') + '/api/v1/gate' + path, {
        method: method ?? (body === undefined ? 'GET' : 'POST'),
        headers: { Authorization: 'Bearer ' + identity.token, 'Content-Type': 'application/json' },
        body: body === undefined ? undefined : JSON.stringify(body),
        signal: controller.signal,
      });
      if (!response.ok) throw new Error('Gate request failed');
      return await response.json();
    } finally {
      clearTimeout(timer);
    }
  }
  return {
    push: (operations: CheckIn[]) => request<PushResult>('/sync', { operations }),
    pull: (after: string) => request<Operation[]>('/sync?after=' + encodeURIComponent(after)),
    pending: () => request<Operation[]>('/visits'),
    decide: (visitId: string, decision: 'APPROVED' | 'DENIED') =>
      request<Operation>('/visits/' + encodeURIComponent(visitId) + '/decision', { decision }, 'PUT'),
  };
}
