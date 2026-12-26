package com.societix.platform.reports.internal;

import com.societix.platform.files.StoredFiles.DownloadGrant;
import com.societix.platform.idempotency.IdempotentCommands;
import com.societix.platform.identity.domain.Role;
import com.societix.platform.reports.ReportFormat;
import com.societix.platform.reports.internal.ReportRuns.Run;
import com.societix.platform.tenancy.RequestTenantContext;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.net.URI;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** Report runs (SOC-25) in the request's verified society. */
@RestController
@RequestMapping(ReportRunController.ENDPOINT)
class ReportRunController {

    static final String ENDPOINT = "/api/v1/report-runs";
    /**
     * Every role that some report allows. Each report's own roles are checked again in
     * {@link ReportRuns}; widen this when a report for another role is added.
     */
    private static final String REPORT_ROLES = "hasAnyRole('TREASURER', 'SECRETARY', 'AUDITOR', 'ACCOUNTANT')";

    private final ReportRuns runs;
    private final IdempotentCommands idempotent;

    ReportRunController(ReportRuns runs, IdempotentCommands idempotent) {
        this.runs = runs;
        this.idempotent = idempotent;
    }

    /** Accepts a run and answers at once with its status link; the file is prepared in the background. */
    @PostMapping
    @PreAuthorize(REPORT_ROLES)
    ResponseEntity<RunResponse> request(@AuthenticationPrincipal Jwt jwt, Authentication authentication,
            @RequestHeader("Idempotency-Key") String idempotencyKey, @Valid @RequestBody RunRequest request) {
        UUID tenant = RequestTenantContext.require();
        UUID actor = actor(jwt);
        return idempotent.run(tenant, "POST /api/v1/report-runs", idempotencyKey, List.of(actor, request),
                RunResponse.class, () -> {
                    Run run = runs.request(tenant, actor, roles(authentication), request.reportType(), request.format(),
                            request.parameters());
                    return ResponseEntity.accepted().location(URI.create(ENDPOINT + "/" + run.id())).body(RunResponse.of(run));
                });
    }

    /** The report types the caller's roles may run. */
    @GetMapping("/types")
    @PreAuthorize(REPORT_ROLES)
    Types types(Authentication authentication) {
        return new Types(runs.typesFor(roles(authentication)));
    }

    @GetMapping("/{runId}")
    @PreAuthorize(REPORT_ROLES)
    RunResponse get(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID runId) {
        return RunResponse.of(runs.get(RequestTenantContext.require(), actor(jwt), runId));
    }

    /** A link valid for five minutes. Each one issued is written to the access log. */
    @GetMapping("/{runId}/download")
    @PreAuthorize(REPORT_ROLES)
    DownloadGrant download(@AuthenticationPrincipal Jwt jwt, Authentication authentication, @PathVariable UUID runId) {
        return runs.download(RequestTenantContext.require(), actor(jwt), roles(authentication), runId);
    }

    private static UUID actor(Jwt jwt) {
        return UUID.fromString(jwt.getClaimAsString("userId"));
    }

    private static Set<Role> roles(Authentication authentication) {
        Set<String> authorities = authentication.getAuthorities().stream()
                .map(GrantedAuthority::getAuthority).collect(Collectors.toSet());
        return Arrays.stream(Role.values()).filter(role -> authorities.contains(role.authority()))
                .collect(Collectors.toUnmodifiableSet());
    }

    record RunRequest(@NotBlank @Size(max = 40) String reportType, @NotNull ReportFormat format,
                      @Size(max = 10) Map<@Size(max = 40) String, @NotNull @Size(max = 200) String> parameters) {}

    record Types(List<String> items) {}

    /** {@code downloadLink} is filled only while the run is READY. */
    record RunResponse(UUID id, String reportType, ReportFormat format, Map<String, String> parameters, String status,
                       int attempt, Instant asOf, Instant createdAt, Instant finishedAt, Instant expiresAt,
                       String fileSha256, String errorCode, String statusLink, String downloadLink) {

        static RunResponse of(Run run) {
            String link = ENDPOINT + "/" + run.id();
            return new RunResponse(run.id(), run.reportType(), run.format(), run.parameters(), run.status().name(),
                    run.attempt(), run.asOf(), run.createdAt(), run.finishedAt(), run.expiresAt(), run.fileSha256(),
                    run.errorCode(), link, run.status() == ReportRuns.Status.READY ? link + "/download" : null);
        }
    }
}
