-- SOC-202 follow-up, decided by the product owner on 2026-12-26: accepting a mismatched verification run
-- needs the sign-offs a society configures, through the SOC-114 approval policies (subject type
-- IMPORT_VERIFICATION_ACCEPTANCE). Stacked on V58 (#94); merges after V64.
--
-- 1. An approval level may limit who approves at it to holders of one committee role or to one person.
--    With neither, any committee decider approves, as before, so existing policies are unchanged.
-- 2. A sign-off round keeps the requesting treasurer's reason until the round is approved, when the run
--    becomes ACCEPTED with it. The run itself stays MISMATCHED until then (V58's guard is unchanged).
-- 3. A run with a pending sign-off round cannot be accepted, whatever path tries.

ALTER TABLE approval_level
    ADD COLUMN approver_role VARCHAR(20)
        CHECK (approver_role IS NULL OR approver_role IN ('SECRETARY', 'TREASURER', 'COMMITTEE_MEMBER')),
    ADD COLUMN approver_user_id UUID REFERENCES identity_account(id),
    ADD CONSTRAINT approval_level_one_approver_limit CHECK (approver_role IS NULL OR approver_user_id IS NULL),
    ADD CONSTRAINT approval_level_named_person_once CHECK (approver_user_id IS NULL OR required_approvals = 1);

CREATE TABLE import_verification_acceptance_request (
    tenant_id UUID NOT NULL REFERENCES society(id),
    round_id UUID NOT NULL,
    run_id UUID NOT NULL,
    -- The round's maker: the treasurer who asked for the acceptance.
    requested_by UUID NOT NULL REFERENCES identity_account(id),
    reason TEXT NOT NULL CHECK (length(btrim(reason)) BETWEEN 1 AND 1000),
    requested_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (tenant_id, round_id),
    FOREIGN KEY (tenant_id, round_id, requested_by) REFERENCES approval_round(tenant_id, id, maker_id),
    FOREIGN KEY (tenant_id, run_id) REFERENCES import_verification_run(tenant_id, id)
);
CREATE INDEX ix_import_verification_acceptance_request_run
    ON import_verification_acceptance_request(tenant_id, run_id);

-- A request belongs to a sign-off round of its own run; it never changes and is never deleted.
CREATE FUNCTION guard_import_verification_acceptance_request() RETURNS trigger
LANGUAGE plpgsql SET search_path = public, pg_temp AS $$
BEGIN
    IF TG_OP <> 'INSERT' THEN
        RAISE EXCEPTION 'an acceptance request never changes and is never deleted' USING ERRCODE = '23514';
    END IF;
    IF NOT EXISTS (SELECT 1 FROM approval_round
                   WHERE tenant_id = NEW.tenant_id AND id = NEW.round_id
                     AND subject_type = 'IMPORT_VERIFICATION_ACCEPTANCE' AND subject_id = NEW.run_id) THEN
        RAISE EXCEPTION 'an acceptance request needs a sign-off round of its own run' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END $$;
CREATE TRIGGER import_verification_acceptance_request_guard
    BEFORE INSERT OR UPDATE OR DELETE ON import_verification_acceptance_request
    FOR EACH ROW EXECUTE FUNCTION guard_import_verification_acceptance_request();
CREATE TRIGGER import_verification_acceptance_request_no_truncate
    BEFORE TRUNCATE ON import_verification_acceptance_request
    FOR EACH STATEMENT EXECUTE FUNCTION reject_import_verification_truncate();

-- The run is accepted only once its sign-off round, if any, is approved: never while one is pending.
CREATE FUNCTION guard_import_verification_signoff() RETURNS trigger
LANGUAGE plpgsql SET search_path = public, pg_temp AS $$
BEGIN
    IF NEW.status = 'ACCEPTED' AND OLD.status <> 'ACCEPTED' AND EXISTS (
            SELECT 1 FROM approval_round
            WHERE tenant_id = NEW.tenant_id AND subject_type = 'IMPORT_VERIFICATION_ACCEPTANCE'
              AND subject_id = NEW.id AND status = 'PENDING') THEN
        RAISE EXCEPTION 'a verification run with a pending sign-off round cannot be accepted' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END $$;
CREATE TRIGGER import_verification_run_signoff_guard BEFORE UPDATE ON import_verification_run
    FOR EACH ROW EXECUTE FUNCTION guard_import_verification_signoff();

ALTER TABLE import_verification_acceptance_request ENABLE ROW LEVEL SECURITY;
ALTER TABLE import_verification_acceptance_request FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation ON import_verification_acceptance_request USING (
    tenant_id = CASE
        WHEN current_setting('app.tenant_id', true) ~* '^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$'
        THEN current_setting('app.tenant_id', true)::uuid ELSE NULL::uuid END
);

GRANT SELECT, INSERT ON import_verification_acceptance_request TO "${app_runtime_role}";
