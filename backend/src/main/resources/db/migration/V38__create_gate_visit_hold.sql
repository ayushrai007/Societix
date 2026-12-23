-- SOC-141: an incident hold pauses the deletion of one visit's personal data until it is released.
-- The hold itself is the explicit record: who placed it, when, why, and who released it.
CREATE TABLE gate_visit_hold (
    tenant_id UUID NOT NULL REFERENCES society(id),
    id UUID NOT NULL,
    visit_id UUID NOT NULL,
    -- An incident reference such as a complaint or FIR number. Never a visitor's name or number.
    reason TEXT NOT NULL CHECK (length(btrim(reason)) BETWEEN 1 AND 200),
    placed_by UUID NOT NULL,
    placed_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    released_by UUID,
    released_at TIMESTAMPTZ,
    PRIMARY KEY (tenant_id, id),
    FOREIGN KEY (tenant_id, visit_id) REFERENCES gate_visit(tenant_id, id),
    FOREIGN KEY (tenant_id, placed_by) REFERENCES society_membership(tenant_id, id),
    FOREIGN KEY (tenant_id, released_by) REFERENCES society_membership(tenant_id, id),
    CHECK ((released_by IS NULL) = (released_at IS NULL))
);
-- A visit has at most one hold in force; earlier, released holds stay as history.
CREATE UNIQUE INDEX gate_visit_one_active_hold ON gate_visit_hold (tenant_id, visit_id) WHERE released_at IS NULL;

ALTER TABLE gate_visit_hold ENABLE ROW LEVEL SECURITY;
ALTER TABLE gate_visit_hold FORCE ROW LEVEL SECURITY;
CREATE POLICY gate_visit_hold_tenant_isolation ON gate_visit_hold
    USING (tenant_id = CASE
        WHEN current_setting('app.tenant_id', true) ~* '^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$'
        THEN current_setting('app.tenant_id', true)::uuid END)
    WITH CHECK (tenant_id = CASE
        WHEN current_setting('app.tenant_id', true) ~* '^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$'
        THEN current_setting('app.tenant_id', true)::uuid END);

GRANT SELECT, INSERT ON gate_visit_hold TO "${app_runtime_role}";
GRANT UPDATE (released_by, released_at) ON gate_visit_hold TO "${app_runtime_role}";

-- A hold is released once and never reopened or edited.
CREATE FUNCTION guard_gate_visit_hold_release() RETURNS trigger LANGUAGE plpgsql
SET search_path = pg_catalog, public AS $$
BEGIN
    IF OLD.released_at IS NOT NULL THEN
        RAISE EXCEPTION 'a released hold cannot change' USING ERRCODE = '23514';
    END IF;
    NEW.released_at := clock_timestamp();
    RETURN NEW;
END $$;
CREATE TRIGGER gate_visit_hold_release BEFORE UPDATE ON gate_visit_hold
    FOR EACH ROW EXECUTE FUNCTION guard_gate_visit_hold_release();

-- Even a caller that bypasses the service cannot clear a name while its visit is on hold.
CREATE FUNCTION gate_keep_held_visitor_name() RETURNS trigger LANGUAGE plpgsql
SET search_path = pg_catalog, public AS $$
BEGIN
    IF NEW.visitor_name IS NULL AND OLD.visitor_name IS NOT NULL AND EXISTS (
            SELECT 1 FROM public.gate_visit_hold hold
            WHERE hold.tenant_id = OLD.tenant_id AND hold.visit_id = OLD.visit_id AND hold.released_at IS NULL) THEN
        RAISE EXCEPTION 'gate visit is on an incident hold' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END $$;
CREATE TRIGGER gate_operation_visitor_name_hold
    BEFORE UPDATE OF visitor_name ON gate_operation
    FOR EACH ROW EXECUTE FUNCTION gate_keep_held_visitor_name();
