-- SOC-181 part 3: copilot conversations, their messages (asynchronous turns deduplicated by the
-- client's message id) and ticket drafts the member confirms before a helpdesk ticket is raised.
--
-- What a member typed and the reply they were shown are personal data. Both are stored encrypted
-- (AES-GCM in the application, as for member phone numbers) and only for the conversation's retention
-- period: delete_after is moved to 30 days after the last message by default, and the daily job
-- copilot.conversation-retention deletes the conversation, its messages and its drafts when it passes.
-- The masked question sent to the model is never stored.

CREATE TABLE copilot_conversation (
    tenant_id UUID NOT NULL REFERENCES society(id),
    id UUID NOT NULL,
    -- Only this membership may read or add to the conversation.
    membership_id UUID NOT NULL,
    identity_id UUID NOT NULL REFERENCES identity_account(id),
    started_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    last_message_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    delete_after TIMESTAMPTZ NOT NULL,
    PRIMARY KEY (tenant_id, id),
    FOREIGN KEY (tenant_id, membership_id) REFERENCES society_membership(tenant_id, id),
    CHECK (delete_after > started_at),
    CHECK (last_message_at >= started_at)
);
CREATE INDEX copilot_conversation_due ON copilot_conversation (delete_after);

CREATE TABLE copilot_message (
    tenant_id UUID NOT NULL REFERENCES society(id),
    id UUID NOT NULL,
    conversation_id UUID NOT NULL,
    -- 1, 2, 3, ... per conversation, in the order the messages were written; GET ?after= reads by it.
    seq INTEGER NOT NULL CHECK (seq > 0),
    author TEXT NOT NULL CHECK (author IN ('USER', 'ASSISTANT')),
    -- AES-GCM ciphertext of the text the member typed (USER) or was shown (ASSISTANT). An assistant
    -- message with no model text (a fallback or an abstention) has none.
    body_enc BYTEA,
    created_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    -- USER only: the turn, deduplicated by the id the client chose for it.
    client_message_id UUID,
    turn_status TEXT CHECK (turn_status IN ('PENDING', 'PROCESSING', 'DONE')),
    attempts INTEGER NOT NULL DEFAULT 0 CHECK (attempts >= 0),
    -- When a PENDING turn is picked up by the sweep, or when a PROCESSING turn's claim runs out.
    lease_until TIMESTAMPTZ,
    -- The roles and authorization version of the token the turn was sent with. The turn is answered
    -- with these roles only while the membership still has this version.
    submitted_roles TEXT[],
    authorization_version BIGINT,
    -- ASSISTANT only: the turn it answers and the answer's outcome.
    reply_to UUID,
    answer_status TEXT CHECK (answer_status IN ('ANSWERED', 'FIGURES', 'ABSTAINED', 'FALLBACK')),
    reason TEXT CHECK (reason ~ '^[A-Z][A-Z_]{0,39}$'),
    handoff TEXT CHECK (handoff ~ '^[A-Z][A-Z_]{0,39}$'),
    notice TEXT CHECK (length(notice) BETWEEN 1 AND 200),
    citations JSONB CHECK (jsonb_typeof(citations) = 'array'),
    figures JSONB CHECK (jsonb_typeof(figures) = 'object'),
    PRIMARY KEY (tenant_id, id),
    UNIQUE (tenant_id, conversation_id, seq),
    UNIQUE (tenant_id, conversation_id, client_message_id),
    UNIQUE (tenant_id, reply_to),
    FOREIGN KEY (tenant_id, conversation_id) REFERENCES copilot_conversation(tenant_id, id) ON DELETE CASCADE,
    FOREIGN KEY (tenant_id, reply_to) REFERENCES copilot_message(tenant_id, id) ON DELETE CASCADE,
    CHECK (author <> 'USER' OR (body_enc IS NOT NULL AND client_message_id IS NOT NULL AND turn_status IS NOT NULL
        AND submitted_roles IS NOT NULL AND authorization_version IS NOT NULL AND reply_to IS NULL
        AND answer_status IS NULL AND reason IS NULL AND handoff IS NULL AND notice IS NULL AND citations IS NULL
        AND figures IS NULL)),
    CHECK (author <> 'ASSISTANT' OR (client_message_id IS NULL AND turn_status IS NULL AND lease_until IS NULL
        AND submitted_roles IS NULL AND authorization_version IS NULL AND reply_to IS NOT NULL
        AND answer_status IS NOT NULL AND citations IS NOT NULL)),
    CHECK (turn_status IS NULL OR (turn_status = 'DONE') = (lease_until IS NULL))
);
-- The turns the sweep may pick up.
CREATE INDEX copilot_message_turns_due ON copilot_message (lease_until) WHERE turn_status IN ('PENDING', 'PROCESSING');

-- One access-log row per turn (access_log, V34). The row is committed before the turn is answered, so a
-- turn that is reclaimed after its worker failed or restarted, or that two workers hold at once, would
-- write it again; AccessLog.recordCopilotTurn inserts it ON CONFLICT DO NOTHING on this index, and any
-- other second insert fails. Only which rows may be added changes: access_log stays append-only, the
-- first row is never touched, and the columns and the day digest are as V34 made them. No row can match
-- yet, because no turn existed before this migration.
CREATE UNIQUE INDEX access_log_one_row_per_copilot_turn ON access_log (tenant_id, subject_id)
    WHERE kind = 'COPILOT_QUERY' AND subject_type = 'copilot_message';

CREATE TABLE copilot_ticket_draft (
    tenant_id UUID NOT NULL REFERENCES society(id),
    id UUID NOT NULL,
    conversation_id UUID NOT NULL,
    -- The member's question the draft was made from.
    message_id UUID NOT NULL,
    membership_id UUID NOT NULL,
    status TEXT NOT NULL CHECK (status IN ('DRAFT', 'CONFIRMED', 'DISCARDED')),
    -- AES-GCM ciphertext of the suggested title and description, kept only while the draft is open. On
    -- confirmation the ticket holds what the member confirmed, and these are cleared.
    title_enc BYTEA,
    description_enc BYTEA,
    category TEXT NOT NULL CHECK (category ~ '^[A-Z][A-Z_]{0,39}$'),
    ticket_id UUID,
    created_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    decided_at TIMESTAMPTZ,
    PRIMARY KEY (tenant_id, id),
    FOREIGN KEY (tenant_id, conversation_id) REFERENCES copilot_conversation(tenant_id, id) ON DELETE CASCADE,
    FOREIGN KEY (tenant_id, message_id) REFERENCES copilot_message(tenant_id, id) ON DELETE CASCADE,
    FOREIGN KEY (tenant_id, membership_id) REFERENCES society_membership(tenant_id, id),
    -- The ticket stays in the helpdesk when the conversation is deleted.
    FOREIGN KEY (tenant_id, ticket_id) REFERENCES ticket(tenant_id, id),
    CHECK ((status = 'DRAFT') = (title_enc IS NOT NULL AND description_enc IS NOT NULL)),
    CHECK (status = 'DRAFT' OR (title_enc IS NULL AND description_enc IS NULL)),
    CHECK ((status = 'CONFIRMED') = (ticket_id IS NOT NULL)),
    CHECK ((status = 'DRAFT') = (decided_at IS NULL))
);
-- One open or confirmed draft per question; a discarded one may be drafted again.
CREATE UNIQUE INDEX copilot_ticket_draft_one_per_message ON copilot_ticket_draft (tenant_id, message_id)
    WHERE status IN ('DRAFT', 'CONFIRMED');

DO $$
DECLARE copilot_table text;
BEGIN
    FOREACH copilot_table IN ARRAY ARRAY['copilot_conversation', 'copilot_message', 'copilot_ticket_draft'] LOOP
        EXECUTE format('ALTER TABLE %1$s ENABLE ROW LEVEL SECURITY', copilot_table);
        EXECUTE format('ALTER TABLE %1$s FORCE ROW LEVEL SECURITY', copilot_table);
        EXECUTE format($policy$
            CREATE POLICY %1$s_tenant_isolation ON %1$s
                USING (tenant_id = CASE
                    WHEN current_setting('app.tenant_id', true) ~* '^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$'
                    THEN current_setting('app.tenant_id', true)::uuid END)
                WITH CHECK (tenant_id = CASE
                    WHEN current_setting('app.tenant_id', true) ~* '^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$'
                    THEN current_setting('app.tenant_id', true)::uuid END)
            $policy$, copilot_table);
    END LOOP;
END $$;

-- DELETE is for the retention job only: personal data leaves the database when its period ends.
GRANT SELECT, INSERT, DELETE ON copilot_conversation, copilot_message, copilot_ticket_draft TO "${app_runtime_role}";
GRANT UPDATE (last_message_at, delete_after) ON copilot_conversation TO "${app_runtime_role}";
GRANT UPDATE (turn_status, attempts, lease_until) ON copilot_message TO "${app_runtime_role}";
GRANT UPDATE (status, title_enc, description_enc, ticket_id, decided_at) ON copilot_ticket_draft TO "${app_runtime_role}";

-- A conversation keeps its owner; a draft leaves DRAFT once.
CREATE FUNCTION guard_copilot_ticket_draft() RETURNS trigger LANGUAGE plpgsql
SET search_path = pg_catalog, public AS $$
BEGIN
    IF OLD.status <> 'DRAFT' AND NEW.status IS DISTINCT FROM OLD.status THEN
        RAISE EXCEPTION 'a % ticket draft cannot change', OLD.status USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END $$;
CREATE TRIGGER copilot_ticket_draft_update BEFORE UPDATE ON copilot_ticket_draft
    FOR EACH ROW EXECUTE FUNCTION guard_copilot_ticket_draft();

-- The sweep picks up turns whose immediate dispatch was lost (a full worker pool, a restart). It visits
-- each society under its own app.tenant_id; this lists society and message ids only, never text.
CREATE FUNCTION copilot_turns_due(p_limit INTEGER) RETURNS TABLE (tenant_id UUID, message_id UUID)
LANGUAGE sql STABLE SECURITY DEFINER SET search_path = pg_catalog, pg_temp AS $$
    SELECT m.tenant_id, m.id FROM public.copilot_message m
    WHERE m.turn_status IN ('PENDING', 'PROCESSING') AND m.lease_until <= now()
    ORDER BY m.lease_until, m.tenant_id, m.id
    LIMIT least(greatest(p_limit, 1), 200)
$$;
-- The daily retention job: the societies with a conversation past its delete_after.
CREATE FUNCTION copilot_conversation_retention_tenants(after_id UUID, page_size INTEGER)
RETURNS TABLE (tenant_id UUID)
LANGUAGE sql STABLE SECURITY DEFINER SET search_path = pg_catalog, pg_temp AS $$
    SELECT DISTINCT c.tenant_id FROM public.copilot_conversation c
    WHERE c.delete_after <= now() AND (after_id IS NULL OR c.tenant_id > after_id)
    ORDER BY c.tenant_id LIMIT least(greatest(page_size, 1), 200)
$$;
REVOKE ALL ON FUNCTION copilot_turns_due(INTEGER) FROM PUBLIC;
REVOKE ALL ON FUNCTION copilot_conversation_retention_tenants(UUID, INTEGER) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION copilot_turns_due(INTEGER) TO "${app_runtime_role}";
GRANT EXECUTE ON FUNCTION copilot_conversation_retention_tenants(UUID, INTEGER) TO "${app_runtime_role}";
GRANT USAGE, CREATE ON SCHEMA public TO societix_outbox_queue_reader;
GRANT SELECT (tenant_id, id, turn_status, lease_until) ON copilot_message TO societix_outbox_queue_reader;
GRANT SELECT (tenant_id, delete_after) ON copilot_conversation TO societix_outbox_queue_reader;
ALTER FUNCTION copilot_turns_due(INTEGER) OWNER TO societix_outbox_queue_reader;
ALTER FUNCTION copilot_conversation_retention_tenants(UUID, INTEGER) OWNER TO societix_outbox_queue_reader;
REVOKE CREATE ON SCHEMA public FROM societix_outbox_queue_reader;
