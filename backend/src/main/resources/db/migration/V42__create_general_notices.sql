-- SOC-166: general notices and circulars. A notice is drafted, then published once to an audience
-- that is frozen at publication: the delivery rows and their notification.requested outbox events are
-- written in the publishing transaction. A published notice never changes; a correction is a new
-- notice that points at it and goes to the same recipients. Each delivery keeps when it was read.
-- SOC-160's meeting notices keep their own append-only tables (governance_meeting_notice); the
-- MEETING_NOTICE kind is theirs.
CREATE TABLE governance_notice (
    id UUID PRIMARY KEY,
    tenant_id UUID NOT NULL REFERENCES society(id),
    kind TEXT NOT NULL CHECK (kind IN ('CIRCULAR', 'EMERGENCY', 'MINUTES')),
    audience TEXT NOT NULL CHECK (audience IN ('ALL_RESIDENTS', 'OWNERS', 'COMMITTEE')),
    title VARCHAR(200) NOT NULL CHECK (length(btrim(title)) > 0),
    body_markdown TEXT NOT NULL CHECK (length(btrim(body_markdown)) BETWEEN 1 AND 20000),
    expires_on DATE,
    status TEXT NOT NULL DEFAULT 'DRAFT' CHECK (status IN ('DRAFT', 'PUBLISHED')),
    version BIGINT NOT NULL DEFAULT 0 CHECK (version >= 0),
    corrects_notice_id UUID,
    created_by_membership_id UUID NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    published_by_membership_id UUID,
    published_at TIMESTAMPTZ,
    recipient_count INTEGER CHECK (recipient_count >= 0),
    UNIQUE (tenant_id, id),
    CHECK ((status = 'PUBLISHED') = (published_at IS NOT NULL)),
    CHECK ((published_at IS NULL) = (published_by_membership_id IS NULL)),
    CHECK ((published_at IS NULL) = (recipient_count IS NULL)),
    CHECK (corrects_notice_id IS NULL OR status = 'PUBLISHED'),
    FOREIGN KEY (tenant_id, corrects_notice_id) REFERENCES governance_notice(tenant_id, id),
    FOREIGN KEY (tenant_id, created_by_membership_id) REFERENCES society_membership(tenant_id, id),
    FOREIGN KEY (tenant_id, published_by_membership_id) REFERENCES society_membership(tenant_id, id)
);
CREATE INDEX ix_governance_notice_list ON governance_notice(tenant_id, status, created_at DESC, id);
CREATE INDEX ix_governance_notice_corrections ON governance_notice(tenant_id, corrects_notice_id)
    WHERE corrects_notice_id IS NOT NULL;

-- One row per recipient frozen at publication; the primary key keeps a second notification to the
-- same resident for the same notice impossible.
CREATE TABLE governance_notice_delivery (
    tenant_id UUID NOT NULL,
    notice_id UUID NOT NULL,
    resident_id UUID NOT NULL REFERENCES identity_account(id),
    preferred_channel TEXT NOT NULL CHECK (preferred_channel IN ('in-app', 'whatsapp', 'sms')),
    first_channel TEXT NOT NULL CHECK (first_channel IN ('in-app', 'whatsapp', 'sms')),
    notification_event_id UUID NOT NULL,
    queued_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    read_at TIMESTAMPTZ,
    PRIMARY KEY (tenant_id, notice_id, resident_id),
    UNIQUE (tenant_id, notification_event_id),
    FOREIGN KEY (tenant_id, notice_id) REFERENCES governance_notice(tenant_id, id),
    FOREIGN KEY (notification_event_id, tenant_id) REFERENCES outbox(id, tenant_id)
);
CREATE INDEX ix_governance_notice_delivery_resident ON governance_notice_delivery(tenant_id, resident_id);

DO $$
DECLARE table_name TEXT;
BEGIN
    FOREACH table_name IN ARRAY ARRAY['governance_notice', 'governance_notice_delivery'] LOOP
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

-- A published notice is evidence: it never changes. A delivery changes only once, when it is read.
CREATE FUNCTION guard_governance_notice_change() RETURNS trigger
LANGUAGE plpgsql SET search_path = pg_catalog, public AS $$
BEGIN
    IF TG_OP = 'DELETE' THEN
        RAISE EXCEPTION 'notices are never deleted' USING ERRCODE = '23514';
    END IF;
    IF OLD.status = 'PUBLISHED' THEN
        RAISE EXCEPTION 'a published notice cannot change; publish a correction' USING ERRCODE = '23514';
    END IF;
    IF NEW.tenant_id <> OLD.tenant_id OR NEW.id <> OLD.id OR NEW.created_at <> OLD.created_at
            OR NEW.created_by_membership_id <> OLD.created_by_membership_id
            OR NEW.corrects_notice_id IS DISTINCT FROM OLD.corrects_notice_id THEN
        RAISE EXCEPTION 'a notice keeps its identity' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END $$;
CREATE TRIGGER governance_notice_change BEFORE UPDATE OR DELETE ON governance_notice
    FOR EACH ROW EXECUTE FUNCTION guard_governance_notice_change();

CREATE FUNCTION guard_governance_notice_delivery_change() RETURNS trigger
LANGUAGE plpgsql SET search_path = pg_catalog, public AS $$
BEGIN
    IF TG_OP = 'DELETE' OR OLD.read_at IS NOT NULL OR NEW.read_at IS NULL
            OR (NEW.tenant_id, NEW.notice_id, NEW.resident_id, NEW.preferred_channel, NEW.first_channel,
                NEW.notification_event_id, NEW.queued_at)
               IS DISTINCT FROM
               (OLD.tenant_id, OLD.notice_id, OLD.resident_id, OLD.preferred_channel, OLD.first_channel,
                OLD.notification_event_id, OLD.queued_at) THEN
        RAISE EXCEPTION 'a notice delivery only records when it was first read' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END $$;
CREATE TRIGGER governance_notice_delivery_change BEFORE UPDATE OR DELETE ON governance_notice_delivery
    FOR EACH ROW EXECUTE FUNCTION guard_governance_notice_delivery_change();

GRANT SELECT, INSERT ON governance_notice, governance_notice_delivery TO "${app_runtime_role}";
GRANT UPDATE (kind, audience, title, body_markdown, expires_on, status, version, updated_at,
        published_by_membership_id, published_at, recipient_count)
    ON governance_notice TO "${app_runtime_role}";
GRANT UPDATE (read_at) ON governance_notice_delivery TO "${app_runtime_role}";
