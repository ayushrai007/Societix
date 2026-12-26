-- SOC-240: what a society lets its members book (clubhouse, courts, guest rooms), when, and under
-- which rules. Bookings themselves arrive with SOC-241. Slot times are local times of day in the
-- society's time zone (society.timezone); money is in minor units (paise). Nothing is deleted:
-- amenities, units and slot templates are switched off, and a closure is cancelled.
CREATE TABLE amenity (
    tenant_id UUID NOT NULL REFERENCES society(id),
    id UUID NOT NULL,
    name TEXT NOT NULL CHECK (length(btrim(name)) BETWEEN 1 AND 80),
    location TEXT CHECK (length(btrim(location)) BETWEEN 1 AND 120),
    -- EXCLUSIVE: one booking takes the whole slot (of one unit, where the amenity has units).
    -- SHARED_CAPACITY: several bookings share a slot up to its capacity.
    kind TEXT NOT NULL CHECK (kind IN ('EXCLUSIVE', 'SHARED_CAPACITY')),
    active BOOLEAN NOT NULL DEFAULT true,
    version BIGINT NOT NULL DEFAULT 0,
    created_by UUID NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    PRIMARY KEY (tenant_id, id),
    FOREIGN KEY (tenant_id, created_by) REFERENCES society_membership(tenant_id, id)
);
CREATE UNIQUE INDEX amenity_name ON amenity (tenant_id, lower(btrim(name)));

-- A bookable part of an amenity, such as court 1 and court 2.
CREATE TABLE amenity_unit (
    tenant_id UUID NOT NULL REFERENCES society(id),
    id UUID NOT NULL,
    amenity_id UUID NOT NULL,
    label TEXT NOT NULL CHECK (length(btrim(label)) BETWEEN 1 AND 60),
    active BOOLEAN NOT NULL DEFAULT true,
    PRIMARY KEY (tenant_id, id),
    FOREIGN KEY (tenant_id, amenity_id) REFERENCES amenity(tenant_id, id)
);
CREATE UNIQUE INDEX amenity_unit_label ON amenity_unit (tenant_id, amenity_id, lower(btrim(label)));

-- A slot that repeats every week. weekday is 1 (Monday) to 7 (Sunday). A slot ends on the day it
-- starts, and two active slots of one amenity never overlap on the same weekday.
CREATE TABLE amenity_slot_template (
    tenant_id UUID NOT NULL REFERENCES society(id),
    id UUID NOT NULL,
    amenity_id UUID NOT NULL,
    weekday SMALLINT NOT NULL CHECK (weekday BETWEEN 1 AND 7),
    local_start TIME NOT NULL CHECK (date_trunc('minute', local_start) = local_start),
    duration_minutes INTEGER NOT NULL CHECK (duration_minutes BETWEEN 15 AND 1440),
    capacity INTEGER NOT NULL CHECK (capacity BETWEEN 1 AND 1000),
    active BOOLEAN NOT NULL DEFAULT true,
    PRIMARY KEY (tenant_id, id),
    FOREIGN KEY (tenant_id, amenity_id) REFERENCES amenity(tenant_id, id),
    CHECK ((extract(epoch FROM local_start) / 60)::integer + duration_minutes <= 1440),
    EXCLUDE USING gist (
        tenant_id WITH =, amenity_id WITH =, weekday WITH =,
        int4range((extract(epoch FROM local_start) / 60)::integer,
                  (extract(epoch FROM local_start) / 60)::integer + duration_minutes) WITH &&
    ) WHERE (active)
);
CREATE INDEX amenity_slot_template_day ON amenity_slot_template (tenant_id, amenity_id, weekday, local_start);

-- The booking rules of an amenity. A change adds a new version and ends the one before it; a version
-- is never edited, so a booking can keep pointing at the rules it was made under.
CREATE TABLE amenity_policy (
    tenant_id UUID NOT NULL REFERENCES society(id),
    id UUID NOT NULL,
    amenity_id UUID NOT NULL,
    version INTEGER NOT NULL CHECK (version >= 1),
    -- How many days ahead a slot can be booked.
    advance_days INTEGER NOT NULL CHECK (advance_days BETWEEN 0 AND 365),
    -- Bookings one flat may hold in a calendar month; NULL is no limit.
    max_per_unit_per_period INTEGER CHECK (max_per_unit_per_period BETWEEN 1 AND 1000),
    approval_required BOOLEAN NOT NULL,
    fee_minor BIGINT NOT NULL CHECK (fee_minor >= 0),
    deposit_minor BIGINT NOT NULL CHECK (deposit_minor >= 0),
    guest_allowed BOOLEAN NOT NULL,
    guest_fee_minor BIGINT NOT NULL CHECK (guest_fee_minor >= 0),
    -- The gap a flat must leave between two of its bookings.
    cooldown_minutes INTEGER NOT NULL CHECK (cooldown_minutes BETWEEN 0 AND 43200),
    rules_text TEXT CHECK (length(btrim(rules_text)) BETWEEN 1 AND 4000),
    -- The bylaw that allows refusing a member in arrears. NULL: nobody is refused for arrears (DNC-11).
    restriction_bylaw_reference TEXT CHECK (length(btrim(restriction_bylaw_reference)) BETWEEN 1 AND 200),
    valid_during TSTZRANGE NOT NULL CHECK (NOT isempty(valid_during) AND NOT lower_inf(valid_during)),
    created_by UUID NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    PRIMARY KEY (tenant_id, id),
    UNIQUE (tenant_id, amenity_id, version),
    FOREIGN KEY (tenant_id, amenity_id) REFERENCES amenity(tenant_id, id),
    FOREIGN KEY (tenant_id, created_by) REFERENCES society_membership(tenant_id, id),
    CHECK (guest_allowed OR guest_fee_minor = 0),
    -- One version at a time.
    EXCLUDE USING gist (tenant_id WITH =, amenity_id WITH =, valid_during WITH &&)
);

-- A period in which the amenity cannot be used, such as repairs or a society event.
CREATE TABLE amenity_closure (
    tenant_id UUID NOT NULL REFERENCES society(id),
    id UUID NOT NULL,
    amenity_id UUID NOT NULL,
    starts_at TIMESTAMPTZ NOT NULL,
    ends_at TIMESTAMPTZ NOT NULL,
    reason TEXT NOT NULL CHECK (length(btrim(reason)) BETWEEN 1 AND 300),
    cancelled_at TIMESTAMPTZ,
    created_by UUID NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    PRIMARY KEY (tenant_id, id),
    FOREIGN KEY (tenant_id, amenity_id) REFERENCES amenity(tenant_id, id),
    FOREIGN KEY (tenant_id, created_by) REFERENCES society_membership(tenant_id, id),
    CHECK (ends_at > starts_at)
);
CREATE INDEX amenity_closure_period ON amenity_closure (tenant_id, amenity_id, starts_at, ends_at)
    WHERE cancelled_at IS NULL;

DO $$
DECLARE amenity_table text;
BEGIN
    FOREACH amenity_table IN ARRAY ARRAY['amenity', 'amenity_unit', 'amenity_slot_template', 'amenity_policy',
            'amenity_closure'] LOOP
        EXECUTE format('ALTER TABLE %1$s ENABLE ROW LEVEL SECURITY', amenity_table);
        EXECUTE format('ALTER TABLE %1$s FORCE ROW LEVEL SECURITY', amenity_table);
        EXECUTE format($policy$
            CREATE POLICY %1$s_tenant_isolation ON %1$s
                USING (tenant_id = CASE
                    WHEN current_setting('app.tenant_id', true) ~* '^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$'
                    THEN current_setting('app.tenant_id', true)::uuid END)
                WITH CHECK (tenant_id = CASE
                    WHEN current_setting('app.tenant_id', true) ~* '^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$'
                    THEN current_setting('app.tenant_id', true)::uuid END)
            $policy$, amenity_table);
    END LOOP;
END $$;

-- No DELETE anywhere. The kind of an amenity and the contents of a slot or a policy never change.
GRANT SELECT, INSERT ON amenity, amenity_unit, amenity_slot_template, amenity_policy, amenity_closure
    TO "${app_runtime_role}";
GRANT UPDATE (name, location, active, version) ON amenity TO "${app_runtime_role}";
GRANT UPDATE (active) ON amenity_unit, amenity_slot_template TO "${app_runtime_role}";
GRANT UPDATE (valid_during) ON amenity_policy TO "${app_runtime_role}";
GRANT UPDATE (cancelled_at) ON amenity_closure TO "${app_runtime_role}";

-- Every amenity change moves its version on by one.
CREATE FUNCTION guard_amenity_update() RETURNS trigger LANGUAGE plpgsql
SET search_path = pg_catalog, public AS $$
BEGIN
    IF NEW.version <> OLD.version + 1 THEN
        RAISE EXCEPTION 'an amenity change must advance its version by one' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END $$;
CREATE TRIGGER amenity_update BEFORE UPDATE ON amenity FOR EACH ROW EXECUTE FUNCTION guard_amenity_update();

-- The only change to a policy version is ending it, once, from the moment it started.
CREATE FUNCTION guard_amenity_policy_update() RETURNS trigger LANGUAGE plpgsql
SET search_path = pg_catalog, public AS $$
BEGIN
    IF NOT upper_inf(OLD.valid_during) OR upper_inf(NEW.valid_during)
            OR lower(NEW.valid_during) <> lower(OLD.valid_during) THEN
        RAISE EXCEPTION 'a policy version can only be ended, once' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END $$;
CREATE TRIGGER amenity_policy_update BEFORE UPDATE ON amenity_policy
    FOR EACH ROW EXECUTE FUNCTION guard_amenity_policy_update();

-- A closure is cancelled once and stays cancelled.
CREATE FUNCTION guard_amenity_closure_update() RETURNS trigger LANGUAGE plpgsql
SET search_path = pg_catalog, public AS $$
BEGIN
    IF OLD.cancelled_at IS NOT NULL OR NEW.cancelled_at IS NULL THEN
        RAISE EXCEPTION 'a closure is cancelled once' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END $$;
CREATE TRIGGER amenity_closure_update BEFORE UPDATE ON amenity_closure
    FOR EACH ROW EXECUTE FUNCTION guard_amenity_closure_update();
