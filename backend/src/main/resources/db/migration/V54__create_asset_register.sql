-- SOC-260: the society's assets (lifts, pumps, generators, fire systems) and their categories.
-- An asset is retired, never deleted, so its history survives. Dates are whole days and money is in
-- minor units (paise).
CREATE TABLE asset_category (
    tenant_id UUID NOT NULL REFERENCES society(id),
    id UUID NOT NULL,
    parent_id UUID,
    name TEXT NOT NULL CHECK (length(btrim(name)) BETWEEN 1 AND 80),
    active BOOLEAN NOT NULL DEFAULT true,
    PRIMARY KEY (tenant_id, id),
    FOREIGN KEY (tenant_id, parent_id) REFERENCES asset_category(tenant_id, id),
    CHECK (parent_id IS DISTINCT FROM id),
    -- One name per level, including the top level.
    UNIQUE NULLS NOT DISTINCT (tenant_id, parent_id, name)
);

CREATE TABLE asset (
    tenant_id UUID NOT NULL REFERENCES society(id),
    id UUID NOT NULL,
    -- For a part of a larger asset, such as a motor inside a lift.
    parent_asset_id UUID,
    category_id UUID NOT NULL,
    name TEXT NOT NULL CHECK (length(btrim(name)) BETWEEN 1 AND 120),
    make TEXT CHECK (length(btrim(make)) BETWEEN 1 AND 80),
    model TEXT CHECK (length(btrim(model)) BETWEEN 1 AND 80),
    serial_no TEXT CHECK (length(btrim(serial_no)) BETWEEN 1 AND 80),
    location_label TEXT CHECK (length(btrim(location_label)) BETWEEN 1 AND 120),
    vendor_id UUID,
    amc_contract_id UUID,
    purchased_on DATE,
    purchase_cost_minor BIGINT CHECK (purchase_cost_minor >= 0),
    warranty_until DATE,
    -- Yearly depreciation in basis points: 1500 is 15%.
    depreciation_rate_bps INTEGER CHECK (depreciation_rate_bps BETWEEN 0 AND 10000),
    fixed_asset_account_id BIGINT,
    status TEXT NOT NULL DEFAULT 'IN_SERVICE' CHECK (status IN ('IN_SERVICE', 'UNDER_REPAIR', 'RETIRED')),
    retired_on DATE,
    version BIGINT NOT NULL DEFAULT 0,
    created_by UUID NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    PRIMARY KEY (tenant_id, id),
    FOREIGN KEY (tenant_id, parent_asset_id) REFERENCES asset(tenant_id, id),
    FOREIGN KEY (tenant_id, category_id) REFERENCES asset_category(tenant_id, id),
    FOREIGN KEY (tenant_id, vendor_id) REFERENCES vendor(tenant_id, id),
    FOREIGN KEY (tenant_id, amc_contract_id) REFERENCES vendor_contract(tenant_id, id),
    FOREIGN KEY (tenant_id, fixed_asset_account_id) REFERENCES ledger_account(tenant_id, id),
    FOREIGN KEY (tenant_id, created_by) REFERENCES society_membership(tenant_id, id),
    CHECK (parent_asset_id IS DISTINCT FROM id),
    CHECK ((status = 'RETIRED') = (retired_on IS NOT NULL)),
    CHECK (retired_on IS NULL OR purchased_on IS NULL OR retired_on >= purchased_on)
);
CREATE INDEX asset_listing ON asset (tenant_id, name, id);
CREATE INDEX asset_category_listing ON asset (tenant_id, category_id);

-- What happened to an asset: created, changed, sent for repair, returned, retired. Append-only.
CREATE TABLE asset_event (
    tenant_id UUID NOT NULL REFERENCES society(id),
    id UUID NOT NULL,
    asset_id UUID NOT NULL,
    kind TEXT NOT NULL CHECK (kind IN ('CREATED', 'UPDATED', 'STATUS_CHANGED', 'RETIRED')),
    from_status TEXT,
    to_status TEXT NOT NULL,
    note TEXT CHECK (length(btrim(note)) BETWEEN 1 AND 500),
    actor UUID NOT NULL,
    occurred_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    PRIMARY KEY (tenant_id, id),
    FOREIGN KEY (tenant_id, asset_id) REFERENCES asset(tenant_id, id),
    FOREIGN KEY (tenant_id, actor) REFERENCES society_membership(tenant_id, id)
);
CREATE INDEX asset_event_history ON asset_event (tenant_id, asset_id, occurred_at, id);

DO $$
DECLARE asset_table text;
BEGIN
    FOREACH asset_table IN ARRAY ARRAY['asset_category', 'asset', 'asset_event'] LOOP
        EXECUTE format('ALTER TABLE %1$s ENABLE ROW LEVEL SECURITY', asset_table);
        EXECUTE format('ALTER TABLE %1$s FORCE ROW LEVEL SECURITY', asset_table);
        EXECUTE format($policy$
            CREATE POLICY %1$s_tenant_isolation ON %1$s
                USING (tenant_id = CASE
                    WHEN current_setting('app.tenant_id', true) ~* '^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$'
                    THEN current_setting('app.tenant_id', true)::uuid END)
                WITH CHECK (tenant_id = CASE
                    WHEN current_setting('app.tenant_id', true) ~* '^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$'
                    THEN current_setting('app.tenant_id', true)::uuid END)
            $policy$, asset_table);
    END LOOP;
END $$;

-- No DELETE anywhere, and no UPDATE on events.
GRANT SELECT, INSERT ON asset_category, asset, asset_event TO "${app_runtime_role}";
GRANT UPDATE (parent_asset_id, category_id, name, make, model, serial_no, location_label, vendor_id,
    amc_contract_id, purchased_on, purchase_cost_minor, warranty_until, depreciation_rate_bps,
    fixed_asset_account_id, status, retired_on, version) ON asset TO "${app_runtime_role}";

-- A retired asset is final, and every change moves the version on by one.
CREATE FUNCTION guard_asset_update() RETURNS trigger LANGUAGE plpgsql
SET search_path = pg_catalog, public AS $$
BEGIN
    IF OLD.status = 'RETIRED' THEN
        RAISE EXCEPTION 'a retired asset cannot change' USING ERRCODE = '23514';
    END IF;
    IF NEW.version <> OLD.version + 1 THEN
        RAISE EXCEPTION 'an asset change must advance its version by one' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END $$;
CREATE TRIGGER asset_update BEFORE UPDATE ON asset FOR EACH ROW EXECUTE FUNCTION guard_asset_update();
