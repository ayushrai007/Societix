-- SOC-14: approved unit master data and resident occupancy history.
ALTER TABLE society_membership ADD CONSTRAINT society_membership_tenant_id_id_unique UNIQUE (tenant_id, id);

CREATE TABLE society_unit (
    id UUID PRIMARY KEY,
    tenant_id UUID NOT NULL REFERENCES society(id),
    unit_label VARCHAR(80) NOT NULL CHECK (length(btrim(unit_label)) > 0),
    wing VARCHAR(80),
    floor_label VARCHAR(40),
    carpet_area_sqft NUMERIC(10,2) CHECK (
        carpet_area_sqft IS NULL OR (carpet_area_sqft > 0
            AND carpet_area_sqft NOT IN ('NaN'::numeric, 'Infinity'::numeric, '-Infinity'::numeric))
    ),
    lifecycle_state VARCHAR(16) NOT NULL DEFAULT 'ACTIVE'
        CHECK (lifecycle_state IN ('ACTIVE', 'VACANT', 'INACTIVE')),
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    UNIQUE (tenant_id, id),
    UNIQUE (tenant_id, unit_label)
);

-- The application is attached to the pending membership. A proposal is not a unit until approval.
CREATE TABLE unit_application (
    id UUID PRIMARY KEY,
    tenant_id UUID NOT NULL,
    membership_id UUID NOT NULL,
    unit_id UUID,
    proposed_unit_label VARCHAR(80),
    proposed_wing VARCHAR(80),
    proposed_floor_label VARCHAR(40),
    proposed_carpet_area_sqft NUMERIC(10,2),
    relationship VARCHAR(12) NOT NULL CHECK (relationship IN ('OWNER', 'TENANT')),
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    UNIQUE (tenant_id, membership_id),
    FOREIGN KEY (tenant_id, membership_id) REFERENCES society_membership(tenant_id, id),
    FOREIGN KEY (tenant_id, unit_id) REFERENCES society_unit(tenant_id, id),
    CHECK ((unit_id IS NOT NULL AND proposed_unit_label IS NULL AND proposed_wing IS NULL
                AND proposed_floor_label IS NULL AND proposed_carpet_area_sqft IS NULL)
        OR (unit_id IS NULL AND proposed_unit_label IS NOT NULL
                AND length(btrim(proposed_unit_label)) > 0
                AND (proposed_carpet_area_sqft IS NULL OR (proposed_carpet_area_sqft > 0
                    AND proposed_carpet_area_sqft NOT IN ('NaN'::numeric, 'Infinity'::numeric,
                        '-Infinity'::numeric)))))
);

CREATE TABLE unit_occupancy (
    id UUID PRIMARY KEY,
    tenant_id UUID NOT NULL,
    unit_id UUID NOT NULL,
    membership_id UUID NOT NULL,
    relationship VARCHAR(12) NOT NULL CHECK (relationship IN ('OWNER', 'TENANT')),
    started_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    ended_at TIMESTAMPTZ,
    FOREIGN KEY (tenant_id, unit_id) REFERENCES society_unit(tenant_id, id),
    FOREIGN KEY (tenant_id, membership_id) REFERENCES society_membership(tenant_id, id),
    CHECK (ended_at IS NULL OR ended_at >= started_at)
);

CREATE UNIQUE INDEX society_unit_occupancy_one_active_membership
    ON unit_occupancy (tenant_id, membership_id) WHERE ended_at IS NULL;
CREATE INDEX society_unit_occupancy_unit_history
    ON unit_occupancy (tenant_id, unit_id, started_at DESC);

DO $$
DECLARE table_name TEXT;
BEGIN
    FOREACH table_name IN ARRAY ARRAY['society_unit', 'unit_application', 'unit_occupancy'] LOOP
        EXECUTE format('ALTER TABLE %I ENABLE ROW LEVEL SECURITY', table_name);
        EXECUTE format('ALTER TABLE %I FORCE ROW LEVEL SECURITY', table_name);
        EXECUTE format($policy$CREATE POLICY tenant_isolation ON %I USING (
            tenant_id = CASE
                WHEN current_setting('app.tenant_id', true) ~* '^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$'
                THEN current_setting('app.tenant_id', true)::uuid ELSE NULL::uuid END
        ) WITH CHECK (
            tenant_id = CASE
                WHEN current_setting('app.tenant_id', true) ~* '^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$'
                THEN current_setting('app.tenant_id', true)::uuid ELSE NULL::uuid END
        )$policy$, table_name);
    END LOOP;
END $$;

GRANT SELECT, INSERT, UPDATE ON society_unit, unit_application, unit_occupancy TO "${app_runtime_role}";
