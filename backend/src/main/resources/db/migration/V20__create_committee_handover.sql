-- SOC-164: committee handover pack.
--
-- Treasury records (owned by the treasury module):
--   vendor_contract   vendor contracts, linked to vendor payouts through vendor_reference.
--   bank_account      society bank accounts. Only the last four digits of the account number are
--                     ever stored, so no full account number can reach a log, an error or a pack.
--   bank_signatory    who may sign for each account, with effective dates. Rows are never deleted:
--                     a change ends the current rows and inserts new ones.
-- Governance records (owned by the governance module):
--   committee_term(_seat)               who sits on each committee, in which role, and when.
--   committee_handover                  one outgoing -> incoming committee change.
--   committee_handover_signatory_plan   the bank signatories the handover will install.
--   committee_handover_pack             durable, versioned snapshots of the handover pack.
--   committee_access_change             the role change each membership received on transfer.
--   committee_handover_acknowledgement  incoming members confirming receipt of the pack.
--   ticket / ticket_event               resident and committee tickets (the pack's open items).
--
-- Every table is tenant-owned with forced, fail-closed row-level security.

CREATE TABLE vendor_contract (
    id UUID PRIMARY KEY,
    tenant_id UUID NOT NULL REFERENCES society(id),
    -- The same vendor reference that vendor_payout uses, so a contract links to its payouts.
    vendor_reference TEXT NOT NULL CHECK (length(btrim(vendor_reference)) BETWEEN 1 AND 200),
    vendor_name TEXT NOT NULL CHECK (length(btrim(vendor_name)) BETWEEN 1 AND 200),
    scope TEXT NOT NULL CHECK (length(btrim(scope)) BETWEEN 1 AND 2000),
    contract_value_minor BIGINT NOT NULL CHECK (contract_value_minor >= 0),
    starts_on DATE NOT NULL,
    ends_on DATE,
    renewal_type TEXT NOT NULL CHECK (renewal_type IN ('NONE', 'AUTO_RENEW', 'RENEW_ON_NOTICE')),
    renewal_notice_days INTEGER CHECK (renewal_notice_days BETWEEN 0 AND 365),
    document_reference TEXT CHECK (length(btrim(document_reference)) BETWEEN 1 AND 500),
    status TEXT NOT NULL DEFAULT 'ACTIVE' CHECK (status IN ('ACTIVE', 'TERMINATED')),
    terminated_on DATE,
    created_by_membership_id UUID NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    UNIQUE (tenant_id, id),
    CHECK (ends_on IS NULL OR ends_on >= starts_on),
    CHECK ((renewal_type = 'NONE') = (renewal_notice_days IS NULL)),
    CHECK ((status = 'TERMINATED') = (terminated_on IS NOT NULL)),
    CHECK (terminated_on IS NULL OR terminated_on >= starts_on),
    FOREIGN KEY (tenant_id, created_by_membership_id) REFERENCES society_membership(tenant_id, id)
);

CREATE INDEX ix_vendor_contract_vendor ON vendor_contract(tenant_id, vendor_reference);
CREATE INDEX ix_vendor_contract_listing ON vendor_contract(tenant_id, starts_on, id);

CREATE TABLE bank_account (
    id UUID PRIMARY KEY,
    tenant_id UUID NOT NULL REFERENCES society(id),
    account_label TEXT NOT NULL CHECK (length(btrim(account_label)) BETWEEN 1 AND 100),
    bank_name TEXT NOT NULL CHECK (length(btrim(bank_name)) BETWEEN 1 AND 100),
    ifsc TEXT NOT NULL CHECK (ifsc ~ '^[A-Z]{4}0[A-Z0-9]{6}$'),
    account_number_last4 TEXT NOT NULL CHECK (account_number_last4 ~ '^[0-9]{4}$'),
    created_by_membership_id UUID NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    UNIQUE (tenant_id, id),
    UNIQUE (tenant_id, account_label),
    FOREIGN KEY (tenant_id, created_by_membership_id) REFERENCES society_membership(tenant_id, id)
);

CREATE TABLE bank_signatory (
    id UUID PRIMARY KEY,
    tenant_id UUID NOT NULL,
    bank_account_id UUID NOT NULL,
    membership_id UUID NOT NULL,
    -- A signatory may sign from effective_from up to, but not including, effective_to.
    effective_from DATE NOT NULL,
    effective_to DATE,
    -- What installed or ended the row, e.g. 'bank-account-created', 'signatory-change:<uuid>' or
    -- 'committee-handover:<uuid>'.
    change_reference TEXT NOT NULL CHECK (length(btrim(change_reference)) BETWEEN 1 AND 200),
    ended_reference TEXT CHECK (length(btrim(ended_reference)) BETWEEN 1 AND 200),
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    FOREIGN KEY (tenant_id, bank_account_id) REFERENCES bank_account(tenant_id, id),
    CHECK (effective_to IS NULL OR effective_to >= effective_from),
    CHECK ((effective_to IS NULL) = (ended_reference IS NULL)),
    FOREIGN KEY (tenant_id, membership_id) REFERENCES society_membership(tenant_id, id)
);

CREATE UNIQUE INDEX ux_bank_signatory_period
    ON bank_signatory(tenant_id, bank_account_id, membership_id, effective_from);
CREATE INDEX ix_bank_signatory_account ON bank_signatory(tenant_id, bank_account_id, effective_from);

CREATE TABLE committee_term (
    id UUID PRIMARY KEY,
    tenant_id UUID NOT NULL REFERENCES society(id),
    -- PROPOSED: elected, waiting for the handover. ACTIVE: holds committee access. ENDED: handed
    -- over. WITHDRAWN: a proposed term whose handover was cancelled.
    status TEXT NOT NULL CHECK (status IN ('PROPOSED', 'ACTIVE', 'ENDED', 'WITHDRAWN')),
    elected_on DATE,
    starts_on DATE,
    ends_on DATE,
    recorded_by_membership_id UUID NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    UNIQUE (tenant_id, id),
    CHECK (
        (status IN ('PROPOSED', 'WITHDRAWN') AND starts_on IS NULL AND ends_on IS NULL)
        OR (status = 'ACTIVE' AND starts_on IS NOT NULL AND ends_on IS NULL)
        OR (status = 'ENDED' AND starts_on IS NOT NULL AND ends_on IS NOT NULL AND ends_on >= starts_on)
    ),
    CHECK (elected_on IS NULL OR starts_on IS NULL OR elected_on <= starts_on),
    FOREIGN KEY (tenant_id, recorded_by_membership_id) REFERENCES society_membership(tenant_id, id)
);

CREATE UNIQUE INDEX ux_committee_term_one_active ON committee_term(tenant_id) WHERE status = 'ACTIVE';
CREATE UNIQUE INDEX ux_committee_term_one_proposed ON committee_term(tenant_id) WHERE status = 'PROPOSED';

CREATE TABLE committee_term_seat (
    tenant_id UUID NOT NULL,
    term_id UUID NOT NULL,
    membership_id UUID NOT NULL,
    role TEXT NOT NULL CHECK (role IN ('SECRETARY', 'TREASURER', 'COMMITTEE_MEMBER')),
    PRIMARY KEY (tenant_id, term_id, membership_id, role),
    FOREIGN KEY (tenant_id, term_id) REFERENCES committee_term(tenant_id, id),
    FOREIGN KEY (tenant_id, membership_id) REFERENCES society_membership(tenant_id, id)
);

CREATE TABLE committee_handover (
    id UUID PRIMARY KEY,
    tenant_id UUID NOT NULL REFERENCES society(id),
    outgoing_term_id UUID NOT NULL,
    incoming_term_id UUID NOT NULL,
    status TEXT NOT NULL DEFAULT 'DRAFT'
        CHECK (status IN ('DRAFT', 'TRANSFERRED', 'ACKNOWLEDGED', 'CANCELLED')),
    created_by_membership_id UUID NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    transferred_by_membership_id UUID,
    transferred_at TIMESTAMPTZ,
    transferred_pack_version INTEGER,
    cancelled_by_membership_id UUID,
    cancelled_at TIMESTAMPTZ,
    UNIQUE (tenant_id, id),
    FOREIGN KEY (tenant_id, outgoing_term_id) REFERENCES committee_term(tenant_id, id),
    FOREIGN KEY (tenant_id, incoming_term_id) REFERENCES committee_term(tenant_id, id),
    CHECK (outgoing_term_id <> incoming_term_id),
    CHECK (
        (status = 'DRAFT' AND transferred_at IS NULL AND transferred_by_membership_id IS NULL
            AND transferred_pack_version IS NULL AND cancelled_at IS NULL
            AND cancelled_by_membership_id IS NULL)
        OR (status IN ('TRANSFERRED', 'ACKNOWLEDGED') AND transferred_at IS NOT NULL
            AND transferred_by_membership_id IS NOT NULL AND transferred_pack_version IS NOT NULL
            AND cancelled_at IS NULL AND cancelled_by_membership_id IS NULL)
        OR (status = 'CANCELLED' AND transferred_at IS NULL AND transferred_by_membership_id IS NULL
            AND transferred_pack_version IS NULL AND cancelled_at IS NOT NULL
            AND cancelled_by_membership_id IS NOT NULL)
    ),
    FOREIGN KEY (tenant_id, created_by_membership_id) REFERENCES society_membership(tenant_id, id),
    FOREIGN KEY (tenant_id, transferred_by_membership_id) REFERENCES society_membership(tenant_id, id),
    FOREIGN KEY (tenant_id, cancelled_by_membership_id) REFERENCES society_membership(tenant_id, id)
);

CREATE UNIQUE INDEX ux_committee_handover_one_draft ON committee_handover(tenant_id) WHERE status = 'DRAFT';
CREATE INDEX ix_committee_handover_listing ON committee_handover(tenant_id, created_at, id);

CREATE TABLE committee_handover_signatory_plan (
    tenant_id UUID NOT NULL,
    handover_id UUID NOT NULL,
    bank_account_id UUID NOT NULL,
    membership_id UUID NOT NULL,
    PRIMARY KEY (tenant_id, handover_id, bank_account_id, membership_id),
    FOREIGN KEY (tenant_id, handover_id) REFERENCES committee_handover(tenant_id, id),
    FOREIGN KEY (tenant_id, bank_account_id) REFERENCES bank_account(tenant_id, id),
    FOREIGN KEY (tenant_id, membership_id) REFERENCES society_membership(tenant_id, id)
);

CREATE TABLE committee_handover_pack (
    id UUID PRIMARY KEY,
    tenant_id UUID NOT NULL,
    handover_id UUID NOT NULL,
    version INTEGER NOT NULL CHECK (version > 0),
    generated_by_membership_id UUID NOT NULL,
    generated_at TIMESTAMPTZ NOT NULL,
    content JSONB NOT NULL CHECK (jsonb_typeof(content) = 'object'),
    -- SHA-256 of content::text, so anyone can re-check that a stored version was not altered.
    content_sha256 TEXT NOT NULL CHECK (content_sha256 ~ '^[0-9a-f]{64}$'),
    UNIQUE (tenant_id, handover_id, version),
    FOREIGN KEY (tenant_id, handover_id) REFERENCES committee_handover(tenant_id, id),
    FOREIGN KEY (tenant_id, generated_by_membership_id) REFERENCES society_membership(tenant_id, id)
);

CREATE TABLE committee_access_change (
    id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    tenant_id UUID NOT NULL,
    handover_id UUID NOT NULL,
    membership_id UUID NOT NULL,
    roles_before JSONB NOT NULL CHECK (jsonb_typeof(roles_before) = 'array'),
    roles_after JSONB NOT NULL CHECK (jsonb_typeof(roles_after) = 'array'),
    changed_at TIMESTAMPTZ NOT NULL,
    UNIQUE (tenant_id, handover_id, membership_id),
    FOREIGN KEY (tenant_id, handover_id) REFERENCES committee_handover(tenant_id, id),
    FOREIGN KEY (tenant_id, membership_id) REFERENCES society_membership(tenant_id, id)
);

CREATE TABLE committee_handover_acknowledgement (
    tenant_id UUID NOT NULL,
    handover_id UUID NOT NULL,
    membership_id UUID NOT NULL,
    pack_version INTEGER NOT NULL CHECK (pack_version > 0),
    acknowledged_at TIMESTAMPTZ NOT NULL,
    PRIMARY KEY (tenant_id, handover_id, membership_id),
    FOREIGN KEY (tenant_id, handover_id) REFERENCES committee_handover(tenant_id, id),
    FOREIGN KEY (tenant_id, handover_id, pack_version)
        REFERENCES committee_handover_pack(tenant_id, handover_id, version),
    FOREIGN KEY (tenant_id, membership_id) REFERENCES society_membership(tenant_id, id)
);

CREATE TABLE ticket (
    id UUID PRIMARY KEY,
    tenant_id UUID NOT NULL REFERENCES society(id),
    title TEXT NOT NULL CHECK (length(btrim(title)) BETWEEN 1 AND 200),
    description TEXT NOT NULL CHECK (length(btrim(description)) BETWEEN 1 AND 4000),
    -- The application's TicketCategory decides the allowed values, so adding a category needs no migration.
    category TEXT NOT NULL CHECK (category ~ '^[A-Z][A-Z_]{0,39}$'),
    status TEXT NOT NULL DEFAULT 'OPEN' CHECK (status IN ('OPEN', 'IN_PROGRESS', 'RESOLVED', 'CLOSED')),
    raised_by_membership_id UUID NOT NULL,
    assignee_membership_id UUID,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    resolved_at TIMESTAMPTZ,
    closed_at TIMESTAMPTZ,
    UNIQUE (tenant_id, id),
    CHECK ((status = 'CLOSED') = (closed_at IS NOT NULL)),
    CHECK (status <> 'RESOLVED' OR resolved_at IS NOT NULL),
    FOREIGN KEY (tenant_id, raised_by_membership_id) REFERENCES society_membership(tenant_id, id),
    FOREIGN KEY (tenant_id, assignee_membership_id) REFERENCES society_membership(tenant_id, id)
);

CREATE INDEX ix_ticket_status ON ticket(tenant_id, status, created_at, id);
CREATE INDEX ix_ticket_reporter ON ticket(tenant_id, raised_by_membership_id, created_at, id);

CREATE TABLE ticket_event (
    id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    tenant_id UUID NOT NULL,
    ticket_id UUID NOT NULL,
    action TEXT NOT NULL CHECK (action IN ('RAISED', 'ASSIGNED', 'STATUS_CHANGED')),
    actor_membership_id UUID NOT NULL,
    from_status TEXT,
    to_status TEXT NOT NULL,
    assignee_membership_id UUID,
    note TEXT CHECK (length(btrim(note)) BETWEEN 1 AND 1000),
    acted_at TIMESTAMPTZ NOT NULL,
    FOREIGN KEY (tenant_id, ticket_id) REFERENCES ticket(tenant_id, id),
    FOREIGN KEY (tenant_id, actor_membership_id) REFERENCES society_membership(tenant_id, id),
    FOREIGN KEY (tenant_id, assignee_membership_id) REFERENCES society_membership(tenant_id, id)
);

CREATE INDEX ix_ticket_event_ticket ON ticket_event(tenant_id, ticket_id, id);

DO $$
DECLARE table_name TEXT;
BEGIN
    FOREACH table_name IN ARRAY ARRAY[
            'vendor_contract', 'bank_account', 'bank_signatory', 'committee_term',
            'committee_term_seat', 'committee_handover', 'committee_handover_signatory_plan',
            'committee_handover_pack', 'committee_access_change',
            'committee_handover_acknowledgement', 'ticket', 'ticket_event'] LOOP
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

-- History tables are append-only, and the mutable tables may only change their state columns.
CREATE FUNCTION reject_committee_record_mutation() RETURNS trigger
LANGUAGE plpgsql AS $$
BEGIN
    RAISE EXCEPTION '% is append-only', TG_TABLE_NAME USING ERRCODE = '23514';
END $$;

DO $$
DECLARE table_name TEXT;
BEGIN
    FOREACH table_name IN ARRAY ARRAY[
            'committee_term_seat', 'committee_handover_signatory_plan', 'committee_handover_pack',
            'committee_access_change', 'committee_handover_acknowledgement', 'ticket_event'] LOOP
        EXECUTE format(
            'CREATE TRIGGER %I BEFORE UPDATE OR DELETE ON %I '
                'FOR EACH ROW EXECUTE FUNCTION reject_committee_record_mutation()',
            table_name || '_append_only', table_name);
    END LOOP;
    FOREACH table_name IN ARRAY ARRAY[
            'vendor_contract', 'bank_account', 'bank_signatory', 'committee_term',
            'committee_handover', 'ticket'] LOOP
        EXECUTE format(
            'CREATE TRIGGER %I BEFORE DELETE ON %I '
                'FOR EACH ROW EXECUTE FUNCTION reject_committee_record_mutation()',
            table_name || '_no_delete', table_name);
    END LOOP;
END $$;

-- A signatory row can be ended once and is otherwise immutable.
CREATE FUNCTION validate_bank_signatory_end() RETURNS trigger
LANGUAGE plpgsql SET search_path = public, pg_temp AS $$
BEGIN
    IF OLD.effective_to IS NOT NULL OR NEW.effective_to IS NULL
            OR (NEW.tenant_id, NEW.id, NEW.bank_account_id, NEW.membership_id, NEW.effective_from,
                NEW.change_reference, NEW.created_at)
               IS DISTINCT FROM
               (OLD.tenant_id, OLD.id, OLD.bank_account_id, OLD.membership_id, OLD.effective_from,
                OLD.change_reference, OLD.created_at) THEN
        RAISE EXCEPTION 'a bank signatory can only be ended once' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END $$;

CREATE TRIGGER bank_signatory_end_once
    BEFORE UPDATE ON bank_signatory
    FOR EACH ROW EXECUTE FUNCTION validate_bank_signatory_end();

-- Committee terms only move forward: PROPOSED -> ACTIVE -> ENDED, or PROPOSED -> WITHDRAWN.
CREATE FUNCTION validate_committee_term_transition() RETURNS trigger
LANGUAGE plpgsql SET search_path = public, pg_temp AS $$
BEGIN
    IF (NEW.tenant_id, NEW.id, NEW.elected_on, NEW.recorded_by_membership_id, NEW.created_at)
            IS DISTINCT FROM
            (OLD.tenant_id, OLD.id, OLD.elected_on, OLD.recorded_by_membership_id, OLD.created_at) THEN
        RAISE EXCEPTION 'committee term identity fields are immutable' USING ERRCODE = '23514';
    END IF;
    IF NOT ((OLD.status = 'PROPOSED' AND NEW.status IN ('ACTIVE', 'WITHDRAWN'))
            OR (OLD.status = 'ACTIVE' AND NEW.status = 'ENDED'
                AND NEW.starts_on IS NOT DISTINCT FROM OLD.starts_on)) THEN
        RAISE EXCEPTION 'invalid committee term transition' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END $$;

CREATE TRIGGER committee_term_transition
    BEFORE UPDATE ON committee_term
    FOR EACH ROW EXECUTE FUNCTION validate_committee_term_transition();

-- Handovers only move forward: DRAFT -> TRANSFERRED -> ACKNOWLEDGED, or DRAFT -> CANCELLED.
CREATE FUNCTION validate_committee_handover_transition() RETURNS trigger
LANGUAGE plpgsql SET search_path = public, pg_temp AS $$
BEGIN
    IF (NEW.tenant_id, NEW.id, NEW.outgoing_term_id, NEW.incoming_term_id,
            NEW.created_by_membership_id, NEW.created_at)
            IS DISTINCT FROM
            (OLD.tenant_id, OLD.id, OLD.outgoing_term_id, OLD.incoming_term_id,
            OLD.created_by_membership_id, OLD.created_at) THEN
        RAISE EXCEPTION 'committee handover identity fields are immutable' USING ERRCODE = '23514';
    END IF;
    IF NOT ((OLD.status = 'DRAFT' AND NEW.status IN ('TRANSFERRED', 'CANCELLED'))
            OR (OLD.status = 'TRANSFERRED' AND NEW.status = 'ACKNOWLEDGED'
                AND (NEW.transferred_by_membership_id, NEW.transferred_at, NEW.transferred_pack_version)
                    IS NOT DISTINCT FROM
                    (OLD.transferred_by_membership_id, OLD.transferred_at, OLD.transferred_pack_version))) THEN
        RAISE EXCEPTION 'invalid committee handover transition' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END $$;

CREATE TRIGGER committee_handover_transition
    BEFORE UPDATE ON committee_handover
    FOR EACH ROW EXECUTE FUNCTION validate_committee_handover_transition();

-- Tickets keep their reporter and text; only workflow columns change.
CREATE FUNCTION validate_ticket_update() RETURNS trigger
LANGUAGE plpgsql SET search_path = public, pg_temp AS $$
BEGIN
    IF (NEW.tenant_id, NEW.id, NEW.title, NEW.description, NEW.category,
            NEW.raised_by_membership_id, NEW.created_at)
            IS DISTINCT FROM
            (OLD.tenant_id, OLD.id, OLD.title, OLD.description, OLD.category,
            OLD.raised_by_membership_id, OLD.created_at) THEN
        RAISE EXCEPTION 'ticket report fields are immutable' USING ERRCODE = '23514';
    END IF;
    IF OLD.status = 'CLOSED' THEN
        RAISE EXCEPTION 'a closed ticket cannot change' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END $$;

CREATE TRIGGER ticket_update
    BEFORE UPDATE ON ticket
    FOR EACH ROW EXECUTE FUNCTION validate_ticket_update();

-- SOC-40: committee access transfers and bank signatory changes are sensitive actions too.
ALTER TABLE audit_log DROP CONSTRAINT audit_log_action_check;
ALTER TABLE audit_log ADD CONSTRAINT audit_log_action_check CHECK (action IN (
    'LEDGER_POSTED', 'PAYOUT_REQUESTED', 'PAYOUT_APPROVED', 'PAYOUT_SUBMITTED',
    'PAYOUT_EXECUTED', 'VOTE_RECORDED', 'DATA_DELETED',
    'COMMITTEE_ACCESS_TRANSFERRED', 'BANK_SIGNATORIES_CHANGED'
));

GRANT SELECT, INSERT ON vendor_contract, bank_account, bank_signatory, committee_term,
        committee_term_seat, committee_handover, committee_handover_signatory_plan,
        committee_handover_pack, committee_access_change, committee_handover_acknowledgement,
        ticket, ticket_event
    TO "${app_runtime_role}";
GRANT UPDATE (status, terminated_on) ON vendor_contract TO "${app_runtime_role}";
GRANT UPDATE (effective_to, ended_reference) ON bank_signatory TO "${app_runtime_role}";
GRANT UPDATE (status, starts_on, ends_on) ON committee_term TO "${app_runtime_role}";
GRANT UPDATE (status, transferred_by_membership_id, transferred_at, transferred_pack_version,
        cancelled_by_membership_id, cancelled_at)
    ON committee_handover TO "${app_runtime_role}";
GRANT UPDATE (status, assignee_membership_id, updated_at, resolved_at, closed_at)
    ON ticket TO "${app_runtime_role}";
GRANT USAGE ON SEQUENCE committee_access_change_id_seq, ticket_event_id_seq TO "${app_runtime_role}";
REVOKE DELETE, TRUNCATE ON vendor_contract, bank_account, bank_signatory, committee_term,
        committee_term_seat, committee_handover, committee_handover_signatory_plan,
        committee_handover_pack, committee_access_change, committee_handover_acknowledgement,
        ticket, ticket_event
    FROM "${app_runtime_role}";
