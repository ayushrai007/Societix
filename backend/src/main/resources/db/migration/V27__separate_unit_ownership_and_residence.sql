-- SOC-17: owning a unit, living in it and being a society member are separate facts (RES-03).

-- Dated ownership with shares in basis points (10000 = 100%). Co-owners' active shares sum to at most
-- 10000. A member may own several units. A NULL share is unknown: the old records could not say it, and
-- only the Secretary sets it (PUT /units/{id}/owners/shares). `origin` says where the row came from:
-- RECORDED by the Secretary or an approval, or LEGACY_RESIDENCE when the backfill took it, dates and all,
-- from an owner's stay in the unit (the stay's end may not be when the ownership ended). A
-- LEGACY_RESIDENCE row is unverified until the Secretary confirms it (confirmed_at); until then it does
-- not let the owner vote (SOC-19).
CREATE TABLE unit_ownership (
    id UUID PRIMARY KEY,
    tenant_id UUID NOT NULL,
    unit_id UUID NOT NULL,
    membership_id UUID NOT NULL,
    share_basis_points INTEGER CHECK (share_basis_points BETWEEN 1 AND 10000),
    origin VARCHAR(24) NOT NULL DEFAULT 'RECORDED' CHECK (origin IN ('RECORDED', 'LEGACY_RESIDENCE')),
    starts_on DATE NOT NULL,
    ends_on DATE,
    confirmed_at TIMESTAMPTZ,
    confirmed_by VARCHAR(128),
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    FOREIGN KEY (tenant_id, unit_id) REFERENCES society_unit(tenant_id, id),
    FOREIGN KEY (tenant_id, membership_id) REFERENCES society_membership(tenant_id, id),
    CHECK (ends_on IS NULL OR ends_on >= starts_on),
    CHECK (confirmed_at IS NULL OR origin = 'LEGACY_RESIDENCE'),
    CHECK ((confirmed_at IS NULL) = (confirmed_by IS NULL))
);
CREATE UNIQUE INDEX unit_ownership_one_active_per_owner
    ON unit_ownership (tenant_id, unit_id, membership_id) WHERE ends_on IS NULL;
CREATE INDEX unit_ownership_active_by_member
    ON unit_ownership (tenant_id, membership_id) WHERE ends_on IS NULL;

-- The known shares of a unit's rows in effect on any one day add up to at most 10000. A row is in effect
-- on [starts_on, ends_on). Within the changed row's dates the total only rises where a row starts, so the
-- check looks at the row's own start and every later start inside its dates.
CREATE FUNCTION unit_ownership_shares_within_whole() RETURNS trigger
LANGUAGE plpgsql SET search_path = pg_catalog, public AS $$
DECLARE over_on DATE; total BIGINT;
BEGIN
    -- One check per unit at a time: two transactions that each add a share cannot both pass on totals
    -- that leave out the other's uncommitted row. Under READ COMMITTED the query below then sees the
    -- other's committed rows.
    PERFORM pg_advisory_xact_lock(hashtextextended('societix.unit-ownership:' || NEW.tenant_id || ':' || NEW.unit_id, 0));
    SELECT day, day_total INTO over_on, total
    FROM (
        SELECT boundary.day,
               (SELECT COALESCE(sum(o.share_basis_points), 0) FROM unit_ownership o
                WHERE o.tenant_id = NEW.tenant_id AND o.unit_id = NEW.unit_id
                  AND o.starts_on <= boundary.day AND (o.ends_on IS NULL OR o.ends_on > boundary.day)) AS day_total
        FROM (SELECT NEW.starts_on AS day
              UNION
              SELECT o.starts_on FROM unit_ownership o
              WHERE o.tenant_id = NEW.tenant_id AND o.unit_id = NEW.unit_id
                AND o.starts_on > NEW.starts_on AND (NEW.ends_on IS NULL OR o.starts_on < NEW.ends_on)) boundary
    ) totals
    WHERE day_total > 10000
    ORDER BY day
    LIMIT 1;
    IF over_on IS NOT NULL THEN
        RAISE EXCEPTION 'ownership shares of unit % add up to % basis points on %, above 10000', NEW.unit_id, total, over_on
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
-- The old records hold no shares. A stay that no other owner's stay of the unit overlaps was the sole
-- owner's, so it is 10000. Where owners' stays overlap, any split would be a guess, and a guess could put
-- a past date above 10000 or misstate billing and voting, so those shares stay unknown (NULL) until the
-- Secretary records them. Dates are [moved_in_on, moved_out_on): a stay ending the day the next begins
-- does not overlap it.
INSERT INTO unit_ownership (id, tenant_id, unit_id, membership_id, share_basis_points, starts_on, ends_on, origin)
SELECT gen_random_uuid(), uo.tenant_id, uo.unit_id, uo.membership_id,
       CASE WHEN EXISTS (
                SELECT 1 FROM unit_occupancy other
                WHERE other.tenant_id = uo.tenant_id AND other.unit_id = uo.unit_id AND other.id <> uo.id
                  AND other.relationship = 'OWNER_RESIDENT'
                  AND daterange(other.moved_in_on, other.moved_out_on, '[)')
                      && daterange(uo.moved_in_on, uo.moved_out_on, '[)'))
            THEN NULL ELSE 10000 END,
       uo.moved_in_on, uo.moved_out_on, 'LEGACY_RESIDENCE'
FROM unit_occupancy uo
WHERE uo.relationship = 'OWNER_RESIDENT';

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
GRANT UPDATE (ends_on, confirmed_at, confirmed_by) ON unit_ownership TO "${app_runtime_role}";
COMMENT ON COLUMN unit_ownership.share_basis_points IS
    'Basis points of the unit (10000 = whole); NULL when unknown, set only by the Secretary (SOC-17).';
