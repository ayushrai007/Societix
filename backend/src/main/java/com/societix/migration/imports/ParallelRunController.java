package com.societix.migration.imports;

import com.societix.platform.idempotency.IdempotentCommands;
import com.societix.platform.tenancy.RequestTenantContext;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.AccessDeniedException;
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
import org.springframework.web.bind.annotation.RequestPart;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.server.ResponseStatusException;

/**
 * SOC-203 parallel run before switching over. The treasurer starts it, uploads the old system's figures and
 * switches over; the committee readers of the ledger reports may read it, as for SOC-202's verification.
 */
@RestController
@RequestMapping("/api/v1/parallel-runs")
public class ParallelRunController {

    private static final String TREASURER = ImportVerificationController.TREASURER;
    private static final String READERS = ImportVerificationController.READERS;

    private final ParallelRunService service;
    private final IdempotentCommands idempotent;
    private final ImportLimits limits;

    public ParallelRunController(ParallelRunService service, IdempotentCommands idempotent, ImportLimits limits) {
        this.service = service;
        this.idempotent = idempotent;
        this.limits = limits;
    }

    /** {@code endsOn} is optional: without it the run lasts 30 days from its first day. */
    public record StartRequest(LocalDate endsOn) {}

    public record EndDateRequest(@NotNull Long expectedVersion, @NotNull LocalDate endsOn) {}

    public record SwitchOverRequest(@NotNull Long expectedVersion) {}

    @PostMapping
    @PreAuthorize(TREASURER)
    public ResponseEntity<ParallelRunResponse> start(
            @AuthenticationPrincipal Jwt jwt,
            @RequestHeader("Idempotency-Key") String idempotencyKey,
            @RequestBody(required = false) StartRequest body) {
        UUID society = RequestTenantContext.require();
        UUID user = userId(jwt);
        StartRequest request = body == null ? new StartRequest(null) : body;
        return idempotent.run(society, "POST /api/v1/parallel-runs", idempotencyKey, List.of(user, request),
                ParallelRunResponse.class, () -> {
                    ParallelRunResponse response =
                            ParallelRunResponse.from(service.start(society, user, request.endsOn()));
                    return ResponseEntity.created(URI.create("/api/v1/parallel-runs/" + response.id())).body(response);
                });
    }

    @GetMapping
    @PreAuthorize(READERS)
    public ImportJobResponse.PageResponse<ParallelRunResponse> list(
            @RequestParam(required = false) String cursor, @RequestParam(required = false) Integer limit) {
        ParallelRunService.Page<ParallelRun> page = service.runs(RequestTenantContext.require(), cursor, limit);
        return new ImportJobResponse.PageResponse<>(
                page.items().stream().map(ParallelRunResponse::from).toList(), page.nextCursor());
    }

    @GetMapping("/{id}")
    @PreAuthorize(READERS)
    public ParallelRunResponse get(@PathVariable UUID id) {
        return ParallelRunResponse.from(service.run(RequestTenantContext.require(), id));
    }

    @PutMapping("/{id}/end-date")
    @PreAuthorize(TREASURER)
    public ResponseEntity<ParallelRunResponse> changeEndDate(
            @AuthenticationPrincipal Jwt jwt,
            @PathVariable UUID id,
            @RequestHeader("Idempotency-Key") String idempotencyKey,
            @Valid @RequestBody EndDateRequest body) {
        UUID society = RequestTenantContext.require();
        UUID user = userId(jwt);
        return idempotent.run(society, "PUT /api/v1/parallel-runs/{id}/end-date", idempotencyKey,
                List.of(user, id, body), ParallelRunResponse.class,
                () -> ResponseEntity.ok(ParallelRunResponse.from(
                        service.changeEndDate(society, id, body.expectedVersion(), body.endsOn()))));
    }

    /**
     * Compares the old system's export or trial balance with Societix from the run's first day through
     * {@code through}. The file is read, compared and dropped: nothing is stored but the lines, and nothing
     * is posted.
     */
    @PostMapping(path = "/{id}/comparisons", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    @PreAuthorize(TREASURER)
    public ResponseEntity<ParallelRunResponse.ComparisonResponse> compare(
            @AuthenticationPrincipal Jwt jwt,
            @PathVariable UUID id,
            @RequestHeader("Idempotency-Key") String idempotencyKey,
            @RequestParam ParallelSourceKind kind,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate through,
            @RequestPart("file") MultipartFile file) {
        UUID society = RequestTenantContext.require();
        UUID user = userId(jwt);
        byte[] bytes = bytes(file);
        return idempotent.run(society, "POST /api/v1/parallel-runs/{id}/comparisons", idempotencyKey,
                List.of(user, id, kind, String.valueOf(through), HistoryImportService.sha256(bytes)),
                ParallelRunResponse.ComparisonResponse.class, () -> {
                    ParallelRunResponse.ComparisonResponse response = ParallelRunResponse.ComparisonResponse.from(
                            service.compare(society, user, id, kind, bytes, through));
                    return ResponseEntity.created(URI.create(
                            "/api/v1/parallel-runs/" + id + "/comparisons/" + response.id())).body(response);
                });
    }

    @GetMapping("/{id}/comparisons")
    @PreAuthorize(READERS)
    public ImportJobResponse.PageResponse<ParallelRunResponse.ComparisonResponse> comparisons(
            @PathVariable UUID id,
            @RequestParam(required = false) String cursor,
            @RequestParam(required = false) Integer limit) {
        ParallelRunService.Page<ParallelComparison> page =
                service.comparisons(RequestTenantContext.require(), id, cursor, limit);
        return new ImportJobResponse.PageResponse<>(
                page.items().stream().map(ParallelRunResponse.ComparisonResponse::from).toList(), page.nextCursor());
    }

    @GetMapping("/{id}/comparisons/{comparisonId}")
    @PreAuthorize(READERS)
    public ParallelRunResponse.ComparisonResponse comparison(@PathVariable UUID id, @PathVariable UUID comparisonId) {
        return ParallelRunResponse.ComparisonResponse.from(
                service.comparison(RequestTenantContext.require(), id, comparisonId));
    }

    @GetMapping("/{id}/comparisons/{comparisonId}/lines")
    @PreAuthorize(READERS)
    public ImportJobResponse.PageResponse<ParallelRunResponse.LineResponse> lines(
            @PathVariable UUID id,
            @PathVariable UUID comparisonId,
            @RequestParam(required = false) VerificationCalculator.LineStatus status,
            @RequestParam(required = false) String cursor,
            @RequestParam(required = false) Integer limit) {
        ParallelRunService.Page<ParallelComparisonLine> page =
                service.lines(RequestTenantContext.require(), id, comparisonId, status, cursor, limit);
        return new ImportJobResponse.PageResponse<>(
                page.items().stream().map(ParallelRunResponse.LineResponse::from).toList(), page.nextCursor());
    }

    /** Records the switch-over date once the latest comparison is clean and covers the whole run. */
    @PostMapping("/{id}/switch-over")
    @PreAuthorize(TREASURER)
    public ResponseEntity<ParallelRunResponse> switchOver(
            @AuthenticationPrincipal Jwt jwt,
            @PathVariable UUID id,
            @RequestHeader("Idempotency-Key") String idempotencyKey,
            @Valid @RequestBody SwitchOverRequest body) {
        UUID society = RequestTenantContext.require();
        UUID user = userId(jwt);
        return idempotent.run(society, "POST /api/v1/parallel-runs/{id}/switch-over", idempotencyKey,
                List.of(user, id, body), ParallelRunResponse.class,
                () -> ResponseEntity.ok(ParallelRunResponse.from(
                        service.switchOver(society, user, id, body.expectedVersion()))));
    }

    private byte[] bytes(MultipartFile file) {
        if (file.getSize() > limits.maxFileBytes()) {
            throw new ResponseStatusException(HttpStatus.CONTENT_TOO_LARGE,
                    "The file is larger than " + limits.maxFileBytes() + " bytes");
        }
        try {
            return file.getBytes();
        } catch (IOException exception) {
            throw new UncheckedIOException(exception);
        }
    }

    private static UUID userId(Jwt jwt) {
        try {
            return UUID.fromString(jwt.getClaimAsString("userId"));
        } catch (IllegalArgumentException | NullPointerException exception) {
            throw new AccessDeniedException("A valid society user is required");
        }
    }
}
