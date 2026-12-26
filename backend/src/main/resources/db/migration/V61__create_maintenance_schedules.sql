-- SOC-261: planned maintenance of the society's assets. A schedule says how often an asset is
-- serviced; the daily job writes one task for each date it falls on. A task keeps the assignee, the
-- checklist and the schedule version it was created under. Dates are whole days in the schedule's
-- time zone. Nothing is deleted.
CREATE TABLE maintenance_schedule (
    tenant_id UUID NOT NULL REFERENCES society(id),
    id UUID NOT NULL,
    asset_id UUID NOT NULL,
    title TEXT NOT NULL CHECK (length(btrim(title)) BETWEEN 1 AND 120),
    -- A subset of RFC 5545, for example FREQ=MONTHLY;INTERVAL=3;BYMONTHDAY=1. Checked by the service.
    rrule TEXT NOT NULL CHECK (length(rrule) BETWEEN 1 AND 200),
    -- The IANA zone that decides which day "today" is. Copied from the society when the schedule is created.
    timezone TEXT NOT NULL CHECK (length(timezone) BETWEEN 1 AND 64),
    -- The first date the rule can fall on.
    starts_on DATE NOT NULL,
    -- What to check at each service: a JSON array of 1 to 50 short texts.
    checklist JSONB NOT NULL CHECK (jsonb_typeof(checklist) = 'array' AND jsonb_array_length(checklist) BETWEEN 1 AND 50),
    -- Who does the work: a society member or a vendor. assignee_id is that record's id.
    assignee_kind TEXT NOT NULL CHECK (assignee_kind IN ('MEMBER', 'VENDOR')),
    assignee_id UUID NOT NULL,
    -- A task is created, and a member assignee told, this many days before it is due.
    reminder_days_before INTEGER NOT NULL CHECK (reminder_days_before BETWEEN 0 AND 60),
    version BIGINT NOT NULL DEFAULT 0,
    active BOOLEAN NOT NULL DEFAULT true,
    created_by UUID NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    PRIMARY KEY (tenant_id, id),
    FOREIGN KEY (tenant_id, asset_id) REFERENCES asset(tenant_id, id),
    FOREIGN KEY (tenant_id, created_by) REFERENCES society_membership(tenant_id, id)
);
CREATE INDEX maintenance_schedule_asset ON maintenance_schedule (tenant_id, asset_id);

CREATE TABLE maintenance_task (
    tenant_id UUID NOT NULL REFERENCES society(id),
    id UUID NOT NULL,
    schedule_id UUID NOT NULL,
    -- Frozen when the task is created: later changes to the schedule do not reach this task.
    schedule_version BIGINT NOT NULL,
    assignee_kind TEXT NOT NULL CHECK (assignee_kind IN ('MEMBER', 'VENDOR')),
    assignee_id UUID NOT NULL,
    checklist JSONB NOT NULL CHECK (jsonb_typeof(checklist) = 'array'),
    due_on DATE NOT NULL,
    status TEXT NOT NULL DEFAULT 'SCHEDULED'
        CHECK (status IN ('SCHEDULED', 'DUE', 'OVERDUE', 'DONE', 'CANCELLED', 'SKIPPED')),
    completed_at TIMESTAMPTZ,
    completed_by UUID,
    -- One entry for each checklist item: {"item", "outcome": PASS | FAIL | NOT_APPLICABLE, "note"}.
    checklist_result JSONB CHECK (jsonb_typeof(checklist_result) = 'array'),
    remarks TEXT CHECK (length(btrim(remarks)) BETWEEN 1 AND 1000),
    -- The helpdesk ticket raised for failed items, if one was asked for.
    ticket_id UUID,
    created_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    PRIMARY KEY (tenant_id, id),
    -- One task for one date of one schedule, however often the job runs.
    UNIQUE (tenant_id, schedule_id, due_on),
    FOREIGN KEY (tenant_id, schedule_id) REFERENCES maintenance_schedule(tenant_id, id),
    FOREIGN KEY (tenant_id, completed_by) REFERENCES society_membership(tenant_id, id),
    FOREIGN KEY (tenant_id, ticket_id) REFERENCES ticket(tenant_id, id),
    CHECK ((status IN ('DONE', 'SKIPPED')) = (completed_at IS NOT NULL AND completed_by IS NOT NULL)),
    CHECK ((status = 'DONE') = (checklist_result IS NOT NULL)),
    CHECK (ticket_id IS NULL OR status = 'DONE')
);
CREATE INDEX maintenance_task_due ON maintenance_task (tenant_id, due_on, id);
CREATE INDEX maintenance_task_open ON maintenance_task (tenant_id, status, due_on)
    WHERE status IN ('SCHEDULED', 'DUE', 'OVERDUE');

DO $$
DECLARE maintenance_table text;
BEGIN
    FOREACH maintenance_table IN ARRAY ARRAY['maintenance_schedule', 'maintenance_task'] LOOP
        EXECUTE format('ALTER TABLE %1$s ENABLE ROW LEVEL SECURITY', maintenance_table);
        EXECUTE format('ALTER TABLE %1$s FORCE ROW LEVEL SECURITY', maintenance_table);
        EXECUTE format($policy$
            CREATE POLICY %1$s_tenant_isolation ON %1$s
                USING (tenant_id = CASE
                    WHEN current_setting('app.tenant_id', true) ~* '^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$'
                    THEN current_setting('app.tenant_id', true)::uuid END)
                WITH CHECK (tenant_id = CASE
                    WHEN current_setting('app.tenant_id', true) ~* '^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$'
                    THEN current_setting('app.tenant_id', true)::uuid END)
            $policy$, maintenance_table);
    END LOOP;
END $$;

-- No DELETE. A task's frozen columns (schedule version, assignee, checklist, due date) are not updatable.
GRANT SELECT, INSERT ON maintenance_schedule, maintenance_task TO "${app_runtime_role}";
GRANT UPDATE (title, rrule, checklist, assignee_kind, assignee_id, reminder_days_before, version, active)
    ON maintenance_schedule TO "${app_runtime_role}";
GRANT UPDATE (status, completed_at, completed_by, checklist_result, remarks, ticket_id)
    ON maintenance_task TO "${app_runtime_role}";

-- Every schedule change moves its version on by one.
CREATE FUNCTION guard_maintenance_schedule_update() RETURNS trigger LANGUAGE plpgsql
SET search_path = pg_catalog, public AS $$
BEGIN
    IF NEW.version <> OLD.version + 1 THEN
        RAISE EXCEPTION 'a schedule change must advance its version by one' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END $$;
CREATE TRIGGER maintenance_schedule_update BEFORE UPDATE ON maintenance_schedule
    FOR EACH ROW EXECUTE FUNCTION guard_maintenance_schedule_update();

-- A task that is done, cancelled or skipped is final, and an open task never goes back a step.
CREATE FUNCTION guard_maintenance_task_update() RETURNS trigger LANGUAGE plpgsql
SET search_path = pg_catalog, public AS $$
BEGIN
    IF OLD.status IN ('DONE', 'CANCELLED', 'SKIPPED') THEN
        RAISE EXCEPTION 'a finished maintenance task cannot change' USING ERRCODE = '23514';
    END IF;
    IF (OLD.status = 'DUE' AND NEW.status = 'SCHEDULED')
            OR (OLD.status = 'OVERDUE' AND NEW.status IN ('SCHEDULED', 'DUE')) THEN
        RAISE EXCEPTION 'a maintenance task cannot go back to %', NEW.status USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END $$;
CREATE TRIGGER maintenance_task_update BEFORE UPDATE ON maintenance_task
    FOR EACH ROW EXECUTE FUNCTION guard_maintenance_task_update();

-- The daily job enumerates only society IDs; every maintenance row still uses forced tenant RLS.
CREATE FUNCTION maintenance_schedule_tenants(after_id UUID, page_size INTEGER) RETURNS TABLE (tenant_id UUID)
LANGUAGE sql STABLE SECURITY DEFINER SET search_path = pg_catalog, pg_temp AS $$
    SELECT id FROM public.society WHERE after_id IS NULL OR id > after_id
    ORDER BY id LIMIT least(greatest(page_size, 1), 200)
$$;
REVOKE ALL ON FUNCTION maintenance_schedule_tenants(UUID, INTEGER) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION maintenance_schedule_tenants(UUID, INTEGER) TO "${app_runtime_role}";
GRANT USAGE, CREATE ON SCHEMA public TO societix_outbox_queue_reader;
ALTER FUNCTION maintenance_schedule_tenants(UUID, INTEGER) OWNER TO societix_outbox_queue_reader;
REVOKE CREATE ON SCHEMA public FROM societix_outbox_queue_reader;
