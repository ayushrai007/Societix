-- SOC-162: secret, verifiable e-voting on resolutions of a meeting whose voter roll is frozen (SOC-161).
--
-- Who voted and what was voted are kept apart:
--   governance_ballot_participation  who voted: the roll line (unit or person), the member, the weight and
--                                    the time. Never the choice.
--   governance_ballot                what was voted: the choice, the weight and a commitment
--                                    SHA-256(tag || resolution || option || nonce). No member, unit, time
--                                    or sequence, and the runtime role cannot read it (so it cannot read
--                                    its system columns either); it is read through two functions only.
-- Secret means from members, the committee, auditors and the application's own role. Accepted for this
-- release: the server sees the choice as it is cast, and someone with full database access can match a
-- ballot to its voter, because one transaction writes both rows (docs/api/e-voting.md, Trust model).
-- After the close, the tally is computed from the ballots, checked against them by the database, and its
-- digest (which covers the Merkle root of the commitments) is pinned into the audit chain.

-- A tenant-qualified key for the roll lines, so a participation can name its line (TenantForeignKeyTest).
CREATE UNIQUE INDEX governance_voter_roll_entry_tenant_id ON governance_voter_roll_entry (tenant_id, id);

-- A motion put to the vote at one meeting. The foreign key to the voter roll means a resolution can only
-- exist once the meeting's roll is frozen.
CREATE TABLE governance_resolution (
    id              uuid PRIMARY KEY,
    tenant_id       uuid NOT NULL REFERENCES society (id),
    meeting_id      uuid NOT NULL,
    title           varchar(200) NOT NULL CHECK (length(btrim(title)) > 0),
    body            text NOT NULL CHECK (length(body) <= 10000),
    -- A JSON array of 2 to 10 option labels; a ballot names an option by its position, from 0.
    options         jsonb NOT NULL CHECK (jsonb_typeof(options) = 'array' AND jsonb_array_length(options) BETWEEN 2 AND 10),
    opens_at        timestamptz NOT NULL,
    closes_at       timestamptz NOT NULL,
    status          varchar(6) NOT NULL DEFAULT 'OPEN' CHECK (status IN ('OPEN', 'CLOSED')),
    created_by      uuid NOT NULL,
    created_at      timestamptz NOT NULL DEFAULT now(),
    idempotency_key varchar(200) NOT NULL CHECK (length(btrim(idempotency_key)) > 0),
    closed_at       timestamptz,
    closed_by       uuid,
    version         bigint NOT NULL DEFAULT 0 CHECK (version >= 0),
    UNIQUE (tenant_id, id),
    UNIQUE (tenant_id, idempotency_key),
    FOREIGN KEY (tenant_id, meeting_id) REFERENCES governance_voter_roll (tenant_id, meeting_id),
    CHECK (closes_at > opens_at),
    CHECK ((status = 'CLOSED') = (closed_at IS NOT NULL)),
    CHECK ((status = 'CLOSED') = (closed_by IS NOT NULL))
);
CREATE INDEX governance_resolution_by_meeting ON governance_resolution (tenant_id, meeting_id, created_at, id);

-- Who voted. One row per roll line and resolution, and so one per unit with a vote per flat.
CREATE TABLE governance_ballot_participation (
    id            uuid PRIMARY KEY,
    tenant_id     uuid NOT NULL REFERENCES society (id),
    resolution_id uuid NOT NULL,
    roll_entry_id uuid NOT NULL,
    membership_id uuid NOT NULL,
    unit_id       uuid,
    weight        integer NOT NULL CHECK (weight >= 1),
    cast_at       timestamptz NOT NULL,
    UNIQUE (tenant_id, resolution_id, roll_entry_id),
    FOREIGN KEY (tenant_id, resolution_id) REFERENCES governance_resolution (tenant_id, id),
    FOREIGN KEY (tenant_id, roll_entry_id) REFERENCES governance_voter_roll_entry (tenant_id, id),
    FOREIGN KEY (tenant_id, membership_id) REFERENCES society_membership (tenant_id, id),
    FOREIGN KEY (tenant_id, unit_id) REFERENCES society_unit (tenant_id, id)
);
CREATE UNIQUE INDEX governance_ballot_participation_one_per_unit
    ON governance_ballot_participation (tenant_id, resolution_id, unit_id) WHERE unit_id IS NOT NULL;
CREATE INDEX governance_ballot_participation_by_member
    ON governance_ballot_participation (tenant_id, resolution_id, membership_id);

-- The commitment a voter's device computes: SHA-256 of the tag "societix:ballot:v1", a zero byte, the
-- resolution id (16 bytes), the option (4 bytes, big-endian) and a 32-byte random nonce.
CREATE FUNCTION governance_ballot_commitment(p_resolution uuid, p_option integer, p_nonce bytea) RETURNS bytea
LANGUAGE sql IMMUTABLE STRICT SET search_path = pg_catalog AS $$
    SELECT sha256('\x736f6369657469783a62616c6c6f743a763100'::bytea || uuid_send(p_resolution)
        || int4send(p_option) || p_nonce);
$$;

-- What was voted. Nothing here names a voter, a unit or a time; the key is the commitment, which is
-- random to anyone without the nonce. The check makes a ballot's choice impossible to change without
-- breaking its commitment.
CREATE TABLE governance_ballot (
    tenant_id     uuid NOT NULL REFERENCES society (id),
    resolution_id uuid NOT NULL,
    commitment    bytea NOT NULL CHECK (octet_length(commitment) = 32),
    option_index  smallint NOT NULL CHECK (option_index >= 0),
    weight        integer NOT NULL CHECK (weight >= 1),
    nonce         bytea NOT NULL CHECK (octet_length(nonce) = 32),
    PRIMARY KEY (tenant_id, resolution_id, commitment),
    FOREIGN KEY (tenant_id, resolution_id) REFERENCES governance_resolution (tenant_id, id),
    CONSTRAINT governance_ballot_commitment_opens
        CHECK (commitment = governance_ballot_commitment(resolution_id, option_index, nonce))
);

-- The tally, written once in the transaction that closes the resolution.
CREATE TABLE governance_resolution_tally (
    tenant_id            uuid NOT NULL REFERENCES society (id),
    resolution_id        uuid NOT NULL,
    roll_weight          integer NOT NULL CHECK (roll_weight >= 0),
    ballot_count         integer NOT NULL CHECK (ballot_count >= 0),
    ballot_weight        integer NOT NULL CHECK (ballot_weight >= 0),
    participation_count  integer NOT NULL CHECK (participation_count >= 0),
    participation_weight integer NOT NULL CHECK (participation_weight >= 0),
    -- Arrays as long as the resolution's options: the weight and the number of ballots for each.
    option_weights       jsonb NOT NULL CHECK (jsonb_typeof(option_weights) = 'array'),
    option_ballots       jsonb NOT NULL CHECK (jsonb_typeof(option_ballots) = 'array'),
    merkle_root          bytea NOT NULL CHECK (octet_length(merkle_root) = 32),
    tally_digest         bytea NOT NULL CHECK (octet_length(tally_digest) = 32),
    audit_operation_id   uuid NOT NULL,
    tallied_at           timestamptz NOT NULL DEFAULT now(),
    tallied_by           uuid NOT NULL,
    PRIMARY KEY (tenant_id, resolution_id),
    FOREIGN KEY (tenant_id, resolution_id) REFERENCES governance_resolution (tenant_id, id),
    CHECK (ballot_count = participation_count AND ballot_weight = participation_weight)
);

-- A refused cast: who tried, for which resolution and why. Never the choice.
CREATE TABLE governance_ballot_rejection (
    id            uuid PRIMARY KEY,
    tenant_id     uuid NOT NULL REFERENCES society (id),
    resolution_id uuid NOT NULL,
    identity_id   uuid NOT NULL REFERENCES identity_account (id),
    membership_id uuid,
    -- The unit the request named, as given; it may not be a unit of this society.
    requested_unit_id uuid,
    reason        text NOT NULL CHECK (reason IN ('NOT_A_MEMBER', 'NOT_ON_ROLL', 'ALREADY_VOTED', 'VOTING_NOT_OPEN')),
    attempted_at  timestamptz NOT NULL DEFAULT clock_timestamp(),
    FOREIGN KEY (tenant_id, resolution_id) REFERENCES governance_resolution (tenant_id, id),
    FOREIGN KEY (tenant_id, membership_id) REFERENCES society_membership (tenant_id, id)
);
CREATE INDEX governance_ballot_rejection_by_resolution
    ON governance_ballot_rejection (tenant_id, resolution_id, attempted_at, id);

DO $$
DECLARE table_name TEXT;
BEGIN
    FOREACH table_name IN ARRAY ARRAY[
            'governance_resolution',
            'governance_ballot_participation',
            'governance_ballot',
            'governance_resolution_tally',
            'governance_ballot_rejection'] LOOP
        EXECUTE format('ALTER TABLE %I ENABLE ROW LEVEL SECURITY', table_name);
        EXECUTE format('ALTER TABLE %I FORCE ROW LEVEL SECURITY', table_name);
        EXECUTE format($policy$CREATE POLICY %I ON %I USING (
            tenant_id = CASE
                WHEN current_setting('app.tenant_id', true) ~* '^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$'
                THEN current_setting('app.tenant_id', true)::uuid ELSE NULL::uuid END
        ) WITH CHECK (
            tenant_id = CASE
                WHEN current_setting('app.tenant_id', true) ~* '^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$'
                THEN current_setting('app.tenant_id', true)::uuid ELSE NULL::uuid END
        )$policy$, table_name || '_tenant_isolation', table_name);
    END LOOP;
END $$;

-- A resolution's wording, options and window never change; it can only close, once. Never deleted.
CREATE FUNCTION guard_governance_resolution() RETURNS trigger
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
            NEW.created_by, NEW.created_at, NEW.idempotency_key)
       IS DISTINCT FROM
       (OLD.id, OLD.tenant_id, OLD.meeting_id, OLD.title, OLD.body, OLD.options, OLD.opens_at, OLD.closes_at,
            OLD.created_by, OLD.created_at, OLD.idempotency_key)
       OR OLD.status <> 'OPEN' OR NEW.status <> 'CLOSED' THEN
        RAISE EXCEPTION 'a resolution cannot change after it is created, except to close once' USING ERRCODE = '23514';
    END IF;
    NEW.version := OLD.version + 1;
    RETURN NEW;
END $$;
CREATE TRIGGER governance_resolution_guard BEFORE INSERT OR UPDATE OR DELETE ON governance_resolution
    FOR EACH ROW EXECUTE FUNCTION guard_governance_resolution();

-- A participation is written once, while the resolution is open, for a line of the meeting's roll, with
-- that line's member, unit and weight, by a membership that is still approved. The database's clock sets
-- the time.
--
-- Two refusals carry their own SQLSTATE so the service answers and logs them as the refusals they are:
-- 23V01 when the window has ended (or not begun, or the resolution is closed) by the database's clock,
-- which can happen after the service's own check, and 23V02 when the membership is no longer approved.
-- The membership is read FOR SHARE, so a suspension in flight commits first and is seen, and one that
-- starts later waits until the cast commits. The service takes the society row and then this lock before
-- the insert, in the order a suspension takes them, so this only re-checks under a lock already held.
CREATE FUNCTION guard_governance_ballot_participation() RETURNS trigger
LANGUAGE plpgsql SET search_path = pg_catalog, public AS $$
DECLARE
    target public.governance_resolution;
    line public.governance_voter_roll_entry;
BEGIN
    IF TG_OP <> 'INSERT' THEN
        RAISE EXCEPTION 'a ballot participation is append-only' USING ERRCODE = '23514';
    END IF;
    NEW.cast_at := clock_timestamp();
    SELECT * INTO target FROM public.governance_resolution WHERE tenant_id = NEW.tenant_id AND id = NEW.resolution_id;
    IF target.status IS DISTINCT FROM 'OPEN' OR NEW.cast_at < target.opens_at OR NEW.cast_at >= target.closes_at THEN
        RAISE EXCEPTION 'the resolution is not open for voting' USING ERRCODE = '23V01';
    END IF;
    SELECT * INTO line FROM public.governance_voter_roll_entry WHERE tenant_id = NEW.tenant_id AND id = NEW.roll_entry_id;
    IF line.meeting_id IS DISTINCT FROM target.meeting_id OR line.membership_id IS DISTINCT FROM NEW.membership_id
       OR line.unit_id IS DISTINCT FROM NEW.unit_id OR line.weight IS DISTINCT FROM NEW.weight THEN
        RAISE EXCEPTION 'a participation must match a line of the meeting''s frozen voter roll' USING ERRCODE = '23514';
    END IF;
    PERFORM 1 FROM public.society_membership
    WHERE tenant_id = NEW.tenant_id AND id = NEW.membership_id AND status = 'APPROVED'
    FOR SHARE;
    IF NOT FOUND THEN
        RAISE EXCEPTION 'only an approved membership can vote' USING ERRCODE = '23V02';
    END IF;
    RETURN NEW;
END $$;
CREATE TRIGGER governance_ballot_participation_guard
    BEFORE INSERT OR UPDATE OR DELETE ON governance_ballot_participation
    FOR EACH ROW EXECUTE FUNCTION guard_governance_ballot_participation();

-- A ballot is written once, while the resolution is open, for one of its options. Never changed. The
-- window refusal is 23V01, as for a participation: the window can end between the two inserts.
CREATE FUNCTION guard_governance_ballot() RETURNS trigger
LANGUAGE plpgsql SET search_path = pg_catalog, public AS $$
DECLARE target public.governance_resolution;
BEGIN
    IF TG_OP <> 'INSERT' THEN
        RAISE EXCEPTION 'a ballot is append-only' USING ERRCODE = '23514';
    END IF;
    SELECT * INTO target FROM public.governance_resolution WHERE tenant_id = NEW.tenant_id AND id = NEW.resolution_id;
    IF target.status IS DISTINCT FROM 'OPEN' OR clock_timestamp() < target.opens_at OR clock_timestamp() >= target.closes_at THEN
        RAISE EXCEPTION 'the resolution is not open for voting' USING ERRCODE = '23V01';
    END IF;
    IF NEW.option_index >= jsonb_array_length(target.options) THEN
        RAISE EXCEPTION 'the resolution has no such option' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END $$;
CREATE TRIGGER governance_ballot_guard BEFORE INSERT OR UPDATE OR DELETE ON governance_ballot
    FOR EACH ROW EXECUTE FUNCTION guard_governance_ballot();

-- Tallies and rejections are evidence: append-only.
CREATE FUNCTION reject_e_voting_mutation() RETURNS trigger
LANGUAGE plpgsql AS $$
BEGIN
    RAISE EXCEPTION '% is append-only', TG_TABLE_NAME USING ERRCODE = '23514';
END $$;
CREATE TRIGGER governance_ballot_rejection_immutable BEFORE UPDATE OR DELETE ON governance_ballot_rejection
    FOR EACH ROW EXECUTE FUNCTION reject_e_voting_mutation();
CREATE TRIGGER governance_resolution_tally_immutable BEFORE UPDATE OR DELETE ON governance_resolution_tally
    FOR EACH ROW EXECUTE FUNCTION reject_e_voting_mutation();
DO $$
DECLARE table_name TEXT;
BEGIN
    FOREACH table_name IN ARRAY ARRAY['governance_resolution', 'governance_ballot_participation', 'governance_ballot',
            'governance_resolution_tally', 'governance_ballot_rejection'] LOOP
        EXECUTE format('CREATE TRIGGER %I BEFORE TRUNCATE ON %I FOR EACH STATEMENT EXECUTE FUNCTION reject_e_voting_mutation()',
            table_name || '_no_truncate', table_name);
    END LOOP;
END $$;

-- The three functions below read the ballot box, which the runtime role cannot read. They run as the
-- narrowly privileged queue-reader role (as V34, V37 and V41 do) and, because that role bypasses RLS,
-- each filters on the transaction's society itself.

-- Checked when each transaction commits: a resolution has as many ballots as participations, with the
-- same total weight. No ballot without a voter, no voter without a ballot.
CREATE FUNCTION governance_ballot_box_balanced(p_tenant uuid, p_resolution uuid) RETURNS void
LANGUAGE plpgsql STABLE SECURITY DEFINER SET search_path = pg_catalog, pg_temp AS $$
DECLARE
    ballots bigint;
    ballot_weight bigint;
    voters bigint;
    voter_weight bigint;
BEGIN
    SELECT (SELECT count(*) FROM public.governance_ballot WHERE tenant_id = p_tenant AND resolution_id = p_resolution),
           (SELECT coalesce(sum(weight), 0) FROM public.governance_ballot WHERE tenant_id = p_tenant AND resolution_id = p_resolution),
           (SELECT count(*) FROM public.governance_ballot_participation WHERE tenant_id = p_tenant AND resolution_id = p_resolution),
           (SELECT coalesce(sum(weight), 0) FROM public.governance_ballot_participation WHERE tenant_id = p_tenant AND resolution_id = p_resolution)
    INTO ballots, ballot_weight, voters, voter_weight;
    IF ballots <> voters OR ballot_weight <> voter_weight THEN
        RAISE EXCEPTION 'every ballot needs one participation of the same weight, and every participation one ballot'
            USING ERRCODE = '23514';
    END IF;
END $$;

CREATE FUNCTION check_governance_ballot_box() RETURNS trigger
LANGUAGE plpgsql SET search_path = pg_catalog, public AS $$
BEGIN
    PERFORM public.governance_ballot_box_balanced(NEW.tenant_id, NEW.resolution_id);
    RETURN NULL;
END $$;
CREATE CONSTRAINT TRIGGER governance_ballot_balanced AFTER INSERT ON governance_ballot
    DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION check_governance_ballot_box();
CREATE CONSTRAINT TRIGGER governance_ballot_participation_balanced AFTER INSERT ON governance_ballot_participation
    DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION check_governance_ballot_box();

-- The ballots of a closed resolution, in commitment order, after the commitment given (null for the
-- first page). Nothing is returned while the resolution is open or outside the transaction's society.
CREATE FUNCTION governance_published_ballots(p_resolution uuid, p_after bytea, p_limit integer)
RETURNS TABLE (commitment bytea, option_index smallint, weight integer, nonce bytea)
LANGUAGE sql STABLE SECURITY DEFINER SET search_path = pg_catalog, pg_temp AS $$
    SELECT b.commitment, b.option_index, b.weight, b.nonce
    FROM public.governance_ballot b
    JOIN public.governance_resolution r ON r.tenant_id = b.tenant_id AND r.id = b.resolution_id
    WHERE b.tenant_id = CASE
            WHEN current_setting('app.tenant_id', true) ~* '^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$'
            THEN current_setting('app.tenant_id', true)::uuid END
      AND b.resolution_id = p_resolution AND r.status = 'CLOSED'
      AND (p_after IS NULL OR b.commitment > p_after)
    ORDER BY b.commitment
    LIMIT CASE WHEN p_limit IS NULL THEN NULL ELSE least(greatest(p_limit, 1), 1000) END
$$;

-- One ballot by its commitment, at any time: only the voter knows the commitment before the close.
CREATE FUNCTION governance_ballot_receipt(p_resolution uuid, p_commitment bytea)
RETURNS TABLE (option_index smallint, weight integer)
LANGUAGE sql STABLE SECURITY DEFINER SET search_path = pg_catalog, pg_temp AS $$
    SELECT b.option_index, b.weight
    FROM public.governance_ballot b
    WHERE b.tenant_id = CASE
            WHEN current_setting('app.tenant_id', true) ~* '^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$'
            THEN current_setting('app.tenant_id', true)::uuid END
      AND b.resolution_id = p_resolution AND b.commitment = p_commitment
$$;

-- A tally is written once the resolution is closed, and only with the totals its ballots give.
CREATE FUNCTION guard_governance_resolution_tally() RETURNS trigger
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, pg_temp AS $$
DECLARE
    target_status text;
    option_count integer;
    weights jsonb;
    counts jsonb;
    ballots integer;
    ballot_weight integer;
BEGIN
    SELECT status, jsonb_array_length(options) INTO target_status, option_count
    FROM public.governance_resolution WHERE tenant_id = NEW.tenant_id AND id = NEW.resolution_id;
    IF target_status IS DISTINCT FROM 'CLOSED' THEN
        RAISE EXCEPTION 'a resolution is tallied only once it is closed' USING ERRCODE = '23514';
    END IF;
    SELECT coalesce(jsonb_agg(coalesce(t.weight, 0) ORDER BY o.i), '[]'::jsonb),
           coalesce(jsonb_agg(coalesce(t.ballots, 0) ORDER BY o.i), '[]'::jsonb)
    INTO weights, counts
    FROM generate_series(0, option_count - 1) AS o(i)
    LEFT JOIN (SELECT b.option_index, sum(b.weight)::integer AS weight, count(*)::integer AS ballots
               FROM public.governance_ballot b
               WHERE b.tenant_id = NEW.tenant_id AND b.resolution_id = NEW.resolution_id
               GROUP BY b.option_index) t ON t.option_index = o.i;
    SELECT count(*)::integer, coalesce(sum(weight), 0)::integer INTO ballots, ballot_weight
    FROM public.governance_ballot WHERE tenant_id = NEW.tenant_id AND resolution_id = NEW.resolution_id;
    IF NEW.option_weights <> weights OR NEW.option_ballots <> counts
       OR NEW.ballot_count <> ballots OR NEW.ballot_weight <> ballot_weight THEN
        RAISE EXCEPTION 'the tally does not match the ballots' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END $$;
CREATE TRIGGER governance_resolution_tally_guard BEFORE INSERT ON governance_resolution_tally
    FOR EACH ROW EXECUTE FUNCTION guard_governance_resolution_tally();

REVOKE ALL ON FUNCTION governance_ballot_box_balanced(uuid, uuid) FROM PUBLIC;
REVOKE ALL ON FUNCTION governance_published_ballots(uuid, bytea, integer) FROM PUBLIC;
REVOKE ALL ON FUNCTION governance_ballot_receipt(uuid, bytea) FROM PUBLIC;
REVOKE ALL ON FUNCTION guard_governance_resolution_tally() FROM PUBLIC;
GRANT EXECUTE ON FUNCTION governance_ballot_box_balanced(uuid, uuid) TO "${app_runtime_role}";
GRANT EXECUTE ON FUNCTION governance_published_ballots(uuid, bytea, integer) TO "${app_runtime_role}";
GRANT EXECUTE ON FUNCTION governance_ballot_receipt(uuid, bytea) TO "${app_runtime_role}";
GRANT EXECUTE ON FUNCTION guard_governance_resolution_tally() TO "${app_runtime_role}";
GRANT USAGE, CREATE ON SCHEMA public TO societix_outbox_queue_reader;
GRANT SELECT ON governance_ballot, governance_ballot_participation, governance_resolution TO societix_outbox_queue_reader;
ALTER FUNCTION governance_ballot_box_balanced(uuid, uuid) OWNER TO societix_outbox_queue_reader;
ALTER FUNCTION governance_published_ballots(uuid, bytea, integer) OWNER TO societix_outbox_queue_reader;
ALTER FUNCTION governance_ballot_receipt(uuid, bytea) OWNER TO societix_outbox_queue_reader;
ALTER FUNCTION guard_governance_resolution_tally() OWNER TO societix_outbox_queue_reader;
REVOKE CREATE ON SCHEMA public FROM societix_outbox_queue_reader;

-- No DELETE anywhere. The ballot box can be written, never read, by the runtime role.
GRANT SELECT, INSERT ON governance_resolution TO "${app_runtime_role}";
GRANT UPDATE (status, closed_at, closed_by) ON governance_resolution TO "${app_runtime_role}";
GRANT SELECT, INSERT ON governance_ballot_participation TO "${app_runtime_role}";
GRANT INSERT ON governance_ballot TO "${app_runtime_role}";
GRANT SELECT, INSERT ON governance_resolution_tally TO "${app_runtime_role}";
GRANT SELECT, INSERT ON governance_ballot_rejection TO "${app_runtime_role}";

-- The audit chain records each opened resolution, each refused cast and each tally (VOTE_RECORDED, for
-- each participation, is in V15). Earlier actions are kept.
DO $$
DECLARE existing_check text;
BEGIN
    SELECT pg_get_expr(conbin, conrelid) INTO STRICT existing_check
    FROM pg_constraint
    WHERE conrelid = 'public.audit_log'::regclass AND conname = 'audit_log_action_check';
    ALTER TABLE audit_log DROP CONSTRAINT audit_log_action_check;
    EXECUTE format('ALTER TABLE audit_log ADD CONSTRAINT audit_log_action_check CHECK ((%s) OR action IN (%L, %L, %L))',
        existing_check, 'RESOLUTION_OPENED', 'VOTE_REJECTED', 'RESOLUTION_TALLIED');
END $$;
