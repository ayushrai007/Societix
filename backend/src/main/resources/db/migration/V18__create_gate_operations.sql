CREATE TABLE gate_device (
    tenant_id UUID NOT NULL REFERENCES society(id),
    device_id UUID NOT NULL,
    key_hash BYTEA NOT NULL CHECK (octet_length(key_hash) = 32),
    PRIMARY KEY (tenant_id, device_id)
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
    recorded_by UUID NOT NULL,
    captured_by UUID,
    device_id UUID,
    visitor_name TEXT,
    hlc TEXT COLLATE "C",
    PRIMARY KEY (tenant_id, operation_id),
    UNIQUE (tenant_id, cursor),
    FOREIGN KEY (tenant_id, unit_id) REFERENCES society_unit (tenant_id, id),
    FOREIGN KEY (tenant_id, device_id) REFERENCES gate_device (tenant_id, device_id),
    CHECK (
        (kind = 'CHECK_IN' AND visitor_name IS NOT NULL AND hlc IS NOT NULL
            AND captured_by IS NOT NULL AND device_id IS NOT NULL
            AND routing_version IS NOT NULL AND routing_version ~ '^[0-9a-f]{64}$')
        OR (kind IN ('APPROVED', 'DENIED') AND visitor_name IS NULL AND hlc IS NULL
            AND captured_by IS NULL AND device_id IS NULL AND routing_version IS NULL AND retry_of IS NULL)
    )
);
CREATE INDEX gate_operations_visit ON gate_operation (tenant_id, visit_id);
CREATE INDEX gate_operations_unit ON gate_operation (tenant_id, unit_id, cursor);
CREATE UNIQUE INDEX gate_one_decision ON gate_operation (tenant_id, visit_id) WHERE kind <> 'CHECK_IN';

ALTER TABLE gate_operation ENABLE ROW LEVEL SECURITY;
ALTER TABLE gate_operation FORCE ROW LEVEL SECURITY;
CREATE POLICY gate_operation_tenant ON gate_operation USING (
    tenant_id = CASE
        WHEN current_setting('app.tenant_id', true) ~* '^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$'
        THEN current_setting('app.tenant_id', true)::uuid
    END
);
GRANT SELECT, INSERT ON gate_operation TO "${app_runtime_role}";
GRANT USAGE ON SEQUENCE gate_operation_cursor_seq TO "${app_runtime_role}";

-- The first accepted check-in freezes the occupancy episodes entitled to act on the visit.
-- This supporting identity-schema key lets the gate foreign key enforce the SOC-14 tenant boundary.
ALTER TABLE unit_occupancy ADD CONSTRAINT gate_occupancy_tenant_key UNIQUE (tenant_id, id);
CREATE TABLE gate_visit_recipient (
    tenant_id UUID NOT NULL REFERENCES society(id),
    visit_id UUID NOT NULL,
    occupancy_id UUID NOT NULL,
    resident_id UUID NOT NULL,
    PRIMARY KEY (tenant_id, visit_id, occupancy_id),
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
