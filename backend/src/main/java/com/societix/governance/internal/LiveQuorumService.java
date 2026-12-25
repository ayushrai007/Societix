package com.societix.governance.internal;

import com.societix.governance.data.LiveQuorumRepository;
import com.societix.governance.data.MeetingNoticeRepository;
import com.societix.governance.data.MeetingRepository;
import com.societix.governance.domain.GovernanceException;
import com.societix.governance.domain.Meeting;
import com.societix.governance.domain.MeetingNotFoundException;
import com.societix.governance.domain.MeetingNotice;
import com.societix.governance.domain.MeetingVoting;
import com.societix.governance.domain.QuorumRule;
import com.societix.governance.domain.QuorumWarning;
import com.societix.governance.domain.VoteWeighting;
import com.societix.governance.domain.VoterPool;
import com.societix.governance.domain.VoterRoll;
import com.societix.governance.domain.VoterRollEntry;
import com.societix.governance.domain.VotingPolicy;
import com.societix.platform.identity.domain.TenantSql;
import com.societix.platform.paging.CursorPage;
import com.societix.platform.paging.Cursors;
import com.societix.platform.web.StaleVersionException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * SOC-161 live quorum, on the plan Kanha chose on 2026-12-25 from Shree's points. The Secretary sets
 * the society's vote weighting and each meeting's voter pool. Issuing the meeting's notice freezes the
 * voter roll from them on the record date (the notice's date), and the committee records attendance
 * against that roll, so the quorum count is live.
 *
 * <p>A meeting whose notice was issued before SOC-161 (V48) has no roll and no voting set-up. Its set-up
 * is the default and cannot be edited, because the notice is out; its roll is frozen from that default
 * the first time its set-up, live quorum or roll is read or attendance is marked, with the notice's date
 * as the record date.
 */
@Service
public class LiveQuorumService {

    private static final Logger logger = LoggerFactory.getLogger(LiveQuorumService.class);
    // Ownership dates are Asia/Kolkata calendar dates (SOC-17); the record date follows them.
    private static final ZoneId SOCIETY_ZONE = ZoneId.of("Asia/Kolkata");

    private final TenantSql tenantSql;
    private final MeetingRepository meetings;
    private final LiveQuorumRepository quorum;
    private final MeetingNoticeRepository notices;

    public LiveQuorumService(
            TenantSql tenantSql, MeetingRepository meetings, LiveQuorumRepository quorum, MeetingNoticeRepository notices) {
        this.tenantSql = tenantSql;
        this.meetings = meetings;
        this.quorum = quorum;
        this.notices = notices;
    }

    /** A meeting's voting set-up, the roll once frozen, and the warnings for its pool. */
    public record Setup(Meeting meeting, MeetingVoting voting, Optional<VoterRoll> roll, List<QuorumWarning> warnings) {}

    /** The live count against a frozen roll. */
    public record Quorum(VoterRoll roll, int presentWeight, int presentMembers, boolean met, List<QuorumWarning> warnings) {}

    @Transactional(readOnly = true)
    public VotingPolicy policy(UUID tenantId) {
        tenantSql.setTenant(tenantId);
        return quorum.policy(tenantId, false).orElse(VotingPolicy.DEFAULT);
    }

    /** Sets the society's vote weighting. Rolls already frozen keep the weighting they were frozen with. */
    @Transactional
    public VotingPolicy setPolicy(UUID tenantId, UUID actorId, VoteWeighting weighting, long expectedVersion) {
        tenantSql.setTenant(tenantId);
        // Taken before the read: two first writes would otherwise both read version 0.
        quorum.lockVotingPolicy(tenantId);
        Optional<VotingPolicy> current = quorum.policy(tenantId, true);
        long version = current.map(VotingPolicy::version).orElse(0L);
        if (version != expectedVersion) {
            throw new StaleVersionException("voting policy", version);
        }
        if (current.isEmpty()) {
            quorum.insertPolicy(tenantId, weighting, actorId);
        } else if (current.get().voteWeighting() != weighting) {
            quorum.updatePolicy(tenantId, weighting, actorId);
        }
        return quorum.policy(tenantId, false).orElseThrow();
    }

    /** Not read-only: a meeting noticed before V48 has its roll frozen on the first read. */
    @Transactional
    public Setup setup(UUID tenantId, UUID meetingId) {
        tenantSql.setTenant(tenantId);
        Meeting meeting = meeting(tenantId, meetingId);
        Optional<VoterRoll> roll = rollOrFreeze(tenantId, meeting);
        MeetingVoting voting = quorum.meetingVoting(tenantId, meetingId, false).orElse(MeetingVoting.DEFAULT);
        VoterPool pool = roll.map(VoterRoll::voterPool).orElse(voting.voterPool());
        return new Setup(meeting, voting, roll, QuorumWarning.forPool(meeting.type(), pool));
    }

    /**
     * Sets the meeting's voter pool and, optionally, its quorum in place of the default. Refused once the
     * notice is issued, because the roll is frozen then. A pool wider or narrower than the members is
     * allowed; the answer carries a warning for the Secretary.
     */
    @Transactional
    public Setup setVoting(
            UUID tenantId, UUID actorId, UUID meetingId, VoterPool pool, Integer quorumRequired, long expectedVersion) {
        tenantSql.setTenant(tenantId);
        Meeting meeting = meeting(tenantId, meetingId);
        // Taken before anything is read, and also by the notice before it freezes the roll.
        quorum.lockMeetingVoting(tenantId, meetingId);
        Optional<MeetingVoting> current = quorum.meetingVoting(tenantId, meetingId, true);
        long version = current.map(MeetingVoting::version).orElse(0L);
        if (version != expectedVersion) {
            throw new StaleVersionException("meeting's voting set-up", version);
        }
        // The notice itself, not the roll: a meeting noticed before V48 has a notice and no roll.
        if (quorum.roll(tenantId, meetingId).isPresent() || notices.findByMeeting(tenantId, meetingId).isPresent()) {
            throw GovernanceException.conflict("The notice is issued and the voter roll is frozen; the voting set-up cannot change");
        }
        if (current.isEmpty()) {
            quorum.insertMeetingVoting(tenantId, meetingId, pool, quorumRequired, actorId);
        } else if (current.get().voterPool() != pool || !java.util.Objects.equals(current.get().quorumRequired(), quorumRequired)) {
            quorum.updateMeetingVoting(tenantId, meetingId, pool, quorumRequired, actorId);
        }
        return new Setup(
                meeting,
                quorum.meetingVoting(tenantId, meetingId, false).orElseThrow(),
                Optional.empty(),
                QuorumWarning.forPool(meeting.type(), pool));
    }

    /**
     * Freezes the meeting's voter roll, in the caller's transaction (the one that issues the notice). The
     * record date is the notice's date. A meeting's roll is frozen once.
     */
    VoterRoll freeze(UUID tenantId, Meeting meeting, UUID actorId, Instant issuedAt) {
        return freeze(tenantId, meeting, actorId, issuedAt, issuedAt);
    }

    /**
     * Freezes the roll on the record date of {@code issuedAt}, recording it as frozen at {@code frozenAt}:
     * the issue time for a notice issued now, the time of the first read for one issued before V48.
     */
    private VoterRoll freeze(UUID tenantId, Meeting meeting, UUID actorId, Instant issuedAt, Instant frozenAt) {
        // An edit of the set-up in progress commits first and is read below, or waits and is then refused.
        quorum.lockMeetingVoting(tenantId, meeting.id());
        Optional<VoterRoll> existing = quorum.roll(tenantId, meeting.id());
        if (existing.isPresent()) {
            return existing.get();
        }
        MeetingVoting voting = quorum.meetingVoting(tenantId, meeting.id(), false).orElse(MeetingVoting.DEFAULT);
        VoteWeighting weighting = quorum.policy(tenantId, false).orElse(VotingPolicy.DEFAULT).voteWeighting();
        LocalDate recordDate = issuedAt.atZone(SOCIETY_ZONE).toLocalDate();
        List<LiveQuorumRepository.Voter> voters = quorum.voters(tenantId, recordDate, voting.voterPool(), weighting);
        int total = voters.size();
        boolean setBySecretary = voting.quorumRequired() != null;
        VoterRoll roll = new VoterRoll(
                meeting.id(),
                recordDate,
                voting.voterPool(),
                weighting,
                total,
                setBySecretary ? voting.quorumRequired() : QuorumRule.maharashtraDefault(total),
                setBySecretary ? QuorumRule.SET_BY_SECRETARY : QuorumRule.MAHARASHTRA_DEFAULT,
                frozenAt,
                actorId);
        quorum.insertRoll(tenantId, roll, voters);
        logger.atInfo()
                .addKeyValue("meetingId", meeting.id())
                .addKeyValue("voterPool", voting.voterPool().name())
                .addKeyValue("voteWeighting", weighting.name())
                .addKeyValue("totalWeight", total)
                .log("Voter roll frozen");
        return roll;
    }

    /**
     * The live quorum count. A frozen roll never changes, and the present weight and members are read in
     * one statement, so they agree with the roll without a repeatable-read snapshot. Read committed, so a
     * roll frozen for a pre-V48 notice by a concurrent request is seen once its advisory lock is taken.
     */
    @Transactional
    public Quorum quorum(UUID tenantId, UUID meetingId) {
        tenantSql.setTenant(tenantId);
        Meeting meeting = meeting(tenantId, meetingId);
        return count(tenantId, meeting, requireRoll(tenantId, meeting));
    }

    /** Records a member on the roll as present. Checking in someone already present changes nothing. */
    @Transactional
    public Quorum checkIn(UUID tenantId, UUID actorId, UUID meetingId, UUID membershipId) {
        tenantSql.setTenant(tenantId);
        Meeting meeting = meeting(tenantId, meetingId);
        VoterRoll roll = requireRoll(tenantId, meeting);
        if (quorum.rollWeightOf(tenantId, meetingId, membershipId) == 0) {
            throw GovernanceException.conflict("The member is not on this meeting's voter roll");
        }
        quorum.checkIn(tenantId, meetingId, membershipId, actorId, now());
        return count(tenantId, meeting, roll);
    }

    /** Records that a present member left. Checking out someone not present changes nothing. */
    @Transactional
    public Quorum checkOut(UUID tenantId, UUID actorId, UUID meetingId, UUID membershipId) {
        tenantSql.setTenant(tenantId);
        Meeting meeting = meeting(tenantId, meetingId);
        VoterRoll roll = requireRoll(tenantId, meeting);
        quorum.checkOut(tenantId, meetingId, membershipId, actorId, now());
        return count(tenantId, meeting, roll);
    }

    /** A page of the frozen roll, with who is present now. */
    @Transactional
    public CursorPage<VoterRollEntry> roll(UUID tenantId, UUID meetingId, String cursor, int limit) {
        tenantSql.setTenant(tenantId);
        requireRoll(tenantId, meeting(tenantId, meetingId));
        UUID afterMembership = null;
        UUID afterId = null;
        if (cursor != null) {
            int separator = cursor.indexOf('|');
            if (separator < 0) {
                throw Cursors.invalidCursor();
            }
            try {
                afterMembership = UUID.fromString(cursor.substring(0, separator));
                afterId = UUID.fromString(cursor.substring(separator + 1));
            } catch (IllegalArgumentException exception) {
                throw Cursors.invalidCursor();
            }
        }
        List<VoterRollEntry> rows = quorum.entries(tenantId, meetingId, afterMembership, afterId, limit + 1);
        return CursorPage.of(rows, limit, entry -> entry.membershipId() + "|" + entry.id());
    }

    private Quorum count(UUID tenantId, Meeting meeting, VoterRoll roll) {
        int[] present = quorum.present(tenantId, meeting.id());
        boolean met = roll.totalWeight() > 0 && present[0] >= roll.quorumRequired();
        return new Quorum(roll, present[0], present[1], met, QuorumWarning.forPool(meeting.type(), roll.voterPool()));
    }

    private VoterRoll requireRoll(UUID tenantId, Meeting meeting) {
        return rollOrFreeze(tenantId, meeting).orElseThrow(() -> GovernanceException.conflict(
                "The voter roll is frozen when the meeting's notice is issued; the notice is not issued yet"));
    }

    /**
     * The meeting's roll; for a meeting whose notice was issued before V48, frozen now from the default
     * set-up on the notice's date, under the same advisory lock as a notice issued now, by the notice's
     * issuer. Empty while the notice is not issued.
     */
    private Optional<VoterRoll> rollOrFreeze(UUID tenantId, Meeting meeting) {
        Optional<VoterRoll> roll = quorum.roll(tenantId, meeting.id());
        if (roll.isPresent()) {
            return roll;
        }
        Optional<MeetingNotice> notice = notices.findByMeeting(tenantId, meeting.id());
        return notice.map(issued -> freeze(tenantId, meeting, issued.issuedBy(), issued.issuedAt(), now()));
    }

    private Meeting meeting(UUID tenantId, UUID meetingId) {
        return meetings.findById(tenantId, meetingId)
                .orElseThrow(() -> new MeetingNotFoundException("The meeting was not found"));
    }

    private static Instant now() {
        return Instant.now().truncatedTo(ChronoUnit.MICROS);
    }
}
