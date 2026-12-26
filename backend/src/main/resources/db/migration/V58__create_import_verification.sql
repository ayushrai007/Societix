-- SOC-202: balance verification after a history import. Each run compares the source's totals with the
-- ledger, per mapped account, at the export's starting date, at every period end inside the import and at
-- the last imported date. A run stores one line per account and checkpoint, and keeps every line whatever
-- its status: a discrepancy is never dropped. A run with any line that is not MATCHED is MISMATCHED, and it
-- becomes ACCEPTED only when a treasurer records a reason; that acceptance is audited.
-- Needs V52 (SOC-200 part 2, import_job). Merges after V57 (SOC-168).

CREATE TABLE import_verification_run (
    id UUID PRIMARY KEY,
    tenant_id UUID NOT NULL REFERENCES society(id),
    job_id UUID NOT NULL,
    -- 1, 2, 3 ... per job. Only the latest run of a job can be accepted.
    run_number INTEGER NOT NULL CHECK (run_number > 0),
    status TEXT NOT NULL CHECK (status IN ('VERIFIED', 'MISMATCHED', 'ACCEPTED')),
    version BIGINT NOT NULL DEFAULT 0 CHECK (version >= 0),
    -- The file the run read again; always the job's own file.
    file_sha256 TEXT NOT NULL CHECK (file_sha256 ~ '^[0-9a-f]{64}$'),
    opening_date DATE,
    last_date DATE,
    -- The society-local date of the run.
    run_on DATE NOT NULL,
    line_count INTEGER NOT NULL CHECK (line_count >= 0),
    matched_count INTEGER NOT NULL CHECK (matched_count >= 0),
    mismatched_count INTEGER NOT NULL CHECK (mismatched_count >= 0),
    unverifiable_count INTEGER NOT NULL CHECK (unverifiable_count >= 0),
    created_by UUID NOT NULL REFERENCES identity_account(id),
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    accepted_by UUID REFERENCES identity_account(id),
    accepted_at TIMESTAMPTZ,
    acceptance_reason TEXT CHECK (acceptance_reason IS NULL
        OR (length(btrim(acceptance_reason)) BETWEEN 1 AND 1000)),
    -- Set by the guard trigger; lines may be written only in the run's own transaction.
    created_in_xact XID8,
    UNIQUE (tenant_id, id),
    UNIQUE (tenant_id, job_id, run_number),
    FOREIGN KEY (tenant_id, job_id) REFERENCES import_job(tenant_id, id),
    CHECK (line_count = matched_count + mismatched_count + unverifiable_count),
    CHECK ((opening_date IS NULL) = (last_date IS NULL)),
    CHECK (last_date IS NULL OR last_date >= opening_date),
    -- VERIFIED only with every line matched; a run with a mismatched or unverifiable line is never VERIFIED.
    CHECK ((status = 'VERIFIED') = (mismatched_count = 0 AND unverifiable_count = 0)),
    CHECK ((status = 'ACCEPTED') = (accepted_by IS NOT NULL AND accepted_at IS NOT NULL
        AND acceptance_reason IS NOT NULL))
);
CREATE INDEX ix_import_verification_run_job ON import_verification_run(tenant_id, job_id, run_number);

CREATE TRIGGER import_verification_run_version BEFORE UPDATE ON import_verification_run
    FOR EACH ROW EXECUTE FUNCTION bump_row_version();

-- One line per account (or unmapped source ledger) and checkpoint. Amounts are paise, debit positive.
-- Source and ledger columns are NULL where that side cannot be read (UNVERIFIABLE).
CREATE TABLE import_verification_line (
    tenant_id UUID NOT NULL REFERENCES society(id),
    run_id UUID NOT NULL,
    position INTEGER NOT NULL CHECK (position >= 0),
    checkpoint TEXT NOT NULL CHECK (checkpoint IN ('OPENING', 'PERIOD_END', 'LAST_DATE', 'STATED_CLOSING')),
    from_date DATE,
    as_of_date DATE NOT NULL,
    account_code TEXT,
    source_ledger TEXT,
    source_debit_minor BIGINT,
    source_credit_minor BIGINT,
    source_balance_minor BIGINT,
    ledger_debit_minor BIGINT,
    ledger_credit_minor BIGINT,
    ledger_balance_minor BIGINT,
    -- The ledger balance at as_of_date from entries this import did not post (pre-existing or later work).
    other_balance_minor BIGINT,
    difference_minor BIGINT,
    status TEXT NOT NULL CHECK (status IN ('MATCHED', 'MISMATCHED', 'UNVERIFIABLE')),
    reason TEXT CHECK (reason IN ('AMOUNTS_DIFFER', 'OTHER_LEDGER_ENTRIES', 'NOT_IN_SOURCE',
        'ACCOUNT_NOT_IN_LEDGER', 'UNMAPPED_SOURCE_LEDGER', 'STATED_CLOSING_INCOMPLETE')),
    PRIMARY KEY (tenant_id, run_id, position),
    FOREIGN KEY (tenant_id, run_id) REFERENCES import_verification_run(tenant_id, id),
    CHECK (account_code IS NOT NULL OR source_ledger IS NOT NULL),
    CHECK (from_date IS NULL OR from_date <= as_of_date),
    CHECK ((status = 'MATCHED') = (reason IS NULL)),
    CHECK (status <> 'MATCHED' OR difference_minor = 0),
    CHECK (status <> 'MISMATCHED' OR difference_minor IS NOT NULL),
    CHECK (status <> 'UNVERIFIABLE' OR difference_minor IS NULL),
    CHECK (difference_minor IS NULL OR difference_minor = ledger_balance_minor - source_balance_minor)
);

-- A run is written once with its lines. Afterwards only the latest run of its job may move from
-- MISMATCHED to ACCEPTED, once, with who accepted it, when and why. Nothing is ever deleted.
CREATE FUNCTION guard_import_verification_run() RETURNS trigger
LANGUAGE plpgsql SET search_path = public, pg_temp AS $$
BEGIN
    IF TG_OP = 'INSERT' THEN
        IF NEW.status = 'ACCEPTED' THEN
            RAISE EXCEPTION 'a verification run is accepted only after it is recorded' USING ERRCODE = '23514';
        END IF;
        NEW.created_in_xact := pg_current_xact_id();
        RETURN NEW;
    END IF;
    IF TG_OP = 'DELETE' THEN
        RAISE EXCEPTION 'a verification run is never deleted' USING ERRCODE = '23514';
    END IF;
    IF OLD.status <> 'MISMATCHED' OR NEW.status <> 'ACCEPTED' THEN
        RAISE EXCEPTION 'only a mismatched verification run can be accepted, once' USING ERRCODE = '23514';
    END IF;
    IF (NEW.id, NEW.tenant_id, NEW.job_id, NEW.run_number, NEW.file_sha256, NEW.opening_date, NEW.last_date,
            NEW.run_on, NEW.line_count, NEW.matched_count, NEW.mismatched_count, NEW.unverifiable_count,
            NEW.created_by, NEW.created_at, NEW.created_in_xact)
       IS DISTINCT FROM
       (OLD.id, OLD.tenant_id, OLD.job_id, OLD.run_number, OLD.file_sha256, OLD.opening_date, OLD.last_date,
            OLD.run_on, OLD.line_count, OLD.matched_count, OLD.mismatched_count, OLD.unverifiable_count,
            OLD.created_by, OLD.created_at, OLD.created_in_xact) THEN
        RAISE EXCEPTION 'a verification run''s results cannot change' USING ERRCODE = '23514';
    END IF;
    IF EXISTS (SELECT 1 FROM import_verification_run later
               WHERE later.tenant_id = OLD.tenant_id AND later.job_id = OLD.job_id
                 AND later.run_number > OLD.run_number) THEN
        RAISE EXCEPTION 'only the latest verification run of an import can be accepted' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END $$;
CREATE TRIGGER import_verification_run_guard BEFORE INSERT OR UPDATE OR DELETE ON import_verification_run
    FOR EACH ROW EXECUTE FUNCTION guard_import_verification_run();
CREATE FUNCTION reject_import_verification_truncate() RETURNS trigger
LANGUAGE plpgsql SET search_path = pg_catalog AS $$
BEGIN
    RAISE EXCEPTION 'verification results are never deleted' USING ERRCODE = '23514';
END $$;
CREATE TRIGGER import_verification_run_no_truncate BEFORE TRUNCATE ON import_verification_run
    FOR EACH STATEMENT EXECUTE FUNCTION reject_import_verification_truncate();

-- Lines are written with their run, in the same transaction, and never change afterwards.
CREATE FUNCTION guard_import_verification_line() RETURNS trigger
LANGUAGE plpgsql SET search_path = public, pg_temp AS $$
BEGIN
    IF TG_OP <> 'INSERT' THEN
        RAISE EXCEPTION 'verification lines never change and are never deleted' USING ERRCODE = '23514';
    END IF;
    IF NOT EXISTS (SELECT 1 FROM import_verification_run
                   WHERE tenant_id = NEW.tenant_id AND id = NEW.run_id
                     AND created_in_xact = pg_current_xact_id()) THEN
        RAISE EXCEPTION 'verification lines are written only with their run' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END $$;
CREATE TRIGGER import_verification_line_guard BEFORE INSERT OR UPDATE OR DELETE ON import_verification_line
    FOR EACH ROW EXECUTE FUNCTION guard_import_verification_line();
CREATE TRIGGER import_verification_line_no_truncate BEFORE TRUNCATE ON import_verification_line
    FOR EACH STATEMENT EXECUTE FUNCTION reject_import_verification_truncate();

-- At commit, a run's counts must equal its lines, so a summary can never hide a line.
CREATE FUNCTION check_import_verification_counts() RETURNS trigger
LANGUAGE plpgsql SET search_path = public, pg_temp AS $$
DECLARE
    run import_verification_run%ROWTYPE;
    matched INTEGER;
    mismatched INTEGER;
    unverifiable INTEGER;
BEGIN
    SELECT * INTO STRICT run FROM import_verification_run WHERE tenant_id = NEW.tenant_id AND id = NEW.id;
    SELECT count(*) FILTER (WHERE status = 'MATCHED'), count(*) FILTER (WHERE status = 'MISMATCHED'),
           count(*) FILTER (WHERE status = 'UNVERIFIABLE')
      INTO matched, mismatched, unverifiable
      FROM import_verification_line WHERE tenant_id = NEW.tenant_id AND run_id = NEW.id;
    IF (matched, mismatched, unverifiable) IS DISTINCT FROM
            (run.matched_count, run.mismatched_count, run.unverifiable_count) THEN
        RAISE EXCEPTION 'a verification run''s counts must equal its lines' USING ERRCODE = '23514';
    END IF;
    RETURN NULL;
END $$;
CREATE CONSTRAINT TRIGGER import_verification_run_counts AFTER INSERT ON import_verification_run
    DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION check_import_verification_counts();

-- Every run and every acceptance goes to the audit chain; the existing allowlist is kept.
DO $$
DECLARE current_check TEXT;
BEGIN
    SELECT pg_get_expr(conbin, conrelid) INTO STRICT current_check FROM pg_constraint
    WHERE conrelid = 'public.audit_log'::regclass AND conname = 'audit_log_action_check';
    ALTER TABLE audit_log DROP CONSTRAINT audit_log_action_check;
    EXECUTE format('ALTER TABLE audit_log ADD CONSTRAINT audit_log_action_check CHECK ((%s) OR action IN (%L, %L))',
        current_check, 'IMPORT_VERIFICATION_RECORDED', 'IMPORT_MISMATCH_ACCEPTED');
END $$;

CREATE FUNCTION audit_import_verification_run() RETURNS trigger
LANGUAGE plpgsql SET search_path = pg_catalog, public AS $$
BEGIN
    IF TG_OP = 'INSERT' THEN
        INSERT INTO public.audit_log (tenant_id, action, operation_id, resource_type, resource_id)
        VALUES (NEW.tenant_id, 'IMPORT_VERIFICATION_RECORDED', NEW.id, 'import_verification_run', NEW.id);
    ELSIF NEW.status = 'ACCEPTED' AND OLD.status <> 'ACCEPTED' THEN
        INSERT INTO public.audit_log (tenant_id, action, operation_id, resource_type, resource_id)
        VALUES (NEW.tenant_id, 'IMPORT_MISMATCH_ACCEPTED', NEW.id, 'import_verification_run', NEW.id);
    END IF;
    RETURN NEW;
END $$;
CREATE TRIGGER import_verification_run_audit AFTER INSERT OR UPDATE ON import_verification_run
    FOR EACH ROW EXECUTE FUNCTION audit_import_verification_run();

-- Apply SOC-10's fail-closed UUID policy to every new tenant table. USING also supplies WITH CHECK.
DO $$
DECLARE table_name TEXT;
BEGIN
    FOREACH table_name IN ARRAY ARRAY['import_verification_run', 'import_verification_line'] LOOP
        EXECUTE format('ALTER TABLE %I ENABLE ROW LEVEL SECURITY', table_name);
        EXECUTE format('ALTER TABLE %I FORCE ROW LEVEL SECURITY', table_name);
        EXECUTE format($policy$CREATE POLICY tenant_isolation ON %I USING (
            tenant_id = CASE
                WHEN current_setting('app.tenant_id', true) ~* '^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$'
                THEN current_setting('app.tenant_id', true)::uuid ELSE NULL::uuid END)$policy$, table_name);
    END LOOP;
END $$;

-- No DELETE, and no UPDATE on lines. A run may change only to record its acceptance.
GRANT SELECT, INSERT ON import_verification_run, import_verification_line TO "${app_runtime_role}";
GRANT UPDATE (status, version, accepted_by, accepted_at, acceptance_reason)
    ON import_verification_run TO "${app_runtime_role}";
