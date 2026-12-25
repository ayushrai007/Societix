-- SOC-126: vehicles registered to a unit, and the access tags issued for them.
-- A registration number is personal data: lists for guards show it masked.
CREATE TABLE vehicle (
    tenant_id UUID NOT NULL REFERENCES society(id),
    id UUID NOT NULL,
    unit_id UUID NOT NULL,
    owner_membership_id UUID,
    -- Upper case letters and digits only, so "MH 12 ab-1234" and "MH12AB1234" are one vehicle.
    registration_no_normalised TEXT NOT NULL CHECK (registration_no_normalised ~ '^[A-Z0-9]{4,12}$'),
    registration_display TEXT NOT NULL CHECK (length(registration_display) BETWEEN 4 AND 20),
    kind TEXT NOT NULL CHECK (kind IN ('TWO_WHEELER', 'FOUR_WHEELER', 'EV_FOUR_WHEELER', 'OTHER')),
    make_model TEXT CHECK (length(make_model) BETWEEN 1 AND 80),
    status TEXT NOT NULL DEFAULT 'ACTIVE' CHECK (status IN ('ACTIVE', 'RETIRED')),
    -- From registration until it is retired; open-ended while ACTIVE.
    valid_during TSTZRANGE NOT NULL DEFAULT tstzrange(clock_timestamp(), NULL),
    registered_by UUID NOT NULL,
    PRIMARY KEY (tenant_id, id),
    FOREIGN KEY (tenant_id, unit_id) REFERENCES society_unit(tenant_id, id),
    FOREIGN KEY (tenant_id, owner_membership_id) REFERENCES society_membership(tenant_id, id),
    FOREIGN KEY (tenant_id, registered_by) REFERENCES society_membership(tenant_id, id),
    CHECK (NOT isempty(valid_during) AND lower(valid_during) IS NOT NULL),
    CHECK ((status = 'RETIRED') = (upper(valid_during) IS NOT NULL))
);
-- A retired vehicle frees its number, so a sold car can be registered by its new owner.
CREATE UNIQUE INDEX vehicle_active_registration ON vehicle (tenant_id, registration_no_normalised)
    WHERE status = 'ACTIVE';
CREATE INDEX vehicle_unit ON vehicle (tenant_id, unit_id) WHERE status = 'ACTIVE';

CREATE TABLE vehicle_tag (
    tenant_id UUID NOT NULL REFERENCES society(id),
    id UUID NOT NULL,
    vehicle_id UUID NOT NULL,
    kind TEXT NOT NULL CHECK (kind IN ('RFID', 'FASTAG', 'STICKER')),
    -- SHA-256 of the society, the kind and the tag reference. The reference itself is never stored.
    tag_ref_hash TEXT NOT NULL CHECK (tag_ref_hash ~ '^[0-9a-f]{64}$'),
    issued_on DATE NOT NULL,
    returned_on DATE,
    issued_by UUID NOT NULL,
    PRIMARY KEY (tenant_id, id),
    FOREIGN KEY (tenant_id, vehicle_id) REFERENCES vehicle(tenant_id, id),
    FOREIGN KEY (tenant_id, issued_by) REFERENCES society_membership(tenant_id, id),
    CHECK (returned_on IS NULL OR returned_on >= issued_on)
);
-- One tag is on one vehicle at a time.
CREATE UNIQUE INDEX vehicle_tag_in_use ON vehicle_tag (tenant_id, kind, tag_ref_hash) WHERE returned_on IS NULL;
CREATE INDEX vehicle_tag_vehicle ON vehicle_tag (tenant_id, vehicle_id);

ALTER TABLE vehicle ENABLE ROW LEVEL SECURITY;
ALTER TABLE vehicle FORCE ROW LEVEL SECURITY;
ALTER TABLE vehicle_tag ENABLE ROW LEVEL SECURITY;
ALTER TABLE vehicle_tag FORCE ROW LEVEL SECURITY;
CREATE POLICY vehicle_tenant_isolation ON vehicle
    USING (tenant_id = CASE
        WHEN current_setting('app.tenant_id', true) ~* '^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$'
        THEN current_setting('app.tenant_id', true)::uuid END)
    WITH CHECK (tenant_id = CASE
        WHEN current_setting('app.tenant_id', true) ~* '^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$'
        THEN current_setting('app.tenant_id', true)::uuid END);
CREATE POLICY vehicle_tag_tenant_isolation ON vehicle_tag
    USING (tenant_id = CASE
        WHEN current_setting('app.tenant_id', true) ~* '^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$'
        THEN current_setting('app.tenant_id', true)::uuid END)
    WITH CHECK (tenant_id = CASE
        WHEN current_setting('app.tenant_id', true) ~* '^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$'
        THEN current_setting('app.tenant_id', true)::uuid END);

-- Retire rather than delete: history survives for parking and disputes.
GRANT SELECT, INSERT ON vehicle, vehicle_tag TO "${app_runtime_role}";
GRANT UPDATE (status, valid_during) ON vehicle TO "${app_runtime_role}";
GRANT UPDATE (returned_on) ON vehicle_tag TO "${app_runtime_role}";

CREATE FUNCTION guard_vehicle_retirement() RETURNS trigger LANGUAGE plpgsql
SET search_path = pg_catalog, public AS $$
BEGIN
    IF OLD.status = 'RETIRED' THEN
        RAISE EXCEPTION 'a retired vehicle cannot change' USING ERRCODE = '23514';
    END IF;
    IF NEW.status = 'RETIRED' THEN
        NEW.valid_during := tstzrange(lower(OLD.valid_during),
            greatest(clock_timestamp(), lower(OLD.valid_during) + interval '1 microsecond'));
    ELSE
        NEW.valid_during := OLD.valid_during;
    END IF;
    RETURN NEW;
END $$;
CREATE TRIGGER vehicle_retirement BEFORE UPDATE ON vehicle
    FOR EACH ROW EXECUTE FUNCTION guard_vehicle_retirement();

CREATE FUNCTION guard_vehicle_tag_return() RETURNS trigger LANGUAGE plpgsql
SET search_path = pg_catalog, public AS $$
BEGIN
    IF OLD.returned_on IS NOT NULL THEN
        RAISE EXCEPTION 'a returned tag cannot change' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END $$;
CREATE TRIGGER vehicle_tag_return BEFORE UPDATE ON vehicle_tag
    FOR EACH ROW EXECUTE FUNCTION guard_vehicle_tag_return();
