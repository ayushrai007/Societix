-- SOC-52: metadata for private files. The bytes live in object storage under object_key, an opaque id.
-- No file name is stored: names are personal data and are never needed to serve a file.
CREATE TABLE stored_file (
    tenant_id UUID NOT NULL REFERENCES society(id),
    id UUID NOT NULL,
    purpose TEXT NOT NULL CHECK (purpose IN ('TICKET_PHOTO', 'DOCUMENT', 'CONTRACT', 'BILL_PDF',
        'RECEIPT_PROOF', 'REPORT_EXPORT', 'MOVE_DOCUMENT')),
    -- The record that owns the file, set once when that record references it. A file is downloadable
    -- only through its owner.
    owner_record_type TEXT CHECK (owner_record_type ~ '^[a-z][a-z0-9_]*$'),
    owner_record_id UUID,
    declared_type TEXT NOT NULL,
    sniffed_type TEXT,
    size_bytes BIGINT NOT NULL CHECK (size_bytes > 0),
    sha256 TEXT CHECK (sha256 ~ '^[0-9a-f]{64}$'),
    status TEXT NOT NULL DEFAULT 'PENDING_UPLOAD'
        CHECK (status IN ('PENDING_UPLOAD', 'SCANNING', 'AVAILABLE', 'REJECTED', 'DELETED')),
    rejection_reason TEXT CHECK (rejection_reason ~ '^[A-Z_]+$'),
    retention_class TEXT NOT NULL CHECK (retention_class IN ('TRANSIENT', 'OPERATIONAL', 'FINANCIAL', 'PERMANENT')),
    -- When the retention job deletes the file. NULL keeps it until its owner removes it.
    delete_after TIMESTAMPTZ,
    object_key UUID NOT NULL UNIQUE,
    created_by UUID NOT NULL,
    idempotency_key TEXT CHECK (length(idempotency_key) BETWEEN 1 AND 200),
    created_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    deleted_at TIMESTAMPTZ,
    PRIMARY KEY (tenant_id, id),
    UNIQUE (tenant_id, created_by, idempotency_key),
    FOREIGN KEY (tenant_id, created_by) REFERENCES society_membership(tenant_id, id),
    CHECK ((owner_record_type IS NULL) = (owner_record_id IS NULL)),
    CHECK (status <> 'AVAILABLE' OR (sha256 IS NOT NULL AND sniffed_type IS NOT NULL)),
    CHECK ((status = 'REJECTED') = (rejection_reason IS NOT NULL) OR status = 'DELETED'),
    CHECK ((status = 'DELETED') = (deleted_at IS NOT NULL))
);

CREATE INDEX stored_file_owner ON stored_file (tenant_id, owner_record_type, owner_record_id)
    WHERE owner_record_id IS NOT NULL;
CREATE INDEX stored_file_due ON stored_file (tenant_id, delete_after)
    WHERE status <> 'DELETED' AND delete_after IS NOT NULL;

ALTER TABLE stored_file ENABLE ROW LEVEL SECURITY;
ALTER TABLE stored_file FORCE ROW LEVEL SECURITY;
CREATE POLICY stored_file_tenant_isolation ON stored_file
    USING (tenant_id = CASE
        WHEN current_setting('app.tenant_id', true) ~* '^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$'
        THEN current_setting('app.tenant_id', true)::uuid END)
    WITH CHECK (tenant_id = CASE
        WHEN current_setting('app.tenant_id', true) ~* '^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$'
        THEN current_setting('app.tenant_id', true)::uuid END);

-- Rows are never deleted: a deleted file keeps its metadata as proof of the purge.
GRANT SELECT, INSERT ON stored_file TO "${app_runtime_role}";
GRANT UPDATE (status, sniffed_type, size_bytes, sha256, rejection_reason, owner_record_type, owner_record_id,
    delete_after, updated_at, deleted_at) ON stored_file TO "${app_runtime_role}";

-- The lifecycle only moves forward, and an owner is set once.
CREATE FUNCTION guard_stored_file_update() RETURNS trigger LANGUAGE plpgsql
SET search_path = pg_catalog, public AS $$
BEGIN
    IF OLD.status = 'DELETED' THEN
        RAISE EXCEPTION 'a deleted file cannot change' USING ERRCODE = '23514';
    END IF;
    IF NEW.status <> OLD.status AND NOT (
           (OLD.status = 'PENDING_UPLOAD' AND NEW.status IN ('SCANNING', 'DELETED'))
        OR (OLD.status = 'SCANNING' AND NEW.status IN ('AVAILABLE', 'REJECTED', 'DELETED'))
        OR (OLD.status IN ('AVAILABLE', 'REJECTED') AND NEW.status = 'DELETED')) THEN
        RAISE EXCEPTION 'stored file cannot move from % to %', OLD.status, NEW.status USING ERRCODE = '23514';
    END IF;
    IF OLD.owner_record_id IS NOT NULL AND (NEW.owner_record_id IS DISTINCT FROM OLD.owner_record_id
            OR NEW.owner_record_type IS DISTINCT FROM OLD.owner_record_type) THEN
        RAISE EXCEPTION 'a stored file keeps its owner' USING ERRCODE = '23514';
    END IF;
    IF NEW.owner_record_id IS NOT NULL AND OLD.owner_record_id IS NULL AND NEW.status <> 'AVAILABLE' THEN
        RAISE EXCEPTION 'only an available file can be attached' USING ERRCODE = '23514';
    END IF;
    NEW.updated_at := clock_timestamp();
    RETURN NEW;
END $$;
CREATE TRIGGER stored_file_guard BEFORE UPDATE ON stored_file
    FOR EACH ROW EXECUTE FUNCTION guard_stored_file_update();

-- The retention job enumerates only society IDs; every stored_file row still uses forced tenant RLS.
CREATE FUNCTION stored_file_retention_tenants(after_id UUID, page_size INTEGER) RETURNS TABLE (tenant_id UUID)
LANGUAGE sql STABLE SECURITY DEFINER SET search_path = pg_catalog, pg_temp AS $$
    SELECT id FROM public.society WHERE after_id IS NULL OR id > after_id
    ORDER BY id LIMIT least(greatest(page_size, 1), 200)
$$;
REVOKE ALL ON FUNCTION stored_file_retention_tenants(UUID, INTEGER) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION stored_file_retention_tenants(UUID, INTEGER) TO "${app_runtime_role}";
GRANT USAGE, CREATE ON SCHEMA public TO societix_outbox_queue_reader;
ALTER FUNCTION stored_file_retention_tenants(UUID, INTEGER) OWNER TO societix_outbox_queue_reader;
REVOKE CREATE ON SCHEMA public FROM societix_outbox_queue_reader;
