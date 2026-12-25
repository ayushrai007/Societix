-- SOC-114: reusable approval chains. A society keeps versioned approval policies per subject type
-- (for example PAYOUT). A policy version has ordered levels; a level applies to every amount, or only
-- to amounts above its threshold, and needs a number of approvals. An approval round pins the policy
-- version it was opened under, and a decision records which round version it was made against. The
-- maker of the subject can never decide on its round. Policy versions and levels are never updated:
-- a change is a new version.

CREATE TABLE approval_policy (
    tenant_id UUID NOT NULL REFERENCES society(id),
    id UUID NOT NULL,
    subject_type VARCHAR(40) NOT NULL CHECK (subject_type ~ '^[A-Z][A-Z0-9_]*$'),
    policy_version INTEGER NOT NULL CHECK (policy_version > 0),
    created_by UUID,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (tenant_id, id),
    UNIQUE (tenant_id, subject_type, policy_version)
);

CREATE TABLE approval_level (
    tenant_id UUID NOT NULL,
    policy_id UUID NOT NULL,
    level_no INTEGER NOT NULL CHECK (level_no BETWEEN 1 AND 10),
    -- NULL: the level applies to every amount; otherwise only to amounts strictly above it.
    threshold_minor BIGINT CHECK (threshold_minor IS NULL OR threshold_minor >= 0),
    required_approvals INTEGER NOT NULL CHECK (required_approvals BETWEEN 1 AND 20),
    PRIMARY KEY (tenant_id, policy_id, level_no),
    FOREIGN KEY (tenant_id, policy_id) REFERENCES approval_policy(tenant_id, id)
);

CREATE TABLE approval_round (
    tenant_id UUID NOT NULL REFERENCES society(id),
    id UUID NOT NULL,
    subject_type VARCHAR(40) NOT NULL,
    subject_id UUID NOT NULL,
    -- A digest of the subject's approvable fields; a changed subject opens a new round.
    subject_digest VARCHAR(128) NOT NULL,
    amount_minor BIGINT,
    maker_id UUID NOT NULL,
    policy_id UUID NOT NULL,
    status VARCHAR(20) NOT NULL CHECK (status IN ('PENDING', 'APPROVED', 'REJECTED', 'SUPERSEDED', 'CLOSED')),
    current_level INTEGER NOT NULL CHECK (current_level >= 1),
    final_level INTEGER NOT NULL CHECK (final_level >= 1),
    version BIGINT NOT NULL DEFAULT 1 CHECK (version >= 1),
    opened_at TIMESTAMPTZ NOT NULL,
    closed_at TIMESTAMPTZ,
    PRIMARY KEY (tenant_id, id),
    UNIQUE (tenant_id, id, maker_id),
    FOREIGN KEY (tenant_id, policy_id) REFERENCES approval_policy(tenant_id, id),
    CHECK (current_level <= final_level),
    CHECK ((status = 'PENDING') = (closed_at IS NULL))
);
-- At most one pending round per subject.
CREATE UNIQUE INDEX approval_round_one_pending ON approval_round (tenant_id, subject_type, subject_id)
    WHERE status = 'PENDING';
CREATE INDEX approval_round_inbox ON approval_round (tenant_id, opened_at, id) WHERE status = 'PENDING';

CREATE TABLE approval_decision (
    tenant_id UUID NOT NULL,
    id UUID NOT NULL,
    round_id UUID NOT NULL,
    round_maker_id UUID NOT NULL,
    level_no INTEGER NOT NULL CHECK (level_no >= 1),
    decider_id UUID NOT NULL,
    decision VARCHAR(10) NOT NULL CHECK (decision IN ('APPROVE', 'REJECT')),
    reason VARCHAR(500),
    round_version BIGINT NOT NULL,
    decided_at TIMESTAMPTZ NOT NULL,
    -- The Idempotency-Key the decision was made under, when the caller sent one, so that a retry of the
    -- same request finds this decision and replays it instead of deciding again.
    idempotency_key VARCHAR(200) CHECK (idempotency_key IS NULL OR length(btrim(idempotency_key)) > 0),
    PRIMARY KEY (tenant_id, id),
    -- One decision per person per round: a person counts once, whatever the level.
    UNIQUE (tenant_id, round_id, decider_id),
    FOREIGN KEY (tenant_id, round_id, round_maker_id) REFERENCES approval_round(tenant_id, id, maker_id),
    -- The maker can never decide on their own subject.
    CHECK (decider_id <> round_maker_id),
    CHECK (decision <> 'REJECT' OR (reason IS NOT NULL AND length(btrim(reason)) > 0))
);
CREATE INDEX approval_decision_by_key ON approval_decision (tenant_id, decider_id, idempotency_key)
    WHERE idempotency_key IS NOT NULL;

DO $$
DECLARE table_name TEXT;
BEGIN
    FOREACH table_name IN ARRAY ARRAY['approval_policy', 'approval_level', 'approval_round', 'approval_decision']
    LOOP
        EXECUTE format('ALTER TABLE %I ENABLE ROW LEVEL SECURITY', table_name);
        EXECUTE format('ALTER TABLE %I FORCE ROW LEVEL SECURITY', table_name);
        EXECUTE format($policy$CREATE POLICY tenant_isolation ON %I USING (
            tenant_id = CASE
                WHEN current_setting('app.tenant_id', true) ~* '^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$'
                THEN current_setting('app.tenant_id', true)::uuid ELSE NULL::uuid END
        ) WITH CHECK (
            tenant_id = CASE
                WHEN current_setting('app.tenant_id', true) ~* '^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$'
                THEN current_setting('app.tenant_id', true)::uuid ELSE NULL::uuid END
        )$policy$, table_name);
    END LOOP;
END $$;

GRANT SELECT, INSERT ON approval_policy, approval_level, approval_round, approval_decision TO "${app_runtime_role}";
-- Only a round's progress changes; who, what and which policy are fixed once it opens.
GRANT UPDATE (status, current_level, version, closed_at) ON approval_round TO "${app_runtime_role}";
