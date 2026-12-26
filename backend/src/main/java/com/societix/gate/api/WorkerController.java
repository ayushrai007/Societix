package com.societix.gate.api;

import com.societix.gate.internal.TooManyPasscodeAttemptsException;
import com.societix.gate.internal.WorkerPasscodeThrottle;
import com.societix.gate.internal.Workers;
import com.societix.gate.internal.Workers.Assignment;
import com.societix.gate.internal.Workers.Entry;
import com.societix.gate.internal.Workers.EntryResult;
import com.societix.gate.internal.Workers.IssuedPasscode;
import com.societix.gate.internal.Workers.Kind;
import com.societix.gate.internal.Workers.NewWorker;
import com.societix.gate.internal.Workers.RevealedPhone;
import com.societix.gate.internal.Workers.Worker;
import com.societix.platform.error.ProblemCode;
import com.societix.platform.error.ProblemResponse;
import com.societix.platform.idempotency.IdempotentCommands;
import com.societix.platform.identity.domain.Role;
import com.societix.platform.paging.CursorPage;
import com.societix.platform.paging.Cursors;
import com.societix.platform.tenancy.RequestTenantContext;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import java.net.URI;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.ExceptionHandler;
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

/** Workers and their gate entries (SOC-125), in the request's verified society. */
@RestController
@RequestMapping("/api/v1")
public class WorkerController {

    private static final String COMMITTEE = "hasAnyRole('SECRETARY', 'TREASURER', 'COMMITTEE_MEMBER')";
    private static final String COMMITTEE_OR_AUDITOR = "hasAnyRole('SECRETARY', 'TREASURER', 'COMMITTEE_MEMBER', 'AUDITOR')";
    private static final String READERS = "hasAnyRole('OWNER', 'TENANT', 'SECRETARY', 'TREASURER', 'COMMITTEE_MEMBER', 'AUDITOR')";
    private static final String MEMBERS = "hasAnyRole('OWNER', 'TENANT', 'SECRETARY', 'TREASURER', 'COMMITTEE_MEMBER')";

    private final Workers workers;
    private final IdempotentCommands idempotent;
    private final WorkerPasscodeThrottle throttle;

    public WorkerController(Workers workers, IdempotentCommands idempotent, WorkerPasscodeThrottle throttle) {
        this.workers = workers;
        this.idempotent = idempotent;
        this.throttle = throttle;
    }

    @PostMapping("/workers")
    @PreAuthorize(MEMBERS)
    public ResponseEntity<Worker> add(@AuthenticationPrincipal Jwt jwt, Authentication authentication,
            @RequestHeader("Idempotency-Key") String idempotencyKey, @Valid @RequestBody NewWorkerRequest request) {
        UUID tenant = RequestTenantContext.require();
        UUID actor = actor(jwt);
        return idempotent.run(tenant, "POST /api/v1/workers", idempotencyKey, List.of(actor, request), Worker.class,
                () -> {
                    Worker worker = workers.add(tenant, actor, committee(authentication), new NewWorker(request.kind(),
                            request.displayName(), request.phone(), request.unitId()));
                    return ResponseEntity.created(URI.create("/api/v1/workers/" + worker.id())).body(worker);
                });
    }

    @GetMapping("/workers")
    @PreAuthorize(COMMITTEE_OR_AUDITOR)
    public Items<Worker> all() {
        return new Items<>(workers.all(RequestTenantContext.require()));
    }

    /** The committee and the auditor read any worker; a resident reads one assigned to a unit they live in. */
    @GetMapping("/workers/{workerId}")
    @PreAuthorize(READERS)
    public Worker one(@AuthenticationPrincipal Jwt jwt, Authentication authentication, @PathVariable UUID workerId) {
        UUID tenant = RequestTenantContext.require();
        return committee(authentication) || has(authentication, Role.AUDITOR)
                ? workers.one(tenant, workerId)
                : workers.oneOfMine(tenant, actor(jwt), workerId);
    }

    /** The full number, for a stated purpose that goes into the access log, as for a member's number (SOC-142). */
    @PostMapping("/workers/{workerId}/phone-reveal")
    @PreAuthorize("hasRole('SECRETARY')")
    public RevealedPhone revealPhone(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID workerId,
                                     @Valid @RequestBody PhoneRevealRequest request) {
        return workers.revealPhone(RequestTenantContext.require(), actor(jwt), workerId, request.purpose());
    }

    @GetMapping("/me/workers")
    @PreAuthorize(MEMBERS)
    public Items<Worker> mine(@AuthenticationPrincipal Jwt jwt) {
        return new Items<>(workers.mine(RequestTenantContext.require(), actor(jwt)));
    }

    @PostMapping("/workers/{workerId}/decision")
    @PreAuthorize(COMMITTEE)
    public Worker decide(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID workerId,
                         @Valid @RequestBody DecisionRequest request) {
        return workers.decide(RequestTenantContext.require(), actor(jwt), workerId,
                request.decision() == WorkerDecision.APPROVED);
    }

    @PostMapping("/workers/{workerId}/deactivate")
    @PreAuthorize(COMMITTEE)
    public Worker deactivate(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID workerId) {
        return workers.deactivate(RequestTenantContext.require(), actor(jwt), workerId);
    }

    /** Answers 200, not 201: an assignment is read as part of its worker and has no address of its own. */
    @PostMapping("/workers/{workerId}/assignments")
    @PreAuthorize(MEMBERS)
    public Assignment assign(@AuthenticationPrincipal Jwt jwt, Authentication authentication,
            @PathVariable UUID workerId, @Valid @RequestBody AssignmentRequest request) {
        return workers.assign(RequestTenantContext.require(), actor(jwt), committee(authentication), workerId,
                request.unitId());
    }

    @DeleteMapping("/workers/{workerId}/assignments/{assignmentId}")
    @PreAuthorize(MEMBERS)
    public ResponseEntity<Void> removeAssignment(@AuthenticationPrincipal Jwt jwt, Authentication authentication,
            @PathVariable UUID workerId, @PathVariable UUID assignmentId) {
        workers.removeAssignment(RequestTenantContext.require(), actor(jwt), committee(authentication), workerId,
                assignmentId);
        return ResponseEntity.noContent().build();
    }

    @PostMapping("/workers/{workerId}/passcode")
    @PreAuthorize(COMMITTEE)
    public IssuedPasscode issuePasscode(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID workerId) {
        return workers.issuePasscode(RequestTenantContext.require(), actor(jwt), workerId);
    }

    @GetMapping("/workers/{workerId}/entries")
    @PreAuthorize(COMMITTEE_OR_AUDITOR)
    public CursorPage<Entry> entries(@PathVariable UUID workerId, @RequestParam(required = false) Instant from,
                                     @RequestParam(required = false) Instant to,
                                     @RequestParam(required = false) String cursor,
                                     @RequestParam(required = false) Integer limit) {
        return workers.entries(RequestTenantContext.require(), workerId, from, to, cursor, Cursors.limit(limit));
    }

    /**
     * A passcode entry under an id the tablet chose, so a retry returns the same entry. Wrong
     * passcodes are limited before any gate work starts.
     */
    @PutMapping("/gate/worker-entries/{entryId}")
    @PreAuthorize("hasRole('GUARD')")
    public EntryResult enter(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID entryId,
                             @Valid @RequestBody EntryRequest request) {
        UUID tenant = RequestTenantContext.require();
        UUID guard = actor(jwt);
        return throttle.attempt(tenant, guard, request.deviceId(), () -> workers.enter(tenant, guard, entryId,
                request.deviceId(), request.deviceKey(), request.passcode()));
    }

    @ExceptionHandler(TooManyPasscodeAttemptsException.class)
    ResponseEntity<ProblemResponse> tooManyAttempts(TooManyPasscodeAttemptsException exception,
                                                    HttpServletRequest request) {
        ResponseEntity<ProblemResponse> problem = ProblemResponse.entity(ProblemCode.RATE_LIMITED, null, null,
                exception.getMessage(), request);
        return ResponseEntity.status(problem.getStatusCode()).headers(problem.getHeaders())
                .header(HttpHeaders.RETRY_AFTER, Long.toString(Math.max(1, exception.retryAfter().toSeconds())))
                .body(problem.getBody());
    }

    @PostMapping("/gate/worker-entries/{entryId}/exit")
    @PreAuthorize("hasRole('GUARD')")
    public EntryResult exit(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID entryId) {
        EntryResult result = workers.exit(RequestTenantContext.require(), actor(jwt), entryId);
        if (result.entry().expiredAt() != null) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "This entry expired without a recorded exit");
        }
        return result;
    }

    private static UUID actor(Jwt jwt) {
        return UUID.fromString(jwt.getClaimAsString("userId"));
    }

    private static boolean committee(Authentication authentication) {
        return Role.COMMITTEE_ROLES.stream().anyMatch(role -> has(authentication, role));
    }

    private static boolean has(Authentication authentication, Role role) {
        return authentication.getAuthorities().stream()
                .anyMatch(authority -> role.authority().equals(authority.getAuthority()));
    }

    public enum WorkerDecision { APPROVED, REJECTED }

    public record NewWorkerRequest(@NotNull Kind kind, @NotBlank @Size(max = 80) String displayName,
                                   @Size(max = 16) String phone, UUID unitId) {}

    /** Why the full number is needed. It is stored in the access log. */
    public record PhoneRevealRequest(@NotBlank @Size(max = 200) String purpose) {}

    public record DecisionRequest(@NotNull WorkerDecision decision) {}

    public record AssignmentRequest(@NotNull UUID unitId) {}

    public record EntryRequest(@NotNull UUID deviceId, @NotBlank @Pattern(regexp = "[0-9a-f]{64}") String deviceKey,
                               @NotBlank @Pattern(regexp = "\\d{6}") String passcode) {}

    public record Items<T>(List<T> items) {}
}
