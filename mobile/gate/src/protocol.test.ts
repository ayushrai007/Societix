import assert from 'node:assert/strict';
import { test } from 'node:test';
import { nextHlc, synchronize, type CheckIn, type SyncStore } from './protocol.ts';

test('logical clock advances after an offline clock moves backwards', () => {
  assert.equal(nextHlc('1770000000000:000000000004', 1769999000000), '1770000000000:000000000005');
  assert.equal(nextHlc('1770000000000:000000000004', 1770000001000), '1770000001000:000000000000');
});

test('a lost acknowledgement preserves the backlog and retries every operation without loss', async () => {
  const pending = new Map<string, CheckIn>();
  for (let index = 0; index < 650; index++) {
    const operationId = 'device:' + index;
    pending.set(operationId, { operationId, visitId: operationId, unitId: 'unit', routingVersion: 'a'.repeat(64), capturedBy: 'guard-a',
      visitorName: 'Test visitor', hlc: '1770000000000:000000000000' });
  }
  const server = new Set<string>();
  let lost = true;
  const store: SyncStore = {
    pending: async () => Array.from(pending.values()).slice(0, 100),
    acknowledge: async result => { result.accepted.forEach(id => pending.delete(id)); },
    cursor: async () => '0',
    merge: async () => {},
  };
  const api = {
    async push(batch: CheckIn[]) {
      batch.forEach(row => server.add(row.operationId));
      if (lost) { lost = false; throw new Error('Connection interrupted'); }
      return { accepted: batch.map(row => row.operationId), rejected: [] };
    },
    pull: async () => [],
  };

  await assert.rejects(synchronize(store, api), /interrupted/);
  assert.equal(pending.size, 650);
  await synchronize(store, api);
  assert.equal(pending.size, 0);
  assert.equal(server.size, 650);
});
