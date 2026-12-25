-- SOC-169: committee post titles, dated leave-cover delegations and a member-readable roster.

-- A seat's post title (Chairman, Joint Secretary) is what members call the seat. It is separate from
-- the access role, which alone decides what the holder may do.
ALTER TABLE committee_term_seat
    ADD COLUMN post_title VARCHAR(80) CHECK (post_title IS NULL OR length(btrim(post_title)) BETWEEN 1 AND 80);

-- Leave cover: a committee member's seat role is granted to another member for a dated period
-- [starts_on, ends_on], both days included. The delegator must hold that seat in the term (foreign
-- key to the seat). The daily due-work job grants the role on the first day and removes it after the
-- last day or on revocation, but only if the delegation was what gave it (role_added). A handover
-- ends the term, so delegations of an ended term are closed without touching access, which the
-- handover has already reset.
CREATE TABLE committee_delegation (
    id UUID PRIMARY KEY,
    tenant_id UUID NOT NULL REFERENCES society(id),
    term_id UUID NOT NULL,
    delegator_membership_id UUID NOT NULL,
    delegate_membership_id UUID NOT NULL,
    role TEXT NOT NULL CHECK (role IN ('SECRETARY', 'TREASURER', 'COMMITTEE_MEMBER')),
    starts_on DATE NOT NULL,
    ends_on DATE NOT NULL,
    reason VARCHAR(500) NOT NULL CHECK (length(btrim(reason)) > 0),
    recorded_by_membership_id UUID NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    applied_at TIMESTAMPTZ,
    role_added BOOLEAN,
    lifted_at TIMESTAMPTZ,
    revoked_at TIMESTAMPTZ,
    revoked_by_membership_id UUID,
    UNIQUE (tenant_id, id),
    CHECK (ends_on >= starts_on),
    CHECK (delegator_membership_id <> delegate_membership_id),
    CHECK ((applied_at IS NULL) = (role_added IS NULL)),
    CHECK (lifted_at IS NULL OR applied_at IS NOT NULL OR revoked_at IS NOT NULL),
    CHECK ((revoked_at IS NULL) = (revoked_by_membership_id IS NULL)),
    FOREIGN KEY (tenant_id, term_id, delegator_membership_id, role)
        REFERENCES committee_term_seat(tenant_id, term_id, membership_id, role),
    FOREIGN KEY (tenant_id, delegate_membership_id) REFERENCES society_membership(tenant_id, id),
    FOREIGN KEY (tenant_id, recorded_by_membership_id) REFERENCES society_membership(tenant_id, id),
    FOREIGN KEY (tenant_id, revoked_by_membership_id) REFERENCES society_membership(tenant_id, id)
);
CREATE INDEX ix_committee_delegation_term ON committee_delegation(tenant_id, term_id, starts_on);
CREATE INDEX ix_committee_delegation_open ON committee_delegation(tenant_id) WHERE lifted_at IS NULL;

ALTER TABLE committee_delegation ENABLE ROW LEVEL SECURITY;
ALTER TABLE committee_delegation FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation ON committee_delegation USING (
    tenant_id = CASE
        WHEN current_setting('app.tenant_id', true) ~* '^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$'
        THEN current_setting('app.tenant_id', true)::uuid ELSE NULL::uuid END
) WITH CHECK (
    tenant_id = CASE
        WHEN current_setting('app.tenant_id', true) ~* '^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$'
        THEN current_setting('app.tenant_id', true)::uuid ELSE NULL::uuid END
);
GRANT SELECT, INSERT ON committee_delegation TO "${app_runtime_role}";
GRANT UPDATE (applied_at, role_added, lifted_at, revoked_at, revoked_by_membership_id)
    ON committee_delegation TO "${app_runtime_role}";

-- The daily job visits each society under its own app.tenant_id; this lists society ids only.
CREATE FUNCTION committee_delegation_tenants(after_id UUID, page_size INTEGER) RETURNS TABLE (tenant_id UUID)
LANGUAGE sql STABLE SECURITY DEFINER SET search_path = pg_catalog, pg_temp AS $$
    SELECT id FROM public.society WHERE after_id IS NULL OR id > after_id
    ORDER BY id LIMIT least(greatest(page_size, 1), 200)
$$;
REVOKE ALL ON FUNCTION committee_delegation_tenants(UUID, INTEGER) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION committee_delegation_tenants(UUID, INTEGER) TO "${app_runtime_role}";
GRANT USAGE, CREATE ON SCHEMA public TO societix_outbox_queue_reader;
ALTER FUNCTION committee_delegation_tenants(UUID, INTEGER) OWNER TO societix_outbox_queue_reader;
REVOKE CREATE ON SCHEMA public FROM societix_outbox_queue_reader;

-- Extend the audit allowlist without dropping any action an earlier migration added.
DO $$
DECLARE existing_check text;
BEGIN
    SELECT pg_get_expr(conbin, conrelid) INTO STRICT existing_check
    FROM pg_constraint
    WHERE conrelid = 'public.audit_log'::regclass AND conname = 'audit_log_action_check';
    ALTER TABLE audit_log DROP CONSTRAINT audit_log_action_check;
    EXECUTE format('ALTER TABLE audit_log ADD CONSTRAINT audit_log_action_check CHECK ((%s) OR action IN (%L, %L))',
        existing_check, 'COMMITTEE_DELEGATION_GRANTED', 'COMMITTEE_DELEGATION_REVOKED');
END $$;
