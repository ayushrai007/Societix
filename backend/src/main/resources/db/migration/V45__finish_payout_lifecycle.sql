-- SOC-111: the payout lifecycle ends. A checker rejects a requested payout with a reason; its maker
-- cancels it before approval; the payment aggregator reports a failure or a return. Where the payout
-- journal was already posted, a failure or a return posts a reversal journal. Provider callbacks are
-- stored once per (provider, merchant reference, event id), and a provider success that cannot be
-- booked because its period is closed opens a reconciliation case instead of failing.

-- 1. New statuses and their closing details ----------------------------------------------------------
DO $$
DECLARE constraint_name TEXT;
BEGIN
    FOR constraint_name IN
        SELECT conname FROM pg_constraint
        WHERE conrelid = 'vendor_payout'::regclass AND contype = 'c'
          AND pg_get_constraintdef(oid) LIKE '%SUBMITTED%'
    LOOP
        EXECUTE format('ALTER TABLE vendor_payout DROP CONSTRAINT %I', constraint_name);
    END LOOP;
END $$;

ALTER TABLE vendor_payout
    ADD COLUMN closed_by UUID,
    ADD COLUMN closed_at TIMESTAMPTZ,
    ADD COLUMN close_reason VARCHAR(500),
    ADD COLUMN reversal_transaction_id UUID,
    ADD CONSTRAINT vendor_payout_status_check CHECK (status IN (
        'REQUESTED', 'APPROVED', 'SUBMITTED', 'EXECUTED', 'REJECTED', 'CANCELLED', 'FAILED', 'RETURNED')),
    ADD CONSTRAINT vendor_payout_reversal_fk FOREIGN KEY (tenant_id, reversal_transaction_id)
        REFERENCES ledger_transaction(tenant_id, id),
    ADD CONSTRAINT vendor_payout_state_check CHECK (
        (status IN ('REQUESTED', 'REJECTED', 'CANCELLED') AND checker_id IS NULL AND approved_at IS NULL
            AND submitted_at IS NULL AND provider_reference IS NULL
            AND ledger_transaction_id IS NULL AND executed_at IS NULL)
        OR (status = 'APPROVED' AND checker_id IS NOT NULL AND approved_at IS NOT NULL
            AND submitted_at IS NULL AND provider_reference IS NULL
            AND ledger_transaction_id IS NULL AND executed_at IS NULL)
        OR (status IN ('SUBMITTED', 'FAILED') AND checker_id IS NOT NULL AND approved_at IS NOT NULL
            AND submitted_at IS NOT NULL AND provider_reference IS NULL
            AND ledger_transaction_id IS NULL AND executed_at IS NULL)
        OR (status IN ('EXECUTED', 'FAILED', 'RETURNED') AND checker_id IS NOT NULL AND approved_at IS NOT NULL
            AND submitted_at IS NOT NULL AND provider_reference IS NOT NULL
            AND ledger_transaction_id IS NOT NULL AND executed_at IS NOT NULL)),
    -- A closed payout says who or what closed it, when and why. The provider closes FAILED and RETURNED.
    ADD CONSTRAINT vendor_payout_closed_check CHECK (
        (status IN ('REJECTED', 'CANCELLED', 'FAILED', 'RETURNED'))
            = (closed_at IS NOT NULL AND close_reason IS NOT NULL AND length(btrim(close_reason)) > 0)
        AND (status IN ('REJECTED', 'CANCELLED')) = (closed_by IS NOT NULL)
        AND (status <> 'REJECTED' OR closed_by <> maker_id)
        AND (status <> 'CANCELLED' OR closed_by = maker_id)),
    -- A posted journal is reversed when the money did not stay with the vendor; nothing else is.
    ADD CONSTRAINT vendor_payout_reversal_check CHECK (
        (reversal_transaction_id IS NOT NULL)
            = (status IN ('FAILED', 'RETURNED') AND ledger_transaction_id IS NOT NULL));

GRANT UPDATE (closed_by, closed_at, close_reason, reversal_transaction_id) ON vendor_payout TO "${app_runtime_role}";

-- The transition rules with the four endings added. Request fields stay immutable as before.
CREATE OR REPLACE FUNCTION validate_vendor_payout_transition() RETURNS trigger
LANGUAGE plpgsql SET search_path = public, pg_temp AS $$
BEGIN
    IF (NEW.tenant_id, NEW.id, NEW.vendor_reference, NEW.vendor_id, NEW.payout_date,
            NEW.base_amount_minor, NEW.gst_input_tax_minor, NEW.tds_withheld_minor,
            NEW.maker_id, NEW.idempotency_key, NEW.requested_at)
       IS DISTINCT FROM
       (OLD.tenant_id, OLD.id, OLD.vendor_reference, OLD.vendor_id, OLD.payout_date,
            OLD.base_amount_minor, OLD.gst_input_tax_minor, OLD.tds_withheld_minor,
            OLD.maker_id, OLD.idempotency_key, OLD.requested_at) THEN
        RAISE EXCEPTION 'payout request fields are immutable' USING ERRCODE = '23514';
    END IF;
    IF OLD.status IN ('REJECTED', 'CANCELLED', 'FAILED', 'RETURNED') THEN
        RAISE EXCEPTION 'a closed payout cannot change' USING ERRCODE = '23514';
    END IF;

    IF OLD.status = 'REQUESTED' AND NEW.status = 'APPROVED' THEN
        IF NEW.checker_id IS NULL OR NEW.checker_id = OLD.maker_id
                OR NEW.approved_at IS NULL
                OR NEW.submitted_at IS NOT NULL OR NEW.provider_reference IS NOT NULL
                OR NEW.ledger_transaction_id IS NOT NULL OR NEW.executed_at IS NOT NULL THEN
            RAISE EXCEPTION 'approval requires a checker different from the maker' USING ERRCODE = '23514';
        END IF;
        -- SOC-112 rollout boundary, kept from V23: only an app that marks its statements may approve.
        IF current_setting('societix.payout_writer', true) IS DISTINCT FROM 'v23' THEN
            RAISE EXCEPTION 'payout approval runs only on upgraded instances (SOC-112 rollout boundary)'
                USING ERRCODE = '23514';
        END IF;
        IF NOT EXISTS (
                SELECT 1 FROM vendor_bank_revision revision
                WHERE revision.tenant_id = NEW.tenant_id AND revision.vendor_id = NEW.vendor_id
                  AND revision.id = NEW.vendor_bank_revision_id
                  AND revision.status = 'APPROVED' AND upper_inf(revision.valid_during)) THEN
            RAISE EXCEPTION 'approval requires the vendor''s current approved bank account' USING ERRCODE = '23514';
        END IF;
    ELSIF OLD.status = 'REQUESTED' AND NEW.status IN ('REJECTED', 'CANCELLED') THEN
        IF NEW.vendor_bank_revision_id IS NOT NULL THEN
            RAISE EXCEPTION 'a rejected or cancelled payout has no bank snapshot' USING ERRCODE = '23514';
        END IF;
    ELSIF OLD.status = 'APPROVED' AND NEW.status = 'REQUESTED' THEN
        IF NEW.checker_id IS NOT NULL OR NEW.approved_at IS NOT NULL
                OR NEW.vendor_bank_revision_id IS NOT NULL
                OR NEW.submitted_at IS NOT NULL OR NEW.provider_reference IS NOT NULL
                OR NEW.ledger_transaction_id IS NOT NULL OR NEW.executed_at IS NOT NULL THEN
            RAISE EXCEPTION 'revoking an approval clears the checker and the bank snapshot' USING ERRCODE = '23514';
        END IF;
    ELSIF OLD.status = 'APPROVED' AND NEW.status = 'SUBMITTED' THEN
        IF current_setting('societix.payout_writer', true) IS DISTINCT FROM 'v23' THEN
            RAISE EXCEPTION 'payout submission runs only on upgraded instances (SOC-112 rollout boundary)'
                USING ERRCODE = '23514';
        END IF;
        IF OLD.vendor_bank_revision_id IS NULL THEN
            -- Approved before V23, when vendors had no bank accounts (kept from V23).
            RAISE EXCEPTION 'the payout was approved before its vendor had an approved bank account; approve the account, then approve the payout again'
                USING ERRCODE = '23514';
        END IF;
        IF NEW.checker_id IS DISTINCT FROM OLD.checker_id
                OR NEW.approved_at IS DISTINCT FROM OLD.approved_at
                OR NEW.vendor_bank_revision_id IS DISTINCT FROM OLD.vendor_bank_revision_id
                OR NEW.submitted_at IS NULL OR NEW.provider_reference IS NOT NULL
                OR NEW.ledger_transaction_id IS NOT NULL OR NEW.executed_at IS NOT NULL THEN
            RAISE EXCEPTION 'submission requires an approved payout' USING ERRCODE = '23514';
        END IF;
        IF NOT EXISTS (
                SELECT 1 FROM vendor_bank_revision revision
                WHERE revision.tenant_id = NEW.tenant_id AND revision.vendor_id = NEW.vendor_id
                  AND revision.id = NEW.vendor_bank_revision_id
                  AND revision.status = 'APPROVED' AND upper_inf(revision.valid_during)) THEN
            RAISE EXCEPTION 'the vendor''s bank account changed after approval; the payout must be re-approved'
                USING ERRCODE = '23514';
        END IF;
    ELSIF OLD.status = 'SUBMITTED' AND NEW.status IN ('EXECUTED', 'FAILED')
            OR OLD.status = 'EXECUTED' AND NEW.status IN ('FAILED', 'RETURNED') THEN
        IF NEW.checker_id IS DISTINCT FROM OLD.checker_id
                OR NEW.approved_at IS DISTINCT FROM OLD.approved_at
                OR NEW.vendor_bank_revision_id IS DISTINCT FROM OLD.vendor_bank_revision_id
                OR NEW.submitted_at IS DISTINCT FROM OLD.submitted_at THEN
            RAISE EXCEPTION 'a provider result keeps the approval and the submission' USING ERRCODE = '23514';
        END IF;
        IF NEW.status = 'EXECUTED' AND (NEW.provider_reference IS NULL
                OR NEW.ledger_transaction_id IS NULL OR NEW.executed_at IS NULL) THEN
            RAISE EXCEPTION 'execution requires a submitted payout, provider confirmation, and ledger transaction'
                USING ERRCODE = '23514';
        END IF;
        IF OLD.status = 'EXECUTED' AND (NEW.provider_reference IS DISTINCT FROM OLD.provider_reference
                OR NEW.ledger_transaction_id IS DISTINCT FROM OLD.ledger_transaction_id
                OR NEW.executed_at IS DISTINCT FROM OLD.executed_at) THEN
            RAISE EXCEPTION 'a failure or return after execution keeps the executed journal' USING ERRCODE = '23514';
        END IF;
    ELSE
        RAISE EXCEPTION 'invalid payout status transition' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END $$;

ALTER TABLE payout_action DROP CONSTRAINT payout_action_action_check;
ALTER TABLE payout_action ADD CONSTRAINT payout_action_action_check CHECK (action IN (
    'REQUESTED', 'APPROVED', 'APPROVAL_REPEATED', 'APPROVAL_REVOKED', 'SUBMITTED', 'EXECUTED',
    'REJECTED', 'CANCELLED', 'FAILED', 'RETURNED', 'HANDED_TO_PROVIDER', 'RECONCILIATION_OPENED'));
-- The provider (no user) acts on its own results and on the hand-off.
DO $$
DECLARE constraint_name TEXT;
BEGIN
    FOR constraint_name IN
        SELECT conname FROM pg_constraint
        WHERE conrelid = 'payout_action'::regclass AND contype = 'c'
          AND pg_get_constraintdef(oid) LIKE '%actor_id IS NULL%'
    LOOP
        EXECUTE format('ALTER TABLE payout_action DROP CONSTRAINT %I', constraint_name);
    END LOOP;
END $$;
ALTER TABLE payout_action ADD CONSTRAINT payout_action_actor_check CHECK (
    (action IN ('EXECUTED', 'FAILED', 'RETURNED', 'HANDED_TO_PROVIDER', 'RECONCILIATION_OPENED')) = (actor_id IS NULL));

-- Each new ending goes to the audit chain as PAYOUT_<status>; the existing allowlist is kept.
DO $$
DECLARE current_check TEXT;
BEGIN
    SELECT pg_get_expr(conbin, conrelid) INTO current_check FROM pg_constraint
    WHERE conrelid = 'audit_log'::regclass AND conname = 'audit_log_action_check';
    EXECUTE 'ALTER TABLE audit_log DROP CONSTRAINT audit_log_action_check';
    EXECUTE format('ALTER TABLE audit_log ADD CONSTRAINT audit_log_action_check CHECK ((%s) OR action IN (%L, %L, %L, %L))',
        current_check, 'PAYOUT_REJECTED', 'PAYOUT_CANCELLED', 'PAYOUT_FAILED', 'PAYOUT_RETURNED');
END $$;

-- 2. Provider inbox ----------------------------------------------------------------------------------
CREATE TABLE payout_provider_event (
    id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    tenant_id UUID NOT NULL REFERENCES society(id),
    provider VARCHAR(40) NOT NULL CHECK (provider ~ '^[a-z0-9-]{1,40}$'),
    -- The payout ID the provider echoes back.
    merchant_ref VARCHAR(200) NOT NULL CHECK (length(btrim(merchant_ref)) > 0),
    event_id VARCHAR(200) NOT NULL CHECK (length(btrim(event_id)) > 0),
    event_type TEXT NOT NULL CHECK (event_type IN ('PAYOUT_SUCCESS', 'PAYOUT_FAILED', 'PAYOUT_RETURNED')),
    -- SHA-256 of the signed body; a redelivery with another body is refused.
    digest BYTEA NOT NULL CHECK (octet_length(digest) = 32),
    payout_id UUID NOT NULL,
    outcome TEXT NOT NULL CHECK (outcome IN ('APPLIED', 'RECONCILIATION', 'REFUSED')),
    detail VARCHAR(500),
    received_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    UNIQUE (provider, merchant_ref, event_id),
    UNIQUE (tenant_id, id),
    FOREIGN KEY (tenant_id, payout_id) REFERENCES vendor_payout(tenant_id, id)
);
CREATE INDEX ix_payout_provider_event_payout ON payout_provider_event(tenant_id, payout_id, received_at);

-- 3. Reconciliation cases ------------------------------------------------------------------------------
-- A provider success that cannot be booked (its period is closed, or no period covers it) waits here.
CREATE TABLE payout_reconciliation_case (
    id UUID PRIMARY KEY,
    tenant_id UUID NOT NULL REFERENCES society(id),
    payout_id UUID NOT NULL,
    provider_event_id BIGINT NOT NULL,
    provider_reference VARCHAR(200) NOT NULL,
    amount_minor BIGINT NOT NULL CHECK (amount_minor > 0),
    reason VARCHAR(500) NOT NULL CHECK (length(btrim(reason)) > 0),
    status TEXT NOT NULL DEFAULT 'OPEN' CHECK (status IN ('OPEN')),
    opened_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    UNIQUE (tenant_id, id),
    UNIQUE (tenant_id, payout_id, provider_reference),
    FOREIGN KEY (tenant_id, payout_id) REFERENCES vendor_payout(tenant_id, id),
    FOREIGN KEY (tenant_id, provider_event_id) REFERENCES payout_provider_event(tenant_id, id)
);

-- 4. Hand-off to the provider -------------------------------------------------------------------------
-- One row once a submitted payout reaches the provider adapter; the replay job re-sends payouts without one.
CREATE TABLE payout_provider_submission (
    tenant_id UUID NOT NULL REFERENCES society(id),
    payout_id UUID NOT NULL,
    provider VARCHAR(40) NOT NULL,
    provider_payout_id VARCHAR(200) NOT NULL CHECK (length(btrim(provider_payout_id)) > 0),
    handed_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (tenant_id, payout_id),
    FOREIGN KEY (tenant_id, payout_id) REFERENCES vendor_payout(tenant_id, id)
);

DO $$
DECLARE table_name TEXT;
BEGIN
    FOREACH table_name IN ARRAY ARRAY['payout_provider_event', 'payout_reconciliation_case',
            'payout_provider_submission'] LOOP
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
GRANT SELECT, INSERT ON payout_provider_event, payout_reconciliation_case, payout_provider_submission
    TO "${app_runtime_role}";
GRANT USAGE ON SEQUENCE payout_provider_event_id_seq TO "${app_runtime_role}";

-- 5. Cross-society lookups for the webhook and the replay job (the V18 gate pattern) -----------------
-- The provider names only a payout ID. This returns that payout's society and nothing else.
CREATE FUNCTION payout_society(payout UUID) RETURNS UUID
LANGUAGE sql STABLE SECURITY DEFINER SET search_path = pg_catalog, pg_temp AS $$
    SELECT tenant_id FROM public.vendor_payout WHERE id = payout
$$;
-- Societies with a submitted payout that has not reached the provider adapter.
CREATE FUNCTION payout_submission_tenants(after_id UUID, page_size INTEGER) RETURNS TABLE (tenant_id UUID)
LANGUAGE sql STABLE SECURITY DEFINER SET search_path = pg_catalog, pg_temp AS $$
    SELECT DISTINCT payout.tenant_id FROM public.vendor_payout payout
    WHERE payout.status = 'SUBMITTED' AND (after_id IS NULL OR payout.tenant_id > after_id)
      AND NOT EXISTS (SELECT 1 FROM public.payout_provider_submission submission
                      WHERE submission.tenant_id = payout.tenant_id AND submission.payout_id = payout.id)
    ORDER BY payout.tenant_id LIMIT least(greatest(page_size, 1), 200)
$$;
REVOKE ALL ON FUNCTION payout_society(UUID) FROM PUBLIC;
REVOKE ALL ON FUNCTION payout_submission_tenants(UUID, INTEGER) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION payout_society(UUID) TO "${app_runtime_role}";
GRANT EXECUTE ON FUNCTION payout_submission_tenants(UUID, INTEGER) TO "${app_runtime_role}";
GRANT SELECT (id, tenant_id, status) ON vendor_payout TO societix_outbox_queue_reader;
GRANT SELECT (tenant_id, payout_id) ON payout_provider_submission TO societix_outbox_queue_reader;
GRANT USAGE, CREATE ON SCHEMA public TO societix_outbox_queue_reader;
ALTER FUNCTION payout_society(UUID) OWNER TO societix_outbox_queue_reader;
ALTER FUNCTION payout_submission_tenants(UUID, INTEGER) OWNER TO societix_outbox_queue_reader;
REVOKE CREATE ON SCHEMA public FROM societix_outbox_queue_reader;
