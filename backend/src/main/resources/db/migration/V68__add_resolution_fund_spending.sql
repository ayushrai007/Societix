-- SOC-163: capex voting linked to live fund balances. Stacked on V66 (#99, itself stacked on V56, #91); merges
-- after V67, since V61 to V67 are reserved by open PRs.
--
-- A resolution may propose spending from one or more of the society's fund accounts (ledger_account with
-- is_fund, such as 3100 Sinking Fund or 3200 Repair & Maintenance Fund), an amount from each. When it is put:
--   * each fund's balance is read from the posted ledger in the same statement that writes the line, and
--     stored with the time it was read, as the balance the vote opened on;
--   * a line whose amount exceeds that balance is refused, so a resolution never opens on money the fund
--     does not hold;
--   * the lines are frozen with the resolution: they are written in the transaction that puts it, add up to
--     its spend_minor, and never change.
-- Voters see the fund's live balance through the treasury module (FundBalances), which reads the same
-- ledger_fund_balance function, so the balance shown, the balance frozen and the balance checked are one
-- definition.

-- A fund account's balance: credits less debits of every posted entry on that account (funds are equity,
-- credit-normal). Posted entries never change (V11), so this is the live balance; nothing caches it. Only the
-- account itself is counted, not accounts below it, so a sub-account can never raise a parent's balance.
-- SECURITY INVOKER: row-level security limits it to the society bound for the caller.
CREATE FUNCTION ledger_fund_balance(p_tenant uuid, p_account bigint) RETURNS bigint
LANGUAGE sql STABLE SET search_path = pg_catalog AS $$
    SELECT coalesce(sum(e.credit_minor) - sum(e.debit_minor), 0)::bigint
    FROM public.ledger_entry e
    WHERE e.tenant_id = p_tenant AND e.account_id = p_account
$$;
REVOKE ALL ON FUNCTION ledger_fund_balance(uuid, bigint) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION ledger_fund_balance(uuid, bigint) TO "${app_runtime_role}";

-- The total the resolution proposes to spend, NULL when it spends nothing. Frozen with the resolution.
ALTER TABLE governance_resolution
    ADD COLUMN spend_minor bigint CHECK (spend_minor IS NULL OR spend_minor > 0);

-- One line per fund the resolution spends from. The account's code and name are copied from the chart, and
-- the balance and its time are read from the ledger, by the guard below; whatever the caller sends for them
-- is replaced.
CREATE TABLE governance_resolution_spend (
    tenant_id                uuid NOT NULL REFERENCES society (id),
    resolution_id            uuid NOT NULL,
    ledger_account_id        bigint NOT NULL,
    account_code             text NOT NULL,
    account_name             text NOT NULL,
    amount_minor             bigint NOT NULL CHECK (amount_minor > 0),
    balance_at_opening_minor bigint NOT NULL,
    balance_as_of            timestamptz NOT NULL,
    PRIMARY KEY (tenant_id, resolution_id, ledger_account_id),
    FOREIGN KEY (tenant_id, resolution_id) REFERENCES governance_resolution (tenant_id, id),
    FOREIGN KEY (tenant_id, ledger_account_id) REFERENCES ledger_account (tenant_id, id),
    CHECK (amount_minor <= balance_at_opening_minor)
);

ALTER TABLE governance_resolution_spend ENABLE ROW LEVEL SECURITY;
ALTER TABLE governance_resolution_spend FORCE ROW LEVEL SECURITY;
CREATE POLICY governance_resolution_spend_tenant_isolation ON governance_resolution_spend USING (
    tenant_id = CASE
        WHEN current_setting('app.tenant_id', true) ~* '^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$'
        THEN current_setting('app.tenant_id', true)::uuid ELSE NULL::uuid END
) WITH CHECK (
    tenant_id = CASE
        WHEN current_setting('app.tenant_id', true) ~* '^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$'
        THEN current_setting('app.tenant_id', true)::uuid ELSE NULL::uuid END
);

-- A line is written only for an open resolution that declares a spend, never past its declared total, only
-- for an active fund account, and only when the fund's live balance covers it. It runs as the caller, inside
-- the caller's society.
CREATE FUNCTION guard_governance_resolution_spend() RETURNS trigger
LANGUAGE plpgsql SET search_path = pg_catalog, public AS $$
DECLARE
    target public.governance_resolution;
    fund public.ledger_account;
    written bigint;
BEGIN
    IF TG_OP <> 'INSERT' THEN
        RAISE EXCEPTION 'a resolution''s spending never changes' USING ERRCODE = '23514';
    END IF;
    SELECT * INTO target FROM public.governance_resolution
    WHERE tenant_id = NEW.tenant_id AND id = NEW.resolution_id;
    IF NOT FOUND OR target.status <> 'OPEN' OR target.spend_minor IS NULL THEN
        RAISE EXCEPTION 'spending is written only with an open resolution that declares it' USING ERRCODE = '23514';
    END IF;
    SELECT coalesce(sum(s.amount_minor), 0) INTO written FROM public.governance_resolution_spend s
    WHERE s.tenant_id = NEW.tenant_id AND s.resolution_id = NEW.resolution_id;
    IF written + NEW.amount_minor > target.spend_minor THEN
        RAISE EXCEPTION 'a resolution''s spending lines add up to its declared spend' USING ERRCODE = '23514';
    END IF;
    SELECT * INTO fund FROM public.ledger_account
    WHERE tenant_id = NEW.tenant_id AND id = NEW.ledger_account_id;
    IF NOT FOUND OR NOT fund.is_fund OR NOT fund.active THEN
        RAISE EXCEPTION 'a resolution spends only from an active fund account' USING ERRCODE = '23514';
    END IF;
    NEW.account_code := fund.code;
    NEW.account_name := fund.name;
    NEW.balance_at_opening_minor := public.ledger_fund_balance(NEW.tenant_id, NEW.ledger_account_id);
    NEW.balance_as_of := statement_timestamp();
    IF NEW.amount_minor > NEW.balance_at_opening_minor THEN
        RAISE EXCEPTION 'the amount exceeds the fund''s balance' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END $$;
CREATE TRIGGER governance_resolution_spend_guard BEFORE INSERT OR UPDATE OR DELETE ON governance_resolution_spend
    FOR EACH ROW EXECUTE FUNCTION guard_governance_resolution_spend();

-- At commit, a resolution's lines add up to exactly its declared spend, so lines cannot be added after the
-- transaction that puts it (the guard refuses any line past the total) and none can be left out.
CREATE FUNCTION assert_governance_resolution_spend_complete() RETURNS trigger
LANGUAGE plpgsql SET search_path = pg_catalog, public AS $$
DECLARE
    declared bigint;
    written bigint;
BEGIN
    SELECT r.spend_minor INTO declared FROM public.governance_resolution r
    WHERE r.tenant_id = NEW.tenant_id AND r.id = NEW.id;
    SELECT sum(s.amount_minor) INTO written FROM public.governance_resolution_spend s
    WHERE s.tenant_id = NEW.tenant_id AND s.resolution_id = NEW.id;
    IF declared IS DISTINCT FROM written THEN
        RAISE EXCEPTION 'a resolution''s spending lines add up to its declared spend' USING ERRCODE = '23514';
    END IF;
    RETURN NULL;
END $$;
CREATE CONSTRAINT TRIGGER governance_resolution_spend_complete AFTER INSERT ON governance_resolution
    DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION assert_governance_resolution_spend_complete();

-- The declared spend is frozen with the rest of the resolution: V66's guard, with spend_minor added.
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
            NEW.pass_denominator, NEW.quorum_required, NEW.spend_minor)
       IS DISTINCT FROM
       (OLD.id, OLD.tenant_id, OLD.meeting_id, OLD.title, OLD.body, OLD.options, OLD.opens_at, OLD.closes_at,
            OLD.created_by, OLD.created_at, OLD.idempotency_key, OLD.pass_rule, OLD.pass_base, OLD.pass_numerator,
            OLD.pass_denominator, OLD.quorum_required, OLD.spend_minor)
       OR OLD.status <> 'OPEN' OR NEW.status <> 'CLOSED' THEN
        RAISE EXCEPTION 'a resolution cannot change after it is created, except to close once' USING ERRCODE = '23514';
    END IF;
    NEW.version := OLD.version + 1;
    RETURN NEW;
END $$;

REVOKE ALL ON FUNCTION guard_governance_resolution_spend() FROM PUBLIC;
REVOKE ALL ON FUNCTION assert_governance_resolution_spend_complete() FROM PUBLIC;
GRANT EXECUTE ON FUNCTION guard_governance_resolution_spend() TO "${app_runtime_role}";
GRANT EXECUTE ON FUNCTION assert_governance_resolution_spend_complete() TO "${app_runtime_role}";
GRANT SELECT, INSERT ON governance_resolution_spend TO "${app_runtime_role}";

-- The audit chain pins each spending resolution's opening balances: the RESOLUTION_SPENDING_FROZEN entry's
-- operation id is the first 16 bytes of the digest of its lines (docs/api/e-voting.md). Earlier actions are kept.
DO $$
DECLARE existing_check text;
BEGIN
    SELECT pg_get_expr(conbin, conrelid) INTO STRICT existing_check
    FROM pg_constraint
    WHERE conrelid = 'public.audit_log'::regclass AND conname = 'audit_log_action_check';
    ALTER TABLE audit_log DROP CONSTRAINT audit_log_action_check;
    EXECUTE format('ALTER TABLE audit_log ADD CONSTRAINT audit_log_action_check CHECK ((%s) OR action IN (%L))',
        existing_check, 'RESOLUTION_SPENDING_FROZEN');
END $$;
