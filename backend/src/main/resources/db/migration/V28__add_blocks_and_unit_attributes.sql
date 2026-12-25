-- SOC-18: blocks and wings as records in a unit's identity, label history, and the unit attributes
-- billing formulas read (RES-08, RES-09).

CREATE TABLE society_block (
    id UUID PRIMARY KEY,
    tenant_id UUID NOT NULL REFERENCES society(id),
    name VARCHAR(80) NOT NULL CHECK (length(btrim(name)) > 0),
    kind VARCHAR(8) NOT NULL CHECK (kind IN ('TOWER', 'WING', 'BLOCK', 'PHASE')),
    sort_order INTEGER NOT NULL DEFAULT 0,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    UNIQUE (tenant_id, id),
    UNIQUE (tenant_id, name)
);

-- A unit's identity is (block, label). A society without blocks (villas) keeps block_id null, and
-- NULLS NOT DISTINCT keeps its labels unique.
ALTER TABLE society_unit ADD COLUMN block_id UUID;
ALTER TABLE society_unit ADD CONSTRAINT society_unit_block_fk
    FOREIGN KEY (tenant_id, block_id) REFERENCES society_block(tenant_id, id);
ALTER TABLE society_unit DROP CONSTRAINT society_unit_tenant_id_unit_label_key;
ALTER TABLE society_unit ADD CONSTRAINT society_unit_block_label_unique
    UNIQUE NULLS NOT DISTINCT (tenant_id, block_id, unit_label);

-- Attributes SOC-101 charge rules read. See docs/api/units.md for which formula reads each.
ALTER TABLE society_unit ADD COLUMN unit_type VARCHAR(16)
    CHECK (unit_type IS NULL OR unit_type IN ('APARTMENT', 'VILLA', 'ROW_HOUSE', 'SHOP', 'OFFICE', 'PLOT'));
ALTER TABLE society_unit ADD COLUMN super_builtup_area_sqft NUMERIC(10,2) CHECK (
    super_builtup_area_sqft IS NULL OR (super_builtup_area_sqft > 0
        AND super_builtup_area_sqft NOT IN ('NaN'::numeric, 'Infinity'::numeric, '-Infinity'::numeric)));
ALTER TABLE society_unit ADD COLUMN bedrooms SMALLINT CHECK (bedrooms IS NULL OR bedrooms BETWEEN 0 AND 20);
ALTER TABLE society_unit ADD COLUMN intercom_extension VARCHAR(16)
    CHECK (intercom_extension IS NULL OR intercom_extension ~ '^[0-9A-Za-z-]{1,16}$');
ALTER TABLE society_unit ADD COLUMN billing_address VARCHAR(500)
    CHECK (billing_address IS NULL OR length(btrim(billing_address)) > 0);

-- A proposed unit names its block by ID; free text in proposed_wing never decides a unit's identity.
ALTER TABLE unit_application ADD COLUMN proposed_block_id UUID;
ALTER TABLE unit_application ADD CONSTRAINT unit_application_proposed_block_fk
    FOREIGN KEY (tenant_id, proposed_block_id) REFERENCES society_block(tenant_id, id);
ALTER TABLE unit_application ADD CONSTRAINT unit_application_proposed_block_only_for_new_unit
    CHECK (unit_id IS NULL OR proposed_block_id IS NULL);

-- Earlier (block, label) pairs, so bills issued before a rename keep the label they printed.
CREATE TABLE unit_label_history (
    id UUID PRIMARY KEY,
    tenant_id UUID NOT NULL,
    unit_id UUID NOT NULL,
    block_id UUID,
    unit_label VARCHAR(80) NOT NULL,
    valid_until TIMESTAMPTZ NOT NULL DEFAULT now(),
    FOREIGN KEY (tenant_id, unit_id) REFERENCES society_unit(tenant_id, id),
    FOREIGN KEY (tenant_id, block_id) REFERENCES society_block(tenant_id, id)
);
CREATE INDEX unit_label_history_by_unit ON unit_label_history (tenant_id, unit_id, valid_until DESC);

-- Utility meters attached to a unit, for metered charges.
CREATE TABLE unit_meter (
    id UUID PRIMARY KEY,
    tenant_id UUID NOT NULL,
    unit_id UUID NOT NULL,
    meter_kind VARCHAR(12) NOT NULL CHECK (meter_kind IN ('ELECTRICITY', 'WATER', 'GAS')),
    meter_number VARCHAR(40) NOT NULL CHECK (length(btrim(meter_number)) > 0),
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    FOREIGN KEY (tenant_id, unit_id) REFERENCES society_unit(tenant_id, id),
    UNIQUE (tenant_id, meter_kind, meter_number)
);

-- Each distinct wing already typed on a unit becomes a WING block, and the unit points at it. The table
-- owner runs this with forced RLS lifted for the migration's transaction only.
ALTER TABLE society_unit NO FORCE ROW LEVEL SECURITY;
INSERT INTO society_block (id, tenant_id, name, kind, sort_order)
SELECT gen_random_uuid(), wings.tenant_id, wings.wing, 'WING',
       row_number() OVER (PARTITION BY wings.tenant_id ORDER BY wings.wing)
FROM (SELECT DISTINCT tenant_id, btrim(wing) AS wing FROM society_unit
      WHERE wing IS NOT NULL AND length(btrim(wing)) > 0) wings;
UPDATE society_unit su SET block_id = b.id
FROM society_block b
WHERE b.tenant_id = su.tenant_id AND b.name = btrim(su.wing);
ALTER TABLE society_unit FORCE ROW LEVEL SECURITY;
-- A pending application whose proposed wing names one of those blocks keeps that block, once, here.
-- unit_application keeps forced RLS, so this runs society by society, with app.tenant_id set for the
-- migration's transaction only. society_block has no RLS yet, so it lists the societies with blocks.
DO $$
DECLARE society_id UUID;
BEGIN
    FOR society_id IN SELECT DISTINCT tenant_id FROM society_block LOOP
        PERFORM set_config('app.tenant_id', society_id::text, true);
        UPDATE unit_application ua SET proposed_block_id = b.id
        FROM society_block b
        WHERE ua.unit_id IS NULL AND b.tenant_id = ua.tenant_id AND b.name = btrim(ua.proposed_wing);
    END LOOP;
    PERFORM set_config('app.tenant_id', '', true);
END $$;

DO $$
DECLARE table_name TEXT;
BEGIN
    FOREACH table_name IN ARRAY ARRAY['society_block', 'unit_label_history', 'unit_meter'] LOOP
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

GRANT SELECT, INSERT ON society_block, unit_label_history, unit_meter TO "${app_runtime_role}";
GRANT UPDATE (name, kind, sort_order) ON society_block TO "${app_runtime_role}";
