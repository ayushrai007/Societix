export const categories = ['GUEST', 'DELIVERY', 'CAB', 'SERVICE_PROVIDER', 'DAILY_HELP', 'STAFF', 'CONTRACTOR', 'OTHER'] as const;
export type Category = typeof categories[number];

export type CheckIn = {
  operationId: string;
  visitId: string;
  unitId: string;
  routingVersion: string;
  capturedBy: string;
  retryOf?: string | null;
  visitorName: string | null;
  category?: Category;
  personalDataExpired?: boolean;
  hlc: string;
};

export type Operation = {
  cursor: string;
  operationId: string;
  visitId: string;
  unitId: string;
  kind: 'CHECK_IN' | 'APPROVED' | 'DENIED' | 'TIMED_OUT' | 'EXPIRED' | 'EXITED';
  visitorName: string | null;
  hlc: string | null;
  category?: Category;
  redactAt?: string;
  retentionDays?: number;
};

export type Unit = {
  unitId: string;
  label: string;
  wing: string | null;
  floor: string | null;
  routingVersion: string;
};

export type UnitPage = { items: Unit[]; nextCursor: string | null };

export async function refreshUnits(
  store: { replaceUnits(units: Unit[]): Promise<void> },
  load: (cursor?: string) => Promise<UnitPage>,
) {
  const units: Unit[] = [];
  let cursor: string | undefined;
  for (;;) {
    const page = await load(cursor);
    units.push(...page.items);
    if (!page.nextCursor) break;
    cursor = page.nextCursor;
  }
  await store.replaceUnits(units);
}

export type PushResult = { accepted: string[]; rejected: string[] };
export type Visit = CheckIn & { decision: 'WAITING' | Exclude<Operation['kind'], 'CHECK_IN'>; rejected: boolean };

// Matches the server's maximum lead. Older offline operations remain valid.
const MAX_CLOCK_LEAD_MS = 5 * 60 * 1000;

export function isAcceptableHlc(hlc: string, now: number): boolean {
  return Number(hlc.split(':')[0]) <= now + MAX_CLOCK_LEAD_MS;
}

export function nextHlc(previous: string | null, now: number): string {
  const [physical, counter] = (previous ?? '0:0').split(':').map(Number);
  return Math.max(physical, now).toString().padStart(13, '0') + ':' +
    (now > physical ? 0 : counter + 1).toString().padStart(12, '0');
}

export type SyncStore = {
  pending(): Promise<CheckIn[]>;
  acknowledge(result: PushResult): Promise<void>;
  cursor(): Promise<string>;
  merge(rows: Operation[]): Promise<void>;
};

export type SyncApi = {
  push(operations: CheckIn[]): Promise<PushResult>;
  pull(after: string): Promise<Operation[]>;
};

export async function synchronize(store: SyncStore, api: SyncApi) {
  // A fixed budget gives pulls a turn even while a guard keeps checking in new visitors.
  for (let page = 0; page < 10; page++) {
    const batch = await store.pending();
    if (batch.length === 0) break;
    const result = await api.push(batch);
    const confirmed = [...result.accepted, ...result.rejected];
    const ids = new Set(batch.map(operation => operation.operationId));
    if (confirmed.length !== batch.length || !confirmed.every(id => ids.delete(id))) {
      throw new Error('Incomplete sync acknowledgement');
    }
    await store.acknowledge(result);
  }
  for (let page = 0; page < 10; page++) {
    const rows = await api.pull(await store.cursor());
    if (rows.length === 0) break;
    await store.merge(rows);
    if (rows.length < 100) break;
  }
}
