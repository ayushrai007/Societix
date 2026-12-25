-- SOC-142: a resident chooses who sees their details. Each choice is an event that is never changed or
-- removed, so the history is auditable; the latest event for a choice is the one in force. Without
-- an event, the phone number is hidden from the directory.
CREATE TABLE member_consent_event (
    tenant_id               uuid NOT NULL,
    id                      bigint GENERATED ALWAYS AS IDENTITY,
    membership_id           uuid NOT NULL,
    choice                  text NOT NULL CHECK (choice IN ('DIRECTORY_PHONE')),
    value                   text NOT NULL CHECK (value IN ('HIDDEN', 'MEMBERS')),
    recorded_by_identity_id uuid NOT NULL,
    recorded_at             timestamptz NOT NULL DEFAULT clock_timestamp(),
    PRIMARY KEY (tenant_id, id),
    FOREIGN KEY (tenant_id, membership_id) REFERENCES society_membership (tenant_id, id)
);
CREATE INDEX member_consent_event_current ON member_consent_event (tenant_id, membership_id, choice, id DESC);

ALTER TABLE member_consent_event ENABLE ROW LEVEL SECURITY;
ALTER TABLE member_consent_event FORCE ROW LEVEL SECURITY;
CREATE POLICY member_consent_event_tenant_isolation ON member_consent_event
    USING (tenant_id = CASE
        WHEN current_setting('app.tenant_id', true) ~* '^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$'
        THEN current_setting('app.tenant_id', true)::uuid END)
    WITH CHECK (tenant_id = CASE
        WHEN current_setting('app.tenant_id', true) ~* '^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$'
        THEN current_setting('app.tenant_id', true)::uuid END);

GRANT SELECT, INSERT (tenant_id, membership_id, choice, value, recorded_by_identity_id)
    ON member_consent_event TO "${app_runtime_role}";

CREATE TRIGGER member_consent_event_immutable BEFORE UPDATE OR DELETE OR TRUNCATE ON member_consent_event
    FOR EACH STATEMENT EXECUTE FUNCTION reject_access_log_mutation();

-- The member list filters by role.
CREATE INDEX society_membership_roles ON society_membership USING gin (roles);
