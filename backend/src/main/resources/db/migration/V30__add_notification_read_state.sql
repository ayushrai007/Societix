-- SOC-32: residents read their in-app inbox. A notification may link to the record it is about by
-- resource type and ID (never a URL), and is marked read once.

ALTER TABLE resident_notification
    ADD COLUMN read_at timestamptz,
    ADD COLUMN resource_type text,
    ADD COLUMN resource_id uuid,
    ADD CONSTRAINT resident_notification_link_complete
        CHECK ((resource_type IS NULL) = (resource_id IS NULL)),
    ADD CONSTRAINT resident_notification_resource_type_format
        CHECK (resource_type IS NULL OR resource_type ~ '^[a-z][a-z0-9_]{0,39}$');

-- Keyset pages run newest first with the ID as a tie-breaker; unread pages and counts use their own index.
DROP INDEX resident_notification_inbox_idx;
CREATE INDEX resident_notification_inbox_idx
    ON resident_notification (tenant_id, resident_id, created_at DESC, id DESC);
CREATE INDEX resident_notification_unread_idx
    ON resident_notification (tenant_id, resident_id, created_at DESC, id DESC)
    WHERE read_at IS NULL;

-- Once read, a notification stays read at its first read time.
CREATE FUNCTION keep_first_notification_read() RETURNS trigger LANGUAGE plpgsql
SET search_path = public, pg_temp AS $$
BEGIN
    IF OLD.read_at IS NOT NULL THEN
        NEW.read_at := OLD.read_at;
    END IF;
    RETURN NEW;
END
$$;

CREATE TRIGGER resident_notification_read_once
    BEFORE UPDATE OF read_at ON resident_notification
    FOR EACH ROW EXECUTE FUNCTION keep_first_notification_read();

-- The runtime role may change nothing but the read time.
GRANT UPDATE (read_at) ON resident_notification TO "${app_runtime_role}";
