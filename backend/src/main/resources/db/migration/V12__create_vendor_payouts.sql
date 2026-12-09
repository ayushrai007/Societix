-- SOC-106: maker-checker vendor payouts with tax tracking and auditable execution.
-- Lifecycle: REQUESTED -> APPROVED -> SUBMITTED -> EXECUTED. SUBMITTED means the payout was handed
-- to the payment aggregator (ADR-0003). Only verified provider confirmation moves it to EXECUTED,
-- and only then is the ledger journal posted.
CREATE TABLE vendor_payout (
    id UUID PRIMARY KEY,
    tenant_id UUID NOT NULL REFERENCES society(id),
    vendor_reference TEXT NOT NULL CHECK (length(btrim(vendor_reference)) > 0),
    payout_date DATE NOT NULL,
    base_amount_minor BIGINT NOT NULL CHECK (base_amount_minor > 0),
    gst_input_tax_minor BIGINT NOT NULL CHECK (gst_input_tax_minor >= 0),
    tds_withheld_minor BIGINT NOT NULL CHECK (tds_withheld_minor >= 0),
    net_amount_minor BIGINT GENERATED ALWAYS AS
        (base_amount_minor + gst_input_tax_minor - tds_withheld_minor) STORED,
    status TEXT NOT NULL DEFAULT 'REQUESTED'
        CHECK (status IN ('REQUESTED', 'APPROVED', 'SUBMITTED', 'EXECUTED')),
    maker_id UUID NOT NULL,
    checker_id UUID,
    ledger_transaction_id UUID,
    idempotency_key TEXT NOT NULL CHECK (length(btrim(idempotency_key)) > 0),
    requested_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    approved_at TIMESTAMPTZ,
    submitted_at TIMESTAMPTZ,
    -- Payment-aggregator payout or bank transfer reference (for example the UTR).
    provider_reference TEXT CHECK (length(btrim(provider_reference)) > 0),
    executed_at TIMESTAMPTZ,
    UNIQUE (tenant_id, id),
    UNIQUE (tenant_id, idempotency_key),
    UNIQUE (tenant_id, provider_reference),
    FOREIGN KEY (tenant_id, ledger_transaction_id)
        REFERENCES ledger_transaction(tenant_id, id),
    CHECK (net_amount_minor > 0),
    CHECK (checker_id IS NULL OR checker_id <> maker_id),
    CHECK (
        (status = 'REQUESTED' AND checker_id IS NULL AND approved_at IS NULL
            AND submitted_at IS NULL AND provider_reference IS NULL
            AND ledger_transaction_id IS NULL AND executed_at IS NULL)
        OR (status = 'APPROVED' AND checker_id IS NOT NULL AND approved_at IS NOT NULL
            AND submitted_at IS NULL AND provider_reference IS NULL
            AND ledger_transaction_id IS NULL AND executed_at IS NULL)
        OR (status = 'SUBMITTED' AND checker_id IS NOT NULL AND approved_at IS NOT NULL
            AND submitted_at IS NOT NULL AND provider_reference IS NULL
            AND ledger_transaction_id IS NULL AND executed_at IS NULL)
        OR (status = 'EXECUTED' AND checker_id IS NOT NULL AND approved_at IS NOT NULL
            AND submitted_at IS NOT NULL AND provider_reference IS NOT NULL
            AND ledger_transaction_id IS NOT NULL AND executed_at IS NOT NULL)
    )
);

CREATE TABLE payout_action (
    id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    tenant_id UUID NOT NULL,
    payout_id UUID NOT NULL,
    action TEXT NOT NULL CHECK (action IN ('REQUESTED', 'APPROVED', 'SUBMITTED', 'EXECUTED')),
    -- A user acts on every step except EXECUTED, which the payment aggregator confirms.
    actor_id UUID,
    -- The caller's Idempotency-Key, or the provider event ID for EXECUTED.
    idempotency_key TEXT NOT NULL CHECK (length(btrim(idempotency_key)) > 0),
    acted_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    -- One audit row per state change; retries are absorbed by the payout state machine.
    UNIQUE (tenant_id, payout_id, action),
    CHECK ((action = 'EXECUTED') = (actor_id IS NULL)),
    FOREIGN KEY (tenant_id, payout_id) REFERENCES vendor_payout(tenant_id, id)
);

CREATE INDEX ix_vendor_payout_status ON vendor_payout(tenant_id, status, requested_at);
CREATE INDEX ix_payout_action_payout ON payout_action(tenant_id, payout_id, acted_at);

DO $$
DECLARE table_name TEXT;
BEGIN
    FOREACH table_name IN ARRAY ARRAY['vendor_payout', 'payout_action'] LOOP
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

GRANT SELECT, INSERT ON vendor_payout, payout_action TO "${app_runtime_role}";
GRANT UPDATE (status, checker_id, approved_at, submitted_at, provider_reference,
        ledger_transaction_id, executed_at)
    ON vendor_payout TO "${app_runtime_role}";
GRANT USAGE ON SEQUENCE payout_action_id_seq TO "${app_runtime_role}";

CREATE FUNCTION validate_vendor_payout_transition() RETURNS trigger
LANGUAGE plpgsql SET search_path = public, pg_temp AS $$
BEGIN
    IF (NEW.tenant_id, NEW.id, NEW.vendor_reference, NEW.payout_date,
            NEW.base_amount_minor, NEW.gst_input_tax_minor, NEW.tds_withheld_minor,
            NEW.maker_id, NEW.idempotency_key, NEW.requested_at)
       IS DISTINCT FROM
       (OLD.tenant_id, OLD.id, OLD.vendor_reference, OLD.payout_date,
            OLD.base_amount_minor, OLD.gst_input_tax_minor, OLD.tds_withheld_minor,
            OLD.maker_id, OLD.idempotency_key, OLD.requested_at) THEN
        RAISE EXCEPTION 'payout request fields are immutable' USING ERRCODE = '23514';
    END IF;

    IF OLD.status = 'REQUESTED' AND NEW.status = 'APPROVED' THEN
        IF NEW.checker_id IS NULL OR NEW.checker_id = OLD.maker_id
                OR NEW.approved_at IS NULL
                OR NEW.submitted_at IS NOT NULL OR NEW.provider_reference IS NOT NULL
                OR NEW.ledger_transaction_id IS NOT NULL OR NEW.executed_at IS NOT NULL THEN
            RAISE EXCEPTION 'approval requires a checker different from the maker' USING ERRCODE = '23514';
        END IF;
    ELSIF OLD.status = 'APPROVED' AND NEW.status = 'SUBMITTED' THEN
        IF NEW.checker_id IS DISTINCT FROM OLD.checker_id
                OR NEW.approved_at IS DISTINCT FROM OLD.approved_at
                OR NEW.submitted_at IS NULL OR NEW.provider_reference IS NOT NULL
                OR NEW.ledger_transaction_id IS NOT NULL OR NEW.executed_at IS NOT NULL THEN
            RAISE EXCEPTION 'submission requires an approved payout' USING ERRCODE = '23514';
        END IF;
    ELSIF OLD.status = 'SUBMITTED' AND NEW.status = 'EXECUTED' THEN
        IF NEW.checker_id IS DISTINCT FROM OLD.checker_id
                OR NEW.approved_at IS DISTINCT FROM OLD.approved_at
                OR NEW.submitted_at IS DISTINCT FROM OLD.submitted_at
                OR NEW.provider_reference IS NULL
                OR NEW.ledger_transaction_id IS NULL OR NEW.executed_at IS NULL THEN
            RAISE EXCEPTION 'execution requires a submitted payout, provider confirmation, and ledger transaction'
                USING ERRCODE = '23514';
        END IF;
    ELSE
        RAISE EXCEPTION 'invalid payout status transition' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END $$;

CREATE TRIGGER vendor_payout_transition
    BEFORE UPDATE ON vendor_payout
    FOR EACH ROW EXECUTE FUNCTION validate_vendor_payout_transition();

CREATE FUNCTION reject_payout_history_mutation() RETURNS trigger
LANGUAGE plpgsql AS $$
BEGIN
    RAISE EXCEPTION 'payout history is append-only' USING ERRCODE = '23514';
END $$;

CREATE TRIGGER vendor_payout_no_delete
    BEFORE DELETE ON vendor_payout
    FOR EACH ROW EXECUTE FUNCTION reject_payout_history_mutation();
CREATE TRIGGER payout_action_immutable
    BEFORE UPDATE OR DELETE ON payout_action
    FOR EACH ROW EXECUTE FUNCTION reject_payout_history_mutation();
REVOKE DELETE, TRUNCATE ON vendor_payout, payout_action FROM "${app_runtime_role}";

-- Standard accounts needed by the documented vendor-payout journal.
CREATE FUNCTION seed_payout_accounts(society_id UUID) RETURNS void
LANGUAGE sql SET search_path = public, pg_temp AS $$
    INSERT INTO ledger_account(tenant_id, code, name, type, normal_side, is_fund)
    SELECT society_id, code, name, type, normal_side, FALSE FROM (VALUES
        ('1000', 'Bank - Operating', 'ASSET', 'D'),
        ('1300', 'GST Input Tax Credit', 'ASSET', 'D'),
        ('2100', 'TDS Payable', 'LIABILITY', 'C'),
        ('5000', 'Vendor Expense', 'EXPENSE', 'D')
    ) AS accounts(code, name, type, normal_side)
    ON CONFLICT (tenant_id, code) DO NOTHING;
$$;

CREATE FUNCTION seed_new_society_payout_accounts() RETURNS trigger
LANGUAGE plpgsql SET search_path = public, pg_temp AS $$
BEGIN
    PERFORM seed_payout_accounts(NEW.tenant_id);
    RETURN NEW;
END $$;

CREATE TRIGGER society_payout_accounts AFTER INSERT ON society
    FOR EACH ROW EXECUTE FUNCTION seed_new_society_payout_accounts();

-- Backfill existing tenants without weakening forced RLS for the runtime role.
CREATE FUNCTION backfill_payout_accounts() RETURNS void
LANGUAGE sql
SECURITY DEFINER
SET search_path = pg_catalog, public
AS $$
    INSERT INTO public.ledger_account(tenant_id, code, name, type, normal_side, is_fund)
    SELECT society.id, accounts.code, accounts.name, accounts.type, accounts.normal_side, FALSE
    FROM public.society
    CROSS JOIN (VALUES
        ('1000', 'Bank - Operating', 'ASSET', 'D'),
        ('1300', 'GST Input Tax Credit', 'ASSET', 'D'),
        ('2100', 'TDS Payable', 'LIABILITY', 'C'),
        ('5000', 'Vendor Expense', 'EXPENSE', 'D')
    ) AS accounts(code, name, type, normal_side)
    ON CONFLICT (tenant_id, code) DO NOTHING;
$$;
REVOKE ALL ON FUNCTION backfill_payout_accounts() FROM PUBLIC;
GRANT USAGE, CREATE ON SCHEMA public TO societix_outbox_queue_reader;
GRANT SELECT ON society TO societix_outbox_queue_reader;
GRANT SELECT, INSERT ON ledger_account TO societix_outbox_queue_reader;
GRANT USAGE ON SEQUENCE ledger_account_id_seq TO societix_outbox_queue_reader;
ALTER FUNCTION backfill_payout_accounts() OWNER TO societix_outbox_queue_reader;
REVOKE CREATE ON SCHEMA public FROM societix_outbox_queue_reader;
DO $$ BEGIN
    EXECUTE format('GRANT EXECUTE ON FUNCTION backfill_payout_accounts() TO %I', session_user);
END $$;
SELECT backfill_payout_accounts();
DROP FUNCTION backfill_payout_accounts();
REVOKE SELECT ON society FROM societix_outbox_queue_reader;
REVOKE SELECT, INSERT ON ledger_account FROM societix_outbox_queue_reader;
REVOKE USAGE ON SEQUENCE ledger_account_id_seq FROM societix_outbox_queue_reader;
