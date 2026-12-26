-- SOC-125: workers (society staff, household help, vendor staff), their dated assignments to units,
-- their gate passcodes, and one gate entry per arrival. Attendance is read from the entries; there is
-- no attendance table and no biometric or photo column (DNC-08).
CREATE TABLE worker (
    tenant_id UUID NOT NULL REFERENCES society(id),
    id UUID NOT NULL,
    kind TEXT NOT NULL CHECK (kind IN ('SOCIETY_STAFF', 'DAILY_HELP', 'VENDOR_STAFF')),
    display_name TEXT NOT NULL CHECK (length(btrim(display_name)) BETWEEN 1 AND 80),
    -- AES-GCM ciphertext, as for member phone numbers. A worker in two societies is two rows, each
    -- behind its own society's RLS, so one society never sees the other's number.
    phone_enc BYTEA,
    phone_last4 TEXT CHECK (phone_last4 ~ '^[0-9]{4}$'),
    status TEXT NOT NULL CHECK (status IN ('PENDING_APPROVAL', 'ACTIVE', 'REJECTED', 'INACTIVE')),
    requested_by UUID NOT NULL,
    decided_by UUID,
    decided_at TIMESTAMPTZ,
    created_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    PRIMARY KEY (tenant_id, id),
    FOREIGN KEY (tenant_id, requested_by) REFERENCES society_membership(tenant_id, id),
    FOREIGN KEY (tenant_id, decided_by) REFERENCES society_membership(tenant_id, id),
    CHECK ((phone_enc IS NULL) = (phone_last4 IS NULL)),
    CHECK ((status = 'PENDING_APPROVAL') = (decided_at IS NULL)),
    CHECK ((decided_by IS NULL) = (decided_at IS NULL))
);

CREATE TABLE worker_assignment (
    tenant_id UUID NOT NULL REFERENCES society(id),
    id UUID NOT NULL,
    worker_id UUID NOT NULL,
    unit_id UUID,
    employer_membership_id UUID,
    -- Whole days; open-ended until the assignment is removed.
    valid_during DATERANGE NOT NULL CHECK (NOT isempty(valid_during) AND lower(valid_during) IS NOT NULL),
    created_by UUID NOT NULL,
    ended_by UUID,
    PRIMARY KEY (tenant_id, id),
    FOREIGN KEY (tenant_id, worker_id) REFERENCES worker(tenant_id, id),
    FOREIGN KEY (tenant_id, unit_id) REFERENCES society_unit(tenant_id, id),
    FOREIGN KEY (tenant_id, employer_membership_id) REFERENCES society_membership(tenant_id, id),
    FOREIGN KEY (tenant_id, created_by) REFERENCES society_membership(tenant_id, id),
    FOREIGN KEY (tenant_id, ended_by) REFERENCES society_membership(tenant_id, id),
    CHECK (unit_id IS NOT NULL OR employer_membership_id IS NOT NULL),
    -- A worker is assigned to a unit once for any day.
    CONSTRAINT worker_assignment_one_per_unit
        EXCLUDE USING gist (tenant_id WITH =, worker_id WITH =, unit_id WITH =, valid_during WITH &&)
        WHERE (unit_id IS NOT NULL)
);
CREATE INDEX worker_assignment_unit ON worker_assignment (tenant_id, unit_id);

CREATE TABLE worker_credential (
    tenant_id UUID NOT NULL REFERENCES society(id),
    worker_id UUID NOT NULL,
    -- HMAC-SHA256 of the society and the passcode under a server key. The passcode is never stored.
    passcode_hash TEXT NOT NULL CHECK (passcode_hash ~ '^[0-9a-f]{64}$'),
    valid_until TIMESTAMPTZ NOT NULL,
    rotated_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    issued_by UUID NOT NULL,
    PRIMARY KEY (tenant_id, worker_id),
    -- A passcode identifies one worker of the society.
    UNIQUE (tenant_id, passcode_hash),
    FOREIGN KEY (tenant_id, worker_id) REFERENCES worker(tenant_id, id),
    FOREIGN KEY (tenant_id, issued_by) REFERENCES society_membership(tenant_id, id)
);

CREATE TABLE worker_entry (
    tenant_id UUID NOT NULL REFERENCES society(id),
    id UUID NOT NULL,
    worker_id UUID NOT NULL,
    entry_point_id UUID NOT NULL,
    device_id UUID NOT NULL,
    -- Guards are recorded by identity, as on gate operations.
    recorded_by UUID NOT NULL,
    arrived_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    exited_at TIMESTAMPTZ,
    exit_recorded_by UUID,
    -- Set when no exit was recorded within a day. It closes the entry without claiming the worker
    -- was seen leaving, so attendance can tell a confirmed exit from a missed checkout.
    expired_at TIMESTAMPTZ,
    PRIMARY KEY (tenant_id, id),
    FOREIGN KEY (tenant_id, worker_id) REFERENCES worker(tenant_id, id),
    FOREIGN KEY (tenant_id, entry_point_id) REFERENCES gate_entry_point(tenant_id, id),
    FOREIGN KEY (tenant_id, device_id) REFERENCES gate_device(tenant_id, device_id),
    CHECK ((exited_at IS NULL) = (exit_recorded_by IS NULL)),
    CHECK (exited_at IS NULL OR exited_at >= arrived_at),
    CHECK (expired_at IS NULL OR expired_at >= arrived_at),
    CHECK (exited_at IS NULL OR expired_at IS NULL)
);
-- A worker is inside at most once; a second passcode entry returns the open one.
CREATE UNIQUE INDEX worker_entry_one_open ON worker_entry (tenant_id, worker_id)
    WHERE exited_at IS NULL AND expired_at IS NULL;
CREATE INDEX worker_entry_history ON worker_entry (tenant_id, worker_id, arrived_at DESC);

-- The outcome of every accepted passcode entry request, by the id the tablet chose. A retry returns
-- the entry it was answered with, even after that entry closed, so it never becomes a new arrival.
CREATE TABLE worker_entry_request (
    tenant_id UUID NOT NULL REFERENCES society(id),
    request_id UUID NOT NULL,
    entry_id UUID NOT NULL,
    device_id UUID NOT NULL,
    -- The keyed hash of the passcode given, so the id cannot be reused with another passcode.
    passcode_hash TEXT NOT NULL CHECK (passcode_hash ~ '^[0-9a-f]{64}$'),
    recorded_by UUID NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    PRIMARY KEY (tenant_id, request_id),
    FOREIGN KEY (tenant_id, entry_id) REFERENCES worker_entry(tenant_id, id),
    FOREIGN KEY (tenant_id, device_id) REFERENCES gate_device(tenant_id, device_id)
);

-- The visits a passcode entry created, one per assigned unit.
ALTER TABLE gate_visit ADD COLUMN worker_entry_id UUID;
ALTER TABLE gate_visit ADD CONSTRAINT gate_visit_worker_entry
    FOREIGN KEY (tenant_id, worker_entry_id) REFERENCES worker_entry(tenant_id, id);
CREATE INDEX gate_visit_worker_entry ON gate_visit (tenant_id, worker_entry_id) WHERE worker_entry_id IS NOT NULL;

DO $$
DECLARE worker_table text;
BEGIN
    FOREACH worker_table IN ARRAY ARRAY['worker', 'worker_assignment', 'worker_credential', 'worker_entry', 'worker_entry_request'] LOOP
        EXECUTE format('ALTER TABLE %1$s ENABLE ROW LEVEL SECURITY', worker_table);
        EXECUTE format('ALTER TABLE %1$s FORCE ROW LEVEL SECURITY', worker_table);
        EXECUTE format($policy$
            CREATE POLICY %1$s_tenant_isolation ON %1$s
                USING (tenant_id = CASE
                    WHEN current_setting('app.tenant_id', true) ~* '^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$'
                    THEN current_setting('app.tenant_id', true)::uuid END)
                WITH CHECK (tenant_id = CASE
                    WHEN current_setting('app.tenant_id', true) ~* '^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$'
                    THEN current_setting('app.tenant_id', true)::uuid END)
            $policy$, worker_table);
    END LOOP;
END $$;

GRANT SELECT, INSERT ON worker, worker_assignment, worker_credential, worker_entry, worker_entry_request
    TO "${app_runtime_role}";
GRANT UPDATE (status, decided_by, decided_at) ON worker TO "${app_runtime_role}";
GRANT UPDATE (valid_during, ended_by) ON worker_assignment TO "${app_runtime_role}";
GRANT UPDATE (passcode_hash, valid_until, rotated_at, issued_by) ON worker_credential TO "${app_runtime_role}";
GRANT UPDATE (exited_at, exit_recorded_by, expired_at) ON worker_entry TO "${app_runtime_role}";

-- A decision is made once; afterwards a worker can only be made inactive.
CREATE FUNCTION guard_worker_status() RETURNS trigger LANGUAGE plpgsql
SET search_path = pg_catalog, public AS $$
BEGIN
    IF NEW.status <> OLD.status AND NOT (
           (OLD.status = 'PENDING_APPROVAL' AND NEW.status IN ('ACTIVE', 'REJECTED'))
        OR (OLD.status = 'ACTIVE' AND NEW.status = 'INACTIVE')) THEN
        RAISE EXCEPTION 'worker cannot move from % to %', OLD.status, NEW.status USING ERRCODE = '23514';
    END IF;
    IF OLD.decided_at IS NOT NULL THEN
        NEW.decided_by := OLD.decided_by;
        NEW.decided_at := OLD.decided_at;
    END IF;
    RETURN NEW;
END $$;
CREATE TRIGGER worker_status BEFORE UPDATE ON worker FOR EACH ROW EXECUTE FUNCTION guard_worker_status();

-- An assignment is ended once, and ending can only shorten it.
CREATE FUNCTION guard_worker_assignment_end() RETURNS trigger LANGUAGE plpgsql
SET search_path = pg_catalog, public AS $$
BEGIN
    IF OLD.ended_by IS NOT NULL OR NEW.ended_by IS NULL
            OR lower(NEW.valid_during) <> lower(OLD.valid_during) OR NOT (NEW.valid_during <@ OLD.valid_during) THEN
        RAISE EXCEPTION 'a worker assignment can only be ended once' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END $$;
CREATE TRIGGER worker_assignment_end BEFORE UPDATE ON worker_assignment
    FOR EACH ROW EXECUTE FUNCTION guard_worker_assignment_end();

-- An entry is closed once, by a recorded exit or by expiry, and stays closed.
CREATE FUNCTION guard_worker_entry_exit() RETURNS trigger LANGUAGE plpgsql
SET search_path = pg_catalog, public AS $$
BEGIN
    IF OLD.exited_at IS NOT NULL OR OLD.expired_at IS NOT NULL THEN
        RAISE EXCEPTION 'a worker entry is closed once' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END $$;
CREATE TRIGGER worker_entry_exit BEFORE UPDATE ON worker_entry
    FOR EACH ROW EXECUTE FUNCTION guard_worker_entry_exit();
