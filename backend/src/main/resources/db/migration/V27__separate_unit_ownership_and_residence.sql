-- SOC-17: owning a unit, living in it and being a society member are separate facts (RES-03).

-- Dated ownership with shares in basis points (10000 = 100%). Co-owners' active shares sum to at most
-- 10000. A member may own several units.
CREATE TABLE unit_ownership (
    id UUID PRIMARY KEY,
    tenant_id UUID NOT NULL,
    unit_id UUID NOT NULL,
    membership_id UUID NOT NULL,
    share_basis_points INTEGER NOT NULL CHECK (share_basis_points BETWEEN 1 AND 10000),
    starts_on DATE NOT NULL,
    ends_on DATE,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    FOREIGN KEY (tenant_id, unit_id) REFERENCES society_unit(tenant_id, id),
    FOREIGN KEY (tenant_id, membership_id) REFERENCES society_membership(tenant_id, id),
    CHECK (ends_on IS NULL OR ends_on >= starts_on)
);
CREATE UNIQUE INDEX unit_ownership_one_active_per_owner
    ON unit_ownership (tenant_id, unit_id, membership_id) WHERE ends_on IS NULL;
CREATE INDEX unit_ownership_active_by_member
    ON unit_ownership (tenant_id, membership_id) WHERE ends_on IS NULL;

CREATE FUNCTION unit_ownership_shares_within_whole() RETURNS trigger
LANGUAGE plpgsql SET search_path = pg_catalog, public AS $$
DECLARE total BIGINT;
BEGIN
    SELECT COALESCE(sum(share_basis_points), 0) INTO total
    FROM unit_ownership
    WHERE tenant_id = NEW.tenant_id AND unit_id = NEW.unit_id AND ends_on IS NULL;
    IF total > 10000 THEN
        RAISE EXCEPTION 'active ownership shares of unit % add up to % basis points, above 10000', NEW.unit_id, total
            USING ERRCODE = 'check_violation';
    END IF;
    RETURN NULL;
END $$;

CREATE CONSTRAINT TRIGGER unit_ownership_shares AFTER INSERT OR UPDATE ON unit_ownership
    DEFERRABLE INITIALLY IMMEDIATE
    FOR EACH ROW EXECUTE FUNCTION unit_ownership_shares_within_whole();

-- Residence: wider relationships, calendar move dates, and one active stay per (unit, member) so a
-- member can live in or look after more than one unit.
-- The backfills below run as the table owner. Forced RLS would hide every row from it, so it is lifted
-- for this transaction only and restored at the end; Flyway runs the migration in one transaction.
ALTER TABLE unit_occupancy NO FORCE ROW LEVEL SECURITY;

ALTER TABLE unit_occupancy DROP CONSTRAINT unit_occupancy_relationship_check;
ALTER TABLE unit_occupancy ALTER COLUMN relationship TYPE VARCHAR(16);
UPDATE unit_occupancy SET relationship = 'OWNER_RESIDENT' WHERE relationship = 'OWNER';
ALTER TABLE unit_occupancy ADD CONSTRAINT unit_occupancy_relationship_check
    CHECK (relationship IN ('OWNER_RESIDENT', 'TENANT', 'FAMILY', 'CARETAKER'));

-- Move dates are society-local calendar dates. Every society so far is in Asia/Kolkata.
ALTER TABLE unit_occupancy ADD COLUMN moved_in_on DATE;
ALTER TABLE unit_occupancy ADD COLUMN moved_out_on DATE;
UPDATE unit_occupancy
SET moved_in_on = (started_at AT TIME ZONE 'Asia/Kolkata')::date,
    moved_out_on = (ended_at AT TIME ZONE 'Asia/Kolkata')::date;
ALTER TABLE unit_occupancy ALTER COLUMN moved_in_on SET NOT NULL;
ALTER TABLE unit_occupancy ALTER COLUMN moved_in_on SET DEFAULT (now() AT TIME ZONE 'Asia/Kolkata')::date;
ALTER TABLE unit_occupancy ADD CONSTRAINT unit_occupancy_move_dates
    CHECK ((ended_at IS NULL) = (moved_out_on IS NULL) AND (moved_out_on IS NULL OR moved_out_on >= moved_in_on));

DROP INDEX society_unit_occupancy_one_active_membership;
CREATE UNIQUE INDEX unit_occupancy_one_active_per_unit_member
    ON unit_occupancy (tenant_id, unit_id, membership_id) WHERE ended_at IS NULL;
CREATE INDEX unit_occupancy_active_by_member
    ON unit_occupancy (tenant_id, membership_id) WHERE ended_at IS NULL;

-- Every owner who lived in a unit owned it: give each such stay an ownership row with the same dates.
-- Owners living in a unit at the same time share it equally; the first takes any remainder.
INSERT INTO unit_ownership (id, tenant_id, unit_id, membership_id, share_basis_points, starts_on, ends_on)
SELECT gen_random_uuid(), o.tenant_id, o.unit_id, o.membership_id,
       CASE WHEN o.ended_at IS NOT NULL THEN 10000
            ELSE 10000 / o.active_owners
                 + CASE WHEN o.active_rank = 1 THEN 10000 % o.active_owners ELSE 0 END
       END,
       o.moved_in_on, o.moved_out_on
FROM (
    SELECT uo.*,
           count(*) FILTER (WHERE uo.ended_at IS NULL)
               OVER (PARTITION BY uo.tenant_id, uo.unit_id) AS active_owners,
           row_number() OVER (PARTITION BY uo.tenant_id, uo.unit_id, uo.ended_at IS NULL
                              ORDER BY uo.started_at, uo.id) AS active_rank
    FROM unit_occupancy uo
    WHERE uo.relationship = 'OWNER_RESIDENT'
) o;

ALTER TABLE unit_occupancy FORCE ROW LEVEL SECURITY;

-- Applications: family members and caretakers apply to an existing unit.
ALTER TABLE unit_application DROP CONSTRAINT unit_application_relationship_check;
ALTER TABLE unit_application ALTER COLUMN relationship TYPE VARCHAR(16);
ALTER TABLE unit_application ADD CONSTRAINT unit_application_relationship_check
    CHECK (relationship IN ('OWNER', 'TENANT', 'FAMILY', 'CARETAKER'));
ALTER TABLE unit_application ADD CONSTRAINT unit_application_household_needs_unit
    CHECK (relationship IN ('OWNER', 'TENANT') OR unit_id IS NOT NULL);

ALTER TABLE unit_ownership ENABLE ROW LEVEL SECURITY;
ALTER TABLE unit_ownership FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation ON unit_ownership USING (
    tenant_id = CASE
        WHEN current_setting('app.tenant_id', true) ~* '^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$'
        THEN current_setting('app.tenant_id', true)::uuid ELSE NULL::uuid END
) WITH CHECK (
    tenant_id = CASE
        WHEN current_setting('app.tenant_id', true) ~* '^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$'
        THEN current_setting('app.tenant_id', true)::uuid ELSE NULL::uuid END
);
GRANT SELECT, INSERT ON unit_ownership TO "${app_runtime_role}";
GRANT UPDATE (ends_on) ON unit_ownership TO "${app_runtime_role}";
