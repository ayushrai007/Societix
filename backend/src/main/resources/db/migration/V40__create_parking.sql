-- SOC-127: parking areas, their slots, and dated allotments of a slot to a unit.
-- Nothing is deleted: areas and slots are retired and allotments are released, so history survives.
CREATE TABLE parking_area (
    tenant_id UUID NOT NULL REFERENCES society(id),
    id UUID NOT NULL,
    name TEXT NOT NULL CHECK (length(btrim(name)) BETWEEN 1 AND 80),
    kind TEXT NOT NULL CHECK (kind IN ('RESIDENT', 'VISITOR')),
    covered BOOLEAN NOT NULL DEFAULT false,
    active BOOLEAN NOT NULL DEFAULT true,
    created_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    PRIMARY KEY (tenant_id, id),
    UNIQUE (tenant_id, name)
);

CREATE TABLE parking_slot (
    tenant_id UUID NOT NULL REFERENCES society(id),
    id UUID NOT NULL,
    area_id UUID NOT NULL,
    label TEXT NOT NULL CHECK (length(btrim(label)) BETWEEN 1 AND 40),
    vehicle_kind TEXT NOT NULL CHECK (vehicle_kind IN ('TWO_WHEELER', 'FOUR_WHEELER', 'EV_FOUR_WHEELER', 'OTHER')),
    -- One vehicle per slot. The column exists for a later stacked or shared slot; the allotment
    -- exclusion constraint below would have to change with it.
    capacity INTEGER NOT NULL DEFAULT 1 CHECK (capacity = 1),
    status TEXT NOT NULL DEFAULT 'ACTIVE' CHECK (status IN ('ACTIVE', 'RETIRED')),
    PRIMARY KEY (tenant_id, id),
    UNIQUE (tenant_id, area_id, label),
    FOREIGN KEY (tenant_id, area_id) REFERENCES parking_area(tenant_id, id)
);

CREATE TABLE parking_allotment (
    tenant_id UUID NOT NULL REFERENCES society(id),
    id UUID NOT NULL,
    slot_id UUID NOT NULL,
    unit_id UUID NOT NULL,
    vehicle_id UUID,
    -- Half-open dates: the slot is the unit's from the first day up to, not including, the last.
    valid_during DATERANGE NOT NULL CHECK (NOT isempty(valid_during) AND lower(valid_during) IS NOT NULL),
    cancelled BOOLEAN NOT NULL DEFAULT false,
    allotted_by UUID NOT NULL,
    allotted_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    released_by UUID,
    released_at TIMESTAMPTZ,
    PRIMARY KEY (tenant_id, id),
    FOREIGN KEY (tenant_id, slot_id) REFERENCES parking_slot(tenant_id, id),
    FOREIGN KEY (tenant_id, unit_id) REFERENCES society_unit(tenant_id, id),
    FOREIGN KEY (tenant_id, vehicle_id) REFERENCES vehicle(tenant_id, id),
    FOREIGN KEY (tenant_id, allotted_by) REFERENCES society_membership(tenant_id, id),
    FOREIGN KEY (tenant_id, released_by) REFERENCES society_membership(tenant_id, id),
    CHECK ((released_by IS NULL) = (released_at IS NULL)),
    CHECK (NOT cancelled OR released_at IS NOT NULL),
    -- The database, not the application, refuses two allotments of one slot for the same day.
    CONSTRAINT parking_allotment_no_overlap
        EXCLUDE USING gist (tenant_id WITH =, slot_id WITH =, valid_during WITH &&) WHERE (NOT cancelled)
);
CREATE INDEX parking_allotment_unit ON parking_allotment (tenant_id, unit_id);

CREATE INDEX parking_allotment_page ON parking_allotment (tenant_id, lower(valid_during) DESC, id DESC);

ALTER TABLE parking_area ENABLE ROW LEVEL SECURITY;
ALTER TABLE parking_area FORCE ROW LEVEL SECURITY;
ALTER TABLE parking_slot ENABLE ROW LEVEL SECURITY;
ALTER TABLE parking_slot FORCE ROW LEVEL SECURITY;
ALTER TABLE parking_allotment ENABLE ROW LEVEL SECURITY;
ALTER TABLE parking_allotment FORCE ROW LEVEL SECURITY;
DO $$
DECLARE parking_table text;
BEGIN
    FOREACH parking_table IN ARRAY ARRAY['parking_area', 'parking_slot', 'parking_allotment'] LOOP
        EXECUTE format($policy$
            CREATE POLICY %1$s_tenant_isolation ON %1$s
                USING (tenant_id = CASE
                    WHEN current_setting('app.tenant_id', true) ~* '^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$'
                    THEN current_setting('app.tenant_id', true)::uuid END)
                WITH CHECK (tenant_id = CASE
                    WHEN current_setting('app.tenant_id', true) ~* '^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$'
                    THEN current_setting('app.tenant_id', true)::uuid END)
            $policy$, parking_table);
    END LOOP;
END $$;

GRANT SELECT, INSERT ON parking_area, parking_slot, parking_allotment TO "${app_runtime_role}";
GRANT UPDATE (active) ON parking_area TO "${app_runtime_role}";
GRANT UPDATE (status) ON parking_slot TO "${app_runtime_role}";
GRANT UPDATE (valid_during, cancelled, released_by, released_at) ON parking_allotment TO "${app_runtime_role}";

-- An allotment is released once. Releasing can only shorten it, never move or extend it.
CREATE FUNCTION guard_parking_allotment_release() RETURNS trigger LANGUAGE plpgsql
SET search_path = pg_catalog, public AS $$
BEGIN
    IF OLD.released_at IS NOT NULL THEN
        RAISE EXCEPTION 'a released allotment cannot change' USING ERRCODE = '23514';
    END IF;
    IF NEW.released_by IS NULL OR lower(NEW.valid_during) <> lower(OLD.valid_during)
            OR NOT (NEW.valid_during <@ OLD.valid_during) THEN
        RAISE EXCEPTION 'an allotment can only be released' USING ERRCODE = '23514';
    END IF;
    NEW.released_at := clock_timestamp();
    RETURN NEW;
END $$;
CREATE TRIGGER parking_allotment_release BEFORE UPDATE ON parking_allotment
    FOR EACH ROW EXECUTE FUNCTION guard_parking_allotment_release();

-- Retirement is one-way.
CREATE FUNCTION guard_parking_area_retirement() RETURNS trigger LANGUAGE plpgsql
SET search_path = pg_catalog, public AS $$
BEGIN
    IF NOT OLD.active AND NEW.active THEN
        RAISE EXCEPTION 'a retired parking area cannot be reopened' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END $$;
CREATE TRIGGER parking_area_retirement BEFORE UPDATE ON parking_area
    FOR EACH ROW EXECUTE FUNCTION guard_parking_area_retirement();

CREATE FUNCTION guard_parking_slot_retirement() RETURNS trigger LANGUAGE plpgsql
SET search_path = pg_catalog, public AS $$
BEGIN
    IF OLD.status = 'RETIRED' AND NEW.status <> 'RETIRED' THEN
        RAISE EXCEPTION 'a retired parking slot cannot be reopened' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END $$;
CREATE TRIGGER parking_slot_retirement BEFORE UPDATE ON parking_slot
    FOR EACH ROW EXECUTE FUNCTION guard_parking_slot_retirement();
