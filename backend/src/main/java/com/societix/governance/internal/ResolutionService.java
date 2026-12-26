package com.societix.governance.internal;

import com.societix.governance.data.LiveQuorumRepository;
import com.societix.governance.data.MeetingRepository;
import com.societix.governance.data.ResolutionRepository;
import com.societix.governance.domain.BallotCrypto;
import com.societix.governance.domain.BallotRejection;
import com.societix.governance.domain.PassRule;
import com.societix.governance.domain.Resolution;
import com.societix.governance.domain.ResolutionSpending;
import com.societix.governance.domain.VoteException;
import com.societix.governance.domain.VoterRoll;
import com.societix.platform.audit.AuditLog;
import com.societix.platform.identity.access.MembershipAccess;
import com.societix.platform.identity.domain.TenantSql;
import com.societix.platform.outbox.OutboxEvent;
import com.societix.platform.outbox.OutboxWriter;
import com.societix.platform.paging.CursorPage;
import com.societix.platform.paging.Cursors;
import com.societix.treasury.funds.FundBalances;
import com.societix.treasury.funds.UnknownFundException;
import java.security.MessageDigest;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.TreeMap;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * Secret, verifiable e-voting on resolutions (SOC-162).
 *
 * <p>Eligibility comes only from the meeting's frozen voter roll (SOC-161): the caller's approved
 * membership must hold a line of it, and each line votes once per resolution. Roles are never read.
 *
 * <p>A cast writes two rows that share nothing: a participation (who voted: the roll line, the member,
 * the unit, the weight, the time) and a ballot (what was voted: the choice, the weight and the voter's
 * commitment). Nothing returned, logged, audited or kept for idempotency carries the choice next to the
 * voter. The close computes the tally from the ballots, has the database check it, and pins its digest,
 * which covers the Merkle root of every ballot, into the audit chain.
 *
 * <p>A capex resolution (SOC-163) also names the funds it spends from. Their balances come from the treasury
 * ledger through {@link FundBalances}: checked and frozen when it is put (one that a fund does not cover is
 * refused), and read live whenever its funds are viewed.
 */
@Service
public class ResolutionService {

    private static final Logger logger = LoggerFactory.getLogger(ResolutionService.class);
    static final String RESOURCE_TYPE = "governance_resolution";

    private final TenantSql tenantSql;
    private final MeetingRepository meetings;
    private final LiveQuorumRepository quorum;
    private final ResolutionRepository resolutions;
    private final MembershipAccess memberships;
    private final AuditLog auditLog;
    private final FundBalances funds;
    private final OutboxWriter outbox;
    private final JsonMapper jsonMapper;

    public ResolutionService(TenantSql tenantSql, MeetingRepository meetings, LiveQuorumRepository quorum,
                             ResolutionRepository resolutions, MembershipAccess memberships, AuditLog auditLog,
                             FundBalances funds, OutboxWriter outbox, JsonMapper jsonMapper) {
        this.tenantSql = tenantSql;
        this.meetings = meetings;
        this.quorum = quorum;
        this.resolutions = resolutions;
        this.memberships = memberships;
        this.auditLog = auditLog;
        this.funds = funds;
        this.outbox = outbox;
        this.jsonMapper = jsonMapper;
    }

    /**
     * What the Secretary puts. {@code passRule} is required: every resolution is binding (decided 2026-12-26);
     * a null one is refused. {@code spending} is null unless the resolution proposes spending from funds
     * (SOC-163): then each fund by its account code and the amount from it.
     */
    public record Details(String title, String body, List<String> options, Instant opensAt, Instant closesAt,
                          PassRule passRule, List<ResolutionSpending.Request> spending) {}

    /**
     * A capex resolution's funds (SOC-163): the lines frozen when it was put, each fund's live balance read
     * from the treasury ledger now, and where the frozen lines sit in the audit chain.
     */
    public record Funds(Resolution resolution, ResolutionSpending spending, FundBalances.Snapshot live,
                        Long auditChainPosition) {

        public boolean inAuditChain() {
            return auditChainPosition != null;
        }
    }

    /** What the voter is told after a cast: which line voted, never how. */
    public record Cast(UUID resolutionId, UUID unitId, String unitLabel, int weight, Instant castAt) {}

    /**
     * A tally with its live re-check against the ballot box and the audit chain. {@code outcomeMatches}: the
     * frozen pass rule and quorum, applied again to the totals the ballots give, give the stored outcome.
     */
    public record Tally(Resolution resolution, ResolutionRepository.Tally stored, Long auditChainPosition,
                        boolean ballotsMatchCommitments, boolean totalsMatch, boolean merkleRootMatches,
                        boolean digestMatches, boolean outcomeMatches) {

        public boolean verified() {
            return ballotsMatchCommitments && totalsMatch && merkleRootMatches && digestMatches && outcomeMatches
                    && auditChainPosition != null;
        }
    }

    /** One ballot found by its commitment, with its inclusion proof once the resolution is tallied. */
    public record Receipt(Resolution resolution, byte[] commitment, int option, int weight, byte[] leaf,
                          List<BallotCrypto.ProofStep> proof, byte[] merkleRoot) {}

    @Transactional
    public Resolution create(UUID tenantId, UUID actorId, UUID meetingId, String idempotencyKey, Details details) {
        tenantSql.setTenant(tenantId);
        meetings.findById(tenantId, meetingId).orElseThrow(VoteException::meetingNotFound);
        if (details.passRule() == null) {
            throw VoteException.invalid("Every resolution is binding, so it needs a passRule: SIMPLE_MAJORITY or"
                    + " SPECIAL_MAJORITY");
        }
        Map<String, Long> spending = spending(details.spending());
        String key = idempotencyKey.trim();
        Optional<Resolution> existing = resolutions.findByIdempotencyKey(tenantId, key);
        if (existing.isPresent()) {
            return matching(existing.get(), actorId, meetingId, details);
        }
        VoterRoll roll = quorum.roll(tenantId, meetingId).orElseThrow(() -> VoteException.invalidTransition(
                "A resolution can be put to the vote only once the meeting's voter roll is frozen, which happens"
                        + " when its notice is issued"));
        List<String> options = details.options().stream().map(String::trim).toList();
        if (options.size() < 2 || options.size() > 10
                || options.stream().anyMatch(option -> option.isEmpty() || option.length() > 100)
                || new HashSet<>(options.stream().map(String::toLowerCase).toList()).size() != options.size()) {
            throw VoteException.invalid("A resolution needs 2 to 10 distinct options of 1 to 100 characters");
        }
        if (!PassRule.fits(options.size())) {
            throw VoteException.invalid("Every resolution has a pass rule, so it is a motion: its options are, in"
                    + " order, for, against and optionally abstain");
        }
        Instant now = now();
        Instant opensAt = details.opensAt() == null ? now : details.opensAt().truncatedTo(ChronoUnit.MICROS);
        Instant closesAt = details.closesAt().truncatedTo(ChronoUnit.MICROS);
        if (!closesAt.isAfter(opensAt) || !closesAt.isAfter(now)) {
            throw VoteException.invalid("closesAt must be after opensAt and in the future");
        }
        Map<String, FundBalances.Fund> fundsByCode = spending == null ? Map.of() : coveredFunds(tenantId, spending);
        Long spendMinor = spending == null ? null : spending.values().stream().reduce(0L, Math::addExact);
        Resolution resolution = new Resolution(UUID.randomUUID(), tenantId, meetingId, details.title().trim(),
                details.body() == null ? "" : details.body().trim(), options, opensAt, closesAt, Resolution.Status.OPEN,
                actorId, now, key, null, null, 0, details.passRule(), roll.quorumRequired(), spendMinor);
        if (!resolutions.insert(resolution)) {
            return matching(resolutions.findByIdempotencyKey(tenantId, key).orElseThrow(VoteException::idempotencyConflict),
                    actorId, meetingId, details);
        }
        auditLog.append(tenantId, AuditLog.Action.RESOLUTION_OPENED, resolution.id(), RESOURCE_TYPE, resolution.id());
        if (spending != null) {
            freezeSpending(tenantId, resolution, spending, fundsByCode);
        }
        return resolution;
    }

    /** A capex resolution's frozen lines; empty for one that spends nothing. Any member may read them. */
    @Transactional(readOnly = true)
    public List<ResolutionSpending.Line> spendingLines(UUID tenantId, Resolution resolution) {
        tenantSql.setTenant(tenantId);
        return resolution.spendMinor() == null ? List.of() : resolutions.spending(tenantId, resolution.id());
    }

    /**
     * A capex resolution's opening and live fund balances, for the voters on the meeting's frozen roll and the
     * committee and auditors ({@code committeeOrAuditor}); anyone else is refused. The live balances are read
     * from the treasury ledger in this transaction, so they are as of now.
     */
    @Transactional(readOnly = true)
    public Funds funds(UUID tenantId, UUID identityId, boolean committeeOrAuditor, UUID resolutionId) {
        tenantSql.setTenant(tenantId);
        Resolution resolution = resolution(tenantId, resolutionId);
        if (!committeeOrAuditor) {
            UUID membership = memberships.approvedMembershipOf(tenantId, identityId)
                    .orElseThrow(VoteException::fundsForbidden);
            if (resolutions.rollLines(tenantId, resolution.meetingId(), membership).isEmpty()) {
                throw VoteException.fundsForbidden();
            }
        }
        if (resolution.spendMinor() == null) {
            throw VoteException.noSpending();
        }
        ResolutionSpending spending = new ResolutionSpending(resolution.spendMinor(),
                resolutions.spending(tenantId, resolutionId));
        FundBalances.Snapshot live = funds.balances(tenantId,
                spending.lines().stream().map(ResolutionSpending.Line::ledgerAccountId).toList());
        Long position = resolutions.spendingAuditPosition(tenantId, resolutionId, spending.auditOperationId(resolutionId))
                .orElse(null);
        return new Funds(resolution, spending, live, position);
    }

    /** The requested lines by account code, checked; null when the resolution spends nothing. */
    private static Map<String, Long> spending(List<ResolutionSpending.Request> requests) {
        if (requests == null) {
            return null;
        }
        if (requests.isEmpty() || requests.size() > ResolutionSpending.MAX_FUNDS) {
            throw VoteException.invalid("A resolution that spends names 1 to " + ResolutionSpending.MAX_FUNDS
                    + " funds");
        }
        Map<String, Long> lines = new TreeMap<>();
        long total = 0;
        for (ResolutionSpending.Request request : requests) {
            String code = request == null || request.accountCode() == null ? "" : request.accountCode().trim();
            if (code.isEmpty() || request.amountMinor() <= 0) {
                throw VoteException.invalid("Each fund is named by its account code, with an amount above zero");
            }
            if (lines.put(code, request.amountMinor()) != null) {
                throw VoteException.invalid("Each fund is named once: " + code);
            }
            try {
                total = Math.addExact(total, request.amountMinor());
            } catch (ArithmeticException tooLarge) {
                throw VoteException.invalid("The amounts to spend add up to more than can be recorded");
            }
        }
        return lines;
    }

    /**
     * Each requested fund from the treasury ledger now, refused when it is not an active fund account or its
     * balance does not cover the amount. The database checks the balance again when it freezes the line.
     */
    private Map<String, FundBalances.Fund> coveredFunds(UUID tenantId, Map<String, Long> spending) {
        FundBalances.Snapshot snapshot;
        try {
            snapshot = funds.activeFunds(tenantId, spending.keySet());
        } catch (UnknownFundException unknown) {
            throw VoteException.invalid("A resolution spends only from the society's active fund accounts; not a"
                    + " fund: " + String.join(", ", unknown.accountCodes()));
        }
        Map<String, FundBalances.Fund> byCode = new TreeMap<>();
        for (FundBalances.Fund fund : snapshot.funds()) {
            byCode.put(fund.accountCode(), fund);
            long amount = spending.get(fund.accountCode());
            if (amount > fund.balanceMinor()) {
                throw VoteException.insufficientFunds(fund.accountCode(), amount, fund.balanceMinor());
            }
        }
        return byCode;
    }

    /**
     * Writes the lines, which the database freezes with the balances it reads from the ledger in that
     * statement; pins them in the audit chain and records the proposal on the outbox.
     */
    private void freezeSpending(UUID tenantId, Resolution resolution, Map<String, Long> spending,
                                Map<String, FundBalances.Fund> fundsByCode) {
        List<String> codes = List.copyOf(spending.keySet());
        List<ResolutionSpending.Line> lines;
        try {
            lines = resolutions.insertSpending(tenantId, resolution.id(),
                    codes.stream().map(code -> fundsByCode.get(code).accountId()).toList(),
                    codes.stream().map(spending::get).toList());
        } catch (DataAccessException refused) {
            if (String.valueOf(refused.getMostSpecificCause().getMessage()).contains("exceeds the fund")) {
                throw VoteException.fundsChanged();
            }
            throw refused;
        }
        ResolutionSpending frozen = new ResolutionSpending(resolution.spendMinor(), lines);
        auditLog.append(tenantId, AuditLog.Action.RESOLUTION_SPENDING_FROZEN, frozen.auditOperationId(resolution.id()),
                RESOURCE_TYPE, resolution.id());
        ObjectNode payload = jsonMapper.createObjectNode()
                .put("resolutionId", resolution.id().toString())
                .put("meetingId", resolution.meetingId().toString())
                .put("totalMinor", frozen.totalMinor());
        ArrayNode fundLines = payload.putArray("funds");
        for (ResolutionSpending.Line line : frozen.lines()) {
            fundLines.addObject()
                    .put("accountCode", line.accountCode())
                    .put("amountMinor", line.amountMinor())
                    .put("balanceAtOpeningMinor", line.balanceAtOpeningMinor())
                    .put("balanceAsOf", line.balanceAsOf().toString());
        }
        outbox.append(new OutboxEvent(tenantId, GovernanceEventTypes.SPENDING_PROPOSED, payload));
    }

    @Transactional(readOnly = true)
    public Resolution get(UUID tenantId, UUID resolutionId) {
        tenantSql.setTenant(tenantId);
        return resolution(tenantId, resolutionId);
    }

    @Transactional(readOnly = true)
    public CursorPage<Resolution> byMeeting(UUID tenantId, UUID meetingId, String cursor, int limit) {
        tenantSql.setTenant(tenantId);
        meetings.findById(tenantId, meetingId).orElseThrow(VoteException::meetingNotFound);
        Key after = Key.parse(cursor);
        return CursorPage.of(resolutions.byMeeting(tenantId, meetingId, after.at(), after.id(), limit + 1), limit,
                resolution -> Key.of(resolution.createdAt(), resolution.id()));
    }

    /**
     * Casts the caller's vote for one line of the frozen roll. {@code unitId} names the flat when the
     * caller votes for more than one. The commitment must open to the option with the nonce; the nonce is
     * stored only in the ballot box, which names no voter. A refusal for eligibility, a second vote or the
     * window is thrown as a {@link VoteException} carrying what to log; this transaction rolls back and the
     * caller logs it in a new one.
     *
     * <p>The membership is checked again under a share lock just before the participation is written, so a
     * suspension either commits first and the cast is refused as {@code NOT_A_MEMBER}, or waits until this
     * cast commits. The database checks the window again on its own clock when the participation and the
     * ballot are written; a window that ends after the check here is refused the same way, as
     * {@code VOTING_NOT_OPEN}.
     */
    @Transactional
    public Cast cast(UUID tenantId, UUID identityId, UUID resolutionId, UUID unitId, int option, byte[] nonce,
                     byte[] commitment) {
        tenantSql.setTenant(tenantId);
        resolution(tenantId, resolutionId);
        // Taken before anything is read: a second cast for the same line waits and then sees the first.
        resolutions.lock(tenantId, resolutionId);
        Resolution resolution = resolution(tenantId, resolutionId);
        if (option < 0 || option >= resolution.options().size()) {
            throw VoteException.invalid("option must name one of the resolution's options, counting from 0");
        }
        if (nonce == null || nonce.length != BallotCrypto.NONCE_BYTES || commitment == null
                || commitment.length != BallotCrypto.HASH_BYTES) {
            throw VoteException.invalid("nonce and commitment must each be 32 bytes, hex encoded");
        }
        if (!BallotCrypto.opens(commitment, resolutionId, option, nonce)) {
            throw VoteException.invalid("The commitment does not match the option and nonce");
        }
        // Unlocked, so it only names who tried; eligibility is decided under the lock below.
        UUID seen = memberships.approvedMembershipOf(tenantId, identityId).orElse(null);
        if (!resolution.acceptsBallotsAt(now())) {
            throw reject(resolutionId, seen, unitId, BallotRejection.Reason.VOTING_NOT_OPEN);
        }
        // Held until this transaction ends: a suspension in flight commits first and is seen here, and one
        // that starts later waits for this cast, so no ballot is admitted for a membership no longer approved.
        UUID membership = memberships.lockApprovedMembershipOf(tenantId, identityId).orElse(null);
        if (membership == null) {
            throw reject(resolutionId, seen, unitId, BallotRejection.Reason.NOT_A_MEMBER);
        }
        List<ResolutionRepository.RollLine> lines = resolutions.rollLines(tenantId, resolution.meetingId(), membership);
        ResolutionRepository.RollLine line;
        if (unitId != null) {
            line = lines.stream().filter(candidate -> unitId.equals(candidate.unitId())).findFirst()
                    .orElseThrow(() -> reject(resolutionId, membership, unitId, BallotRejection.Reason.NOT_ON_ROLL));
        } else if (lines.isEmpty()) {
            throw reject(resolutionId, membership, null, BallotRejection.Reason.NOT_ON_ROLL);
        } else if (lines.size() > 1) {
            throw VoteException.invalid("You vote for more than one flat; name the flat with unitId");
        } else {
            line = lines.getFirst();
        }
        if (resolutions.participated(tenantId, resolutionId, line.entryId())) {
            throw reject(resolutionId, membership, unitId, BallotRejection.Reason.ALREADY_VOTED);
        }
        UUID participation = UUID.randomUUID();
        Instant castAt;
        try {
            castAt = resolutions.insertParticipation(tenantId, participation, resolutionId, membership, line);
        } catch (DataAccessException refused) {
            throw refusedByDatabase(refused, resolutionId, membership, unitId);
        }
        try {
            resolutions.insertBallot(tenantId, resolutionId, commitment, option, line.weight(), nonce);
        } catch (DuplicateKeyException reused) {
            throw VoteException.commitmentUsed();
        } catch (DataAccessException refused) {
            throw refusedByDatabase(refused, resolutionId, membership, unitId);
        }
        // Who voted goes into the audit chain; what was voted never does.
        auditLog.append(tenantId, AuditLog.Action.VOTE_RECORDED, participation, RESOURCE_TYPE, resolutionId);
        return new Cast(resolutionId, line.unitId(), line.unitLabel(), line.weight(), castAt);
    }

    /** The caller's lines on the roll and whether each has voted. Empty for someone not on the roll. */
    @Transactional(readOnly = true)
    public List<ResolutionRepository.MyLine> mine(UUID tenantId, UUID identityId, UUID resolutionId) {
        tenantSql.setTenant(tenantId);
        Resolution resolution = resolution(tenantId, resolutionId);
        return memberships.approvedMembershipOf(tenantId, identityId)
                .map(membership -> resolutions.myLines(tenantId, resolutionId, resolution.meetingId(), membership))
                .orElse(List.of());
    }

    @Transactional(readOnly = true)
    public CursorPage<ResolutionRepository.Participation> participations(
            UUID tenantId, UUID resolutionId, String cursor, int limit) {
        tenantSql.setTenant(tenantId);
        resolution(tenantId, resolutionId);
        Key after = Key.parse(cursor);
        return CursorPage.of(resolutions.participations(tenantId, resolutionId, after.at(), after.id(), limit + 1),
                limit, participation -> Key.of(participation.castAt(), participation.id()));
    }

    @Transactional(readOnly = true)
    public CursorPage<BallotRejection> rejections(UUID tenantId, UUID resolutionId, String cursor, int limit) {
        tenantSql.setTenant(tenantId);
        resolution(tenantId, resolutionId);
        Key after = Key.parse(cursor);
        return CursorPage.of(resolutions.rejections(tenantId, resolutionId, after.at(), after.id(), limit + 1), limit,
                rejection -> Key.of(rejection.attemptedAt(), rejection.id()));
    }

    /**
     * Closes the resolution and tallies it in the same transaction. Allowed once the window has ended, or
     * earlier once every line of the roll has voted. Closing a closed resolution returns its tally.
     */
    @Transactional
    public Tally close(UUID tenantId, UUID actorId, UUID resolutionId, long expectedVersion) {
        tenantSql.setTenant(tenantId);
        resolution(tenantId, resolutionId);
        resolutions.lock(tenantId, resolutionId);
        Resolution current = resolution(tenantId, resolutionId);
        if (current.status() == Resolution.Status.CLOSED) {
            return verify(tenantId, current);
        }
        if (current.version() != expectedVersion) {
            throw VoteException.staleVersion(current.version());
        }
        Instant now = now();
        int[] participation = resolutions.participationTotals(tenantId, resolutionId);
        if (now.isBefore(current.closesAt())
                && participation[0] < resolutions.rollLineCount(tenantId, current.meetingId())) {
            throw VoteException.invalidTransition(
                    "The voting window has not ended and not everyone on the roll has voted yet");
        }
        resolutions.close(tenantId, resolutionId, actorId, now);
        List<BallotCrypto.Ballot> ballots = BallotCrypto.sorted(resolutions.publishedBallots(resolutionId, null, null));
        int optionCount = current.options().size();
        int[] weights = new int[optionCount];
        int[] counts = new int[optionCount];
        int ballotWeight = 0;
        for (BallotCrypto.Ballot ballot : ballots) {
            if (!BallotCrypto.opens(ballot.commitment(), resolutionId, ballot.option(), ballot.nonce())) {
                // The database checks every commitment on insert; this cannot happen unless it was bypassed.
                throw new IllegalStateException("A ballot's commitment does not open; the ballot box was altered");
            }
            weights[ballot.option()] += ballot.weight();
            counts[ballot.option()]++;
            ballotWeight += ballot.weight();
        }
        byte[] root = BallotCrypto.merkleRoot(BallotCrypto.leaves(ballots));
        int rollWeight = resolutions.rollWeight(tenantId, current.meetingId());
        byte[] digest = BallotCrypto.tallyDigest(resolutionId, root, rollWeight, ballots.size(), ballotWeight,
                participation[0], participation[1], weights, counts);
        UUID operation = BallotCrypto.auditOperationId(digest);
        PassRule.Outcome outcome = current.passRule().outcome(weights, rollWeight, current.quorumRequired());
        resolutions.insertTally(tenantId, new ResolutionRepository.Tally(resolutionId, rollWeight, ballots.size(),
                ballotWeight, participation[0], participation[1], weights, counts, root, digest, operation, now, actorId,
                outcome));
        auditLog.append(tenantId, AuditLog.Action.RESOLUTION_TALLIED, operation, RESOURCE_TYPE, resolutionId);
        if (current.spendMinor() != null) {
            ObjectNode payload = jsonMapper.createObjectNode()
                    .put("resolutionId", resolutionId.toString())
                    .put("outcome", outcome.name())
                    .put("totalMinor", current.spendMinor());
            ArrayNode fundLines = payload.putArray("funds");
            for (ResolutionSpending.Line line : resolutions.spending(tenantId, resolutionId)) {
                fundLines.addObject().put("accountCode", line.accountCode()).put("amountMinor", line.amountMinor());
            }
            outbox.append(new OutboxEvent(tenantId, GovernanceEventTypes.SPENDING_DECIDED, payload));
        }
        logger.atInfo()
                .addKeyValue("resolutionId", resolutionId)
                .addKeyValue("ballots", ballots.size())
                .addKeyValue("rollWeight", rollWeight)
                .addKeyValue("outcome", outcome)
                .log("Resolution closed and tallied");
        return verify(tenantId, resolution(tenantId, resolutionId));
    }

    /** The tally, re-checked now from the published ballots and the audit chain. */
    @Transactional(readOnly = true)
    public Tally tally(UUID tenantId, UUID resolutionId) {
        tenantSql.setTenant(tenantId);
        Resolution resolution = resolution(tenantId, resolutionId);
        if (resolution.status() != Resolution.Status.CLOSED) {
            throw VoteException.invalidTransition("The tally is published once the resolution is closed");
        }
        return verify(tenantId, resolution);
    }

    /** A page of a closed resolution's ballots in commitment order, for anyone to recompute the tally. */
    @Transactional(readOnly = true)
    public CursorPage<BallotCrypto.Ballot> publishedBallots(UUID tenantId, UUID resolutionId, String cursor, int limit) {
        tenantSql.setTenant(tenantId);
        Resolution resolution = resolution(tenantId, resolutionId);
        if (resolution.status() != Resolution.Status.CLOSED) {
            throw VoteException.invalidTransition("Ballots are published once the resolution is closed");
        }
        byte[] after = null;
        String key = Cursors.decode(cursor);
        if (key != null) {
            try {
                after = java.util.HexFormat.of().parseHex(key);
            } catch (IllegalArgumentException exception) {
                throw Cursors.invalidCursor();
            }
        }
        return CursorPage.of(resolutions.publishedBallots(resolutionId, after, limit + 1), limit,
                ballot -> java.util.HexFormat.of().formatHex(ballot.commitment()));
    }

    /**
     * The ballot a receipt names. Before the close only its holder knows the commitment, so it shows the
     * recorded option to the voter; after the tally it also gives the Merkle inclusion proof.
     */
    @Transactional(readOnly = true)
    public Receipt receipt(UUID tenantId, UUID resolutionId, byte[] commitment) {
        tenantSql.setTenant(tenantId);
        Resolution resolution = resolution(tenantId, resolutionId);
        int[] ballot = resolutions.receipt(resolutionId, commitment).orElseThrow(VoteException::ballotNotFound);
        byte[] leaf = BallotCrypto.leaf(commitment, ballot[0], ballot[1]);
        Optional<ResolutionRepository.Tally> tally = resolutions.tally(tenantId, resolutionId);
        if (tally.isEmpty()) {
            return new Receipt(resolution, commitment, ballot[0], ballot[1], leaf, null, null);
        }
        List<BallotCrypto.Ballot> ballots = BallotCrypto.sorted(resolutions.publishedBallots(resolutionId, null, null));
        List<byte[]> leaves = BallotCrypto.leaves(ballots);
        int index = -1;
        for (int position = 0; position < ballots.size(); position++) {
            if (MessageDigest.isEqual(ballots.get(position).commitment(), commitment)) {
                index = position;
            }
        }
        return new Receipt(resolution, commitment, ballot[0], ballot[1], leaf, BallotCrypto.proof(leaves, index),
                tally.get().merkleRoot());
    }

    private Tally verify(UUID tenantId, Resolution resolution) {
        ResolutionRepository.Tally stored = resolutions.tally(tenantId, resolution.id())
                .orElseThrow(() -> new IllegalStateException("A closed resolution has no tally"));
        List<BallotCrypto.Ballot> ballots = BallotCrypto.sorted(resolutions.publishedBallots(resolution.id(), null, null));
        boolean opens = true;
        int[] weights = new int[resolution.options().size()];
        int[] counts = new int[resolution.options().size()];
        int ballotWeight = 0;
        for (BallotCrypto.Ballot ballot : ballots) {
            opens &= BallotCrypto.opens(ballot.commitment(), resolution.id(), ballot.option(), ballot.nonce());
            weights[ballot.option()] += ballot.weight();
            counts[ballot.option()]++;
            ballotWeight += ballot.weight();
        }
        boolean totals = java.util.Arrays.equals(weights, stored.optionWeights())
                && java.util.Arrays.equals(counts, stored.optionBallots()) && ballots.size() == stored.ballotCount()
                && ballotWeight == stored.ballotWeight();
        byte[] root = BallotCrypto.merkleRoot(BallotCrypto.leaves(ballots));
        boolean rootMatches = MessageDigest.isEqual(root, stored.merkleRoot());
        byte[] digest = BallotCrypto.tallyDigest(resolution.id(), stored.merkleRoot(), stored.rollWeight(),
                stored.ballotCount(), stored.ballotWeight(), stored.participationCount(), stored.participationWeight(),
                stored.optionWeights(), stored.optionBallots());
        boolean digestMatches = MessageDigest.isEqual(digest, stored.tallyDigest())
                && BallotCrypto.auditOperationId(digest).equals(stored.auditOperationId());
        boolean outcomeMatches = stored.outcome()
                == resolution.passRule().outcome(weights, stored.rollWeight(), resolution.quorumRequired());
        Long position = resolutions.tallyAuditPosition(tenantId, resolution.id(), stored.auditOperationId()).orElse(null);
        return new Tally(resolution, stored, position, opens, totals, rootMatches, digestMatches, outcomeMatches);
    }

    private Resolution resolution(UUID tenantId, UUID resolutionId) {
        return resolutions.find(tenantId, resolutionId).orElseThrow(VoteException::notFound);
    }

    /**
     * The documented refusal for a guard the database raised on the cast's insert (the window ended by its
     * clock, or the membership is no longer approved), so it is answered and logged like the service's own
     * check. Any other integrity failure is not a refusal and is rethrown as it is.
     */
    private static RuntimeException refusedByDatabase(DataAccessException refused, UUID resolutionId,
                                                      UUID membership, UUID unitId) {
        return ResolutionRepository.refusal(refused)
                .<RuntimeException>map(reason -> reject(resolutionId, membership, unitId, reason))
                .orElse(refused);
    }

    private static VoteException reject(UUID resolutionId, UUID membership, UUID unitId, BallotRejection.Reason reason) {
        return VoteException.rejected(new VoteException.Rejected(resolutionId, membership, unitId, reason));
    }

    private Resolution matching(Resolution existing, UUID actorId, UUID meetingId, Details details) {
        boolean same = existing.createdBy().equals(actorId)
                && existing.meetingId().equals(meetingId)
                && existing.title().equals(details.title().trim())
                && existing.options().equals(details.options().stream().map(String::trim).toList())
                && Objects.equals(existing.passRule(), details.passRule())
                && existing.closesAt().equals(details.closesAt().truncatedTo(ChronoUnit.MICROS))
                && (details.opensAt() == null || existing.opensAt().equals(details.opensAt().truncatedTo(ChronoUnit.MICROS)))
                && Objects.equals(requestedSpending(existing), spending(details.spending()));
        if (!same) {
            throw VoteException.idempotencyConflict();
        }
        return existing;
    }

    private Map<String, Long> requestedSpending(Resolution existing) {
        if (existing.spendMinor() == null) {
            return null;
        }
        Map<String, Long> lines = new TreeMap<>();
        resolutions.spending(existing.tenantId(), existing.id())
                .forEach(line -> lines.put(line.accountCode(), line.amountMinor()));
        return lines;
    }

    private static Instant now() {
        return Instant.now().truncatedTo(ChronoUnit.MICROS);
    }

    /** A cursor of a time and an id, as {@code <epoch micros>|<uuid>}. */
    private record Key(Instant at, UUID id) {

        static Key parse(String cursor) {
            String key = Cursors.decode(cursor);
            if (key == null) {
                return new Key(null, null);
            }
            int separator = key.indexOf('|');
            if (separator < 0) {
                throw Cursors.invalidCursor();
            }
            try {
                long micros = Long.parseLong(key.substring(0, separator));
                return new Key(Instant.EPOCH.plus(micros, ChronoUnit.MICROS), UUID.fromString(key.substring(separator + 1)));
            } catch (IllegalArgumentException exception) {
                throw Cursors.invalidCursor();
            }
        }

        static String of(Instant at, UUID id) {
            return ChronoUnit.MICROS.between(Instant.EPOCH, at) + "|" + id;
        }
    }
}
