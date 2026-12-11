CREATE TABLE notification_delivery_attempt (
    tenant_id    uuid NOT NULL REFERENCES society (id),
    event_id     uuid NOT NULL,
    channel_key  text NOT NULL,
    attempt_number smallint NOT NULL DEFAULT 1 CHECK (attempt_number BETWEEN 1 AND 3),
    status       text NOT NULL,
    attempted_at timestamptz NOT NULL DEFAULT now(),
    delivered_at timestamptz,
    updated_at   timestamptz NOT NULL DEFAULT now(),
    CONSTRAINT notification_delivery_attempt_pk
        PRIMARY KEY (tenant_id, event_id, channel_key, attempt_number),
    CONSTRAINT notification_delivery_attempt_event_fk
        FOREIGN KEY (event_id, tenant_id) REFERENCES outbox (id, tenant_id),
    CONSTRAINT notification_delivery_attempt_channel_check
        CHECK (channel_key IN ('in-app', 'whatsapp', 'sms')),
    CONSTRAINT notification_delivery_attempt_status_check
        CHECK (status IN ('STARTED', 'FAILED', 'RETRYABLE', 'SENT', 'DELIVERED', 'UNKNOWN')),
    CONSTRAINT notification_delivery_attempt_delivered_at_check
        CHECK ((status = 'DELIVERED') = (delivered_at IS NOT NULL))
);

CREATE INDEX notification_delivery_attempt_event_idx
    ON notification_delivery_attempt (tenant_id, event_id, attempted_at);

ALTER TABLE notification_delivery_attempt ENABLE ROW LEVEL SECURITY;
ALTER TABLE notification_delivery_attempt FORCE ROW LEVEL SECURITY;

CREATE POLICY notification_delivery_attempt_tenant_isolation ON notification_delivery_attempt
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

GRANT SELECT, INSERT, UPDATE ON TABLE notification_delivery_attempt TO "${app_runtime_role}";
