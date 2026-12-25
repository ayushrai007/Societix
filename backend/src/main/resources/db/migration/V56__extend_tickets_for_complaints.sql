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
    created_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    PRIMARY KEY (tenant_id, id),
    FOREIGN KEY (tenant_id, parent_id) REFERENCES ticket_category(tenant_id, id),
    CHECK (parent_id IS DISTINCT FROM id),
    -- One name per level; two top-level categories count as the same level.
    CONSTRAINT ticket_category_name UNIQUE NULLS NOT DISTINCT (tenant_id, parent_id, name)
);

-- Every society starts with the six categories the application list had. A society created later
-- gets them from the application the first time its categories are read.
INSERT INTO ticket_category (tenant_id, id, name)
SELECT society.id, gen_random_uuid(), category.name
FROM society CROSS JOIN (VALUES ('Maintenance'), ('Security'), ('Billing'), ('Amenities'), ('Governance'), ('Other'))
    AS category(name);

-- The last number used in a society's references for one year: T-2026-000123.
CREATE TABLE ticket_sequence (
    tenant_id UUID NOT NULL REFERENCES society(id),
    year INTEGER NOT NULL CHECK (year BETWEEN 2000 AND 9999),
    last_value BIGINT NOT NULL CHECK (last_value >= 0),
    PRIMARY KEY (tenant_id, year)
);

ALTER TABLE ticket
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

UPDATE ticket SET category_id = category.id
FROM ticket_category category
WHERE category.tenant_id = ticket.tenant_id AND category.parent_id IS NULL
    AND category.name = CASE
        WHEN ticket.category IN ('MAINTENANCE', 'SECURITY', 'BILLING', 'AMENITIES', 'GOVERNANCE')
        THEN initcap(ticket.category) ELSE 'Other' END;

-- References follow the order tickets were raised in, by calendar year in UTC.
UPDATE ticket SET reference = numbered.reference
FROM (
    SELECT id, 'T-' || to_char(created_at AT TIME ZONE 'UTC', 'YYYY') || '-' || lpad((row_number() OVER (
        PARTITION BY tenant_id, date_part('year', created_at AT TIME ZONE 'UTC') ORDER BY created_at, id))::text, 6, '0')
        AS reference
    FROM ticket
) numbered
WHERE numbered.id = ticket.id;

INSERT INTO ticket_sequence (tenant_id, year, last_value)
SELECT tenant_id, date_part('year', created_at AT TIME ZONE 'UTC')::integer, count(*)
FROM ticket GROUP BY 1, 2;

ALTER TABLE ticket ENABLE TRIGGER ticket_update;
ALTER TABLE ticket FORCE ROW LEVEL SECURITY;

ALTER TABLE ticket
    ALTER COLUMN reference SET NOT NULL,
    ALTER COLUMN category_id SET NOT NULL,
    ADD CONSTRAINT ticket_reference UNIQUE (tenant_id, reference),
    ADD CONSTRAINT ticket_unit FOREIGN KEY (tenant_id, unit_id) REFERENCES society_unit(tenant_id, id),
    ADD CONSTRAINT ticket_category_fk FOREIGN KEY (tenant_id, category_id) REFERENCES ticket_category(tenant_id, id),
    ADD CONSTRAINT ticket_subcategory_fk FOREIGN KEY (tenant_id, subcategory_id)
        REFERENCES ticket_category(tenant_id, id),
    -- A flat's complaint is never shown to the whole society.
    ADD CONSTRAINT ticket_community_is_common_area CHECK (visibility = 'PRIVATE' OR unit_id IS NULL);

-- The workflow gains ASSIGNED, PAUSED and REOPENED.
ALTER TABLE ticket DROP CONSTRAINT ticket_status_check;
ALTER TABLE ticket ADD CONSTRAINT ticket_status_check CHECK (status IN (
    'OPEN', 'ASSIGNED', 'IN_PROGRESS', 'PAUSED', 'RESOLVED', 'CLOSED', 'REOPENED'));
ALTER TABLE ticket_event DROP CONSTRAINT ticket_event_action_check;
ALTER TABLE ticket_event ADD CONSTRAINT ticket_event_action_check CHECK (action IN (
    'RAISED', 'ASSIGNED', 'STATUS_CHANGED', 'COMMENTED', 'REOPENED'));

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
GRANT UPDATE (version, first_responded_at) ON ticket TO "${app_runtime_role}";

-- The old category text is replaced by category_id. The update rule is rewritten without it first.
CREATE OR REPLACE FUNCTION validate_ticket_update() RETURNS trigger
LANGUAGE plpgsql SET search_path = public, pg_temp AS $$
BEGIN
    IF (NEW.tenant_id, NEW.id, NEW.title, NEW.description, NEW.raised_by_membership_id, NEW.created_at,
            NEW.reference, NEW.unit_id, NEW.location_label)
            IS DISTINCT FROM
            (OLD.tenant_id, OLD.id, OLD.title, OLD.description, OLD.raised_by_membership_id, OLD.created_at,
            OLD.reference, OLD.unit_id, OLD.location_label) THEN
        RAISE EXCEPTION 'ticket report fields are immutable' USING ERRCODE = '23514';
    END IF;
    -- A closed ticket changes in one way only: its reporter reopens it.
    IF OLD.status = 'CLOSED' AND NEW.status <> 'REOPENED' THEN
        RAISE EXCEPTION 'a closed ticket can only be reopened' USING ERRCODE = '23514';
    END IF;
    IF NEW.version <> OLD.version + 1 THEN
        RAISE EXCEPTION 'a ticket change must advance its version by one' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END $$;

ALTER TABLE ticket DROP COLUMN category;
