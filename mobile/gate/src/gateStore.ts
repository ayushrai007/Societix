import { isAcceptableHlc, nextHlc, type Category, type CheckIn, type Operation, type PushResult, type SyncStore, type Unit, type Visit } from './protocol.ts';

type BoundValue = string | number | null;

export interface GateDatabase {
  execAsync(sql: string): Promise<void>;
  runAsync(sql: string, ...params: BoundValue[]): Promise<unknown>;
  getFirstAsync<T>(sql: string, ...params: BoundValue[]): Promise<T | null>;
  getAllAsync<T>(sql: string, ...params: BoundValue[]): Promise<T[]>;
  withTransactionAsync(work: () => Promise<void>): Promise<void>;
  closeAsync(): Promise<void>;
}

const DAY_MS = 24 * 60 * 60 * 1000;
const columns = 'operation_id AS operationId, visit_id AS visitId, unit_id AS unitId, routing_version AS routingVersion, captured_by AS capturedBy, visitor_name AS visitorName, hlc, retry_of AS retryOf, category';
export type LocalShift = { id: string; entryPointId: string; retentionDays: number; guardId: string };


export async function initializeGateStore(db: GateDatabase, createId: () => string, now: () => number = Date.now) {
  await db.execAsync(`
      PRAGMA journal_mode = WAL;
      PRAGMA synchronous = FULL;
      PRAGMA secure_delete = ON;
      CREATE TABLE IF NOT EXISTS sync_state (
        id INTEGER PRIMARY KEY CHECK (id = 1),
        device_id TEXT NOT NULL, counter INTEGER NOT NULL, cursor TEXT NOT NULL, hlc TEXT
      );
      CREATE TABLE IF NOT EXISTS gate_operation (
        operation_id TEXT PRIMARY KEY, visit_id TEXT NOT NULL, unit_id TEXT NOT NULL, routing_version TEXT,
        kind TEXT NOT NULL, visitor_name TEXT, hlc TEXT, captured_by TEXT,
        sync_status TEXT NOT NULL CHECK (sync_status IN ('WAITING', 'SYNCED', 'REJECTED'))
      );
      CREATE TABLE IF NOT EXISTS gate_local_settings (
        id INTEGER PRIMARY KEY CHECK (id = 1), settings TEXT, safe_time INTEGER NOT NULL DEFAULT 0,
        retention_days INTEGER NOT NULL DEFAULT 30
      );
      INSERT OR IGNORE INTO gate_local_settings (id) VALUES (1);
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
    if (!existing.some(column => column.name === 'category')) {
      await db.execAsync("ALTER TABLE gate_operation ADD COLUMN category TEXT NOT NULL DEFAULT 'GUEST'");
    }
    if (!existing.some(column => column.name === 'redact_at')) {
      await db.execAsync('ALTER TABLE gate_operation ADD COLUMN redact_at INTEGER');
    }
    if (!existing.some(column => column.name === 'redact_window')) {
      await db.execAsync('ALTER TABLE gate_operation ADD COLUMN redact_window INTEGER');
    }
    await db.runAsync('INSERT OR IGNORE INTO sync_state VALUES (1, ?, 0, ?, NULL)', createId(), '0');
  });
  const store = new GateStore(db, createId, now);
  await store.expirePersonalData();
  return store;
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
  private readonly now: () => number;

  constructor(db: GateDatabase, createId: () => string, now: () => number) {
    this.db = db;
    this.createId = createId;
    this.now = now;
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

  checkIn(unitId: string, visitorName: string, guardId: string, category: Category = 'GUEST') {
    return this.transaction(async tx => {
      const unit = await tx.getFirstAsync<{ routing_version: string }>(
        'SELECT routing_version FROM unit_directory WHERE unit_id = ?', unitId);
      if (!unit) throw new Error('Select a flat from the cached directory');
      await this.queueCheckIn(tx, this.createId(), unitId, unit.routing_version, visitorName, guardId, null, category);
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
      if (!original || original.visitorName === null) throw new Error('Check-in is no longer waiting for retry');
      const unit = await tx.getFirstAsync<{ routing_version: string }>(
        'SELECT routing_version FROM unit_directory WHERE unit_id = ?', original.unitId);
      if (unit?.routing_version !== confirmedVersion) throw new Error('Confirm the current flat again');

      const replacement = await this.queueCheckIn(tx, original.visitId, original.unitId,
        confirmedVersion, original.visitorName, original.capturedBy, operationId, original.category ?? 'GUEST');
      await tx.runAsync(`
        UPDATE gate_operation SET (redact_at, redact_window) = (
          SELECT redact_at, redact_window FROM gate_operation WHERE operation_id = ?
        ) WHERE operation_id = ?
      `, operationId, replacement);
      await tx.runAsync('UPDATE gate_operation SET superseded_by = ? WHERE operation_id = ?',
        replacement, operationId);
    });
  }

  private async queueCheckIn(tx: GateDatabase, visitId: string, unitId: string, routingVersion: string,
    visitorName: string | null, guardId: string, retryOf: string | null, category: Category, originalHlc?: string) {
    const state = await tx.getFirstAsync<{ device_id: string; counter: number; hlc: string | null }>(
      'SELECT device_id, counter, hlc FROM sync_state WHERE id = 1');
    if (!state) throw new Error('Missing sync state');
    const counter = state.counter + 1;
    const now = this.now();
    const previous = state.hlc && isAcceptableHlc(state.hlc, now) ? state.hlc : null;
    const hlc = originalHlc ?? nextHlc(previous, now);
    const operationId = state.device_id + ':' + counter.toString().padStart(12, '0');
    await tx.runAsync(`
      INSERT INTO gate_operation (operation_id, visit_id, unit_id, routing_version, kind,
        visitor_name, hlc, captured_by, sync_status, retry_of, category)
      VALUES (?, ?, ?, ?, 'CHECK_IN', ?, ?, ?, 'WAITING', ?, ?)
    `, operationId, visitId, unitId, routingVersion, visitorName, hlc, guardId, retryOf, category);
    await tx.runAsync('UPDATE sync_state SET counter = ?, hlc = ? WHERE id = 1', counter, originalHlc ? state.hlc : hlc);
    return operationId;
  }

  async pending() {
    await this.expirePersonalData();
    const rows = await this.run(() => this.db.getAllAsync<CheckIn>(
      `SELECT ${columns} FROM gate_operation WHERE sync_status = 'WAITING' ORDER BY hlc, operation_id LIMIT 100`));
    return rows.map(row => row.visitorName === null ? { ...row, personalDataExpired: true } : row);
  }

  shift() {
    return this.run(async () => {
      const row = await this.db.getFirstAsync<{settings: string | null}>('SELECT settings FROM gate_local_settings');
      return row?.settings ? JSON.parse(row.settings) as LocalShift : null;
    });
  }

  async setShift(shift: LocalShift | null) {
    await this.transaction(async tx => {
      await tx.runAsync('UPDATE gate_local_settings SET settings = ?', shift ? JSON.stringify(shift) : null);
    });
    if (shift) await this.setRetentionDays(shift.retentionDays);
  }

  async setRetentionDays(days: number) {
    if (!Number.isInteger(days) || days < 1 || days > 30) throw new Error('Invalid gate retention window');
    await this.transaction(async tx => {
      const settings = await tx.getFirstAsync<{ retention_days: number }>('SELECT retention_days FROM gate_local_settings');
      if (settings && days < settings.retention_days) {
        await tx.runAsync(`
          UPDATE gate_operation SET redact_at = redact_at - (coalesce(redact_window, ?) - ?) * ?, redact_window = ?
          WHERE redact_at IS NOT NULL AND coalesce(redact_window, ?) > ?
        `, settings.retention_days, days, DAY_MS, days, settings.retention_days, days);
        await tx.runAsync('UPDATE gate_local_settings SET retention_days = ?', days);
      }
    });
    await this.expirePersonalData();
  }

  expirePersonalData(observedServerTime = 0) {
    return this.run(async () => {
      let cleared = false;
      await this.db.withTransactionAsync(async () => {
        const now = this.now();
        await this.db.runAsync('UPDATE gate_local_settings SET safe_time = max(safe_time, ?, ?)',
          now, observedServerTime);
        const settings = await this.db.getFirstAsync<{ safe_time: number; retention_days: number }>(
          'SELECT safe_time, retention_days FROM gate_local_settings');
        if (!settings) throw new Error('Missing gate retention settings');
        const window = settings.retention_days * DAY_MS;
        const due = await this.db.getFirstAsync<{ found: number }>(`
          SELECT EXISTS (SELECT 1 FROM gate_operation WHERE kind = 'CHECK_IN' AND visitor_name IS NOT NULL
            AND coalesce(redact_at, cast(substr(hlc, 1, 13) AS integer) + ?) <= ?) AS found
        `, window, settings.safe_time);
        if (!due?.found) return;
        const rejected = await this.db.getAllAsync<CheckIn>(`
          SELECT ${columns} FROM gate_operation WHERE kind = 'CHECK_IN' AND sync_status = 'REJECTED'
            AND visitor_name IS NOT NULL AND superseded_by IS NULL
            AND coalesce(redact_at, cast(substr(hlc, 1, 13) AS integer) + ?) <= ?
        `, window, settings.safe_time);
        await this.db.runAsync(`
          UPDATE gate_operation SET visitor_name = NULL WHERE kind = 'CHECK_IN' AND visitor_name IS NOT NULL
            AND coalesce(redact_at, cast(substr(hlc, 1, 13) AS integer) + ?) <= ?
        `, window, settings.safe_time);
        for (const row of rejected) {
          const replacement = await this.queueCheckIn(this.db, row.visitId, row.unitId, row.routingVersion,
            null, row.capturedBy, row.operationId, row.category ?? 'GUEST', row.hlc);
          await this.db.runAsync('UPDATE gate_operation SET superseded_by = ? WHERE operation_id = ?',
            replacement, row.operationId);
        }
        cleared = true;
      });
      if (cleared) await this.db.execAsync('PRAGMA wal_checkpoint(TRUNCATE)');
    });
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

  async merge(rows: Operation[], advanceCursor = true) {
    const last = rows.at(-1);
    if (!last) return;
    await this.transaction(async tx => {
      const settings = await tx.getFirstAsync<{ retention_days: number }>('SELECT retention_days FROM gate_local_settings');
      for (const op of rows) {
        const serverDays = op.retentionDays ?? 30;
        const appliedDays = Math.min(serverDays, settings?.retention_days ?? 30);
        const deadline = op.redactAt ? Date.parse(op.redactAt) - (serverDays - appliedDays) * DAY_MS : null;
        await tx.runAsync(`
          INSERT INTO gate_operation (operation_id, visit_id, unit_id, kind, visitor_name, hlc, sync_status, category, redact_at, redact_window)
          VALUES (?, ?, ?, ?, ?, ?, 'SYNCED', ?, ?, ?)
          ON CONFLICT (operation_id) DO UPDATE SET
            visitor_name = CASE WHEN excluded.visitor_name IS NULL THEN NULL ELSE gate_operation.visitor_name END,
            redact_at = excluded.redact_at, redact_window = excluded.redact_window
        `, op.operationId, op.visitId, op.unitId, op.kind, op.visitorName, op.hlc, op.category ?? 'GUEST',
          deadline, deadline === null ? null : appliedDays);
        if (deadline !== null) {
          await tx.runAsync('UPDATE gate_operation SET redact_at = ?, redact_window = ? WHERE visit_id = ?',
            deadline, appliedDays, op.visitId);
        }
        if (op.hlc && isAcceptableHlc(op.hlc, this.now())) {
          await tx.runAsync('UPDATE sync_state SET hlc = max(coalesce(hlc, ?), ?) WHERE id = 1', op.hlc, op.hlc);
        }
      }
      if (advanceCursor) await tx.runAsync('UPDATE sync_state SET cursor = ? WHERE id = 1', last.cursor);
    });
    await this.expirePersonalData();
  }

  async visits() {
    await this.expirePersonalData();
    return this.run(() => this.db.getAllAsync<Visit>(`
      SELECT ${columns}, (sync_status = 'REJECTED') AS rejected,
        coalesce((SELECT kind FROM gate_operation decision
          WHERE decision.visit_id = ranked.visit_id AND decision.kind <> 'CHECK_IN'
          ORDER BY CASE decision.kind WHEN 'EXITED' THEN 3 WHEN 'EXPIRED' THEN 3
            WHEN 'APPROVED' THEN 2 WHEN 'DENIED' THEN 2 ELSE 1 END DESC LIMIT 1), 'WAITING') AS decision
      FROM (
        SELECT gate_operation.*, row_number() OVER (
          PARTITION BY visit_id ORDER BY hlc DESC, operation_id DESC
        ) AS rank
        FROM gate_operation WHERE kind = 'CHECK_IN' AND superseded_by IS NULL
      ) ranked WHERE rank = 1 ORDER BY rejected DESC, hlc DESC LIMIT 100
    `));
  }
}
