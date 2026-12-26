-- SOC-180: pgvector and the copilot knowledge index (AI-01, AI-05).
--
-- knowledge_source holds one version of one searchable source; knowledge_chunk holds its chunks and
-- their embeddings. HELP sources are Societix-authored how-to articles: platform rows with tenant_id
-- NULL, readable by every society and written only by platform migrations such as this one. Every
-- other kind belongs to one society. Only HELP is indexed today; the other kinds are declared so the
-- owning tickets (SOC-165, SOC-166, SOC-168, SOC-115, and LEDGER summaries) only add rows.
--
-- The vector extension is not a trusted extension, so only a superuser can create it. Local and test
-- databases create it in infra/postgres/initdb/20-create-vector-extension.sh; other environments have
-- an administrator create it before this migration. The statement below then does nothing, and it
-- creates the extension only where the deployer is a superuser.
CREATE EXTENSION IF NOT EXISTS vector;

CREATE TABLE knowledge_source (
    id UUID PRIMARY KEY,
    -- NULL only for HELP: a platform article shared by every society.
    tenant_id UUID REFERENCES society(id),
    source_kind VARCHAR(8) NOT NULL
        CHECK (source_kind IN ('HELP', 'LEDGER', 'BYLAW', 'NOTICE', 'MOM', 'QUOTE')),
    -- The owning record's handle, e.g. a help article slug or a ledger transaction id.
    source_ref VARCHAR(200) NOT NULL CHECK (length(btrim(source_ref)) > 0),
    title VARCHAR(200) NOT NULL CHECK (length(btrim(title)) > 0),
    body TEXT NOT NULL CHECK (length(body) <= 100000),
    -- Set by knowledge_source_hash_body() on every insert and body change; never by a caller.
    body_sha256 CHAR(64) NOT NULL,
    -- Article revision, document version or ledger period sequence, depending on the kind.
    version INTEGER NOT NULL CHECK (version >= 1),
    effective_from DATE NOT NULL,
    superseded_at TIMESTAMPTZ,
    deleted_at TIMESTAMPTZ,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    UNIQUE (tenant_id, id),
    UNIQUE NULLS NOT DISTINCT (tenant_id, source_kind, source_ref, version),
    CHECK ((tenant_id IS NULL) = (source_kind = 'HELP')),
    -- A deleted source keeps no text, so a deletion or erasure removes the content as well as its chunks.
    CHECK ((deleted_at IS NULL AND length(btrim(body)) > 0) OR (deleted_at IS NOT NULL AND body = ''))
);
CREATE FUNCTION knowledge_source_hash_body() RETURNS trigger
LANGUAGE plpgsql SET search_path = pg_catalog, public, pg_temp AS $$
BEGIN
    NEW.body_sha256 := encode(sha256(convert_to(NEW.body, 'UTF8')), 'hex');
    RETURN NEW;
END
$$;
CREATE TRIGGER knowledge_source_hash_body BEFORE INSERT OR UPDATE ON knowledge_source
    FOR EACH ROW EXECUTE FUNCTION knowledge_source_hash_body();

CREATE INDEX ix_knowledge_source_current ON knowledge_source(tenant_id, source_kind, source_ref)
    WHERE deleted_at IS NULL AND superseded_at IS NULL;

CREATE TABLE knowledge_chunk (
    id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    -- NULL only for chunks of HELP sources.
    tenant_id UUID REFERENCES society(id),
    source_id UUID NOT NULL,
    -- The source text the chunk was cut from; a chunk whose hash no longer matches is stale.
    source_sha256 CHAR(64) NOT NULL CHECK (source_sha256 ~ '^[0-9a-f]{64}$'),
    ordinal INTEGER NOT NULL CHECK (ordinal >= 0),
    content TEXT NOT NULL CHECK (length(btrim(content)) > 0 AND length(content) <= 4000),
    embedding vector(1024) NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    UNIQUE (source_id, source_sha256, ordinal),
    -- Checked for society chunks; HELP chunks are written only by knowledge_store_help_chunk below,
    -- which checks the source itself.
    FOREIGN KEY (tenant_id, source_id) REFERENCES knowledge_source(tenant_id, id)
);
CREATE INDEX ix_knowledge_chunk_source ON knowledge_chunk(source_id);
CREATE INDEX ix_knowledge_chunk_embedding ON knowledge_chunk USING hnsw (embedding vector_cosine_ops);

-- Reads: the request's own society plus the HELP rows (tenant_id NULL). Writes from the runtime role:
-- only the request's own society, never a NULL row. The extra policies below let only the migration
-- owner, which owns knowledge_store_help_chunk, write NULL rows.
DO $$
DECLARE
    table_name TEXT;
    request_tenant CONSTANT TEXT := $tenant$CASE
        WHEN current_setting('app.tenant_id', true) ~* '^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$'
        THEN current_setting('app.tenant_id', true)::uuid ELSE NULL::uuid END$tenant$;
BEGIN
    FOREACH table_name IN ARRAY ARRAY['knowledge_source', 'knowledge_chunk'] LOOP
        EXECUTE format('ALTER TABLE %I ENABLE ROW LEVEL SECURITY', table_name);
        EXECUTE format('ALTER TABLE %I FORCE ROW LEVEL SECURITY', table_name);
        EXECUTE format('CREATE POLICY knowledge_read ON %I FOR SELECT USING (tenant_id IS NULL OR tenant_id = %s)',
                table_name, request_tenant);
        EXECUTE format('CREATE POLICY knowledge_insert ON %I FOR INSERT WITH CHECK (tenant_id = %s)',
                table_name, request_tenant);
        EXECUTE format('CREATE POLICY knowledge_update ON %I FOR UPDATE USING (tenant_id = %s) WITH CHECK (tenant_id = %s)',
                table_name, request_tenant, request_tenant);
        EXECUTE format('CREATE POLICY knowledge_delete ON %I FOR DELETE USING (tenant_id = %s)',
                table_name, request_tenant);
        EXECUTE format('CREATE POLICY knowledge_platform_help ON %I FOR ALL TO %I USING (tenant_id IS NULL) WITH CHECK (tenant_id IS NULL)',
                table_name, current_user);
    END LOOP;
END $$;

GRANT SELECT, INSERT ON knowledge_source, knowledge_chunk TO "${app_runtime_role}";
GRANT UPDATE (superseded_at, deleted_at, body) ON knowledge_source TO "${app_runtime_role}";
GRANT DELETE ON knowledge_chunk TO "${app_runtime_role}";
REVOKE TRUNCATE ON knowledge_source, knowledge_chunk FROM "${app_runtime_role}";
REVOKE DELETE ON knowledge_source FROM "${app_runtime_role}";

-- The only path from the application to HELP chunks. It runs as the migration owner, writes only
-- chunks of a current HELP source whose text hash the caller names, and only text that is a verbatim
-- part of that source, so the runtime role can (re)compute embeddings but never add or change help text.
CREATE FUNCTION knowledge_store_help_chunk(
    p_source_id UUID, p_source_sha256 TEXT, p_ordinal INTEGER, p_content TEXT, p_embedding vector(1024))
RETURNS VOID
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = pg_catalog, public, pg_temp
AS $function$
DECLARE
    source_body TEXT;
BEGIN
    SELECT s.body INTO source_body
    FROM public.knowledge_source s
    WHERE s.id = p_source_id
      AND s.source_kind = 'HELP'
      AND s.tenant_id IS NULL
      AND s.deleted_at IS NULL
      AND s.superseded_at IS NULL
      AND s.body_sha256 = p_source_sha256
    FOR SHARE;
    IF source_body IS NULL THEN
        RAISE EXCEPTION 'not a current HELP source with that text' USING ERRCODE = '22023';
    END IF;
    IF p_content IS NULL OR length(btrim(p_content)) = 0 OR strpos(source_body, p_content) = 0 THEN
        RAISE EXCEPTION 'a HELP chunk must be part of its source text' USING ERRCODE = '22023';
    END IF;
    INSERT INTO public.knowledge_chunk(tenant_id, source_id, source_sha256, ordinal, content, embedding)
    VALUES (NULL, p_source_id, p_source_sha256, p_ordinal, p_content, p_embedding)
    ON CONFLICT (source_id, source_sha256, ordinal) DO UPDATE
        SET content = EXCLUDED.content, embedding = EXCLUDED.embedding;
END
$function$;

-- Removes HELP chunks that no longer match a current HELP source (superseded, deleted or edited).
CREATE FUNCTION knowledge_prune_help_chunks()
RETURNS INTEGER
LANGUAGE sql
SECURITY DEFINER
SET search_path = pg_catalog, public, pg_temp
AS $function$
    WITH removed AS (
        DELETE FROM public.knowledge_chunk c
        WHERE c.tenant_id IS NULL
          AND NOT EXISTS (
              SELECT 1 FROM public.knowledge_source s
              WHERE s.id = c.source_id
                AND s.tenant_id IS NULL
                AND s.deleted_at IS NULL
                AND s.superseded_at IS NULL
                AND s.body_sha256 = c.source_sha256)
        RETURNING 1)
    SELECT count(*)::integer FROM removed
$function$;

REVOKE ALL ON FUNCTION knowledge_store_help_chunk(UUID, TEXT, INTEGER, TEXT, vector) FROM PUBLIC;
REVOKE ALL ON FUNCTION knowledge_prune_help_chunks() FROM PUBLIC;
GRANT EXECUTE ON FUNCTION knowledge_store_help_chunk(UUID, TEXT, INTEGER, TEXT, vector) TO "${app_runtime_role}";
GRANT EXECUTE ON FUNCTION knowledge_prune_help_chunks() TO "${app_runtime_role}";

-- The first HELP articles. Their chunks and embeddings are computed by the application at start-up
-- (KnowledgeHelpIndexer), because the embedder runs in the application. A later article revision is a
-- new row with version + 1 in a new migration, which also sets superseded_at on the old row.
INSERT INTO knowledge_source(id, tenant_id, source_kind, source_ref, title, body, version, effective_from) VALUES
('6b0c3f1e-5a8d-4e27-9a51-180000000001', NULL, 'HELP', 'help/approve-a-member', 'How to approve a new member',
 'When a resident asks to join your society, the request waits in the membership queue. A secretary or '
 || 'committee member opens Members, then Pending requests, and checks the unit number and the relationship '
 || 'the resident chose, such as owner or tenant. Approve the request if the details match your records, or '
 || 'reject it with a short reason. After approval the resident can sign in and sees the society. Approving '
 || 'a member never gives committee powers; roles are assigned separately.',
 1, DATE '2026-12-25'),
('6b0c3f1e-5a8d-4e27-9a51-180000000002', NULL, 'HELP', 'help/read-the-trial-balance', 'How to read the trial balance',
 'The trial balance lists every ledger account with its total debits and total credits for the chosen '
 || 'period. Open Accounts, then Reports, then Trial balance, and pick the accounting period. Each row is '
 || 'one account. The two totals at the bottom must be equal; if they are, every journal entry was recorded '
 || 'with matching debit and credit lines. A large balance on a suspense account means some payments still '
 || 'need to be matched. The trial balance is a check, not a statement for residents.',
 1, DATE '2026-12-25'),
('6b0c3f1e-5a8d-4e27-9a51-180000000003', NULL, 'HELP', 'help/record-a-vendor-payout', 'How to record a vendor payout',
 'To pay a vendor such as a plumber or a security agency, the treasurer opens Payouts and creates a payout '
 || 'for a vendor from the vendor master, with the amount and the invoice reference. A second committee '
 || 'member must approve it, so one person never both raises and approves a payment. After approval the '
 || 'payout uses the vendor''s approved bank account. Mark it paid once the bank transfer is done, and the '
 || 'ledger records the expense.',
 1, DATE '2026-12-25'),
('6b0c3f1e-5a8d-4e27-9a51-180000000004', NULL, 'HELP', 'help/raise-a-ticket', 'How to raise a complaint or request',
 'Any approved member can raise a ticket for a problem in the society, such as a water leak, a broken lift '
 || 'or a noisy generator. Open Helpdesk, choose Raise a ticket, give a short title, describe the problem and '
 || 'pick a category. The committee assigns the ticket and moves it from open to in progress to resolved. You '
 || 'can follow your own tickets under My tickets.',
 1, DATE '2026-12-25');
