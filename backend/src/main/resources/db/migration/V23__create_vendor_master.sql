-- SOC-112: one vendor master (DNC-14) with maker-checker bank account revisions. Payouts move from a
-- free-text vendor to vendor_id and snapshot the vendor's approved bank account when they are approved.
-- vendor_reference stays on vendor_payout as a display column.

CREATE TABLE vendor (
    id UUID PRIMARY KEY,
    tenant_id UUID NOT NULL REFERENCES society(id),
    legal_name VARCHAR(200) NOT NULL CHECK (length(btrim(legal_name)) > 0),
    display_name VARCHAR(120) NOT NULL CHECK (length(btrim(display_name)) > 0),
    gstin CHAR(15) CHECK (gstin ~ '^[0-9]{2}[A-Z]{5}[0-9]{4}[A-Z][1-9A-Z]Z[0-9A-Z]$'),
    -- AES-GCM ciphertext written by the application; the PAN is never stored in clear.
    pan_enc BYTEA CHECK (pan_enc IS NULL OR octet_length(pan_enc) > 12),
    tds_section_default VARCHAR(10) CHECK (tds_section_default ~ '^[0-9]{3}[A-Z]{0,3}$'),
    msme_udyam VARCHAR(19) CHECK (msme_udyam ~ '^UDYAM-[A-Z]{2}-[0-9]{2}-[0-9]{7}$'),
    category VARCHAR(40) NOT NULL CHECK (category ~ '^[A-Z][A-Z_]{0,39}$'),
    status VARCHAR(8) NOT NULL DEFAULT 'ACTIVE' CHECK (status IN ('ACTIVE', 'INACTIVE')),
    payable_account_id BIGINT,
    version BIGINT NOT NULL DEFAULT 0 CHECK (version >= 0),
    -- NULL only for vendors that this migration creates from existing payouts.
    created_by UUID REFERENCES identity_account(id),
    idempotency_key TEXT CHECK (length(btrim(idempotency_key)) BETWEEN 1 AND 200),
    -- The create request as first sent, so a replay of it still matches after the vendor is edited.
    -- The runtime role cannot update either column. The PAN stays encrypted, so it is kept apart.
    create_request_sha256 CHAR(64) CHECK (create_request_sha256 ~ '^[0-9a-f]{64}$'),
    create_pan_enc BYTEA CHECK (create_pan_enc IS NULL OR octet_length(create_pan_enc) > 12),
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    UNIQUE (tenant_id, id),
    UNIQUE (tenant_id, idempotency_key),
    CHECK ((created_by IS NULL) = (idempotency_key IS NULL)),
    CHECK (create_request_sha256 IS NOT NULL OR create_pan_enc IS NULL),
    CHECK (create_request_sha256 IS NULL OR idempotency_key IS NOT NULL),
    FOREIGN KEY (tenant_id, payable_account_id) REFERENCES ledger_account(tenant_id, id)
);
CREATE UNIQUE INDEX ux_vendor_gstin ON vendor(tenant_id, gstin) WHERE gstin IS NOT NULL;
CREATE INDEX ix_vendor_list ON vendor(tenant_id, status, display_name, id);

-- A revision is PROPOSED by one user and APPROVED by another. Approval opens valid_during; the next
-- approved revision closes it. At most one approved revision per vendor is current at a time.
CREATE TABLE vendor_bank_revision (
    id UUID PRIMARY KEY,
    tenant_id UUID NOT NULL REFERENCES society(id),
    vendor_id UUID NOT NULL,
    account_last4 CHAR(4) NOT NULL CHECK (account_last4 ~ '^[0-9]{4}$'),
    -- AES-GCM ciphertext of the full account number written by the application.
    account_enc BYTEA NOT NULL CHECK (octet_length(account_enc) > 12),
    ifsc CHAR(11) NOT NULL CHECK (ifsc ~ '^[A-Z]{4}0[A-Z0-9]{6}$'),
    beneficiary_name VARCHAR(140) NOT NULL CHECK (length(btrim(beneficiary_name)) > 0),
    status VARCHAR(8) NOT NULL DEFAULT 'PROPOSED' CHECK (status IN ('PROPOSED', 'APPROVED')),
    proposed_by UUID NOT NULL REFERENCES identity_account(id),
    proposed_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    approved_by UUID REFERENCES identity_account(id),
    approved_at TIMESTAMPTZ,
    valid_during TSTZRANGE,
    idempotency_key TEXT NOT NULL CHECK (length(btrim(idempotency_key)) BETWEEN 1 AND 200),
    UNIQUE (tenant_id, id),
    UNIQUE (tenant_id, vendor_id, id),
    UNIQUE (tenant_id, idempotency_key),
    FOREIGN KEY (tenant_id, vendor_id) REFERENCES vendor(tenant_id, id),
    CHECK (approved_by <> proposed_by),
    CHECK (
        (status = 'PROPOSED' AND approved_by IS NULL AND approved_at IS NULL AND valid_during IS NULL)
        OR (status = 'APPROVED' AND approved_by IS NOT NULL AND approved_at IS NOT NULL
            AND valid_during IS NOT NULL AND NOT isempty(valid_during)
            AND lower(valid_during) = approved_at)
    )
);
CREATE UNIQUE INDEX ux_vendor_bank_revision_current ON vendor_bank_revision(tenant_id, vendor_id)
    WHERE status = 'APPROVED' AND upper_inf(valid_during);
CREATE INDEX ix_vendor_bank_revision_vendor ON vendor_bank_revision(tenant_id, vendor_id, proposed_at DESC);

DO $$
DECLARE table_name TEXT;
BEGIN
    FOREACH table_name IN ARRAY ARRAY['vendor', 'vendor_bank_revision'] LOOP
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

GRANT SELECT, INSERT ON vendor, vendor_bank_revision TO "${app_runtime_role}";
GRANT UPDATE (legal_name, display_name, gstin, pan_enc, tds_section_default, msme_udyam, category,
        status, payable_account_id, version, updated_at)
    ON vendor TO "${app_runtime_role}";
GRANT UPDATE (status, approved_by, approved_at, valid_during) ON vendor_bank_revision TO "${app_runtime_role}";
REVOKE DELETE, TRUNCATE ON vendor, vendor_bank_revision FROM "${app_runtime_role}";

-- Bank details are append-only: a proposal can be approved once, and an approved revision can only be
-- closed when the next one is approved. Changing an account means proposing a new revision.
CREATE FUNCTION validate_vendor_bank_revision_change() RETURNS trigger
LANGUAGE plpgsql SET search_path = public, pg_temp AS $$
BEGIN
    IF TG_OP = 'DELETE' THEN
        RAISE EXCEPTION 'vendor bank revisions are append-only' USING ERRCODE = '23514';
    END IF;
    IF (NEW.tenant_id, NEW.id, NEW.vendor_id, NEW.account_last4, NEW.account_enc, NEW.ifsc,
            NEW.beneficiary_name, NEW.proposed_by, NEW.proposed_at, NEW.idempotency_key)
       IS DISTINCT FROM
       (OLD.tenant_id, OLD.id, OLD.vendor_id, OLD.account_last4, OLD.account_enc, OLD.ifsc,
            OLD.beneficiary_name, OLD.proposed_by, OLD.proposed_at, OLD.idempotency_key) THEN
        RAISE EXCEPTION 'proposed bank details are immutable' USING ERRCODE = '23514';
    END IF;
    IF OLD.status = 'PROPOSED' AND NEW.status = 'APPROVED' THEN
        IF NOT upper_inf(NEW.valid_during) THEN
            RAISE EXCEPTION 'an approved bank revision starts as the current one' USING ERRCODE = '23514';
        END IF;
    ELSIF OLD.status = 'APPROVED' AND NEW.status = 'APPROVED' THEN
        IF NEW.approved_by IS DISTINCT FROM OLD.approved_by
                OR NEW.approved_at IS DISTINCT FROM OLD.approved_at
                OR lower(NEW.valid_during) IS DISTINCT FROM lower(OLD.valid_during)
                OR NOT upper_inf(OLD.valid_during)
                OR upper_inf(NEW.valid_during) THEN
            RAISE EXCEPTION 'only the current bank revision can be closed, once' USING ERRCODE = '23514';
        END IF;
    ELSE
        RAISE EXCEPTION 'invalid bank revision change' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END $$;
CREATE TRIGGER vendor_bank_revision_change
    BEFORE UPDATE OR DELETE ON vendor_bank_revision
    FOR EACH ROW EXECUTE FUNCTION validate_vendor_bank_revision_change();

-- Payouts point at the vendor and, once approved, at the bank revision the checker approved.
ALTER TABLE vendor_payout
    ADD COLUMN vendor_id UUID,
    ADD COLUMN vendor_bank_revision_id UUID,
    ADD CONSTRAINT vendor_payout_vendor_fk
        FOREIGN KEY (tenant_id, vendor_id) REFERENCES vendor(tenant_id, id),
    ADD CONSTRAINT vendor_payout_bank_revision_fk
        FOREIGN KEY (tenant_id, vendor_id, vendor_bank_revision_id)
        REFERENCES vendor_bank_revision(tenant_id, vendor_id, id),
    -- Payouts approved before this migration have no snapshot; every new approval needs one.
    ADD CONSTRAINT vendor_payout_requested_has_no_bank_snapshot
        CHECK (status <> 'REQUESTED' OR vendor_bank_revision_id IS NULL);
CREATE INDEX ix_vendor_payout_vendor ON vendor_payout(tenant_id, vendor_id, status, payout_date);

-- Contracts (SOC-164) point at the vendor too, so a contract finds its payouts through vendor_id
-- rather than by matching free text. vendor_reference stays as the display copy.
ALTER TABLE vendor_contract
    ADD COLUMN vendor_id UUID,
    ADD CONSTRAINT vendor_contract_vendor_fk
        FOREIGN KEY (tenant_id, vendor_id) REFERENCES vendor(tenant_id, id);

-- The free-text references that payouts and contracts used before V23, each mapped to the vendor the
-- backfill made for it. A write from the pre-V23 app (below) is linked only through this map, never by
-- matching a name, because two vendors can share a display name.
CREATE TABLE vendor_legacy_reference (
    tenant_id UUID NOT NULL REFERENCES society(id),
    reference VARCHAR(200) NOT NULL CHECK (length(btrim(reference)) > 0),
    vendor_id UUID NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (tenant_id, reference),
    FOREIGN KEY (tenant_id, vendor_id) REFERENCES vendor(tenant_id, id)
);
ALTER TABLE vendor_legacy_reference ENABLE ROW LEVEL SECURITY;
ALTER TABLE vendor_legacy_reference FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation ON vendor_legacy_reference USING (
    tenant_id = CASE
        WHEN current_setting('app.tenant_id', true) ~* '^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$'
        THEN current_setting('app.tenant_id', true)::uuid ELSE NULL::uuid END
) WITH CHECK (
    tenant_id = CASE
        WHEN current_setting('app.tenant_id', true) ~* '^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$'
        THEN current_setting('app.tenant_id', true)::uuid ELSE NULL::uuid END
);
GRANT SELECT, INSERT ON vendor_legacy_reference TO "${app_runtime_role}";

-- Backfill: one vendor per distinct free-text reference in each society. The function runs as the
-- BYPASSRLS queue reader so forced RLS stays on for the runtime role; the grants are revoked below.
CREATE FUNCTION backfill_vendor_master() RETURNS void
LANGUAGE sql
SECURITY DEFINER
SET search_path = pg_catalog, public
AS $$
    INSERT INTO public.vendor(id, tenant_id, legal_name, display_name, category)
    SELECT gen_random_uuid(), references_by_society.tenant_id,
           left(references_by_society.reference, 200), left(references_by_society.reference, 120),
           'UNCATEGORISED'
    FROM (SELECT tenant_id, btrim(vendor_reference) AS reference FROM public.vendor_payout
          UNION
          SELECT tenant_id, btrim(vendor_reference) FROM public.vendor_contract)
        AS references_by_society;
    INSERT INTO public.vendor_legacy_reference(tenant_id, reference, vendor_id)
    SELECT tenant_id, legal_name, id FROM public.vendor WHERE created_by IS NULL
    ON CONFLICT (tenant_id, reference) DO NOTHING;
    UPDATE public.vendor_payout AS payout
    SET vendor_id = vendor.id
    FROM public.vendor AS vendor
    WHERE vendor.tenant_id = payout.tenant_id
      AND vendor.created_by IS NULL
      AND vendor.legal_name = left(btrim(payout.vendor_reference), 200);
    UPDATE public.vendor_contract AS contract
    SET vendor_id = vendor.id
    FROM public.vendor AS vendor
    WHERE vendor.tenant_id = contract.tenant_id
      AND vendor.created_by IS NULL
      AND vendor.legal_name = left(btrim(contract.vendor_reference), 200);
$$;
REVOKE ALL ON FUNCTION backfill_vendor_master() FROM PUBLIC;
GRANT USAGE, CREATE ON SCHEMA public TO societix_outbox_queue_reader;
GRANT SELECT, INSERT ON vendor TO societix_outbox_queue_reader;
GRANT SELECT, INSERT ON vendor_legacy_reference TO societix_outbox_queue_reader;
GRANT SELECT, UPDATE (vendor_id) ON vendor_payout TO societix_outbox_queue_reader;
GRANT SELECT, UPDATE (vendor_id) ON vendor_contract TO societix_outbox_queue_reader;
ALTER FUNCTION backfill_vendor_master() OWNER TO societix_outbox_queue_reader;
REVOKE CREATE ON SCHEMA public FROM societix_outbox_queue_reader;
DO $$ BEGIN
    EXECUTE format('GRANT EXECUTE ON FUNCTION backfill_vendor_master() TO %I', session_user);
END $$;
-- The transition trigger rejects any update that is not a status change; the backfill is not one.
ALTER TABLE vendor_payout DISABLE TRIGGER vendor_payout_transition;
SELECT backfill_vendor_master();
ALTER TABLE vendor_payout ENABLE TRIGGER vendor_payout_transition;
DROP FUNCTION backfill_vendor_master();
REVOKE SELECT, INSERT ON vendor FROM societix_outbox_queue_reader;
REVOKE SELECT, INSERT ON vendor_legacy_reference FROM societix_outbox_queue_reader;
REVOKE SELECT, UPDATE (vendor_id) ON vendor_payout FROM societix_outbox_queue_reader;
REVOKE SELECT ON vendor_payout FROM societix_outbox_queue_reader;
REVOKE SELECT, UPDATE (vendor_id) ON vendor_contract FROM societix_outbox_queue_reader;
REVOKE SELECT ON vendor_contract FROM societix_outbox_queue_reader;

ALTER TABLE vendor_payout ALTER COLUMN vendor_id SET NOT NULL;
ALTER TABLE vendor_contract ALTER COLUMN vendor_id SET NOT NULL;

-- Rollout compatibility: an instance still running the pre-V23 app (during a rolling deploy, or after
-- an app-only rollback) inserts payouts and contracts with a free-text vendor_reference and no
-- vendor_id. This trigger links such a row only through vendor_legacy_reference: a reference the
-- backfill mapped goes to that vendor. Any other reference, including one that merely matches a
-- current vendor's name, gets a new UNCATEGORISED vendor of its own (mapped, so later writes reuse
-- it). That vendor has no bank account, so its payouts cannot be approved until the committee
-- reconciles it; nothing is paid to a guessed payee. The current app always sends vendor_id, so the
-- trigger does nothing for it. Drop it in a later migration once no pre-V23 instance can run.
CREATE FUNCTION link_vendor_for_pre_v23_write() RETURNS trigger
LANGUAGE plpgsql SET search_path = public, pg_temp AS $$
DECLARE
    legacy_ref TEXT := left(btrim(NEW.vendor_reference), 200);
    linked UUID;
BEGIN
    IF NEW.vendor_id IS NOT NULL OR legacy_ref IS NULL OR legacy_ref = '' THEN
        RETURN NEW;
    END IF;
    -- Two such writes for a new name at once must not create the vendor twice.
    PERFORM pg_advisory_xact_lock(hashtextextended('societix.vendor-pre-v23:' || NEW.tenant_id || ':' || legacy_ref, 0));
    SELECT vendor_id INTO linked FROM vendor_legacy_reference
    WHERE tenant_id = NEW.tenant_id AND vendor_legacy_reference.reference = legacy_ref;
    IF linked IS NULL THEN
        INSERT INTO vendor(id, tenant_id, legal_name, display_name, category)
        VALUES (gen_random_uuid(), NEW.tenant_id, legacy_ref, left(legacy_ref, 120), 'UNCATEGORISED')
        RETURNING id INTO linked;
        INSERT INTO vendor_legacy_reference(tenant_id, reference, vendor_id) VALUES (NEW.tenant_id, legacy_ref, linked);
    END IF;
    NEW.vendor_id := linked;
    RETURN NEW;
END $$;
CREATE TRIGGER vendor_payout_pre_v23_vendor BEFORE INSERT ON vendor_payout
    FOR EACH ROW EXECUTE FUNCTION link_vendor_for_pre_v23_write();
CREATE TRIGGER vendor_contract_pre_v23_vendor BEFORE INSERT ON vendor_contract
    FOR EACH ROW EXECUTE FUNCTION link_vendor_for_pre_v23_write();
CREATE INDEX ix_vendor_contract_vendor_id ON vendor_contract(tenant_id, vendor_id);
GRANT UPDATE (vendor_bank_revision_id) ON vendor_payout TO "${app_runtime_role}";

-- Replaces SOC-106's transition check. New rules: the vendor is immutable, approval snapshots the
-- vendor's current approved bank revision, approval can be revoked (APPROVED -> REQUESTED) when the
-- bank account changes, and submission refuses a snapshot that is no longer current.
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

    IF OLD.status = 'REQUESTED' AND NEW.status = 'APPROVED' THEN
        IF NEW.checker_id IS NULL OR NEW.checker_id = OLD.maker_id
                OR NEW.approved_at IS NULL
                OR NEW.submitted_at IS NOT NULL OR NEW.provider_reference IS NOT NULL
                OR NEW.ledger_transaction_id IS NOT NULL OR NEW.executed_at IS NOT NULL THEN
            RAISE EXCEPTION 'approval requires a checker different from the maker' USING ERRCODE = '23514';
        END IF;
        -- Rollout compatibility: the pre-V23 app approves without a bank snapshot. Take the vendor's
        -- current approved account for it, under the same vendor lock the new app takes, so a bank
        -- account change either finishes first (and this sees the new account) or waits for this
        -- approval and then revokes it. With no approved account, the approval is refused below.
        IF NEW.vendor_bank_revision_id IS NULL THEN
            PERFORM 1 FROM vendor WHERE tenant_id = NEW.tenant_id AND id = NEW.vendor_id FOR SHARE;
            SELECT revision.id INTO NEW.vendor_bank_revision_id FROM vendor_bank_revision revision
            WHERE revision.tenant_id = NEW.tenant_id AND revision.vendor_id = NEW.vendor_id
              AND revision.status = 'APPROVED' AND upper_inf(revision.valid_during);
        END IF;
        IF NOT EXISTS (
                SELECT 1 FROM vendor_bank_revision revision
                WHERE revision.tenant_id = NEW.tenant_id AND revision.vendor_id = NEW.vendor_id
                  AND revision.id = NEW.vendor_bank_revision_id
                  AND revision.status = 'APPROVED' AND upper_inf(revision.valid_during)) THEN
            RAISE EXCEPTION 'approval requires the vendor''s current approved bank account' USING ERRCODE = '23514';
        END IF;
    ELSIF OLD.status = 'APPROVED' AND NEW.status = 'REQUESTED' THEN
        IF NEW.checker_id IS NOT NULL OR NEW.approved_at IS NOT NULL
                OR NEW.vendor_bank_revision_id IS NOT NULL
                OR NEW.submitted_at IS NOT NULL OR NEW.provider_reference IS NOT NULL
                OR NEW.ledger_transaction_id IS NOT NULL OR NEW.executed_at IS NOT NULL THEN
            RAISE EXCEPTION 'revoking an approval clears the checker and the bank snapshot' USING ERRCODE = '23514';
        END IF;
    ELSIF OLD.status = 'APPROVED' AND NEW.status = 'SUBMITTED' THEN
        IF OLD.vendor_bank_revision_id IS NULL THEN
            -- Approved before V23, when vendors had no bank accounts. Such an approval is revoked when
            -- the vendor's first bank account is approved, and must then be approved again.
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
    ELSIF OLD.status = 'SUBMITTED' AND NEW.status = 'EXECUTED' THEN
        IF NEW.checker_id IS DISTINCT FROM OLD.checker_id
                OR NEW.approved_at IS DISTINCT FROM OLD.approved_at
                OR NEW.vendor_bank_revision_id IS DISTINCT FROM OLD.vendor_bank_revision_id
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

-- A payout can now be approved more than once (after a revocation), so the audit row of each action
-- is unique per idempotency key rather than per action.
ALTER TABLE payout_action DROP CONSTRAINT payout_action_tenant_id_payout_id_action_key;
ALTER TABLE payout_action ADD CONSTRAINT payout_action_once_per_key
    UNIQUE (tenant_id, payout_id, action, idempotency_key);
ALTER TABLE payout_action DROP CONSTRAINT payout_action_action_check;
ALTER TABLE payout_action ADD CONSTRAINT payout_action_action_check
    CHECK (action IN ('REQUESTED', 'APPROVED', 'APPROVAL_REPEATED', 'APPROVAL_REVOKED', 'SUBMITTED', 'EXECUTED'));

-- Audit chain (SOC-40): bank revisions, approval revocations and re-approvals.
ALTER TABLE audit_log DROP CONSTRAINT audit_log_action_check;
ALTER TABLE audit_log ADD CONSTRAINT audit_log_action_check CHECK (action IN (
    'LEDGER_POSTED', 'PAYOUT_REQUESTED', 'PAYOUT_APPROVED', 'PAYOUT_APPROVAL_REVOKED',
    'PAYOUT_SUBMITTED', 'PAYOUT_EXECUTED', 'VENDOR_BANK_REVISION_PROPOSED',
    'VENDOR_BANK_REVISION_APPROVED', 'VOTE_RECORDED', 'DATA_DELETED',
    -- SOC-164 (V20)
    'COMMITTEE_ACCESS_TRANSFERRED', 'BANK_SIGNATORIES_CHANGED'
));

-- audit_log keeps one row per (action, operation_id). A revocation and a re-approval of the same
-- payout use an operation ID derived from the payout and the bank revision involved, which is unique
-- because each revocation is caused by a newer approved revision.
CREATE OR REPLACE FUNCTION audit_payout_transition() RETURNS trigger
LANGUAGE plpgsql SET search_path = pg_catalog, public AS $$
BEGIN
    IF TG_OP = 'UPDATE' THEN
        IF OLD.status = NEW.status THEN
            RETURN NEW;
        END IF;
        IF OLD.status = 'APPROVED' AND NEW.status = 'REQUESTED' THEN
            INSERT INTO public.audit_log (tenant_id, action, operation_id)
            VALUES (NEW.tenant_id, 'PAYOUT_APPROVAL_REVOKED', md5('payout-approval-revoked:' || NEW.id
                || ':' || coalesce(OLD.vendor_bank_revision_id::text, 'none'))::uuid);
            RETURN NEW;
        END IF;
        IF NEW.status = 'APPROVED' AND EXISTS (
                SELECT 1 FROM public.audit_log
                WHERE tenant_id = NEW.tenant_id AND action = 'PAYOUT_APPROVED' AND operation_id = NEW.id) THEN
            INSERT INTO public.audit_log (tenant_id, action, operation_id)
            VALUES (NEW.tenant_id, 'PAYOUT_APPROVED',
                md5('payout-reapproved:' || NEW.id || ':' || NEW.vendor_bank_revision_id)::uuid);
            RETURN NEW;
        END IF;
    END IF;
    INSERT INTO public.audit_log (tenant_id, action, operation_id)
    VALUES (NEW.tenant_id, 'PAYOUT_' || NEW.status, NEW.id);
    RETURN NEW;
END $$;

CREATE FUNCTION audit_vendor_bank_revision() RETURNS trigger
LANGUAGE plpgsql SET search_path = pg_catalog, public AS $$
BEGIN
    IF TG_OP = 'INSERT' THEN
        INSERT INTO public.audit_log (tenant_id, action, operation_id)
        VALUES (NEW.tenant_id, 'VENDOR_BANK_REVISION_PROPOSED', NEW.id);
    ELSIF OLD.status = 'PROPOSED' AND NEW.status = 'APPROVED' THEN
        INSERT INTO public.audit_log (tenant_id, action, operation_id)
        VALUES (NEW.tenant_id, 'VENDOR_BANK_REVISION_APPROVED', NEW.id);
    END IF;
    RETURN NEW;
END $$;
CREATE TRIGGER vendor_bank_revision_audit AFTER INSERT OR UPDATE OF status ON vendor_bank_revision
    FOR EACH ROW EXECUTE FUNCTION audit_vendor_bank_revision();

-- Contract renewal reminders (SOC-112, now that SOC-164 has merged). A contract with an end date and a
-- renewal notice period is due for a reminder on ends_on minus the notice days. The daily due-work job
-- claims one reminder per contract and date here before it announces it, so a repeated or concurrent
-- run never announces the same reminder twice, and a changed end date gives a new reminder.
ALTER TABLE vendor_contract ADD COLUMN renewal_reminder_on DATE GENERATED ALWAYS AS (
    CASE WHEN ends_on IS NOT NULL AND renewal_notice_days IS NOT NULL THEN ends_on - renewal_notice_days END
) STORED;
CREATE INDEX ix_vendor_contract_renewal_due ON vendor_contract(tenant_id, renewal_reminder_on)
    WHERE status = 'ACTIVE' AND renewal_reminder_on IS NOT NULL;

CREATE TABLE vendor_contract_renewal_reminder (
    tenant_id UUID NOT NULL,
    contract_id UUID NOT NULL,
    reminder_on DATE NOT NULL,
    claimed_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (tenant_id, contract_id, reminder_on),
    FOREIGN KEY (tenant_id, contract_id) REFERENCES vendor_contract(tenant_id, id)
);
ALTER TABLE vendor_contract_renewal_reminder ENABLE ROW LEVEL SECURITY;
ALTER TABLE vendor_contract_renewal_reminder FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation ON vendor_contract_renewal_reminder USING (
    tenant_id = CASE
        WHEN current_setting('app.tenant_id', true) ~* '^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$'
        THEN current_setting('app.tenant_id', true)::uuid ELSE NULL::uuid END
) WITH CHECK (
    tenant_id = CASE
        WHEN current_setting('app.tenant_id', true) ~* '^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$'
        THEN current_setting('app.tenant_id', true)::uuid ELSE NULL::uuid END
);
GRANT SELECT, INSERT ON vendor_contract_renewal_reminder TO "${app_runtime_role}";
