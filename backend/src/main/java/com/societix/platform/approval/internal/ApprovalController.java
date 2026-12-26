package com.societix.platform.approval.internal;

import com.societix.platform.approval.ApprovalDecisionType;
import com.societix.platform.approval.ApprovalEngine;
import com.societix.platform.approval.ApprovalLevelSpec;
import com.societix.platform.approval.ApprovalPolicyView;
import com.societix.platform.approval.ApprovalRound;
import com.societix.platform.idempotency.IdempotentCommands;
import com.societix.platform.tenancy.RequestTenantContext;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

/**
 * The approvals inbox, decisions on approval rounds and approval policies (SOC-114). The society is the
 * request's verified society; the acting user is the token's {@code userId} claim.
 */
@RestController
@RequestMapping("/api/v1/approvals")
public class ApprovalController {

    private static final String DECIDERS = "hasAnyRole(T(com.societix.platform.identity.domain.Role).COMMITTEE_MEMBER.name(), "
            + "T(com.societix.platform.identity.domain.Role).SECRETARY.name(), "
            + "T(com.societix.platform.identity.domain.Role).TREASURER.name())";
    private static final int MAX_SIZE = 100;

    private final ApprovalEngine engine;
    private final IdempotentCommands idempotent;

    public ApprovalController(ApprovalEngine engine, IdempotentCommands idempotent) {
        this.engine = engine;
        this.idempotent = idempotent;
    }

    /** Pending rounds across modules that the caller may still decide on, oldest first. */
    @GetMapping("/inbox")
    @PreAuthorize(DECIDERS)
    public InboxPage inbox(
            @AuthenticationPrincipal Jwt jwt,
            @RequestParam(required = false) String cursor,
            @RequestParam(defaultValue = "50") int size) {
        if (size < 1 || size > MAX_SIZE) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "size must be between 1 and " + MAX_SIZE);
        }
        Instant afterOpenedAt = null;
        UUID afterId = null;
        if (cursor != null && !cursor.isBlank()) {
            try {
                String[] parts = new String(Base64.getUrlDecoder().decode(cursor), StandardCharsets.UTF_8).split("\\|");
                afterOpenedAt = Instant.parse(parts[0]);
                afterId = UUID.fromString(parts[1]);
            } catch (RuntimeException exception) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "cursor is not valid");
            }
        }
        List<ApprovalRound> rows = engine.inbox(RequestTenantContext.require(), user(jwt), afterOpenedAt, afterId,
                size + 1);
        String next = null;
        if (rows.size() > size) {
            rows = rows.subList(0, size);
            ApprovalRound last = rows.getLast();
            next = Base64.getUrlEncoder().withoutPadding().encodeToString(
                    (last.openedAt() + "|" + last.id()).getBytes(StandardCharsets.UTF_8));
        }
        return new InboxPage(rows.stream().map(RoundResponse::from).toList(), next);
    }

    @GetMapping("/{roundId}")
    @PreAuthorize(DECIDERS + " or hasRole(T(com.societix.platform.identity.domain.Role).AUDITOR.name())")
    public RoundResponse round(@PathVariable UUID roundId) {
        return RoundResponse.from(engine.round(RequestTenantContext.require(), roundId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Approval round not found")));
    }

    /** One decision against the round version the caller saw; a stale version is 409. */
    @PostMapping("/{roundId}/decisions")
    @PreAuthorize(DECIDERS)
    public ResponseEntity<RoundResponse> decide(
            @AuthenticationPrincipal Jwt jwt,
            @PathVariable UUID roundId,
            @RequestHeader("Idempotency-Key") String idempotencyKey,
            @Valid @RequestBody DecisionRequest body) {
        UUID tenant = RequestTenantContext.require();
        UUID decider = user(jwt);
        return idempotent.run(tenant, "POST /api/v1/approvals/{id}/decisions", idempotencyKey,
                List.of(decider, roundId, body.decision().name(), body.expectedVersion(), String.valueOf(body.reason())),
                RoundResponse.class,
                () -> ResponseEntity.ok(RoundResponse.from(engine.decide(tenant, roundId, decider, body.decision(),
                        body.reason(), body.expectedVersion()))));
    }

    @GetMapping("/policies/{subjectType}")
    @PreAuthorize(DECIDERS + " or hasRole(T(com.societix.platform.identity.domain.Role).AUDITOR.name())")
    public ApprovalPolicyView policy(@PathVariable String subjectType) {
        return engine.currentPolicy(RequestTenantContext.require(), subjectType);
    }

    /** Stores a new policy version; open rounds keep the version they pinned. */
    @PutMapping("/policies/{subjectType}")
    @PreAuthorize("hasRole(T(com.societix.platform.identity.domain.Role).SECRETARY.name())")
    public ApprovalPolicyView definePolicy(
            @AuthenticationPrincipal Jwt jwt,
            @PathVariable String subjectType,
            @Valid @RequestBody PolicyRequest body) {
        return engine.definePolicy(RequestTenantContext.require(), user(jwt), subjectType, body.levels());
    }

    public record DecisionRequest(
            @NotNull ApprovalDecisionType decision,
            @NotNull Long expectedVersion,
            @Size(max = 500) String reason) {}

    /** An empty list is valid only for a subject type whose default policy is empty; the engine checks. */
    public record PolicyRequest(@NotNull @Size(max = 10) List<ApprovalLevelSpec> levels) {}

    public record InboxPage(List<RoundResponse> items, String nextCursor) {}

    public record RoundResponse(
            UUID id, String subjectType, UUID subjectId, Long amountMinor, UUID makerId, UUID policyId,
            int policyVersion, String status, int currentLevel, int finalLevel, int requiredApprovals,
            int approvalsAtLevel, String approverRole, UUID approverUserId, long version, Instant openedAt) {

        static RoundResponse from(ApprovalRound round) {
            return new RoundResponse(round.id(), round.subjectType(), round.subjectId(), round.amountMinor(),
                    round.makerId(), round.policyId(), round.policyVersion(), round.status().name(),
                    round.currentLevel(), round.finalLevel(), round.requiredApprovals(), round.approvalsAtLevel(),
                    round.approverRole() == null ? null : round.approverRole().name(), round.approverUserId(),
                    round.version(), round.openedAt());
        }
    }

    private static UUID user(Jwt jwt) {
        Object value = jwt == null ? null : jwt.getClaims().get("userId");
        try {
            return UUID.fromString(String.valueOf(value));
        } catch (IllegalArgumentException exception) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "The token has no valid userId");
        }
    }
}
