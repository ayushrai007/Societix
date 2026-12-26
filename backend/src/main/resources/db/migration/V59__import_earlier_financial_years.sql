-- SOC-200 part 3: earlier financial years through the history import (rules decided 2026-12-26).
--
-- * The commit creates the society's earlier periods, from 1 April of the year that holds the export's
--   first date to the day before its earliest period, in the society's own mode. Manual-mode years take
--   the ranges listed with the upload (import_manual_period). The periods it created are recorded in
--   import_created_period, and the usual PERIOD_CREATED events are written by the application.
-- * A later file of a multi-file history does not post its opening balances; they are compared with the
--   ledger. import_job records how the commit treated them and on which date. The source ledger that
--   carries the earlier years' surplus (Tally's Profit & Loss A/c) is marked in import_ledger_mapping.
-- * Year-end closing entries and cancelled vouchers are listed in import_skipped_voucher, never posted.
-- * Every commit is in the audit chain (IMPORT_COMMITTED); the existing allowlist is kept.

ALTER TABLE import_job
    ADD COLUMN closing_voucher_count INTEGER NOT NULL DEFAULT 0 CHECK (closing_voucher_count >= 0),
    -- Set by the commit: POSTED (the opening journal was posted, or was already in the ledger), COMPARED
    -- (a later file: compared with the ledger, not posted) or NONE (no opening balances to treat).
    ADD COLUMN opening_treatment TEXT CHECK (opening_treatment IN ('POSTED', 'COMPARED', 'NONE')),
    ADD COLUMN opening_date DATE,
    ADD COLUMN created_period_count INTEGER CHECK (created_period_count >= 0),
    -- Jobs committed before V59 (none outside development: #85 was not merged) keep these NULL.
    ADD CONSTRAINT import_job_commit_outcome CHECK (
        (opening_treatment IS NULL) = (created_period_count IS NULL)
        AND (opening_treatment IS NULL OR status = 'COMMITTED')
        AND (opening_date IS NULL OR opening_treatment IS NOT NULL)
        AND (opening_treatment IS NULL OR opening_treatment = 'NONE' OR opening_date IS NOT NULL));

-- Set when the job is created, from the reader: the ledger that carries the accumulated surplus or deficit.
-- A later file's earlier years' net surplus is compared with its opening balance (decided 2026-12-26).
ALTER TABLE import_ledger_mapping ADD COLUMN profit_and_loss BOOLEAN NOT NULL DEFAULT FALSE;

-- The commit's outcome is written once, with the move to COMMITTED, and never changes afterwards.
CREATE FUNCTION guard_import_job_commit_outcome() RETURNS trigger
LANGUAGE plpgsql SET search_path = pg_catalog, public AS $$
BEGIN
    IF (NEW.opening_treatment, NEW.opening_date, NEW.created_period_count, NEW.closing_voucher_count)
            IS DISTINCT FROM
       (OLD.opening_treatment, OLD.opening_date, OLD.created_period_count, OLD.closing_voucher_count)
       AND NOT (OLD.status = 'PREVIEWED' AND NEW.status = 'COMMITTED'
                AND OLD.opening_treatment IS NULL
                AND NEW.closing_voucher_count = OLD.closing_voucher_count) THEN
        RAISE EXCEPTION 'an import''s commit outcome is written once, when it is committed' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END $$;
CREATE TRIGGER import_job_commit_outcome_guard BEFORE UPDATE ON import_job
    FOR EACH ROW EXECUTE FUNCTION guard_import_job_commit_outcome();

-- Ranges for the earlier years the society keeps in MANUAL mode, listed with the upload, in date order.
-- Whether they cover those years without a gap is checked against the periods at preview and commit.
CREATE TABLE import_manual_period (
    tenant_id UUID NOT NULL REFERENCES society(id),
    job_id UUID NOT NULL,
    position INTEGER NOT NULL CHECK (position >= 0),
    starts_on DATE NOT NULL,
    ends_on DATE NOT NULL,
    PRIMARY KEY (tenant_id, job_id, position),
    UNIQUE (tenant_id, job_id, starts_on),
    FOREIGN KEY (tenant_id, job_id) REFERENCES import_job(tenant_id, id),
    CHECK (ends_on >= starts_on),
    CHECK (accounting_financial_year_start(ends_on) = accounting_financial_year_start(starts_on))
);

-- Vouchers read but never posted: year-end closing entries and cancelled vouchers. No narration or
-- amounts, which may hold residents' personal data; the reader keeps those as source data later (SOC-52).
CREATE TABLE import_skipped_voucher (
    tenant_id UUID NOT NULL REFERENCES society(id),
    job_id UUID NOT NULL,
    position INTEGER NOT NULL CHECK (position >= 0),
    reason TEXT NOT NULL CHECK (reason IN ('YEAR_END_CLOSING', 'CANCELLED')),
    source_key TEXT NOT NULL,
    voucher_type TEXT,
    voucher_number TEXT,
    voucher_date DATE NOT NULL,
    PRIMARY KEY (tenant_id, job_id, position),
    FOREIGN KEY (tenant_id, job_id) REFERENCES import_job(tenant_id, id)
);

-- The earlier periods a commit created, written in the commit's own transaction.
CREATE TABLE import_created_period (
    tenant_id UUID NOT NULL REFERENCES society(id),
    job_id UUID NOT NULL,
    period_id BIGINT NOT NULL,
    starts_on DATE NOT NULL,
    ends_on DATE NOT NULL,
    -- The society's mode for the period's financial year.
    mode TEXT NOT NULL CHECK (mode IN ('MONTHLY', 'ANNUAL', 'MANUAL')),
    PRIMARY KEY (tenant_id, job_id, period_id),
    UNIQUE (tenant_id, period_id),
    FOREIGN KEY (tenant_id, job_id) REFERENCES import_job(tenant_id, id),
    FOREIGN KEY (tenant_id, period_id) REFERENCES accounting_period(tenant_id, id),
    CHECK (ends_on >= starts_on)
);

CREATE FUNCTION reject_import_record_change() RETURNS trigger
LANGUAGE plpgsql SET search_path = pg_catalog, public AS $$
BEGIN
    RAISE EXCEPTION '% is insert-only', TG_TABLE_NAME USING ERRCODE = '23514';
END $$;
CREATE TRIGGER import_manual_period_immutable BEFORE UPDATE OR DELETE OR TRUNCATE ON import_manual_period
    FOR EACH STATEMENT EXECUTE FUNCTION reject_import_record_change();
CREATE TRIGGER import_skipped_voucher_immutable BEFORE UPDATE OR DELETE OR TRUNCATE ON import_skipped_voucher
    FOR EACH STATEMENT EXECUTE FUNCTION reject_import_record_change();
CREATE TRIGGER import_created_period_immutable BEFORE UPDATE OR DELETE OR TRUNCATE ON import_created_period
    FOR EACH STATEMENT EXECUTE FUNCTION reject_import_record_change();

-- Only a commit in progress records periods: the job is still PREVIEWED (its commit holds the row lock and
-- marks it COMMITTED in the same transaction), and the period exists with the recorded dates.
CREATE FUNCTION guard_import_created_period() RETURNS trigger
LANGUAGE plpgsql SET search_path = pg_catalog, public AS $$
BEGIN
    IF NOT EXISTS (SELECT 1 FROM public.import_job
                   WHERE tenant_id = NEW.tenant_id AND id = NEW.job_id AND status = 'PREVIEWED')
       OR NOT EXISTS (SELECT 1 FROM public.accounting_period
                      WHERE tenant_id = NEW.tenant_id AND id = NEW.period_id
                        AND starts_on = NEW.starts_on AND ends_on = NEW.ends_on) THEN
        RAISE EXCEPTION 'an import records only the periods its own commit created' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END $$;
CREATE TRIGGER import_created_period_guard BEFORE INSERT ON import_created_period
    FOR EACH ROW EXECUTE FUNCTION guard_import_created_period();

-- Every commit goes to the audit chain; the existing allowlist is kept.
DO $$
DECLARE current_check TEXT;
BEGIN
    SELECT pg_get_expr(conbin, conrelid) INTO STRICT current_check FROM pg_constraint
    WHERE conrelid = 'public.audit_log'::regclass AND conname = 'audit_log_action_check';
    ALTER TABLE audit_log DROP CONSTRAINT audit_log_action_check;
    EXECUTE format('ALTER TABLE audit_log ADD CONSTRAINT audit_log_action_check CHECK ((%s) OR action IN (%L))',
        current_check, 'IMPORT_COMMITTED');
END $$;

CREATE FUNCTION audit_import_job_commit() RETURNS trigger
LANGUAGE plpgsql SET search_path = pg_catalog, public AS $$
BEGIN
    IF NEW.status = 'COMMITTED' AND OLD.status <> 'COMMITTED' THEN
        INSERT INTO public.audit_log (tenant_id, action, operation_id, resource_type, resource_id)
        VALUES (NEW.tenant_id, 'IMPORT_COMMITTED', NEW.id, 'import_job', NEW.id);
    END IF;
    RETURN NEW;
END $$;
CREATE TRIGGER import_job_commit_audit AFTER UPDATE ON import_job
    FOR EACH ROW EXECUTE FUNCTION audit_import_job_commit();

-- Apply SOC-10's fail-closed UUID policy to every new tenant table. USING also supplies WITH CHECK.
DO $$
DECLARE table_name TEXT;
BEGIN
    FOREACH table_name IN ARRAY ARRAY['import_manual_period', 'import_skipped_voucher', 'import_created_period'] LOOP
        EXECUTE format('ALTER TABLE %I ENABLE ROW LEVEL SECURITY', table_name);
        EXECUTE format('ALTER TABLE %I FORCE ROW LEVEL SECURITY', table_name);
        EXECUTE format($policy$CREATE POLICY tenant_isolation ON %I USING (
            tenant_id = CASE
                WHEN current_setting('app.tenant_id', true) ~* '^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$'
                THEN current_setting('app.tenant_id', true)::uuid ELSE NULL::uuid END)$policy$, table_name);
    END LOOP;
END $$;

-- Insert-only tables: no UPDATE and no DELETE. The job gains only its commit outcome columns.
GRANT SELECT, INSERT ON import_manual_period, import_skipped_voucher, import_created_period TO "${app_runtime_role}";
GRANT UPDATE (opening_treatment, opening_date, created_period_count) ON import_job TO "${app_runtime_role}";
