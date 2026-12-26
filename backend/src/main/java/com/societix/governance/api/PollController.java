package com.societix.governance.api;

import com.societix.governance.domain.Poll;
import com.societix.governance.domain.PollException;
import com.societix.governance.internal.PollService;
import com.societix.platform.idempotency.IdempotentCommands;
import com.societix.platform.tenancy.RequestTenantContext;
import com.societix.platform.web.ExpectedVersion;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.PositiveOrZero;
import jakarta.validation.constraints.Size;
import java.net.URI;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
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
 * Non-binding polls (SOC-167). Every poll in every response is labelled {@code "non-binding"} and has
 * {@code binding: false}; a poll is never a resolution.
 */
@RestController
@RequestMapping("/api/v1/polls")
public class PollController {

    private static final String COMMITTEE = "hasAnyRole('SECRETARY', 'COMMITTEE_MEMBER')";
    private static final String MEMBERS = "hasAnyRole('SECRETARY', 'TREASURER', 'COMMITTEE_MEMBER', 'OWNER', "
            + "'TENANT', 'AUDITOR')";
    private static final List<String> COMMITTEE_ROLES = List.of("ROLE_SECRETARY", "ROLE_TREASURER",
            "ROLE_COMMITTEE_MEMBER");
    private static final int MAX_SIZE = 100;

    private final PollService polls;
    private final IdempotentCommands idempotent;

    public PollController(PollService polls, IdempotentCommands idempotent) {
        this.polls = polls;
        this.idempotent = idempotent;
    }

    public record CreatePollRequest(
            @NotBlank @Size(max = 300) String question,
            @NotNull @Size(min = 2, max = 10) List<@NotNull String> options,
            @NotNull Poll.Audience audience,
            @NotNull Poll.RespondentUnit oneResponsePer,
            Instant opensAt,
            @NotNull Instant closesAt,
            @NotNull Poll.ResultsVisibility resultsVisibility) {}

    public record RespondRequest(@PositiveOrZero int option, UUID unitId) {}

    public record PollResponse(
            UUID id,
            String label,
            boolean binding,
            String question,
            List<String> options,
            Poll.Audience audience,
            boolean tenantsIncluded,
            Poll.RespondentUnit oneResponsePer,
            Instant opensAt,
            Instant closesAt,
            Poll.ResultsVisibility resultsVisibility,
            Poll.Status status,
            Instant closedAt,
            boolean acceptingResponses,
            UUID createdBy,
            Instant createdAt,
            long version) {

        static PollResponse from(Poll poll) {
            return new PollResponse(poll.id(), Poll.LABEL, poll.binding(), poll.question(), poll.options(),
                    poll.audience(), poll.audience().includesTenants(), poll.oneResponsePer(), poll.opensAt(), poll.closesAt(), poll.resultsVisibility(),
                    poll.status(), poll.closedAt(), poll.acceptsResponsesAt(Instant.now()), poll.createdBy(), poll.createdAt(),
                    poll.version());
        }
    }

    public record PollPageResponse(List<PollResponse> items, int page, int size) {}

    public record OptionResult(int option, String label, long responses) {}

    public record PollResultsResponse(
            UUID pollId, String label, boolean binding, boolean tenantsIncluded, boolean closed, List<OptionResult> options,
            long totalResponses) {}

    public record RespondedResponse(UUID pollId, String label, int option, Instant respondedAt) {}

    @PostMapping
    @PreAuthorize(COMMITTEE)
    public ResponseEntity<PollResponse> create(
            @AuthenticationPrincipal Jwt jwt,
            @RequestHeader("Idempotency-Key") String idempotencyKey,
            @Valid @RequestBody CreatePollRequest request) {
        UUID tenant = RequestTenantContext.require();
        UUID actor = GovernanceActor.userId(jwt);
        return idempotent.run(tenant, "POST /api/v1/polls", idempotencyKey, List.of(actor, request), PollResponse.class,
                () -> {
                    Poll poll = polls.create(tenant, actor, idempotencyKey, new PollService.PollDetails(
                            request.question(), request.options(), request.audience(), request.oneResponsePer(),
                            request.opensAt(), request.closesAt(), request.resultsVisibility()));
                    return ResponseEntity.created(URI.create("/api/v1/polls/" + poll.id())).body(PollResponse.from(poll));
                });
    }

    @GetMapping
    @PreAuthorize(MEMBERS)
    public PollPageResponse list(@RequestParam(defaultValue = "0") int page, @RequestParam(defaultValue = "50") int size) {
        if (page < 0 || size < 1 || size > MAX_SIZE) {
            throw PollException.invalid("page must not be negative and size must be between 1 and " + MAX_SIZE);
        }
        return new PollPageResponse(polls.page(RequestTenantContext.require(), page, size).stream()
                .map(PollResponse::from).toList(), page, size);
    }

    @GetMapping("/{pollId}")
    @PreAuthorize(MEMBERS)
    public PollResponse get(@PathVariable UUID pollId) {
        return PollResponse.from(polls.get(RequestTenantContext.require(), pollId));
    }

    @PostMapping("/{pollId}/responses")
    @PreAuthorize(MEMBERS)
    public ResponseEntity<RespondedResponse> respond(
            @AuthenticationPrincipal Jwt jwt,
            @PathVariable UUID pollId,
            @RequestHeader("Idempotency-Key") String idempotencyKey,
            @Valid @RequestBody RespondRequest request) {
        UUID tenant = RequestTenantContext.require();
        UUID actor = GovernanceActor.userId(jwt);
        return idempotent.run(tenant, "POST /api/v1/polls/{id}/responses", idempotencyKey,
                List.of(actor, pollId, request.option(), String.valueOf(request.unitId())), RespondedResponse.class,
                () -> {
                    polls.respond(tenant, actor, pollId, request.option(), request.unitId());
                    URI location = URI.create("/api/v1/polls/" + pollId + "/responses/mine"
                            + (request.unitId() == null ? "" : "?unitId=" + request.unitId()));
                    return ResponseEntity.created(location)
                            .body(new RespondedResponse(pollId, Poll.LABEL, request.option(), null));
                });
    }

    /** The caller's own response, or the response of the unit named by {@code unitId}. */
    @GetMapping("/{pollId}/responses/mine")
    @PreAuthorize(MEMBERS)
    public RespondedResponse mine(
            @AuthenticationPrincipal Jwt jwt, @PathVariable UUID pollId, @RequestParam(required = false) UUID unitId) {
        var mine = polls.myResponse(RequestTenantContext.require(), GovernanceActor.userId(jwt), pollId, unitId);
        return new RespondedResponse(pollId, Poll.LABEL, mine.option(), mine.respondedAt());
    }

    @GetMapping("/{pollId}/results")
    @PreAuthorize(MEMBERS)
    public PollResultsResponse results(@PathVariable UUID pollId, Authentication authentication) {
        boolean committee = authentication.getAuthorities().stream()
                .anyMatch(authority -> COMMITTEE_ROLES.contains(authority.getAuthority()));
        PollService.Results results = polls.results(RequestTenantContext.require(), pollId, committee);
        List<OptionResult> options = new ArrayList<>();
        for (int index = 0; index < results.counts().length; index++) {
            options.add(new OptionResult(index, results.poll().options().get(index), results.counts()[index]));
        }
        return new PollResultsResponse(pollId, Poll.LABEL, false, results.poll().audience().includesTenants(),
                results.poll().closedAt(Instant.now()), options,
                results.total());
    }

    @PostMapping("/{pollId}/close")
    @PreAuthorize(COMMITTEE)
    public ResponseEntity<PollResponse> close(
            @AuthenticationPrincipal Jwt jwt,
            @PathVariable UUID pollId,
            @RequestHeader("Idempotency-Key") String idempotencyKey,
            @RequestHeader(value = HttpHeaders.IF_MATCH, required = false) String ifMatch) {
        UUID tenant = RequestTenantContext.require();
        UUID actor = GovernanceActor.userId(jwt);
        long expectedVersion = ExpectedVersion.fromIfMatch(ifMatch);
        return idempotent.run(tenant, "POST /api/v1/polls/{id}/close", idempotencyKey,
                List.of(actor, pollId, expectedVersion), PollResponse.class,
                () -> ResponseEntity.ok(PollResponse.from(polls.close(tenant, actor, pollId, expectedVersion))));
    }
}
