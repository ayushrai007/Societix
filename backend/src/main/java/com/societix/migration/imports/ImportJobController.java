package com.societix.migration.imports;

import com.societix.platform.tenancy.RequestTenantContext;
import com.societix.treasury.posting.PeriodRange;
import jakarta.validation.Valid;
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
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RequestPart;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.server.ResponseStatusException;

/** SOC-200 history import jobs: upload and preview, ledger mapping, and a second reviewer's commit. */
@RestController
@RequestMapping("/api/v1/imports")
public class ImportJobController {

    static final String MAKERS = "hasAnyRole(T(com.societix.platform.identity.domain.Role).TREASURER.name(), "
            + "T(com.societix.platform.identity.domain.Role).SECRETARY.name())";
    static final String READERS = "hasAnyRole(T(com.societix.platform.identity.domain.Role).TREASURER.name(), "
            + "T(com.societix.platform.identity.domain.Role).SECRETARY.name(), "
            + "T(com.societix.platform.identity.domain.Role).AUDITOR.name())";

    private final HistoryImportService imports;
    private final ImportLimits limits;

    public ImportJobController(HistoryImportService imports, ImportLimits limits) {
        this.imports = imports;
        this.limits = limits;
    }

    /**
     * {@code periods}, an optional JSON part, lists the accounting periods for earlier financial years the
     * society keeps in {@code MANUAL} mode, in date order: {@code [{"startsOn": …, "endsOn": …}]}.
     */
    @PostMapping(consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    @PreAuthorize(MAKERS)
    public ResponseEntity<ImportJobResponse> create(
            @AuthenticationPrincipal Jwt jwt,
            @RequestParam ImportKind kind,
            @RequestPart("file") MultipartFile file,
            @RequestPart(value = "periods", required = false) List<PeriodRangeRequest> periods) {
        List<PeriodRange> ranges = periods == null ? List.of() : periods.stream()
                .map(range -> range == null ? null : new PeriodRange(range.startsOn(), range.endsOn()))
                .toList();
        ImportJobResponse response = ImportJobResponse.from(
                imports.create(RequestTenantContext.require(), userId(jwt), kind, bytes(file), ranges));
        return ResponseEntity.accepted().location(URI.create("/api/v1/imports/" + response.id())).body(response);
    }

    /** One manual period listed with the upload. */
    public record PeriodRangeRequest(LocalDate startsOn, LocalDate endsOn) {}

    /** {@code openingDate}, as the commit would take it, previews the commit on that date. */
    @GetMapping("/{id}")
    @PreAuthorize(READERS)
    public ImportJobResponse get(
            @PathVariable UUID id,
            @RequestParam(required = false) Integer limit,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate openingDate) {
        return ImportJobResponse.from(imports.preview(RequestTenantContext.require(), id, limit, openingDate));
    }

    @GetMapping("/{id}/earlier-periods")
    @PreAuthorize(READERS)
    public ImportJobResponse.PageResponse<ImportJobResponse.PeriodResponse> earlierPeriods(
            @PathVariable UUID id,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate openingDate,
            @RequestParam(required = false) String cursor,
            @RequestParam(required = false) Integer limit) {
        return ImportJobResponse.periods(
                imports.earlierPeriods(RequestTenantContext.require(), id, openingDate, cursor, limit));
    }

    @GetMapping("/{id}/opening-comparison")
    @PreAuthorize(READERS)
    public ImportJobResponse.PageResponse<OpeningLine> openingComparison(
            @PathVariable UUID id,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate openingDate,
            @RequestParam(required = false) String cursor,
            @RequestParam(required = false) Integer limit) {
        return ImportJobResponse.page(
                imports.openingComparison(RequestTenantContext.require(), id, openingDate, cursor, limit));
    }

    @GetMapping("/{id}/skipped-vouchers")
    @PreAuthorize(READERS)
    public ImportJobResponse.PageResponse<SkippedVoucher> skippedVouchers(
            @PathVariable UUID id,
            @RequestParam(required = false) String cursor,
            @RequestParam(required = false) Integer limit) {
        return ImportJobResponse.page(imports.skippedVouchers(RequestTenantContext.require(), id, cursor, limit));
    }

    @GetMapping("/{id}/ledgers")
    @PreAuthorize(READERS)
    public ImportJobResponse.PageResponse<ImportJobResponse.LedgerResponse> ledgers(
            @PathVariable UUID id,
            @RequestParam(required = false) String cursor,
            @RequestParam(required = false) Integer limit) {
        return ImportJobResponse.ledgers(imports.ledgers(RequestTenantContext.require(), id, cursor, limit));
    }

    @GetMapping("/{id}/errors")
    @PreAuthorize(READERS)
    public ImportJobResponse.PageResponse<ImportJobResponse.ErrorResponse> errors(
            @PathVariable UUID id,
            @RequestParam(required = false) String cursor,
            @RequestParam(required = false) Integer limit) {
        return ImportJobResponse.errors(imports.errors(RequestTenantContext.require(), id, cursor, limit));
    }

    @PutMapping("/{id}/mappings")
    @PreAuthorize(MAKERS)
    public ImportJobResponse putMappings(@PathVariable UUID id, @Valid @RequestBody PutMappingsRequest body) {
        return ImportJobResponse.from(imports.map(
                RequestTenantContext.require(), id, body.expectedVersion(),
                body.mappings().stream().map(PutMappingsRequest.Item::toMapping).toList()));
    }

    /** The file is not stored yet (SOC-52), so the commit takes it again and checks its SHA-256. */
    @PostMapping(path = "/{id}/commit", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    @PreAuthorize(MAKERS)
    public ImportJobResponse commit(
            @AuthenticationPrincipal Jwt jwt,
            @PathVariable UUID id,
            @RequestParam long expectedVersion,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate openingDate,
            @RequestPart("file") MultipartFile file) {
        return ImportJobResponse.from(imports.commit(
                RequestTenantContext.require(), userId(jwt), id, expectedVersion, bytes(file), openingDate));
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
