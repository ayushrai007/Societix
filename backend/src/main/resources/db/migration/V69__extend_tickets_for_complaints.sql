-- SOC-221 (review items HD-02, HD-06): a ticket gets a category row instead of a fixed list, a
-- society reference, a unit or a common-area location, a priority, a visibility, due times, a
-- version, comments, attachments and a reopen path.

-- Categories are rows a society owns, one level of subcategories deep.
CREATE TABLE ticket_category (
    tenant_id UUID NOT NULL REFERENCES society(id),
    id UUID NOT NULL,
    parent_id UUID,
    name TEXT NOT NULL CHECK (length(btrim(name)) BETWEEN 1 AND 80),
    active BOOLEAN NOT NULL DEFAULT true,
    -- Stable mapping even when the committee renames a seeded category.
    legacy_code TEXT CHECK (legacy_code IN ('MAINTENANCE', 'SECURITY', 'BILLING', 'AMENITIES', 'GOVERNANCE', 'OTHER')),
    created_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    PRIMARY KEY (tenant_id, id),
    FOREIGN KEY (tenant_id, parent_id) REFERENCES ticket_category(tenant_id, id),
    CHECK (parent_id IS DISTINCT FROM id),
    -- One name per level; two top-level categories count as the same level.
    CONSTRAINT ticket_category_name UNIQUE NULLS NOT DISTINCT (tenant_id, parent_id, name),
    UNIQUE (tenant_id, legacy_code),
    CHECK (legacy_code IS NULL OR parent_id IS NULL)
);

-- Seed the same stable category mapping for both application versions.
CREATE FUNCTION seed_ticket_categories(society_id UUID) RETURNS void
LANGUAGE sql SET search_path = pg_catalog, public AS $$
    INSERT INTO public.ticket_category (tenant_id, id, name, legacy_code)
    SELECT society_id, gen_random_uuid(), initcap(code), code
    FROM unnest(ARRAY['MAINTENANCE', 'SECURITY', 'BILLING', 'AMENITIES', 'GOVERNANCE', 'OTHER']) AS code
    WHERE NOT EXISTS (SELECT 1 FROM public.ticket_category
        WHERE tenant_id = society_id AND legacy_code = code)
    -- Concurrent first reads can also collide on the unique category name.
    ON CONFLICT DO NOTHING;
$$;

-- Read the existing societies as schema owner while backfilling in this transaction.
ALTER TABLE society NO FORCE ROW LEVEL SECURITY;
DO $$
DECLARE society_id UUID;
BEGIN
    FOR society_id IN SELECT id FROM society LOOP
        PERFORM seed_ticket_categories(society_id);
    END LOOP;
END $$;

-- The last number used in a society's references for one year: T-2026-000123.
CREATE TABLE ticket_sequence (
    tenant_id UUID NOT NULL REFERENCES society(id),
    year INTEGER NOT NULL CHECK (year BETWEEN 2000 AND 9999),
    last_value BIGINT NOT NULL CHECK (last_value >= 0),
    PRIMARY KEY (tenant_id, year)
);

ALTER TABLE ticket
    ADD COLUMN workflow_status TEXT CHECK (workflow_status IN (
        'OPEN', 'ASSIGNED', 'IN_PROGRESS', 'PAUSED', 'RESOLVED', 'CLOSED', 'REOPENED')),
    ADD COLUMN reference TEXT CHECK (reference ~ '^T-[0-9]{4}-[0-9]{6,}$'),
    ADD COLUMN unit_id UUID,
    ADD COLUMN location_label TEXT CHECK (length(btrim(location_label)) BETWEEN 1 AND 120),
    ADD COLUMN priority TEXT NOT NULL DEFAULT 'MEDIUM' CHECK (priority IN ('LOW', 'MEDIUM', 'HIGH', 'URGENT')),
    ADD COLUMN category_id UUID,
    ADD COLUMN subcategory_id UUID,
    -- Filled by the SLA policy of SOC-222; empty until then.
    ADD COLUMN first_response_due_at TIMESTAMPTZ,
    ADD COLUMN resolution_due_at TIMESTAMPTZ,
    ADD COLUMN sla_rule_version BIGINT,
    ADD COLUMN first_responded_at TIMESTAMPTZ,
    ADD COLUMN visibility TEXT NOT NULL DEFAULT 'PRIVATE' CHECK (visibility IN ('PRIVATE', 'COMMUNITY')),
    ADD COLUMN version BIGINT NOT NULL DEFAULT 0 CHECK (version >= 0);

-- Existing tickets are filled in. Forced RLS and the update trigger are lifted for this migration's
-- transaction only.
ALTER TABLE ticket NO FORCE ROW LEVEL SECURITY;
ALTER TABLE ticket DISABLE TRIGGER ticket_update;

UPDATE ticket SET category_id = category.id, workflow_status = ticket.status, category = category.legacy_code
FROM ticket_category category
WHERE category.tenant_id = ticket.tenant_id AND category.legacy_code = CASE
    WHEN ticket.category IN ('MAINTENANCE', 'SECURITY', 'BILLING', 'AMENITIES', 'GOVERNANCE')
    THEN ticket.category ELSE 'OTHER' END;

-- Start the sequence in each society's local year, including tickets raised before the upgrade.
WITH numbered AS (
    SELECT ticket.id, date_part('year', ticket.created_at AT TIME ZONE society.timezone)::integer AS year,
        row_number() OVER (PARTITION BY ticket.tenant_id,
            date_part('year', ticket.created_at AT TIME ZONE society.timezone) ORDER BY ticket.created_at, ticket.id) AS number
    FROM ticket JOIN society ON society.id = ticket.tenant_id
)
UPDATE ticket SET reference = 'T-' || numbered.year || '-' ||
    lpad(numbered.number::text, greatest(6, length(numbered.number::text)), '0')
FROM numbered WHERE numbered.id = ticket.id;

INSERT INTO ticket_sequence (tenant_id, year, last_value)
SELECT ticket.tenant_id, date_part('year', ticket.created_at AT TIME ZONE society.timezone)::integer, count(*)
FROM ticket JOIN society ON society.id = ticket.tenant_id GROUP BY 1, 2;

ALTER TABLE ticket ENABLE TRIGGER ticket_update;
ALTER TABLE ticket FORCE ROW LEVEL SECURITY;
ALTER TABLE society FORCE ROW LEVEL SECURITY;

ALTER TABLE ticket
    ALTER COLUMN workflow_status SET NOT NULL,
    ALTER COLUMN reference SET NOT NULL,
    ALTER COLUMN category_id SET NOT NULL,
    ADD CONSTRAINT ticket_reference UNIQUE (tenant_id, reference),
    ADD CONSTRAINT ticket_unit FOREIGN KEY (tenant_id, unit_id) REFERENCES society_unit(tenant_id, id),
    ADD CONSTRAINT ticket_category_fk FOREIGN KEY (tenant_id, category_id) REFERENCES ticket_category(tenant_id, id),
    ADD CONSTRAINT ticket_subcategory_fk FOREIGN KEY (tenant_id, subcategory_id)
        REFERENCES ticket_category(tenant_id, id),
    -- A flat's complaint is never shown to the whole society.
    ADD CONSTRAINT ticket_community_is_common_area CHECK (visibility = 'PRIVATE' OR unit_id IS NULL);

-- Old binaries deserialize the original status and event columns as Java enums. Keep those values
-- readable and store the full workflow beside them. Old event inserts still use their original shape.
ALTER TABLE ticket_event
    ADD COLUMN workflow_action TEXT CHECK (workflow_action IN ('RAISED', 'ASSIGNED', 'STATUS_CHANGED', 'COMMENTED', 'REOPENED')),
    ADD COLUMN workflow_from_status TEXT,
    ADD COLUMN workflow_to_status TEXT;

CREATE FUNCTION ticket_legacy_status(workflow TEXT) RETURNS TEXT
LANGUAGE sql IMMUTABLE STRICT SET search_path = pg_catalog AS $$
    SELECT CASE workflow WHEN 'ASSIGNED' THEN 'OPEN' WHEN 'REOPENED' THEN 'OPEN'
        WHEN 'PAUSED' THEN 'IN_PROGRESS' ELSE workflow END;
$$;

CREATE FUNCTION project_ticket_event() RETURNS trigger
LANGUAGE plpgsql SET search_path = pg_catalog, public AS $$
BEGIN
    IF NEW.workflow_action IS NOT NULL THEN
        NEW.action := CASE WHEN NEW.workflow_action IN ('COMMENTED', 'REOPENED') THEN 'STATUS_CHANGED'
            ELSE NEW.workflow_action END;
        NEW.from_status := public.ticket_legacy_status(NEW.workflow_from_status);
        NEW.to_status := public.ticket_legacy_status(NEW.workflow_to_status);
    END IF;
    RETURN NEW;
END $$;
CREATE TRIGGER ticket_event_legacy_projection BEFORE INSERT ON ticket_event
    FOR EACH ROW EXECUTE FUNCTION project_ticket_event();

CREATE INDEX ix_ticket_workflow_status ON ticket(tenant_id, workflow_status, created_at, id);
CREATE INDEX ix_ticket_community ON ticket(tenant_id, created_at, id) WHERE visibility = 'COMMUNITY';

-- What the reporter and the committee write on a ticket. Never changed or removed.
CREATE TABLE ticket_comment (
    tenant_id UUID NOT NULL REFERENCES society(id),
    id UUID NOT NULL,
    ticket_id UUID NOT NULL,
    author_membership_id UUID NOT NULL,
    body TEXT NOT NULL CHECK (length(btrim(body)) BETWEEN 1 AND 4000),
    created_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    PRIMARY KEY (tenant_id, id),
    FOREIGN KEY (tenant_id, ticket_id) REFERENCES ticket(tenant_id, id),
    FOREIGN KEY (tenant_id, author_membership_id) REFERENCES society_membership(tenant_id, id)
);
CREATE INDEX ix_ticket_comment_ticket ON ticket_comment(tenant_id, ticket_id, created_at, id);

-- The private files (SOC-52) attached to a ticket, when it was raised or with a comment.
CREATE TABLE ticket_attachment (
    tenant_id UUID NOT NULL REFERENCES society(id),
    file_id UUID NOT NULL,
    ticket_id UUID NOT NULL,
    comment_id UUID,
    added_by_membership_id UUID NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    PRIMARY KEY (tenant_id, file_id),
    FOREIGN KEY (tenant_id, file_id) REFERENCES stored_file(tenant_id, id),
    FOREIGN KEY (tenant_id, ticket_id) REFERENCES ticket(tenant_id, id),
    FOREIGN KEY (tenant_id, comment_id) REFERENCES ticket_comment(tenant_id, id),
    FOREIGN KEY (tenant_id, added_by_membership_id) REFERENCES society_membership(tenant_id, id)
);
CREATE INDEX ix_ticket_attachment_ticket ON ticket_attachment(tenant_id, ticket_id, created_at, file_id);

DO $$
DECLARE table_name TEXT;
BEGIN
    FOREACH table_name IN ARRAY ARRAY['ticket_category', 'ticket_sequence', 'ticket_comment', 'ticket_attachment'] LOOP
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

GRANT SELECT, INSERT ON ticket_category, ticket_sequence, ticket_comment, ticket_attachment TO "${app_runtime_role}";
GRANT UPDATE (name, active) ON ticket_category TO "${app_runtime_role}";
GRANT UPDATE (last_value) ON ticket_sequence TO "${app_runtime_role}";
GRANT UPDATE (workflow_status, version, first_responded_at) ON ticket TO "${app_runtime_role}";

-- Previous releases still insert the category enum and omit the new columns. Use the same tenant
-- sequence as the complaint API. Current releases supply category_id and get the legacy enum projection.
CREATE FUNCTION fill_ticket_compatibility() RETURNS trigger
LANGUAGE plpgsql SET search_path = pg_catalog, public AS $$
DECLARE
    reference_year INTEGER;
    reference_number BIGINT;
BEGIN
    IF NEW.category_id IS NULL THEN
        NEW.category := CASE WHEN NEW.category IN ('MAINTENANCE', 'SECURITY', 'BILLING', 'AMENITIES', 'GOVERNANCE')
            THEN NEW.category ELSE 'OTHER' END;
        PERFORM public.seed_ticket_categories(NEW.tenant_id);
        SELECT id INTO NEW.category_id FROM public.ticket_category
        WHERE tenant_id = NEW.tenant_id AND legacy_code = NEW.category;
    ELSE
        SELECT coalesce(legacy_code, 'OTHER') INTO NEW.category FROM public.ticket_category
        WHERE tenant_id = NEW.tenant_id AND id = NEW.category_id;
    END IF;
    IF NEW.reference IS NULL THEN
        SELECT extract(year FROM NEW.created_at AT TIME ZONE timezone)::integer INTO reference_year
        FROM public.society WHERE id = NEW.tenant_id;
        INSERT INTO public.ticket_sequence (tenant_id, year, last_value) VALUES (NEW.tenant_id, reference_year, 1)
        ON CONFLICT (tenant_id, year) DO UPDATE SET last_value = ticket_sequence.last_value + 1
        RETURNING last_value INTO reference_number;
        NEW.reference := 'T-' || reference_year || '-' ||
            lpad(reference_number::text, greatest(6, length(reference_number::text)), '0');
    END IF;
    NEW.workflow_status := coalesce(NEW.workflow_status, NEW.status);
    NEW.status := public.ticket_legacy_status(NEW.workflow_status);
    RETURN NEW;
END $$;
CREATE TRIGGER ticket_insert_compatibility BEFORE INSERT ON ticket
    FOR EACH ROW EXECUTE FUNCTION fill_ticket_compatibility();

CREATE OR REPLACE FUNCTION validate_ticket_update() RETURNS trigger
LANGUAGE plpgsql SET search_path = pg_catalog, public AS $$
BEGIN
    IF (NEW.tenant_id, NEW.id, NEW.title, NEW.description, NEW.raised_by_membership_id, NEW.created_at,
            NEW.reference, NEW.unit_id, NEW.location_label, NEW.category, NEW.category_id, NEW.subcategory_id)
            IS DISTINCT FROM
            (OLD.tenant_id, OLD.id, OLD.title, OLD.description, OLD.raised_by_membership_id, OLD.created_at,
            OLD.reference, OLD.unit_id, OLD.location_label, OLD.category, OLD.category_id, OLD.subcategory_id) THEN
        RAISE EXCEPTION 'ticket report fields are immutable' USING ERRCODE = '23514';
    END IF;
    -- A legacy update supplies only legacy state, assignee and timestamps. Advance the version so a
    -- current client that read before this update still sees a stale-version conflict.
    IF NEW.version = OLD.version AND NEW.workflow_status = OLD.workflow_status
            AND NEW.first_responded_at IS NOT DISTINCT FROM OLD.first_responded_at
            AND (NEW.status, NEW.updated_at, NEW.assignee_membership_id, NEW.resolved_at, NEW.closed_at)
                IS DISTINCT FROM (OLD.status, OLD.updated_at, OLD.assignee_membership_id, OLD.resolved_at, OLD.closed_at) THEN
        IF NEW.status <> OLD.status THEN
            IF NEW.status NOT IN ('OPEN', 'IN_PROGRESS', 'RESOLVED', 'CLOSED') THEN
                RAISE EXCEPTION 'unsupported legacy ticket status' USING ERRCODE = '23514';
            END IF;
            NEW.workflow_status := NEW.status;
        END IF;
        NEW.version := OLD.version + 1;
    END IF;
    IF OLD.workflow_status = 'CLOSED' AND NEW.workflow_status <> 'REOPENED' THEN
        RAISE EXCEPTION 'a closed ticket can only be reopened' USING ERRCODE = '23514';
    END IF;
    IF NEW.version <> OLD.version + 1 THEN
        RAISE EXCEPTION 'a ticket change must advance its version by one' USING ERRCODE = '23514';
    END IF;
    NEW.status := public.ticket_legacy_status(NEW.workflow_status);
    RETURN NEW;
END $$;
