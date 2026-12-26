-- SOC-168: minutes as versioned records. Each meeting has at most one minutes record, whose text lives in
-- append-only revisions. The record moves DRAFT -> CIRCULATED -> CONFIRMED: circulating publishes the
-- current revision as a MINUTES notice (SOC-166) with a frozen audience; confirming, at a later meeting,
-- freezes that revision and keeps its rendered PDF as a MINUTES document (SOC-165). A revision saved
-- after circulation returns the record to DRAFT, to be circulated again. Confirmed minutes never change.
-- Merges after V56 (#91); the open PRs hold V51 to V56.

CREATE TABLE governance_minutes (
    tenant_id UUID NOT NULL REFERENCES society(id),
    id UUID NOT NULL,
    meeting_id UUID NOT NULL,
    status TEXT NOT NULL DEFAULT 'DRAFT' CHECK (status IN ('DRAFT', 'CIRCULATED', 'CONFIRMED')),
    -- The expectedVersion of every command: 0 on insert, then one more with each change.
    version BIGINT NOT NULL DEFAULT 0 CHECK (version >= 0),
    -- The newest revision's number, kept by the revision trigger below.
    current_revision BIGINT NOT NULL DEFAULT 0 CHECK (current_revision >= 0),
    created_by UUID NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    -- The latest circulation. It stays when a later revision reopens the draft, so the next circulation
    -- can go out as a correction of this notice to the same recipients.
    circulated_revision BIGINT CHECK (circulated_revision > 0),
    circulated_notice_id UUID,
    circulated_by UUID,
    circulated_at TIMESTAMPTZ,
    circulation_count INTEGER NOT NULL DEFAULT 0 CHECK (circulation_count >= 0),
    -- The confirmation: the later meeting that confirmed the minutes, the revision it confirmed, the
    -- SHA-256 of that revision's text, and the PDF kept in the document repository.
    confirmed_revision BIGINT CHECK (confirmed_revision > 0),
    confirming_meeting_id UUID,
    confirmed_by UUID,
    confirmed_at TIMESTAMPTZ,
    text_sha256 TEXT CHECK (text_sha256 ~ '^[0-9a-f]{64}$'),
    document_id UUID,
    document_version_id UUID,
    pdf_file_id UUID,
    pdf_sha256 TEXT CHECK (pdf_sha256 ~ '^[0-9a-f]{64}$'),
    PRIMARY KEY (tenant_id, id),
    UNIQUE (tenant_id, meeting_id),
    UNIQUE (tenant_id, document_id),
    FOREIGN KEY (tenant_id, meeting_id) REFERENCES governance_meeting(tenant_id, id),
    FOREIGN KEY (tenant_id, confirming_meeting_id) REFERENCES governance_meeting(tenant_id, id),
    FOREIGN KEY (tenant_id, circulated_notice_id) REFERENCES governance_notice(tenant_id, id),
    FOREIGN KEY (tenant_id, document_id) REFERENCES society_document(tenant_id, id),
    FOREIGN KEY (tenant_id, document_version_id) REFERENCES society_document_version(tenant_id, id),
    FOREIGN KEY (tenant_id, pdf_file_id) REFERENCES stored_file(tenant_id, id),
    FOREIGN KEY (tenant_id, created_by) REFERENCES society_membership(tenant_id, id),
    FOREIGN KEY (tenant_id, circulated_by) REFERENCES society_membership(tenant_id, id),
    FOREIGN KEY (tenant_id, confirmed_by) REFERENCES society_membership(tenant_id, id),
    CHECK (confirming_meeting_id IS DISTINCT FROM meeting_id),
    CHECK ((circulated_at IS NULL) = (circulated_notice_id IS NULL)
        AND (circulated_at IS NULL) = (circulated_by IS NULL)
        AND (circulated_at IS NULL) = (circulated_revision IS NULL)
        AND (circulated_at IS NULL) = (circulation_count = 0)),
    CHECK (status <> 'CIRCULATED' OR (circulated_at IS NOT NULL AND circulated_revision = current_revision)),
    CHECK ((status = 'CONFIRMED') = (confirmed_at IS NOT NULL)),
    CHECK (status <> 'CONFIRMED' OR (confirmed_revision = current_revision AND circulated_revision = current_revision
        AND confirming_meeting_id IS NOT NULL AND confirmed_by IS NOT NULL AND text_sha256 IS NOT NULL
        AND document_id IS NOT NULL AND document_version_id IS NOT NULL AND pdf_file_id IS NOT NULL
        AND pdf_sha256 IS NOT NULL)),
    CHECK (status = 'CONFIRMED' OR (confirmed_revision IS NULL AND confirming_meeting_id IS NULL
        AND confirmed_by IS NULL AND text_sha256 IS NULL AND document_id IS NULL AND document_version_id IS NULL
        AND pdf_file_id IS NULL AND pdf_sha256 IS NULL))
);
CREATE INDEX governance_minutes_confirming_meeting ON governance_minutes (tenant_id, confirming_meeting_id)
    WHERE confirming_meeting_id IS NOT NULL;

-- One saved text of the minutes. Revisions are append-only: an edit is a new revision. source says who
-- wrote it: HUMAN, or AI_DRAFT for a copilot draft (SOC-183) that a person must save again before the
-- minutes can be circulated.
CREATE TABLE governance_minutes_revision (
    tenant_id UUID NOT NULL REFERENCES society(id),
    id UUID NOT NULL,
    minutes_id UUID NOT NULL,
    revision_number BIGINT NOT NULL CHECK (revision_number > 0),
    body_markdown TEXT NOT NULL CHECK (body_markdown = btrim(body_markdown)
        AND length(body_markdown) BETWEEN 1 AND 20000),
    source TEXT NOT NULL CHECK (source IN ('HUMAN', 'AI_DRAFT')),
    note TEXT CHECK (note = btrim(note) AND length(note) BETWEEN 1 AND 500),
    created_by UUID NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    PRIMARY KEY (tenant_id, id),
    UNIQUE (tenant_id, minutes_id, revision_number),
    FOREIGN KEY (tenant_id, minutes_id) REFERENCES governance_minutes(tenant_id, id),
    FOREIGN KEY (tenant_id, created_by) REFERENCES society_membership(tenant_id, id)
);

ALTER TABLE governance_minutes ENABLE ROW LEVEL SECURITY;
ALTER TABLE governance_minutes FORCE ROW LEVEL SECURITY;
CREATE POLICY governance_minutes_tenant_isolation ON governance_minutes
    USING (tenant_id = CASE
        WHEN current_setting('app.tenant_id', true) ~* '^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$'
        THEN current_setting('app.tenant_id', true)::uuid END)
    WITH CHECK (tenant_id = CASE
        WHEN current_setting('app.tenant_id', true) ~* '^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$'
        THEN current_setting('app.tenant_id', true)::uuid END);

ALTER TABLE governance_minutes_revision ENABLE ROW LEVEL SECURITY;
ALTER TABLE governance_minutes_revision FORCE ROW LEVEL SECURITY;
CREATE POLICY governance_minutes_revision_tenant_isolation ON governance_minutes_revision
    USING (tenant_id = CASE
        WHEN current_setting('app.tenant_id', true) ~* '^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$'
        THEN current_setting('app.tenant_id', true)::uuid END)
    WITH CHECK (tenant_id = CASE
        WHEN current_setting('app.tenant_id', true) ~* '^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$'
        THEN current_setting('app.tenant_id', true)::uuid END);

-- The runtime role never deletes, never rewrites a revision, and changes only the columns a command sets.
GRANT SELECT, INSERT (tenant_id, id, meeting_id, created_by) ON governance_minutes TO "${app_runtime_role}";
GRANT UPDATE (status, version, current_revision, updated_at, circulated_revision, circulated_notice_id,
    circulated_by, circulated_at, circulation_count, confirmed_revision, confirming_meeting_id, confirmed_by,
    confirmed_at, text_sha256, document_id, document_version_id, pdf_file_id, pdf_sha256)
    ON governance_minutes TO "${app_runtime_role}";
GRANT SELECT, INSERT (tenant_id, id, minutes_id, revision_number, body_markdown, source, note, created_by)
    ON governance_minutes_revision TO "${app_runtime_role}";

-- No minutes record is removed, and no revision is changed or removed.
CREATE FUNCTION reject_governance_minutes_change() RETURNS trigger LANGUAGE plpgsql
SET search_path = pg_catalog, public AS $$
BEGIN
    RAISE EXCEPTION '% rows cannot be changed or removed', TG_TABLE_NAME USING ERRCODE = '23514';
END $$;
CREATE TRIGGER governance_minutes_permanent BEFORE DELETE OR TRUNCATE ON governance_minutes
    FOR EACH STATEMENT EXECUTE FUNCTION reject_governance_minutes_change();
CREATE TRIGGER governance_minutes_revision_append_only
    BEFORE UPDATE OR DELETE OR TRUNCATE ON governance_minutes_revision
    FOR EACH STATEMENT EXECUTE FUNCTION reject_governance_minutes_change();

-- A minutes record starts as an empty DRAFT. Afterwards: confirmed minutes never change; the meeting and
-- author stay; the current revision is always the newest; and the state moves only DRAFT -> CIRCULATED
-- (a HUMAN revision, recorded as circulated), CIRCULATED -> DRAFT (a newer revision), or CIRCULATED ->
-- CONFIRMED (at a later meeting already held, with the circulated text's hash and its MINUTES PDF).
CREATE FUNCTION guard_governance_minutes() RETURNS trigger LANGUAGE plpgsql
SET search_path = pg_catalog, public AS $$
DECLARE
    newest bigint;
    current_source text;
    confirmed_text text;
    minuted_at timestamptz;
    confirming_at timestamptz;
BEGIN
    IF TG_OP = 'INSERT' THEN
        IF NEW.status <> 'DRAFT' OR NEW.version <> 0 OR NEW.current_revision <> 0 OR NEW.circulated_at IS NOT NULL
                OR NEW.circulation_count <> 0 OR NEW.confirmed_at IS NOT NULL THEN
            RAISE EXCEPTION 'minutes start as an empty draft' USING ERRCODE = '23514';
        END IF;
        RETURN NEW;
    END IF;
    IF OLD.status = 'CONFIRMED' THEN
        RAISE EXCEPTION 'confirmed minutes cannot change' USING ERRCODE = '23514';
    END IF;
    IF NEW.tenant_id IS DISTINCT FROM OLD.tenant_id OR NEW.id IS DISTINCT FROM OLD.id
            OR NEW.meeting_id IS DISTINCT FROM OLD.meeting_id OR NEW.created_by IS DISTINCT FROM OLD.created_by
            OR NEW.created_at IS DISTINCT FROM OLD.created_at THEN
        RAISE EXCEPTION 'minutes keep their meeting and author' USING ERRCODE = '23514';
    END IF;
    SELECT max(revision_number) INTO newest FROM public.governance_minutes_revision
    WHERE tenant_id = NEW.tenant_id AND minutes_id = NEW.id;
    IF newest IS DISTINCT FROM NEW.current_revision THEN
        RAISE EXCEPTION 'the current revision of minutes is their newest revision' USING ERRCODE = '23514';
    END IF;
    IF NEW.status = 'DRAFT' AND OLD.status = 'CIRCULATED' AND NEW.current_revision = OLD.current_revision THEN
        RAISE EXCEPTION 'circulated minutes return to draft only with a new revision' USING ERRCODE = '23514';
    END IF;
    IF NEW.status = 'CIRCULATED' AND OLD.status = 'CIRCULATED' AND (NEW.circulated_at IS DISTINCT FROM OLD.circulated_at
            OR NEW.current_revision <> OLD.current_revision) THEN
        RAISE EXCEPTION 'circulated minutes change only by a new revision or a confirmation' USING ERRCODE = '23514';
    END IF;
    IF NEW.circulated_at IS DISTINCT FROM OLD.circulated_at OR NEW.circulated_notice_id IS DISTINCT FROM OLD.circulated_notice_id
            OR NEW.circulated_revision IS DISTINCT FROM OLD.circulated_revision
            OR NEW.circulated_by IS DISTINCT FROM OLD.circulated_by
            OR NEW.circulation_count IS DISTINCT FROM OLD.circulation_count THEN
        IF NOT (OLD.status = 'DRAFT' AND NEW.status = 'CIRCULATED'
                AND NEW.circulation_count = OLD.circulation_count + 1) THEN
            RAISE EXCEPTION 'minutes record a circulation only when a draft is circulated' USING ERRCODE = '23514';
        END IF;
    END IF;
    IF NEW.status = 'CIRCULATED' AND OLD.status = 'DRAFT' THEN
        IF NEW.circulated_at IS NOT DISTINCT FROM OLD.circulated_at THEN
            RAISE EXCEPTION 'circulating minutes records the circulation' USING ERRCODE = '23514';
        END IF;
        SELECT source INTO current_source FROM public.governance_minutes_revision
        WHERE tenant_id = NEW.tenant_id AND minutes_id = NEW.id AND revision_number = NEW.current_revision;
        IF current_source IS DISTINCT FROM 'HUMAN' THEN
            RAISE EXCEPTION 'an AI draft must be saved by a person before the minutes are circulated'
                USING ERRCODE = '23514';
        END IF;
    END IF;
    IF NEW.status = 'CONFIRMED' THEN
        IF OLD.status <> 'CIRCULATED' THEN
            RAISE EXCEPTION 'only circulated minutes can be confirmed' USING ERRCODE = '23514';
        END IF;
        SELECT scheduled_at INTO minuted_at FROM public.governance_meeting
        WHERE tenant_id = NEW.tenant_id AND id = NEW.meeting_id;
        SELECT scheduled_at INTO confirming_at FROM public.governance_meeting
        WHERE tenant_id = NEW.tenant_id AND id = NEW.confirming_meeting_id;
        IF confirming_at IS NULL OR confirming_at <= minuted_at OR confirming_at > NEW.confirmed_at THEN
            RAISE EXCEPTION 'minutes are confirmed at a later meeting that has been held' USING ERRCODE = '23514';
        END IF;
        SELECT body_markdown INTO confirmed_text FROM public.governance_minutes_revision
        WHERE tenant_id = NEW.tenant_id AND minutes_id = NEW.id AND revision_number = NEW.confirmed_revision;
        IF NEW.text_sha256 IS DISTINCT FROM encode(sha256(convert_to(confirmed_text, 'UTF8')), 'hex') THEN
            RAISE EXCEPTION 'the confirmed text hash must match the confirmed revision' USING ERRCODE = '23514';
        END IF;
        IF NOT EXISTS (
                SELECT 1 FROM public.society_document_version v
                JOIN public.society_document d ON d.tenant_id = v.tenant_id AND d.id = v.document_id
                JOIN public.stored_file f ON f.tenant_id = v.tenant_id AND f.id = v.file_id
                WHERE v.tenant_id = NEW.tenant_id AND v.id = NEW.document_version_id AND v.document_id = NEW.document_id
                    AND v.file_id = NEW.pdf_file_id AND d.kind = 'MINUTES' AND f.sniffed_type = 'application/pdf'
                    AND f.sha256 = NEW.pdf_sha256) THEN
            RAISE EXCEPTION 'confirmed minutes keep their PDF as a MINUTES document version' USING ERRCODE = '23514';
        END IF;
    END IF;
    NEW.version := OLD.version + 1;
    NEW.updated_at := clock_timestamp();
    RETURN NEW;
END $$;
CREATE TRIGGER governance_minutes_guard BEFORE INSERT OR UPDATE ON governance_minutes
    FOR EACH ROW EXECUTE FUNCTION guard_governance_minutes();

-- A minutes record is never left without a revision: checked when the transaction commits.
CREATE FUNCTION require_governance_minutes_revision() RETURNS trigger LANGUAGE plpgsql
SET search_path = pg_catalog, public AS $$
BEGIN
    IF NOT EXISTS (SELECT 1 FROM public.governance_minutes_revision
                   WHERE tenant_id = NEW.tenant_id AND minutes_id = NEW.id) THEN
        RAISE EXCEPTION 'minutes need at least one revision' USING ERRCODE = '23514';
    END IF;
    RETURN NULL;
END $$;
CREATE CONSTRAINT TRIGGER governance_minutes_has_revision AFTER INSERT ON governance_minutes
    DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION require_governance_minutes_revision();

-- A new revision is the next number, only while the minutes are not confirmed. The minutes row is locked
-- first, so two writers cannot both take one number.
CREATE FUNCTION guard_governance_minutes_revision() RETURNS trigger LANGUAGE plpgsql
SET search_path = pg_catalog, public AS $$
DECLARE minutes record;
BEGIN
    SELECT status, current_revision INTO minutes FROM public.governance_minutes
    WHERE tenant_id = NEW.tenant_id AND id = NEW.minutes_id FOR UPDATE;
    IF minutes.status = 'CONFIRMED' THEN
        RAISE EXCEPTION 'confirmed minutes take no new revision' USING ERRCODE = '23514';
    END IF;
    IF NEW.revision_number <> minutes.current_revision + 1 THEN
        RAISE EXCEPTION 'a minutes revision must follow the newest revision' USING ERRCODE = '23514';
    END IF;
    NEW.created_at := clock_timestamp();
    RETURN NEW;
END $$;
CREATE TRIGGER governance_minutes_revision_insert BEFORE INSERT ON governance_minutes_revision
    FOR EACH ROW EXECUTE FUNCTION guard_governance_minutes_revision();

-- Saving a revision makes it current and, for circulated minutes, reopens the draft.
CREATE FUNCTION advance_governance_minutes() RETURNS trigger LANGUAGE plpgsql
SET search_path = pg_catalog, public AS $$
BEGIN
    UPDATE public.governance_minutes SET current_revision = NEW.revision_number, status = 'DRAFT'
    WHERE tenant_id = NEW.tenant_id AND id = NEW.minutes_id;
    RETURN NULL;
END $$;
CREATE TRIGGER governance_minutes_revision_saved AFTER INSERT ON governance_minutes_revision
    FOR EACH ROW EXECUTE FUNCTION advance_governance_minutes();

-- Circulating and confirming minutes go to the audit chain; the existing allow-list is kept.
DO $$
DECLARE existing_check TEXT;
BEGIN
    SELECT pg_get_expr(conbin, conrelid) INTO STRICT existing_check
    FROM pg_constraint
    WHERE conrelid = 'public.audit_log'::regclass AND conname = 'audit_log_action_check';
    ALTER TABLE audit_log DROP CONSTRAINT audit_log_action_check;
    EXECUTE format('ALTER TABLE audit_log ADD CONSTRAINT audit_log_action_check CHECK ((%s) OR action IN (%L, %L))',
        existing_check, 'MINUTES_CIRCULATED', 'MINUTES_CONFIRMED');
END $$;
