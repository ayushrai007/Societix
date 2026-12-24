-- SOC-15: one person may belong to several societies, and chooses which one their token speaks for (RES-01).

-- One active membership per society for an identity, instead of one in total.
DROP INDEX society_membership_one_active_per_identity;
CREATE UNIQUE INDEX society_membership_one_active_per_society_identity
    ON society_membership (tenant_id, identity_id)
    WHERE status IN ('PENDING', 'APPROVED', 'SUSPENDED');
CREATE INDEX society_membership_by_identity ON society_membership (identity_id);

-- The society the person last chose. Their Firebase claims carry that society's membership, and the
-- request filter accepts a token only for it. Set when they choose, or at their first approval.
ALTER TABLE identity_account ADD COLUMN selected_society_id UUID REFERENCES society(id);

-- Before V29 a person had at most one active membership, so that society is their choice. The table owner
-- runs this with forced RLS lifted for the migration's transaction only.
ALTER TABLE society_membership NO FORCE ROW LEVEL SECURITY;
UPDATE identity_account ia
SET selected_society_id = sm.tenant_id
FROM society_membership sm
WHERE sm.identity_id = ia.id AND sm.status IN ('APPROVED', 'SUSPENDED');
ALTER TABLE society_membership FORCE ROW LEVEL SECURITY;

-- A person's memberships across societies, for GET /api/v1/me/memberships. Forced RLS keeps the runtime
-- role inside one society, so this narrow function runs as the BYPASSRLS queue reader and returns only
-- the rows of the identity it is given. The application passes the identity of the verified token.
-- plpgsql, so the body is planned when called by its owner, not when the deployer creates it.
CREATE FUNCTION public.identity_memberships(p_identity uuid)
RETURNS TABLE (
    tenant_id uuid, society_name varchar, membership_id uuid, membership_type varchar, status varchar,
    roles jsonb, authorization_version bigint, unit_labels varchar[])
LANGUAGE plpgsql
STABLE
SECURITY DEFINER
SET search_path = pg_catalog, public
SET row_security = off
AS $function$
BEGIN
    RETURN QUERY
    SELECT sm.tenant_id, s.name, sm.id, sm.membership_type, sm.status, sm.roles, sm.authorization_version,
           COALESCE((SELECT array_agg(su.unit_label ORDER BY su.unit_label)
                     FROM public.society_unit su
                     WHERE su.tenant_id = sm.tenant_id
                       AND su.id IN (
                           -- Units the member lives in or looks after now (an open stay)...
                           SELECT uo.unit_id FROM public.unit_occupancy uo
                           WHERE uo.tenant_id = sm.tenant_id AND uo.membership_id = sm.id AND uo.ended_at IS NULL
                           UNION
                           -- ...and units they own today, lived in or not (SOC-17, V27).
                           SELECT o.unit_id FROM public.unit_ownership o
                           WHERE o.tenant_id = sm.tenant_id AND o.membership_id = sm.id
                             AND o.starts_on <= (now() AT TIME ZONE 'Asia/Kolkata')::date
                             AND (o.ends_on IS NULL OR o.ends_on > (now() AT TIME ZONE 'Asia/Kolkata')::date))),
                    ARRAY[]::varchar[])
    FROM public.society_membership sm
    JOIN public.society s ON s.id = sm.tenant_id
    WHERE sm.identity_id = p_identity AND sm.status IN ('PENDING', 'APPROVED', 'SUSPENDED')
    ORDER BY s.name, sm.tenant_id;
END
$function$;

REVOKE ALL ON FUNCTION public.identity_memberships(uuid) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION public.identity_memberships(uuid) TO "${app_runtime_role}";
GRANT USAGE, CREATE ON SCHEMA public TO societix_outbox_queue_reader;
GRANT SELECT (id, name) ON society TO societix_outbox_queue_reader;
GRANT SELECT (id, tenant_id, identity_id, membership_type, status, roles, authorization_version)
    ON society_membership TO societix_outbox_queue_reader;
GRANT SELECT (tenant_id, unit_id, membership_id, ended_at) ON unit_occupancy TO societix_outbox_queue_reader;
GRANT SELECT (tenant_id, unit_id, membership_id, starts_on, ends_on) ON unit_ownership TO societix_outbox_queue_reader;
GRANT SELECT (tenant_id, id, unit_label) ON society_unit TO societix_outbox_queue_reader;
ALTER FUNCTION public.identity_memberships(uuid) OWNER TO societix_outbox_queue_reader;
REVOKE CREATE ON SCHEMA public FROM societix_outbox_queue_reader;
