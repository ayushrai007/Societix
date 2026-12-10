CREATE TABLE gate_operation (
    tenant_id UUID NOT NULL REFERENCES society(id),
    cursor BIGINT GENERATED ALWAYS AS IDENTITY,
    operation_id TEXT NOT NULL,
    visit_id UUID NOT NULL,
    resident_id UUID NOT NULL,
    kind TEXT NOT NULL,
    visitor_name TEXT,
    hlc TEXT COLLATE "C",
    PRIMARY KEY (tenant_id, operation_id),
    UNIQUE (tenant_id, cursor),
    CHECK (
        (kind = 'CHECK_IN' AND visitor_name IS NOT NULL AND hlc IS NOT NULL)
        OR (kind IN ('APPROVED', 'DENIED') AND visitor_name IS NULL AND hlc IS NULL)
    )
);
CREATE INDEX gate_operations_visit ON gate_operation (tenant_id, visit_id);
CREATE INDEX gate_operations_resident ON gate_operation (tenant_id, resident_id, cursor);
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
