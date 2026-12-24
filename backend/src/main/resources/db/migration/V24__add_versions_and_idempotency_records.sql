-- SOC-50: row versions for expectedVersion / If-Match, and stored responses for Idempotency-Key replay.

-- Each UPDATE of a versioned row adds 1 to its version, whoever makes it (the application, a trigger
-- path such as a payout approval revoked by a bank change, or a background job).
CREATE FUNCTION bump_row_version() RETURNS trigger
LANGUAGE plpgsql SET search_path = pg_catalog AS $$
BEGIN
    NEW.version := OLD.version + 1;
    RETURN NEW;
END $$;

ALTER TABLE vendor_payout ADD COLUMN version BIGINT NOT NULL DEFAULT 0 CHECK (version >= 0);
CREATE TRIGGER vendor_payout_version BEFORE UPDATE ON vendor_payout
    FOR EACH ROW EXECUTE FUNCTION bump_row_version();

ALTER TABLE vendor_bank_revision ADD COLUMN version BIGINT NOT NULL DEFAULT 0 CHECK (version >= 0);
CREATE TRIGGER vendor_bank_revision_version BEFORE UPDATE ON vendor_bank_revision
    FOR EACH ROW EXECUTE FUNCTION bump_row_version();

ALTER TABLE society_unit ADD COLUMN version BIGINT NOT NULL DEFAULT 0 CHECK (version >= 0);
CREATE TRIGGER society_unit_version BEFORE UPDATE ON society_unit
    FOR EACH ROW EXECUTE FUNCTION bump_row_version();

-- Bank accounts and vendor contracts (SOC-50 review): a signatory replacement or a termination names
-- the version it read. The runtime role may update only bank_account.version, which a signatory
-- change advances, since the signatories themselves live in bank_signatory.
ALTER TABLE bank_account ADD COLUMN version BIGINT NOT NULL DEFAULT 0 CHECK (version >= 0);
CREATE TRIGGER bank_account_version BEFORE UPDATE ON bank_account
    FOR EACH ROW EXECUTE FUNCTION bump_row_version();
GRANT UPDATE (version) ON bank_account TO "${app_runtime_role}";

ALTER TABLE vendor_contract ADD COLUMN version BIGINT NOT NULL DEFAULT 0 CHECK (version >= 0);
CREATE TRIGGER vendor_contract_version BEFORE UPDATE ON vendor_contract
    FOR EACH ROW EXECUTE FUNCTION bump_row_version();

-- society_membership keeps authorization_version as its version: every approval, role change and
-- suspension already raises it. vendor keeps the version column that V23 created.

-- The first successful response to a command, so a replay with the same Idempotency-Key gets the
-- original status and body (docs/api/conventions.md section 7). A failed command stores nothing.
CREATE TABLE idempotency_record (
    tenant_id UUID NOT NULL REFERENCES society(id),
    -- The operation, for example 'POST /api/v1/payouts' or 'POST /api/v1/payouts/{id}/approve'.
    scope VARCHAR(200) NOT NULL CHECK (length(btrim(scope)) > 0),
    idempotency_key VARCHAR(200) NOT NULL CHECK (length(btrim(idempotency_key)) > 0),
    -- SHA-256 of the caller, the path variables and the request body.
    request_hash BYTEA NOT NULL CHECK (octet_length(request_hash) = 32),
    response_status SMALLINT NOT NULL CHECK (response_status BETWEEN 200 AND 299),
    response_body JSONB NOT NULL,
    -- The original Location header, so a replayed creation points at the same resource.
    response_location VARCHAR(2000),
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (tenant_id, scope, idempotency_key)
);

ALTER TABLE idempotency_record ENABLE ROW LEVEL SECURITY;
ALTER TABLE idempotency_record FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation ON idempotency_record USING (
    tenant_id = CASE
        WHEN current_setting('app.tenant_id', true) ~* '^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$'
        THEN current_setting('app.tenant_id', true)::uuid ELSE NULL::uuid END
) WITH CHECK (
    tenant_id = CASE
        WHEN current_setting('app.tenant_id', true) ~* '^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$'
        THEN current_setting('app.tenant_id', true)::uuid ELSE NULL::uuid END
);
GRANT SELECT, INSERT ON idempotency_record TO "${app_runtime_role}";
REVOKE UPDATE, DELETE, TRUNCATE ON idempotency_record FROM "${app_runtime_role}";
