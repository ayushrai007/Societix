package com.societix.governance.api;

import com.societix.governance.data.ResolutionRepository;
import com.societix.governance.domain.BallotCrypto;
import com.societix.governance.domain.BallotRejection;
import com.societix.governance.domain.PassRule;
import com.societix.governance.domain.Resolution;
import com.societix.governance.domain.ResolutionSpending;
import com.societix.governance.domain.VoteException;
import com.societix.governance.internal.BallotRejectionLog;
import com.societix.governance.internal.ResolutionService;
import com.societix.platform.idempotency.IdempotentCommands;
import com.societix.platform.identity.domain.Role;
import com.societix.platform.paging.CursorPage;
import com.societix.platform.paging.Cursors;
import com.societix.platform.tenancy.RequestTenantContext;
import com.societix.platform.web.ExpectedVersion;
import com.societix.treasury.funds.FundBalances;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.PositiveOrZero;
import jakarta.validation.constraints.Size;
import java.net.URI;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Secret, verifiable e-voting (SOC-162). The Secretary puts resolutions to a meeting whose voter roll is
 * frozen and closes them; anyone on the frozen roll casts one ballot per roll line. Casting checks the
 * roll, never the caller's roles. See docs/api/e-voting.md for the commitment and the tally proof.
 */
@RestController
@RequestMapping("/api/v1")
public class ResolutionController {

    private static final String SECRETARY = "hasRole(T(com.societix.platform.identity.domain.Role).SECRETARY.name())";
    private static final String HEX_32 = "[0-9a-fA-F]{64}";
    /** SOC-163: besides the voters on the roll, these see a capex resolution's fund balances. */
    private static final Set<String> FUND_READERS = Set.of(Role.SECRETARY.authority(), Role.TREASURER.authority(),
            Role.COMMITTEE_MEMBER.authority(), Role.AUDITOR.authority());
    private static final HexFormat HEX = HexFormat.of();

    private final ResolutionService resolutions;
    private final BallotRejectionLog rejections;
    private final IdempotentCommands idempotent;

    public ResolutionController(ResolutionService resolutions, BallotRejectionLog rejections, IdempotentCommands idempotent) {
        this.resolutions = resolutions;
        this.rejections = rejections;
        this.idempotent = idempotent;
    }

    /**
     * Put with the resolution and frozen with it. {@code base} and the fraction apply to a special majority:
     * {@code VOTES_CAST} and two thirds unless given.
     */
    public record PassRuleRequest(@NotNull PassRule.Type type, PassRule.Base base, Integer numerator, Integer denominator) {

        PassRule toRule() {
            return PassRule.withDefaults(type, base, numerator, denominator);
        }
    }

    public record CreateResolutionRequest(
            @NotBlank @Size(max = 200) String title,
            @Size(max = 10000) String body,
            @NotNull @Size(min = 2, max = 10) List<@NotNull String> options,
            Instant opensAt,
            @NotNull Instant closesAt,
            @NotNull @Valid PassRuleRequest passRule,
            @Valid SpendingRequest spending) {}

    /**
     * SOC-163: a capex resolution names each fund it spends from by its ledger account code (for example 3100,
     * the Sinking Fund) and the amount in paise. Left out, the resolution spends nothing.
     */
    public record SpendingRequest(@NotNull @Size(min = 1, max = ResolutionSpending.MAX_FUNDS) List<@NotNull @Valid FundRequest> funds) {

        List<ResolutionSpending.Request> toRequests() {
            return funds.stream().map(fund -> new ResolutionSpending.Request(fund.accountCode(), fund.amountMinor())).toList();
        }
    }

    public record FundRequest(@NotBlank @Size(max = 20) String accountCode, @NotNull @Positive Long amountMinor) {}

    /** What the resolution proposes to spend, shown to every reader. The balances are on {@code /funds}. */
    public record SpendingResponse(long totalAmountMinor, List<SpendingLineResponse> funds) {

        static SpendingResponse from(Long total, List<ResolutionSpending.Line> lines) {
            return total == null ? null : new SpendingResponse(total, lines.stream()
                    .map(line -> new SpendingLineResponse(line.accountCode(), line.accountName(), line.amountMinor()))
                    .toList());
        }
    }

    public record SpendingLineResponse(String accountCode, String accountName, long amountMinor) {}

    /**
     * SOC-163: a capex resolution's funds. {@code atOpening} is frozen: each fund's balance as the database
     * read it from the ledger when the resolution was put. {@code live} is read from the treasury ledger for
     * this answer, as of {@code live.asOf}. {@code covered} says whether the balance holds the amount.
     */
    public record FundsResponse(
            UUID resolutionId, Resolution.Status status, long totalAmountMinor, FundBalancesResponse atOpening,
            FundBalancesResponse live, UUID auditOperationId, Long auditChainPosition, boolean inAuditChain) {

        static FundsResponse from(ResolutionService.Funds funds) {
            ResolutionSpending spending = funds.spending();
            List<FundBalanceResponse> opening = spending.lines().stream()
                    .map(line -> FundBalanceResponse.of(line.accountCode(), line.accountName(), line.amountMinor(),
                            line.balanceAtOpeningMinor()))
                    .toList();
            java.util.Map<Long, FundBalances.Fund> now = new java.util.HashMap<>();
            funds.live().funds().forEach(fund -> now.put(fund.accountId(), fund));
            List<FundBalanceResponse> live = spending.lines().stream()
                    .map(line -> {
                        FundBalances.Fund fund = now.get(line.ledgerAccountId());
                        return FundBalanceResponse.of(line.accountCode(), line.accountName(), line.amountMinor(),
                                fund == null ? 0 : fund.balanceMinor());
                    })
                    .toList();
            Instant openedAsOf = spending.lines().isEmpty() ? null : spending.lines().getFirst().balanceAsOf();
            UUID resolutionId = funds.resolution().id();
            return new FundsResponse(resolutionId, funds.resolution().status(), spending.totalMinor(),
                    FundBalancesResponse.of(openedAsOf, opening), FundBalancesResponse.of(funds.live().asOf(), live),
                    spending.auditOperationId(resolutionId), funds.auditChainPosition(), funds.inAuditChain());
        }
    }

    public record FundBalancesResponse(Instant asOf, boolean covered, List<FundBalanceResponse> funds) {

        static FundBalancesResponse of(Instant asOf, List<FundBalanceResponse> funds) {
            return new FundBalancesResponse(asOf, funds.stream().allMatch(FundBalanceResponse::covered), funds);
        }
    }

    public record FundBalanceResponse(String accountCode, String accountName, long amountMinor, long balanceMinor,
                                      boolean covered, long shortfallMinor) {

        static FundBalanceResponse of(String code, String name, long amount, long balance) {
            return new FundBalanceResponse(code, name, amount, balance, amount <= balance,
                    Math.max(0, amount - balance));
        }
    }

    /** The frozen pass rule, with the test it applies in words. */
    public record PassRuleResponse(PassRule.Type type, PassRule.Base base, Integer numerator, Integer denominator,
                                   String formula) {

        static PassRuleResponse from(PassRule rule) {
            return new PassRuleResponse(rule.type(), rule.base(), rule.numerator(),
                    rule.denominator(), rule.formula());
        }
    }

    /**
     * A ballot. {@code commitment} = SHA-256("societix:ballot:v1" 0x00 || resolution id || option || nonce),
     * computed on the voter's device, which keeps the nonce and commitment as its receipt.
     */
    public record CastRequest(
            UUID unitId,
            @PositiveOrZero int option,
            @NotNull @Pattern(regexp = HEX_32) String nonce,
            @NotNull @Pattern(regexp = HEX_32) String commitment) {}

    public record ResolutionResponse(
            UUID id, UUID meetingId, String title, String body, boolean binding, List<String> options, Instant opensAt,
            Instant closesAt, Resolution.Status status, boolean acceptingBallots, UUID createdBy, Instant createdAt,
            Instant closedAt, long version, PassRuleResponse passRule, int quorumRequired, SpendingResponse spending) {

        static ResolutionResponse from(Resolution resolution, List<ResolutionSpending.Line> spending) {
            return new ResolutionResponse(resolution.id(), resolution.meetingId(), resolution.title(), resolution.body(),
                    true, resolution.options(), resolution.opensAt(), resolution.closesAt(), resolution.status(),
                    resolution.acceptsBallotsAt(Instant.now()), resolution.createdBy(), resolution.createdAt(),
                    resolution.closedAt(), resolution.version(), PassRuleResponse.from(resolution.passRule()),
                    resolution.quorumRequired(), SpendingResponse.from(resolution.spendMinor(), spending));
        }
    }

    /** The answer to a cast names the roll line that voted, never the choice. */
    public record CastResponse(UUID resolutionId, UUID unitId, String unitLabel, int weight, Instant castAt) {}

    public record MyLineResponse(UUID unitId, String unitLabel, int weight, boolean voted, Instant castAt) {}

    public record MyParticipationResponse(UUID resolutionId, List<MyLineResponse> lines) {}

    public record ParticipationResponse(UUID membershipId, UUID unitId, String unitLabel, int weight, Instant castAt) {}

    public record RejectionResponse(
            UUID id, UUID identityId, UUID membershipId, UUID requestedUnitId, BallotRejection.Reason reason,
            Instant attemptedAt) {}

    public record OptionTotal(int option, String label, int weight, int ballots) {}

    public record Verification(
            boolean ballotsMatchCommitments, boolean totalsMatch, boolean merkleRootMatches, boolean digestMatches,
            boolean outcomeMatches, boolean inAuditChain, boolean verified) {}

    /**
     * The frozen rule and quorum applied to the totals: the for, against and abstain weights, the weight the
     * rule is measured against ({@code baseWeight}) and whether the rule holds ({@code ruleMet}); the turnout
     * (every ballot's weight, abstentions included), the frozen quorum and whether it is met
     * ({@code roll weight > 0 and turnoutWeight >= quorumRequired}); and the outcome, {@code PASSED} only when
     * both hold.
     */
    public record ResultResponse(
            PassRuleResponse passRule, int forWeight, int againstWeight, int abstainWeight, int baseWeight,
            boolean ruleMet, long turnoutWeight, int quorumRequired, boolean quorumMet, PassRule.Outcome outcome) {

        static ResultResponse from(Resolution resolution, ResolutionRepository.Tally stored) {
            PassRule rule = resolution.passRule();
            int[] weights = stored.optionWeights();
            long turnout = PassRule.turnout(weights);
            return new ResultResponse(PassRuleResponse.from(rule), weights[PassRule.FOR], weights[PassRule.AGAINST],
                    weights.length > PassRule.ABSTAIN ? weights[PassRule.ABSTAIN] : 0,
                    rule.baseWeight(weights, stored.rollWeight()), rule.holds(weights, stored.rollWeight()), turnout,
                    resolution.quorumRequired(),
                    PassRule.quorumMet(turnout, stored.rollWeight(), resolution.quorumRequired()), stored.outcome());
        }
    }

    public record TallyResponse(
            UUID resolutionId, String title, Resolution.Status status, Instant closedAt, int rollWeight, int ballotCount,
            int ballotWeight, int participationCount, int participationWeight, List<OptionTotal> options,
            ResultResponse result, String merkleRoot, String tallyDigest, UUID auditOperationId, Long auditChainPosition,
            Instant talliedAt, Verification verification) {

        static TallyResponse from(ResolutionService.Tally tally) {
            Resolution resolution = tally.resolution();
            ResolutionRepository.Tally stored = tally.stored();
            List<OptionTotal> options = new ArrayList<>();
            for (int index = 0; index < resolution.options().size(); index++) {
                options.add(new OptionTotal(index, resolution.options().get(index), stored.optionWeights()[index],
                        stored.optionBallots()[index]));
            }
            return new TallyResponse(resolution.id(), resolution.title(), resolution.status(), resolution.closedAt(),
                    stored.rollWeight(), stored.ballotCount(), stored.ballotWeight(), stored.participationCount(),
                    stored.participationWeight(), options, ResultResponse.from(resolution, stored),
                    HEX.formatHex(stored.merkleRoot()), HEX.formatHex(stored.tallyDigest()), stored.auditOperationId(),
                    tally.auditChainPosition(), stored.talliedAt(), new Verification(tally.ballotsMatchCommitments(),
                            tally.totalsMatch(), tally.merkleRootMatches(), tally.digestMatches(), tally.outcomeMatches(),
                            tally.auditChainPosition() != null, tally.verified()));
        }
    }

    public record PublishedBallotResponse(String commitment, int option, int weight, String nonce) {}

    public record ProofStepResponse(BallotCrypto.Side side, String hash) {}

    public record ReceiptResponse(
            UUID resolutionId, String commitment, int option, String label, int weight, String leaf, boolean tallied,
            String merkleRoot, List<ProofStepResponse> proof) {}

    @PostMapping("/meetings/{meetingId}/resolutions")
    @PreAuthorize(SECRETARY)
    public ResponseEntity<ResolutionResponse> create(
            @AuthenticationPrincipal Jwt jwt,
            @PathVariable UUID meetingId,
            @RequestHeader("Idempotency-Key") String idempotencyKey,
            @Valid @RequestBody CreateResolutionRequest request) {
        UUID tenant = RequestTenantContext.require();
        UUID actor = GovernanceActor.userId(jwt);
        return idempotent.run(tenant, "POST /api/v1/meetings/{id}/resolutions", idempotencyKey,
                List.of(actor, meetingId, request), ResolutionResponse.class, () -> {
                    Resolution resolution = resolutions.create(tenant, actor, meetingId, idempotencyKey,
                            new ResolutionService.Details(request.title(), request.body(), request.options(),
                                    request.opensAt(), request.closesAt(), request.passRule().toRule(),
                                    request.spending() == null ? null : request.spending().toRequests()));
                    return ResponseEntity.created(URI.create("/api/v1/resolutions/" + resolution.id()))
                            .body(response(tenant, resolution));
                });
    }

    @GetMapping("/meetings/{meetingId}/resolutions")
    @PreAuthorize("isAuthenticated()")
    public CursorPage<ResolutionResponse> list(
            @PathVariable UUID meetingId,
            @RequestParam(required = false) Integer limit,
            @RequestParam(required = false) String cursor) {
        UUID tenant = RequestTenantContext.require();
        return resolutions.byMeeting(tenant, meetingId, cursor, Cursors.limit(limit))
                .map(resolution -> response(tenant, resolution));
    }

    @GetMapping("/resolutions/{resolutionId}")
    @PreAuthorize("isAuthenticated()")
    public ResolutionResponse get(@PathVariable UUID resolutionId) {
        UUID tenant = RequestTenantContext.require();
        return response(tenant, resolutions.get(tenant, resolutionId));
    }

    /**
     * SOC-163: a capex resolution's fund balances, frozen at opening and live from the treasury ledger now.
     * For the voters on the meeting's frozen roll, the committee and auditors; the service refuses anyone else.
     */
    @GetMapping("/resolutions/{resolutionId}/funds")
    @PreAuthorize("isAuthenticated()")
    public FundsResponse funds(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID resolutionId,
                               org.springframework.security.core.Authentication authentication) {
        boolean committeeOrAuditor = authentication.getAuthorities().stream()
                .map(org.springframework.security.core.GrantedAuthority::getAuthority)
                .anyMatch(FUND_READERS::contains);
        return FundsResponse.from(resolutions.funds(RequestTenantContext.require(), GovernanceActor.userId(jwt),
                committeeOrAuditor, resolutionId));
    }

    private ResolutionResponse response(UUID tenant, Resolution resolution) {
        return ResolutionResponse.from(resolution, resolutions.spendingLines(tenant, resolution));
    }

    /**
     * Casts a ballot. Eligibility is the frozen voter roll only, so no role is required. The idempotency
     * fingerprint is the caller, the resolution and the unit, never the ballot, so the stored record cannot
     * be matched against ballots; a refused cast is logged in its own transaction.
     */
    @PostMapping("/resolutions/{resolutionId}/ballots")
    @PreAuthorize("isAuthenticated()")
    public ResponseEntity<CastResponse> cast(
            @AuthenticationPrincipal Jwt jwt,
            @PathVariable UUID resolutionId,
            @RequestHeader("Idempotency-Key") String idempotencyKey,
            @Valid @RequestBody CastRequest request) {
        UUID tenant = RequestTenantContext.require();
        UUID voter = GovernanceActor.userId(jwt);
        try {
            return idempotent.run(tenant, "POST /api/v1/resolutions/{id}/ballots", idempotencyKey,
                    List.of(voter, resolutionId, String.valueOf(request.unitId())), CastResponse.class, () -> {
                        ResolutionService.Cast cast = resolutions.cast(tenant, voter, resolutionId, request.unitId(),
                                request.option(), HEX.parseHex(request.nonce()), HEX.parseHex(request.commitment()));
                        return ResponseEntity.created(URI.create("/api/v1/resolutions/" + resolutionId + "/participation/mine"))
                                .body(new CastResponse(cast.resolutionId(), cast.unitId(), cast.unitLabel(), cast.weight(),
                                        cast.castAt()));
                    });
        } catch (VoteException refused) {
            if (refused.rejectedCast() != null) {
                rejections.record(tenant, voter, refused.rejectedCast());
            }
            throw refused;
        }
    }

    /** The caller's lines on the frozen roll and whether each has voted. */
    @GetMapping("/resolutions/{resolutionId}/participation/mine")
    @PreAuthorize("isAuthenticated()")
    public MyParticipationResponse mine(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID resolutionId) {
        return new MyParticipationResponse(resolutionId, resolutions.mine(RequestTenantContext.require(),
                        GovernanceActor.userId(jwt), resolutionId).stream()
                .map(line -> new MyLineResponse(line.unitId(), line.unitLabel(), line.weight(), line.castAt() != null,
                        line.castAt()))
                .toList());
    }

    /** Who voted, never how. */
    @GetMapping("/resolutions/{resolutionId}/participation")
    @PreAuthorize(GovernanceActor.COMMITTEE_OR_AUDITOR)
    public CursorPage<ParticipationResponse> participation(
            @PathVariable UUID resolutionId,
            @RequestParam(required = false) Integer limit,
            @RequestParam(required = false) String cursor) {
        return resolutions.participations(RequestTenantContext.require(), resolutionId, cursor, Cursors.limit(limit))
                .map(p -> new ParticipationResponse(p.membershipId(), p.unitId(), p.unitLabel(), p.weight(), p.castAt()));
    }

    @GetMapping("/resolutions/{resolutionId}/rejections")
    @PreAuthorize(GovernanceActor.COMMITTEE_OR_AUDITOR)
    public CursorPage<RejectionResponse> rejections(
            @PathVariable UUID resolutionId,
            @RequestParam(required = false) Integer limit,
            @RequestParam(required = false) String cursor) {
        return resolutions.rejections(RequestTenantContext.require(), resolutionId, cursor, Cursors.limit(limit))
                .map(r -> new RejectionResponse(r.id(), r.identityId(), r.membershipId(), r.requestedUnitId(), r.reason(),
                        r.attemptedAt()));
    }

    /** Closes the resolution and tallies it. {@code If-Match}: the resolution's version. */
    @PostMapping("/resolutions/{resolutionId}/close")
    @PreAuthorize(SECRETARY)
    public ResponseEntity<TallyResponse> close(
            @AuthenticationPrincipal Jwt jwt,
            @PathVariable UUID resolutionId,
            @RequestHeader("Idempotency-Key") String idempotencyKey,
            @RequestHeader(value = HttpHeaders.IF_MATCH, required = false) String ifMatch) {
        UUID tenant = RequestTenantContext.require();
        UUID actor = GovernanceActor.userId(jwt);
        long expectedVersion = ExpectedVersion.fromIfMatch(ifMatch);
        return idempotent.run(tenant, "POST /api/v1/resolutions/{id}/close", idempotencyKey,
                List.of(actor, resolutionId, expectedVersion), TallyResponse.class,
                () -> ResponseEntity.ok(TallyResponse.from(resolutions.close(tenant, actor, resolutionId, expectedVersion))));
    }

    /** The tally, re-checked against the published ballots and the audit chain on every read. */
    @GetMapping("/resolutions/{resolutionId}/tally")
    @PreAuthorize("isAuthenticated()")
    public TallyResponse tally(@PathVariable UUID resolutionId) {
        return TallyResponse.from(resolutions.tally(RequestTenantContext.require(), resolutionId));
    }

    /** Every ballot of a closed resolution, in commitment order, so anyone can recompute the tally. */
    @GetMapping("/resolutions/{resolutionId}/ballots")
    @PreAuthorize("isAuthenticated()")
    public CursorPage<PublishedBallotResponse> ballots(
            @PathVariable UUID resolutionId,
            @RequestParam(required = false) Integer limit,
            @RequestParam(required = false) String cursor) {
        return resolutions.publishedBallots(RequestTenantContext.require(), resolutionId, cursor, Cursors.limit(limit))
                .map(b -> new PublishedBallotResponse(HEX.formatHex(b.commitment()), b.option(), b.weight(),
                        HEX.formatHex(b.nonce())));
    }

    /** Finds the ballot a receipt names; after the tally, with its Merkle inclusion proof. */
    @GetMapping("/resolutions/{resolutionId}/receipts/{commitment}")
    @PreAuthorize("isAuthenticated()")
    public ReceiptResponse receipt(@PathVariable UUID resolutionId, @PathVariable String commitment) {
        if (!commitment.matches(HEX_32)) {
            throw VoteException.invalid("The commitment is 32 bytes, hex encoded");
        }
        ResolutionService.Receipt receipt = resolutions.receipt(RequestTenantContext.require(), resolutionId,
                HEX.parseHex(commitment));
        return new ReceiptResponse(resolutionId, HEX.formatHex(receipt.commitment()), receipt.option(),
                receipt.resolution().options().get(receipt.option()), receipt.weight(), HEX.formatHex(receipt.leaf()),
                receipt.merkleRoot() != null, receipt.merkleRoot() == null ? null : HEX.formatHex(receipt.merkleRoot()),
                receipt.proof() == null ? List.of() : receipt.proof().stream()
                        .map(step -> new ProofStepResponse(step.side(), HEX.formatHex(step.hash()))).toList());
    }
}
