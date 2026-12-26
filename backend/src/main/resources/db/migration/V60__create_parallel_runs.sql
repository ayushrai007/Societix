-- SOC-203: the parallel run before switching over from the old accounting system. Full history is imported
-- up to the cut-over date (the last imported date); from the day after it the society keeps both systems
-- running, and the treasurer uploads the old system's figures for comparison. Those figures are compared,
-- never posted. Each comparison stores one line per account (and per unmapped old-system ledger) with the
-- old system's opening, debits, credits and closing against Societix's, the differences and a status, and
-- keeps every line whatever its status, and a digest of the ledger totals it compared. The run can switch
-- over only when its latest comparison is CLEAN (every line matched) and runs through exactly the run's end
-- date; the service also checks, at the switch-over, that the ledger totals still have the stored digest.
-- Switching over records the date and changes nothing else.
-- Needs V52 (import_job). Merges after V59 (SOC-200 part 3).

CREATE TABLE parallel_run (
    id UUID PRIMARY KEY,
    tenant_id UUID NOT NULL REFERENCES society(id),
    -- The committed import whose last imported date is the cut-over date; its ledger mapping is used.
    import_job_id UUID NOT NULL,
    status TEXT NOT NULL CHECK (status IN ('RUNNING', 'SWITCHED_OVER')),
    version BIGINT NOT NULL DEFAULT 0 CHECK (version >= 0),
    cutover_date DATE NOT NULL,
    -- The first compared day, the day after the cut-over date, and the last day of the run (inclusive).
    starts_on DATE NOT NULL,
    ends_on DATE NOT NULL,
    started_by UUID NOT NULL REFERENCES identity_account(id),
    started_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    -- The society-local date of the switch-over.
    switched_over_on DATE,
    switched_over_by UUID REFERENCES identity_account(id),
    switched_over_at TIMESTAMPTZ,
    UNIQUE (tenant_id, id),
    FOREIGN KEY (tenant_id, import_job_id) REFERENCES import_job(tenant_id, id),
    CHECK (starts_on = cutover_date + 1),
    CHECK (ends_on >= starts_on),
    CHECK ((status = 'SWITCHED_OVER') = (switched_over_on IS NOT NULL AND switched_over_by IS NOT NULL
        AND switched_over_at IS NOT NULL)),
    CHECK ((switched_over_on IS NULL) = (switched_over_by IS NULL)),
    CHECK ((switched_over_on IS NULL) = (switched_over_at IS NULL))
);
-- One running run per society, and a society switches over once.
CREATE UNIQUE INDEX ux_parallel_run_running ON parallel_run(tenant_id) WHERE status = 'RUNNING';
CREATE UNIQUE INDEX ux_parallel_run_switched_over ON parallel_run(tenant_id) WHERE status = 'SWITCHED_OVER';

CREATE TRIGGER parallel_run_version BEFORE UPDATE ON parallel_run
    FOR EACH ROW EXECUTE FUNCTION bump_row_version();

CREATE TABLE parallel_comparison (
    id UUID PRIMARY KEY,
    tenant_id UUID NOT NULL REFERENCES society(id),
    run_id UUID NOT NULL,
    -- 1, 2, 3 ... per run. The latest comparison decides whether the run may switch over.
    comparison_number INTEGER NOT NULL CHECK (comparison_number > 0),
    source_kind TEXT NOT NULL CHECK (source_kind IN ('TALLY_XML', 'LEDGER_SHEET', 'TRIAL_BALANCE')),
    status TEXT NOT NULL CHECK (status IN ('CLEAN', 'DIFFERENCES')),
    file_sha256 TEXT NOT NULL CHECK (file_sha256 ~ '^[0-9a-f]{64}$'),
    file_size_bytes BIGINT NOT NULL CHECK (file_size_bytes >= 0),
    from_date DATE NOT NULL,
    through_date DATE NOT NULL,
    -- Old-system entries in the file dated inside the compared range, and after it (not compared yet).
    -- NULL for a trial balance, which has no entries.
    range_entry_count INTEGER CHECK (range_entry_count >= 0),
    later_entry_count INTEGER CHECK (later_entry_count >= 0),
    -- The society-local date of the comparison.
    compared_on DATE NOT NULL,
    line_count INTEGER NOT NULL CHECK (line_count >= 0),
    matched_count INTEGER NOT NULL CHECK (matched_count >= 0),
    mismatched_count INTEGER NOT NULL CHECK (mismatched_count >= 0),
    unverifiable_count INTEGER NOT NULL CHECK (unverifiable_count >= 0),
    -- SHA-256 of the Societix side as compared: per account, the totals before from_date and per date
    -- through through_date. The switch-over reads the ledger again and is refused when it differs.
    ledger_digest TEXT NOT NULL CHECK (ledger_digest ~ '^[0-9a-f]{64}$'),
    created_by UUID NOT NULL REFERENCES identity_account(id),
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    -- Set by the guard trigger; lines may be written only in the comparison's own transaction.
    created_in_xact XID8,
    UNIQUE (tenant_id, id),
    UNIQUE (tenant_id, run_id, comparison_number),
    FOREIGN KEY (tenant_id, run_id) REFERENCES parallel_run(tenant_id, id),
    CHECK (through_date >= from_date),
    CHECK ((source_kind = 'TRIAL_BALANCE') = (range_entry_count IS NULL)),
    CHECK ((range_entry_count IS NULL) = (later_entry_count IS NULL)),
    CHECK (line_count = matched_count + mismatched_count + unverifiable_count),
    -- CLEAN only with every line matched; a difference of any kind is never CLEAN.
    CHECK ((status = 'CLEAN') = (mismatched_count = 0 AND unverifiable_count = 0))
);
CREATE INDEX ix_parallel_comparison_run ON parallel_comparison(tenant_id, run_id, comparison_number);

-- One line per account (or unmapped old-system ledger). Amounts are paise, debit positive; a difference is
-- Societix less the old system. A side is NULL where it cannot be read (UNVERIFIABLE). scope ACCOUNT is the
-- per-account general ledger; per-member statements of account (scope MEMBER) wait for member billing
-- (SOC-101) and widen this check when they are built.
CREATE TABLE parallel_comparison_line (
    tenant_id UUID NOT NULL REFERENCES society(id),
    comparison_id UUID NOT NULL,
    position INTEGER NOT NULL CHECK (position >= 0),
    scope TEXT NOT NULL CHECK (scope IN ('ACCOUNT')),
    account_code TEXT,
    source_ledger TEXT,
    source_opening_minor BIGINT,
    source_debit_minor BIGINT,
    source_credit_minor BIGINT,
    source_closing_minor BIGINT,
    societix_opening_minor BIGINT,
    societix_debit_minor BIGINT,
    societix_credit_minor BIGINT,
    societix_closing_minor BIGINT,
    opening_difference_minor BIGINT,
    debit_difference_minor BIGINT,
    credit_difference_minor BIGINT,
    closing_difference_minor BIGINT,
    status TEXT NOT NULL CHECK (status IN ('MATCHED', 'MISMATCHED', 'UNVERIFIABLE')),
    reason TEXT CHECK (reason IN ('AMOUNTS_DIFFER', 'NOT_IN_SOURCE', 'ACCOUNT_NOT_IN_LEDGER',
        'UNMAPPED_SOURCE_LEDGER')),
    PRIMARY KEY (tenant_id, comparison_id, position),
    FOREIGN KEY (tenant_id, comparison_id) REFERENCES parallel_comparison(tenant_id, id),
    CHECK (account_code IS NOT NULL OR source_ledger IS NOT NULL),
    CHECK ((status = 'MATCHED') = (reason IS NULL)),
    CHECK ((status = 'UNVERIFIABLE') = (opening_difference_minor IS NULL)),
    CHECK ((opening_difference_minor IS NULL) = (debit_difference_minor IS NULL)
        AND (opening_difference_minor IS NULL) = (credit_difference_minor IS NULL)
        AND (opening_difference_minor IS NULL) = (closing_difference_minor IS NULL)),
    CHECK (opening_difference_minor IS NULL OR (
        opening_difference_minor = societix_opening_minor - source_opening_minor
        AND debit_difference_minor = societix_debit_minor - source_debit_minor
        AND credit_difference_minor = societix_credit_minor - source_credit_minor
        AND closing_difference_minor = societix_closing_minor - source_closing_minor)),
    CHECK (status <> 'MATCHED' OR (opening_difference_minor = 0 AND debit_difference_minor = 0
        AND credit_difference_minor = 0 AND closing_difference_minor = 0)),
    CHECK (status <> 'MISMATCHED' OR (opening_difference_minor, debit_difference_minor, credit_difference_minor,
        closing_difference_minor) IS DISTINCT FROM (0::BIGINT, 0::BIGINT, 0::BIGINT, 0::BIGINT))
);

-- A run is started RUNNING. While RUNNING only its end date may change, or it switches over once, and only
-- when its latest comparison is CLEAN and runs through exactly the end date: a clean comparison through a
-- later date does not cover a shortened run, since differences can cancel out over the longer range. After
-- the switch-over nothing changes.
-- Nothing is ever deleted.
CREATE FUNCTION guard_parallel_run() RETURNS trigger
LANGUAGE plpgsql SET search_path = public, pg_temp AS $$
DECLARE latest parallel_comparison%ROWTYPE;
BEGIN
    IF TG_OP = 'INSERT' THEN
        IF NEW.status <> 'RUNNING' THEN
            RAISE EXCEPTION 'a parallel run starts RUNNING' USING ERRCODE = '23514';
        END IF;
        IF EXISTS (SELECT 1 FROM parallel_run WHERE tenant_id = NEW.tenant_id AND status = 'SWITCHED_OVER') THEN
            RAISE EXCEPTION 'the society has already switched over' USING ERRCODE = '23514';
        END IF;
        RETURN NEW;
    END IF;
    IF TG_OP = 'DELETE' THEN
        RAISE EXCEPTION 'a parallel run is never deleted' USING ERRCODE = '23514';
    END IF;
    IF OLD.status <> 'RUNNING' THEN
        RAISE EXCEPTION 'a parallel run that has switched over cannot change' USING ERRCODE = '23514';
    END IF;
    IF (NEW.id, NEW.tenant_id, NEW.import_job_id, NEW.cutover_date, NEW.starts_on, NEW.started_by, NEW.started_at)
       IS DISTINCT FROM
       (OLD.id, OLD.tenant_id, OLD.import_job_id, OLD.cutover_date, OLD.starts_on, OLD.started_by, OLD.started_at)
    THEN
        RAISE EXCEPTION 'a parallel run''s cut-over date and start cannot change' USING ERRCODE = '23514';
    END IF;
    IF NEW.status = 'SWITCHED_OVER' THEN
        IF NEW.ends_on IS DISTINCT FROM OLD.ends_on THEN
            RAISE EXCEPTION 'the end date cannot change in the switch-over' USING ERRCODE = '23514';
        END IF;
        SELECT * INTO latest FROM parallel_comparison
        WHERE tenant_id = OLD.tenant_id AND run_id = OLD.id ORDER BY comparison_number DESC LIMIT 1;
        IF NOT FOUND OR latest.status <> 'CLEAN' OR latest.through_date <> OLD.ends_on THEN
            RAISE EXCEPTION 'a parallel run switches over only after a clean comparison of its whole period'
                USING ERRCODE = '23514';
        END IF;
    END IF;
    RETURN NEW;
END $$;
CREATE TRIGGER parallel_run_guard BEFORE INSERT OR UPDATE OR DELETE ON parallel_run
    FOR EACH ROW EXECUTE FUNCTION guard_parallel_run();
CREATE FUNCTION reject_parallel_run_truncate() RETURNS trigger
LANGUAGE plpgsql SET search_path = pg_catalog AS $$
BEGIN
    RAISE EXCEPTION 'parallel runs and their comparisons are never deleted' USING ERRCODE = '23514';
END $$;
CREATE TRIGGER parallel_run_no_truncate BEFORE TRUNCATE ON parallel_run
    FOR EACH STATEMENT EXECUTE FUNCTION reject_parallel_run_truncate();

-- A comparison is written once, while its run is RUNNING, and never changes.
CREATE FUNCTION guard_parallel_comparison() RETURNS trigger
LANGUAGE plpgsql SET search_path = public, pg_temp AS $$
BEGIN
    IF TG_OP <> 'INSERT' THEN
        RAISE EXCEPTION 'a parallel comparison never changes and is never deleted' USING ERRCODE = '23514';
    END IF;
    IF NOT EXISTS (SELECT 1 FROM parallel_run
                   WHERE tenant_id = NEW.tenant_id AND id = NEW.run_id AND status = 'RUNNING') THEN
        RAISE EXCEPTION 'only a running parallel run takes comparisons' USING ERRCODE = '23514';
    END IF;
    NEW.created_in_xact := pg_current_xact_id();
    RETURN NEW;
END $$;
CREATE TRIGGER parallel_comparison_guard BEFORE INSERT OR UPDATE OR DELETE ON parallel_comparison
    FOR EACH ROW EXECUTE FUNCTION guard_parallel_comparison();
CREATE TRIGGER parallel_comparison_no_truncate BEFORE TRUNCATE ON parallel_comparison
    FOR EACH STATEMENT EXECUTE FUNCTION reject_parallel_run_truncate();

-- Lines are written with their comparison, in the same transaction, and never change afterwards.
CREATE FUNCTION guard_parallel_comparison_line() RETURNS trigger
LANGUAGE plpgsql SET search_path = public, pg_temp AS $$
BEGIN
    IF TG_OP <> 'INSERT' THEN
        RAISE EXCEPTION 'comparison lines never change and are never deleted' USING ERRCODE = '23514';
    END IF;
    IF NOT EXISTS (SELECT 1 FROM parallel_comparison
                   WHERE tenant_id = NEW.tenant_id AND id = NEW.comparison_id
                     AND created_in_xact = pg_current_xact_id()) THEN
        RAISE EXCEPTION 'comparison lines are written only with their comparison' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END $$;
CREATE TRIGGER parallel_comparison_line_guard BEFORE INSERT OR UPDATE OR DELETE ON parallel_comparison_line
    FOR EACH ROW EXECUTE FUNCTION guard_parallel_comparison_line();
CREATE TRIGGER parallel_comparison_line_no_truncate BEFORE TRUNCATE ON parallel_comparison_line
    FOR EACH STATEMENT EXECUTE FUNCTION reject_parallel_run_truncate();

-- At commit, a comparison's counts must equal its lines, so a summary can never hide a line.
CREATE FUNCTION check_parallel_comparison_counts() RETURNS trigger
LANGUAGE plpgsql SET search_path = public, pg_temp AS $$
DECLARE
    comparison parallel_comparison%ROWTYPE;
    matched INTEGER;
    mismatched INTEGER;
    unverifiable INTEGER;
BEGIN
    SELECT * INTO STRICT comparison FROM parallel_comparison WHERE tenant_id = NEW.tenant_id AND id = NEW.id;
    SELECT count(*) FILTER (WHERE status = 'MATCHED'), count(*) FILTER (WHERE status = 'MISMATCHED'),
           count(*) FILTER (WHERE status = 'UNVERIFIABLE')
      INTO matched, mismatched, unverifiable
      FROM parallel_comparison_line WHERE tenant_id = NEW.tenant_id AND comparison_id = NEW.id;
    IF (matched, mismatched, unverifiable) IS DISTINCT FROM
            (comparison.matched_count, comparison.mismatched_count, comparison.unverifiable_count) THEN
        RAISE EXCEPTION 'a parallel comparison''s counts must equal its lines' USING ERRCODE = '23514';
    END IF;
    RETURN NULL;
END $$;
CREATE CONSTRAINT TRIGGER parallel_comparison_counts AFTER INSERT ON parallel_comparison
    DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION check_parallel_comparison_counts();

-- Every start, end-date change, comparison and switch-over goes to the audit chain; the existing allowlist
-- is kept.
DO $$
DECLARE current_check TEXT;
BEGIN
    SELECT pg_get_expr(conbin, conrelid) INTO STRICT current_check FROM pg_constraint
    WHERE conrelid = 'public.audit_log'::regclass AND conname = 'audit_log_action_check';
    ALTER TABLE audit_log DROP CONSTRAINT audit_log_action_check;
    EXECUTE format('ALTER TABLE audit_log ADD CONSTRAINT audit_log_action_check CHECK ((%s) OR action IN (%L, %L, %L, %L))',
        current_check, 'PARALLEL_RUN_STARTED', 'PARALLEL_RUN_END_DATE_CHANGED', 'PARALLEL_COMPARISON_RECORDED',
        'PARALLEL_RUN_SWITCHED_OVER');
END $$;

CREATE FUNCTION audit_parallel_run() RETURNS trigger
LANGUAGE plpgsql SET search_path = pg_catalog, public AS $$
BEGIN
    IF TG_OP = 'INSERT' THEN
        INSERT INTO public.audit_log (tenant_id, action, operation_id, resource_type, resource_id)
        VALUES (NEW.tenant_id, 'PARALLEL_RUN_STARTED', NEW.id, 'parallel_run', NEW.id);
    ELSIF NEW.status = 'SWITCHED_OVER' AND OLD.status <> 'SWITCHED_OVER' THEN
        INSERT INTO public.audit_log (tenant_id, action, operation_id, resource_type, resource_id)
        VALUES (NEW.tenant_id, 'PARALLEL_RUN_SWITCHED_OVER', NEW.id, 'parallel_run', NEW.id);
    ELSIF NEW.ends_on IS DISTINCT FROM OLD.ends_on THEN
        INSERT INTO public.audit_log (tenant_id, action, operation_id, resource_type, resource_id)
        VALUES (NEW.tenant_id, 'PARALLEL_RUN_END_DATE_CHANGED', NEW.id, 'parallel_run', NEW.id);
    END IF;
    RETURN NEW;
END $$;
CREATE TRIGGER parallel_run_audit AFTER INSERT OR UPDATE ON parallel_run
    FOR EACH ROW EXECUTE FUNCTION audit_parallel_run();

CREATE FUNCTION audit_parallel_comparison() RETURNS trigger
LANGUAGE plpgsql SET search_path = pg_catalog, public AS $$
BEGIN
    INSERT INTO public.audit_log (tenant_id, action, operation_id, resource_type, resource_id)
    VALUES (NEW.tenant_id, 'PARALLEL_COMPARISON_RECORDED', NEW.id, 'parallel_comparison', NEW.id);
    RETURN NEW;
END $$;
CREATE TRIGGER parallel_comparison_audit AFTER INSERT ON parallel_comparison
    FOR EACH ROW EXECUTE FUNCTION audit_parallel_comparison();

-- Apply SOC-10's fail-closed UUID policy to every new tenant table. USING also supplies WITH CHECK.
DO $$
DECLARE table_name TEXT;
BEGIN
    FOREACH table_name IN ARRAY ARRAY['parallel_run', 'parallel_comparison', 'parallel_comparison_line'] LOOP
        EXECUTE format('ALTER TABLE %I ENABLE ROW LEVEL SECURITY', table_name);
        EXECUTE format('ALTER TABLE %I FORCE ROW LEVEL SECURITY', table_name);
        EXECUTE format($policy$CREATE POLICY tenant_isolation ON %I USING (
            tenant_id = CASE
                WHEN current_setting('app.tenant_id', true) ~* '^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$'
                THEN current_setting('app.tenant_id', true)::uuid ELSE NULL::uuid END)$policy$, table_name);
    END LOOP;
END $$;

-- No DELETE anywhere, and no UPDATE on comparisons or lines. A run may change only its end date or switch over.
GRANT SELECT, INSERT ON parallel_run, parallel_comparison, parallel_comparison_line TO "${app_runtime_role}";
GRANT UPDATE (status, version, ends_on, switched_over_on, switched_over_by, switched_over_at)
    ON parallel_run TO "${app_runtime_role}";
