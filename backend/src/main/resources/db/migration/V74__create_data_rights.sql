-- SOC-143: a member's privacy requests (DPDP data-principal rights) and the record of each erasure.
-- A request is answered by the grievance officer (the Secretary). An approved erasure is carried out
-- by a job, which writes a deletion record. Deletion records hold no personal data: they exist so
-- that an erasure can be applied again after the database is restored from an older backup.
CREATE TABLE data_rights_request (
    tenant_id UUID NOT NULL REFERENCES society(id),
    id UUID NOT NULL,
    membership_id UUID NOT NULL,
    kind TEXT NOT NULL CHECK (kind IN ('ACCESS', 'CORRECTION', 'ERASURE', 'GRIEVANCE', 'NOMINATION')),
    -- What the member asks for, in their own words.
    details TEXT CHECK (length(btrim(details)) BETWEEN 1 AND 2000),
    -- APPROVED is for ERASURE only: approved by the officer, waiting for the job.
    status TEXT NOT NULL DEFAULT 'OPEN' CHECK (status IN ('OPEN', 'APPROVED', 'COMPLETED', 'REJECTED')),
    -- The day by which the request must be answered, in the society's time zone.
    due_on DATE NOT NULL,
    handled_by UUID,
    handled_at TIMESTAMPTZ,
    outcome TEXT CHECK (length(btrim(outcome)) BETWEEN 1 AND 2000),
    version BIGINT NOT NULL DEFAULT 0,
    created_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    PRIMARY KEY (tenant_id, id),
    FOREIGN KEY (tenant_id, membership_id) REFERENCES society_membership(tenant_id, id),
    FOREIGN KEY (tenant_id, handled_by) REFERENCES society_membership(tenant_id, id),
    CHECK (status <> 'APPROVED' OR kind = 'ERASURE'),
    CHECK ((status = 'OPEN') = (handled_by IS NULL AND handled_at IS NULL)),
    CHECK (status NOT IN ('COMPLETED', 'REJECTED') OR outcome IS NOT NULL)
);
CREATE INDEX data_rights_request_due ON data_rights_request (tenant_id, due_on, id);
CREATE INDEX data_rights_request_member ON data_rights_request (tenant_id, membership_id, created_at);
-- One open erasure request for a member at a time.
CREATE UNIQUE INDEX data_rights_request_one_erasure ON data_rights_request (tenant_id, membership_id)
    WHERE kind = 'ERASURE' AND status IN ('OPEN', 'APPROVED');

CREATE TABLE deletion_record (
    tenant_id UUID NOT NULL REFERENCES society(id),
    id UUID NOT NULL,
    -- The order in which records were written in this database, for paging an export.
    seq BIGINT GENERATED ALWAYS AS IDENTITY,
    -- The request that led to the erasure. Not a foreign key: after a restore the request may be gone.
    request_id UUID NOT NULL,
    membership_id UUID NOT NULL,
    identity_id UUID NOT NULL,
    -- Whether the login account (phone number, sign-in id) was erased too: only when the person had
    -- no membership left in any society.
    identity_erased BOOLEAN NOT NULL,
    erased_at TIMESTAMPTZ NOT NULL,
    recorded_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    PRIMARY KEY (tenant_id, id),
    UNIQUE (tenant_id, membership_id),
    FOREIGN KEY (tenant_id, membership_id) REFERENCES society_membership(tenant_id, id)
);
CREATE UNIQUE INDEX deletion_record_seq ON deletion_record (seq);

DO $$
DECLARE rights_table text;
BEGIN
    FOREACH rights_table IN ARRAY ARRAY['data_rights_request', 'deletion_record'] LOOP
        EXECUTE format('ALTER TABLE %1$s ENABLE ROW LEVEL SECURITY', rights_table);
        EXECUTE format('ALTER TABLE %1$s FORCE ROW LEVEL SECURITY', rights_table);
        EXECUTE format($policy$
            CREATE POLICY %1$s_tenant_isolation ON %1$s
                USING (tenant_id = CASE
                    WHEN current_setting('app.tenant_id', true) ~* '^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$'
                    THEN current_setting('app.tenant_id', true)::uuid END)
                WITH CHECK (tenant_id = CASE
                    WHEN current_setting('app.tenant_id', true) ~* '^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$'
                    THEN current_setting('app.tenant_id', true)::uuid END)
            $policy$, rights_table);
    END LOOP;
END $$;

-- No DELETE. A deletion record is written once and never changed.
GRANT SELECT, INSERT ON data_rights_request, deletion_record TO "${app_runtime_role}";
GRANT UPDATE (status, handled_by, handled_at, outcome, version) ON data_rights_request TO "${app_runtime_role}";

-- An answered request is final, and every change moves the version on by one.
CREATE FUNCTION guard_data_rights_request_update() RETURNS trigger LANGUAGE plpgsql
SET search_path = pg_catalog, public AS $$
BEGIN
    IF OLD.status IN ('COMPLETED', 'REJECTED') THEN
        RAISE EXCEPTION 'an answered privacy request cannot change' USING ERRCODE = '23514';
    END IF;
    IF NEW.status = 'OPEN' OR NEW.version <> OLD.version + 1 THEN
        RAISE EXCEPTION 'a privacy request only moves forward, one version at a time' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END $$;
CREATE TRIGGER data_rights_request_update BEFORE UPDATE ON data_rights_request
    FOR EACH ROW EXECUTE FUNCTION guard_data_rights_request_update();

-- The functions below run as the job role, which reads across societies. Each returns ids and
-- flags only, never personal data.
GRANT SELECT ON data_rights_request, deletion_record TO societix_outbox_queue_reader;

-- Societies that have an approved erasure waiting for the job.
CREATE FUNCTION data_rights_erasure_tenants(after_id UUID, page_size INTEGER) RETURNS TABLE (tenant_id UUID)
LANGUAGE sql STABLE SECURITY DEFINER SET search_path = pg_catalog, pg_temp AS $$
    SELECT DISTINCT r.tenant_id FROM public.data_rights_request r
    WHERE r.kind = 'ERASURE' AND r.status = 'APPROVED' AND (after_id IS NULL OR r.tenant_id > after_id)
    ORDER BY r.tenant_id LIMIT least(greatest(page_size, 1), 200)
$$;

-- Whether a person still has a membership, in any other society, that has not itself been erased.
-- The login account is shared by all of a person's societies, so it is erased only with the last one.
CREATE FUNCTION identity_has_other_membership(p_identity UUID, p_tenant UUID) RETURNS BOOLEAN
LANGUAGE sql STABLE SECURITY DEFINER SET search_path = pg_catalog, pg_temp AS $$
    SELECT EXISTS (
        SELECT 1 FROM public.society_membership m
        WHERE m.identity_id = p_identity AND m.tenant_id <> p_tenant
          AND NOT EXISTS (SELECT 1 FROM public.deletion_record d
                          WHERE d.tenant_id = m.tenant_id AND d.membership_id = m.id))
$$;

-- Every deletion record of every society, in the order written, for the copy kept outside the database.
CREATE FUNCTION deletion_record_export(after_seq BIGINT, page_size INTEGER)
RETURNS TABLE (seq BIGINT, tenant_id UUID, id UUID, request_id UUID, membership_id UUID, identity_id UUID,
               identity_erased BOOLEAN, erased_at TIMESTAMPTZ)
LANGUAGE sql STABLE SECURITY DEFINER SET search_path = pg_catalog, pg_temp AS $$
    SELECT d.seq, d.tenant_id, d.id, d.request_id, d.membership_id, d.identity_id, d.identity_erased, d.erased_at
    FROM public.deletion_record d WHERE d.seq > coalesce(after_seq, 0)
    ORDER BY d.seq LIMIT least(greatest(page_size, 1), 500)
$$;

REVOKE ALL ON FUNCTION data_rights_erasure_tenants(UUID, INTEGER) FROM PUBLIC;
REVOKE ALL ON FUNCTION identity_has_other_membership(UUID, UUID) FROM PUBLIC;
REVOKE ALL ON FUNCTION deletion_record_export(BIGINT, INTEGER) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION data_rights_erasure_tenants(UUID, INTEGER) TO "${app_runtime_role}";
GRANT EXECUTE ON FUNCTION identity_has_other_membership(UUID, UUID) TO "${app_runtime_role}";
GRANT EXECUTE ON FUNCTION deletion_record_export(BIGINT, INTEGER) TO "${app_runtime_role}";
GRANT USAGE, CREATE ON SCHEMA public TO societix_outbox_queue_reader;
ALTER FUNCTION data_rights_erasure_tenants(UUID, INTEGER) OWNER TO societix_outbox_queue_reader;
ALTER FUNCTION identity_has_other_membership(UUID, UUID) OWNER TO societix_outbox_queue_reader;
ALTER FUNCTION deletion_record_export(BIGINT, INTEGER) OWNER TO societix_outbox_queue_reader;
REVOKE CREATE ON SCHEMA public FROM societix_outbox_queue_reader;
