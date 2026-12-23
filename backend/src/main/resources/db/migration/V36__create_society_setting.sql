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


-- Enforce contiguous versions even when a caller writes through SQL. The service uses this same lock
-- before checking the request version, including for a key at virtual version zero.
CREATE FUNCTION enforce_society_setting_version() RETURNS trigger LANGUAGE plpgsql
SET search_path = pg_catalog, public AS $$
DECLARE previous_version bigint;
BEGIN
    PERFORM pg_advisory_xact_lock(hashtextextended('societix.setting:' || NEW.tenant_id::text || ':' || NEW.key, 0));
    SELECT coalesce(max(version), 0) INTO previous_version
    FROM public.society_setting WHERE tenant_id = NEW.tenant_id AND key = NEW.key;
    IF NEW.version <> previous_version + 1 THEN
        RAISE EXCEPTION 'society setting version must follow the latest revision' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END $$;
CREATE TRIGGER society_setting_version BEFORE INSERT ON society_setting
    FOR EACH ROW EXECUTE FUNCTION enforce_society_setting_version();

-- Match the existing ledger and payout audit triggers: every stored revision is audited atomically.
CREATE FUNCTION audit_society_setting() RETURNS trigger LANGUAGE plpgsql
SET search_path = pg_catalog, public AS $$
BEGIN
    -- V32 (SOC-42) supplies resource metadata and includes it in the v2 audit hash. This branch is
    -- also verified against master before V32 lands.
    IF EXISTS (SELECT 1 FROM pg_attribute WHERE attrelid = 'public.audit_log'::regclass
               AND attname IN ('resource_type', 'resource_id') AND NOT attisdropped) THEN
        INSERT INTO public.audit_log (tenant_id, action, operation_id, resource_type, resource_id)
        VALUES (NEW.tenant_id, 'SOCIETY_SETTING_CHANGED', NEW.id, 'society_setting', NEW.id);
    ELSE
        INSERT INTO public.audit_log (tenant_id, action, operation_id)
        VALUES (NEW.tenant_id, 'SOCIETY_SETTING_CHANGED', NEW.id);
    END IF;
    RETURN NEW;
END $$;
CREATE TRIGGER society_setting_audit AFTER INSERT ON society_setting
    FOR EACH ROW EXECUTE FUNCTION audit_society_setting();
