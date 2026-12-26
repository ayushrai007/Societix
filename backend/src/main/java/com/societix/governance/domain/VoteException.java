package com.societix.governance.domain;

import com.societix.platform.error.ProblemCode;
import java.util.UUID;

/**
 * A resolution or ballot failure with its catalogue code (docs/api/conventions.md section 5). A refused
 * cast carries its {@link BallotRejection.Reason}, so it can be logged after its transaction rolls back.
 */
public class VoteException extends RuntimeException {

    private static final String RESOLUTION = "RESOLUTION";
    private static final String BALLOT = "BALLOT";

    private final ProblemCode problem;
    private final String suffix;
    private final String title;
    private final transient Rejected rejected;

    /** What a refused cast logs: never the choice. */
    public record Rejected(UUID resolutionId, UUID membershipId, UUID requestedUnitId, BallotRejection.Reason reason) {}

    private VoteException(ProblemCode problem, String suffix, String title, String detail, Rejected rejected) {
        super(detail);
        this.problem = problem;
        this.suffix = suffix;
        this.title = title;
        this.rejected = rejected;
    }

    public static VoteException invalid(String detail) {
        return new VoteException(ProblemCode.VALIDATION, RESOLUTION, "Invalid resolution or ballot", detail, null);
    }

    public static VoteException notFound() {
        return new VoteException(ProblemCode.NOT_FOUND, RESOLUTION, "Resolution not found",
                "The resolution was not found", null);
    }

    public static VoteException meetingNotFound() {
        return new VoteException(ProblemCode.NOT_FOUND, RESOLUTION, "Meeting not found", "The meeting was not found", null);
    }

    public static VoteException ballotNotFound() {
        return new VoteException(ProblemCode.NOT_FOUND, BALLOT, "Ballot not found",
                "No ballot with this commitment is in the resolution's ballot box", null);
    }

    public static VoteException invalidTransition(String detail) {
        return new VoteException(ProblemCode.INVALID_TRANSITION, RESOLUTION, "Resolution conflict", detail, null);
    }

    public static VoteException staleVersion(long current) {
        return new VoteException(ProblemCode.STALE_VERSION, null, "Stale version",
                "The resolution has changed; its current version is " + current, null);
    }

    public static VoteException idempotencyConflict() {
        return new VoteException(ProblemCode.IDEMPOTENCY_CONFLICT, null, "Idempotency conflict",
                "The idempotency key is already used for another resolution", null);
    }

    /** SOC-163: a fund does not hold what the resolution proposes to spend from it, so it is not put. */
    public static VoteException insufficientFunds(String accountCode, long amountMinor, long balanceMinor) {
        return new VoteException(ProblemCode.CONFLICT, RESOLUTION, "Fund balance too low",
                "Fund " + accountCode + " holds " + balanceMinor + " paise, less than the " + amountMinor
                        + " paise the resolution proposes to spend from it", null);
    }

    /** SOC-163: a posting between the check and the freeze left a fund short; nothing was put. */
    public static VoteException fundsChanged() {
        return new VoteException(ProblemCode.CONFLICT, RESOLUTION, "Fund balance too low",
                "A fund's balance changed while the resolution was being put and no longer covers the amount;"
                        + " nothing was put. Check the balances and try again", null);
    }

    /** SOC-163: the fund balances are for the voters on the frozen roll and the committee and auditors. */
    public static VoteException fundsForbidden() {
        return new VoteException(ProblemCode.FORBIDDEN, RESOLUTION, "Not allowed",
                "A resolution's fund balances are shown to the voters on its meeting's frozen roll, the committee"
                        + " and auditors", null);
    }

    /** SOC-163: the resolution proposes no spending, so it has no fund balances. */
    public static VoteException noSpending() {
        return new VoteException(ProblemCode.NOT_FOUND, RESOLUTION, "No spending",
                "The resolution does not propose spending from a fund", null);
    }

    public static VoteException commitmentUsed() {
        return new VoteException(ProblemCode.CONFLICT, BALLOT, "Commitment already used",
                "A ballot with this commitment is already in the ballot box; use a new random nonce", null);
    }

    /** A cast refused for a reason that is logged: ineligible, a second vote, or outside the window. */
    public static VoteException rejected(Rejected rejected) {
        return switch (rejected.reason()) {
            case NOT_A_MEMBER -> new VoteException(ProblemCode.FORBIDDEN, BALLOT, "Not eligible",
                    "Only an approved member on the meeting's frozen voter roll can vote", rejected);
            case NOT_ON_ROLL -> new VoteException(ProblemCode.FORBIDDEN, BALLOT, "Not eligible",
                    rejected.requestedUnitId() == null
                            ? "You are not on this meeting's frozen voter roll"
                            : "You are not on this meeting's frozen voter roll for that unit", rejected);
            case ALREADY_VOTED -> new VoteException(ProblemCode.CONFLICT, BALLOT, "Already voted",
                    "This unit or member has already voted on the resolution", rejected);
            case VOTING_NOT_OPEN -> new VoteException(ProblemCode.INVALID_TRANSITION, BALLOT, "Voting is not open",
                    "The resolution is not open for voting", rejected);
        };
    }

    public ProblemCode problem() {
        return problem;
    }

    public String suffix() {
        return suffix;
    }

    public String title() {
        return title;
    }

    /** The rejection to log, or null for a failure that is not a vote attempt (such as a malformed ballot). */
    public Rejected rejectedCast() {
        return rejected;
    }
}
