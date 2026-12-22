CREATE TABLE gate_entry_point (
    tenant_id UUID NOT NULL REFERENCES society(id),
    id UUID NOT NULL DEFAULT gen_random_uuid(),
    name VARCHAR(80) NOT NULL CHECK (btrim(name) <> ''),
    kind TEXT NOT NULL CHECK (kind IN ('PEDESTRIAN', 'VEHICLE', 'SERVICE')),
    PRIMARY KEY (tenant_id, id),
    UNIQUE (tenant_id, name)
);

CREATE TABLE gate_device (
    tenant_id UUID NOT NULL REFERENCES society(id),
    device_id UUID NOT NULL,
    entry_point_id UUID NOT NULL,
    key_hash BYTEA NOT NULL CHECK (octet_length(key_hash) = 32),
    PRIMARY KEY (tenant_id, device_id),
    UNIQUE (device_id),
    FOREIGN KEY (tenant_id, entry_point_id) REFERENCES gate_entry_point (tenant_id, id)
);
ALTER TABLE gate_device ENABLE ROW LEVEL SECURITY;
ALTER TABLE gate_device FORCE ROW LEVEL SECURITY;
CREATE POLICY gate_device_tenant ON gate_device USING (
    tenant_id = CASE
        WHEN current_setting('app.tenant_id', true) ~* '^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$'
        THEN current_setting('app.tenant_id', true)::uuid
    END
);
GRANT SELECT, INSERT ON gate_device TO "${app_runtime_role}";

CREATE TABLE gate_guard_shift (
    tenant_id UUID NOT NULL,
    id UUID NOT NULL DEFAULT gen_random_uuid(),
    device_id UUID NOT NULL,
    guard_membership_id UUID NOT NULL,
    started_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    ended_at TIMESTAMPTZ,
    PRIMARY KEY (tenant_id, id),
    FOREIGN KEY (tenant_id, device_id) REFERENCES gate_device (tenant_id, device_id),
    FOREIGN KEY (tenant_id, guard_membership_id) REFERENCES society_membership (tenant_id, id)
);
CREATE UNIQUE INDEX gate_open_shift ON gate_guard_shift (tenant_id, device_id) WHERE ended_at IS NULL;

CREATE TABLE gate_policy (
    tenant_id UUID PRIMARY KEY REFERENCES society(id),
    approval_timeout_seconds INTEGER NOT NULL CHECK (approval_timeout_seconds BETWEEN 1 AND 86400),
    on_timeout TEXT NOT NULL CHECK (on_timeout IN ('DENY', 'ESCALATE_TO_COMMITTEE_ON_DUTY', 'GUARD_DECIDES_WITH_REASON')),
    duty_membership_id UUID,
    delivery_default TEXT NOT NULL CHECK (delivery_default IN ('LEAVE_AT_GATE', 'ASK')),
    quiet_start TIME,
    quiet_end TIME,
    time_zone TEXT NOT NULL,
    retention_days INTEGER NOT NULL DEFAULT 30 CHECK (retention_days BETWEEN 1 AND 30),
    CHECK ((quiet_start IS NULL) = (quiet_end IS NULL)),
    CHECK (quiet_start IS NULL OR quiet_start <> quiet_end),
    CHECK (on_timeout <> 'ESCALATE_TO_COMMITTEE_ON_DUTY' OR duty_membership_id IS NOT NULL),
    FOREIGN KEY (tenant_id, duty_membership_id) REFERENCES society_membership (tenant_id, id)
);

CREATE TABLE gate_visit (
    tenant_id UUID NOT NULL REFERENCES society(id),
    id UUID NOT NULL,
    cursor BIGINT GENERATED ALWAYS AS IDENTITY,
    unit_id UUID NOT NULL,
    category TEXT NOT NULL CHECK (category IN ('GUEST', 'DELIVERY', 'CAB', 'SERVICE_PROVIDER', 'DAILY_HELP',
        'STAFF', 'CONTRACTOR', 'OTHER')),
    entry_point_id UUID NOT NULL,
    state TEXT NOT NULL CHECK (state IN ('INVITED', 'ARRIVED', 'AWAITING_HOST', 'TIMED_OUT', 'ADMITTED',
        'DENIED', 'EXPIRED', 'REVOKED', 'EXITED')),
    version BIGINT NOT NULL DEFAULT 0,
    entry_mode TEXT CHECK (entry_mode IN ('PRE_APPROVED_PASS', 'HOST_APPROVED', 'STAFF_PASSCODE',
        'GUARD_OVERRIDE', 'VEHICLE_TAG')),
    reason_code VARCHAR(64),
    invited_by_membership_id UUID,
    pass_id UUID,
    expected_from TIMESTAMPTZ,
    expected_until TIMESTAMPTZ,
    arrived_at TIMESTAMPTZ,
    decided_at TIMESTAMPTZ,
    exited_at TIMESTAMPTZ,
    ended_at TIMESTAMPTZ,
    approval_due_at TIMESTAMPTZ,
    timeout_action TEXT CHECK (timeout_action IN ('DENY', 'ESCALATE_TO_COMMITTEE_ON_DUTY', 'GUARD_DECIDES_WITH_REASON')),
    decision_actor_id UUID,
    decision_actor_kind TEXT,
    created_by_device_id UUID NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    PRIMARY KEY (tenant_id, id),
    UNIQUE (tenant_id, cursor),
    FOREIGN KEY (tenant_id, unit_id) REFERENCES society_unit (tenant_id, id),
    FOREIGN KEY (tenant_id, entry_point_id) REFERENCES gate_entry_point (tenant_id, id),
    FOREIGN KEY (tenant_id, created_by_device_id) REFERENCES gate_device (tenant_id, device_id),
    FOREIGN KEY (tenant_id, invited_by_membership_id) REFERENCES society_membership (tenant_id, id),
    CHECK (entry_mode IS DISTINCT FROM 'GUARD_OVERRIDE' OR reason_code IS NOT NULL),
    CHECK ((state = 'EXITED') = (exited_at IS NOT NULL))
);
CREATE INDEX gate_visit_unit ON gate_visit (tenant_id, unit_id, cursor);
CREATE INDEX gate_visit_due ON gate_visit (tenant_id, state, approval_due_at);

CREATE TABLE gate_delivery_preference (
    tenant_id UUID NOT NULL,
    unit_id UUID NOT NULL,
    mode TEXT NOT NULL CHECK (mode IN ('ASK', 'LEAVE_AT_GATE', 'ALLOW_TO_DOOR')),
    set_by UUID NOT NULL,
    valid_until TIMESTAMPTZ,
    PRIMARY KEY (tenant_id, unit_id),
    FOREIGN KEY (tenant_id, unit_id) REFERENCES society_unit (tenant_id, id)
);

CREATE TABLE gate_parcel (
    tenant_id UUID NOT NULL,
    id UUID NOT NULL,
    unit_id UUID NOT NULL,
    carrier VARCHAR(80) NOT NULL,
    received_by_guard UUID NOT NULL,
    received_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    collected_by_membership_id UUID,
    collected_at TIMESTAMPTZ,
    PRIMARY KEY (tenant_id, id),
    FOREIGN KEY (tenant_id, unit_id) REFERENCES society_unit (tenant_id, id),
    FOREIGN KEY (tenant_id, collected_by_membership_id) REFERENCES society_membership (tenant_id, id)
);

CREATE TABLE gate_operation (
    tenant_id UUID NOT NULL REFERENCES society(id),
    cursor BIGINT GENERATED ALWAYS AS IDENTITY,
    operation_id TEXT NOT NULL,
    visit_id UUID NOT NULL,
    unit_id UUID NOT NULL,
    routing_version TEXT,
    retry_of TEXT CHECK (retry_of IS NULL OR retry_of <> operation_id),
    kind TEXT NOT NULL,
    received_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    recorded_by UUID,
    captured_by UUID,
    device_id UUID,
    visitor_name TEXT,
    personal_data_expired_at TIMESTAMPTZ,
    hlc TEXT COLLATE "C",
    PRIMARY KEY (tenant_id, operation_id),
    UNIQUE (tenant_id, cursor),
    FOREIGN KEY (tenant_id, unit_id) REFERENCES society_unit (tenant_id, id),
    FOREIGN KEY (tenant_id, visit_id) REFERENCES gate_visit (tenant_id, id),
    FOREIGN KEY (tenant_id, device_id) REFERENCES gate_device (tenant_id, device_id),
    CHECK (
        (kind = 'CHECK_IN' AND ((visitor_name IS NULL) = (personal_data_expired_at IS NOT NULL)) AND hlc IS NOT NULL
            AND captured_by IS NOT NULL AND device_id IS NOT NULL
            AND routing_version IS NOT NULL AND routing_version ~ '^[0-9a-f]{64}$')
        OR (kind IN ('APPROVED', 'DENIED', 'TIMED_OUT', 'EXPIRED', 'EXITED') AND visitor_name IS NULL AND hlc IS NULL
            AND captured_by IS NULL AND device_id IS NULL AND routing_version IS NULL AND retry_of IS NULL
            AND personal_data_expired_at IS NULL)
    )
);
CREATE INDEX gate_operations_visit ON gate_operation (tenant_id, visit_id);
CREATE INDEX gate_operations_unit ON gate_operation (tenant_id, unit_id, cursor);
CREATE UNIQUE INDEX gate_one_decision ON gate_operation (tenant_id, visit_id) WHERE kind IN ('APPROVED', 'DENIED');

ALTER TABLE gate_operation ENABLE ROW LEVEL SECURITY;
ALTER TABLE gate_operation FORCE ROW LEVEL SECURITY;
CREATE POLICY gate_operation_tenant ON gate_operation USING (
    tenant_id = CASE
        WHEN current_setting('app.tenant_id', true) ~* '^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$'
        THEN current_setting('app.tenant_id', true)::uuid
    END
);
GRANT SELECT, INSERT ON gate_operation TO "${app_runtime_role}";
GRANT UPDATE (visitor_name) ON gate_operation TO "${app_runtime_role}";
GRANT USAGE ON SEQUENCE gate_operation_cursor_seq TO "${app_runtime_role}";

-- An automatic expiry without a recorded exit anchors retention at arrival. Its actual closure
-- time is kept separately from a guard's exit time.
CREATE FUNCTION gate_visit_redact_at(
    visit_state text, ended_at timestamptz, arrived_at timestamptz, created_at timestamptz, retention_days integer
) RETURNS timestamptz
LANGUAGE sql STABLE SET search_path = pg_catalog, pg_temp AS $$
    SELECT CASE WHEN visit_state = 'EXPIRED' THEN coalesce(arrived_at, ended_at, created_at)
                ELSE coalesce(ended_at, arrived_at, created_at) END
           + coalesce(retention_days, 30) * interval '24 hours'
$$;

-- Historical operations remain append-only except for one-way erasure of a name after its
-- retention deadline. The trigger writes the erasure time; the runtime cannot edit it.
CREATE FUNCTION gate_clear_expired_visitor_name() RETURNS trigger
LANGUAGE plpgsql SET search_path = pg_catalog, pg_temp AS $$
DECLARE
    deadline timestamptz;
BEGIN
    IF OLD.kind <> 'CHECK_IN' OR OLD.visitor_name IS NULL OR NEW.visitor_name IS NOT NULL THEN
        RAISE EXCEPTION 'gate visitor names may only be cleared' USING ERRCODE = '23514';
    END IF;

    SELECT public.gate_visit_redact_at(visit.state, visit.ended_at, visit.arrived_at, visit.created_at,
                                      policy.retention_days)
    INTO deadline
    FROM public.gate_visit visit LEFT JOIN public.gate_policy policy USING (tenant_id)
    WHERE visit.tenant_id = OLD.tenant_id AND visit.id = OLD.visit_id;
    IF deadline IS NULL OR deadline > clock_timestamp() THEN
        RAISE EXCEPTION 'gate visitor name retention window has not expired' USING ERRCODE = '23514';
    END IF;

    NEW.personal_data_expired_at := clock_timestamp();
    RETURN NEW;
END $$;

CREATE TRIGGER gate_operation_visitor_name_retention
    BEFORE UPDATE OF visitor_name ON gate_operation
    FOR EACH ROW EXECUTE FUNCTION gate_clear_expired_visitor_name();


-- The first accepted check-in freezes the occupancy episodes entitled to act on the visit.
-- This supporting identity-schema key lets the gate foreign key enforce the SOC-14 tenant boundary.
ALTER TABLE unit_occupancy ADD CONSTRAINT gate_occupancy_tenant_key UNIQUE (tenant_id, id);
CREATE TABLE gate_visit_recipient (
    tenant_id UUID NOT NULL REFERENCES society(id),
    visit_id UUID NOT NULL,
    occupancy_id UUID NOT NULL,
    resident_id UUID NOT NULL,
    PRIMARY KEY (tenant_id, visit_id, occupancy_id),
    FOREIGN KEY (tenant_id, visit_id) REFERENCES gate_visit (tenant_id, id),
    FOREIGN KEY (tenant_id, occupancy_id) REFERENCES unit_occupancy (tenant_id, id)
);
CREATE INDEX gate_visit_recipient_lookup ON gate_visit_recipient (tenant_id, resident_id, occupancy_id);
ALTER TABLE gate_visit_recipient ENABLE ROW LEVEL SECURITY;
ALTER TABLE gate_visit_recipient FORCE ROW LEVEL SECURITY;
CREATE POLICY gate_visit_recipient_tenant ON gate_visit_recipient USING (
    tenant_id = CASE
        WHEN current_setting('app.tenant_id', true) ~* '^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$'
        THEN current_setting('app.tenant_id', true)::uuid
    END
);
GRANT SELECT, INSERT ON gate_visit_recipient TO "${app_runtime_role}";

DO $$
DECLARE table_name text;
BEGIN
    FOREACH table_name IN ARRAY ARRAY['gate_entry_point', 'gate_guard_shift', 'gate_policy', 'gate_visit',
                                      'gate_delivery_preference', 'gate_parcel'] LOOP
        EXECUTE format('ALTER TABLE %I ENABLE ROW LEVEL SECURITY', table_name);
        EXECUTE format('ALTER TABLE %I FORCE ROW LEVEL SECURITY', table_name);
        EXECUTE format($policy$
            CREATE POLICY %I ON %I USING (tenant_id = CASE
                WHEN current_setting('app.tenant_id', true) ~* '^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$'
                THEN current_setting('app.tenant_id', true)::uuid END)
            $policy$, table_name || '_tenant', table_name);
    END LOOP;
END $$;

GRANT SELECT, INSERT ON gate_entry_point, gate_guard_shift, gate_visit, gate_parcel TO "${app_runtime_role}";
GRANT SELECT, INSERT, UPDATE ON gate_policy, gate_delivery_preference TO "${app_runtime_role}";
GRANT UPDATE (ended_at) ON gate_guard_shift TO "${app_runtime_role}";
GRANT UPDATE (state, version, decided_at, exited_at, ended_at, decision_actor_id, decision_actor_kind,
    entry_mode, reason_code) ON gate_visit TO "${app_runtime_role}";
GRANT UPDATE (collected_at, collected_by_membership_id) ON gate_parcel TO "${app_runtime_role}";
GRANT USAGE ON SEQUENCE gate_visit_cursor_seq TO "${app_runtime_role}";

-- The maintenance job enumerates only society IDs; all gate rows still use forced tenant RLS.
CREATE FUNCTION gate_maintenance_tenants(after_id UUID, page_size INTEGER) RETURNS TABLE (tenant_id UUID)
LANGUAGE sql STABLE SECURITY DEFINER SET search_path = pg_catalog, pg_temp AS $$
    SELECT id FROM public.society WHERE after_id IS NULL OR id > after_id
    ORDER BY id LIMIT least(greatest(page_size, 1), 200)
$$;
REVOKE ALL ON FUNCTION gate_maintenance_tenants(UUID, INTEGER) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION gate_maintenance_tenants(UUID, INTEGER) TO "${app_runtime_role}";
GRANT USAGE, CREATE ON SCHEMA public TO societix_outbox_queue_reader;
ALTER FUNCTION gate_maintenance_tenants(UUID, INTEGER) OWNER TO societix_outbox_queue_reader;
REVOKE CREATE ON SCHEMA public FROM societix_outbox_queue_reader;
