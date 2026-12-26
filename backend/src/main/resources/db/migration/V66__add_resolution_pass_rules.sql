-- SOC-162 follow-up: pass rules on resolutions, decided by the product owner on 2026-12-26. Stacked on V56
-- (#91); merges after V65.
--
-- A rule is chosen when the resolution is put and frozen with it. A resolution with a rule is a motion: its
-- options are, in order, for (0), against (1) and, optionally, abstain (2).
--   SIMPLE_MAJORITY   passes when for > against. Abstentions are not votes cast; a tie fails.
--   SPECIAL_MAJORITY  passes when base > 0 and for * denominator >= numerator * base, the fraction being
--                     above one half and at most one, so a tie fails. The base is VOTES_CAST (for + against)
--                     or ROLL_WEIGHT (the frozen roll's whole weight).
-- The tally stores the outcome, and the database checks it against the rule and the totals.

ALTER TABLE governance_resolution
    ADD COLUMN pass_rule        varchar(16) CHECK (pass_rule IN ('SIMPLE_MAJORITY', 'SPECIAL_MAJORITY')),
    ADD COLUMN pass_base        varchar(11) CHECK (pass_base IN ('VOTES_CAST', 'ROLL_WEIGHT')),
    ADD COLUMN pass_numerator   integer,
    ADD COLUMN pass_denominator integer,
    ADD CONSTRAINT governance_resolution_pass_rule_shape CHECK (
        (pass_rule IS NULL AND pass_base IS NULL AND pass_numerator IS NULL AND pass_denominator IS NULL)
        OR (pass_rule = 'SIMPLE_MAJORITY' AND pass_base = 'VOTES_CAST'
            AND pass_numerator IS NULL AND pass_denominator IS NULL)
        OR (pass_rule = 'SPECIAL_MAJORITY' AND pass_base IS NOT NULL
            AND pass_denominator BETWEEN 1 AND 100 AND pass_numerator <= pass_denominator
            AND 2 * pass_numerator > pass_denominator)),
    ADD CONSTRAINT governance_resolution_pass_rule_motion CHECK (
        pass_rule IS NULL OR jsonb_array_length(options) IN (2, 3));

ALTER TABLE governance_resolution_tally
    ADD COLUMN outcome varchar(6) CHECK (outcome IN ('PASSED', 'FAILED'));

-- The outcome of a rule for the for and against weights and the roll's weight; null without a rule.
CREATE FUNCTION governance_pass_outcome(p_rule text, p_base text, p_numerator integer, p_denominator integer,
                                        p_for bigint, p_against bigint, p_roll_weight bigint) RETURNS text
LANGUAGE sql IMMUTABLE SET search_path = pg_catalog AS $$
    SELECT CASE
        WHEN p_rule IS NULL THEN NULL
        WHEN p_rule = 'SIMPLE_MAJORITY' THEN CASE WHEN p_for > p_against THEN 'PASSED' ELSE 'FAILED' END
        WHEN p_rule = 'SPECIAL_MAJORITY' THEN CASE
            WHEN b.weight > 0 AND p_for * p_denominator >= p_numerator::bigint * b.weight THEN 'PASSED'
            ELSE 'FAILED' END
    END
    FROM (SELECT CASE WHEN p_base = 'VOTES_CAST' THEN p_for + p_against ELSE p_roll_weight END AS weight) b
$$;

-- The rule is frozen with the rest of the resolution: V56's guard, with the four rule columns added.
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
        RETURN NEW;
    END IF;
    IF (NEW.id, NEW.tenant_id, NEW.meeting_id, NEW.title, NEW.body, NEW.options, NEW.opens_at, NEW.closes_at,
            NEW.created_by, NEW.created_at, NEW.idempotency_key, NEW.pass_rule, NEW.pass_base, NEW.pass_numerator,
            NEW.pass_denominator)
       IS DISTINCT FROM
       (OLD.id, OLD.tenant_id, OLD.meeting_id, OLD.title, OLD.body, OLD.options, OLD.opens_at, OLD.closes_at,
            OLD.created_by, OLD.created_at, OLD.idempotency_key, OLD.pass_rule, OLD.pass_base, OLD.pass_numerator,
            OLD.pass_denominator)
       OR OLD.status <> 'OPEN' OR NEW.status <> 'CLOSED' THEN
        RAISE EXCEPTION 'a resolution cannot change after it is created, except to close once' USING ERRCODE = '23514';
    END IF;
    NEW.version := OLD.version + 1;
    RETURN NEW;
END $$;

-- A tally's roll weight is the frozen roll's, and its outcome is the resolution's rule applied to its totals
-- (V56's guard has already checked the totals against the ballots). It runs as the caller, inside the
-- caller's society, so with no society bound it finds no roll and refuses.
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
    IF NEW.outcome IS DISTINCT FROM public.governance_pass_outcome(target.pass_rule, target.pass_base,
            target.pass_numerator, target.pass_denominator, (NEW.option_weights ->> 0)::bigint,
            (NEW.option_weights ->> 1)::bigint, NEW.roll_weight) THEN
        RAISE EXCEPTION 'the tally''s outcome is not what the resolution''s pass rule gives' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END $$;
CREATE TRIGGER governance_resolution_tally_outcome BEFORE INSERT ON governance_resolution_tally
    FOR EACH ROW EXECUTE FUNCTION guard_governance_resolution_outcome();
