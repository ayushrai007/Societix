-- SOC-200 part 2: history import jobs with a preview, ledger mapping and a commit.
-- The original file and the raw rows are not stored here: storage waits for the private file service
-- (SOC-52, #69). A job keeps the file's SHA-256 and size, its counts, the source ledgers to map and the
-- read errors (location and message only, never field values).

CREATE TABLE import_job (
    id UUID PRIMARY KEY,
    tenant_id UUID NOT NULL REFERENCES society(id),
    kind TEXT NOT NULL CHECK (kind IN ('TALLY_XML', 'LEDGER_SHEET')),
    status TEXT NOT NULL DEFAULT 'PREVIEWED'
        CHECK (status IN ('PREVIEWED', 'COMMITTING', 'COMMITTED', 'FAILED', 'CANCELLED')),
    version BIGINT NOT NULL DEFAULT 0 CHECK (version >= 0),
    file_sha256 TEXT NOT NULL CHECK (file_sha256 ~ '^[0-9a-f]{64}$'),
    file_size_bytes BIGINT NOT NULL CHECK (file_size_bytes >= 0),
    complete BOOLEAN NOT NULL,
    ledger_count INTEGER NOT NULL CHECK (ledger_count >= 0),
    voucher_count INTEGER NOT NULL CHECK (voucher_count >= 0),
    cancelled_voucher_count INTEGER NOT NULL CHECK (cancelled_voucher_count >= 0),
    error_count INTEGER NOT NULL CHECK (error_count >= 0),
    opening_balance_difference_minor BIGINT NOT NULL,
    first_date DATE,
    last_date DATE,
    created_by UUID NOT NULL REFERENCES identity_account(id),
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    committed_by UUID REFERENCES identity_account(id),
    committed_at TIMESTAMPTZ,
    posted_journal_count INTEGER CHECK (posted_journal_count >= 0),
    already_posted_journal_count INTEGER CHECK (already_posted_journal_count >= 0),
    UNIQUE (tenant_id, id),
    CHECK ((status = 'COMMITTED') = (committed_by IS NOT NULL AND committed_at IS NOT NULL)),
    CHECK (committed_by IS NULL OR committed_by <> created_by)
);
CREATE INDEX ix_import_job_created ON import_job(tenant_id, created_at);

CREATE TRIGGER import_job_version BEFORE UPDATE ON import_job
    FOR EACH ROW EXECUTE FUNCTION bump_row_version();

-- One row per source ledger in the file. target_kind NULL means unmapped. Every mapping names the
-- ledger account the commit posts to; unit_id and bill_head are kept for the member-dues work
-- (SOC-101), and bill_head is a placeholder text because bill heads have no table yet.
CREATE TABLE import_ledger_mapping (
    tenant_id UUID NOT NULL REFERENCES society(id),
    job_id UUID NOT NULL,
    source_name TEXT NOT NULL,
    opening_balance_minor BIGINT NOT NULL,
    voucher_count INTEGER NOT NULL CHECK (voucher_count >= 0),
    target_kind TEXT CHECK (target_kind IN ('ACCOUNT', 'UNIT', 'BILL_HEAD')),
    account_code TEXT,
    unit_id UUID,
    bill_head TEXT,
    PRIMARY KEY (tenant_id, job_id, source_name),
    FOREIGN KEY (tenant_id, job_id) REFERENCES import_job(tenant_id, id),
    FOREIGN KEY (tenant_id, unit_id) REFERENCES society_unit(tenant_id, id),
    CHECK ((target_kind IS NULL) = (account_code IS NULL)),
    CHECK ((target_kind = 'UNIT') = (unit_id IS NOT NULL)),
    CHECK ((target_kind = 'BILL_HEAD') = (bill_head IS NOT NULL))
);

-- Read errors in file order. Location and message only: the readers never quote field values.
CREATE TABLE import_row_error (
    tenant_id UUID NOT NULL REFERENCES society(id),
    job_id UUID NOT NULL,
    position INTEGER NOT NULL CHECK (position >= 0),
    location TEXT NOT NULL,
    message TEXT NOT NULL,
    PRIMARY KEY (tenant_id, job_id, position),
    FOREIGN KEY (tenant_id, job_id) REFERENCES import_job(tenant_id, id)
);

-- Apply SOC-10's fail-closed UUID policy to every new tenant table. USING also supplies WITH CHECK.
DO $$
DECLARE table_name TEXT;
BEGIN
    FOREACH table_name IN ARRAY ARRAY['import_job', 'import_ledger_mapping', 'import_row_error'] LOOP
        EXECUTE format('ALTER TABLE %I ENABLE ROW LEVEL SECURITY', table_name);
        EXECUTE format('ALTER TABLE %I FORCE ROW LEVEL SECURITY', table_name);
        EXECUTE format($policy$CREATE POLICY tenant_isolation ON %I USING (
            tenant_id = CASE
                WHEN current_setting('app.tenant_id', true) ~* '^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$'
                THEN current_setting('app.tenant_id', true)::uuid ELSE NULL::uuid END)$policy$, table_name);
    END LOOP;
END $$;

GRANT SELECT, INSERT ON import_job, import_ledger_mapping, import_row_error TO "${app_runtime_role}";
GRANT UPDATE (status, version, committed_by, committed_at, posted_journal_count, already_posted_journal_count)
    ON import_job TO "${app_runtime_role}";
GRANT UPDATE (target_kind, account_code, unit_id, bill_head) ON import_ledger_mapping TO "${app_runtime_role}";
