-- SOC-160: AGM/EGM meeting notices with proof of delivery, and each resident's preferred
-- notification channel.
--
-- Proof of delivery is not a second log: a notice recipient row links one resident to the one
-- outbox notification event sent to them, and SOC-31's notification_delivery_attempt log keyed by
-- that event records every channel attempt, its outcome, and the delivery time.
--
-- Every table is society-owned and uses the same fail-closed forced RLS policy as earlier
-- migrations: no valid app.tenant_id means no rows and no writes.

-- A resident's own first-choice channel within one society. Absence means the platform default
-- (in-app, the first rung of the SOC-31 escalation ladder).
CREATE TABLE resident_notification_preference (
    tenant_id   uuid NOT NULL REFERENCES society (id),
    resident_id uuid NOT NULL REFERENCES identity_account (id),
    channel_key text NOT NULL,
    updated_at  timestamptz NOT NULL DEFAULT now(),
    CONSTRAINT resident_notification_preference_pk PRIMARY KEY (tenant_id, resident_id),
    CONSTRAINT resident_notification_preference_channel_check
        CHECK (channel_key IN ('in-app', 'whatsapp', 'sms'))
);

-- A society's confirmed minimum notice period. There is no default: until a Secretary confirms the
-- value from the society's state act and bylaws (FR-2.1 names 14 and 21 days), no row exists and no
-- meeting can be scheduled or notice issued. updated_by/updated_at record who confirmed it and when.
CREATE TABLE governance_notice_policy (
    tenant_id           uuid PRIMARY KEY REFERENCES society (id),
    minimum_notice_days smallint NOT NULL,
    updated_by          uuid NOT NULL,
    updated_at          timestamptz NOT NULL DEFAULT now(),
    CONSTRAINT governance_notice_policy_days_check CHECK (minimum_notice_days BETWEEN 1 AND 365)
);

CREATE TABLE governance_meeting (
    id                   uuid PRIMARY KEY,
    tenant_id            uuid NOT NULL REFERENCES society (id),
    meeting_type         text NOT NULL,
    title                text NOT NULL,
    agenda               text NOT NULL,
    venue                text NOT NULL,
    scheduled_at         timestamptz NOT NULL,
    required_notice_days smallint NOT NULL,
    scheduled_by         uuid NOT NULL,
    idempotency_key      text NOT NULL,
    created_at           timestamptz NOT NULL DEFAULT now(),
    CONSTRAINT governance_meeting_tenant_id_key UNIQUE (tenant_id, id),
    CONSTRAINT governance_meeting_idempotency_key UNIQUE (tenant_id, idempotency_key),
    CONSTRAINT governance_meeting_type_check CHECK (meeting_type IN ('AGM', 'EGM')),
    CONSTRAINT governance_meeting_title_check CHECK (length(btrim(title)) BETWEEN 1 AND 200),
    CONSTRAINT governance_meeting_agenda_check CHECK (length(btrim(agenda)) BETWEEN 1 AND 4000),
    CONSTRAINT governance_meeting_venue_check CHECK (length(btrim(venue)) BETWEEN 1 AND 300),
    CONSTRAINT governance_meeting_notice_days_check CHECK (required_notice_days BETWEEN 1 AND 365),
    CONSTRAINT governance_meeting_idempotency_key_check
        CHECK (length(btrim(idempotency_key)) BETWEEN 1 AND 200)
);

CREATE INDEX governance_meeting_by_date ON governance_meeting (tenant_id, scheduled_at);

-- The notice exactly as issued: one per meeting, immutable evidence of what was sent and when.
CREATE TABLE governance_meeting_notice (
    id                   uuid PRIMARY KEY,
    tenant_id            uuid NOT NULL REFERENCES society (id),
    meeting_id           uuid NOT NULL,
    title                text NOT NULL,
    body                 text NOT NULL,
    required_notice_days smallint NOT NULL,
    recipient_count      integer NOT NULL,
    issued_by            uuid NOT NULL,
    issued_at            timestamptz NOT NULL,
    CONSTRAINT governance_meeting_notice_tenant_id_key UNIQUE (tenant_id, id),
    CONSTRAINT governance_meeting_notice_once_per_meeting UNIQUE (tenant_id, meeting_id),
    CONSTRAINT governance_meeting_notice_meeting_fk
        FOREIGN KEY (tenant_id, meeting_id) REFERENCES governance_meeting (tenant_id, id),
    CONSTRAINT governance_meeting_notice_title_check CHECK (length(btrim(title)) > 0),
    CONSTRAINT governance_meeting_notice_body_check CHECK (length(btrim(body)) > 0),
    CONSTRAINT governance_meeting_notice_days_check CHECK (required_notice_days BETWEEN 1 AND 365),
    CONSTRAINT governance_meeting_notice_recipient_count_check CHECK (recipient_count >= 0)
);

-- One row per approved resident per notice. The primary key makes a second notification to the
-- same resident for the same notice impossible; the event id ties the row to SOC-31's attempt log.
CREATE TABLE governance_notice_recipient (
    tenant_id             uuid NOT NULL REFERENCES society (id),
    notice_id             uuid NOT NULL,
    resident_id           uuid NOT NULL REFERENCES identity_account (id),
    preferred_channel     text NOT NULL,
    first_channel         text NOT NULL,
    notification_event_id uuid NOT NULL,
    queued_at             timestamptz NOT NULL DEFAULT now(),
    CONSTRAINT governance_notice_recipient_pk PRIMARY KEY (tenant_id, notice_id, resident_id),
    CONSTRAINT governance_notice_recipient_event_key UNIQUE (tenant_id, notification_event_id),
    CONSTRAINT governance_notice_recipient_notice_fk
        FOREIGN KEY (tenant_id, notice_id) REFERENCES governance_meeting_notice (tenant_id, id),
    CONSTRAINT governance_notice_recipient_event_fk
        FOREIGN KEY (notification_event_id, tenant_id) REFERENCES outbox (id, tenant_id),
    CONSTRAINT governance_notice_recipient_channel_check
        CHECK (preferred_channel IN ('in-app', 'whatsapp', 'sms')),
    CONSTRAINT governance_notice_recipient_first_channel_check
        CHECK (first_channel IN ('in-app', 'whatsapp', 'sms'))
);

-- A resident lists the notices sent to them (GET /api/v1/me/meeting-notices).
CREATE INDEX governance_notice_recipient_by_resident ON governance_notice_recipient (tenant_id, resident_id);

DO $$
DECLARE table_name TEXT;
BEGIN
    FOREACH table_name IN ARRAY ARRAY[
            'resident_notification_preference',
            'governance_notice_policy',
            'governance_meeting',
            'governance_meeting_notice',
            'governance_notice_recipient'] LOOP
        EXECUTE format('ALTER TABLE %I ENABLE ROW LEVEL SECURITY', table_name);
        EXECUTE format('ALTER TABLE %I FORCE ROW LEVEL SECURITY', table_name);
        EXECUTE format($policy$CREATE POLICY %I ON %I USING (
            tenant_id = CASE
                WHEN current_setting('app.tenant_id', true) ~* '^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$'
                THEN current_setting('app.tenant_id', true)::uuid ELSE NULL::uuid END
        ) WITH CHECK (
            tenant_id = CASE
                WHEN current_setting('app.tenant_id', true) ~* '^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$'
                THEN current_setting('app.tenant_id', true)::uuid ELSE NULL::uuid END
        )$policy$, table_name || '_tenant_isolation', table_name);
    END LOOP;
END $$;

-- Issued notices and their recipient lists are evidence: append-only for everyone.
CREATE FUNCTION reject_meeting_notice_mutation() RETURNS trigger
LANGUAGE plpgsql AS $$
BEGIN
    RAISE EXCEPTION 'issued meeting notices are append-only' USING ERRCODE = '23514';
END $$;

CREATE TRIGGER governance_meeting_notice_immutable
    BEFORE UPDATE OR DELETE ON governance_meeting_notice
    FOR EACH ROW EXECUTE FUNCTION reject_meeting_notice_mutation();
CREATE TRIGGER governance_notice_recipient_immutable
    BEFORE UPDATE OR DELETE ON governance_notice_recipient
    FOR EACH ROW EXECUTE FUNCTION reject_meeting_notice_mutation();

GRANT SELECT, INSERT, UPDATE ON TABLE resident_notification_preference TO "${app_runtime_role}";
GRANT SELECT, INSERT, UPDATE ON TABLE governance_notice_policy TO "${app_runtime_role}";
GRANT SELECT, INSERT ON TABLE governance_meeting TO "${app_runtime_role}";
GRANT SELECT, INSERT ON TABLE governance_meeting_notice TO "${app_runtime_role}";
GRANT SELECT, INSERT ON TABLE governance_notice_recipient TO "${app_runtime_role}";
