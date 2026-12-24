-- SOC-100 part 2B: closing, reopening and the financial-year close. V17 already holds the columns, the
-- request kinds and the basic transition guards. This adds the rules that need other rows, so that direct
-- SQL cannot skip them, and the idempotency key of a close step. See docs/api/accounting-periods.md.

-- Set only on the history row of a start, confirm or reject, which have no request row to hold it.
ALTER TABLE accounting_period_event
    ADD COLUMN idempotency_key TEXT CHECK (length(btrim(idempotency_key)) > 0);
CREATE UNIQUE INDEX ux_accounting_period_event_idempotency
    ON accounting_period_event(tenant_id, idempotency_key) WHERE idempotency_key IS NOT NULL;

-- The trial balance of one period. A period without postings is balanced.
CREATE FUNCTION accounting_period_is_balanced(p_tenant_id UUID, p_period_id BIGINT) RETURNS BOOLEAN
LANGUAGE sql STABLE SET search_path = public, pg_temp AS $$
    SELECT coalesce(sum(entry.debit_minor), 0) = coalesce(sum(entry.credit_minor), 0)
    FROM ledger_transaction journal
    JOIN ledger_entry entry ON entry.tenant_id = journal.tenant_id AND entry.txn_id = journal.id
    WHERE journal.tenant_id = p_tenant_id AND journal.period_id = p_period_id
$$;

-- Runs after V17's accounting_period_guard (triggers fire in name order), which already limits the
-- transitions to OPEN -> CLOSING, CLOSING -> OPEN or CLOSED, and CLOSED -> CLOSING.
CREATE FUNCTION guard_accounting_period_transition() RETURNS trigger
LANGUAGE plpgsql SET search_path = public, pg_temp AS $$
BEGIN
    IF NEW.status = OLD.status THEN
        -- Otherwise the person who started a close could be swapped, which would defeat the second person.
        IF (NEW.closing_started_by, NEW.closing_started_at, NEW.closed_by, NEW.closed_at)
           IS DISTINCT FROM
           (OLD.closing_started_by, OLD.closing_started_at, OLD.closed_by, OLD.closed_at) THEN
            RAISE EXCEPTION 'the actors of an accounting period change only with its status' USING ERRCODE = '23514';
        END IF;
        RETURN NEW;
    END IF;

    -- The rules below read other periods, so transitions of one society run one at a time.
    PERFORM lock_accounting_periods(NEW.tenant_id);
    CASE OLD.status || '>' || NEW.status
        WHEN 'OPEN>CLOSING' THEN
            IF NEW.ends_on >= (clock_timestamp() AT TIME ZONE 'Asia/Kolkata')::date THEN
                RAISE EXCEPTION 'an accounting period cannot close before it has ended' USING ERRCODE = '23514';
            END IF;
            IF EXISTS (SELECT 1 FROM accounting_period WHERE tenant_id = NEW.tenant_id
                       AND starts_on < NEW.starts_on AND status <> 'CLOSED') THEN
                RAISE EXCEPTION 'every earlier accounting period must be CLOSED first' USING ERRCODE = '23514';
            END IF;
        WHEN 'CLOSING>CLOSED' THEN
            IF NOT accounting_period_is_balanced(NEW.tenant_id, NEW.id) THEN
                RAISE EXCEPTION 'the debits and credits of the accounting period differ' USING ERRCODE = '23514';
            END IF;
        WHEN 'CLOSING>OPEN' THEN
            IF EXISTS (SELECT 1 FROM accounting_period_request WHERE tenant_id = NEW.tenant_id
                       AND period_id = NEW.id AND kind = 'REOPEN' AND status = 'APPROVED') THEN
                RAISE EXCEPTION 'a reopened accounting period can only be closed again' USING ERRCODE = '23514';
            END IF;
        WHEN 'CLOSED>CLOSING' THEN
            IF EXISTS (SELECT 1 FROM accounting_period WHERE tenant_id = NEW.tenant_id
                       AND starts_on > NEW.starts_on AND status <> 'OPEN') THEN
                RAISE EXCEPTION 'only the most recent CLOSED accounting period can be reopened' USING ERRCODE = '23514';
            END IF;
            -- Decided after this close, so an approval cannot be used twice. Its maker counts as the
            -- person who started the new close, and therefore cannot confirm it.
            IF NOT EXISTS (SELECT 1 FROM accounting_period_request WHERE tenant_id = NEW.tenant_id
                           AND period_id = NEW.id AND kind = 'REOPEN' AND status = 'APPROVED'
                           AND maker_id = NEW.closing_started_by
                           AND (OLD.closed_at IS NULL OR decided_at >= OLD.closed_at)) THEN
                RAISE EXCEPTION 'reopening an accounting period needs an approved request' USING ERRCODE = '23514';
            END IF;
        ELSE
            RAISE EXCEPTION 'invalid accounting period transition' USING ERRCODE = '23514';
    END CASE;
    RETURN NEW;
END $$;
CREATE TRIGGER accounting_period_transition_guard BEFORE UPDATE ON accounting_period
    FOR EACH ROW EXECUTE FUNCTION guard_accounting_period_transition();

-- Adds to V17's accounting_financial_year_guard, which requires every period of the year to be CLOSED.
CREATE FUNCTION guard_accounting_financial_year_close() RETURNS trigger
LANGUAGE plpgsql SET search_path = public, pg_temp AS $$
BEGIN
    IF TG_OP = 'INSERT' THEN
        IF NEW.status <> 'OPEN' THEN
            RAISE EXCEPTION 'a financial year must be created OPEN' USING ERRCODE = '23514';
        END IF;
        RETURN NEW;
    END IF;

    PERFORM lock_accounting_periods(NEW.tenant_id);
    -- A closed year accepts no new period, so any uncovered day would stay uncovered for good. Periods never
    -- overlap (V17), so they cover the year exactly when they start on 1 April, end on 31 March and their
    -- days add up to the whole year.
    IF NOT coalesce((SELECT min(ends_on) IS NOT NULL
                            AND min(starts_on) = NEW.starts_on
                            AND max(ends_on) = (NEW.starts_on + interval '1 year' - interval '1 day')::date
                            AND sum(ends_on - starts_on + 1) = (NEW.starts_on + interval '1 year')::date - NEW.starts_on
                     FROM accounting_period
                     WHERE tenant_id = NEW.tenant_id AND financial_year_start = NEW.starts_on), false) THEN
        RAISE EXCEPTION 'the accounting periods of the financial year must cover 1 April to 31 March without a gap'
            USING ERRCODE = '23514';
    END IF;
    IF EXISTS (SELECT 1 FROM accounting_period_request
               WHERE tenant_id = NEW.tenant_id AND status = 'PENDING') THEN
        RAISE EXCEPTION 'an accounting period request is still pending' USING ERRCODE = '23514';
    END IF;
    IF NOT EXISTS (SELECT 1 FROM accounting_period_request WHERE tenant_id = NEW.tenant_id
                   AND kind = 'FINANCIAL_YEAR_CLOSE' AND status = 'APPROVED'
                   AND financial_year_start = NEW.starts_on AND checker_id = NEW.closed_by) THEN
        RAISE EXCEPTION 'closing a financial year needs an approved request' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END $$;
CREATE TRIGGER accounting_financial_year_transition_guard BEFORE INSERT OR UPDATE ON accounting_financial_year
    FOR EACH ROW EXECUTE FUNCTION guard_accounting_financial_year_close();
