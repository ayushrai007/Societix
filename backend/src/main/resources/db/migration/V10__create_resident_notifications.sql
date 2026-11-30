CREATE TABLE resident_notification (
    id          uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    tenant_id   uuid NOT NULL REFERENCES society (id),
    event_id    uuid NOT NULL,
    resident_id uuid NOT NULL,
    title       text NOT NULL,
    body        text NOT NULL,
    created_at  timestamptz NOT NULL DEFAULT now(),
    CONSTRAINT resident_notification_event_fk
        FOREIGN KEY (event_id, tenant_id) REFERENCES outbox (id, tenant_id),
    CONSTRAINT resident_notification_once_per_event UNIQUE (tenant_id, event_id),
    CONSTRAINT resident_notification_title_not_blank CHECK (length(btrim(title)) > 0),
    CONSTRAINT resident_notification_body_not_blank CHECK (length(btrim(body)) > 0)
);

CREATE INDEX resident_notification_inbox_idx
    ON resident_notification (tenant_id, resident_id, created_at DESC);

ALTER TABLE resident_notification ENABLE ROW LEVEL SECURITY;
ALTER TABLE resident_notification FORCE ROW LEVEL SECURITY;

CREATE POLICY resident_notification_tenant_isolation ON resident_notification
    USING (
        tenant_id = CASE
            WHEN current_setting('app.tenant_id', true) ~* '^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$'
                THEN current_setting('app.tenant_id', true)::uuid
            ELSE NULL::uuid
        END
    )
    WITH CHECK (
        tenant_id = CASE
            WHEN current_setting('app.tenant_id', true) ~* '^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$'
                THEN current_setting('app.tenant_id', true)::uuid
            ELSE NULL::uuid
        END
    );

GRANT SELECT, INSERT ON TABLE resident_notification TO "${app_runtime_role}";

-- A WhatsApp submission may be accepted even when its HTTP response is lost. Persist the
-- submission state in its own transaction so outbox rollback cannot make a retry resend it.
CREATE TABLE whatsapp_delivery_attempt (
    tenant_id           uuid NOT NULL REFERENCES society (id),
    event_id             uuid NOT NULL,
    state                text NOT NULL,
    provider_message_id  text,
    created_at           timestamptz NOT NULL DEFAULT now(),
    updated_at           timestamptz NOT NULL DEFAULT now(),
    CONSTRAINT whatsapp_delivery_attempt_pk PRIMARY KEY (tenant_id, event_id),
    CONSTRAINT whatsapp_delivery_attempt_state_check
        CHECK (state IN ('SUBMITTING', 'RETRYABLE', 'ACCEPTED', 'SENT', 'DELIVERED', 'READ', 'FAILED')),
    CONSTRAINT whatsapp_delivery_attempt_message_id_not_blank
        CHECK (provider_message_id IS NULL OR length(btrim(provider_message_id)) > 0)
);

CREATE UNIQUE INDEX whatsapp_delivery_attempt_provider_message_id_idx
    ON whatsapp_delivery_attempt (provider_message_id)
    WHERE provider_message_id IS NOT NULL;

ALTER TABLE whatsapp_delivery_attempt ENABLE ROW LEVEL SECURITY;
ALTER TABLE whatsapp_delivery_attempt FORCE ROW LEVEL SECURITY;

CREATE POLICY whatsapp_delivery_attempt_tenant_isolation ON whatsapp_delivery_attempt
    USING (
        tenant_id = CASE
            WHEN current_setting('app.tenant_id', true) ~* '^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$'
                THEN current_setting('app.tenant_id', true)::uuid
            ELSE NULL::uuid
        END
    )
    WITH CHECK (
        tenant_id = CASE
            WHEN current_setting('app.tenant_id', true) ~* '^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$'
                THEN current_setting('app.tenant_id', true)::uuid
            ELSE NULL::uuid
        END
    );

GRANT SELECT, INSERT, UPDATE ON TABLE whatsapp_delivery_attempt TO "${app_runtime_role}";
