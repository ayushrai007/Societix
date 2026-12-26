package com.societix.migration.imports;

import com.societix.platform.idempotency.IdempotentCommands;
import com.societix.platform.tenancy.RequestTenantContext;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.util.List;
import java.util.UUID;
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
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RequestPart;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.server.ResponseStatusException;

/**
 * SOC-202 balance verification of a committed import. The treasurer runs it and may accept a mismatched
 * run with a reason, with the sign-offs the society's policy asks for; the committee readers of the ledger
 * reports may read the results.
 */
@RestController
@RequestMapping("/api/v1/imports/{id}/verifications")
public class ImportVerificationController {

    static final String TREASURER = "hasRole(T(com.societix.platform.identity.domain.Role).TREASURER.name())";
    /** The same readers as the ledger reports: the lines are account totals, not source rows. */
    static final String READERS = "hasAnyRole(T(com.societix.platform.identity.domain.Role).TREASURER.name(), "
            + "T(com.societix.platform.identity.domain.Role).SECRETARY.name(), "
            + "T(com.societix.platform.identity.domain.Role).AUDITOR.name(), "
            + "T(com.societix.platform.identity.domain.Role).ACCOUNTANT.name())";

    private final ImportVerificationService verifications;
    private final IdempotentCommands idempotent;
    private final ImportLimits limits;

    public ImportVerificationController(
            ImportVerificationService verifications, IdempotentCommands idempotent, ImportLimits limits) {
        this.verifications = verifications;
        this.idempotent = idempotent;
        this.limits = limits;
    }

    public record AcceptRequest(@NotNull Long expectedVersion, @NotBlank @Size(max = 1000) String reason) {}

    /** The file is not stored yet (SOC-52), so a run takes the committed file again and checks its SHA-256. */
    @PostMapping(consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    @PreAuthorize(TREASURER)
    public ResponseEntity<ImportVerificationResponse> verify(
            @AuthenticationPrincipal Jwt jwt,
            @PathVariable UUID id,
            @RequestHeader("Idempotency-Key") String idempotencyKey,
            @RequestPart("file") MultipartFile file) {
        UUID society = RequestTenantContext.require();
        UUID user = userId(jwt);
        byte[] bytes = bytes(file);
        return idempotent.run(society, "POST /api/v1/imports/{id}/verifications", idempotencyKey,
                List.of(user, id, HistoryImportService.sha256(bytes)), ImportVerificationResponse.class, () -> {
                    ImportVerificationResponse response =
                            ImportVerificationResponse.from(verifications.verify(society, user, id, bytes));
                    return ResponseEntity.created(URI.create("/api/v1/imports/" + id + "/verifications/" + response.id()))
                            .body(response);
                });
    }

    @GetMapping
    @PreAuthorize(READERS)
    public ImportJobResponse.PageResponse<ImportVerificationResponse> list(
            @PathVariable UUID id,
            @RequestParam(required = false) String cursor,
            @RequestParam(required = false) Integer limit) {
        ImportVerificationService.Page<ImportVerificationService.RunView> page =
                verifications.runs(RequestTenantContext.require(), id, cursor, limit);
        return new ImportJobResponse.PageResponse<>(
                page.items().stream().map(ImportVerificationResponse::from).toList(), page.nextCursor());
    }

    @GetMapping("/{runId}")
    @PreAuthorize(READERS)
    public ImportVerificationResponse get(@PathVariable UUID id, @PathVariable UUID runId) {
        return ImportVerificationResponse.from(verifications.run(RequestTenantContext.require(), id, runId));
    }

    @GetMapping("/{runId}/lines")
    @PreAuthorize(READERS)
    public ImportJobResponse.PageResponse<ImportVerificationResponse.LineResponse> lines(
            @PathVariable UUID id,
            @PathVariable UUID runId,
            @RequestParam(required = false) VerificationCalculator.LineStatus status,
            @RequestParam(required = false) String cursor,
            @RequestParam(required = false) Integer limit) {
        ImportVerificationService.Page<VerificationLine> page =
                verifications.lines(RequestTenantContext.require(), id, runId, status, cursor, limit);
        return new ImportJobResponse.PageResponse<>(
                page.items().stream().map(ImportVerificationResponse.LineResponse::from).toList(), page.nextCursor());
    }

    /**
     * Accepts the latest mismatched run's differences with a reason ({@code 200}), or, when the society's
     * sign-off policy needs others too, opens the sign-off round and answers {@code 202} with the run still
     * {@code MISMATCHED}. The lines stay as they are.
     */
    @PostMapping("/{runId}/accept")
    @PreAuthorize(TREASURER)
    public ResponseEntity<ImportVerificationResponse> accept(
            @AuthenticationPrincipal Jwt jwt,
            @PathVariable UUID id,
            @PathVariable UUID runId,
            @RequestHeader("Idempotency-Key") String idempotencyKey,
            @Valid @RequestBody AcceptRequest body) {
        UUID society = RequestTenantContext.require();
        UUID user = userId(jwt);
        return idempotent.run(society, "POST /api/v1/imports/{id}/verifications/{runId}/accept", idempotencyKey,
                List.of(user, id, runId, body), ImportVerificationResponse.class,
                () -> {
                    ImportVerificationResponse response = ImportVerificationResponse.from(verifications.accept(
                            society, user, id, runId, body.expectedVersion(), body.reason()));
                    return ResponseEntity.status(response.status() == VerificationRun.Status.ACCEPTED
                            ? HttpStatus.OK : HttpStatus.ACCEPTED).body(response);
                });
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
