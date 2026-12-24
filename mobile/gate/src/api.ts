import { getIdTokenResult, type User } from '@react-native-firebase/auth';
import type { CheckIn, Operation, PushResult, UnitPage } from './protocol';

export type EntryPoint = { id: string; name: string };
type Shift = { id: string; entryPointId: string; retentionDays: number };
type PendingVisit = { visitId: string; visitorName: string | null };

export function gateApi(user: User, device?: { tenantId: string; id: string; secret: string },
                        observeTime?: (serverTime: number) => Promise<void>) {
  async function request<T>(path: string, body?: unknown, method?: string): Promise<T> {
    const origin = process.env.EXPO_PUBLIC_API_URL;
    if (!origin?.startsWith('https://')) throw new Error('HTTPS API URL required');
    const identity = await getIdTokenResult(user);
    if (device && (identity.claims.tenantId !== device.tenantId ||
      !Array.isArray(identity.claims.roles) || !identity.claims.roles.includes('GUARD'))) {
      throw new Error('Gate session no longer matches the local society');
    }
    const controller = new AbortController();
    const timer = setTimeout(() => controller.abort(), 15000);
    try {
      const response = await fetch(origin.replace(/\/$/, '') + '/api/v1' + path, {
        method: method ?? (body === undefined ? 'GET' : 'POST'),
        headers: { Authorization: 'Bearer ' + identity.token, 'Content-Type': 'application/json' },
        body: body === undefined ? undefined : JSON.stringify(body),
        signal: controller.signal,
      });
      const timestamp = Date.parse(response.headers.get('Date') ?? '');
      if (observeTime && Number.isFinite(timestamp)) await observeTime(timestamp);
      if (!response.ok) throw new Error('Gate request failed');
      return await response.json();
    } finally {
      clearTimeout(timer);
    }
  }
  return {
    push: (operations: CheckIn[]) => {
      if (!device) throw new Error('Gate device registration required');
      const payload = operations.map(({ visitorName, ...operation }) =>
        operation.personalDataExpired ? operation : { ...operation, visitorName });
      return request<PushResult>('/gate/sync', { deviceId: device.id, deviceKey: device.secret, operations: payload });
    },
    units: (cursor?: string) =>
      request<UnitPage>('/gate/units' + (cursor ? '?cursor=' + encodeURIComponent(cursor) : '')),
    pull: (after: string) => request<Operation[]>('/gate/sync?after=' + encodeURIComponent(after)),
    pending: async () => (await request<{ items: PendingVisit[] }>('/me/visits?state=AWAITING_HOST')).items,
    entryPoints: async () => (await request<{ items: EntryPoint[] }>('/gate/entry-points')).items,
    retention: () => request<{ retentionDays: number }>('/gate/retention'),
    startShift: (entryPointId?: string) => {
      if (!device) throw new Error('Gate device registration required');
      return request<Shift>('/gate/shifts', { deviceId: device.id, deviceKey: device.secret, entryPointId });
    },
    endShift: (shift: string) => request<Shift>('/gate/shifts/' + encodeURIComponent(shift) + '/end', {}),
    exit: (visitId: string) => request<Operation>('/gate/visits/' + encodeURIComponent(visitId) + '/exit', {}),
    fallback: (visitId: string, decision: 'APPROVED' | 'DENIED', reasonCode: string) =>
      request<Operation>('/gate/visits/' + encodeURIComponent(visitId) + '/fallback', { decision, reasonCode }, 'PUT'),
    decide: (visitId: string, decision: 'APPROVED' | 'DENIED') =>
      request<Operation>('/gate/visits/' + encodeURIComponent(visitId) + '/decision', { decision }, 'PUT'),
  };
}
