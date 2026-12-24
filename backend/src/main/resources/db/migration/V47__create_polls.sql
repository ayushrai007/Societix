-- SOC-167: non-binding polls. A committee runs a quick opinion check with options, an audience, one
-- response per member or per unit, open and close times and a results rule. A poll is never a
-- resolution: it has no ballot, quorum or tally, `binding` can only be false, and no resolution table
-- may reference it.

CREATE TABLE poll (
    id UUID PRIMARY KEY,
    tenant_id UUID NOT NULL REFERENCES society(id),
    question VARCHAR(300) NOT NULL CHECK (length(btrim(question)) > 0),
    -- A JSON array of 2 to 10 option labels; a response names an option by its position.
    options JSONB NOT NULL CHECK (jsonb_typeof(options) = 'array' AND jsonb_array_length(options) BETWEEN 2 AND 10),
    audience VARCHAR(10) NOT NULL CHECK (audience IN ('MEMBERS', 'OWNERS', 'RESIDENTS')),
    one_response_per VARCHAR(6) NOT NULL CHECK (one_response_per IN ('MEMBER', 'UNIT')),
    opens_at TIMESTAMPTZ NOT NULL,
    closes_at TIMESTAMPTZ NOT NULL,
    results_visibility VARCHAR(14) NOT NULL CHECK (results_visibility IN ('LIVE', 'AFTER_CLOSE', 'COMMITTEE_ONLY')),
    status VARCHAR(6) NOT NULL DEFAULT 'OPEN' CHECK (status IN ('OPEN', 'CLOSED')),
    binding BOOLEAN NOT NULL DEFAULT FALSE CHECK (binding IS FALSE),
    created_by UUID NOT NULL,
    closed_by UUID,
    -- When the poll actually closed. closes_at stays the scheduled close, so an early close (even
    -- before opens_at) never rewrites the schedule.
    closed_at TIMESTAMPTZ,
    idempotency_key VARCHAR(200) NOT NULL CHECK (length(btrim(idempotency_key)) > 0),
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    version BIGINT NOT NULL DEFAULT 0 CHECK (version >= 0),
    UNIQUE (tenant_id, id),
    UNIQUE (tenant_id, idempotency_key),
    CHECK (closes_at > opens_at),
    CHECK ((status = 'CLOSED') = (closed_by IS NOT NULL)),
    CHECK ((status = 'CLOSED') = (closed_at IS NOT NULL))
);
CREATE INDEX ix_poll_list ON poll(tenant_id, created_at DESC, id);

CREATE TABLE poll_response (
    id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    tenant_id UUID NOT NULL,
    poll_id UUID NOT NULL,
    -- MEMBER:<membership id> or UNIT:<unit id>, as the poll's one_response_per says.
    respondent_key VARCHAR(48) NOT NULL CHECK (respondent_key ~ '^(MEMBER|UNIT):[0-9a-f-]{36}$'),
    option_index SMALLINT NOT NULL CHECK (option_index >= 0),
    membership_id UUID NOT NULL,
    unit_id UUID,
    responded_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    UNIQUE (tenant_id, poll_id, respondent_key),
    FOREIGN KEY (tenant_id, poll_id) REFERENCES poll(tenant_id, id),
    FOREIGN KEY (tenant_id, membership_id) REFERENCES society_membership(tenant_id, id),
    FOREIGN KEY (tenant_id, unit_id) REFERENCES society_unit(tenant_id, id),
    CHECK ((respondent_key LIKE 'UNIT:%') = (unit_id IS NOT NULL))
);

-- A poll's question, options and rules never change; it can only close, once.
CREATE FUNCTION guard_poll() RETURNS trigger
LANGUAGE plpgsql SET search_path = public, pg_temp AS $$
BEGIN
    IF TG_OP = 'DELETE' THEN
        RAISE EXCEPTION 'a poll is never deleted; close it' USING ERRCODE = '23514';
    END IF;
    IF (NEW.id, NEW.tenant_id, NEW.question, NEW.options, NEW.audience, NEW.one_response_per, NEW.opens_at,
            NEW.closes_at, NEW.results_visibility, NEW.binding, NEW.created_by, NEW.idempotency_key, NEW.created_at)
       IS DISTINCT FROM
       (OLD.id, OLD.tenant_id, OLD.question, OLD.options, OLD.audience, OLD.one_response_per, OLD.opens_at,
            OLD.closes_at, OLD.results_visibility, OLD.binding, OLD.created_by, OLD.idempotency_key, OLD.created_at)
       OR OLD.status = 'CLOSED' THEN
        RAISE EXCEPTION 'a poll cannot change after it is created, except to close once' USING ERRCODE = '23514';
    END IF;
    NEW.version := OLD.version + 1;
    RETURN NEW;
END $$;
CREATE TRIGGER poll_guard BEFORE UPDATE OR DELETE ON poll FOR EACH ROW EXECUTE FUNCTION guard_poll();

-- A response is written once, while the poll is open, for one of its options.
CREATE FUNCTION guard_poll_response() RETURNS trigger
LANGUAGE plpgsql SET search_path = public, pg_temp AS $$
DECLARE target poll;
BEGIN
    IF TG_OP <> 'INSERT' THEN
        RAISE EXCEPTION 'a poll response cannot change' USING ERRCODE = '23514';
    END IF;
    SELECT * INTO target FROM poll WHERE tenant_id = NEW.tenant_id AND id = NEW.poll_id;
    IF target.status <> 'OPEN' OR NEW.responded_at < target.opens_at OR NEW.responded_at >= target.closes_at THEN
        RAISE EXCEPTION 'the poll is not open' USING ERRCODE = '23514';
    END IF;
    IF NEW.option_index >= jsonb_array_length(target.options) THEN
        RAISE EXCEPTION 'the poll has no such option' USING ERRCODE = '23514';
    END IF;
    IF (target.one_response_per = 'UNIT') <> (NEW.unit_id IS NOT NULL) THEN
        RAISE EXCEPTION 'the response does not match how the poll counts respondents' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END $$;
CREATE TRIGGER poll_response_guard BEFORE INSERT OR UPDATE OR DELETE ON poll_response
    FOR EACH ROW EXECUTE FUNCTION guard_poll_response();

DO $$
DECLARE table_name TEXT;
BEGIN
    FOREACH table_name IN ARRAY ARRAY['poll', 'poll_response'] LOOP
        EXECUTE format('ALTER TABLE %I ENABLE ROW LEVEL SECURITY', table_name);
        EXECUTE format('ALTER TABLE %I FORCE ROW LEVEL SECURITY', table_name);
        EXECUTE format($policy$CREATE POLICY tenant_isolation ON %I USING (
            tenant_id = CASE
                WHEN current_setting('app.tenant_id', true) ~* '^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$'
                THEN current_setting('app.tenant_id', true)::uuid ELSE NULL::uuid END
        ) WITH CHECK (
            tenant_id = CASE
                WHEN current_setting('app.tenant_id', true) ~* '^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$'
                THEN current_setting('app.tenant_id', true)::uuid ELSE NULL::uuid END
        )$policy$, table_name);
    END LOOP;
END $$;
GRANT SELECT, INSERT ON poll, poll_response TO "${app_runtime_role}";
GRANT UPDATE (status, closed_at, closed_by, version) ON poll TO "${app_runtime_role}";
