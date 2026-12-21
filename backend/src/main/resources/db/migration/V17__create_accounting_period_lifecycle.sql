-- SOC-100 part 2: accounting period modes, generation, maker-checker requests, the posting rule and
-- journal sealing. Part 2A uses everything below except the REOPEN and FINANCIAL_YEAR_CLOSE request
-- kinds and the close columns, which part 2B drives. See docs/delivery/tasks/SOC-100-accounting-periods.md.

-- Needed for uuid equality inside the period exclusion constraint. It is a trusted extension, so a
-- database owner without superuser can create it.
CREATE EXTENSION IF NOT EXISTS btree_gist;

DO $$
BEGIN
    IF NOT EXISTS (
        SELECT 1 FROM pg_roles
        WHERE rolname = 'societix_outbox_queue_reader'
          AND NOT rolsuper
          AND rolbypassrls
          AND NOT rolcanlogin
    ) THEN
        RAISE EXCEPTION 'Provision societix_outbox_queue_reader as NOLOGIN NOSUPERUSER BYPASSRLS before applying SOC-100 part 2';
    END IF;
END $$;

---------------------------------------------------------------------------------------------------
-- Calendar: the Indian financial year runs from 1 April to 31 March.
---------------------------------------------------------------------------------------------------
CREATE FUNCTION accounting_financial_year_start(p_date DATE) RETURNS DATE
LANGUAGE sql IMMUTABLE STRICT PARALLEL SAFE AS $$
    SELECT make_date(
        (extract(year FROM p_date) - CASE WHEN extract(month FROM p_date) < 4 THEN 1 ELSE 0 END)::integer, 4, 1)
$$;

CREATE FUNCTION accounting_period_ranges(p_year_start DATE, p_mode TEXT)
RETURNS TABLE (starts_on DATE, ends_on DATE)
LANGUAGE sql IMMUTABLE STRICT AS $$
    SELECT (p_year_start + make_interval(months => step))::date,
           (p_year_start + make_interval(months => step + size) - interval '1 day')::date
    FROM (SELECT CASE p_mode WHEN 'MONTHLY' THEN 1 WHEN 'ANNUAL' THEN 12 END AS size) AS period
    CROSS JOIN LATERAL generate_series(0, 11, size) AS step
$$;

---------------------------------------------------------------------------------------------------
-- Tables
---------------------------------------------------------------------------------------------------
-- The mode chosen at onboarding. The policy rows below are authoritative afterwards; the runtime
-- role has no UPDATE on this column, so it never changes.
ALTER TABLE society
    ADD COLUMN onboarding_period_mode TEXT NOT NULL DEFAULT 'MONTHLY'
        CHECK (onboarding_period_mode IN ('MONTHLY', 'ANNUAL', 'MANUAL'));

CREATE TABLE accounting_financial_year (
    tenant_id UUID NOT NULL REFERENCES society(id),
    starts_on DATE NOT NULL CHECK (starts_on = accounting_financial_year_start(starts_on)),
    status TEXT NOT NULL DEFAULT 'OPEN' CHECK (status IN ('OPEN', 'CLOSED')),
    closed_by UUID,
    closed_at TIMESTAMPTZ,
    PRIMARY KEY (tenant_id, starts_on),
    CHECK ((status = 'CLOSED') = (closed_by IS NOT NULL AND closed_at IS NOT NULL)),
    CHECK ((closed_by IS NULL) = (closed_at IS NULL))
);

-- Rows written directly (an import, or rows older than V17) are society-defined, so they are MANUAL.
ALTER TABLE accounting_period
    ADD COLUMN origin TEXT NOT NULL DEFAULT 'MANUAL' CHECK (origin IN ('GENERATED', 'MANUAL')),
    ADD COLUMN financial_year_start DATE NOT NULL
        GENERATED ALWAYS AS (accounting_financial_year_start(starts_on)) STORED,
    ADD COLUMN closing_started_by UUID,
    ADD COLUMN closing_started_at TIMESTAMPTZ,
    ADD COLUMN closed_by UUID,
    ADD COLUMN closed_at TIMESTAMPTZ;

CREATE TABLE accounting_period_request (
    id UUID PRIMARY KEY,
    tenant_id UUID NOT NULL REFERENCES society(id),
    kind TEXT NOT NULL CHECK (kind IN
        ('MODE_CHANGE', 'MANUAL_CREATE', 'MANUAL_EDIT', 'REOPEN', 'FINANCIAL_YEAR_CLOSE')),
    status TEXT NOT NULL DEFAULT 'PENDING' CHECK (status IN ('PENDING', 'APPROVED', 'REJECTED')),
    requested_mode TEXT CHECK (requested_mode IN ('MONTHLY', 'ANNUAL', 'MANUAL')),
    -- The edited or reopened period; for MANUAL_CREATE, the period that approval created.
    period_id BIGINT,
    starts_on DATE,
    ends_on DATE,
    -- MODE_CHANGE: the first financial year the mode applies to. FINANCIAL_YEAR_CLOSE: the year to close.
    financial_year_start DATE CHECK (financial_year_start = accounting_financial_year_start(financial_year_start)),
    reason TEXT CHECK (length(btrim(reason)) BETWEEN 1 AND 500),
    maker_id UUID NOT NULL,
    idempotency_key TEXT NOT NULL CHECK (length(btrim(idempotency_key)) > 0),
    requested_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    checker_id UUID,
    decision_reason TEXT CHECK (length(btrim(decision_reason)) BETWEEN 1 AND 500),
    decision_idempotency_key TEXT CHECK (length(btrim(decision_idempotency_key)) > 0),
    decided_at TIMESTAMPTZ,
    UNIQUE (tenant_id, id),
    UNIQUE (tenant_id, idempotency_key),
    UNIQUE (tenant_id, decision_idempotency_key),
    FOREIGN KEY (tenant_id, period_id) REFERENCES accounting_period(tenant_id, id),
    CHECK (maker_id <> checker_id),
    CHECK ((status = 'PENDING') = (checker_id IS NULL)),
    CHECK ((checker_id IS NULL) = (decided_at IS NULL)),
    CHECK ((checker_id IS NULL) = (decision_idempotency_key IS NULL)),
    CHECK (status <> 'REJECTED' OR decision_reason IS NOT NULL),
    CHECK ((kind = 'MODE_CHANGE') = (requested_mode IS NOT NULL)),
    CHECK ((kind IN ('MODE_CHANGE', 'FINANCIAL_YEAR_CLOSE')) = (financial_year_start IS NOT NULL)),
    CHECK ((kind = 'MANUAL_CREATE') = (starts_on IS NOT NULL)),
    CHECK ((kind IN ('MANUAL_CREATE', 'MANUAL_EDIT')) = (ends_on IS NOT NULL)),
    CHECK (ends_on >= starts_on),
    CHECK (CASE WHEN kind IN ('MANUAL_EDIT', 'REOPEN') THEN period_id IS NOT NULL
                WHEN kind = 'MANUAL_CREATE' THEN (status = 'APPROVED') = (period_id IS NOT NULL)
                ELSE period_id IS NULL END),
    CHECK (kind <> 'REOPEN' OR reason IS NOT NULL)
);

-- Append-only: the newest decision for a financial year wins, so a later switch never rewrites history.
CREATE TABLE accounting_period_policy (
    id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    tenant_id UUID NOT NULL REFERENCES society(id),
    effective_from DATE NOT NULL CHECK (effective_from = accounting_financial_year_start(effective_from)),
    mode TEXT NOT NULL CHECK (mode IN ('MONTHLY', 'ANNUAL', 'MANUAL')),
    request_id UUID,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    FOREIGN KEY (tenant_id, request_id) REFERENCES accounting_period_request(tenant_id, id)
);
CREATE INDEX ix_accounting_period_policy_effective
    ON accounting_period_policy(tenant_id, effective_from DESC, id DESC);

CREATE TABLE accounting_period_event (
    id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    tenant_id UUID NOT NULL REFERENCES society(id),
    action TEXT NOT NULL CHECK (action IN (
        'PERIOD_CREATED', 'PERIOD_EDITED', 'CLOSING_STARTED', 'CLOSE_REJECTED', 'PERIOD_CLOSED',
        'PERIOD_REOPENED', 'REQUEST_RAISED', 'REQUEST_APPROVED', 'REQUEST_REJECTED', 'MODE_CHANGED',
        'COVERAGE_LOW', 'FINANCIAL_YEAR_CLOSED')),
    -- NULL means the system acted: onboarding, the daily job, or the V17 backfill.
    actor_id UUID,
    period_id BIGINT,
    request_id UUID,
    financial_year_start DATE,
    from_status TEXT,
    to_status TEXT,
    reason TEXT,
    -- COVERAGE_LOW only: the last covered date that was warned about.
    covered_until DATE,
    occurred_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    FOREIGN KEY (tenant_id, period_id) REFERENCES accounting_period(tenant_id, id),
    FOREIGN KEY (tenant_id, request_id) REFERENCES accounting_period_request(tenant_id, id),
    CHECK ((action = 'COVERAGE_LOW') = (covered_until IS NOT NULL))
);
CREATE INDEX ix_accounting_period_event_time ON accounting_period_event(tenant_id, id);
-- One warning per coverage end date, however often the daily job runs.
CREATE UNIQUE INDEX ux_accounting_period_event_coverage
    ON accounting_period_event(tenant_id, covered_until) WHERE action = 'COVERAGE_LOW';

-- Existing journals keep created_in_xact NULL, which the sealing trigger treats as committed.
ALTER TABLE ledger_transaction
    ADD COLUMN entry_kind TEXT NOT NULL DEFAULT 'ORDINARY' CHECK (entry_kind IN ('ORDINARY', 'ADJUSTMENT')),
    ADD COLUMN adjustment_reason TEXT,
    ADD COLUMN created_in_xact XID8,
    ADD CONSTRAINT ledger_transaction_adjustment_reason CHECK (
        (entry_kind = 'ADJUSTMENT') = (adjustment_reason IS NOT NULL)
        AND (adjustment_reason IS NULL OR length(btrim(adjustment_reason)) > 0));

DO $$
DECLARE table_name TEXT;
BEGIN
    FOREACH table_name IN ARRAY ARRAY['accounting_financial_year', 'accounting_period_request',
            'accounting_period_policy', 'accounting_period_event'] LOOP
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

-- Column-level UPDATE only, always behind the guard triggers below. No DELETE anywhere.
GRANT SELECT, INSERT ON accounting_financial_year, accounting_period_request, accounting_period_policy,
    accounting_period_event TO "${app_runtime_role}";
GRANT UPDATE (status, closed_by, closed_at) ON accounting_financial_year TO "${app_runtime_role}";
GRANT UPDATE (starts_on, ends_on, status, closing_started_by, closing_started_at, closed_by, closed_at)
    ON accounting_period TO "${app_runtime_role}";
GRANT UPDATE (status, period_id, financial_year_start, checker_id, decision_reason, decision_idempotency_key,
    decided_at) ON accounting_period_request TO "${app_runtime_role}";
REVOKE DELETE, TRUNCATE ON accounting_period, accounting_financial_year, accounting_period_request,
    accounting_period_policy, accounting_period_event FROM "${app_runtime_role}";

---------------------------------------------------------------------------------------------------
-- Guards
---------------------------------------------------------------------------------------------------
CREATE FUNCTION reject_accounting_history_mutation() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    RAISE EXCEPTION '% is append-only', TG_TABLE_NAME USING ERRCODE = '23514';
END $$;
CREATE TRIGGER accounting_period_policy_immutable BEFORE UPDATE OR DELETE OR TRUNCATE ON accounting_period_policy
    FOR EACH STATEMENT EXECUTE FUNCTION reject_accounting_history_mutation();
CREATE TRIGGER accounting_period_event_immutable BEFORE UPDATE OR DELETE OR TRUNCATE ON accounting_period_event
    FOR EACH STATEMENT EXECUTE FUNCTION reject_accounting_history_mutation();

CREATE FUNCTION guard_accounting_period() RETURNS trigger
LANGUAGE plpgsql SET search_path = public, pg_temp AS $$
DECLARE
    -- Stored generated columns are not computed yet in a BEFORE trigger.
    year_start DATE := accounting_financial_year_start(NEW.starts_on);
BEGIN
    IF TG_OP = 'INSERT' THEN
        IF NEW.status <> 'OPEN' OR num_nonnulls(NEW.closing_started_by, NEW.closing_started_at,
                NEW.closed_by, NEW.closed_at) > 0 THEN
            RAISE EXCEPTION 'an accounting period must be created OPEN' USING ERRCODE = '23514';
        END IF;
    ELSE
        IF (NEW.tenant_id, NEW.id, NEW.origin) IS DISTINCT FROM (OLD.tenant_id, OLD.id, OLD.origin) THEN
            RAISE EXCEPTION 'accounting period identity is immutable' USING ERRCODE = '23514';
        END IF;
        IF (NEW.starts_on, NEW.ends_on) IS DISTINCT FROM (OLD.starts_on, OLD.ends_on) THEN
            IF OLD.origin <> 'MANUAL' OR OLD.status <> 'OPEN' OR NEW.status <> 'OPEN' THEN
                RAISE EXCEPTION 'only an OPEN manual accounting period can change its dates' USING ERRCODE = '23514';
            END IF;
            IF EXISTS (SELECT 1 FROM ledger_transaction
                       WHERE tenant_id = OLD.tenant_id AND period_id = OLD.id
                         AND txn_date NOT BETWEEN NEW.starts_on AND NEW.ends_on) THEN
                RAISE EXCEPTION 'the new dates would leave a posting outside its accounting period'
                    USING ERRCODE = '23514';
            END IF;
        END IF;

        IF NEW.status = 'OPEN' THEN
            IF OLD.status NOT IN ('OPEN', 'CLOSING') OR num_nonnulls(NEW.closing_started_by,
                    NEW.closing_started_at, NEW.closed_by, NEW.closed_at) > 0 THEN
                RAISE EXCEPTION 'invalid accounting period transition' USING ERRCODE = '23514';
            END IF;
        ELSIF NEW.status = 'CLOSING' THEN
            -- From OPEN when a close starts, and from CLOSED when part 2B reopens a period.
            IF NEW.closing_started_by IS NULL OR NEW.closing_started_at IS NULL
                    OR NEW.closed_by IS NOT NULL OR NEW.closed_at IS NOT NULL THEN
                RAISE EXCEPTION 'invalid accounting period transition' USING ERRCODE = '23514';
            END IF;
        ELSIF OLD.status = 'CLOSING' THEN
            IF NEW.closed_by IS NULL OR NEW.closed_at IS NULL OR NEW.closed_by = OLD.closing_started_by
                    OR (NEW.closing_started_by, NEW.closing_started_at)
                        IS DISTINCT FROM (OLD.closing_started_by, OLD.closing_started_at) THEN
                RAISE EXCEPTION 'closing an accounting period needs a second person' USING ERRCODE = '23514';
            END IF;
        ELSE
            RAISE EXCEPTION 'invalid accounting period transition' USING ERRCODE = '23514';
        END IF;
    END IF;

    -- Any path that adds a period, including a historical import, also gets its financial year.
    INSERT INTO accounting_financial_year(tenant_id, starts_on) VALUES (NEW.tenant_id, year_start)
        ON CONFLICT (tenant_id, starts_on) DO NOTHING;
    -- The share lock serializes this with a concurrent financial-year close.
    PERFORM 1 FROM accounting_financial_year
        WHERE tenant_id = NEW.tenant_id AND starts_on = year_start AND status = 'OPEN' FOR SHARE;
    IF NOT FOUND THEN
        RAISE EXCEPTION 'the financial year of this accounting period is closed' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END $$;
CREATE TRIGGER accounting_period_guard BEFORE INSERT OR UPDATE ON accounting_period
    FOR EACH ROW EXECUTE FUNCTION guard_accounting_period();

CREATE FUNCTION guard_accounting_financial_year() RETURNS trigger
LANGUAGE plpgsql SET search_path = public, pg_temp AS $$
BEGIN
    IF OLD.status <> 'OPEN' OR NEW.status <> 'CLOSED'
            OR (NEW.tenant_id, NEW.starts_on) IS DISTINCT FROM (OLD.tenant_id, OLD.starts_on) THEN
        RAISE EXCEPTION 'a financial year can only move from OPEN to CLOSED' USING ERRCODE = '23514';
    END IF;
    IF EXISTS (SELECT 1 FROM accounting_period WHERE tenant_id = NEW.tenant_id
               AND financial_year_start = NEW.starts_on AND status <> 'CLOSED') THEN
        RAISE EXCEPTION 'every accounting period of the financial year must be CLOSED first' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END $$;
CREATE TRIGGER accounting_financial_year_guard BEFORE UPDATE ON accounting_financial_year
    FOR EACH ROW EXECUTE FUNCTION guard_accounting_financial_year();

CREATE FUNCTION guard_accounting_period_request() RETURNS trigger
LANGUAGE plpgsql SET search_path = public, pg_temp AS $$
BEGIN
    IF TG_OP = 'INSERT' THEN
        IF NEW.status <> 'PENDING' THEN
            RAISE EXCEPTION 'an accounting period request must be raised as PENDING' USING ERRCODE = '23514';
        END IF;
        RETURN NEW;
    END IF;
    IF OLD.status <> 'PENDING' OR NEW.status = 'PENDING' THEN
        RAISE EXCEPTION 'an accounting period request is decided exactly once' USING ERRCODE = '23514';
    END IF;
    IF (NEW.id, NEW.tenant_id, NEW.kind, NEW.requested_mode, NEW.starts_on, NEW.ends_on, NEW.reason,
            NEW.maker_id, NEW.idempotency_key, NEW.requested_at)
       IS DISTINCT FROM
       (OLD.id, OLD.tenant_id, OLD.kind, OLD.requested_mode, OLD.starts_on, OLD.ends_on, OLD.reason,
            OLD.maker_id, OLD.idempotency_key, OLD.requested_at)
       -- Approval records the created period, and the year a mode change really starts from.
       OR (NEW.period_id IS DISTINCT FROM OLD.period_id AND OLD.kind <> 'MANUAL_CREATE')
       OR (NEW.financial_year_start IS DISTINCT FROM OLD.financial_year_start AND OLD.kind <> 'MODE_CHANGE') THEN
        RAISE EXCEPTION 'accounting period request fields are immutable' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END $$;
CREATE TRIGGER accounting_period_request_guard BEFORE INSERT OR UPDATE ON accounting_period_request
    FOR EACH ROW EXECUTE FUNCTION guard_accounting_period_request();

---------------------------------------------------------------------------------------------------
-- Generation
---------------------------------------------------------------------------------------------------
-- Serializes generation and period changes of one society. Postings do not take this lock.
CREATE FUNCTION lock_accounting_periods(p_tenant_id UUID) RETURNS void
LANGUAGE sql SET search_path = public, pg_temp AS $$
    SELECT pg_advisory_xact_lock(hashtextextended('societix.accounting-period:' || p_tenant_id::text, 0))
$$;

-- The mode for a financial year. A year before the first policy row (SOC-200 history) uses the first
-- policy, so the answer is defined for every year. NULL only if the society is not visible.
CREATE FUNCTION accounting_period_mode(p_tenant_id UUID, p_year_start DATE) RETURNS TEXT
LANGUAGE sql STABLE SET search_path = public, pg_temp AS $$
    SELECT coalesce(
        (SELECT mode FROM accounting_period_policy
         WHERE tenant_id = p_tenant_id AND effective_from <= p_year_start
         ORDER BY effective_from DESC, id DESC LIMIT 1),
        (SELECT mode FROM accounting_period_policy
         WHERE tenant_id = p_tenant_id
         ORDER BY effective_from, id DESC LIMIT 1))
$$;

-- Creates whatever a generated-mode society is missing up to p_as_of's financial year, and from 1 March
-- the next year too. It continues after the latest period, so it never touches or precedes existing
-- rows, catches up after missed runs, and does nothing when repeated. Returns the number created.
CREATE FUNCTION ensure_accounting_periods(p_tenant_id UUID, p_as_of DATE) RETURNS INTEGER
LANGUAGE plpgsql SET search_path = public, pg_temp AS $$
DECLARE
    target_year DATE := accounting_financial_year_start(p_as_of);
    next_start DATE;
    year_mode TEXT;
    year_count INTEGER;
    created_count INTEGER := 0;
BEGIN
    PERFORM lock_accounting_periods(p_tenant_id);
    IF p_as_of >= (target_year + interval '11 months')::date THEN
        target_year := (target_year + interval '1 year')::date;
    END IF;
    SELECT coalesce(max(ends_on) + 1, accounting_financial_year_start(p_as_of)) INTO next_start
    FROM accounting_period WHERE tenant_id = p_tenant_id;

    WHILE next_start <= target_year LOOP
        year_mode := accounting_period_mode(p_tenant_id, accounting_financial_year_start(next_start));
        IF year_mode IS NULL THEN
            RAISE EXCEPTION 'the society has no visible accounting period policy' USING ERRCODE = '23514';
        END IF;
        EXIT WHEN year_mode = 'MANUAL';
        IF next_start <> accounting_financial_year_start(next_start) THEN
            RAISE EXCEPTION 'generated accounting periods must start on 1 April' USING ERRCODE = '23514';
        END IF;

        WITH created AS (
            INSERT INTO accounting_period(tenant_id, starts_on, ends_on, origin)
            SELECT p_tenant_id, range.starts_on, range.ends_on, 'GENERATED'
            FROM accounting_period_ranges(next_start, year_mode) AS range
            RETURNING id, starts_on, ends_on
        ), audited AS (
            INSERT INTO accounting_period_event(tenant_id, action, period_id, financial_year_start, to_status)
            SELECT p_tenant_id, 'PERIOD_CREATED', id, next_start, 'OPEN' FROM created ORDER BY starts_on
        ), published AS (
            INSERT INTO outbox(id, tenant_id, event_type, payload)
            SELECT gen_random_uuid(), p_tenant_id, 'treasury.period.created', jsonb_build_object(
                'financialYearStart', next_start, 'origin', 'GENERATED',
                'periods', jsonb_agg(jsonb_build_object(
                    'periodId', id, 'startsOn', starts_on, 'endsOn', ends_on) ORDER BY starts_on))
            FROM created
        )
        SELECT count(*) INTO year_count FROM created;
        created_count := created_count + year_count;
        next_start := (next_start + interval '1 year')::date;
    END LOOP;
    RETURN created_count;
END $$;

-- SECURITY INVOKER: onboarding's transaction and tenant context govern these writes, as in V11.
-- Passing 1 April creates the current financial year only; the daily job adds the next one.
CREATE FUNCTION seed_new_society_accounting_periods() RETURNS trigger
LANGUAGE plpgsql SET search_path = public, pg_temp AS $$
DECLARE
    current_year DATE := accounting_financial_year_start((now() AT TIME ZONE 'Asia/Kolkata')::date);
BEGIN
    INSERT INTO accounting_period_policy(tenant_id, effective_from, mode)
    VALUES (NEW.tenant_id, current_year, NEW.onboarding_period_mode);
    PERFORM ensure_accounting_periods(NEW.tenant_id, current_year);
    RETURN NEW;
END $$;
CREATE TRIGGER society_accounting_periods AFTER INSERT ON society
    FOR EACH ROW EXECUTE FUNCTION seed_new_society_accounting_periods();

---------------------------------------------------------------------------------------------------
-- Backfill of existing societies, with V11's temporary SECURITY DEFINER helper
---------------------------------------------------------------------------------------------------
CREATE FUNCTION backfill_accounting_periods() RETURNS void
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = pg_catalog, public
AS $$
DECLARE
    current_year DATE := public.accounting_financial_year_start((now() AT TIME ZONE 'Asia/Kolkata')::date);
    society_id UUID;
    first_start DATE;
BEGIN
    IF EXISTS (SELECT 1 FROM public.accounting_period a JOIN public.accounting_period b
               ON b.tenant_id = a.tenant_id AND b.id > a.id
                  AND b.starts_on <= a.ends_on AND b.ends_on >= a.starts_on) THEN
        RAISE EXCEPTION 'V17 found overlapping accounting_period rows; correct them before upgrading';
    END IF;
    IF EXISTS (SELECT 1 FROM public.accounting_period
               WHERE public.accounting_financial_year_start(ends_on)
                  <> public.accounting_financial_year_start(starts_on)) THEN
        RAISE EXCEPTION 'V17 found accounting_period rows that cross 31 March; correct them before upgrading';
    END IF;

    INSERT INTO public.accounting_financial_year(tenant_id, starts_on)
    SELECT DISTINCT tenant_id, financial_year_start FROM public.accounting_period;

    FOR society_id, first_start IN
        SELECT society.id, (SELECT min(starts_on) FROM public.accounting_period WHERE tenant_id = society.id)
        FROM public.society ORDER BY society.id
    LOOP
        -- A society with its own period rows keeps them untouched and manages its dates itself.
        INSERT INTO public.accounting_period_policy(tenant_id, effective_from, mode)
        VALUES (society_id, public.accounting_financial_year_start(coalesce(first_start, current_year)),
                CASE WHEN first_start IS NULL THEN 'MONTHLY' ELSE 'MANUAL' END);
        PERFORM public.ensure_accounting_periods(society_id, current_year);
    END LOOP;
END $$;
REVOKE ALL ON FUNCTION backfill_accounting_periods() FROM PUBLIC;

-- The daily job needs to know which societies exist while the application role stays behind RLS.
-- This exposes society ids only; each society is then processed under its own app.tenant_id.
CREATE FUNCTION accounting_period_tenants(p_after UUID, p_limit INTEGER)
RETURNS TABLE (tenant_id UUID)
LANGUAGE sql
STABLE
SECURITY DEFINER
SET search_path = pg_catalog, public
AS $$
    SELECT society.id FROM public.society
    WHERE p_after IS NULL OR society.id > p_after
    ORDER BY society.id
    LIMIT GREATEST(p_limit, 0)
$$;
-- Fail loudly instead of returning nothing if the owner ever loses BYPASSRLS. Set separately because
-- CREATE FUNCTION would check the body as the migration role, which is itself subject to RLS.
ALTER FUNCTION accounting_period_tenants(UUID, INTEGER) SET row_security = off;
REVOKE ALL ON FUNCTION accounting_period_tenants(UUID, INTEGER) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION accounting_period_tenants(UUID, INTEGER) TO "${app_runtime_role}";

GRANT USAGE, CREATE ON SCHEMA public TO societix_outbox_queue_reader; -- CREATE is required to receive ownership
ALTER FUNCTION accounting_period_tenants(UUID, INTEGER) OWNER TO societix_outbox_queue_reader;
ALTER FUNCTION backfill_accounting_periods() OWNER TO societix_outbox_queue_reader;
REVOKE CREATE ON SCHEMA public FROM societix_outbox_queue_reader;

-- Permanent, for accounting_period_tenants. A later migration must not REVOKE SELECT ON society from this
-- role without granting this column again: a table-level REVOKE also removes column grants.
GRANT SELECT (id) ON society TO societix_outbox_queue_reader;
-- Temporary, for the backfill only. UPDATE is what PostgreSQL requires for the guard's FOR SHARE lock.
GRANT SELECT, INSERT ON accounting_period, accounting_period_policy, accounting_period_event
    TO societix_outbox_queue_reader;
GRANT SELECT, INSERT, UPDATE ON accounting_financial_year TO societix_outbox_queue_reader;
GRANT INSERT ON outbox TO societix_outbox_queue_reader;
DO $$ BEGIN
    EXECUTE format('GRANT EXECUTE ON FUNCTION backfill_accounting_periods() TO %I', session_user);
END $$;
SELECT backfill_accounting_periods();
DROP FUNCTION backfill_accounting_periods();
REVOKE SELECT, INSERT ON accounting_period, accounting_period_policy, accounting_period_event
    FROM societix_outbox_queue_reader;
REVOKE SELECT, INSERT, UPDATE ON accounting_financial_year FROM societix_outbox_queue_reader;
REVOKE INSERT ON outbox FROM societix_outbox_queue_reader;

---------------------------------------------------------------------------------------------------
-- Period invariants, added after the backfill has checked the existing rows
---------------------------------------------------------------------------------------------------
ALTER TABLE accounting_period
    ADD CONSTRAINT accounting_period_within_financial_year
        CHECK (accounting_financial_year_start(ends_on) = accounting_financial_year_start(starts_on)),
    ADD CONSTRAINT accounting_period_starts_on_unique UNIQUE (tenant_id, starts_on),
    ADD CONSTRAINT accounting_period_no_overlap
        EXCLUDE USING gist (tenant_id WITH =, daterange(starts_on, ends_on, '[]') WITH &&),
    ADD CONSTRAINT accounting_period_financial_year_fk
        FOREIGN KEY (tenant_id, financial_year_start) REFERENCES accounting_financial_year(tenant_id, starts_on);

-- Deferred, so a boundary move or a whole imported year is judged once at commit. Only the written
-- period's own neighbours are compared: adding years before the first period (SOC-200) is allowed as
-- long as they join up, and a gap that predates V17 does not block unrelated changes.
CREATE FUNCTION assert_accounting_period_contiguous() RETURNS trigger
LANGUAGE plpgsql SET search_path = public, pg_temp AS $$
DECLARE
    written accounting_period;
BEGIN
    -- Judge the final row: a later statement in the same transaction may have moved it again.
    SELECT * INTO written FROM accounting_period WHERE tenant_id = NEW.tenant_id AND id = NEW.id;
    IF NOT FOUND THEN -- no DELETE exists, so the row is hidden by a missing tenant context
        RAISE EXCEPTION 'the accounting period is not visible in this tenant context' USING ERRCODE = '23514';
    END IF;
    IF (SELECT max(ends_on) FROM accounting_period
            WHERE tenant_id = written.tenant_id AND ends_on < written.starts_on) <> written.starts_on - 1
       OR (SELECT min(starts_on) FROM accounting_period
            WHERE tenant_id = written.tenant_id AND starts_on > written.ends_on) <> written.ends_on + 1 THEN
        RAISE EXCEPTION 'accounting periods must not leave a gap' USING ERRCODE = '23514';
    END IF;
    RETURN NULL;
END $$;
CREATE CONSTRAINT TRIGGER accounting_period_contiguous AFTER INSERT OR UPDATE OF starts_on, ends_on ON accounting_period
    DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION assert_accounting_period_contiguous();

---------------------------------------------------------------------------------------------------
-- Posting rule and journal sealing
---------------------------------------------------------------------------------------------------
-- OPEN accepts both kinds, CLOSING accepts adjustments only, CLOSED accepts nothing. FOR SHARE makes a
-- posting and a status change of the same period wait for each other.
CREATE FUNCTION enforce_ledger_posting_period() RETURNS trigger
LANGUAGE plpgsql SET search_path = public, pg_temp AS $$
DECLARE
    period accounting_period;
BEGIN
    -- Always the top-level transaction id, even inside a savepoint; a caller cannot choose it.
    NEW.created_in_xact := pg_current_xact_id();

    SELECT * INTO period FROM accounting_period
        WHERE tenant_id = NEW.tenant_id AND id = NEW.period_id FOR SHARE;
    IF NOT FOUND THEN
        -- Under another society's context, or none, row-level security rejects the insert next.
        IF NOT EXISTS (SELECT 1 FROM society WHERE tenant_id = NEW.tenant_id) THEN
            RETURN NEW;
        END IF;
        RAISE EXCEPTION 'the accounting period does not exist' USING ERRCODE = '23503';
    END IF;
    IF NEW.txn_date NOT BETWEEN period.starts_on AND period.ends_on THEN
        RAISE EXCEPTION 'the accounting period does not contain the posting date' USING ERRCODE = '23514';
    END IF;
    IF period.status = 'CLOSED' OR (period.status = 'CLOSING' AND NEW.entry_kind <> 'ADJUSTMENT') THEN
        RAISE EXCEPTION 'the accounting period is % and does not accept this posting', period.status
            USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END $$;
CREATE TRIGGER ledger_header_posting_period BEFORE INSERT ON ledger_transaction
    FOR EACH ROW EXECUTE FUNCTION enforce_ledger_posting_period();

-- A committed journal is sealed. Without this, a balanced pair of lines could be added to an old
-- journal, even one in a CLOSED period, because V11 blocks only UPDATE and DELETE.
CREATE FUNCTION reject_sealed_journal_line() RETURNS trigger
LANGUAGE plpgsql SET search_path = public, pg_temp AS $$
DECLARE
    journal_xact XID8;
BEGIN
    SELECT created_in_xact INTO journal_xact FROM ledger_transaction
        WHERE tenant_id = NEW.tenant_id AND id = NEW.txn_id;
    IF NOT FOUND THEN
        -- Same reasoning as above. Raising here also closes the race where the foreign-key check would
        -- see a journal that another session commits a moment after this lookup.
        IF NOT EXISTS (SELECT 1 FROM society WHERE tenant_id = NEW.tenant_id) THEN
            RETURN NEW;
        END IF;
        RAISE EXCEPTION 'the ledger transaction does not exist' USING ERRCODE = '23503';
    END IF;
    IF journal_xact IS DISTINCT FROM pg_current_xact_id() THEN
        RAISE EXCEPTION 'a committed journal is sealed; post a new journal instead' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END $$;
CREATE TRIGGER ledger_entry_sealed_journal BEFORE INSERT ON ledger_entry
    FOR EACH ROW EXECUTE FUNCTION reject_sealed_journal_line();
