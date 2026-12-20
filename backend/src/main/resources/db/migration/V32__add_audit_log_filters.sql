-- SOC-42: an auditor can ask who changed one record. Each entry names the record it is about and the
-- membership that acted. New entries hash these too (hash_version 2), so changing who acted or which
-- record was affected breaks the chain. Entries written before this migration keep hash_version 1:
-- their hash covers only the SOC-40 fields, and the record names backfilled below are search metadata.
ALTER TABLE audit_log
    ADD COLUMN resource_type text,
    ADD COLUMN resource_id uuid,
    ADD COLUMN actor_membership_id uuid,
    ADD COLUMN hash_version smallint NOT NULL DEFAULT 1,
    ADD CONSTRAINT audit_log_hash_version CHECK (hash_version IN (1, 2)),
    ADD CONSTRAINT audit_log_resource_type_format
        CHECK (resource_type IS NULL OR resource_type ~ '^[a-z][a-z0-9_]{0,39}$'),
    ADD CONSTRAINT audit_log_resource_complete CHECK ((resource_type IS NULL) = (resource_id IS NULL));

CREATE INDEX audit_log_by_resource ON audit_log (tenant_id, resource_type, resource_id, chain_position);
CREATE INDEX audit_log_by_actor ON audit_log (tenant_id, actor_membership_id, chain_position);
CREATE INDEX audit_log_by_time ON audit_log (tenant_id, recorded_at, chain_position);

-- The producing triggers run as the runtime role, so it may name the record; the actor is never
-- taken from the insert.
GRANT INSERT (resource_type, resource_id) ON audit_log TO "${app_runtime_role}";

-- Version 2 of the entry hash: the V15 fields, then a version byte, then the actor, the record ID and the
-- record type, each with a presence byte or a length so no two entries share an encoding, then the action.
-- AuditEntryHasher recomputes the same bytes in Java without trusting this function.
CREATE FUNCTION audit_entry_hash_v2(
    previous_hash BYTEA, tenant_id UUID, chain_position BIGINT, operation_id UUID, recorded_at TIMESTAMPTZ,
    action TEXT, actor_membership_id UUID, resource_type TEXT, resource_id UUID
) RETURNS BYTEA LANGUAGE sql IMMUTABLE SET search_path = pg_catalog AS $$
    SELECT sha256(previous_hash || uuid_send(tenant_id) || int8send(chain_position)
        || uuid_send(operation_id) || timestamptz_send(recorded_at) || '\x02'::bytea
        || CASE WHEN actor_membership_id IS NULL THEN '\x00'::bytea || decode(repeat('00', 16), 'hex')
                ELSE '\x01'::bytea || uuid_send(actor_membership_id) END
        || CASE WHEN resource_id IS NULL THEN '\x00'::bytea || decode(repeat('00', 16), 'hex')
                ELSE '\x01'::bytea || uuid_send(resource_id) END
        || int4send(octet_length(convert_to(coalesce(resource_type, ''), 'UTF8')))
        || convert_to(coalesce(resource_type, ''), 'UTF8')
        || convert_to(action, 'UTF8'));
$$;

-- The actor is the approved membership of the request's verified identity in the entry's society.
-- RequestTenantTransactionListener sets app.actor_identity_id with app.tenant_id; background work sets
-- neither, so its entries have no actor.
CREATE OR REPLACE FUNCTION append_audit_entry() RETURNS trigger
LANGUAGE plpgsql SET search_path = pg_catalog, public AS $$
DECLARE
    last_position BIGINT;
    last_hash BYTEA;
    actor_identity TEXT := current_setting('app.actor_identity_id', true);
BEGIN
    -- Serialize appends for this tenant until the business transaction finishes.
    PERFORM pg_advisory_xact_lock(hashtextextended('societix.audit:' || NEW.tenant_id::text, 0));
    SELECT chain_position, entry_hash INTO last_position, last_hash
    FROM public.audit_log WHERE tenant_id = NEW.tenant_id
    ORDER BY chain_position DESC LIMIT 1;

    NEW.chain_position := coalesce(last_position, 0) + 1;
    NEW.previous_hash := coalesce(last_hash, decode(repeat('00', 32), 'hex'));
    NEW.recorded_at := clock_timestamp();
    NEW.actor_membership_id := NULL;
    IF actor_identity ~* '^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$' THEN
        SELECT sm.id INTO NEW.actor_membership_id
        FROM public.society_membership sm
        WHERE sm.tenant_id = NEW.tenant_id AND sm.identity_id = actor_identity::uuid AND sm.status = 'APPROVED'
        LIMIT 1;
    END IF;
    NEW.hash_version := 2;
    NEW.entry_hash := public.audit_entry_hash_v2(NEW.previous_hash, NEW.tenant_id, NEW.chain_position,
        NEW.operation_id, NEW.recorded_at, NEW.action, NEW.actor_membership_id, NEW.resource_type,
        NEW.resource_id);
    RETURN NEW;
END $$;

CREATE OR REPLACE FUNCTION audit_ledger_posting() RETURNS trigger
LANGUAGE plpgsql SET search_path = pg_catalog, public AS $$
BEGIN
    INSERT INTO public.audit_log (tenant_id, action, operation_id, resource_type, resource_id)
    VALUES (NEW.tenant_id, 'LEDGER_POSTED', NEW.id, 'ledger_transaction', NEW.id);
    RETURN NEW;
END $$;

-- As in V23, with the payout named as the record, including for the derived operation IDs.
CREATE OR REPLACE FUNCTION audit_payout_transition() RETURNS trigger
LANGUAGE plpgsql SET search_path = pg_catalog, public AS $$
BEGIN
    IF TG_OP = 'UPDATE' THEN
        IF OLD.status = NEW.status THEN
            RETURN NEW;
        END IF;
        IF OLD.status = 'APPROVED' AND NEW.status = 'REQUESTED' THEN
            INSERT INTO public.audit_log (tenant_id, action, operation_id, resource_type, resource_id)
            VALUES (NEW.tenant_id, 'PAYOUT_APPROVAL_REVOKED', md5('payout-approval-revoked:' || NEW.id
                || ':' || coalesce(OLD.vendor_bank_revision_id::text, 'none'))::uuid, 'vendor_payout', NEW.id);
            RETURN NEW;
        END IF;
        IF NEW.status = 'APPROVED' AND EXISTS (
                SELECT 1 FROM public.audit_log
                WHERE tenant_id = NEW.tenant_id AND action = 'PAYOUT_APPROVED' AND operation_id = NEW.id) THEN
            INSERT INTO public.audit_log (tenant_id, action, operation_id, resource_type, resource_id)
            VALUES (NEW.tenant_id, 'PAYOUT_APPROVED',
                md5('payout-reapproved:' || NEW.id || ':' || NEW.vendor_bank_revision_id)::uuid,
                'vendor_payout', NEW.id);
            RETURN NEW;
        END IF;
    END IF;
    INSERT INTO public.audit_log (tenant_id, action, operation_id, resource_type, resource_id)
    VALUES (NEW.tenant_id, 'PAYOUT_' || NEW.status, NEW.id, 'vendor_payout', NEW.id);
    RETURN NEW;
END $$;

CREATE OR REPLACE FUNCTION audit_vendor_bank_revision() RETURNS trigger
LANGUAGE plpgsql SET search_path = pg_catalog, public AS $$
BEGIN
    IF TG_OP = 'INSERT' THEN
        INSERT INTO public.audit_log (tenant_id, action, operation_id, resource_type, resource_id)
        VALUES (NEW.tenant_id, 'VENDOR_BANK_REVISION_PROPOSED', NEW.id, 'vendor_bank_revision', NEW.id);
    ELSIF OLD.status = 'PROPOSED' AND NEW.status = 'APPROVED' THEN
        INSERT INTO public.audit_log (tenant_id, action, operation_id, resource_type, resource_id)
        VALUES (NEW.tenant_id, 'VENDOR_BANK_REVISION_APPROVED', NEW.id, 'vendor_bank_revision', NEW.id);
    END IF;
    RETURN NEW;
END $$;

-- Existing entries name their record too. The actor of an existing entry is unknown and stays null.
-- Forced RLS and the append-only trigger are lifted for this migration's transaction only.
ALTER TABLE audit_log NO FORCE ROW LEVEL SECURITY;
ALTER TABLE vendor_payout NO FORCE ROW LEVEL SECURITY;
ALTER TABLE vendor_bank_revision NO FORCE ROW LEVEL SECURITY;
ALTER TABLE audit_log DISABLE TRIGGER audit_log_immutable;

UPDATE audit_log SET resource_type = 'ledger_transaction', resource_id = operation_id
WHERE action = 'LEDGER_POSTED';
UPDATE audit_log SET resource_type = 'vendor_bank_revision', resource_id = operation_id
WHERE action IN ('VENDOR_BANK_REVISION_PROPOSED', 'VENDOR_BANK_REVISION_APPROVED');
UPDATE audit_log a SET resource_type = 'vendor_payout', resource_id = p.id
FROM vendor_payout p
WHERE a.action LIKE 'PAYOUT\_%' AND p.tenant_id = a.tenant_id AND p.id = a.operation_id;
UPDATE audit_log a SET resource_type = 'vendor_payout', resource_id = p.id
FROM vendor_payout p
WHERE a.resource_id IS NULL AND a.action IN ('PAYOUT_APPROVAL_REVOKED', 'PAYOUT_APPROVED')
  AND p.tenant_id = a.tenant_id
  AND (a.operation_id = md5('payout-approval-revoked:' || p.id || ':none')::uuid
       OR EXISTS (
           SELECT 1 FROM vendor_bank_revision r
           WHERE r.tenant_id = p.tenant_id
             AND a.operation_id IN (
                 md5('payout-approval-revoked:' || p.id || ':' || r.id)::uuid,
                 md5('payout-reapproved:' || p.id || ':' || r.id)::uuid)));

ALTER TABLE audit_log ENABLE TRIGGER audit_log_immutable;
ALTER TABLE vendor_bank_revision FORCE ROW LEVEL SECURITY;
ALTER TABLE vendor_payout FORCE ROW LEVEL SECURITY;
ALTER TABLE audit_log FORCE ROW LEVEL SECURITY;
