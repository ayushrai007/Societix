package com.societix.treasury.api;

import com.societix.platform.files.StoredFiles;
import com.societix.platform.idempotency.IdempotentCommands;
import com.societix.platform.tenancy.RequestTenantContext;
import com.societix.treasury.domain.PayoutAuthorizationException;
import com.societix.treasury.domain.ProcurementException;
import com.societix.treasury.domain.PurchaseRequest;
import com.societix.treasury.domain.PurchaseRequestKind;
import com.societix.treasury.domain.PurchaseRequestPriority;
import com.societix.treasury.domain.PurchaseRequestRevision;
import com.societix.treasury.domain.PurchaseRequestStatus;
import com.societix.treasury.domain.Quotation;
import com.societix.treasury.domain.QuotationStatus;
import com.societix.treasury.internal.PurchaseRequestService;
import com.societix.treasury.internal.QuotationService;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.PositiveOrZero;
import jakarta.validation.constraints.Size;
import java.math.BigDecimal;
import java.net.URI;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;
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
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Purchase requests and vendor quotations (SOC-115 part 1). Makers raise a request, record quotations
 * and submit it; approval runs through the approvals inbox (SOC-114, subject {@code PURCHASE_REQUEST}).
 * See docs/api/procurement.md.
 */
@RestController
public class PurchaseRequestController {

    private static final String MAKERS = "hasAnyRole('TREASURER', 'SECRETARY', 'ACCOUNTANT')";
    private static final String READERS =
            "hasAnyRole('TREASURER', 'SECRETARY', 'ACCOUNTANT', 'COMMITTEE_MEMBER', 'AUDITOR')";
    private static final int MAX_SIZE = 100;

    private final PurchaseRequestService requests;
    private final QuotationService quotations;
    private final IdempotentCommands idempotent;
    private final JsonMapper jsonMapper;

    public PurchaseRequestController(PurchaseRequestService requests, QuotationService quotations,
            IdempotentCommands idempotent, JsonMapper jsonMapper) {
        this.requests = requests;
        this.quotations = quotations;
        this.idempotent = idempotent;
        this.jsonMapper = jsonMapper;
    }

    // ---- request bodies --------------------------------------------------------------------------------

    /** {@code id} keeps a current line (and the quotations pricing it); leave it empty for a new line. */
    public record RequestLine(
            UUID id,
            @NotBlank @Size(max = 500) String description,
            @NotNull @Positive BigDecimal qty,
            @NotBlank @Size(max = 20) String uom,
            @PositiveOrZero long estRateMinor,
            @Pattern(regexp = "^[0-9]{4,8}$") String hsnSac) {}

    public record RaiseRequest(
            @NotBlank @Size(max = 200) String title,
            @NotNull PurchaseRequestKind kind,
            @NotNull PurchaseRequestPriority priority,
            LocalDate neededBy,
            @Size(max = 2000) String description,
            @NotEmpty @Size(max = 100) List<@Valid @NotNull RequestLine> lines) {

        PurchaseRequestService.RequestDetails details() {
            return new PurchaseRequestService.RequestDetails(title, kind, priority, neededBy, description,
                    lines.stream().map(line -> new PurchaseRequestService.LineDetails(line.id(), line.description(),
                            line.qty(), line.uom(), line.estRateMinor(), line.hsnSac())).toList());
        }
    }

    public record UpdateRequest(
            @NotNull Long expectedVersion,
            @NotBlank @Size(max = 200) String title,
            @NotNull PurchaseRequestKind kind,
            @NotNull PurchaseRequestPriority priority,
            LocalDate neededBy,
            @Size(max = 2000) String description,
            @NotEmpty @Size(max = 100) List<@Valid @NotNull RequestLine> lines) {

        RaiseRequest body() {
            return new RaiseRequest(title, kind, priority, neededBy, description, lines);
        }
    }

    /** The request line priced is named by {@code requestLineId} or by its current {@code requestLineNo}. */
    public record QuotationLine(
            UUID requestLineId,
            @Positive @jakarta.validation.constraints.Max(100) Integer requestLineNo,
            @NotBlank @Size(max = 500) String description,
            @Pattern(regexp = "^[0-9]{4,8}$") String hsnSac,
            @NotNull @Positive BigDecimal qty,
            @NotBlank @Size(max = 20) String uom,
            @PositiveOrZero long rateMinor,
            @PositiveOrZero long discountMinor,
            @PositiveOrZero long cgstMinor,
            @PositiveOrZero long sgstMinor,
            @PositiveOrZero long igstMinor) {}

    public record RecordQuotation(
            @NotNull UUID vendorId,
            @Size(max = 100) String vendorQuoteRef,
            @NotNull LocalDate quoteDate,
            LocalDate validUntil,
            @Size(max = 500) String paymentTerms,
            @Size(max = 500) String deliveryTerms,
            UUID documentId,
            @NotEmpty @Size(max = 100) List<@Valid @NotNull QuotationLine> lines) {

        QuotationService.QuotationDetails details() {
            return QuotationTerms.details(vendorQuoteRef, quoteDate, validUntil, paymentTerms, deliveryTerms,
                    documentId, lines);
        }
    }

    public record UpdateQuotation(
            @NotNull Long expectedVersion,
            @Size(max = 100) String vendorQuoteRef,
            @NotNull LocalDate quoteDate,
            LocalDate validUntil,
            @Size(max = 500) String paymentTerms,
            @Size(max = 500) String deliveryTerms,
            UUID documentId,
            @NotEmpty @Size(max = 100) List<@Valid @NotNull QuotationLine> lines) {

        QuotationService.QuotationDetails details() {
            return QuotationTerms.details(vendorQuoteRef, quoteDate, validUntil, paymentTerms, deliveryTerms,
                    documentId, lines);
        }
    }

    public record ChangeQuotationStatus(@NotNull QuotationStatus status, @NotNull Long expectedVersion) {}

    public record ReconfirmQuotation(@NotNull Long expectedVersion) {}

    public record SubmitRequest(@NotNull Long expectedVersion) {}

    public record CancelRequest(@NotNull Long expectedVersion, @NotBlank @Size(max = 500) String reason) {}

    private static final class QuotationTerms {
        static QuotationService.QuotationDetails details(String ref, LocalDate quoteDate, LocalDate validUntil,
                String paymentTerms, String deliveryTerms, UUID documentId, List<QuotationLine> lines) {
            return new QuotationService.QuotationDetails(ref, quoteDate, validUntil, paymentTerms, deliveryTerms,
                    documentId, lines.stream().map(line -> new QuotationService.LineDetails(line.requestLineId(),
                            line.requestLineNo(),
                            line.description(), line.hsnSac(), line.qty(), line.uom(), line.rateMinor(),
                            line.discountMinor(), line.cgstMinor(), line.sgstMinor(), line.igstMinor())).toList());
        }
    }

    // ---- responses ---------------------------------------------------------------------------------------

    public record LineResponse(
            UUID id,
            int lineNo, String description, BigDecimal qty, String uom, long estRateMinor, long estAmountMinor,
            String hsnSac) {}

    public record RevisionSummary(
            int revision, String outcome, long amountMinor, UUID selectedQuotationId, UUID approvalRoundId,
            int policyVersion, UUID submittedBy, Instant submittedAt, UUID decidedBy, Instant decidedAt,
            String decisionReason) {

        static RevisionSummary from(PurchaseRequestRevision revision) {
            return new RevisionSummary(revision.revision(), revision.outcome().name(), revision.amountMinor(),
                    revision.selectedQuotationId(), revision.approvalRoundId(), revision.policyVersion(),
                    revision.submittedBy(), revision.submittedAt(), revision.decidedBy(), revision.decidedAt(),
                    revision.decisionReason());
        }
    }

    public record PurchaseRequestResponse(
            UUID id,
            int number,
            String title,
            PurchaseRequestKind kind,
            PurchaseRequestPriority priority,
            LocalDate neededBy,
            String description,
            long estimatedMinor,
            PurchaseRequestStatus status,
            int revision,
            UUID createdBy,
            Instant createdAt,
            UUID cancelledBy,
            Instant cancelledAt,
            String cancelReason,
            long version,
            List<LineResponse> lines,
            List<RevisionSummary> revisions) {

        static PurchaseRequestResponse from(PurchaseRequest request, List<PurchaseRequestRevision> revisions) {
            return new PurchaseRequestResponse(request.id(), request.number(), request.title(), request.kind(),
                    request.priority(), request.neededBy(), request.description(), request.estimatedMinor(),
                    request.status(), request.revision(), request.createdBy(), request.createdAt(),
                    request.cancelledBy(), request.cancelledAt(), request.cancelReason(), request.version(),
                    request.lines().stream().map(line -> new LineResponse(line.id(), line.lineNo(), line.description(),
                            line.qty(), line.uom(), line.estRateMinor(), line.estAmountMinor(), line.hsnSac()))
                            .toList(),
                    revisions == null ? List.of() : revisions.stream().map(RevisionSummary::from).toList());
        }
    }

    public record PurchaseRequestPage(List<PurchaseRequestResponse> items, int page, int size) {}

    public record QuotationResponse(
            UUID id,
            UUID requestId,
            UUID vendorId,
            String vendorName,
            String vendorQuoteRef,
            LocalDate quoteDate,
            LocalDate validUntil,
            String paymentTerms,
            String deliveryTerms,
            UUID documentId,
            long amountMinor,
            long gstMinor,
            long totalMinor,
            QuotationStatus status,
            boolean needsReconfirmation,
            UUID recordedBy,
            Instant createdAt,
            long version,
            List<Quotation.Line> lines) {

        static QuotationResponse from(Quotation quotation) {
            return new QuotationResponse(quotation.id(), quotation.requestId(), quotation.vendorId(),
                    quotation.vendorName(), quotation.vendorQuoteRef(), quotation.quoteDate(), quotation.validUntil(),
                    quotation.paymentTerms(), quotation.deliveryTerms(), quotation.documentId(),
                    quotation.amountMinor(), quotation.gstMinor(), quotation.totalMinor(), quotation.status(),
                    quotation.needsReconfirmation(), quotation.recordedBy(), quotation.createdAt(), quotation.version(), quotation.lines());
        }
    }

    public record QuotationList(List<QuotationResponse> items, String nextCursor) {}

    public record RevisionResponse(
            UUID requestId,
            int revision,
            JsonNode terms,
            String termsDigest,
            long amountMinor,
            UUID selectedQuotationId,
            int quotationCount,
            int minQuotations,
            long minQuotationsSettingVersion,
            UUID submittedBy,
            Instant submittedAt,
            UUID approvalRoundId,
            UUID policyId,
            int policyVersion,
            String outcome,
            UUID decidedBy,
            Instant decidedAt,
            String decisionReason) {}

    public record DocumentGrantResponse(URI url, Instant expiresAt) {}

    // ---- requests ----------------------------------------------------------------------------------------

    @PostMapping("/api/v1/purchase-requests")
    @PreAuthorize(MAKERS)
    public ResponseEntity<PurchaseRequestResponse> raise(
            @AuthenticationPrincipal Jwt jwt,
            @RequestHeader("Idempotency-Key") String idempotencyKey,
            @Valid @RequestBody RaiseRequest body) {
        UUID tenant = RequestTenantContext.require();
        UUID maker = user(jwt);
        return idempotent.run(tenant, "POST /api/v1/purchase-requests", idempotencyKey, List.of(maker, body),
                PurchaseRequestResponse.class, () -> {
                    PurchaseRequest request = requests.raise(tenant, maker, body.details());
                    return ResponseEntity.created(URI.create("/api/v1/purchase-requests/" + request.id()))
                            .body(PurchaseRequestResponse.from(request, List.of()));
                });
    }

    @GetMapping("/api/v1/purchase-requests")
    @PreAuthorize(READERS)
    public PurchaseRequestPage list(
            @RequestParam(required = false) PurchaseRequestStatus status,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "50") int size) {
        if (page < 0 || size < 1 || size > MAX_SIZE) {
            throw ProcurementException.invalid("page must not be negative and size must be between 1 and " + MAX_SIZE);
        }
        return new PurchaseRequestPage(requests.page(RequestTenantContext.require(), status, page, size).stream()
                .map(request -> PurchaseRequestResponse.from(request, null)).toList(), page, size);
    }

    @GetMapping("/api/v1/purchase-requests/{requestId}")
    @PreAuthorize(READERS)
    public PurchaseRequestResponse get(@PathVariable UUID requestId) {
        PurchaseRequestService.RequestView view = requests.get(RequestTenantContext.require(), requestId);
        return PurchaseRequestResponse.from(view.request(), view.revisions());
    }

    @PutMapping("/api/v1/purchase-requests/{requestId}")
    @PreAuthorize(MAKERS)
    public PurchaseRequestResponse update(@PathVariable UUID requestId, @Valid @RequestBody UpdateRequest body) {
        UUID tenant = RequestTenantContext.require();
        PurchaseRequest request = requests.update(tenant, requestId, body.expectedVersion(), body.body().details());
        return PurchaseRequestResponse.from(request, requests.get(tenant, requestId).revisions());
    }

    @PostMapping("/api/v1/purchase-requests/{requestId}/submit")
    @PreAuthorize(MAKERS)
    public ResponseEntity<PurchaseRequestResponse> submit(
            @AuthenticationPrincipal Jwt jwt,
            @PathVariable UUID requestId,
            @RequestHeader("Idempotency-Key") String idempotencyKey,
            @Valid @RequestBody SubmitRequest body) {
        UUID tenant = RequestTenantContext.require();
        UUID submitter = user(jwt);
        return idempotent.run(tenant, "POST /api/v1/purchase-requests/{id}/submit", idempotencyKey,
                List.of(submitter, requestId, body.expectedVersion()), PurchaseRequestResponse.class, () -> {
                    requests.submit(tenant, submitter, requestId, body.expectedVersion());
                    return ResponseEntity.ok(get(requestId));
                });
    }

    @PostMapping("/api/v1/purchase-requests/{requestId}/cancel")
    @PreAuthorize(MAKERS)
    public ResponseEntity<PurchaseRequestResponse> cancel(
            @AuthenticationPrincipal Jwt jwt,
            @PathVariable UUID requestId,
            @RequestHeader("Idempotency-Key") String idempotencyKey,
            @Valid @RequestBody CancelRequest body) {
        UUID tenant = RequestTenantContext.require();
        UUID actor = user(jwt);
        return idempotent.run(tenant, "POST /api/v1/purchase-requests/{id}/cancel", idempotencyKey,
                List.of(actor, requestId, body.expectedVersion(), body.reason()), PurchaseRequestResponse.class, () -> {
                    requests.cancel(tenant, actor, requestId, body.expectedVersion(), body.reason());
                    return ResponseEntity.ok(get(requestId));
                });
    }

    @GetMapping("/api/v1/purchase-requests/{requestId}/revisions/{revision}")
    @PreAuthorize(READERS)
    public RevisionResponse revision(@PathVariable UUID requestId, @PathVariable int revision) {
        PurchaseRequestRevision found = requests.revision(RequestTenantContext.require(), requestId, revision);
        return new RevisionResponse(found.requestId(), found.revision(), jsonMapper.readTree(found.termsJson()),
                found.termsDigest(), found.amountMinor(), found.selectedQuotationId(), found.quotationCount(),
                found.minQuotations(), found.minQuotationsSettingVersion(), found.submittedBy(), found.submittedAt(),
                found.approvalRoundId(), found.policyId(), found.policyVersion(), found.outcome().name(),
                found.decidedBy(), found.decidedAt(), found.decisionReason());
    }

    // ---- quotations --------------------------------------------------------------------------------------

    @PostMapping("/api/v1/purchase-requests/{requestId}/quotations")
    @PreAuthorize(MAKERS)
    public ResponseEntity<QuotationResponse> recordQuotation(
            @AuthenticationPrincipal Jwt jwt,
            @PathVariable UUID requestId,
            @RequestHeader("Idempotency-Key") String idempotencyKey,
            @Valid @RequestBody RecordQuotation body) {
        UUID tenant = RequestTenantContext.require();
        UUID maker = user(jwt);
        return idempotent.run(tenant, "POST /api/v1/purchase-requests/{id}/quotations", idempotencyKey,
                List.of(maker, requestId, body), QuotationResponse.class, () -> {
                    Quotation quotation = quotations.record(tenant, maker, requestId, body.vendorId(), body.details());
                    return ResponseEntity.created(URI.create(
                                    "/api/v1/purchase-requests/" + requestId + "/quotations/" + quotation.id()))
                            .body(QuotationResponse.from(quotation));
                });
    }

    /** Every quotation of the request as structured rows with their lines (SOC-183 reads these). */
    @GetMapping("/api/v1/purchase-requests/{requestId}/quotations")
    @PreAuthorize(READERS)
    public QuotationList quotations(@PathVariable UUID requestId) {
        return new QuotationList(quotations.list(RequestTenantContext.require(), requestId).stream()
                .map(QuotationResponse::from).toList(), null);
    }

    @GetMapping("/api/v1/purchase-requests/{requestId}/quotations/{quotationId}")
    @PreAuthorize(READERS)
    public QuotationResponse quotation(@PathVariable UUID requestId, @PathVariable UUID quotationId) {
        return quotations.list(RequestTenantContext.require(), requestId).stream()
                .filter(quotation -> quotation.id().equals(quotationId)).findFirst().map(QuotationResponse::from)
                .orElseThrow(ProcurementException::quotationNotFound);
    }

    @PutMapping("/api/v1/purchase-requests/{requestId}/quotations/{quotationId}")
    @PreAuthorize(MAKERS)
    public QuotationResponse updateQuotation(
            @AuthenticationPrincipal Jwt jwt,
            @PathVariable UUID requestId,
            @PathVariable UUID quotationId,
            @Valid @RequestBody UpdateQuotation body) {
        return QuotationResponse.from(quotations.update(RequestTenantContext.require(), user(jwt), requestId,
                quotationId, body.expectedVersion(), body.details()));
    }

    @PostMapping("/api/v1/purchase-requests/{requestId}/quotations/{quotationId}/status")
    @PreAuthorize(MAKERS)
    public QuotationResponse changeQuotationStatus(
            @PathVariable UUID requestId,
            @PathVariable UUID quotationId,
            @Valid @RequestBody ChangeQuotationStatus body) {
        return QuotationResponse.from(quotations.changeStatus(RequestTenantContext.require(), requestId, quotationId,
                body.expectedVersion(), body.status()));
    }

    /** Confirms a quotation's prices still stand after the request lines it prices changed. */
    @PostMapping("/api/v1/purchase-requests/{requestId}/quotations/{quotationId}/reconfirm")
    @PreAuthorize(MAKERS)
    public QuotationResponse reconfirmQuotation(
            @PathVariable UUID requestId,
            @PathVariable UUID quotationId,
            @Valid @RequestBody ReconfirmQuotation body) {
        return QuotationResponse.from(quotations.reconfirm(RequestTenantContext.require(), requestId, quotationId,
                body.expectedVersion()));
    }

    /** A 5-minute download grant for the quotation's document, logged in the access log. */
    @GetMapping("/api/v1/purchase-requests/{requestId}/quotations/{quotationId}/document")
    @PreAuthorize(READERS)
    public DocumentGrantResponse document(@PathVariable UUID requestId, @PathVariable UUID quotationId) {
        StoredFiles.DownloadGrant grant = quotations.document(RequestTenantContext.require(), requestId, quotationId);
        return new DocumentGrantResponse(grant.url(), grant.expiresAt());
    }

    private static UUID user(Jwt jwt) {
        if (jwt == null) {
            throw new PayoutAuthorizationException();
        }
        Object value = jwt.getClaims().get("userId");
        try {
            return value instanceof UUID id ? id : UUID.fromString(String.valueOf(value));
        } catch (IllegalArgumentException exception) {
            throw new PayoutAuthorizationException();
        }
    }
}
