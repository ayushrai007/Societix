-- SOC-168 follow-up: who may confirm minutes. [Decided 2026-12-26] The Secretary names the committee
-- members who may confirm a meeting's minutes, themselves among them or not: a society default, and a
-- list for one minutes record that replaces the default while that record is a draft. Each change is a
-- new numbered list, so the history of who was named stays. An empty list clears its scope: an empty
-- record list follows the default, and an empty default (or none) keeps V57's rule, under which the
-- Secretary confirms. A named confirmer must hold a committee role when named and when confirming.
-- Stacked on V57 (#93); merges after V63.

CREATE TABLE governance_minutes_confirmers (
    tenant_id UUID NOT NULL REFERENCES society(id),
    id UUID NOT NULL,
    -- NULL for the society default; otherwise the minutes record whose own list this is.
    minutes_id UUID,
    -- 1 for a scope's first list, then one more with each change: the expectedVersion of the next change.
    version BIGINT NOT NULL CHECK (version > 0),
    membership_ids UUID[] NOT NULL CHECK (cardinality(membership_ids) <= 20
        AND (cardinality(membership_ids) = 0 OR array_ndims(membership_ids) = 1)
        AND array_position(membership_ids, NULL) IS NULL),
    named_by UUID NOT NULL,
    named_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    PRIMARY KEY (tenant_id, id),
    UNIQUE NULLS NOT DISTINCT (tenant_id, minutes_id, version),
    FOREIGN KEY (tenant_id, minutes_id) REFERENCES governance_minutes(tenant_id, id),
    FOREIGN KEY (tenant_id, named_by) REFERENCES society_membership(tenant_id, id)
);

ALTER TABLE governance_minutes_confirmers ENABLE ROW LEVEL SECURITY;
ALTER TABLE governance_minutes_confirmers FORCE ROW LEVEL SECURITY;
CREATE POLICY governance_minutes_confirmers_tenant_isolation ON governance_minutes_confirmers
    USING (tenant_id = CASE
        WHEN current_setting('app.tenant_id', true) ~* '^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$'
        THEN current_setting('app.tenant_id', true)::uuid END)
    WITH CHECK (tenant_id = CASE
        WHEN current_setting('app.tenant_id', true) ~* '^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$'
        THEN current_setting('app.tenant_id', true)::uuid END);

-- Lists are append-only: the runtime role only reads and adds them.
GRANT SELECT, INSERT (tenant_id, id, minutes_id, version, membership_ids, named_by)
    ON governance_minutes_confirmers TO "${app_runtime_role}";
CREATE TRIGGER governance_minutes_confirmers_append_only
    BEFORE UPDATE OR DELETE OR TRUNCATE ON governance_minutes_confirmers
    FOR EACH STATEMENT EXECUTE FUNCTION reject_governance_minutes_change();

-- A new list is its scope's next version and names distinct approved committee members of the society.
-- A record's list is taken only while the record is a draft: its row is locked first, so the list and a
-- circulation or confirmation of the record never interleave. A default change takes the society's
-- confirmers lock (the advisory lock on 'governance_minutes_confirmers:' and the tenant id, the key
-- MinutesRepository.lockSocietyConfirmers takes) alone; every confirmation holds it shared until it
-- commits, whether it comes through the service or straight to the table (below).
--
-- Lock order, the same on every path: a minutes row, then the society's confirmers lock. A direct
-- UPDATE of a minutes row holds the row when the confirmer trigger takes the lock; the service locks the
-- row FOR UPDATE first too (MinutesService.confirm), then the lock. A default change takes only the lock
-- (a default list has no record), and a record's own list takes only its row, so no path holds the lock
-- while it waits for a minutes row.
CREATE FUNCTION guard_governance_minutes_confirmers() RETURNS trigger LANGUAGE plpgsql
SET search_path = pg_catalog, public AS $$
DECLARE
    minutes_status text;
    newest bigint;
BEGIN
    IF NEW.minutes_id IS NULL THEN
        PERFORM pg_advisory_xact_lock(hashtextextended('governance_minutes_confirmers:' || NEW.tenant_id::text, 0));
    ELSE
        SELECT status INTO minutes_status FROM public.governance_minutes
        WHERE tenant_id = NEW.tenant_id AND id = NEW.minutes_id FOR UPDATE;
        IF minutes_status = 'CONFIRMED' THEN
            RAISE EXCEPTION 'confirmed minutes cannot change' USING ERRCODE = '23514';
        END IF;
        IF minutes_status IS DISTINCT FROM 'DRAFT' THEN
            RAISE EXCEPTION 'confirmers of minutes are named while the minutes are a draft' USING ERRCODE = '23514';
        END IF;
    END IF;
    SELECT max(version) INTO newest FROM public.governance_minutes_confirmers
    WHERE tenant_id = NEW.tenant_id AND minutes_id IS NOT DISTINCT FROM NEW.minutes_id;
    IF NEW.version <> coalesce(newest, 0) + 1 THEN
        RAISE EXCEPTION 'a confirmers list must follow the newest list' USING ERRCODE = '23514';
    END IF;
    IF cardinality(NEW.membership_ids) <> (SELECT count(DISTINCT m) FROM unnest(NEW.membership_ids) AS m) THEN
        RAISE EXCEPTION 'a confirmers list names each member once' USING ERRCODE = '23514';
    END IF;
    IF EXISTS (
            SELECT 1 FROM unnest(NEW.membership_ids) AS named(id)
            WHERE NOT EXISTS (
                SELECT 1 FROM public.society_membership sm
                WHERE sm.tenant_id = NEW.tenant_id AND sm.id = named.id AND sm.status = 'APPROVED'
                    AND sm.roles ?| ARRAY['SECRETARY', 'TREASURER', 'COMMITTEE_MEMBER'])) THEN
        RAISE EXCEPTION 'confirmers of minutes are approved committee members' USING ERRCODE = '23514';
    END IF;
    NEW.named_at := clock_timestamp();
    RETURN NEW;
END $$;
CREATE TRIGGER governance_minutes_confirmers_insert BEFORE INSERT ON governance_minutes_confirmers
    FOR EACH ROW EXECUTE FUNCTION guard_governance_minutes_confirmers();

-- Minutes are confirmed by a member named in the record's newest non-empty list, else in the society's,
-- who holds a committee role at that moment; with neither, by a member who holds the SECRETARY role.
-- This runs after V57's guard (triggers fire in name order), which keeps the state machine.
--
-- The default is read only after taking the society's confirmers lock shared, as the service does, so a
-- confirmation written straight to the table is serialized with a change of the default too: it waits
-- for an uncommitted change and then reads it (each statement here reads what has committed by then,
-- under READ COMMITTED), or a change waits for it to commit. Through the service the lock is already
-- held, and taking it again changes nothing.
CREATE FUNCTION guard_governance_minutes_confirmer() RETURNS trigger LANGUAGE plpgsql
SET search_path = pg_catalog, public AS $$
DECLARE named uuid[];
BEGIN
    PERFORM pg_advisory_xact_lock_shared(hashtextextended('governance_minutes_confirmers:' || NEW.tenant_id::text, 0));
    SELECT membership_ids INTO named FROM public.governance_minutes_confirmers
    WHERE tenant_id = NEW.tenant_id AND minutes_id = NEW.id ORDER BY version DESC LIMIT 1;
    IF coalesce(cardinality(named), 0) = 0 THEN
        SELECT membership_ids INTO named FROM public.governance_minutes_confirmers
        WHERE tenant_id = NEW.tenant_id AND minutes_id IS NULL ORDER BY version DESC LIMIT 1;
    END IF;
    IF coalesce(cardinality(named), 0) > 0 THEN
        IF NOT (NEW.confirmed_by = ANY (named)) OR NOT EXISTS (
                SELECT 1 FROM public.society_membership sm
                WHERE sm.tenant_id = NEW.tenant_id AND sm.id = NEW.confirmed_by AND sm.status = 'APPROVED'
                    AND sm.roles ?| ARRAY['SECRETARY', 'TREASURER', 'COMMITTEE_MEMBER']) THEN
            RAISE EXCEPTION 'minutes are confirmed by a committee member named to confirm them'
                USING ERRCODE = '23514';
        END IF;
    ELSIF NOT EXISTS (
            SELECT 1 FROM public.society_membership sm
            WHERE sm.tenant_id = NEW.tenant_id AND sm.id = NEW.confirmed_by AND sm.status = 'APPROVED'
                AND sm.roles ? 'SECRETARY') THEN
        RAISE EXCEPTION 'with no one named, minutes are confirmed by the Secretary' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END $$;
CREATE TRIGGER governance_minutes_named_confirmer BEFORE UPDATE ON governance_minutes
    FOR EACH ROW WHEN (NEW.status = 'CONFIRMED' AND OLD.status IS DISTINCT FROM 'CONFIRMED')
    EXECUTE FUNCTION guard_governance_minutes_confirmer();

-- Each new list goes to the audit chain; the existing allow-list is kept.
DO $$
DECLARE existing_check TEXT;
BEGIN
    SELECT pg_get_expr(conbin, conrelid) INTO STRICT existing_check
    FROM pg_constraint
    WHERE conrelid = 'public.audit_log'::regclass AND conname = 'audit_log_action_check';
    ALTER TABLE audit_log DROP CONSTRAINT audit_log_action_check;
    EXECUTE format('ALTER TABLE audit_log ADD CONSTRAINT audit_log_action_check CHECK ((%s) OR action IN (%L))',
        existing_check, 'MINUTES_CONFIRMERS_NAMED');
END $$;
