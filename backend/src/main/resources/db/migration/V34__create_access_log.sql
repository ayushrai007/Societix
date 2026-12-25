-- SOC-144: who read personal or bulk data, separate from the mutation chain in audit_log. Each row
-- names what was accessed, why, by whom and the request's trace ID. Rows are never changed or
-- removed, and each finished day is sealed by a checkpoint whose digest goes into the audit chain.
CREATE TABLE access_log (
    tenant_id           uuid NOT NULL REFERENCES society (id),
    id                  bigint GENERATED ALWAYS AS IDENTITY,
    kind                text NOT NULL CHECK (kind IN (
        'PHONE_REVEAL', 'EXPORT', 'DOWNLOAD', 'COPILOT_QUERY', 'DIRECTORY_SEARCH', 'RETAINED_IMPORT_READ')),
    actor_identity_id   uuid,
    actor_membership_id uuid,
    subject_type        text CHECK (subject_type IS NULL OR subject_type ~ '^[a-z][a-z0-9_]{0,39}$'),
    subject_id          uuid,
    purpose             text NOT NULL CHECK (length(btrim(purpose)) BETWEEN 1 AND 200),
    trace_id            text NOT NULL CHECK (trace_id ~ '^[0-9a-f]{32}$'),
    recorded_at         timestamptz NOT NULL DEFAULT clock_timestamp(),
    PRIMARY KEY (tenant_id, id),
    CONSTRAINT access_log_subject_complete CHECK ((subject_type IS NULL) = (subject_id IS NULL))
);
CREATE INDEX access_log_by_time ON access_log (tenant_id, recorded_at, id);

CREATE TABLE access_log_checkpoint (
    tenant_id          uuid NOT NULL REFERENCES society (id),
    log_date           date NOT NULL,
    entry_count        integer NOT NULL CHECK (entry_count > 0),
    last_entry_id      bigint NOT NULL,
    digest             bytea NOT NULL CHECK (octet_length(digest) = 32),
    audit_operation_id uuid NOT NULL,
    created_at         timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (tenant_id, log_date)
);

DO $$
DECLARE
    table_name text;
BEGIN
    FOREACH table_name IN ARRAY ARRAY['access_log', 'access_log_checkpoint'] LOOP
        EXECUTE format('ALTER TABLE %I ENABLE ROW LEVEL SECURITY', table_name);
        EXECUTE format('ALTER TABLE %I FORCE ROW LEVEL SECURITY', table_name);
        EXECUTE format($policy$
            CREATE POLICY %I ON %I
            USING (tenant_id = CASE
                WHEN current_setting('app.tenant_id', true) ~* '^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$'
                THEN current_setting('app.tenant_id', true)::uuid END)
            WITH CHECK (tenant_id = CASE
                WHEN current_setting('app.tenant_id', true) ~* '^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$'
                THEN current_setting('app.tenant_id', true)::uuid END)
            $policy$, table_name || '_tenant_isolation', table_name);
    END LOOP;
END $$;

GRANT SELECT, INSERT (tenant_id, kind, actor_identity_id, actor_membership_id, subject_type, subject_id, purpose, trace_id)
    ON access_log TO "${app_runtime_role}";
GRANT SELECT, INSERT ON access_log_checkpoint TO "${app_runtime_role}";

-- Both tables are append-only, even for their owner.
CREATE FUNCTION reject_access_log_mutation() RETURNS trigger
LANGUAGE plpgsql AS $$
BEGIN
    RAISE EXCEPTION '% is append-only', TG_TABLE_NAME USING ERRCODE = '23514';
END $$;
CREATE TRIGGER access_log_immutable BEFORE UPDATE OR DELETE OR TRUNCATE ON access_log
    FOR EACH STATEMENT EXECUTE FUNCTION reject_access_log_mutation();
CREATE TRIGGER access_log_checkpoint_immutable BEFORE UPDATE OR DELETE OR TRUNCATE ON access_log_checkpoint
    FOR EACH STATEMENT EXECUTE FUNCTION reject_access_log_mutation();

-- The digest of one day's rows, in ID order. Free text is hex-encoded so no field can imitate a separator.
CREATE FUNCTION access_log_day_digest(p_tenant uuid, p_from timestamptz, p_to timestamptz)
RETURNS TABLE (entry_count integer, last_entry_id bigint, digest bytea)
LANGUAGE sql STABLE SET search_path = pg_catalog, public AS $$
    SELECT count(*)::integer, max(id),
           sha256(convert_to(coalesce(string_agg(
               id::text || '|' || kind || '|' || coalesce(actor_identity_id::text, '') || '|'
               || coalesce(actor_membership_id::text, '') || '|' || coalesce(subject_type, '') || '|'
               || coalesce(subject_id::text, '') || '|' || encode(convert_to(purpose, 'UTF8'), 'hex') || '|'
               || trace_id || '|' || ((extract(epoch FROM recorded_at) * 1000000)::bigint)::text,
               E'\n' ORDER BY id), ''), 'UTF8'))
    FROM public.access_log
    WHERE tenant_id = p_tenant AND recorded_at >= p_from AND recorded_at < p_to
$$;

-- The daily job finds the societies with rows before p_before, without reading the rows themselves.
CREATE FUNCTION public.access_log_tenants_before(p_before timestamptz)
RETURNS TABLE (tenant_id uuid)
LANGUAGE plpgsql STABLE SECURITY DEFINER
SET search_path = pg_catalog, public
SET row_security = off
AS $function$
BEGIN
    RETURN QUERY SELECT DISTINCT a.tenant_id FROM public.access_log a WHERE a.recorded_at < p_before;
END
$function$;
REVOKE ALL ON FUNCTION public.access_log_tenants_before(timestamptz) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION public.access_log_tenants_before(timestamptz) TO "${app_runtime_role}";
GRANT USAGE, CREATE ON SCHEMA public TO societix_outbox_queue_reader;
GRANT SELECT (tenant_id, recorded_at) ON access_log TO societix_outbox_queue_reader;
ALTER FUNCTION public.access_log_tenants_before(timestamptz) OWNER TO societix_outbox_queue_reader;
REVOKE CREATE ON SCHEMA public FROM societix_outbox_queue_reader;

-- The audit chain records each sealed day.
ALTER TABLE audit_log DROP CONSTRAINT audit_log_action_check;
ALTER TABLE audit_log ADD CONSTRAINT audit_log_action_check CHECK (action IN (
    'LEDGER_POSTED', 'PAYOUT_REQUESTED', 'PAYOUT_APPROVED', 'PAYOUT_APPROVAL_REVOKED',
    'PAYOUT_SUBMITTED', 'PAYOUT_EXECUTED', 'VENDOR_BANK_REVISION_PROPOSED',
    'VENDOR_BANK_REVISION_APPROVED', 'VOTE_RECORDED', 'DATA_DELETED',
    -- V20 (SOC-164): keep the committee-handover actions so existing entries still pass the check.
    'COMMITTEE_ACCESS_TRANSFERRED', 'BANK_SIGNATORIES_CHANGED',
    'ACCESS_LOG_CHECKPOINT'
));
