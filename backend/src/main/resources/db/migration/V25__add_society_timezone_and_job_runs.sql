-- SOC-23: society-local business dates and a per-tenant ledger of recurring job runs (PLT-07).

-- Dates such as due dates are society-local calendar dates; instants stay UTC. Each society names its
-- IANA zone. Existing societies get Asia/Kolkata, the zone every current society is in.
ALTER TABLE society ADD COLUMN timezone VARCHAR(64) NOT NULL DEFAULT 'Asia/Kolkata';

-- pg_timezone_names is not immutable, so the zone is checked by a trigger, not a CHECK constraint.
CREATE FUNCTION society_timezone_is_known() RETURNS trigger
LANGUAGE plpgsql SET search_path = pg_catalog AS $$
BEGIN
    IF NOT EXISTS (SELECT 1 FROM pg_timezone_names WHERE name = NEW.timezone) THEN
        RAISE EXCEPTION 'unknown time zone %', NEW.timezone USING ERRCODE = 'check_violation';
    END IF;
    RETURN NEW;
END $$;

CREATE TRIGGER society_timezone_known BEFORE INSERT OR UPDATE OF timezone ON society
    FOR EACH ROW EXECUTE FUNCTION society_timezone_is_known();

GRANT UPDATE (timezone) ON society TO "${app_runtime_role}";

-- Days a society treats as non-working, for due dates that must fall on a working day.
CREATE TABLE society_holiday (
    tenant_id UUID NOT NULL REFERENCES society(id),
    holiday_date DATE NOT NULL,
    name VARCHAR(120) NOT NULL CHECK (length(btrim(name)) > 0),
    PRIMARY KEY (tenant_id, holiday_date)
);

-- One row per (tenant, job kind, occurrence), for example ('dues.reminder', '2026-12-21'). Every
-- recurring job claims its occurrence here first, so a retried or concurrent run does the work once.
CREATE TABLE job_run (
    id UUID PRIMARY KEY,
    tenant_id UUID NOT NULL REFERENCES society(id),
    job_kind VARCHAR(100) NOT NULL CHECK (job_kind ~ '^[a-z][a-z0-9_.-]*$'),
    occurrence_key VARCHAR(100) NOT NULL CHECK (length(btrim(occurrence_key)) > 0),
    status VARCHAR(16) NOT NULL CHECK (status IN ('RUNNING', 'SUCCEEDED', 'FAILED', 'ABANDONED')),
    attempt INTEGER NOT NULL CHECK (attempt >= 1),
    -- While RUNNING, the claim is held until this instant; after it, another run may take over.
    lease_until TIMESTAMPTZ NOT NULL,
    started_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    finished_at TIMESTAMPTZ,
    -- The exception class only; never a message, which could hold personal data.
    last_error VARCHAR(200),
    CONSTRAINT job_run_occurrence UNIQUE (tenant_id, job_kind, occurrence_key),
    CONSTRAINT job_run_finished CHECK ((status = 'RUNNING') = (finished_at IS NULL))
);

ALTER TABLE society_holiday ENABLE ROW LEVEL SECURITY;
ALTER TABLE society_holiday FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation ON society_holiday USING (
    tenant_id = CASE
        WHEN current_setting('app.tenant_id', true) ~* '^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$'
        THEN current_setting('app.tenant_id', true)::uuid ELSE NULL::uuid END
) WITH CHECK (
    tenant_id = CASE
        WHEN current_setting('app.tenant_id', true) ~* '^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$'
        THEN current_setting('app.tenant_id', true)::uuid ELSE NULL::uuid END
);

ALTER TABLE job_run ENABLE ROW LEVEL SECURITY;
ALTER TABLE job_run FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation ON job_run USING (
    tenant_id = CASE
        WHEN current_setting('app.tenant_id', true) ~* '^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$'
        THEN current_setting('app.tenant_id', true)::uuid ELSE NULL::uuid END
) WITH CHECK (
    tenant_id = CASE
        WHEN current_setting('app.tenant_id', true) ~* '^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$'
        THEN current_setting('app.tenant_id', true)::uuid ELSE NULL::uuid END
);

GRANT SELECT, INSERT, DELETE ON society_holiday TO "${app_runtime_role}";
GRANT SELECT, INSERT ON job_run TO "${app_runtime_role}";
GRANT UPDATE (status, attempt, lease_until, started_at, finished_at, last_error) ON job_run
    TO "${app_runtime_role}";
