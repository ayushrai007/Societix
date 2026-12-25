-- SOC-161: live quorum for general meetings, on the plan Kanha chose on 2026-12-25 (Shree's points).
-- The Secretary picks a voter pool for each meeting and a vote weighting for the society. The roll is
-- frozen from those when the notice is issued, and attendance counts against it live.

-- How the society counts votes: one per flat (cast by the flat's primary owner) or one per person.
CREATE TABLE governance_voting_policy (
    tenant_id      uuid PRIMARY KEY REFERENCES society (id),
    vote_weighting text NOT NULL CHECK (vote_weighting IN ('PER_FLAT', 'PER_RESIDENT')),
    version        bigint NOT NULL DEFAULT 1 CHECK (version >= 1),
    updated_by     uuid NOT NULL,
    updated_at     timestamptz NOT NULL DEFAULT now()
);

-- Who may vote at one meeting, and an optional quorum set by the Secretary in place of the default.
-- Changeable until the notice is issued; the frozen roll keeps its own copy.
CREATE TABLE governance_meeting_voting (
    tenant_id       uuid NOT NULL REFERENCES society (id),
    meeting_id      uuid NOT NULL,
    voter_pool      text NOT NULL CHECK (voter_pool IN ('ALL_OWNERS', 'ALL_RESIDENTS', 'COMMITTEE_MEMBERS')),
    quorum_required integer CHECK (quorum_required BETWEEN 1 AND 100000),
    version         bigint NOT NULL DEFAULT 1 CHECK (version >= 1),
    updated_by      uuid NOT NULL,
    updated_at      timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (tenant_id, meeting_id),
    FOREIGN KEY (tenant_id, meeting_id) REFERENCES governance_meeting (tenant_id, id)
);

-- The voter roll, frozen in the same transaction as the meeting's notice. Append-only evidence.
-- frozen_after_notice: a meeting noticed before V48 has no roll until the Secretary freezes one
-- explicitly; that roll's record date is the day it was frozen, and this flag says so.
CREATE TABLE governance_voter_roll (
    tenant_id       uuid NOT NULL REFERENCES society (id),
    meeting_id      uuid NOT NULL,
    record_date     date NOT NULL,
    voter_pool      text NOT NULL CHECK (voter_pool IN ('ALL_OWNERS', 'ALL_RESIDENTS', 'COMMITTEE_MEMBERS')),
    vote_weighting  text NOT NULL CHECK (vote_weighting IN ('PER_FLAT', 'PER_RESIDENT')),
    total_weight    integer NOT NULL CHECK (total_weight >= 0),
    quorum_required integer NOT NULL CHECK (quorum_required >= 0),
    quorum_rule     text NOT NULL CHECK (quorum_rule IN ('MAHARASHTRA_DEFAULT', 'SET_BY_SECRETARY')),
    frozen_at       timestamptz NOT NULL,
    frozen_by       uuid NOT NULL,
    frozen_after_notice boolean NOT NULL DEFAULT false,
    PRIMARY KEY (tenant_id, meeting_id),
    FOREIGN KEY (tenant_id, meeting_id) REFERENCES governance_meeting (tenant_id, id)
);

-- One line per voter. With PER_FLAT a line is a flat and the member who casts its vote; with
-- PER_RESIDENT, and for the committee pool, a line is a person and unit_id is null.
CREATE TABLE governance_voter_roll_entry (
    id            uuid PRIMARY KEY,
    tenant_id     uuid NOT NULL REFERENCES society (id),
    meeting_id    uuid NOT NULL,
    membership_id uuid NOT NULL,
    unit_id       uuid,
    weight        integer NOT NULL CHECK (weight >= 1),
    FOREIGN KEY (tenant_id, meeting_id) REFERENCES governance_voter_roll (tenant_id, meeting_id),
    FOREIGN KEY (tenant_id, membership_id) REFERENCES society_membership (tenant_id, id),
    FOREIGN KEY (tenant_id, unit_id) REFERENCES society_unit (tenant_id, id)
);
CREATE UNIQUE INDEX governance_voter_roll_entry_one_line
    ON governance_voter_roll_entry (tenant_id, meeting_id, membership_id, COALESCE(unit_id, '00000000-0000-0000-0000-000000000000'::uuid));
CREATE INDEX governance_voter_roll_entry_by_member ON governance_voter_roll_entry (tenant_id, meeting_id, membership_id);

-- Who is present. A check-out closes the row; checking in again adds a new one, so the history stays.
CREATE TABLE governance_meeting_attendance (
    id             uuid PRIMARY KEY,
    tenant_id      uuid NOT NULL REFERENCES society (id),
    meeting_id     uuid NOT NULL,
    membership_id  uuid NOT NULL,
    checked_in_at  timestamptz NOT NULL,
    checked_in_by  uuid NOT NULL,
    checked_out_at timestamptz,
    checked_out_by uuid,
    FOREIGN KEY (tenant_id, meeting_id) REFERENCES governance_voter_roll (tenant_id, meeting_id),
    FOREIGN KEY (tenant_id, membership_id) REFERENCES society_membership (tenant_id, id),
    CHECK ((checked_out_at IS NULL) = (checked_out_by IS NULL)),
    CHECK (checked_out_at IS NULL OR checked_out_at >= checked_in_at)
);
CREATE UNIQUE INDEX governance_meeting_attendance_one_open
    ON governance_meeting_attendance (tenant_id, meeting_id, membership_id) WHERE checked_out_at IS NULL;

DO $$
DECLARE table_name TEXT;
BEGIN
    FOREACH table_name IN ARRAY ARRAY[
            'governance_voting_policy',
            'governance_meeting_voting',
            'governance_voter_roll',
            'governance_voter_roll_entry',
            'governance_meeting_attendance'] LOOP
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

-- A frozen roll and its lines are evidence: append-only for everyone.
CREATE FUNCTION reject_voter_roll_mutation() RETURNS trigger
LANGUAGE plpgsql AS $$
BEGIN
    RAISE EXCEPTION 'a frozen voter roll is append-only' USING ERRCODE = '23514';
END $$;
CREATE TRIGGER governance_voter_roll_immutable
    BEFORE UPDATE OR DELETE ON governance_voter_roll
    FOR EACH ROW EXECUTE FUNCTION reject_voter_roll_mutation();
CREATE TRIGGER governance_voter_roll_entry_immutable
    BEFORE UPDATE OR DELETE ON governance_voter_roll_entry
    FOR EACH ROW EXECUTE FUNCTION reject_voter_roll_mutation();

GRANT SELECT, INSERT, UPDATE ON TABLE governance_voting_policy TO "${app_runtime_role}";
GRANT SELECT, INSERT, UPDATE ON TABLE governance_meeting_voting TO "${app_runtime_role}";
GRANT SELECT, INSERT ON TABLE governance_voter_roll TO "${app_runtime_role}";
GRANT SELECT, INSERT ON TABLE governance_voter_roll_entry TO "${app_runtime_role}";
GRANT SELECT, INSERT ON TABLE governance_meeting_attendance TO "${app_runtime_role}";
GRANT UPDATE (checked_out_at, checked_out_by) ON TABLE governance_meeting_attendance TO "${app_runtime_role}";

-- A committee election is a binding meeting type of its own, next to the AGM and the EGM.
ALTER TABLE governance_meeting DROP CONSTRAINT governance_meeting_type_check;
ALTER TABLE governance_meeting ADD CONSTRAINT governance_meeting_type_check
    CHECK (meeting_type IN ('AGM', 'EGM', 'COMMITTEE_ELECTION'));
