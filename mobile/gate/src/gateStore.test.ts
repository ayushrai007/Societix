import assert from 'node:assert/strict';
import { randomUUID } from 'node:crypto';
import { mkdtempSync, rmSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { DatabaseSync } from 'node:sqlite';
import { test } from 'node:test';
import { initializeGateStore, type GateDatabase } from './gateStore.ts';
import { refreshUnits, synchronize } from './protocol.ts';

const recent = Date.now() - 60000;

function open(file: string): GateDatabase {
  const db = new DatabaseSync(file);
  type Value = string | number | null;
  return {
    execAsync: async sql => db.exec(sql),
    runAsync: async (sql, ...params) => db.prepare(sql).run(...params),
    async getFirstAsync<T>(sql: string, ...params: Value[]) {
      return (db.prepare(sql).get(...params) as T | undefined) ?? null;
    },
    async getAllAsync<T>(sql: string, ...params: Value[]) {
      return db.prepare(sql).all(...params) as T[];
    },
    async withTransactionAsync(work) {
      db.exec('BEGIN');
      try {
        await work();
        db.exec('COMMIT');
      } catch (error) {
        db.exec('ROLLBACK');
        throw error;
      }
    },
    closeAsync: async () => db.close(),
  };
}

test('the next guard syncs their predecessor’s backlog after reopening the society store', async () => {
  const folder = mkdtempSync(join(tmpdir(), 'gate-store-'));
  const file = join(folder, 'gate.db');
  try {
    const unitId = randomUUID();
    const first = await initializeGateStore(open(file), randomUUID);
    await first.replaceUnits([{ unitId, label: '301', wing: 'North', floor: '3', routingVersion: 'a'.repeat(64) }]);
    const guardA = randomUUID();
    const guardB = randomUUID();
    await first.checkIn(unitId, 'Local visitor', guardA);
    const [original] = await first.pending();
    await first.close();

    const restarted = await initializeGateStore(open(file), randomUUID);
    try {
      assert.deepEqual(await restarted.pending(), [original]);
      assert.equal((await restarted.searchUnits('north'))[0].unitId, unitId);
      assert.equal(original.routingVersion, 'a'.repeat(64));
      assert.equal((await restarted.visits())[0].visitorName, 'Local visitor');
      await restarted.checkIn(unitId, 'Next visitor', guardB);
      const [, next] = await restarted.pending();
      assert.equal(next.operationId.split(':')[0], original.operationId.split(':')[0]);
      assert.ok(next.operationId > original.operationId);
      const capturedBy: string[] = [];
      await synchronize(restarted, {
        async push(batch) {
          capturedBy.push(...batch.map(row => row.capturedBy));
          return { accepted: batch.map(row => row.operationId), rejected: [] };
        },
        pull: async () => [],
      });
      assert.deepEqual(capturedBy, [guardA, guardB]);
      assert.deepEqual(await restarted.pending(), []);
    } finally {
      await restarted.close();
    }
  } finally {
    rmSync(folder, { recursive: true, force: true });
  }
});

test('SQLite projects the same visit for different delivery orders and replays', async () => {
  const unitId = randomUUID();
  const visitId = randomUUID();
  const base = { unitId, visitId, kind: 'CHECK_IN' as const };
  const earlier = { ...base, cursor: '1', operationId: randomUUID(), visitorName: 'Earlier',
    hlc: `${recent}:000000000001` };
  const later = { ...base, cursor: '2', operationId: randomUUID(), visitorName: 'Later',
    hlc: `${recent}:000000000002` };
  const decision = { ...base, cursor: '3', operationId: 'decision:' + visitId,
    kind: 'APPROVED' as const, visitorName: null, hlc: null };
  for (const operations of [[earlier, later, decision], [later, earlier, decision]]) {
    const store = await initializeGateStore(open(':memory:'), randomUUID);
    try {
      await store.merge(operations);
      await store.merge(operations);
      const [visit] = await store.visits();
      assert.equal(visit.visitorName, 'Later');
      assert.equal(visit.decision, 'APPROVED');
      assert.equal(await store.cursor(), '3');
      assert.deepEqual(await store.pending(), []);
    } finally {
      await store.close();
    }
  }
});


test('a far-future pull does not move the tablet clock forward', async () => {
  const store = await initializeGateStore(open(':memory:'), randomUUID);
  try {
    await store.merge([{
      unitId: randomUUID(), visitId: randomUUID(), cursor: '1', operationId: randomUUID(),
      kind: 'CHECK_IN', visitorName: 'Visitor', hlc: '9999999999999:000000000000',
    }]);
    const unitId = randomUUID();
    await store.replaceUnits([{ unitId, label: '301', wing: null, floor: null, routingVersion: 'a'.repeat(64) }]);
    await store.checkIn(unitId, 'Local visitor', randomUUID());
    const [local] = await store.pending();
    assert.ok(Number(local.hlc.split(':')[0]) <= Date.now());
  } finally {
    await store.close();
  }
});


test('interrupted directory refresh keeps the previous offline snapshot', async () => {
  const store = await initializeGateStore(open(':memory:'), randomUUID);
  const unit = { unitId: randomUUID(), label: '301', wing: null, floor: null, routingVersion: 'a'.repeat(64) };
  try {
    await store.replaceUnits([unit]);
    const page = Array.from({ length: 100 }, (_, i) => ({ ...unit, unitId: randomUUID(), label: String(i) }));
    await assert.rejects(refreshUnits(store, async cursor => {
      if (cursor) throw new Error('Disconnected');
      return { items: page, nextCursor: 'next-page' };
    }));
    assert.equal((await store.searchUnits('301'))[0].unitId, unit.unitId);
    await assert.rejects(store.checkIn(randomUUID(), 'Unknown flat', randomUUID()), /cached directory/);
    assert.deepEqual(await store.pending(), []);
  } finally {
    await store.close();
  }
});

test('upgrading the previous flat store preserves waiting and rejected check-ins', async () => {
  const db = open(':memory:');
  const deviceId = randomUUID();
  const unitId = randomUUID();
  const guardId = randomUUID();
  const waitingId = deviceId + ':000000000001';
  const rejectedId = deviceId + ':000000000002';
  const waitingVisit = randomUUID();
  const rejectedVisit = randomUUID();
  const routingVersion = 'a'.repeat(64);
  await db.execAsync(`
    CREATE TABLE sync_state (
      id INTEGER PRIMARY KEY CHECK (id = 1),
      device_id TEXT NOT NULL, counter INTEGER NOT NULL, cursor TEXT NOT NULL, hlc TEXT
    );
    CREATE TABLE gate_operation (
      operation_id TEXT PRIMARY KEY, visit_id TEXT NOT NULL, unit_id TEXT NOT NULL, routing_version TEXT,
      kind TEXT NOT NULL, visitor_name TEXT, hlc TEXT, captured_by TEXT,
      sync_status TEXT NOT NULL CHECK (sync_status IN ('WAITING', 'SYNCED', 'REJECTED'))
    );
  `);
  await db.runAsync('INSERT INTO sync_state VALUES (1, ?, 2, ?, ?)',
    deviceId, '42', `${recent}:000000000002`);
  await db.runAsync(`
    INSERT INTO gate_operation VALUES
      (?, ?, ?, ?, 'CHECK_IN', 'Waiting visitor', '${recent}:000000000001', ?, 'WAITING'),
      (?, ?, ?, ?, 'CHECK_IN', 'Rejected visitor', '${recent}:000000000002', ?, 'REJECTED')
  `, waitingId, waitingVisit, unitId, routingVersion, guardId,
    rejectedId, rejectedVisit, unitId, routingVersion, guardId);

  const store = await initializeGateStore(db, randomUUID);
  try {
    assert.equal(await store.deviceId(), deviceId);
    assert.equal(await store.cursor(), '42');
    assert.deepEqual((await store.pending()).map(row => [row.operationId, row.visitId, row.retryOf]),
      [[waitingId, waitingVisit, null]]);
    assert.deepEqual((await store.visits()).map(row => [row.operationId, row.visitorName, row.rejected]),
      [[rejectedId, 'Rejected visitor', 1], [waitingId, 'Waiting visitor', 0]]);

    const refreshedVersion = 'b'.repeat(64);
    await store.replaceUnits([{ unitId, label: '301', wing: null, floor: null, routingVersion: refreshedVersion }]);
    await store.retryCheckIn(rejectedId, refreshedVersion);
    const [waiting, retry] = await store.pending();
    assert.equal(waiting.operationId, waitingId);
    assert.equal(retry.operationId, deviceId + ':000000000003');
    assert.equal(retry.retryOf, rejectedId);
    assert.equal(retry.visitId, rejectedVisit);
    assert.equal(retry.capturedBy, guardId);
    assert.equal(retry.visitorName, 'Rejected visitor');
  } finally {
    await store.close();
  }
});

test('a rejected check-in retries with the confirmed directory and keeps the saved visit', async () => {
  const db = open(':memory:');
  const store = await initializeGateStore(db, randomUUID);
  const unit = { unitId: randomUUID(), label: '301', wing: null, floor: null, routingVersion: 'a'.repeat(64) };
  try {
    await store.replaceUnits([unit]);
    await store.checkIn(unit.unitId, 'Saved visitor', randomUUID());
    const [original] = await store.pending();
    await store.acknowledge({ accepted: [], rejected: [original.operationId] });
    assert.equal((await store.visits())[0].rejected, 1);

    const refreshed = { ...unit, routingVersion: 'b'.repeat(64) };
    await store.replaceUnits([refreshed]);
    assert.deepEqual({ ...await store.retryUnit(original.operationId) }, refreshed);
    await assert.rejects(store.retryCheckIn(original.operationId, unit.routingVersion), /Confirm/);
    await db.runAsync("UPDATE sync_state SET hlc = '9999999999999:000000000000' WHERE id = 1");
    await store.retryCheckIn(original.operationId, refreshed.routingVersion);
    await assert.rejects(store.retryCheckIn(original.operationId, refreshed.routingVersion), /no longer/);
    const [retry] = await store.pending();
    assert.equal(retry.visitId, original.visitId);
    assert.equal(retry.visitorName, original.visitorName);
    assert.equal(retry.capturedBy, original.capturedBy);
    assert.equal(retry.retryOf, original.operationId);
    assert.equal(retry.routingVersion, refreshed.routingVersion);
    assert.ok(Number(retry.hlc.split(':')[0]) <= Date.now());
    assert.notEqual(retry.operationId, original.operationId);
    assert.deepEqual((await store.visits()).map(visit => visit.operationId), [retry.operationId]);
    await synchronize(store, {
      push: async operations => ({ accepted: operations.map(operation => operation.operationId), rejected: [] }),
      pull: async () => [],
    });
    assert.deepEqual(await store.pending(), []);
  } finally {
    await store.close();
  }
});

test('an offline name expires without losing its operation, and a pull cannot restore it', async () => {
  let now = Date.now();
  const store = await initializeGateStore(open(':memory:'), randomUUID, () => now);
  try {
    const unitId = randomUUID();
    const guard = randomUUID();
    await store.replaceUnits([{ unitId, label: '301', wing: null, floor: null, routingVersion: 'a'.repeat(64) }]);
    await store.checkIn(unitId, 'First visitor', guard, 'SERVICE_PROVIDER');
    const [first] = await store.pending();
    now += 31 * 24 * 60 * 60 * 1000;
    await store.checkIn(unitId, 'Second visitor', guard);
    const [expired, fresh] = await store.pending();
    assert.equal(expired.operationId, first.operationId);
    assert.equal(expired.visitorName, null);
    assert.equal(expired.personalDataExpired, true);
    assert.equal(expired.category, 'SERVICE_PROVIDER');
    assert.equal(fresh.visitorName, 'Second visitor');
    const latePull = { cursor: '1', operationId: first.operationId, visitId: first.visitId, unitId, kind: 'CHECK_IN' as const,
      visitorName: 'First visitor', hlc: first.hlc };
    await synchronize(store, {
      async push(rows) {
        assert.deepEqual(rows, [expired, fresh]);
        return { accepted: rows.map(row => row.operationId), rejected: [] };
      },
      async pull(cursor) {
        return cursor === '0' ? [latePull] : [];
      },
    });
    assert.equal((await store.visits()).find(row => row.visitId === first.visitId)?.visitorName, null);
    assert.equal((await store.visits()).find(row => row.visitId === fresh.visitId)?.visitorName, 'Second visitor');
    assert.deepEqual(await store.pending(), []);
  } finally {
    await store.close();
  }
});

test('a rejected check-in automatically queues one redacted replacement on expiry', async () => {
  let now = Date.now();
  const store = await initializeGateStore(open(':memory:'), randomUUID, () => now);
  try {
    const unitId = randomUUID();
    await store.replaceUnits([{ unitId, label: '101', wing: null, floor: null, routingVersion: 'a'.repeat(64) }]);
    await store.checkIn(unitId, 'Rejected visitor', randomUUID());
    const [first] = await store.pending();
    await store.acknowledge({ accepted: [], rejected: [first.operationId] });
    now += 31 * 24 * 60 * 60 * 1000;
    const [replacement] = await store.pending();
    assert.notEqual(replacement.operationId, first.operationId);
    assert.equal(replacement.retryOf, first.operationId);
    assert.equal(replacement.visitId, first.visitId);
    assert.equal(replacement.visitorName, null);
    assert.deepEqual(await store.pending(), [replacement]);
  } finally {
    await store.close();
  }
});

test('shortening retention also expires a cached visit pulled from another gate', async () => {
  const now = Date.now();
  const day = 24 * 60 * 60 * 1000;
  const store = await initializeGateStore(open(':memory:'), randomUUID, () => now);
  try {
    await store.merge([{ operationId: randomUUID(), visitId: randomUUID(), unitId: randomUUID(), cursor: '1',
      kind: 'CHECK_IN', visitorName: 'Remote visitor', hlc: `${now - 3 * day}:000000000000`,
      redactAt: new Date(now + 27 * day).toISOString(), retentionDays: 30 }]);
    assert.equal((await store.visits())[0].visitorName, 'Remote visitor');
    await store.setRetentionDays(2);
    assert.equal((await store.visits())[0].visitorName, null);
  } finally {
    await store.close();
  }
});
