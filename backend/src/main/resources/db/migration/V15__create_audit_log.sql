-- Store only allowlisted action codes and opaque operation IDs.
CREATE TABLE audit_log (
    tenant_id UUID NOT NULL REFERENCES society(id),
    chain_position BIGINT NOT NULL CHECK (chain_position > 0),
    action TEXT NOT NULL CHECK (action IN (
        'LEDGER_POSTED', 'PAYOUT_REQUESTED', 'PAYOUT_APPROVED', 'PAYOUT_SUBMITTED',
        'PAYOUT_EXECUTED', 'VOTE_RECORDED', 'DATA_DELETED'
    )),
    operation_id UUID NOT NULL,
    recorded_at TIMESTAMPTZ NOT NULL,
    previous_hash BYTEA NOT NULL CHECK (octet_length(previous_hash) = 32),
    entry_hash BYTEA NOT NULL CHECK (octet_length(entry_hash) = 32),
    PRIMARY KEY (tenant_id, chain_position),
    UNIQUE (tenant_id, action, operation_id)
);

ALTER TABLE audit_log ENABLE ROW LEVEL SECURITY;
ALTER TABLE audit_log FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation ON audit_log USING (
    tenant_id = CASE
        WHEN current_setting('app.tenant_id', true) ~* '^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$'
        THEN current_setting('app.tenant_id', true)::uuid
    END
);
GRANT SELECT, INSERT (tenant_id, action, operation_id) ON audit_log TO "${app_runtime_role}";

-- Fixed width binary fields followed by the UTF-8 action code, independent of session time zone.
CREATE FUNCTION audit_entry_hash(
    previous_hash BYTEA, tenant_id UUID, chain_position BIGINT,
    operation_id UUID, recorded_at TIMESTAMPTZ, action TEXT
) RETURNS BYTEA LANGUAGE sql IMMUTABLE STRICT SET search_path = pg_catalog AS $$
    SELECT sha256(previous_hash || uuid_send(tenant_id) || int8send(chain_position)
        || uuid_send(operation_id) || timestamptz_send(recorded_at) || convert_to(action, 'UTF8'));
$$;

CREATE FUNCTION append_audit_entry() RETURNS trigger
LANGUAGE plpgsql SET search_path = pg_catalog, public AS $$
DECLARE
    last_position BIGINT;
    last_hash BYTEA;
BEGIN
    -- Serialize appends for this tenant until the business transaction finishes.
    PERFORM pg_advisory_xact_lock(hashtextextended('societix.audit:' || NEW.tenant_id::text, 0));
    SELECT chain_position, entry_hash INTO last_position, last_hash
    FROM public.audit_log WHERE tenant_id = NEW.tenant_id
    ORDER BY chain_position DESC LIMIT 1;

    NEW.chain_position := coalesce(last_position, 0) + 1;
    NEW.previous_hash := coalesce(last_hash, decode(repeat('00', 32), 'hex'));
    NEW.recorded_at := clock_timestamp();
    NEW.entry_hash := public.audit_entry_hash(NEW.previous_hash, NEW.tenant_id,
        NEW.chain_position, NEW.operation_id, NEW.recorded_at, NEW.action);
    RETURN NEW;
END $$;
CREATE TRIGGER audit_log_append BEFORE INSERT ON audit_log
    FOR EACH ROW EXECUTE FUNCTION append_audit_entry();

CREATE FUNCTION reject_audit_log_mutation() RETURNS trigger
LANGUAGE plpgsql AS $$
BEGIN
    RAISE EXCEPTION 'audit log is append-only' USING ERRCODE = '23514';
END $$;
CREATE TRIGGER audit_log_immutable BEFORE UPDATE OR DELETE OR TRUNCATE ON audit_log
    FOR EACH STATEMENT EXECUTE FUNCTION reject_audit_log_mutation();

CREATE FUNCTION audit_ledger_posting() RETURNS trigger
LANGUAGE plpgsql SET search_path = pg_catalog, public AS $$
BEGIN
    INSERT INTO public.audit_log (tenant_id, action, operation_id)
    VALUES (NEW.tenant_id, 'LEDGER_POSTED', NEW.id);
    RETURN NEW;
END $$;
CREATE TRIGGER ledger_posting_audit AFTER INSERT ON ledger_transaction
    FOR EACH ROW EXECUTE FUNCTION audit_ledger_posting();

CREATE FUNCTION audit_payout_transition() RETURNS trigger
LANGUAGE plpgsql SET search_path = pg_catalog, public AS $$
BEGIN
    IF TG_OP = 'UPDATE' THEN
        IF OLD.status = NEW.status THEN
            RETURN NEW;
        END IF;
    END IF;
    INSERT INTO public.audit_log (tenant_id, action, operation_id)
    VALUES (NEW.tenant_id, 'PAYOUT_' || NEW.status, NEW.id);
    RETURN NEW;
END $$;
CREATE TRIGGER payout_transition_audit AFTER INSERT OR UPDATE OF status ON vendor_payout
    FOR EACH ROW EXECUTE FUNCTION audit_payout_transition();
