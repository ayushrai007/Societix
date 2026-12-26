-- SOC-182: the copilot's safe query layer. The copilot never writes SQL. It picks a fixed query
-- template, and every template reads only the copilot views below.

-- Ledger activity, one row per entry. security_invoker makes the view run with the caller's rights,
-- so the runtime role reads it under the forced RLS of the ledger tables: only the request's society.
CREATE VIEW copilot_view_ledger_activity WITH (security_invoker = true) AS
SELECT e.tenant_id,
       a.code AS account_code,
       a.name AS account_name,
       a.type AS account_type,
       a.is_fund,
       t.txn_date,
       e.debit_minor,
       e.credit_minor
FROM ledger_entry e
JOIN ledger_transaction t ON t.tenant_id = e.tenant_id AND t.id = e.txn_id
JOIN ledger_account a ON a.tenant_id = e.tenant_id AND a.id = e.account_id;

-- Every copilot query, answered or refused. The request itself is never stored, only its SHA-256 and
-- length, because a refused request may hold an injection attempt or someone's personal data.
CREATE TABLE copilot_query_log (
    id UUID PRIMARY KEY,
    tenant_id UUID NOT NULL REFERENCES society(id),
    identity_id UUID NOT NULL REFERENCES identity_account(id),
    template VARCHAR(48),
    outcome VARCHAR(8) NOT NULL CHECK (outcome IN ('ANSWERED', 'REFUSED')),
    refusal VARCHAR(24) CHECK (refusal IS NULL OR refusal IN (
        'MALFORMED_REQUEST', 'UNKNOWN_FIELD', 'UNKNOWN_TEMPLATE', 'UNKNOWN_PARAMETER',
        'MISSING_PARAMETER', 'INVALID_PARAMETER', 'ROLE_NOT_ALLOWED')),
    request_sha256 CHAR(64) NOT NULL CHECK (request_sha256 ~ '^[0-9a-f]{64}$'),
    request_length INTEGER NOT NULL CHECK (request_length >= 0),
    row_count INTEGER CHECK (row_count IS NULL OR row_count >= 0),
    recorded_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    CHECK ((outcome = 'REFUSED') = (refusal IS NOT NULL)),
    CHECK ((outcome = 'ANSWERED') = (row_count IS NOT NULL AND template IS NOT NULL))
);
CREATE INDEX copilot_query_log_by_time ON copilot_query_log (tenant_id, recorded_at DESC);

ALTER TABLE copilot_query_log ENABLE ROW LEVEL SECURITY;
ALTER TABLE copilot_query_log FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation ON copilot_query_log USING (
    tenant_id = CASE
        WHEN current_setting('app.tenant_id', true) ~* '^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$'
        THEN current_setting('app.tenant_id', true)::uuid ELSE NULL::uuid END
) WITH CHECK (
    tenant_id = CASE
        WHEN current_setting('app.tenant_id', true) ~* '^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$'
        THEN current_setting('app.tenant_id', true)::uuid ELSE NULL::uuid END
);

-- The runtime role may read the views and add log rows. It can't change or read back the log.
GRANT SELECT ON copilot_view_ledger_activity TO "${app_runtime_role}";
GRANT INSERT ON copilot_query_log TO "${app_runtime_role}";
