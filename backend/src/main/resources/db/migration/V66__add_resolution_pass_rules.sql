-- SOC-162 follow-up: pass rules on resolutions and quorum for e-votes, decided by the product owner on
-- 2026-12-26. Stacked on V56 (#91); merges after V65.
--
-- Every resolution is binding (polls, SOC-167, are the non-binding kind), so every resolution has a pass
-- rule, chosen when it is put and frozen with it. A resolution is therefore a motion: its options are, in
-- order, for (0), against (1) and, optionally, abstain (2).
--   SIMPLE_MAJORITY   the rule holds when for > against. Abstentions are not votes cast; a tie fails.
--   SPECIAL_MAJORITY  the rule holds when base > 0 and for * denominator >= numerator * base, the fraction
--                     being above one half and at most one, so a tie fails. The base is VOTES_CAST
--                     (for + against) or ROLL_WEIGHT (the frozen roll's whole weight).
-- A resolution also needs quorum. Its quorum is the meeting's (SOC-161, V48: the frozen roll's
-- quorum_required, the Maharashtra default or the Secretary's number), copied onto the resolution when it is
-- put and frozen with it. The turnout is the weight of every ballot cast, abstentions included (it equals
-- the participation weight). Quorum is met when roll weight > 0 and turnout >= quorum_required.
-- PASSED needs the rule to hold AND quorum to be met; otherwise FAILED. The tally stores the outcome, and the
-- database checks it against the rule, the quorum and the totals.
--
-- Resolutions put before this migration (V56 may already hold them, open or closed and tallied) are carried
-- forward as they are. V56 took no rule, so none is invented for them, and no quorum or outcome either:
--   * before_pass_rules marks them. Only this migration can set it: a trigger refuses it on every insert and
--     refuses any change to it, for the owner too.
--   * They keep their options (2 to 10), window, ballots, totals and tally, and have NULL pass_rule, pass_base,
--     fraction, quorum_required and outcome. An open one still takes ballots and closes, giving totals only.
--   * For every other row the rule, the quorum and the outcome are as required as if the columns were NOT NULL.
--
-- The marking is ADD COLUMN ... DEFAULT true followed by SET DEFAULT false, not an UPDATE. PostgreSQL gives every
-- existing row the first default, whoever runs it: it reads no row through forced RLS (which would hide them all
-- from an owner that is not a superuser) and fires no trigger (V56's guard refuses any update but a close, and a
-- tally is append-only). So neither RLS nor a trigger is lifted. Both statements hold the table's exclusive lock
-- to the end of the migration's transaction, so no row can be put in between.

ALTER TABLE governance_resolution
    ADD COLUMN before_pass_rules boolean NOT NULL DEFAULT true,
    ADD COLUMN pass_rule        varchar(16) CHECK (pass_rule IN ('SIMPLE_MAJORITY', 'SPECIAL_MAJORITY')),
    ADD COLUMN pass_base        varchar(11) CHECK (pass_base IN ('VOTES_CAST', 'ROLL_WEIGHT')),
    ADD COLUMN pass_numerator   integer,
    ADD COLUMN pass_denominator integer,
    ADD COLUMN quorum_required  integer CHECK (quorum_required >= 0);
ALTER TABLE governance_resolution ALTER COLUMN before_pass_rules SET DEFAULT false;

ALTER TABLE governance_resolution
    -- The shape PassRule's constructor accepts, and no other. A CHECK passes when its expression is UNKNOWN, so
    -- each rule names every field it needs (IS NOT NULL) and the whole expression must be TRUE (COALESCE to
    -- false): a SPECIAL_MAJORITY with a NULL numerator or denominator is refused, not let through as UNKNOWN.
    -- The numerator's bounds come before the doubling, and the doubling is in bigint, so nothing overflows.
    -- A resolution from before this migration has no part of a rule at all.
    ADD CONSTRAINT governance_resolution_pass_rule_shape CHECK (COALESCE(
        (before_pass_rules AND pass_rule IS NULL AND pass_base IS NULL
            AND pass_numerator IS NULL AND pass_denominator IS NULL)
        OR (NOT before_pass_rules AND pass_rule = 'SIMPLE_MAJORITY' AND pass_base = 'VOTES_CAST'
            AND pass_numerator IS NULL AND pass_denominator IS NULL)
        OR (NOT before_pass_rules AND pass_rule = 'SPECIAL_MAJORITY' AND pass_base IN ('VOTES_CAST', 'ROLL_WEIGHT')
            AND pass_numerator IS NOT NULL AND pass_denominator IS NOT NULL
            AND pass_denominator BETWEEN 1 AND 100
            AND pass_numerator BETWEEN 1 AND pass_denominator
            AND 2::bigint * pass_numerator > pass_denominator),
        false)),
    ADD CONSTRAINT governance_resolution_quorum_required CHECK (before_pass_rules = (quorum_required IS NULL)),
    ADD CONSTRAINT governance_resolution_pass_rule_motion
        CHECK (before_pass_rules OR jsonb_array_length(options) IN (2, 3));

-- NULL only for a resolution put before pass rules; the trigger below requires it for every other one.
ALTER TABLE governance_resolution_tally
    ADD COLUMN outcome varchar(6) CHECK (outcome IN ('PASSED', 'FAILED'));

-- before_pass_rules is history: set above for the resolutions that existed, never by a statement. It has its own
-- trigger, apart from guard_governance_resolution(), so replacing that function later cannot drop it.
CREATE FUNCTION guard_governance_resolution_before_pass_rules() RETURNS trigger
LANGUAGE plpgsql SET search_path = pg_catalog, public AS $$
BEGIN
    IF TG_OP = 'INSERT' THEN
        IF NEW.before_pass_rules IS DISTINCT FROM false THEN
            RAISE EXCEPTION 'every new resolution has a pass rule; before_pass_rules is only for resolutions put before V66'
                USING ERRCODE = '23514';
        END IF;
    ELSIF NEW.before_pass_rules IS DISTINCT FROM OLD.before_pass_rules THEN
        RAISE EXCEPTION 'before_pass_rules never changes' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END $$;
CREATE TRIGGER governance_resolution_before_pass_rules BEFORE INSERT OR UPDATE ON governance_resolution
    FOR EACH ROW EXECUTE FUNCTION guard_governance_resolution_before_pass_rules();

-- The outcome: PASSED when the rule holds for the for and against weights (and the roll's weight, for a
-- ROLL_WEIGHT base) and quorum is met (roll weight > 0 and turnout >= quorum); FAILED otherwise.
CREATE FUNCTION governance_pass_outcome(p_rule text, p_base text, p_numerator integer, p_denominator integer,
                                        p_for bigint, p_against bigint, p_roll_weight bigint, p_turnout bigint,
                                        p_quorum integer) RETURNS text
LANGUAGE sql IMMUTABLE SET search_path = pg_catalog AS $$
    SELECT CASE
        WHEN NOT (p_roll_weight > 0 AND p_turnout >= p_quorum) THEN 'FAILED'
        WHEN p_rule = 'SIMPLE_MAJORITY' THEN CASE WHEN p_for > p_against THEN 'PASSED' ELSE 'FAILED' END
        WHEN p_rule = 'SPECIAL_MAJORITY' THEN CASE
            WHEN b.weight > 0 AND p_for * p_denominator >= p_numerator::bigint * b.weight THEN 'PASSED'
            ELSE 'FAILED' END
    END
    FROM (SELECT CASE WHEN p_base = 'VOTES_CAST' THEN p_for + p_against ELSE p_roll_weight END AS weight) b
$$;

-- The rule and the quorum are frozen with the rest of the resolution: V56's guard, with the rule columns and
-- quorum_required added. On insert the quorum must be the frozen roll's; the guard runs as the caller, inside
-- the caller's society, so with no society bound it finds no roll and refuses.
CREATE OR REPLACE FUNCTION guard_governance_resolution() RETURNS trigger
LANGUAGE plpgsql SET search_path = pg_catalog, public AS $$
BEGIN
    IF TG_OP = 'DELETE' THEN
        RAISE EXCEPTION 'a resolution is never deleted' USING ERRCODE = '23514';
    END IF;
    IF TG_OP = 'INSERT' THEN
        IF NEW.status <> 'OPEN' OR NEW.version <> 0 THEN
            RAISE EXCEPTION 'a resolution starts open, at version 0' USING ERRCODE = '23514';
        END IF;
        IF NEW.quorum_required IS DISTINCT FROM (SELECT r.quorum_required FROM public.governance_voter_roll r
                WHERE r.tenant_id = NEW.tenant_id AND r.meeting_id = NEW.meeting_id) THEN
            RAISE EXCEPTION 'a resolution''s quorum is its meeting''s frozen quorum' USING ERRCODE = '23514';
        END IF;
        RETURN NEW;
    END IF;
    IF (NEW.id, NEW.tenant_id, NEW.meeting_id, NEW.title, NEW.body, NEW.options, NEW.opens_at, NEW.closes_at,
            NEW.created_by, NEW.created_at, NEW.idempotency_key, NEW.pass_rule, NEW.pass_base, NEW.pass_numerator,
            NEW.pass_denominator, NEW.quorum_required)
       IS DISTINCT FROM
       (OLD.id, OLD.tenant_id, OLD.meeting_id, OLD.title, OLD.body, OLD.options, OLD.opens_at, OLD.closes_at,
            OLD.created_by, OLD.created_at, OLD.idempotency_key, OLD.pass_rule, OLD.pass_base, OLD.pass_numerator,
            OLD.pass_denominator, OLD.quorum_required)
       OR OLD.status <> 'OPEN' OR NEW.status <> 'CLOSED' THEN
        RAISE EXCEPTION 'a resolution cannot change after it is created, except to close once' USING ERRCODE = '23514';
    END IF;
    NEW.version := OLD.version + 1;
    RETURN NEW;
END $$;

-- A tally's roll weight is the frozen roll's, and its outcome is the resolution's rule and quorum applied to
-- its totals, the turnout being the tally's ballot weight (V56's guard checks the totals against the ballots). A
-- resolution put before pass rules has no outcome. It runs as the caller, inside the caller's society, so with no
-- society bound it finds no roll and refuses.
CREATE FUNCTION guard_governance_resolution_outcome() RETURNS trigger
LANGUAGE plpgsql SET search_path = pg_catalog, public AS $$
DECLARE
    target public.governance_resolution;
    roll_weight bigint;
BEGIN
    SELECT * INTO target FROM public.governance_resolution WHERE tenant_id = NEW.tenant_id AND id = NEW.resolution_id;
    SELECT coalesce(sum(e.weight), 0) INTO roll_weight
    FROM public.governance_voter_roll_entry e WHERE e.tenant_id = NEW.tenant_id AND e.meeting_id = target.meeting_id;
    IF NEW.roll_weight <> roll_weight THEN
        RAISE EXCEPTION 'the tally''s roll weight is not the frozen roll''s' USING ERRCODE = '23514';
    END IF;
    IF target.before_pass_rules THEN
        IF NEW.outcome IS NOT NULL THEN
            RAISE EXCEPTION 'a resolution put before pass rules has totals but no outcome' USING ERRCODE = '23514';
        END IF;
        RETURN NEW;
    END IF;
    IF NEW.outcome IS NULL OR NEW.outcome IS DISTINCT FROM public.governance_pass_outcome(target.pass_rule, target.pass_base,
            target.pass_numerator, target.pass_denominator, (NEW.option_weights ->> 0)::bigint,
            (NEW.option_weights ->> 1)::bigint, NEW.roll_weight, NEW.ballot_weight, target.quorum_required) THEN
        RAISE EXCEPTION 'the tally''s outcome is not what the resolution''s pass rule and quorum give'
            USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END $$;
CREATE TRIGGER governance_resolution_tally_outcome BEFORE INSERT ON governance_resolution_tally
    FOR EACH ROW EXECUTE FUNCTION guard_governance_resolution_outcome();
