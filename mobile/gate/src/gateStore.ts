import { isAcceptableHlc, nextHlc, type CheckIn, type Operation, type PushResult, type SyncStore, type Unit, type Visit } from './protocol.ts';

type BoundValue = string | number | null;

export interface GateDatabase {
  execAsync(sql: string): Promise<void>;
  runAsync(sql: string, ...params: BoundValue[]): Promise<unknown>;
  getFirstAsync<T>(sql: string, ...params: BoundValue[]): Promise<T | null>;
  getAllAsync<T>(sql: string, ...params: BoundValue[]): Promise<T[]>;
  withTransactionAsync(work: () => Promise<void>): Promise<void>;
  closeAsync(): Promise<void>;
}

const columns = 'operation_id AS operationId, visit_id AS visitId, unit_id AS unitId, routing_version AS routingVersion, captured_by AS capturedBy, visitor_name AS visitorName, hlc, retry_of AS retryOf';

export async function initializeGateStore(db: GateDatabase, createId: () => string) {
  await db.execAsync(`
      PRAGMA journal_mode = WAL;
      PRAGMA synchronous = FULL;
      CREATE TABLE IF NOT EXISTS sync_state (
        id INTEGER PRIMARY KEY CHECK (id = 1),
        device_id TEXT NOT NULL, counter INTEGER NOT NULL, cursor TEXT NOT NULL, hlc TEXT
      );
      CREATE TABLE IF NOT EXISTS gate_operation (
        operation_id TEXT PRIMARY KEY, visit_id TEXT NOT NULL, unit_id TEXT NOT NULL, routing_version TEXT,
        kind TEXT NOT NULL, visitor_name TEXT, hlc TEXT, captured_by TEXT,
        sync_status TEXT NOT NULL CHECK (sync_status IN ('WAITING', 'SYNCED', 'REJECTED'))
      );
      CREATE TABLE IF NOT EXISTS unit_directory (
        unit_id TEXT PRIMARY KEY, label TEXT NOT NULL, wing TEXT, floor TEXT, routing_version TEXT NOT NULL
      );
      CREATE INDEX IF NOT EXISTS gate_sync_status ON gate_operation (sync_status, hlc);
      CREATE INDEX IF NOT EXISTS gate_visit ON gate_operation (visit_id, kind, hlc);
    `);
  // Upgrade the existing encrypted flat store without discarding any waiting or rejected rows.
  await db.withTransactionAsync(async () => {
    const existing = await db.getAllAsync<{ name: string }>('PRAGMA table_info(gate_operation)');
    if (!existing.some(column => column.name === 'retry_of')) {
      await db.execAsync('ALTER TABLE gate_operation ADD COLUMN retry_of TEXT');
    }
    if (!existing.some(column => column.name === 'superseded_by')) {
      await db.execAsync('ALTER TABLE gate_operation ADD COLUMN superseded_by TEXT');
    }
    await db.runAsync('INSERT OR IGNORE INTO sync_state VALUES (1, ?, 0, ?, NULL)', createId(), '0');
  });
  return new GateStore(db, createId);
}

class GateStore implements SyncStore {
  private queue: Promise<unknown> = Promise.resolve();

  private run<T>(work: () => Promise<T>): Promise<T> {
    const result = this.queue.then(work);
    this.queue = result.catch(() => {});
    return result;
  }

  private transaction(work: (tx: GateDatabase) => Promise<void>) {
    return this.run(() => this.db.withTransactionAsync(() => work(this.db)));
  }

  private readonly db: GateDatabase;
  private readonly createId: () => string;

  constructor(db: GateDatabase, createId: () => string) {
    this.db = db;
    this.createId = createId;
  }

  close() {
    return this.run(() => this.db.closeAsync());
  }

  async deviceId() {
    const row = await this.run(() => this.db.getFirstAsync<{device_id: string}>(
      'SELECT device_id FROM sync_state WHERE id = 1'));
    if (!row) throw new Error('Missing device registration');
    return row.device_id;
  }

  replaceUnits(units: Unit[]) {
    return this.transaction(async tx => {
      await tx.runAsync('DELETE FROM unit_directory');
      await tx.runAsync(`
        INSERT INTO unit_directory (unit_id, label, wing, floor, routing_version)
        SELECT json_extract(value, '$.unitId'), json_extract(value, '$.label'),
               json_extract(value, '$.wing'), json_extract(value, '$.floor'),
               json_extract(value, '$.routingVersion')
        FROM json_each(?)
      `, JSON.stringify(units));
    });
  }

  searchUnits(search: string) {
    return this.run(() => this.db.getAllAsync<Unit>(`
      SELECT unit_id AS unitId, label, wing, floor, routing_version AS routingVersion
      FROM unit_directory WHERE instr(lower(label || ' ' || coalesce(wing, '')), lower(?)) > 0
      ORDER BY label, unit_id LIMIT 20
    `, search.trim()));
  }

  checkIn(unitId: string, visitorName: string, guardId: string) {
    return this.transaction(async tx => {
      const unit = await tx.getFirstAsync<{ routing_version: string }>(
        'SELECT routing_version FROM unit_directory WHERE unit_id = ?', unitId);
      if (!unit) throw new Error('Select a flat from the cached directory');
      await this.queueCheckIn(tx, this.createId(), unitId, unit.routing_version, visitorName, guardId, null);
    });
  }

  retryUnit(operationId: string) {
    return this.run(() => this.db.getFirstAsync<Unit>(`
      SELECT unit.unit_id AS unitId, unit.label, unit.wing, unit.floor, unit.routing_version AS routingVersion
      FROM gate_operation op JOIN unit_directory unit ON unit.unit_id = op.unit_id
      WHERE op.operation_id = ? AND op.sync_status = 'REJECTED' AND op.superseded_by IS NULL
    `, operationId));
  }

  retryCheckIn(operationId: string, confirmedVersion: string) {
    return this.transaction(async tx => {
      const original = await tx.getFirstAsync<CheckIn>(`
        SELECT ${columns} FROM gate_operation
        WHERE operation_id = ? AND sync_status = 'REJECTED' AND superseded_by IS NULL
      `, operationId);
      if (!original) throw new Error('Check-in is no longer waiting for retry');
      const unit = await tx.getFirstAsync<{ routing_version: string }>(
        'SELECT routing_version FROM unit_directory WHERE unit_id = ?', original.unitId);
      if (unit?.routing_version !== confirmedVersion) throw new Error('Confirm the current flat again');

      const replacement = await this.queueCheckIn(tx, original.visitId, original.unitId,
        confirmedVersion, original.visitorName, original.capturedBy, operationId);
      await tx.runAsync('UPDATE gate_operation SET superseded_by = ? WHERE operation_id = ?',
        replacement, operationId);
    });
  }

  private async queueCheckIn(tx: GateDatabase, visitId: string, unitId: string, routingVersion: string,
    visitorName: string, guardId: string, retryOf: string | null) {
    const state = await tx.getFirstAsync<{ device_id: string; counter: number; hlc: string | null }>(
      'SELECT device_id, counter, hlc FROM sync_state WHERE id = 1');
    if (!state) throw new Error('Missing sync state');
    const counter = state.counter + 1;
    const now = Date.now();
    const previous = state.hlc && isAcceptableHlc(state.hlc, now) ? state.hlc : null;
    const hlc = nextHlc(previous, now);
    const operationId = state.device_id + ':' + counter.toString().padStart(12, '0');
    await tx.runAsync(`
      INSERT INTO gate_operation (operation_id, visit_id, unit_id, routing_version, kind,
        visitor_name, hlc, captured_by, sync_status, retry_of)
      VALUES (?, ?, ?, ?, 'CHECK_IN', ?, ?, ?, 'WAITING', ?)
    `, operationId, visitId, unitId, routingVersion, visitorName, hlc, guardId, retryOf);
    await tx.runAsync('UPDATE sync_state SET counter = ?, hlc = ? WHERE id = 1', counter, hlc);
    return operationId;
  }

  pending() {
    return this.run(() => this.db.getAllAsync<CheckIn>(
      `SELECT ${columns} FROM gate_operation WHERE sync_status = 'WAITING' ORDER BY hlc LIMIT 100`));
  }

  async acknowledge(result: PushResult) {
    await this.transaction(async tx => {
      for (const [ids, status] of [[result.accepted, 'SYNCED'], [result.rejected, 'REJECTED']] as const) {
        for (const id of ids) {
          await tx.runAsync('UPDATE gate_operation SET sync_status = ? WHERE operation_id = ?', status, id);
        }
      }
    });
  }

  async cursor() {
    return this.run(async () => (await this.db.getFirstAsync<{cursor: string}>(
      'SELECT cursor FROM sync_state WHERE id = 1'))?.cursor ?? '0');
  }

  async merge(rows: Operation[]) {
    const last = rows.at(-1);
    if (!last) return;
    await this.transaction(async tx => {
      for (const op of rows) {
        await tx.runAsync(`
          INSERT INTO gate_operation (operation_id, visit_id, unit_id, kind, visitor_name, hlc, sync_status)
          VALUES (?, ?, ?, ?, ?, ?, 'SYNCED')
          ON CONFLICT (operation_id) DO NOTHING
        `, op.operationId, op.visitId, op.unitId, op.kind, op.visitorName, op.hlc);
        if (op.hlc && isAcceptableHlc(op.hlc, Date.now())) {
          await tx.runAsync('UPDATE sync_state SET hlc = max(coalesce(hlc, ?), ?) WHERE id = 1', op.hlc, op.hlc);
        }
      }
      await tx.runAsync('UPDATE sync_state SET cursor = ? WHERE id = 1', last.cursor);
    });
  }

  visits() {
    return this.run(() => this.db.getAllAsync<Visit>(`
      SELECT ${columns}, (sync_status = 'REJECTED') AS rejected,
        coalesce((SELECT kind FROM gate_operation decision
          WHERE decision.visit_id = ranked.visit_id AND decision.kind <> 'CHECK_IN'), 'WAITING') AS decision
      FROM (
        SELECT gate_operation.*, row_number() OVER (
          PARTITION BY visit_id ORDER BY hlc DESC, operation_id DESC
        ) AS rank
        FROM gate_operation WHERE kind = 'CHECK_IN' AND superseded_by IS NULL
      ) ranked WHERE rank = 1 ORDER BY rejected DESC, hlc DESC LIMIT 100
    `));
  }
}
