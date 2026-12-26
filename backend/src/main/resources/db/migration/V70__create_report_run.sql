-- SOC-25 (review item RPT-01): a report prepared in the background as a file. Its type, format and
-- parameters are fixed when it is requested; the file is downloaded only through the run.
CREATE TABLE report_run (
    tenant_id UUID NOT NULL REFERENCES society(id),
    id UUID NOT NULL,
    report_type TEXT NOT NULL CHECK (report_type ~ '^[A-Z][A-Z_]{1,39}$'),
    format TEXT NOT NULL CHECK (format IN ('CSV', 'XLSX')),
    parameters JSONB NOT NULL CHECK (jsonb_typeof(parameters) = 'object'),
    -- The moment the report's data was read. Set once, when the file is ready.
    as_of TIMESTAMPTZ,
    requested_by UUID NOT NULL,
    status TEXT NOT NULL DEFAULT 'QUEUED' CHECK (status IN ('QUEUED', 'RUNNING', 'READY', 'FAILED', 'EXPIRED')),
    next_attempt_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    attempt INTEGER NOT NULL DEFAULT 0 CHECK (attempt >= 0),
    file_id UUID,
    file_sha256 TEXT CHECK (file_sha256 ~ '^[0-9a-f]{64}$'),
    -- When the file is purged and the run becomes EXPIRED.
    expires_at TIMESTAMPTZ,
    error_code TEXT CHECK (error_code ~ '^[A-Z][A-Z_]*$'),
    created_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    finished_at TIMESTAMPTZ,
    PRIMARY KEY (tenant_id, id),
    FOREIGN KEY (tenant_id, requested_by) REFERENCES society_membership(tenant_id, id),
    FOREIGN KEY (tenant_id, file_id) REFERENCES stored_file(tenant_id, id),
    CHECK (status NOT IN ('READY', 'EXPIRED')
        OR (file_id IS NOT NULL AND file_sha256 IS NOT NULL AND expires_at IS NOT NULL AND as_of IS NOT NULL)),
    CHECK ((status = 'FAILED') = (error_code IS NOT NULL))
);
CREATE INDEX report_run_requester ON report_run (tenant_id, requested_by, created_at DESC);

CREATE INDEX report_run_pending ON report_run (next_attempt_at, created_at, tenant_id, id)
    WHERE status IN ('QUEUED', 'RUNNING');

ALTER TABLE report_run ENABLE ROW LEVEL SECURITY;
ALTER TABLE report_run FORCE ROW LEVEL SECURITY;
CREATE POLICY report_run_tenant_isolation ON report_run
    USING (tenant_id = CASE
        WHEN current_setting('app.tenant_id', true) ~* '^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$'
        THEN current_setting('app.tenant_id', true)::uuid END)
    WITH CHECK (tenant_id = CASE
        WHEN current_setting('app.tenant_id', true) ~* '^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$'
        THEN current_setting('app.tenant_id', true)::uuid END);

-- What was asked for never changes; only the progress columns do.
GRANT SELECT, INSERT ON report_run TO "${app_runtime_role}";
GRANT UPDATE (status, attempt, next_attempt_at, as_of, file_id, file_sha256, expires_at, error_code, finished_at)
    ON report_run TO "${app_runtime_role}";

-- A run only moves forward, and its as-of time and file are set once.
CREATE FUNCTION guard_report_run_update() RETURNS trigger LANGUAGE plpgsql
SET search_path = pg_catalog, public AS $$
BEGIN
    IF NEW.status <> OLD.status AND NOT (
           (OLD.status = 'QUEUED' AND NEW.status IN ('RUNNING', 'FAILED'))
        OR (OLD.status = 'RUNNING' AND NEW.status IN ('READY', 'FAILED'))
        OR (OLD.status = 'READY' AND NEW.status = 'EXPIRED')) THEN
        RAISE EXCEPTION 'a report run cannot move from % to %', OLD.status, NEW.status USING ERRCODE = '23514';
    END IF;
    IF (OLD.as_of IS NOT NULL AND NEW.as_of IS DISTINCT FROM OLD.as_of)
            OR (OLD.file_id IS NOT NULL AND NEW.file_id IS DISTINCT FROM OLD.file_id) THEN
        RAISE EXCEPTION 'the as-of time and file of a report run are set once' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END $$;
CREATE TRIGGER report_run_guard BEFORE UPDATE ON report_run
    FOR EACH ROW EXECUTE FUNCTION guard_report_run_update();

-- The worker discovers one due run without reading report parameters or requester information
-- across tenants. Generation and updates run under the normal tenant policy.
GRANT SELECT (tenant_id, id, status, next_attempt_at, created_at)
    ON report_run TO societix_outbox_queue_reader;
GRANT CREATE ON SCHEMA public TO societix_outbox_queue_reader;
CREATE FUNCTION public.report_run_next_pending()
RETURNS TABLE (tenant_id uuid, run_id uuid)
-- As in access_log_tenants_before, plan the query at execution time under the queue reader,
-- rather than validating it during CREATE FUNCTION under the migration role.
LANGUAGE plpgsql STABLE SECURITY DEFINER
SET search_path = pg_catalog, public
SET row_security = off
AS $$
BEGIN
    RETURN QUERY SELECT r.tenant_id, r.id
    FROM public.report_run r
    WHERE r.status IN ('QUEUED', 'RUNNING') AND r.next_attempt_at <= now()
    ORDER BY r.next_attempt_at, r.created_at, r.tenant_id, r.id
    LIMIT 1;
END $$;
ALTER FUNCTION public.report_run_next_pending() OWNER TO societix_outbox_queue_reader;
REVOKE CREATE ON SCHEMA public FROM societix_outbox_queue_reader;
REVOKE ALL ON FUNCTION public.report_run_next_pending() FROM PUBLIC;
GRANT EXECUTE ON FUNCTION public.report_run_next_pending() TO "${app_runtime_role}";
