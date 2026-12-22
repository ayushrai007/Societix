-- SOC-53: append-only setting revisions let consumers pin both a value and its version.
CREATE TABLE society_setting (
    tenant_id UUID NOT NULL REFERENCES society(id),
    key TEXT NOT NULL CHECK (key ~ '^[a-z][a-z0-9_.]*$'),
    version BIGINT NOT NULL CHECK (version > 0),
    id UUID NOT NULL,
    value JSONB NOT NULL,
    updated_by UUID NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    PRIMARY KEY (tenant_id, key, version),
    UNIQUE (tenant_id, id),
    FOREIGN KEY (tenant_id, updated_by) REFERENCES society_membership(tenant_id, id)
);

ALTER TABLE society_setting ENABLE ROW LEVEL SECURITY;
ALTER TABLE society_setting FORCE ROW LEVEL SECURITY;
CREATE POLICY society_setting_tenant_isolation ON society_setting
    USING (tenant_id = CASE
        WHEN current_setting('app.tenant_id', true) ~* '^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$'
        THEN current_setting('app.tenant_id', true)::uuid END)
    WITH CHECK (tenant_id = CASE
        WHEN current_setting('app.tenant_id', true) ~* '^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$'
        THEN current_setting('app.tenant_id', true)::uuid END);
GRANT SELECT, INSERT (tenant_id, key, version, id, value, updated_by) ON society_setting TO "${app_runtime_role}";

CREATE FUNCTION reject_society_setting_mutation() RETURNS trigger LANGUAGE plpgsql
SET search_path = pg_catalog, public AS $$
BEGIN
    RAISE EXCEPTION 'society setting history is append-only' USING ERRCODE = '23514';
END $$;
CREATE TRIGGER society_setting_immutable BEFORE UPDATE OR DELETE OR TRUNCATE ON society_setting
    FOR EACH STATEMENT EXECUTE FUNCTION reject_society_setting_mutation();

-- Extend the audit allowlist without removing actions introduced by earlier reserved migrations.
DO $$
DECLARE existing_check text;
BEGIN
    SELECT pg_get_expr(conbin, conrelid) INTO STRICT existing_check
    FROM pg_constraint
    WHERE conrelid = 'public.audit_log'::regclass AND conname = 'audit_log_action_check';
    ALTER TABLE audit_log DROP CONSTRAINT audit_log_action_check;
    EXECUTE format('ALTER TABLE audit_log ADD CONSTRAINT audit_log_action_check CHECK ((%s) OR action = %L)',
        existing_check, 'SOCIETY_SETTING_CHANGED');
END $$;
