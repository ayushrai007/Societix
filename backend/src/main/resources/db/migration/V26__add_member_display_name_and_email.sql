-- SOC-16: a member's name, so a Secretary approves a person and not a phone number (RES-02).

-- The name the member gives with their request. Existing rows predate names, so they get a placeholder
-- that a Secretary can recognise as one; it is never marked verified.
ALTER TABLE society_membership ADD COLUMN display_name VARCHAR(120);
-- The table owner runs this backfill. Forced RLS would hide every row from it, so it is lifted for this
-- transaction only; Flyway runs the migration in one transaction.
ALTER TABLE society_membership NO FORCE ROW LEVEL SECURITY;
UPDATE society_membership SET display_name = 'Name not given';
ALTER TABLE society_membership FORCE ROW LEVEL SECURITY;
ALTER TABLE society_membership ALTER COLUMN display_name SET NOT NULL;
-- A writer that predates SOC-16 (a pre-V26 instance during a rolling deploy or after an app-only
-- rollback) sends no name; its rows get the same placeholder instead of failing.
ALTER TABLE society_membership ALTER COLUMN display_name SET DEFAULT 'Name not given';
ALTER TABLE society_membership ADD CONSTRAINT society_membership_display_name_present
    CHECK (length(btrim(display_name)) BETWEEN 1 AND 120);

-- Optional email, AES-GCM encrypted by the application like the phone number. Never logged.
ALTER TABLE society_membership ADD COLUMN email_cipher BYTEA;

-- Set when a Secretary approves the request having seen the name, or confirms it later.
ALTER TABLE society_membership ADD COLUMN name_verified_at TIMESTAMPTZ;
ALTER TABLE society_membership ADD COLUMN name_verified_by_firebase_uid VARCHAR(128);
ALTER TABLE society_membership ADD CONSTRAINT society_membership_name_verification_complete
    CHECK ((name_verified_at IS NULL) = (name_verified_by_firebase_uid IS NULL));
