-- SOC-165: the society document repository. Folders say who may read their documents; a document
-- keeps every version it ever had, each with the date it takes effect, so a reader (or the copilot,
-- SOC-180) can tell which version was in force on a given day.

-- A folder and its visibility. Folders never change: a different audience needs a different folder.
CREATE TABLE society_document_folder (
    tenant_id UUID NOT NULL REFERENCES society(id),
    id UUID NOT NULL,
    name TEXT NOT NULL CHECK (name = btrim(name) AND length(name) BETWEEN 1 AND 100),
    visibility TEXT NOT NULL CHECK (visibility IN ('ALL_MEMBERS', 'OWNERS', 'COMMITTEE', 'AUDITOR')),
    created_by UUID NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    PRIMARY KEY (tenant_id, id),
    FOREIGN KEY (tenant_id, created_by) REFERENCES society_membership(tenant_id, id)
);
CREATE UNIQUE INDEX society_document_folder_name ON society_document_folder (tenant_id, lower(name));

-- A document. version is the number of its newest version: it starts at 0 when the row is inserted,
-- becomes 1 when the first version is published in the same transaction, and goes up by one with
-- each later version. It is the expectedVersion of POST /documents/{id}/versions.
CREATE TABLE society_document (
    tenant_id UUID NOT NULL REFERENCES society(id),
    id UUID NOT NULL,
    folder_id UUID NOT NULL,
    kind TEXT NOT NULL CHECK (kind IN ('BYLAW', 'REGISTRATION', 'AUDIT_REPORT', 'MINUTES', 'CONTRACT', 'POLICY')),
    title TEXT NOT NULL CHECK (title = btrim(title) AND length(title) BETWEEN 1 AND 200),
    version BIGINT NOT NULL DEFAULT 0 CHECK (version >= 0),
    created_by UUID NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    PRIMARY KEY (tenant_id, id),
    FOREIGN KEY (tenant_id, folder_id) REFERENCES society_document_folder(tenant_id, id),
    FOREIGN KEY (tenant_id, created_by) REFERENCES society_membership(tenant_id, id)
);
CREATE INDEX society_document_recent ON society_document (tenant_id, created_at DESC, id DESC);
CREATE INDEX society_document_folder_recent ON society_document (tenant_id, folder_id, created_at DESC, id DESC);

-- One published version. Versions are append-only; the only change ever made to one is recording,
-- once, the next version that supersedes it.
CREATE TABLE society_document_version (
    tenant_id UUID NOT NULL REFERENCES society(id),
    id UUID NOT NULL,
    document_id UUID NOT NULL,
    version_number BIGINT NOT NULL CHECK (version_number > 0),
    file_id UUID NOT NULL,
    -- The society-local date from which this version is in force.
    effective_from DATE NOT NULL,
    note TEXT CHECK (note = btrim(note) AND length(note) BETWEEN 1 AND 500),
    published_by UUID NOT NULL,
    published_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    superseded_by UUID,
    superseded_at TIMESTAMPTZ,
    PRIMARY KEY (tenant_id, id),
    UNIQUE (tenant_id, document_id, version_number),
    UNIQUE (tenant_id, file_id),
    FOREIGN KEY (tenant_id, document_id) REFERENCES society_document(tenant_id, id),
    FOREIGN KEY (tenant_id, file_id) REFERENCES stored_file(tenant_id, id),
    FOREIGN KEY (tenant_id, published_by) REFERENCES society_membership(tenant_id, id),
    FOREIGN KEY (tenant_id, superseded_by) REFERENCES society_document_version(tenant_id, id),
    CHECK ((superseded_by IS NULL) = (superseded_at IS NULL))
);

ALTER TABLE society_document_folder ENABLE ROW LEVEL SECURITY;
ALTER TABLE society_document_folder FORCE ROW LEVEL SECURITY;
CREATE POLICY society_document_folder_tenant_isolation ON society_document_folder
    USING (tenant_id = CASE
        WHEN current_setting('app.tenant_id', true) ~* '^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$'
        THEN current_setting('app.tenant_id', true)::uuid END)
    WITH CHECK (tenant_id = CASE
        WHEN current_setting('app.tenant_id', true) ~* '^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$'
        THEN current_setting('app.tenant_id', true)::uuid END);

ALTER TABLE society_document ENABLE ROW LEVEL SECURITY;
ALTER TABLE society_document FORCE ROW LEVEL SECURITY;
CREATE POLICY society_document_tenant_isolation ON society_document
    USING (tenant_id = CASE
        WHEN current_setting('app.tenant_id', true) ~* '^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$'
        THEN current_setting('app.tenant_id', true)::uuid END)
    WITH CHECK (tenant_id = CASE
        WHEN current_setting('app.tenant_id', true) ~* '^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$'
        THEN current_setting('app.tenant_id', true)::uuid END);

ALTER TABLE society_document_version ENABLE ROW LEVEL SECURITY;
ALTER TABLE society_document_version FORCE ROW LEVEL SECURITY;
CREATE POLICY society_document_version_tenant_isolation ON society_document_version
    USING (tenant_id = CASE
        WHEN current_setting('app.tenant_id', true) ~* '^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$'
        THEN current_setting('app.tenant_id', true)::uuid END)
    WITH CHECK (tenant_id = CASE
        WHEN current_setting('app.tenant_id', true) ~* '^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$'
        THEN current_setting('app.tenant_id', true)::uuid END);

-- The runtime role never deletes. It may touch only the columns the version triggers below change.
GRANT SELECT, INSERT (tenant_id, id, name, visibility, created_by) ON society_document_folder TO "${app_runtime_role}";
GRANT SELECT, INSERT (tenant_id, id, folder_id, kind, title, created_by) ON society_document TO "${app_runtime_role}";
GRANT UPDATE (updated_at) ON society_document TO "${app_runtime_role}";
GRANT SELECT, INSERT (tenant_id, id, document_id, version_number, file_id, effective_from, note, published_by)
    ON society_document_version TO "${app_runtime_role}";
GRANT UPDATE (superseded_by, superseded_at) ON society_document_version TO "${app_runtime_role}";

-- Folders never change, and no folder, document or version is ever removed.
CREATE FUNCTION reject_society_document_removal() RETURNS trigger LANGUAGE plpgsql
SET search_path = pg_catalog, public AS $$
BEGIN
    RAISE EXCEPTION '% rows cannot be changed or removed', TG_TABLE_NAME USING ERRCODE = '23514';
END $$;
CREATE TRIGGER society_document_folder_immutable BEFORE UPDATE OR DELETE OR TRUNCATE ON society_document_folder
    FOR EACH STATEMENT EXECUTE FUNCTION reject_society_document_removal();
CREATE TRIGGER society_document_permanent BEFORE DELETE OR TRUNCATE ON society_document
    FOR EACH STATEMENT EXECUTE FUNCTION reject_society_document_removal();
CREATE TRIGGER society_document_version_permanent BEFORE DELETE OR TRUNCATE ON society_document_version
    FOR EACH STATEMENT EXECUTE FUNCTION reject_society_document_removal();

-- A document starts at version 0 and changes only when a version is published: its identity, folder,
-- kind and title stay, and its version always equals its newest version's number.
CREATE FUNCTION guard_society_document() RETURNS trigger LANGUAGE plpgsql
SET search_path = pg_catalog, public AS $$
DECLARE newest bigint;
BEGIN
    IF TG_OP = 'INSERT' THEN
        IF NEW.version <> 0 THEN
            RAISE EXCEPTION 'a document starts at version 0' USING ERRCODE = '23514';
        END IF;
        RETURN NEW;
    END IF;
    IF NEW.tenant_id IS DISTINCT FROM OLD.tenant_id OR NEW.id IS DISTINCT FROM OLD.id
            OR NEW.folder_id IS DISTINCT FROM OLD.folder_id OR NEW.kind IS DISTINCT FROM OLD.kind
            OR NEW.title IS DISTINCT FROM OLD.title OR NEW.created_by IS DISTINCT FROM OLD.created_by
            OR NEW.created_at IS DISTINCT FROM OLD.created_at THEN
        RAISE EXCEPTION 'a document keeps its folder, kind and title' USING ERRCODE = '23514';
    END IF;
    NEW.version := OLD.version + 1;
    NEW.updated_at := clock_timestamp();
    SELECT max(version_number) INTO newest FROM public.society_document_version
    WHERE tenant_id = NEW.tenant_id AND document_id = NEW.id;
    IF newest IS DISTINCT FROM NEW.version THEN
        RAISE EXCEPTION 'a document changes only when a version is published' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END $$;
CREATE TRIGGER society_document_guard BEFORE INSERT OR UPDATE ON society_document
    FOR EACH ROW EXECUTE FUNCTION guard_society_document();

-- A document is never left without a version: checked when the transaction commits.
CREATE FUNCTION require_society_document_version() RETURNS trigger LANGUAGE plpgsql
SET search_path = pg_catalog, public AS $$
BEGIN
    IF NOT EXISTS (SELECT 1 FROM public.society_document_version
                   WHERE tenant_id = NEW.tenant_id AND document_id = NEW.id) THEN
        RAISE EXCEPTION 'a document needs at least one version' USING ERRCODE = '23514';
    END IF;
    RETURN NULL;
END $$;
CREATE CONSTRAINT TRIGGER society_document_has_version AFTER INSERT ON society_document
    DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION require_society_document_version();

-- A new version is the next number, takes effect no earlier than the version before it, and arrives
-- unsuperseded. The document row is locked first, so two publishers cannot both take one number.
CREATE FUNCTION guard_society_document_version_insert() RETURNS trigger LANGUAGE plpgsql
SET search_path = pg_catalog, public AS $$
DECLARE previous record;
BEGIN
    PERFORM 1 FROM public.society_document WHERE tenant_id = NEW.tenant_id AND id = NEW.document_id FOR UPDATE;
    SELECT version_number, effective_from INTO previous FROM public.society_document_version
    WHERE tenant_id = NEW.tenant_id AND document_id = NEW.document_id
    ORDER BY version_number DESC LIMIT 1;
    IF NEW.version_number <> coalesce(previous.version_number, 0) + 1 THEN
        RAISE EXCEPTION 'a document version must follow the newest version' USING ERRCODE = '23514';
    END IF;
    IF previous.effective_from IS NOT NULL AND NEW.effective_from < previous.effective_from THEN
        RAISE EXCEPTION 'a document version cannot take effect before the version it supersedes'
            USING ERRCODE = '23514';
    END IF;
    IF NEW.superseded_by IS NOT NULL OR NEW.superseded_at IS NOT NULL THEN
        RAISE EXCEPTION 'a new document version is not superseded' USING ERRCODE = '23514';
    END IF;
    NEW.published_at := clock_timestamp();
    RETURN NEW;
END $$;
CREATE TRIGGER society_document_version_insert BEFORE INSERT ON society_document_version
    FOR EACH ROW EXECUTE FUNCTION guard_society_document_version_insert();

-- Publishing a version supersedes the one before it and advances the document, in the same statement.
CREATE FUNCTION publish_society_document_version() RETURNS trigger LANGUAGE plpgsql
SET search_path = pg_catalog, public AS $$
BEGIN
    UPDATE public.society_document_version SET superseded_by = NEW.id, superseded_at = NEW.published_at
    WHERE tenant_id = NEW.tenant_id AND document_id = NEW.document_id AND version_number = NEW.version_number - 1;
    UPDATE public.society_document SET updated_at = NEW.published_at
    WHERE tenant_id = NEW.tenant_id AND id = NEW.document_id;
    RETURN NULL;
END $$;
CREATE TRIGGER society_document_version_published AFTER INSERT ON society_document_version
    FOR EACH ROW EXECUTE FUNCTION publish_society_document_version();

-- A version changes once: it records the next version of the same document as its successor.
CREATE FUNCTION guard_society_document_version_update() RETURNS trigger LANGUAGE plpgsql
SET search_path = pg_catalog, public AS $$
BEGIN
    IF OLD.superseded_by IS NOT NULL THEN
        RAISE EXCEPTION 'a superseded document version cannot change' USING ERRCODE = '23514';
    END IF;
    IF NEW.tenant_id IS DISTINCT FROM OLD.tenant_id OR NEW.id IS DISTINCT FROM OLD.id
            OR NEW.document_id IS DISTINCT FROM OLD.document_id
            OR NEW.version_number IS DISTINCT FROM OLD.version_number OR NEW.file_id IS DISTINCT FROM OLD.file_id
            OR NEW.effective_from IS DISTINCT FROM OLD.effective_from OR NEW.note IS DISTINCT FROM OLD.note
            OR NEW.published_by IS DISTINCT FROM OLD.published_by
            OR NEW.published_at IS DISTINCT FROM OLD.published_at THEN
        RAISE EXCEPTION 'a published document version cannot change' USING ERRCODE = '23514';
    END IF;
    IF NEW.superseded_by IS NULL OR NOT EXISTS (
            SELECT 1 FROM public.society_document_version
            WHERE tenant_id = NEW.tenant_id AND id = NEW.superseded_by AND document_id = NEW.document_id
                AND version_number = NEW.version_number + 1) THEN
        RAISE EXCEPTION 'a document version is superseded only by the next version of the same document'
            USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END $$;
CREATE TRIGGER society_document_version_update BEFORE UPDATE ON society_document_version
    FOR EACH ROW EXECUTE FUNCTION guard_society_document_version_update();
